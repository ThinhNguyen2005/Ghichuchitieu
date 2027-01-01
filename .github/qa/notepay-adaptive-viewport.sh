#!/usr/bin/env bash
# The normal suite needs a viewport wide enough for the 411dp canvas. Repeat
# the production BillSplit dialog and history actions against two real API 34 window configurations.
set -euo pipefail
flavor="${1:?Full or Play required}"
case "$flavor" in Full|Play) ;; *) exit 2 ;; esac
lower="${flavor,,}"
task=":app:connected${flavor}DebugAndroidTest"
result_dir="app/build/outputs/androidTest-results/connected/debug/flavors/$lower"
diagnostics="ci-diagnostics/$lower"
mkdir -p "$diagnostics"
collected="$(mktemp -d)"
control_report=""
old_font="$(adb shell settings get system font_scale | tr -d '\r')"
verify_fixture_log_input() {
    # Check each synthetic record reached the stream, not merely that logcat returned no rows.
    # Forward only through the pipe; never print or write a raw log file.
    python3 -c '
import collections, re, sys
expected = {
    ("NotePayDiagnostic", "BACKUP_EXPORT_FAILED"),
    ("NotePayDiagnostic", "BACKUP_EXPORT_FAILED NOTEPAY_REDUCER_FIXTURE_SUFFIX"),
    ("NotePayFixture", "BACKUP_EXPORT_FAILED"),
}
seen = collections.Counter()
for line in sys.stdin:
    match = re.fullmatch(r"I/(NotePayDiagnostic|NotePayFixture)\s*\(\s*\d+\): (.*)", line.rstrip("\r\n"))
    if match and match.groups() in expected:
        seen[match.groups()] += 1
    sys.stdout.write(line)
if seen != collections.Counter({item: 1 for item in expected}):
    raise SystemExit("Synthetic log records missing or duplicated")
'
}
reduce_logcat() {
    local output="$1"
    shift
    local check_input=false
    if [[ "${1:-}" == "--verify-fixture" ]]; then
        check_input=true
        shift
    fi
    if ! adb logcat -d -v brief "$@" | {
        if [[ "$check_input" == true ]]; then verify_fixture_log_input; else cat; fi
    } | python3 scripts/notepay_ci_diagnostics.py "$output"; then
        rm -f -- "$output"
        return 1
    fi
}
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
    if [[ -n "$control_report" ]]; then rm -f -- "$control_report" || code=1; fi
    if (( code != 0 )); then
        reduce_logcat "$diagnostics/diagnostic-events.json" || true
        adb exec-out screencap -p > "$diagnostics/failure-screen.png" || true
    fi
    exit "$code"
}
trap cleanup EXIT
configure() {
    expected_size="$1"
    expected_font="$2"
    adb shell wm density 320
    adb shell wm size "$expected_size"
    adb shell settings put system font_scale "$expected_font"
    adb shell wm size
    adb shell wm density
    adb shell settings get system font_scale
    # The instrumentation test observes and asserts the actual Configuration after launch.
    sleep 3
}
assert_ready_guest() {
    local boot home_component home_package launch_status broadcast_status
    local actual_size actual_density actual_font framework_package
    boot="$(timeout 10s adb shell getprop sys.boot_completed | tr -d '\r')"
    [[ "$boot" == "1" ]] || { echo 'ERROR: Android emulator boot incomplete'; exit 1; }
    # Background package broadcasts can outlast this bounded wait. A timeout
    # is not readiness: require independent guest configuration, package
    # service and direct Home launch/focus controls below before any test.
    if timeout 30s adb shell cmd activity wait-for-broadcast-idle >/dev/null; then
        echo 'PASS: Android broadcast queue idle'
    else
        broadcast_status=$?
        if [[ "$broadcast_status" != 124 ]]; then
            echo 'ERROR: Android broadcast service query failed'
            exit 1
        fi
        echo 'WARN: Android broadcast-idle timed out; verifying actual guest readiness'
    fi
    actual_size="$(timeout 10s adb shell wm size | tr -d '\r' | sed -n 's/^Override size: //p')"
    actual_density="$(timeout 10s adb shell wm density | tr -d '\r' | sed -n 's/^Override density: //p')"
    actual_font="$(timeout 10s adb shell settings get system font_scale | tr -d '\r')"
    [[ "$actual_size" == "$expected_size" && "$actual_density" == 320 && "$actual_font" == "$expected_font" ]] ||
        { echo 'ERROR: Effective Android display/font override mismatch'; exit 1; }
    framework_package="$(timeout 10s adb shell cmd package path android | tr -d '\r')"
    [[ "$framework_package" == 'package:/system/framework/framework-res.apk' ]] ||
        { echo 'ERROR: Android framework package service unavailable'; exit 1; }
    echo 'PASS: Effective guest display/font and framework package verified'
    # Locked/unresponsive launchers can steal hardware-key focus from
    # otherwise valid Activity semantics. Never dismiss or hide a system ANR.
    home_component="$(timeout 15s adb shell cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME | tr -d '\r' | tail -n 1)"
    [[ "$home_component" =~ ^[A-Za-z0-9._]+/[A-Za-z0-9._\$]+$ ]] ||
        { echo 'ERROR: Home launcher is not resolved'; exit 1; }
    home_package="${home_component%%/*}"
    launch_status="$(timeout 30s adb shell am start -W -a android.intent.action.MAIN -c android.intent.category.HOME | tr -d '\r' | sed -n 's/^Status: //p')"
    [[ "$launch_status" == "ok" ]] || { echo 'ERROR: Home launcher did not launch cleanly'; exit 1; }
    # One Home launch only. Allow the actual asynchronous focus handoff
    # within the existing 15s budget, but only for an explicit null focus
    # or the expected launcher startup window. Never dismiss another window.
    timeout 15s python3 -c '
import re, subprocess, sys, time

def focus_state(dump, package):
    focus = [line.strip().partition("=")[2].strip() for line in dump.splitlines()
             if line.lstrip().startswith("mCurrentFocus=")]
    if len(focus) != 1:
        return "invalid"
    value = focus[0]
    if value == "null":
        return "transient"
    prefix = r"Window\{[0-9a-fA-F]+\s+u\d+\s+"
    activity = re.escape(package) + r"/[A-Za-z0-9_.$]+\}"
    if re.fullmatch(prefix + activity, value):
        return "home"
    startup = r"(?:Splash Screen|Starting) " + re.escape(package) + r"\}"
    if re.fullmatch(prefix + startup, value):
        return "transient"
    return "other"

if __name__ == "__main__":
    deadline = time.monotonic() + 14
    while time.monotonic() < deadline:
        remaining = deadline - time.monotonic()
        try:
            result = subprocess.run(
                ["adb", "shell", "dumpsys", "window"], check=True,
                capture_output=True, text=True, timeout=max(0.1, min(3, remaining)),
            )
        except (OSError, subprocess.SubprocessError):
            raise SystemExit("ERROR: Home focus query failed")
        state = focus_state(result.stdout, sys.argv[1])
        if state == "home":
            print("PASS: boot complete and responsive Home launcher owns actual focus")
            break
        if state != "transient":
            raise SystemExit("ERROR: Home focus is invalid or owned by another window")
        time.sleep(min(0.5, max(0, deadline - time.monotonic())))
    else:
        raise SystemExit("ERROR: Home focus handoff did not complete in readiness budget")
' "$home_package"
}
execute_suite() {
    local profile="$1"
    shift
    rm -rf "$result_dir"
    assert_ready_guest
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
expected = {
    "productionDialog_keepsMoneyStatusAndSaveReachableAtActualViewport",
    "productionDebtorActions_keepCardQrAndCreateDistinctAtActualViewport",
    "productionHistoryActions_keepLockedTextAndPaymentDistinctAtActualViewport",
}
names = [(case.get("classname", ""), case.get("name", "")) for case in cases]
assert cases, "No executed tests"
assert not any(case.find(tag) is not None for case in cases for tag in ("failure", "error", "skipped")), names
if sys.argv[2] == "standard":
    assert len(cases) >= 53, f"Expected prior 52 baseline tests plus adaptive history actions, got {len(cases)}"
    matrix = {name for cls, name in names if cls.endswith(".AdaptiveLargeFontMatrixTest")}
    assert len(matrix) == 7, f"Missing adaptive matrix methods: {matrix}"
    assert expected <= {name for cls, name in names if cls.endswith(".BillSplitFlowUiTest")}, names
    assert any(cls.endswith(".BillSplitFlowUiTest") and name == "intentionallyEllipsizedText_isRejectedByLayoutAssertion" for cls, name in names), names
    assert any(cls.endswith(".BillSplitFlowUiTest") and name == "saveFailureKeepsEnteredAmountsAndAllowsRetry" for cls, name in names), names
else:
    assert len(cases) == len(expected), names
    assert {name for cls, name in names if cls.endswith(".BillSplitFlowUiTest")} == expected, names
print("Executed and passed:", len(cases), sys.argv[2])
PYTHON
}
verify_reducer_control() {
    # Synthetic log entries only; the same reducer is used by failure cleanup.
    # Nothing except the reduced counts is ever written, and the control is removed.
    control_report="$(mktemp)"
    adb logcat -c
    adb shell log -p i -t NotePayDiagnostic BACKUP_EXPORT_FAILED
    adb shell log -p i -t NotePayDiagnostic BACKUP_EXPORT_FAILED NOTEPAY_REDUCER_FIXTURE_SUFFIX
    adb shell log -p i -t NotePayFixture BACKUP_EXPORT_FAILED
    reduce_logcat "$control_report" --verify-fixture NotePayDiagnostic:I NotePayFixture:I '*:S'
    python3 - "$control_report" <<'PYTHON'
import json, pathlib, sys
raw = pathlib.Path(sys.argv[1]).read_text(encoding="utf-8")
payload = json.loads(raw)
assert set(payload) == {"event_counts", "omitted_lines"}, "Unexpected reducer fields"
assert payload["event_counts"] == {"BACKUP_EXPORT_FAILED": 1}, "Expected exactly one recognized code"
assert type(payload["omitted_lines"]) is int and payload["omitted_lines"] >= 2, "Negative controls not omitted"
assert "NOTEPAY_REDUCER_FIXTURE_SUFFIX" not in raw and "NotePayFixture" not in raw, "Raw synthetic marker retained"
print("PASS: actual emulator logcat recognized exactly one approved code, omitted both negative controls")
PYTHON
    rm -f -- "$control_report"
    control_report=""
    adb logcat -c
}
verify_reducer_control
configure 864x1728 1.0
execute_suite standard \
    "-Pandroid.testInstrumentationRunnerArguments.expectedWidthDp=432" \
    "-Pandroid.testInstrumentationRunnerArguments.expectedFontScale=1.0"
target='com.notepay.feature.billsplit.BillSplitFlowUiTest#productionDialog_keepsMoneyStatusAndSaveReachableAtActualViewport,com.notepay.feature.billsplit.BillSplitFlowUiTest#productionDebtorActions_keepCardQrAndCreateDistinctAtActualViewport,com.notepay.feature.billsplit.BillSplitFlowUiTest#productionHistoryActions_keepLockedTextAndPaymentDistinctAtActualViewport'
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
