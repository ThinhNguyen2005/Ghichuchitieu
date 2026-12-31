# Android domain/data test coverage

Run the native Android Gradle Plugin reports from a clean checkout with JDK 21 (the Gradle daemon resolves the pinned JetBrains runtime),
Android SDK Platform 37 and network access to the configured repositories:

```bash
bash gradlew -Pnotepay.enableUnitTestCoverage=true --no-build-cache \
  :app:createFullDebugUnitTestCoverageReport :app:createPlayDebugUnitTestCoverageReport
for flavor in full play; do
  python3 scripts/report_unit_test_coverage.py "$flavor" "$(git rev-parse HEAD)"
done
```

The tasks run both Debug JVM suites, including Room/SQLite migration tests on
Robolectric API 34. Run from a clean checkout when recording a baseline; the
report script does not itself execute tests.

Android CI and the coverage job cache the pinned Robolectric API 34 JAR from official Maven
Central and verifies its SHA-512 before each use. If Robolectric's SDK
coordinate changes, update the shared setup action's version and checksum together. Other
Robolectric coordinates still use the standard resolver. A failed dependency
download is a failing job, never a skipped suite. Android CI's connected API 34
emulator checks remain independent, and are not represented by these numbers.

The [Android Coverage workflow](../.github/workflows/android-coverage.yml)
records the SHA, test counts and covered/total lines, branches, instructions and
classes for each flavor and layer. Its job summary and downloadable artifacts are
the baseline of record; do not copy numbers from an unrelated SHA. The raw
JaCoCo HTML/XML lives under `app/build/reports/coverage/test/<flavor>/debug/`. Ignore any
zeroes for packages outside the two instrumented layers. For baseline
denominators, the script includes checked-in Kotlin/Java files under
`com.notepay.domain` and `com.notepay.data` for the relevant source sets. KSP
generated Room/Dagger files, other packages, and test sources are excluded.

An empty/all-skipped/failed suite, missing report, wrong flavor, or missing code
execution in either layer is a failed run, not 0% coverage. The gate also checks
that the Room migration suite ran and that the production migration source has
covered lines, so a green pure-JVM subset cannot silently replace it. No
percentage threshold is enforced; thresholds should be considered separately
after comparing observed baselines. Uncovered branches and missing tests are
actionable leads, not runtime or production incident evidence.

References: [AGP coverage tasks](https://developer.android.com/studio/test/coverage-report),
[Gradle JaCoCo configuration](https://docs.gradle.org/current/userguide/jacoco_plugin.html),
and [Robolectric configuration](https://robolectric.org/configuring/).


## Initial baseline

[Coverage run 52900745226](https://github.com/ThinhNguyen2005/Ghichuchitieu/actions/runs/52900745226)
tested PR #136 merge-tree SHA `d8e05f10b792ef409de86d6d863d03865ec5b1db`.
The raw JUnit and JaCoCo XML were downloaded and recomputed from
[artifact 18303691447](https://github.com/ThinhNguyen2005/Ghichuchitieu/actions/runs/52900745226/artifacts/18303691447)
(SHA-256 `3cf4885a2570e2a03676cb01a4858654111e3ef2ab93c89d4896b46ee4238f55`).

| Variant / layer | Lines | Branches | Instructions | Classes |
| --- | ---: | ---: | ---: | ---: |
| Full Debug / domain | 3691/4108 (89.8%) | 1764/2617 (67.4%) | 27102/31256 (86.7%) | 172/203 (84.7%) |
| Full Debug / data | 2424/3760 (64.5%) | 845/1796 (47.0%) | 18256/28701 (63.6%) | 146/223 (65.5%) |
| Play Debug / domain | 3441/3816 (90.2%) | 1655/2425 (68.2%) | 25503/29504 (86.4%) | 160/187 (85.6%) |
| Play Debug / data | 2130/3440 (61.9%) | 738/1668 (44.2%) | 15448/25769 (59.9%) | 128/200 (64.0%) |

JUnit: Full 687 passed, Play 632 passed; zero failed/skipped, with 12
Robolectric API 34 Room migration tests per variant. These are historical
observations on that merge tree, not pass/fail thresholds and not physical
device evidence.
