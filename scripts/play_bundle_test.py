#!/usr/bin/env python3
"""Checks the signed Play bundle (docs/release.md) with throwaway keys and real Gradle builds.

* Without the upload key, without one of its four settings and with each kind of wrong value the
  build fails, names the setting and leaves no bundle. The APKs still build without a key.
* With a key the bundle is signed with that key, as jarsigner and keytool read it, and Gradle
  reports its certificate and the package and version of androidApp/build.gradle.kts.
* verifyReleaseBundle refuses a bundle that is unsigned, signed with another key or changed after
  signing.
* No value of the four settings appears in the output of any build, and git sees no new file.

The keys live in a temporary directory. The bundle at Gradle's output path, whoever built it, is
replaced and at the end deleted, so that none signed with a throwaway key is uploaded by mistake. Needs JDK 17 or later
and the Android SDK. Prints one line per build and per check and exits 1 if any check failed. Python
standard library only.
"""
import os
import pathlib
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import typing
import zipfile

from supabase_smoke import Checks

ROOT = pathlib.Path(__file__).resolve().parent.parent
APP = ROOT / "androidApp"
BUNDLE = APP / "build" / "outputs" / "bundle" / "release" / "androidApp-release.aab"
APKS = APP / "build" / "outputs" / "apk"
SETTINGS = ("LEAFDAM_UPLOAD_STORE_FILE", "LEAFDAM_UPLOAD_STORE_PASSWORD", "LEAFDAM_UPLOAD_KEY_ALIAS", "LEAFDAM_UPLOAD_KEY_PASSWORD")
STORE_FILE, STORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD = SETTINGS
SIGNATURE_FILE = re.compile(r"META-INF/(MANIFEST\.MF|[^/]+\.(SF|RSA|DSA|EC))")
checks = Checks()
hidden = set()  # every value given to a build of this run
builds = {}  # case name: Build


class Build(typing.NamedTuple):
    code: int
    output: str

    def reasons(self):
        return sorted(set(re.findall("Play bundle: .*", self.output)))

    def __str__(self):
        """The exit code and what went wrong, without the given values it may hold."""
        wrong = re.search(r"\* What went wrong:\n(.*?)\n\* Try:", self.output, re.S)
        text = f"exit code {self.code}: {wrong.group(1) if wrong else self.output[-500:]}"
        for value in hidden:
            text = text.replace(value, "<hidden>")
        return text


def gradle(case, *arguments, key=None):
    """Runs Gradle with these upload key settings and no others."""
    print(f"BUILD {case}", flush=True)
    hidden.update(value for value in (key or {}).values() if value.strip())
    environment = {name: value for name, value in os.environ.items() if name not in SETTINGS} | (key or {})
    # In its own session Ctrl-C does not reach Gradle. The daemon finishes a task of a cancelled build
    # and could write the bundle after main() deleted it, so the build ends first.
    process = subprocess.Popen(["./gradlew", "--console=plain", "--info", *arguments], cwd=ROOT, env=environment,
                               stdout=subprocess.PIPE, stderr=subprocess.STDOUT, encoding="utf-8", errors="replace",
                               start_new_session=True)
    try:
        output, _ = process.communicate()
    except KeyboardInterrupt:
        print("Interrupted: waiting for this build to end before the bundle is deleted", flush=True)
        process.communicate()
        raise
    builds[case] = Build(process.returncode, output)
    return builds[case]


def jdk(tool, *arguments, key=None):
    """Runs a JDK tool. It reads the passwords of the key from its environment (-storepass:env)."""
    home = os.environ.get("JAVA_HOME")
    return subprocess.run([os.path.join(home, "bin", tool) if home else tool, "-J-Duser.language=en", *arguments],
                          env=os.environ | (key or {}), capture_output=True, encoding="utf-8", errors="replace")


def random_value(kind):
    return f"{kind}-{secrets.token_hex(12)}"


def make_key(path, store_type="PKCS12"):
    """A new keystore with one key, as the four settings. PKCS12 has no separate key password."""
    key = {STORE_FILE: str(path), STORE_PASSWORD: random_value("store"), KEY_ALIAS: random_value("alias")}
    key[KEY_PASSWORD] = key[STORE_PASSWORD] if store_type == "PKCS12" else random_value("key")
    done = jdk("keytool", "-genkeypair", "-keystore", str(path), "-storetype", store_type,
               "-storepass:env", STORE_PASSWORD, "-keypass:env", KEY_PASSWORD, "-alias", key[KEY_ALIAS],
               "-keyalg", "RSA", "-keysize", "2048", "-validity", "30", "-dname", "CN=Leafdam throwaway", key=key)
    checks.need(f"keytool makes the throwaway key {path.name}", done.returncode == 0, f"exit code {done.returncode}")
    return key


