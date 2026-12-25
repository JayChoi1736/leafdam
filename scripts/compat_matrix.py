#!/usr/bin/env python3
"""Runs the MVP core flow on an emulator of every Android version in the release range that the Gradle
managed emulator (API 34) does not cover: API 26 to 33 (docs/compatibility.md).

    scripts/compat_matrix.py            # all eight versions
    scripts/compat_matrix.py 26 33      # only these

Gradle managed devices start at API 27 and take the app off the device after each run. This script
boots one emulator per version itself, from an empty data partition, so that the app can be installed,
used, stopped and opened again in a new process. Each cell of the table is PASS only when every test of
its scenario ran and passed on that version. A failed, skipped or missing test is FAIL, and any FAIL is
exit 1.

Needs JDK 17+ (JAVA_HOME), the Android SDK (ANDROID_HOME) with its command-line tools, emulator and the
system images (it prints the sdkmanager command for missing ones). COMPAT_PORT is the emulator's port
(default 5650). The table and, per version, the test output, the log, the alarm and a screenshot go to
build/compat.
"""
import os
import platform
import re
import shutil
import socket
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "build" / "compat"
APK = ROOT / "androidApp" / "build" / "outputs" / "apk"
APP = "app.leafdam"
VERSIONS = range(26, 34)
FIRST_WITH_NOTIFICATION_PERMISSION = 33

INSTALLED, OPENED = "adb install", "am start"  # what the script checks itself, next to the tests
EMPTY = "MainActivityTest#launchShowsEmptyStates"
REGISTER = "MainActivityTest#registerEditScheduleTodayAndRestartKeepEveryValue"
WATER = "MainActivityTest#completeSnoozeAndSkipFromTodayListAreKeptInHistoryAcrossRestart"
ONE_ALARM = "WateringRemindersTest#repeatedSyncsKeepOneAlarmAndShowTheOccurrenceOnceAt0900"
REBOOT = "WateringRemindersTest#processRestartAfterRebootReschedulesWithoutDuplicates"
CLOSED = "WateringRemindersTest#closingTheOccurrenceMovesTheAlarmAndTheClosedOneIsNotShown"
RECORD = "CoreFlowTest#aPlantAWateringAndAPhotoAreRecordedAndTheNextReminderIsSet"
REOPEN = "CoreFlowTest#theRecordsAndTheReminderAreThereAfterTheAppWasStopped"
DENIED = "NotificationPermissionDeniedTest#deniedAtTheFirstScheduleSaveTodayStillShowsThePlantWithTheNotice"

# Scenario, its tests, the first version it exists on.
SCENARIOS = (
    ("설치·실행", (INSTALLED, OPENED, EMPTY), 26),
    ("식물 등록", (RECORD, REGISTER), 26),
    ("물주기 완료", (RECORD, WATER), 26),
    ("성장 사진", (RECORD,), 26),
    ("재실행 뒤 유지", (REOPEN,), 26),
    ("알림 예약", (RECORD, REOPEN, ONE_ALARM, REBOOT, CLOSED), 26),
    ("알림 허용", (RECORD,), FIRST_WITH_NOTIFICATION_PERMISSION),
    ("알림 거부", (DENIED,), FIRST_WITH_NOTIFICATION_PERMISSION),
)

STATUS = {"0": "passed", "-1": "failed", "-2": "failed", "-3": "skipped", "-4": "skipped"}


def read_run(output):
    """The outcome of each test in the raw output of `am instrument -r`. A run that did not end by itself
    (the process crashed, the time ran out) proves nothing: all its tests failed."""
    outcomes, test = {}, {}
    for line in output.splitlines():
        if match := re.match(r"INSTRUMENTATION_STATUS: (class|test)=(.*)", line):
            test[match[1]] = match[2].strip()
        elif match := re.match(r"INSTRUMENTATION_STATUS_CODE: (-?\d+)", line):
            name = f"{test.get('class', '').removeprefix(APP + '.')}#{test.get('test', '')}"
            outcomes[name] = STATUS.get(match[1], "failed")  # 1: started, and failed unless it also ends
    if not re.search(r"^INSTRUMENTATION_CODE: -1\s*$", output, re.MULTILINE):
        return {name: "failed" for name in outcomes}
    return outcomes


def cell(scenario, version, outcomes):
    """PASS, FAIL with the tests that did not pass, or a dash where the scenario does not exist."""
    _, tests, first_version = scenario
    if version < first_version:
        return "–"
    bad = [f"{test} {outcomes.get(test, 'did not run')}" for test in tests if outcomes.get(test) != "passed"]
    return "FAIL: " + ", ".join(bad) if bad else "PASS"


