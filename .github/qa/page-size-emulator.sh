#!/usr/bin/env bash
set -euo pipefail

page_size="$(adb shell getconf PAGE_SIZE | tr -d '\r')"
echo "Guest PAGE_SIZE=$page_size"
printf 'Guest PAGE_SIZE=%s\n' "$page_size" > "$RUNNER_TEMP/notepay-16k-guest.txt"
test "$page_size" = 16384 || { echo "::error::Guest is not using 16 KiB pages"; exit 1; }

for variant in Full Play; do
  ./gradlew --max-workers=2 ":app:connected${variant}DebugAndroidTest" \
    -Pandroid.testInstrumentationRunnerArguments.class=com.notepay.PageSizeSmokeTest \
    -Pandroid.testInstrumentationRunnerArguments.expectedPageSize=16384
  python3 scripts/verify_page_size_smoke.py \
    "app/build/outputs/androidTest-results/connected/debug/flavors/${variant,,}"
done
