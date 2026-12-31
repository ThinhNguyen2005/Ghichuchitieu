#!/usr/bin/env bash
set -euo pipefail

mode="${1:?prepare or run}"
flavor="${2:?Full or Play}"
case "$flavor" in
    Full) pkg=com.notepay.full.debug ;;
    Play) pkg=com.notepay.debug ;;
    *) exit 2 ;;
esac
lower="${flavor,,}"
evidence="$RUNNER_TEMP/notepay-history-$flavor"
mkdir -p "$evidence"
verifier=.github/qa/verify-production-journey.py

if [[ "$mode" == prepare ]]; then
    for forbidden in app/signing.properties app/release.keystore app/google-services.json local.properties; do
        [[ ! -e "$forbidden" && ! -L "$forbidden" ]] || { echo "Unexpected local signing or cloud configuration"; exit 1; }
    done
    git rev-parse HEAD | tee "$evidence/commit.txt"
    # The project has an OAuth client property by default. Explicitly override
    # all cloud/auth config for both lab builds, without changing normal CI.
    isolated_gradle_args=(
        "-Pnotepay.webClientId="
        "-Pnotepay.supabaseUrl="
        "-Pnotepay.supabaseAnonKey="
        "-Pnotepay.qa.disableSmartReceiptFallback=true"
    )
    bash gradlew --no-configuration-cache --no-build-cache --max-workers=2 \
        "${isolated_gradle_args[@]}" \
        ":app:assemble${flavor}Debug" ":app:assemble${flavor}DebugAndroidTest"
    app="app/build/outputs/apk/$lower/debug/app-$lower-debug.apk"
    testapk="app/build/outputs/apk/androidTest/$lower/debug/app-$lower-debug-androidTest.apk"
    test -s "$app"
    test -s "$testapk"
    cp "$app" "$evidence/app-pinned.apk"
    cp "$testapk" "$evidence/test-default.apk"
    python3 "$verifier" dex "$evidence/test-default.apk" absent | tee "$evidence/default-dex.txt"

    bash gradlew --no-configuration-cache --no-build-cache --max-workers=2 \
        "${isolated_gradle_args[@]}" \
        -Pnotepay.qa.productionJourney=true ":app:assemble${flavor}DebugAndroidTest"
    test -s "$testapk"
    cp "$testapk" "$evidence/test-lab.apk"
    cmp "$app" "$evidence/app-pinned.apk"
    python3 "$verifier" dex "$evidence/test-lab.apk" present | tee "$evidence/lab-dex.txt"

    sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
    test -d "$sdk/build-tools"
    apksigner="$(find "$sdk/build-tools" -name apksigner -type f -executable -print | sort -V | tail -n 1)"
    test -x "$apksigner"
    "$apksigner" version > "$evidence/apksigner-version.txt"
    extract_signer_digest() {
        local result="$1"
        local pattern='^(Signer #1|Signer:|V2 Signer:|V2 Signer #1:?|V3\.[01] Signer:|V3\.[01] Signer #1:?) certificate SHA-256 digest: ([0-9a-fA-F]{64})$'
        local line prefix scheme candidate digest=""
        local -A seen_schemes=()
        while IFS= read -r line; do
            [[ "$line" == *" certificate SHA-256 digest:"* ]] || continue
            if ! [[ "$line" =~ $pattern ]]; then
                echo "Unsupported or malformed APK signer certificate output" >&2
                return 1
            fi
            prefix="${BASH_REMATCH[1]}"
            candidate="${BASH_REMATCH[2],,}"
            case "$prefix" in
                V2*) scheme=V2 ;;
                V3.0*) scheme=V3.0 ;;
                V3.1*) scheme=V3.1 ;;
                *) scheme=legacy ;;
            esac
            if [[ -n "${seen_schemes[$scheme]+x}" || ( -n "$digest" && "$digest" != "$candidate" ) ]]; then
                echo "Duplicate signer or different certificates across APK signature schemes" >&2
                return 1
            fi
            seen_schemes[$scheme]=1
            digest="$candidate"
        done <<< "$result"
        [[ -n "$digest" ]] || { echo "Expected one verified APK certificate digest" >&2; return 1; }
        printf '%s\n' "$digest"
    }
    cert_digest() {
        local result
        if ! result="$("$apksigner" verify --print-certs "$1")"; then
            echo "APK signature verification failed" >&2
            return 1
        fi
        extract_signer_digest "$result"
    }
    app_cert="$(cert_digest "$evidence/app-pinned.apk")"
    test_cert="$(cert_digest "$evidence/test-lab.apk")"
    [[ "$app_cert" == "$test_cert" ]]
    printf 'Pinned app and lab test certificate SHA-256: %s\n' "$app_cert" > "$evidence/apk-cert.txt"
    (cd "$evidence" && sha256sum app-pinned.apk test-default.apk test-lab.apk > apk-sha256.txt)
    exit
