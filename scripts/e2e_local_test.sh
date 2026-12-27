#!/usr/bin/env bash
# Regression check for the verdict of scripts/e2e_local.sh without a stack or an emulator: hands it
# JUnit XML reports through E2E_REPORT and checks its exit code and the line it prints per entry.
# Exit 0 when every case gives the expected result.
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

mkdir "$tmp/src"
cat > "$tmp/src/FakeTest.kt" <<'EOF'
class FakeTest {
    @Test
    fun first() {}

    @Test
    @SdkSuppress(minSdkVersion = 33)
    fun second() {}

    @Test fun third() {}

    // @Test
    fun notATest() {}

    @TestOnly
    fun alsoNotATest() {}
}
EOF
cat > "$tmp/src/OtherTest.kt" <<'EOF'
class OtherTest {
    @Test
    fun only() {}
}
EOF

# report <name> Class#method[=skipped|=failed]...: a report shaped like the managed device's.
report() {
  local file="$tmp/$1.xml" entry test state
  shift
  {
    printf "<?xml version='1.0' encoding='UTF-8' ?>\r\n<testsuites>\r\n"
    for entry in "$@"; do
      test=${entry%%=*}
      state=${entry#"$test"}
      printf '  <testcase name="%s" classname="app.leafdam.%s" time="1.0"' "${test#*#}" "${test%%#*}"
      case "$state" in
        =skipped) printf ' >\r\n    <skipped />\r\n  </testcase>\r\n' ;;
        =failed) printf ' >\r\n    <failure message="boom">boom</failure>\r\n  </testcase>\r\n' ;;
        *) printf ' />\r\n' ;;
      esac
    done
    printf '</testsuites>\r\n'
  } > "$file"
  echo "$file"
}

# raw <name> <xml>: a report written as given.
raw() {
  printf '%s\n' "$2" > "$tmp/$1.xml"
  echo "$tmp/$1.xml"
}

failures=0
# check <case> <exit> <line> <report> <entry>...: E2E_SOURCES is the fixture unless sources="" (repository),
# E2E_ARGS is $args. SUPABASE_BIN=false: a case that reaches the stack fails instead of starting one.
check() {
  local name=$1 want_exit=$2 want_line=$3 xml=$4 out code=0 all_pass=0 want_all_pass=0
  shift 4
  out=$(E2E_REPORT=$xml E2E_SOURCES=${sources-$tmp/src} E2E_ARGS=${args-} SUPABASE_BIN=false \
    "$root/scripts/e2e_local.sh" "$@" 2>&1) || code=$?
  if printf '%s\n' "$out" | grep -qx 'ALL PASS'; then all_pass=1; fi
  if [ "$want_exit" = 0 ]; then want_all_pass=1; fi
  if [ "$code" = "$want_exit" ] && [ "$all_pass" = "$want_all_pass" ] && printf '%s\n' "$out" | grep -qxF "$want_line"; then
    echo "ok   $name"
  else
    echo "FAIL $name: exit $code (want $want_exit), want the line: $want_line"
    printf '%s\n' "$out" | sed 's/^/     /'
    failures=$((failures + 1))
  fi
}

