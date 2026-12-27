#!/usr/bin/env bash
# Phase 1 (MVP) and phase 2 completion criteria end to end on an emulator against the local Supabase
# (docs/e2e-local.md). Starts the stack when it is not running, resets it to the migrations, runs the
# app's instrumented tests on the Gradle managed emulator (api34) and judges each scenario E-01..E-13
# by its tests. "Device B" in a test is a second client inside the test with its own Room file,
# photo files and session.
#
# Without arguments: every scenario's tests plus every *LocalSupabaseTest class. With arguments: only
# the named Class or Class#method entries. A Class entry expects every @Test of its source file. Exit 0
# only when each expected test ran and passed; a failure, a skip, a test that did not run or a report
# the verdict cannot read is exit 1.
#
# Needs Docker, the Supabase CLI (SUPABASE_BIN; default `supabase`, else ~/.local/bin/supabase), JDK 17+,
# an Android SDK (ANDROID_HOME) and python3 (reads the JUnit XML). SUPABASE_WORKDIR: a stack configured
# in another directory. E2E_RESET=0 keeps the stack's data (scripts/supabase_photo_upgrade_e2e.py --app).
# E2E_ARGS adds instrumentation arguments the tests read, as space-separated key=value pairs; the
# runner's own arguments are refused. The stack's URL and public anon key reach the build through
# environment variables only; nothing is written to the repository. Email sign-up, off by default, is
# turned on: the tests join by email through Mailpit. A stack this script started is stopped again
# when it ends.
#
# E2E_REPORT=<JUnit XML> judges that report instead of starting the stack and Gradle, and
# E2E_SOURCES=<dir> reads the test classes from another directory (scripts/e2e_local_test.sh).
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
supabase=${SUPABASE_BIN:-$(command -v supabase || echo "$HOME/.local/bin/supabase")}
workdir=${SUPABASE_WORKDIR:-$root}
if [ -n "${E2E_SOURCES:-}" ] && [ -z "${E2E_REPORT:-}" ]; then
  echo "E2E_SOURCES only applies with E2E_REPORT" >&2
  exit 1
fi
sources=${E2E_SOURCES:-$root/androidApp/src/androidTest/kotlin/app/leafdam}

# ID|scenario (roadmap completion criteria: E-01..E-09 phase 1, E-10..E-13 phase 2)|tests: Class is every test of the class, Class#method one test.
scenarios='E-01|등록·물주기·성장 사진 왕복 (기기 A↔B)|MvpLocalSupabaseTest#aPlantAWateringAndAGrowthPhotoGoFromEachDeviceToTheOther PullLocalSupabaseTest PhotoLocalSupabaseTest
E-02|네트워크 차단 중 완료·수정 → 재연결 후 두 기기 일치·중복 없음·실패 재시도|MvpLocalSupabaseTest#changesOnBothDevicesWhileXIsOfflineMeetOnceAfterAFailedSendGoesAgain SyncLocalSupabaseTest
E-03|같은 이력 동시 수정|ConflictLocalSupabaseTest
E-04|오프라인 삭제 대 수정|DeleteConflictLocalSupabaseTest
E-05|계정 전환·로그아웃·탈퇴|AuthLocalSupabaseTest WithdrawalLocalSupabaseTest AccountSwitchTest
E-06|새 기기 복원|PullLocalSupabaseTest PhotoLocalSupabaseTest MvpLocalSupabaseTest#aPlantAWateringAndAGrowthPhotoGoFromEachDeviceToTheOther
E-07|사진 권한 거부·업로드 실패|MainActivityTest#growthPhotoPickSurvivesCancelDenialUnreadableItemRecreateAndRestart PhotoLocalSupabaseTest
E-08|알림 권한 거부 시 오늘 할 일 표시, 허용 뒤 재부팅·시간대 변경 재예약|NotificationPermissionDeniedTest WateringRemindersTest
E-09|로그인 실패·네트워크 장애 안내 (기록 유지)|MvpLocalSupabaseTest#aWrongPasswordAndASignInWithoutConnectionSaySoAndKeepEveryRecord AuthLocalSupabaseTest AccountScreenTest#aFailedSignInOrSignUpKeepsLocalRecordsAndWhatWasTyped SyncLocalSupabaseTest
E-10|제안 주기 거절 시 기존 일정 유지 (2단계)|SuggestionLocalSupabaseTest#rejectingASuggestionChangesNothingOnTheServerOrAnotherDevice CycleSuggestionTest#rejectingSavesNothingAndApprovingSavesAtOnceAndSurvivesARestart CycleSuggestionTest#approvingAWateringSuggestionMovesTheReminderAndRejectingLeavesIt
E-11|제안 승인 후 두 기기에 같은 일정 (2단계)|SuggestionLocalSupabaseTest#approvedSuggestionsReachTheServerOnceAndAnotherDevice
E-12|내보내기 → 앱 데이터 삭제(재설치) → 복원 후 기록·사진·날짜 일치 (2단계)|ReinstallLocalSupabaseTest RestoreLocalSupabaseTest#recordsThatNeverLeftTheDeviceReachTheServerThroughTheRestore AccountRestoreScreenTest#afterAReinstallTheSavedFileBringsBackTheRecordsAndThePhoto
E-13|복원 중복 없음·다른 계정 혼입 없음 (2단계)|ReinstallLocalSupabaseTest RestoreLocalSupabaseTest AccountExportScreenTest#theSignedInAccountSavesOnlyItsOwnRecordsWhereThePickerSays AccountRestoreScreenTest#anotherAccountsFileIsRefusedAndNothingIsRestored'

