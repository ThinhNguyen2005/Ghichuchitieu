# Internal distribution and stop-rollout rehearsal (#127)

**Status: offline synthetic rehearsal only. NO-GO for actual distribution.** No production credentials, signed APK, releases, tags, uploads, tester invitations, Firebase or Play changes are used. This runbook complements #125 operational incident response; #110 is the release-security/R8 gate, #133 the Android 16 KiB verification, and #116 the runtime/data acceptance gate. It does not replace them or modify `android-release.yml`.

## Recorded baseline and release boundary

Checked source at main `1f714d12d605c7f0775c38ffe4938391720900a1`. The current `.github/workflows/android-release.yml` runs **on a `v*` tag push**, requests `contents: write` in its release job, validates stable tag format, decodes release signing and Firebase files, builds signed Full APK, Play APK and Play AAB, checks APK metadata and signatures, publishes both APKs/`SHA256SUMS.txt` to GitHub and uploads AAB/mappings to CI artifacts for 30 days. The stage is not a dry-run and must not be invoked in this exercise. Its messages claim AAB metadata verification but the shown checks only inspect APK badging. The certificate gate rejects Android Debug subject but does not pin the expected signing certificate; AAB signature, independently verified provenance, all-artifact checksums and mapping access boundary need explicit release gates. GitHub Actions artifact retention is not a confidentiality boundary. No Play/Firebase publishing integration exists here; do not infer distribution availability from build success.

| Artifact | Package | Version name | Destination after approval |
|---|---|---|---|
| Full release APK | `com.notepay.full` | `X.Y.Z-full` | Controlled sideload / approved GitHub release, with banking notification capture only here |
| Play release APK | `com.notepay` | `X.Y.Z` | Optional direct GitHub distribution only if update signing compatibility is explicitly established |
| Play release AAB | `com.notepay` | `X.Y.Z` | Play internal → closed → staged production; not an installable APK |
| Full/Play R8 mappings | private | exact artifact/commit | restricted crash-symbolication archive only; never public release attachments |

