# Android 16 KiB release verification pilot

Tracks [#114](https://github.com/ThinhNguyen2005/Ghichuchitieu/issues/114). See
[Android 16 KB compatibility](https://developer.android.com/guide/practices/page-sizes)
and [bundletool](https://developer.android.com/tools/bundletool). This pilot does not
sign, publish, deploy, or alter an existing release.

## Evidence and limits

| Gate | Evidence | Does not prove |
| --- | --- | --- |
| APK/AAB alignment | Workflow **Android 16 KiB pilot**, artifact `notepay-16k-alignment`: commit in the build log, input SHA-256 values, native file names/ABIs and source matches, ELF LOAD segments and APK zipalign results | Runtime behavior, PT_GNU_RELRO audit, or Play-generated production delivery |
| Android runtime smoke | Artifact `notepay-16k-emulator`: Android 15 official Google APIs 16 KiB x86_64 emulator `adb shell getconf PAGE_SIZE` = `16384`, app process confirms it, three executed passes per Full/Play debug variant | ARM64 release runtime, physical device, upgradability, or ML Kit OCR inference |
| App/ML Kit smoke | Main Activity reaches RESUMED, Room's generated Wallet DAO writes and reads one synthetic row, ML Kit OCR client initializes | Production backups and migrations, cloud API calls, model download, Gemini Nano availability, or an OCR result |

The Android SDK tool is pinned to **Build-Tools 35.0.0**. bundletool **1.18.2** is verified
against the official release asset checksum and generates its normal APK set (not universal mode)
from the unsigned Play AAB, with only an ephemeral test key. The job runs actual
`zipalign -c -P 16 -v 4` for each APK and GNU `readelf -W -h -l` for its native
ELFs. An uncompressed native library in generated splits requires the bundle metadata to
request `PAGE_ALIGNMENT_16K`. ELF LOAD alignment is checked for both 64-bit Android ABIs;
32-bit is inventoried but not subject to the 16 KiB requirement. Compressed libs are not
mapped directly from the ZIP; their ELF still matters. The actual release ABI filters are
ARM64 and ARMv7; the emulator instead runs debug variants on x86_64.

The checker trusts no source-only claim of “no native code.” A successful N/A is only
reported after the actual archive inventory has zero `.so` entries. The runtime AAR/JAR
manifest gives verified same-binary source matches by SHA-256; packaging may strip symbols,
so a filename-only match is labeled candidate, not proven. An unresolved origin is visible
in the report and should be investigated against the Gradle runtime graph when any library
is present. The current source tree contains no tracked `.so`, AAR, C or C++ inputs;
transitive dependencies are assessed using the built artifacts, not that source fact.

## Review and handoff

- Verify the workflow run for the exact candidate merge commit; examine the text report for
  Full release APK, Play release APK, Play release AAB and all generated split APKs.
- Require a genuine 16 KiB emulator/device log and executed JUnit cases. Unavailable KVM,
  missing image, wrong page size, skipped or zero tests are not a runtime pass.
- Complete 16 KiB **ARM64 release** smoke and actual ML Kit OCR with a non-private synthetic
  image where available. Record device/runtime build, APK identity, Room result, and whether
  inference was exercised. A separate device with a compatible model is required to test
  any Gemini Nano path. No real account, token or receipt is needed or should be uploaded.
- For a failure, use the report's ABI/library and confirmed/candidate Maven coordinate.
  Check Android's guidance and upgrade or rebuild the offending isolated dependency; do not
  repair APK alignment after signing or bypass the gate. Re-run both gates, retain the last
  verified release as rollback target, and do not ship the failing candidate.
- Until evidence exists, record either artifact gate or runtime as **NOT RUN**. Do not close
  #114 on host fixture passes alone or on an emulator merely booting without the app checks.