fi

[[ "$mode" == run ]]
mapfile -t devices < <(adb devices | awk 'NR>1 && NF {print $1 ":" $2}')
[[ ${#devices[@]} -eq 1 && ${devices[0]} =~ ^emulator-[0-9]+:device$ ]]
serial="${devices[0]%:device}"
ad() { adb -s "$serial" "$@"; }
[[ "$(ad shell getprop ro.build.version.sdk | tr -d '\r')" == 34 ]]
[[ "$(ad shell getprop ro.hardware | tr -d '\r')" =~ ^(ranchu|goldfish)$ ]]
[[ "$(ad shell getprop ro.product.name | tr -d '\r')" == sdk_gphone* ]]
# Do not clear or overwrite data on any device. Refuse existing package installation.
! ad shell pm path "$pkg" | grep -q '^package:'
! ad shell pm path "$pkg.test" | grep -q '^package:'
ad shell cmd connectivity airplane-mode enable
ad shell svc wifi disable
ad shell svc data disable
[[ "$(ad shell settings get global airplane_mode_on | tr -d '\r')" == 1 ]]

ad shell wm size 640x1280
ad shell wm density 320
ad shell settings put system font_scale 2.0
ad shell settings put global animator_duration_scale 0
ad shell settings put global transition_animation_scale 0
ad shell settings put global window_animation_scale 0
{
    ad shell wm size
    ad shell wm density
    ad shell settings get system font_scale
    ad shell settings get global animator_duration_scale
    ad shell getprop ro.build.version.sdk
} | tr -d '\r' | tee "$evidence/profile.txt"
grep -Fxq 'Override size: 640x1280' "$evidence/profile.txt"
grep -Fxq 'Override density: 320' "$evidence/profile.txt"
[[ "$(ad shell settings get system font_scale | tr -d '\r')" == 2.0 ]]
[[ "$(ad shell settings get global animator_duration_scale | tr -d '\r')" =~ ^0(\.0)?$ ]]

(cd "$evidence" && sha256sum --check apk-sha256.txt)
ad install "$evidence/app-pinned.apk"
ad install -t "$evidence/test-lab.apk"
ad shell pm list instrumentation | tr -d '\r' | tee "$evidence/instrumentation.txt"
grep -Fxq "instrumentation:$pkg.test/androidx.test.runner.AndroidJUnitRunner (target=$pkg)" "$evidence/instrumentation.txt"
target='com.notepay.journey.ProductionLedgerJourneyTest#debtorHistoryKeyboardDeletesOnlySelectedUnlinkedRow'
# Bound the one native instrumentation invocation; a hung run must fail and
# retain only the existing safe partial runner text, never turn into a pass.
timeout --signal=TERM --kill-after=15s 5m adb -s "$serial" shell am instrument -w -r -e class "$target" \
    -e notepayJourney fresh-offline-api34 \
    -e journeyTheme light -e journeyFontScale 2.0 -e journeyAnimationScale 0 \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee "$evidence/instrumentation-raw.txt"
python3 "$verifier" result "$evidence/instrumentation-raw.txt" "$target" | tee "$evidence/verified-result.txt"
