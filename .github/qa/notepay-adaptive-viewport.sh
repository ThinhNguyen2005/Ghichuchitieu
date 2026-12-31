#!/usr/bin/env bash
# The normal suite needs a viewport wide enough for the 411dp canvas. Repeat
# the production BillSplit dialog against two real API 34 window configurations.
set -euo pipefail
flavor="${1:?Full or Play required}"
case "$flavor" in Full|Play) ;; *) exit 2 ;; esac
lower="${flavor,,}"
task=":app:connected${flavor}DebugAndroidTest"
result_dir="app/build/outputs/androidTest-results/connected/debug/flavors/$lower"
diagnostics="ci-diagnostics/$lower"
mkdir -p "$diagnostics"
collected="$(mktemp -d)"
old_font="$(adb shell settings get system font_scale | tr -d '\r')"
cleanup() {
    local code=$?
    trap - EXIT
    # These are disposable CI emulators. Reset the shell display overrides and
    # restore the original font setting even when configuration or tests fail.
    adb shell wm size reset || true
    adb shell wm density reset || true
    if [[ "$old_font" == "null" || -z "$old_font" ]]; then
        adb shell settings delete system font_scale || true
    else
        adb shell settings put system font_scale "$old_font" || true
    fi
    rm -rf "$result_dir"
    mkdir -p "$result_dir"
    if ! cp -a "$collected/." "$result_dir/"; then code=1; fi
    rm -rf "$collected"
    if (( code != 0 )); then
        adb logcat -d > "$diagnostics/logcat.txt" || true
        adb exec-out screencap -p > "$diagnostics/failure-screen.png" || true
    fi
    exit "$code"
}
trap cleanup EXIT
configure() {
    adb shell wm density 320
    adb shell wm size "$1"
    adb shell settings put system font_scale "$2"
    adb shell wm size
    adb shell wm density
    adb shell settings get system font_scale
    # The instrumentation test observes and asserts the actual Configuration after launch.
    sleep 3
}
execute_suite() {
    local profile="$1"
    shift
    rm -rf "$result_dir"
    local code=0
    ./gradlew "$task" --stacktrace "$@" || code=$?
    mkdir -p "$collected/$profile"
    if [[ -d "$result_dir" ]]; then cp -a "$result_dir/." "$collected/$profile/"; fi
    if (( code != 0 )); then exit "$code"; fi
    if ! find "$collected/$profile" -name '*.xml' -print -quit | grep -q .; then
        echo "Missing JUnit results for $profile"
        exit 1
    fi
    # Verify the independent suite before combining JUnit files. A targeted
    # success must never mask a missing/skipped baseline.
    python3 - "$collected/$profile" "$profile" <<'PYTHON'
import pathlib, sys, xml.etree.ElementTree as ET
cases = [
    case for path in pathlib.Path(sys.argv[1]).rglob("*.xml")
    for case in ET.parse(path).getroot().iter("testcase")
]
expected = "productionDialog_keepsMoneyStatusAndSaveReachableAtActualViewport"
names = [(case.get("classname", ""), case.get("name", "")) for case in cases]
assert cases, "No executed tests"
assert not any(case.find(tag) is not None for case in cases for tag in ("failure", "error", "skipped")), names
if sys.argv[2] == "standard":
    assert len(cases) >= 51, f"Expected prior 50 baseline tests plus #139 save/retry regression, got {len(cases)}"
    matrix = {name for cls, name in names if cls.endswith(".AdaptiveLargeFontMatrixTest")}
    assert len(matrix) == 7, f"Missing adaptive matrix methods: {matrix}"
    assert any(cls.endswith(".BillSplitFlowUiTest") and name == expected for cls, name in names), names
    assert any(cls.endswith(".BillSplitFlowUiTest") and name == "intentionallyEllipsizedText_isRejectedByLayoutAssertion" for cls, name in names), names
    assert any(cls.endswith(".BillSplitFlowUiTest") and name == "saveFailureKeepsEnteredAmountsAndAllowsRetry" for cls, name in names), names
else:
    assert len(cases) == 1 and names[0][1] == expected and names[0][0].endswith(".BillSplitFlowUiTest"), names
print("Executed and passed:", len(cases), sys.argv[2])
PYTHON
}
adb logcat -c || true
configure 864x1728 1.0
execute_suite standard
target='com.notepay.feature.billsplit.BillSplitFlowUiTest#productionDialog_keepsMoneyStatusAndSaveReachableAtActualViewport'
for width in 320 840; do
    height=640
    if [[ "$width" == "840" ]]; then height=1180; fi
    configure "$((width * 2))x$((height * 2))" 2.0
    execute_suite "viewport-$width" \
        "-Pandroid.testInstrumentationRunnerArguments.class=$target" \
        "-Pandroid.testInstrumentationRunnerArguments.expectedWidthDp=$width" \
        "-Pandroid.testInstrumentationRunnerArguments.expectedFontScale=2.0"
done
rm -rf "$result_dir"