Direct Play package APK signing may differ from the Google Play app-signing key when Play App Signing is enabled. Do not recommend switching channels or uninstalling to work around a signer mismatch. Verify the existing signer/authorized lineage and package on each installed-channel upgrade. AAB upload certificate and Play-distributed APK app-signing certificate have different roles. [Android app signing](https://developer.android.com/studio/publish/app-signing).

## Gate before allowing any actual release

Owner assigns release engineer and independent QA reviewer; if roles are unavailable, remain NO-GO. Prepare separate protected verification and delivery jobs, release-environment approvals and minimum privileges; verification jobs receive no publishing token, release key or provider secrets for PRs. Future authorized signing uses ephemeral runner, protected secrets, no output or artifact containing key material. No tag push or `android-release.yml` run as a test; fix/evaluate gate shortcomings in separate changes with owner approval first.

Record exact candidate main SHA and stable tag proposal (not pushed), versionCode `major × 1,000,000 + minor × 1000 + patch`, and actual highest previously distributed versionCode per package/channel including Play tracks and halted releases. New candidate must be higher than all relevant prior codes; minor/patch < 1000; code 1..2,100,000,000. [Android versioning](https://developer.android.com/studio/publish/versioning). Failed or halted releases consume their used codes; never reuse a code or retag/rewrite an existing release.

Require exact-SHA CI success for static/lint, Full/Play compile/unit and minimum required emulator controls; resolve #110 R8/unsigned audit, #133 page size and #116 acceptance against candidate. Record verified tool versions, workflow run ID, artifact build SHA, exact artifact package/version, SHA-256, certificate digest/approved lineage, R8 mapping checksum and restricted archive locator. Recheck candidate identity after any rebuild or code change. Confirm all artifacts and only approved public attachments; checksum manifest includes AAB separately in private evidence. Candidate files remain immutable once accepted.

Actual inspection commands below are requirements for a future authorized release job, **not commands run by this rehearsal**. Use an isolated workspace with paths under control and compare against independently recorded expected results:

```sh
# APK manifest metadata, schemes and actual signer SHA-256
"$AAPT" dump badging "$FULL_APK"
"$AAPT" dump badging "$PLAY_APK"
"$APKSIGNER" verify --verbose --print-certs "$FULL_APK"
"$APKSIGNER" verify --verbose --print-certs "$PLAY_APK"
# AAB archive validity, base manifest/package and JAR signature; compare signer to approved upload cert
java -jar "$BUNDLETOOL" validate --bundle="$PLAY_AAB"
java -jar "$BUNDLETOOL" dump manifest --bundle="$PLAY_AAB" --module=base
jarsigner -verify -strict -certs "$PLAY_AAB"
keytool -printcert -jarfile "$PLAY_AAB"
sha256sum "$FULL_APK" "$PLAY_APK" "$PLAY_AAB" "$FULL_MAPPING" "$PLAY_MAPPING"
```

Use trusted/pinned expected certificate fingerprints or authorized signing lineage from existing installations/console, not a CN string or a self-reported metadata fixture. Validate APK schemes suitable for supported Android versions, Play app-signing generated APKs separately, non-debug/release manifest, notification listener absent from Play, 16 KiB ELF/ZIP gate and R8 mapping access. Keep mapping bytes, debug traces and user/financial data out of reports. Confirm `jarsigner -strict` trust policy (Android upload certificates may be self-signed; never ignore signature integrity errors). No claimed proof of Android signature verification from synthetic metadata.

Test using actual prior signed build and candidate signed build with isolated fake accounts/data and compatible signer, never an uninstall/reinstall substitute. Cover lowest supported schema versions, latest shipped version → candidate, candidate installed schema → higher-version hotfix on Full/Play, fresh install, interrupted migration, backup restore and preserved transaction/wallet/debt counts and exact amounts. No destructive fallbacks, database downgrade or automatic data deletion. If schema cannot be reopened by old source, forward-fix migrations instead of reverting old schema code. Test actual server compatibility in isolated local/staging environment only. No production DB, account or credentials in rehearsal.

## Approved promotion checklist (future)

1. **Internal**: owner approves exact candidate/SHA and access-limited testers. For Play use internal test track; for Full use separately authorized sideload/internal mechanism. Check installed version/package/signer, fresh + non-destructive upgrade, offline entry/restore, permissions/API, privacy and financial invariants. QA records evidence and failures. No direct distribution on GitHub tag from this rehearsal.
2. **Closed**: QA signs internal results, owner approves promotion of unchanged verified artifact. Use named cohort and planned observation period (proposed at least 48h), record denominator and crash/ANR/runtime/feedback. If evidence volume is too small, extend observation or stay NO-GO. Do not equate empty dashboards with health.
3. **Staged**: only for eligible Play app updates after release eligibility, policy/data safety and initial rollout requirements are met. Propose owner-approved 5% → 25% → 50% → 100% with ≥24h observation each, more if telemetry sparse. Stop at any failed gate; exact same AAB and version, separate release and QA approvals at each promotion. This is a proposal, not a store setting. Google states initial app publication is not eligible for staged rollout; plan its launch separately. [Play rollout guidance](https://support.google.com/googleplay/android-developer/answer/6346149).

## Stop decision and recovery

- Immediate stop at any confirmed data loss, incorrect financial balances, account/privacy leak, invalid signature, provenance/checksum mismatch, failed migration/upgrade, crash-on-start or broken essential offline journey. Any credible P0/P1 report or uncertain integrity stays blocked until triage; don't wait for telemetry threshold. No further cohort expansion without owner + QA approval.
- Proposed quantitative alarms: crash-free sessions drop >1 percentage point vs same flavor/recent comparable baseline; ANR rate >2× baseline; login/DB startup failure regression >1 percentage point. Require ≥100 comparable sessions per cohort before interpreting those thresholds, otherwise stay in observe/NO-GO; one critical failure still stops immediately. Confirm actual telemetry definitions, reporting lag and baseline before activation. Degraded or unavailable telemetry = no promotion.
- Release engineer stops promotion, marks candidate blocked in incident register, captures SHA/version/track/time, affected scope, verified signals and owner before recovery; coordinate #125 response. For Play staged track use authorized **Halt rollout**, then check console result. Users who already received version may remain on it; [Play documentation](https://support.google.com/googleplay/android-developer/answer/6346149). Internal track halting may be unavailable; stop further promotion/new tester access where supported, and issue a higher-version fix. Direct GitHub/sideload cannot retract files already downloaded: warn authorized recipients, remove discoverability only with separate explicit approval and retain immutable provenance; distribute corrected build after verification. No deletion/replacement of an immutable GitHub release.
- Prefer forward hotfix from last known safe behavior with a **higher** versionCode than all already issued affected builds. Check both pre-candidate and affected installed schema, account/session state, migration and restore. Confirm signing continuity. No old APK downgrade or uninstall/data clear as routine rollback. Resume only with owner and independent QA approval and documented root cause/mitigation; rerun gates on hotfix commit, restart internal cohort. Preserve evidence and data; never deploy speculative database rollback.

## Safe executable rehearsal

```sh
python3 -B -m unittest discover -s scripts -p 'test_rehearse_distribution.py' -v
python3 -B scripts/rehearse_distribution.py
```

The scripts create explicitly non-Android `.fixture` bytes in a temporary directory, compute/compare **actual SHA-256** and assert package/version/provenance, simulated signer roles, simulated mapping privacy, synthetic gates, stage ordering, approval, halt and monotonic schema-aware hotfix. Their signer/CI/schema inputs are fictional, not cryptographic/native/device verification. CI `.github/workflows/distribution-rehearsal.yml` invokes only these commands on relevant PR changes. `contents: read`, checkout `persist-credentials: false`, no secrets, upload, release/tag creation, dispatch, provider or Play track client. Neither script contains network calls or arbitrary real-artifact CLI options; no real APK/AAB or test account is collected.

All 11 local tests passed. The dry-run advanced internal → closed → staged, halted on a bad signal, and started hotfix `v1.2.4` in internal. Every forward promotion rechecks the approved SHA-256 for all artifacts and private mappings. Changed, missing, or unreadable fixtures halt the candidate and preserve the highest versionCode for recovery with an approved higher version. Tests also reject wrong package/signer/version metadata, stale CI/commit, missing gates, mapping exposure, reuse/downgrade, skipped stage/approval and unsafe installed schema. The synthetic CI check must pass on the proposed change's exact commit. No claim of signed build, actual AAB/APK signature, production artifact provenance, authorized release environment, actual Play/Firebase release or device upgrade. Keep #127 open until owner agrees rehearsal scope is met; actual distribution activation is separate authorization.
