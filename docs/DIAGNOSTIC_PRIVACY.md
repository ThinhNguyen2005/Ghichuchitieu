# NotePay crash/ANR diagnostic privacy

Scope: the app-owned diagnostic paths in Full and Play, and emulator failure
artifacts. This is a local hardening step for [#116](https://github.com/ThinhNguyen2005/Ghichuchitieu/issues/116).
It is not approval to enable crash reporting.

## Inventory and data contract

| Surface | Control | Limitation |
| --- | --- | --- |
| `AppLogger` calls from app startup, auth, session decoding, navigation, AI, CSV/backup and workers | Local logcat only. Each event is a compile-time enum value. Debug builds emit all events; release emits only explicitly selected error codes. The API accepts neither free-form text nor a throwable. | Android, libraries and uncaught system traces are separate sinks. |
| Full notification listener | The event log contains only codes. Failed automatic capture or debt recording posts localized generic text, never the exception. The storage readiness gate retains its distinct fixed localized paused message. Play does not ship the listener. | Successful capture notifications follow the existing notification privacy setting; these are user-facing notifications, not diagnostics. |
| Gemini provider errors | Only HTTP status, known protocol status and finite error classifications survive; discarded provider text and JSON exception causes are not propagated. Existing localized auth/model feedback is kept. | This does not change the separately opted-in AI request itself. |
| Backup import/export failures | User feedback is a localized fixed message and diagnostics are codes, rather than file paths, provider errors or decoded data. | This does not change backup contents. |
| CI API 34 emulator failure artifacts | The standard and both targeted adaptive viewport runs retain their prior verification; on failure, logcat is streamed directly to a reducer. Only recognized NotePay codes and counts are stored/uploaded, no time, PID, free text or raw logcat. Only validated connected-test JUnit XML is staged byte-for-byte; AGP per-test logcat, binary/device reports, HTML and other extras are never uploaded through that path. Failure screenshots and JUnit reports are separate, synthetic-fixture-only artifacts. | CI screenshots, Gradle/test output and JUnit failure detail are not generally content-redacted. Never run this artifact-capturing workflow with real accounts/data. |
| Breadcrumbs / remote crash reporting | No Crashlytics SDK, crash sender, crash spool or breadcrumbs added; no project or config changes. | The OS can retain its own crash/ANR data; app-level logging cannot sanitize it. |

Never add user notes, amounts, balances, names, wallet/account identifiers, OCR,
notification text, email, credentials, URI/query parameters or raw exception
messages to diagnostic events. CI identity comes from the run's known SHA and
flavor/API metadata, not arbitrary fields in the log. Sync retry-error
persistence and legacy rows are a separate path, not protected by this artifact
filter.

## Evidence and outstanding acceptance

- `python3 -m unittest discover -s scripts -p 'test_notepay_ci_diagnostics.py'`
  checks exact allowlisting, system/foreign tag rejection, injected suffixes,
  missing/malformed allowlists and zero input.
- Before each API 34 instrumentation matrix, the emulator emits one approved synthetic code,
  one code with a synthetic suffix, and one foreign-tag code. The failure reducer reads
  actual filtered logcat; the stream first proves all three synthetic records arrived exactly once.
  It then requires one accepted code and at least two omissions, and deletes
  the temporary report; this is not an induced crash or ANR.
- `scripts/stage_notepay_junit.py` validates exact profile directories and TEST XML
  names, actual testcase/failure/error/skip counts, rejects symlinks, embedded output streams,
  raw-logcat-shaped text and known diagnostic negative markers. UTF-8 only (normal XML declaration/BOM allowed);
  hidden XML comments, processing instructions and document types are rejected before parsing. Limits:
  4 MiB per XML, 24 MiB overall and at most 64 report files. It copies the unmodified XML
  bytes only, verifies the staged file set and byte identity, and suppresses upload if validation
  fails. On failed instrumentation, available valid XML remains eligible; the original CI
  failure is not overridden. No AGP per-test logcat, HTML, PB, TXT or LOG files are uploaded.
- The Android unit suites include `BackupRestorePrivacyTest`,
  `CloudGeminiAdvisorTest` and Full-only
  `NotePayNotificationListenerServiceTest` marker cases. Markers are entirely
  synthetic. Robolectric exercises app handlers with controlled failures; it is
  not an Android device or a live provider test.
- `bash scripts/check_diagnostic_retrace_fixture.sh /path/to/r8.jar` is a
  standalone **JVM** smoke test for an obfuscated thrown stack, exact JAR/map
  pairing, line-number retrace and altered-map rejection. It does not certify
  any Android APK, forced ANR, release package or official report ingestion.

Do not close #116 on local/CI evidence alone. An optional crash SDK pilot needs
an explicitly approved isolated internal application and Firebase project,
never production credentials or real data. Before any rollout:

1. Build paired Full/Play baseline and pilot from one commit with the same
   toolchain. Record APK size deltas and cold-start median/tail on the same
   device over repeated launches. No app startup/APK measurement is claimed
   for this local change and no SDK dependency was added.
2. Keep automatic collection disabled in the pilot manifest. Verify first-run
   default-off, opted-in one-shot synthetic submission, opt-out plus deletion
   of unsent reports, offline then reconnect behavior, no background upload
   while opted out, and an independent kill switch. Do not assume opt-out
   deletes reports already uploaded. No analytics breadcrumbs or user IDs.
3. Exercise a controlled app crash and foreground ANR in the isolated build.
   Inspect captured envelopes and the receiving console for synthetic markers
   across all forbidden data categories. A logger wrapper alone does not
   sanitize automatic exception messages, causes, threads or SDK metadata.
4. Pair the APK and private R8 map by build SHA, variant and digests. Verify a
   correct-build report retraces to the actual monitored method/line and reject
   a mismatched pair. Never publish internal mappings or raw trace artifacts.
5. Check actual device/OS behavior, offline tests and release packaging
   independently before enabling collection. No remote payload, Android ANR,
   app release R8 map, device startup or opt-out test is claimed here.

References: [Firebase collection controls](https://firebase.google.com/docs/crashlytics/android/customize-crash-reports),
[Crashlytics unsent-report API](https://firebase.google.com/docs/reference/android/com/google/firebase/crashlytics/FirebaseCrashlytics),
[Android ANRs](https://developer.android.com/topic/performance/vitals/anr),
[Android R8 retrace](https://developer.android.com/tools/retrace),
[OWASP Android log exposure test](https://mas.owasp.org/MASTG/tests/android/MASVS-STORAGE/MASTG-TEST-0203/).