def fingerprint(*arguments, key=None):
    """The SHA-256 of the one certificate that keytool shows, else None."""
    found = re.findall("SHA256: ([0-9A-F:]{95})", jdk("keytool", *arguments, key=key).stdout)
    return found[0] if len(found) == 1 else None


def check_signed_with(case, key):
    """Checks the bundle's signature without Gradle. Returns the fingerprint of the key's certificate."""
    done = jdk("jarsigner", "-verify", str(BUNDLE))
    checks.check(f"{case}: jarsigner verifies the bundle", done.returncode == 0 and "jar verified." in done.stdout,
                 f"exit code {done.returncode}: {done.stdout[:300]}")
    wanted = fingerprint("-list", "-v", "-keystore", key[STORE_FILE], "-storepass:env", STORE_PASSWORD, key=key)
    got = fingerprint("-printcert", "-jarfile", str(BUNDLE))
    checks.check(f"{case}: the bundle has the certificate of the key", wanted is not None and got == wanted, f"{got}, not {wanted}")
    return wanted


def rewrite(source, target, change):
    """Copies a zip with change(name, data) as the content of each entry. None leaves the entry out."""
    with zipfile.ZipFile(source) as old, zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED) as new:
        for name in old.namelist():
            data = change(name, old.read(name))
            if data is not None:
                new.writestr(name, data)
    return target


def check_refused(case, key, reason, task="bundleRelease"):
    BUNDLE.unlink(missing_ok=True)
    build = gradle(case, f":androidApp:{task}", key=key)
    checks.check(f"{case}: the build fails with only this reason: {reason}",
                 build.code != 0 and build.reasons() == [f"Play bundle: {reason} See docs/release.md."], build)
    checks.check(f"{case}: no bundle", not BUNDLE.exists())


def check_wrong_keys(tmp, upload, split):
    check_refused("no key", {}, f"{', '.join(SETTINGS)} not set.")
    for index, name in enumerate(SETTINGS):
        if index % 2:
            check_refused(f"{name} blank", upload | {name: "  "}, f"{name} not set.")
        else:
            check_refused(f"{name} unset", {other: upload[other] for other in SETTINGS if other != name}, f"{name} not set.")

    text = tmp / "text.p12"
    text.write_text("not a keystore\n" * 100)
    no_path = f"{STORE_FILE} is not the absolute path of a file."
    relative = os.path.relpath(upload[STORE_FILE], APP)
    not_opened = f"{STORE_FILE} is not a keystore that {STORE_PASSWORD} opens."
    check_refused("no such keystore", upload | {STORE_FILE: str(tmp / "missing.p12")}, no_path)
    check_refused("relative keystore path", upload | {STORE_FILE: relative}, no_path)
    # Gradle's own path parser stops at this value with an error that shows it.
    for task in ("bundleRelease", "verifyReleaseBundle"):
        check_refused(f"malformed URI as keystore path, {task}", upload | {STORE_FILE: f"file:%{random_value('path')}"}, no_path, task)
    check_refused("text file as keystore", upload | {STORE_FILE: str(text)}, not_opened)
    check_refused("keystore of a type that the Android Gradle Plugin does not open", make_key(tmp / "other.jceks", "JCEKS"), not_opened)
    check_refused("wrong store password", upload | {STORE_PASSWORD: random_value("store")}, not_opened)
    check_refused("unknown alias", upload | {KEY_ALIAS: random_value("alias")}, f"{KEY_ALIAS} names no private key in the keystore.")
    check_refused("wrong key password", split | {KEY_PASSWORD: random_value("key")}, f"{KEY_PASSWORD} does not open the key.")


def check_apks_without_key():
    for old in (*APKS.glob("debug/*.apk"), *APKS.glob("release/*.apk")):
        old.unlink()
    build = gradle("APKs without a key", ":androidApp:assembleDebug", ":androidApp:assembleRelease")
    checks.check("the APKs build without a key", build.code == 0, build)
    for apk in ("debug/androidApp-debug.apk", "release/androidApp-release-unsigned.apk"):
        checks.check(f"{apk} exists", (APKS / apk).is_file())


def check_apk_with_wrong_key(upload):
    """The Android Gradle Plugin's own error for this shows the alias, so the check has to come first."""
    build = gradle("release APK with a wrong store password", ":androidApp:assembleRelease", key=upload | {STORE_PASSWORD: random_value("store")})
    checks.check("release APK with a wrong store password: the build fails and names the setting",
                 build.code != 0 and any(STORE_PASSWORD in reason for reason in build.reasons()), build)