def sdk_tool(path):
    return str(Path(os.environ["ANDROID_HOME"]) / path)


class Device:
    """One emulator with an empty data partition, gone when the block ends."""

    def __init__(self, version, port, folder):
        self.version, self.port, self.folder = version, port, folder

    def __enter__(self):
        with socket.socket() as probe:
            if probe.connect_ex(("127.0.0.1", self.port)) == 0:
                sys.exit(f"port {self.port} is in use, maybe by another emulator; set COMPAT_PORT")
        self.avds = self.folder / "avd"
        env = {**os.environ, "ANDROID_AVD_HOME": str(self.avds), "ANDROID_SDK_ROOT": os.environ["ANDROID_HOME"]}
        self.avds.mkdir()
        name = f"compat{self.version}"
        create = [sdk_tool("cmdline-tools/latest/bin/avdmanager"), "create", "avd", "-n", name, "-k", image(self.version), "-d", "pixel_6"]
        subprocess.run(create, env=env, input="no\n", text=True, check=True, stdout=subprocess.DEVNULL)
        options = "-no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect".split()
        with open(self.folder / "emulator.txt", "w") as log:
            command = [sdk_tool("emulator/emulator"), "-avd", name, "-port", str(self.port), *options]
            self.process = subprocess.Popen(command, env=env, stdout=log, stderr=log)
        return self

    def __exit__(self, *_):
        (self.folder / "logcat.txt").write_text(self.adb("logcat", "-d"))
        self.adb("emu", "kill")
        try:
            self.process.wait(60)
        except subprocess.TimeoutExpired:
            self.process.kill()
            self.process.wait()
        shutil.rmtree(self.avds)

    def adb(self, *args, timeout=120):
        command = [sdk_tool("platform-tools/adb"), "-s", f"emulator-{self.port}", *args]
        try:
            done = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=timeout)
        except subprocess.TimeoutExpired as late:
            return (late.stdout or b"").decode(errors="replace")
        return done.stdout.decode(errors="replace").replace("\r\n", "\n")

    def shell(self, command, timeout=120):
        return self.adb("shell", command, timeout=timeout)

    def until(self, holds):
        deadline = time.time() + 300
        while time.time() < deadline and self.process.poll() is None:
            if holds():
                return True
            time.sleep(2)
        return False

    def ready(self):
        """Brings the device to where a phone in use is: set up, with a photo, and started again since. Tests that
        start during the first setup lose the screen to it. The document picker of API 29 and 30 says "No items"
        until the next start when it was asked while the device had no photo yet."""

        def started():
            if self.shell("getprop sys.boot_completed", timeout=10).strip() != "1":
                return False
            if re.search(r"mCurrentFocus=.*launcher", self.shell("dumpsys window")):
                return True
            self.shell("input keyevent HOME")  # the first setup of API 30 sometimes stops half way and goes on with this
            return False

        def photo_listed():
            self.shell("[ -s /sdcard/Pictures/older.png ] || screencap -p /sdcard/Pictures/older.png")
            self.shell("am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Pictures/older.png")
            return "older.png" in self.shell("content query --uri content://media/external/images/media --projection _display_name")

        def restarted():
            return self.shell("getprop debug.compat.before", timeout=10).strip() == ""

        if not (self.until(started) and self.until(photo_listed)):
            return False
        self.shell("setprop debug.compat.before 1")  # lost with the restart
        self.adb("reboot")
        return self.until(restarted) and self.until(started) and self.until(photo_listed)

    def install(self):
        """Installs both packages on a device that has neither, so no permission was ever answered."""
        for package in (APP, f"{APP}.test"):
            self.adb("uninstall", package)
        apks = (APK / "debug" / "androidApp-debug.apk", APK / "androidTest" / "debug" / "androidApp-debug-androidTest.apk")
        said = [self.adb("install", "-t", str(apk), timeout=300) for apk in apks]
        return all("Success" in text for text in said), "\n".join(said)

    def open_app(self):
        """Opens the app from its icon and says whether it is still running a moment later."""
        said = self.shell(f"am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n {APP}/.MainActivity")
        time.sleep(3)
        return "Status: ok" in said and self.shell(f"pidof {APP}").strip() != "", said

    def test(self, *tests, **arguments):
        names = ",".join(f"{APP}.{test}" for test in tests)
        given = " ".join(f"-e {key} {value}" for key, value in arguments.items())
        output = self.shell(f"am instrument -w -r {given} -e class '{names}' {APP}.test/androidx.test.runner.AndroidJUnitRunner", timeout=900)
        with open(self.folder / "tests.txt", "a") as log:
            log.write(output)
        return read_run(output)