wanted=""
want() { case " $wanted " in *" $1 "*) ;; *) wanted="$wanted $1" ;; esac; }
if [ "$#" -gt 0 ]; then
  name='^[A-Za-z_][A-Za-z0-9_]*(#[A-Za-z_][A-Za-z0-9_]*)?$'
  for test in "$@"; do
    if ! [[ "$test" =~ $name ]]; then
      echo "not a test: '$test' (Class or Class#method)" >&2
      exit 1
    fi
    want "$test"
  done
else
  # First on the fresh install: it needs a process where the notification permission was never granted.
  want NotificationPermissionDeniedTest
  while IFS='|' read -r _ _ tests; do
    for test in $tests; do want "$test"; done
  done <<< "$scenarios"
  for file in "$sources"/*LocalSupabaseTest.kt; do
    [ -e "$file" ] || continue
    want "$(basename "$file" .kt)"
  done
fi
# The runner given Class and Class#method runs only the method, so a whole class drops its single tests.
filter=""
for test in $wanted; do
  case "$test" in *"#"*) case " $wanted " in *" ${test%%#*} "*) continue ;; esac ;; esac
  filter="$filter,app.leafdam.$test"
done

# The instrumentation arguments the tests read (PhotoUpgradeE2eTest). The runner's own are refused:
# log=true reports every test as passed without running it, class, size and the like change which run.
test_args="legacyEmail legacyPassword legacyPath"
extra=()
set -f # split on spaces without expanding * or ?
for arg in ${E2E_ARGS:-}; do
  key=${arg%%=*}
  if [ "$key" = "$arg" ] || [[ " $test_args " != *" $key "* ]]; then
    echo "E2E_ARGS: $arg is not a test argument (only ${test_args// /, })" >&2
    exit 1
  fi
  extra+=("-Pandroid.testInstrumentationRunnerArguments.$arg")
done
set +f

started=0
finish() { if [ "$started" = 1 ]; then "$supabase" stop --workdir "$workdir" >/dev/null 2>&1 || true; fi; }

# Starts and resets the stack, runs the filter on the managed emulator; sets report and gradle_status.
run_tests() {
  trap finish EXIT
  if ! "$supabase" status --workdir "$workdir" >/dev/null 2>&1; then
    echo "starting the local Supabase ($workdir)"
    started=1
    "$supabase" start --workdir "$workdir" >/dev/null # its output lists the stack's keys
  fi
  if [ "${E2E_RESET:-1}" != 0 ]; then
    "$supabase" db reset --workdir "$workdir"
  fi

  local status api anon_key mailpit
  status=$("$supabase" status -o env --workdir "$workdir")
  value() { printf '%s\n' "$status" | sed -n "s/^$1=\"\(.*\)\"\$/\1/p"; }
  api=$(value API_URL)
  anon_key=$(value ANON_KEY)
  mailpit=$(value MAILPIT_URL)
  if [ -z "$api" ] || [ -z "$anon_key" ] || [ -z "$mailpit" ]; then
    echo "supabase status gave no API_URL, ANON_KEY or MAILPIT_URL; is the stack running?" >&2
    exit 1
  fi

  # The emulator reaches the host's loopback as 10.0.2.2.
  emulator_host() { printf '%s' "$1" | sed -e 's#//127\.0\.0\.1#//10.0.2.2#' -e 's#//localhost#//10.0.2.2#'; }
  export LEAFDAM_SUPABASE_URL
  LEAFDAM_SUPABASE_URL=$(emulator_host "$api")
  export LEAFDAM_SUPABASE_ANON_KEY=$anon_key
  export LEAFDAM_GOOGLE_WEB_CLIENT_ID=""
  export LEAFDAM_EMAIL_SIGN_UP=true

  local results
  results="$root/androidApp/build/outputs/androidTest-results/managedDevice/debug/api34"
  rm -rf "$results"
  cd "$root"
  # log=false last on the command line: a gradle.properties or ORG_GRADLE_PROJECT_ value of the
  # runner's log-only mode cannot turn it on.
  ./gradlew :androidApp:api34DebugAndroidTest --no-daemon \
    "-Pandroid.testInstrumentationRunnerArguments.class=${filter#,}" \
    "-Pandroid.testInstrumentationRunnerArguments.mailpitUrl=$(emulator_host "$mailpit")" \
    ${extra[@]+"${extra[@]}"} \
    "-Pandroid.testInstrumentationRunnerArguments.log=false" || gradle_status=$?
  report=$(find "$results" -name 'TEST-*.xml' 2>/dev/null | head -n 1)
}

gradle_status=0
report=${E2E_REPORT:-}
if [ -z "$report" ]; then run_tests; fi
if [ ! -f "$report" ]; then
  echo "no test report (${report:-none found}, gradle exit $gradle_status)" >&2
  exit 1
fi

# One line per test that ran: Class#method passed|failed|skipped. The report is parsed as XML, so line
# layout, CDATA and entities do not matter. A report that is not XML, a result element outside a test
# case or one the verdict does not know, or suite counts that disagree with the test cases: rejected.
read_report() {
  python3 - "$1" <<'PY'
import sys
import xml.etree.ElementTree as ET


def reject(reason):
    sys.exit(f"report rejected: {reason}")


try:
    root = ET.parse(sys.argv[1]).getroot()
except (ET.ParseError, OSError) as error:
    print(error, file=sys.stderr)
    reject("not readable as XML")

results = ("failure", "error", "skipped")
judged = set()
for case in root.iter("testcase"):
    cls, name = case.get("classname", ""), case.get("name", "")
    if not cls or not name or any(c.isspace() for c in cls + name):
        reject(f"a test case named {cls!r} {name!r}")
    test = cls.removeprefix("app.leafdam.") + "#" + name
    tags = set()
    for child in case:
        if child.tag in results:
            tags.add(child.tag)
            judged.add(child)
        elif child.tag not in ("system-out", "system-err", "properties"):
            reject(f"{test} has a <{child.tag}>")
    state = "failed" if tags & {"failure", "error"} else "skipped" if "skipped" in tags else "passed"
    print(test, state)

for element in root.iter():
    if element.tag in results and element not in judged:
        reject(f"an <{element.tag}> outside a test case")

for suite in root.iter():
    if suite.tag not in ("testsuites", "testsuite"):
        continue
    cases = list(suite.iter("testcase"))
    counts = {"tests": len(cases)}
    for attribute, tag in (("failures", "failure"), ("errors", "error"), ("skipped", "skipped")):
        counts[attribute] = sum(1 for case in cases if case.find(tag) is not None)
    for attribute, count in counts.items():
        said = suite.get(attribute)
        if said is not None and said != str(count):
            reject(f'{suite.get("name", suite.tag)} says {attribute}="{said}", its test cases {count}')
PY
}
outcomes=$(read_report "$report") || exit 1

# The @Test methods of a class, from <sources>/<Class>.kt.
# ponytail: reads `@Test ... fun name(` per file; an inherited or parameterized test shows as unlisted,
# list tests with a log=true instrumentation run if one is ever added.
tests_of() {
  [ -f "$sources/$1.kt" ] || return 0
  awk '
    /^[[:space:]]*@Test([[:space:](]|$)/ { test = 1 }
    test && match($0, /fun [A-Za-z_][A-Za-z0-9_]*\(/) { print substr($0, RSTART + 4, RLENGTH - 5); test = 0 }
  ' "$sources/$1.kt"
}

# One entry's verdict and ran/expected. A class expects every @Test in its source, Class#method that
# one test: failed, missing (did not run), skipped, unlisted (ran, but not in the source), unknown
# (no test in the source) or passed.
judge() {
  local class=${1%%#*} names whole=1
  case "$1" in
    *"#"*) names=${1#*#}; whole=0 ;;
    *) names=$(tests_of "$class" | tr '\n' ' ') ;;
  esac
  printf '%s\n' "$outcomes" | awk -v class="$class" -v names="$names" -v whole="$whole" '
    BEGIN { n = split(names, list, " "); for (i = 1; i <= n; i++) if (!(list[i] in wanted)) { wanted[list[i]] = 1; expected++ } }
    { split($1, part, "#") }
    part[1] == class && (part[2] in wanted) { state[part[2]] = $2; ran++; next }
    part[1] == class && whole == 1 { unlisted++ }
    END {
      for (test in wanted) {
        if (state[test] == "failed") failed++
        else if (state[test] == "skipped") skipped++
        else if (state[test] == "") missing++
      }
      verdict = !expected ? "unknown" : failed ? "failed" : missing ? "missing" : skipped ? "skipped" : unlisted ? "unlisted" : "passed"
      print verdict, (ran + 0) "/" (expected + 0)
    }'
}

failed=0
for test in $wanted; do
  read -r state count <<< "$(judge "$test")"
  echo "$test: $state ($count)"
  [ "$state" = passed ] || failed=1
done
if printf '%s\n' "$outcomes" | grep -qv ' passed$'; then
  printf '%s\n' "$outcomes" | grep -v ' passed$' >&2
  failed=1
fi
total=$(printf '%s\n' "$outcomes" | grep -c . || true)
passed=$(printf '%s\n' "$outcomes" | grep -c ' passed$' || true)
echo "tests: $total ran, $passed passed"

if [ "$#" = 0 ]; then
  echo
  echo "| ID | 결과 | 시나리오 | 테스트 |"
  echo "| --- | --- | --- | --- |"
  while IFS='|' read -r id title tests; do
    verdict=PASS
    cells=""
    for test in $tests; do
      read -r state count <<< "$(judge "$test")"
      [ "$state" = passed ] || verdict=FAIL
      cells="$cells${cells:+, }\`$test\` $state $count"
    done
    echo "| $id | $verdict | $title | $cells |"
  done <<< "$scenarios"
fi

if [ "$failed" != 0 ] || [ "$gradle_status" != 0 ]; then
  echo "FAIL (gradle exit $gradle_status)" >&2
  exit 1
fi
echo "ALL PASS"
