# Compiled release manifest verification (#98)

This check is limited to unsigned Full/Play APKs and the unsigned Play AAB. The existing
signature, identity, R8/build and archive-integrity checks remain required. It never
uses a release keystore, uploads raw manifests, publishes an APK/AAB, or changes production.

## Reviewed manifest policy

The guard uses the official [APK Analyzer `manifest print`](https://developer.android.com/tools/apkanalyzer)
and [bundletool `dump manifest` / `dump resources`](https://github.com/google/bundletool/tree/1.18.2)
outputs, not source manifests or an arbitrary prefix allowlist. If the installed decoder,
resource metadata, declared module layout, boolean values, filtered components or
resource references cannot be determined, the workflow fails rather than marking the
artifact verified.

The exact declared exported component set is 10 for Play and 11 for Full:

| Reviewed class or class group (all three widgets explicitly enumerated in code) | Export condition |
| --- | --- |
| `com.notepay.MainActivity` | Both, MAIN/LAUNCHER only |
| `com.notepay.core.platform.widget.QuickActionWidgetReceiver`, `SpentGlanceWidgetReceiver`, `DailyPulseWidgetReceiver` | Both, APPWIDGET_UPDATE only |
| `com.notepay.service.NotePayNotificationListenerService` | Full only, BIND_NOTIFICATION_LISTENER_SERVICE, exact listener action; action receiver is private |
| `androidx.work.impl.background.systemjob.SystemJobService` | Both, BIND_JOB_SERVICE, no intent filters |
| `androidx.work.impl.diagnostics.DiagnosticsReceiver` | Both, DUMP permission, REQUEST_DIAGNOSTICS action only |
| `androidx.profileinstaller.ProfileInstallReceiver` | Both, DUMP permission, four exact individual profile installer actions |
| `com.google.android.gms.auth.api.signin.RevocationBoundService` | Both, exact REVOCATION_NOTIFICATION permission, visible to instant apps, no filters |
| `com.google.firebase.auth.internal.GenericIdpActivity`, `RecaptchaActivity` | Both, exact VIEW/DEFAULT/BROWSABLE, host firebase.auth, path /; respective schemes genericidp and recaptcha |

The app-owned declarations come from the reviewed app manifests. For the dependency
declarations, the current selected runtime graph was checked against public upstream
AAR manifest bytes (the list below is not blanket artifact-integrity verification):

- `androidx.work:work-runtime:2.12.0` SHA-256 `a967c776d2c2ff9a7a541679d2fb51cefdc78d4010fcf68f3fdd4c57c29e89dc`.
- `androidx.profileinstaller:profileinstaller:1.4.1` SHA-256 `b519f9317ded1e2c1c2993038c0692e30da326ca99097d9331ff2d3a5861a428`.
- `com.google.android.gms:play-services-auth:21.1.1` SHA-256 `d73155e83e97875e93634ca9fd27d0159e2218f3347c53aeaaf0faa2efaa280f`.
- `com.google.firebase:firebase-auth:23.2.0` SHA-256 `4c13f0fb00c37afb66e4cbc75d68a80ad2d73d67a7e85b0da49580a821bb0c39`.

An exported component is reviewed even when disabled, because its state can change.
The guard checks explicit exported settings for filtered components, exact permissions,
intent-filter structure and instant-app visibility. It rejects unexpected/missing
components, aliases, any exported provider, provider authority changes or unexpected
URI grants. A single base module is expected for the Play AAB; a new feature module
requires explicit review, not silently ignoring its manifest.

The decoded application must set allowBackup and usesCleartextTraffic to false, remain
non-debuggable/non-testOnly, avoid unreviewed network-security or backup agent overrides,
and refer to the actual compiled XML resource entries for backup_rules and
data_extraction_rules. FileProvider must be private, have exactly the variant package's
.fileprovider authority, URI grants enabled, no unreviewed grant/path-permission subnodes,
and exactly the reviewed FILE_PROVIDER_PATHS metadata resource identity. Other providers
are private, fixed variant authorities and no URI grants. Resource table name/ID mapping
uses AAPT for APK and bundletool 1.18.2 for AAB; a numeric ID alone is insufficient.

## Acceptance boundary

Local synthetic decoded-XML tests cover missing/unsafe booleans, broadened or missing
exported components, intent filters, permissions, authority/URI grants, wrong resource
references, missing decoders and extra AAB modules. They do not replace the mandatory
actual compiled-manifest check on all three unsigned artifacts. CI also compiles four
small synthetic unsigned APKs with official AAPT2: one reviewed baseline and three
separate negative controls (backup enabled, unexpected export with a reviewed package
prefix/permission, and FileProvider grant disabled). The real SDK decoder must accept
the baseline and reject each mutation for its specific expected reason; no fixture
APK or raw decoded manifest is uploaded. Resource *identity*
and source XML path/backup audits are checked; this does not claim exhaustive compiled
resource-config contents, provider code permissions, Android OS behavior, installed
runtime, or Google Play-delivered app semantics.

Re-run the binary policy on the final authorized signed release artifact before
release (use a separate signing-aware acceptance gate, not this unsigned guard).
Keep the dedicated #133 16 KiB check; align both reviews to the same final binary.
ARM64 16 KiB runtime, actual ML Kit/AICore inference, upgrade and privacy/ANR
acceptance remain independent, as do third-party distribution rights (#97).
