# #100 — isolated production-route acceptance (draft, not executed)

This opt-in test starts the real MainActivity using debug APKs built from the ordinary production code and the real DI graph, with explicit blank cloud/auth properties for the isolated lab. It does not claim byte identity with the usual CI debug APK.
It must never be run on a phone, reused emulator, cloud-configured build, or data set belonging to a person.
It rejects a non-debug package, non-API34 emulator, active network, configured Firebase/Supabase/OAuth,
existing financial data/non-pristine wallet, or already-completed welcome. It does not erase/replace
a database. The test data is created using actual UI controls; direct SQL is read-only verification.

## Dedicated execution (only after #80 and dependent financial integration)

- One new disposable Google APIs API34 x86_64 emulator per combination; no device/user accounts.
- Build and pin Full and Play debug and test APK checksums once from the final combined commit.
  Use the same flavor APK bytes across settings combinations; do not install over an existing app.
- No google-services.json, signing.properties, remote keys/production configuration, or secrets.
  Both the default-test and opt-in-test builds use explicit blank Gradle properties
  `-Pnotepay.webClientId= -Pnotepay.supabaseUrl= -Pnotepay.supabaseAnonKey=` to override
  project defaults. Pin the app APK from this same isolated configuration and require
  byte identity across both lab builds. Do not change normal build defaults.
  Disconnect the emulator network before installing/starting the app; the test asserts this.
  Keep the CI host online for Gradle; do not let a second attached device receive the test.
- Set **real** system font scale to 1.3 or 2.0 and the animation duration scale to 0 or 1
  before invocation. Run light/130%, light/200%, dark/130%, dark/200%; cover animation
  scales 0 and 1 on both flavors. Font/configuration and animation scale are asserted in the test.
- Dedicated Gradle invocation (replace the flavor and settings when selecting each new emulator):

      ./gradlew :app:connectedFullDebugAndroidTest \
        -Pnotepay.webClientId= -Pnotepay.supabaseUrl= -Pnotepay.supabaseAnonKey= \
        -Pnotepay.qa.productionJourney=true \
        -Pandroid.testInstrumentationRunnerArguments.class=com.notepay.journey.ProductionLedgerJourneyTest#homeSaveStatsSettingsBillSplitDebtorAndReopen \
        -Pandroid.testInstrumentationRunnerArguments.notepayJourney=fresh-offline-api34 \
        -Pandroid.testInstrumentationRunnerArguments.journeyTheme=light \
        -Pandroid.testInstrumentationRunnerArguments.journeyFontScale=1.3 \
        -Pandroid.testInstrumentationRunnerArguments.journeyAnimationScale=0

  If installing pinned APKs instead, use the ordinary AndroidJUnitRunner and the same argument
  names/values with explicit -e class ... and -e notepayJourney ...; inspect raw instrumentation
  outcomes. For Gradle, collect exact flavor JUnit XML, including class/method, failures and skips.
  **Require one executed/passed test, zero skipped, zero failures/errors for every selected configuration**.
  The lab source is absent from the ordinary instrumentation APK, not skipped. Omitting the
  required instrumentation argument fails. Run exactly one named method per disposable emulator.
  For the #143 keyboard history route select `#debtorHistoryKeyboardDeletesOnlySelectedUnlinkedRow`
  at real 320dp width (640×1280px, density 320), font 2.0, animator 0, light theme.
  The method verifies a real reconciled row plus two independent ordinary history rows, natural
  Tab/Enter actions, cancel and return focus, selected-ID deletion, persisted unchanged income and
  receipt rows, no foreign-key violations, and no Delete on the visible linked row.
- Tear down the disposable emulator after collecting sanitized logs/screenshots. Do not reuse the
  financial fixture database or clear any person's app data.

## Evidence, expected behavior and limitations

- Home → actual add transaction category/keypad/note/save → one 90,000 VND expense in Room,
  LOCAL_ONLY, no deleted/transfer/extra rows; Stats actual total; Appearance selected mode and
  seasonal switch through real DataStore.
- BillSplit actual two 30,000 VND shares against the saved transaction, then actual DebtorDetail
  and cash settlement: first paid, second remains unpaid, no extra income/duplicate records,
  no foreign-key violations. Observe single settlement feedback, natural dismissal and no replay
  on STOP/RESUME. Read via independently opened, read-only SQLite connection and relaunch MainActivity.
- No real external calls intended; blank config plus disconnected emulator are required. No real
  user data, backed-up database, production credentials, provider or production migration.
- This is a candidate integration test, **uncompiled and unrun** until the exact final branch is built.
  The first dedicated run may expose real product UI issues (including clipping or hidden controls),
  or harness limitations. Do not loosen the test/guard just to obtain a green result.
- This tests an Activity close/relaunch, not process death. Cash settlement is not transfer reconciliation;
  retain the separate #103 reconciliation, #139 idempotency and #164 debt-creation acceptance.
  Existing #111 viewport tests supplement, not replace, visual layout verification.
- Font and animation scale are measured starting conditions, not live setting mutation or proof of
  rendering smoothness. Still requires actual TalkBack/Switch Access, screenshots/visual clipping and
  system insets at specified font scales, live Remove Animations change during resume, and
  true multi-window/physical-device acceptance. Do not close #100 based on this test alone.
