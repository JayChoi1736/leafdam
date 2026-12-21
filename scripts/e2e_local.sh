#!/usr/bin/env bash
# The app on an emulator against the running local Supabase: every class named on the command line,
# or by default every *LocalSupabaseTest class (AuthLocalSupabaseTest: docs/auth-client.md,
# docs/account-partition.md; SyncLocalSupabaseTest: docs/sync-push.md; PullLocalSupabaseTest: docs/sync-pull.md;
# ConflictLocalSupabaseTest, DeleteConflictLocalSupabaseTest: docs/sync-conflicts.md; PhotoLocalSupabaseTest: docs/photo-storage.md;
# WithdrawalLocalSupabaseTest: docs/withdrawal.md).
#
# Needs `supabase start` first, JDK 17+ and an Android SDK (ANDROID_HOME). The stack's URL and public
# anon key go to the build through environment variables only; nothing is written to the repository.
# SUPABASE_BIN picks the CLI, SUPABASE_WORKDIR a stack started from another directory. E2E_ARGS adds
# instrumentation arguments as space-separated key=value pairs (scripts/supabase_photo_upgrade_e2e.py --app).
# Exits non-zero when a class fails or did not run (a skipped test is a failure here).
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
supabase=${SUPABASE_BIN:-$(command -v supabase || echo "$HOME/.local/bin/supabase")}
workdir=${SUPABASE_WORKDIR:-$root}

if [ "$#" -gt 0 ]; then
  classes=("$@")
else
  classes=()
  for file in "$root"/androidApp/src/androidTest/kotlin/app/leafdam/*LocalSupabaseTest.kt; do
    classes+=("$(basename "$file" .kt)")
  done
fi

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

filter=$(printf 'app.leafdam.%s,' "${classes[@]}")
extra=()
for arg in ${E2E_ARGS:-}; do
  extra+=("-Pandroid.testInstrumentationRunnerArguments.$arg")
done
results="$root/androidApp/build/outputs/androidTest-results/managedDevice/debug/api34"
rm -rf "$results"
cd "$root"
./gradlew :androidApp:api34DebugAndroidTest --no-daemon \
  "-Pandroid.testInstrumentationRunnerArguments.class=${filter%,}" \
  "-Pandroid.testInstrumentationRunnerArguments.mailpitUrl=$(emulator_host "$mailpit")" \
  ${extra[@]+"${extra[@]}"}

report=$(find "$results" -name 'TEST-*.xml' | head -n 1)
if [ -z "$report" ]; then
  echo "no test report under $results" >&2
  exit 1
fi
failed=0
for class in "${classes[@]}"; do
  suite=$(grep -o "<testsuite name=\"app.leafdam.$class\"[^>]*>" "$report" || true)
  count() { printf '%s' "$suite" | sed -n "s/.* $1=\"\([0-9]*\)\".*/\1/p"; }
  echo "$class: tests=$(count tests) skipped=$(count skipped) failures=$(count failures) errors=$(count errors)"
  if [ -z "$suite" ] || [ "$(count tests)" -lt 1 ] || [ "$(count skipped)" != 0 ] || [ "$(count failures)" != 0 ] || [ "$(count errors)" != 0 ]; then
    failed=1
  fi
done
if [ "$failed" != 0 ]; then
  echo "FAIL" >&2
  exit 1
fi
echo "ALL PASS"