all=$(report all FakeTest#first FakeTest#second FakeTest#third OtherTest#only)
check "every test of the class ran and passed" 0 "FakeTest: passed (3/3)" "$all" FakeTest
check "two classes" 0 "OtherTest: passed (1/1)" "$all" FakeTest OtherTest
check "a single test" 0 "FakeTest#second: passed (1/1)" "$all" "FakeTest#second"

# QA on 120ae9b: the class was asked for, E2E_ARGS=class=...#one narrowed the run to one test.
partial=$(report partial FakeTest#first)
check "a class with tests that did not run" 1 "FakeTest: missing (1/3)" "$partial" FakeTest
check "a single test that did not run" 1 "FakeTest#second: missing (0/1)" "$partial" "FakeTest#second"
switch_tests=$(grep -cE '^[[:space:]]*@Test([[:space:](]|$)' "$root/androidApp/src/androidTest/kotlin/app/leafdam/AccountSwitchTest.kt")
sources="" check "QA reproduction: 1 of AccountSwitchTest's tests ran" 1 "AccountSwitchTest: missing (1/$switch_tests)" \
  "$(report qa AccountSwitchTest#switchingAccountsShowsOnlyTheSignedInAccountsPlantsTodayAndHistory)" AccountSwitchTest

check "a skipped test" 1 "FakeTest: skipped (3/3)" \
  "$(report skipped FakeTest#first FakeTest#second=skipped FakeTest#third)" FakeTest
check "a failed test" 1 "FakeTest: failed (3/3)" \
  "$(report failed FakeTest#first FakeTest#second FakeTest#third=failed)" FakeTest
check "a test that ran but is not in the source" 1 "FakeTest: unlisted (3/3)" \
  "$(report unlisted FakeTest#first FakeTest#second FakeTest#third FakeTest#fourth)" FakeTest
check "a class without a source file" 1 "MissingTest: unknown (0/0)" "$all" MissingTest
check "a failed test outside the requested ones" 1 "FakeTest: passed (3/3)" \
  "$(report other FakeTest#first FakeTest#second FakeTest#third OtherTest#only=failed)" FakeTest
check "no report" 1 "no test report ($tmp/none.xml, gradle exit 0)" "$tmp/none.xml" FakeTest

# QA on 1104201: a valid report whose <failure> starts on the <testcase> line (Kanban attachment
# qa-1104201-inline-child.xml) passed. The report is read as XML, so line layout does not matter.
sources="" check "QA reproduction: a failure on the testcase's line" 1 \
  "AccountSwitchTest#switchingAccountsShowsOnlyTheSignedInAccountsPlantsTodayAndHistory: failed (1/1)" \
  "$(raw qa-inline '<?xml version="1.0" encoding="UTF-8"?>
<testsuites tests="1" failures="1" errors="0" skipped="0">
<testsuite name="app.leafdam.AccountSwitchTest" tests="1" failures="1" errors="0" skipped="0">
<testcase name="switchingAccountsShowsOnlyTheSignedInAccountsPlantsTodayAndHistory" classname="app.leafdam.AccountSwitchTest" time="1.0"><failure message="synthetic assertion">assertion failed</failure>
</testcase>
</testsuite>
</testsuites>')" "AccountSwitchTest#switchingAccountsShowsOnlyTheSignedInAccountsPlantsTodayAndHistory"
check "a whole report on one line with a skipped test" 1 "FakeTest: skipped (3/3)" \
  "$(raw one-line '<testsuites><testsuite name="app.leafdam.FakeTest" tests="3" failures="0" errors="0" skipped="1"><testcase name="first" classname="app.leafdam.FakeTest"/><testcase name="second" classname="app.leafdam.FakeTest"><skipped/></testcase><testcase name="third" classname="app.leafdam.FakeTest"></testcase></testsuite></testsuites>')" \
  FakeTest
check "a failure whose text holds a testcase tag" 1 "FakeTest#first: failed (1/1)" \
  "$(raw cdata '<testsuites><testsuite name="app.leafdam.FakeTest" tests="1" failures="1">
<testcase name="first" classname="app.leafdam.FakeTest"><failure><![CDATA[expected
<testcase name="first" classname="app.leafdam.FakeTest" />
]]></failure></testcase>
</testsuite></testsuites>')" "FakeTest#first"
check "a report that is not XML" 1 "report rejected: not readable as XML" \
  "$(raw cut '<testsuites><testsuite name="app.leafdam.FakeTest"><testcase name="first" classname="app.leafdam.FakeTest" />')" \
  "FakeTest#first"
check "a suite that counts a failure its test cases do not have" 1 \
  "report rejected: app.leafdam.FakeTest says failures=\"1\", its test cases 0" \
  "$(raw counts '<testsuites><testsuite name="app.leafdam.FakeTest" tests="1" failures="1"><testcase name="first" classname="app.leafdam.FakeTest" /></testsuite></testsuites>')" \
  "FakeTest#first"
check "an error outside a test case" 1 "report rejected: an <error> outside a test case" \
  "$(raw crash '<testsuites><testsuite name="app.leafdam.FakeTest" tests="1"><testcase name="first" classname="app.leafdam.FakeTest" /><error message="Process crashed." /></testsuite></testsuites>')" \
  "FakeTest#first"
check "a result element the verdict does not know" 1 "report rejected: FakeTest#first has a <flakyFailure>" \
  "$(raw flaky '<testsuites><testsuite name="app.leafdam.FakeTest" tests="1"><testcase name="first" classname="app.leafdam.FakeTest"><flakyFailure /></testcase></testsuite></testsuites>')" \
  "FakeTest#first"

# QA on 1104201: E2E_ARGS=log=true made the runner report every test as passed without running it.
# E2E_ARGS takes only the arguments the tests read; the runner's own (log, class, size, ...) are refused.
refused="(only legacyEmail, legacyPassword, legacyPath)"
args="log=true" check "QA reproduction: the runner's log-only mode" 1 \
  "E2E_ARGS: log=true is not a test argument $refused" "$all" FakeTest
args="class=app.leafdam.FakeTest#first" check "narrowing the run through E2E_ARGS" 1 \
  "E2E_ARGS: class=app.leafdam.FakeTest#first is not a test argument $refused" "$all" FakeTest
args="legacyEmail=a@example.com legacyPath=u/p.jpg" check "the photo upgrade's arguments" 0 \
  "FakeTest: passed (3/3)" "$all" FakeTest

check "an empty test name" 1 "not a test: '' (Class or Class#method)" "$all" ""
check "two classes in one argument" 1 "not a test: 'FakeTest,OtherTest' (Class or Class#method)" \
  "$all" "FakeTest,OtherTest"
check "fixture sources on a real run" 1 "E2E_SOURCES only applies with E2E_REPORT" "" FakeTest

if [ "$failures" != 0 ]; then
  echo "$failures case(s) failed"
  exit 1
fi
echo "all cases passed"