def run_version(version, port, folder):
    """Every test of [SCENARIOS] on one version: test to outcome, and how late the system may run the alarm."""
    outcomes, window = {}, "?"
    with Device(version, port, folder) as device:
        if not device.ready():
            print(f"API {version}: the emulator did not get ready, see {folder}/emulator.txt", flush=True)
            return outcomes, window
        # A busy host makes "System UI isn't responding" cover the app; the app's own crashes still fail its tests.
        device.shell("settings put global hide_error_dialogs 1")

        def check(name, result):
            passed, said = result
            outcomes[name] = "passed" if passed and outcomes.get(name) != "failed" else "failed"
            with open(folder / "tests.txt", "a") as log:
                log.write(f"{name}: {outcomes[name]}\n{said}\n")

        check(INSTALLED, device.install())
        check(OPENED, device.open_app())
        if version >= FIRST_WITH_NOTIFICATION_PERMISSION:
            outcomes |= device.test(DENIED)
            check(INSTALLED, device.install())  # the answer above is remembered until the app is removed

        outcomes |= device.test(RECORD, freshInstall="true")
        device.shell(f"am force-stop {APP}")
        check(OPENED, device.open_app())
        device.shell("screencap -p /sdcard/reopened.png")
        device.adb("pull", "/sdcard/reopened.png", str(folder / "reopened.png"))
        alarm = re.search(rf"^.*Alarm\{{.* {re.escape(APP)}\}}\n(?:.*\n){{4}}", device.shell("dumpsys alarm"), re.MULTILINE)
        if alarm:
            (folder / "alarm.txt").write_text(alarm[0])
            window = (re.search(r"window=\+?((?:\d+[dhm])+)", alarm[0]) or ["", "?"])[1]
        device.shell(f"am force-stop {APP}")
        outcomes |= device.test(REOPEN, freshInstall="true")

        outcomes |= device.test(EMPTY, REGISTER, WATER, ONE_ALARM, REBOOT, CLOSED)
        (folder / "device.txt").write_text(device.shell("getprop ro.build.fingerprint"))
    return outcomes, window


def image(version):
    abi = "arm64-v8a" if platform.machine() in ("arm64", "aarch64") else "x86_64"
    return f"system-images;android-{version};default;{abi}"


def table(results):
    """The scenarios of every version run, as the Markdown of the pull request and docs/compatibility.md."""
    titles = [title for title, _, _ in SCENARIOS]
    lines = ["| API | " + " | ".join(titles) + " | 알람 허용 지연 |", "| --- " * (len(titles) + 2) + "|"]
    for version, (outcomes, window) in results.items():
        lines.append(f"| {version} | " + " | ".join(cell(scenario, version, outcomes) for scenario in SCENARIOS) + f" | {window} |")
    return "\n".join(lines)


def main():
    versions = [int(arg) for arg in sys.argv[1:]] or list(VERSIONS)
    if unknown := [version for version in versions if version not in VERSIONS]:
        sys.exit(f"not in {VERSIONS.start} to {VERSIONS.stop - 1}: {unknown}")
    if "ANDROID_HOME" not in os.environ:
        sys.exit("ANDROID_HOME is not set")
    if missing := [image(version) for version in versions if not Path(sdk_tool(image(version).replace(";", "/"))).is_dir()]:
        sys.exit("missing system images: sdkmanager " + " ".join(f"'{name}'" for name in missing))
    subprocess.run(["./gradlew", ":androidApp:assembleDebug", ":androidApp:assembleDebugAndroidTest"], cwd=ROOT, check=True)

    results = {}
    for version in versions:
        folder = OUT / f"api{version}"
        shutil.rmtree(folder, ignore_errors=True)
        folder.mkdir(parents=True)
        start = time.time()
        results[version] = run_version(version, int(os.environ.get("COMPAT_PORT", 5650)), folder)
        verdicts = [f"{scenario[0]} {cell(scenario, version, results[version][0])}" for scenario in SCENARIOS]
        print(f"API {version} ({time.time() - start:.0f}s): " + "; ".join(verdicts), flush=True)

    report = table(results)
    (OUT / "report.md").write_text(report + "\n")
    print("\n" + report)
    if "FAIL" in report:
        sys.exit("FAIL")
    print("ALL PASS")


if __name__ == "__main__":
    main()