def check_signed_bundles(upload, split, good):
    """Builds the bundle with each key and keeps the one signed with upload as the file good."""
    BUNDLE.unlink(missing_ok=True)
    build = gradle("PKCS12 key", ":androidApp:verifyReleaseBundle", key=upload)
    checks.need("PKCS12 key: the bundle is built and verified", build.code == 0 and BUNDLE.is_file(), build)
    shutil.copy(BUNDLE, good)
    certificate = check_signed_with("PKCS12 key", upload)
    checks.check("PKCS12 key: Gradle shows the same certificate", f"Upload certificate SHA-256: {certificate}" in build.output)
    source = (APP / "build.gradle.kts").read_text(encoding="utf-8")
    package, version, code = (re.search(rf"^\s*{line}$", source, re.M).group(1) for line in (
        'applicationId = "(.+)"', 'versionName = "(.+)"', r"versionCode = (\d+)"))
    checks.check(f"PKCS12 key: Gradle shows {package} {version} ({code})", f"{package} {version} ({code})" in build.output)

    build = gradle("JKS key with its own password", ":androidApp:verifyReleaseBundle", key=split)
    checks.check("JKS key with its own password: the bundle is built and verified", build.code == 0, build)
    check_signed_with("JKS key with its own password", split)


def check_wrong_bundles(tmp, upload, other, good):
    unsigned = rewrite(good, tmp / "unsigned.aab", lambda name, data: None if SIGNATURE_FILE.fullmatch(name) else data)
    foreign = shutil.copy(unsigned, tmp / "foreign.aab")
    done = jdk("jarsigner", "-keystore", other[STORE_FILE], "-storepass:env", STORE_PASSWORD, str(foreign), other[KEY_ALIAS], key=other)
    checks.need("jarsigner signs a bundle with another key", done.returncode == 0, f"exit code {done.returncode}")
    extended = shutil.copy(good, tmp / "extended.aab")
    with zipfile.ZipFile(extended, "a") as bundle:
        bundle.writestr("base/assets/added.txt", "added after signing")
    altered = rewrite(good, tmp / "altered.aab", lambda name, data:
                      data[:-1] + bytes([data[-1] ^ 1]) if name == "base/dex/classes.dex" else data)

    def verify(case, file):
        shutil.copy(file, BUNDLE)
        return gradle(case, ":androidApp:verifyReleaseBundle", "-x", ":androidApp:signReleaseBundle", key=upload)

    build = verify("untouched bundle", good)
    checks.check("the untouched bundle passes the verification alone", build.code == 0, build)
    for case, file in (("bundle signed with another key", foreign), ("unsigned bundle", unsigned),
                       ("bundle with a file added after signing", extended)):
        build = verify(case, file)
        checks.check(f"{case}: not signed with the upload key",
                     build.code != 0 and any("is not signed with the upload key." in reason for reason in build.reasons()), build)
    # Java itself refuses the changed file, so there is no reason text of the build script.
    build = verify("bundle with one byte changed", altered)
    checks.check("bundle with one byte changed: the verification fails", build.code != 0, build)


def run(tmp):
    upload, other = make_key(tmp / "upload.p12"), make_key(tmp / "other.p12")
    split = make_key(tmp / "split.jks", "JKS")
    good = tmp / "good.aab"
    check_wrong_keys(tmp, upload, split)
    check_apks_without_key()
    check_apk_with_wrong_key(upload)
    check_signed_bundles(upload, split, good)
    check_wrong_bundles(tmp, upload, other, good)


def git_status():
    return subprocess.run(["git", "status", "--porcelain", "--untracked-files=all"], cwd=ROOT,
                          capture_output=True, text=True, check=True).stdout


def main():
    before = git_status()
    try:
        with tempfile.TemporaryDirectory(prefix="leafdam-play-bundle-") as directory:
            run(pathlib.Path(directory).resolve())
    except SystemExit:
        pass  # a check that the rest depends on failed
    except Exception as error:
        checks.check("the run finishes", False, f"{type(error).__name__}: {error}")
    finally:
        BUNDLE.unlink(missing_ok=True)
    leaks = [case for case, build in builds.items() if any(value in build.output for value in hidden)]
    checks.check(f"no given value is in the output of the {len(builds)} builds", not leaks, leaks)
    after = git_status()
    checks.check("git status is the same as before", after == before, after)
    sys.exit(checks.finish())


if __name__ == "__main__":
    main()
