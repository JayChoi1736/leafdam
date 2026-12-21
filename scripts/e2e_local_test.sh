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

failures=0
# check <case> <exit> <line> <report> <entry>...: E2E_SOURCES is the fixture unless sources="" (repository).
check() {
  local name=$1 want_exit=$2 want_line=$3 xml=$4 out code=0 all_pass=0 want_all_pass=0
  shift 4
  out=$(E2E_REPORT=$xml E2E_SOURCES=${sources-$tmp/src} "$root/scripts/e2e_local.sh" "$@" 2>&1) || code=$?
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
sources="" check "QA reproduction: 1 of AccountSwitchTest's 4 tests ran" 1 "AccountSwitchTest: missing (1/4)" \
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

if [ "$failures" != 0 ]; then
  echo "$failures case(s) failed"
  exit 1
fi
echo "all cases passed"
