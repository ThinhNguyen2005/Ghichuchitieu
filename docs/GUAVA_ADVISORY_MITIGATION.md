# Guava transitive advisory mitigation (#117)

The independently verified [#132 Actions artifact](https://github.com/ThinhNguyen2005/Ghichuchitieu/actions/runs/52898846693/artifacts/18302941405) SHA-256 `2f0a9fdc1c87252c9cdbf8dadf0ebb2b051fad074f7ad4f7badf3e5a83ef4c24` contains identical Full/Play release runtime graphs: 328 unique selected Maven coordinates each, candidate merge commit `3df00124402c19bba27703ee7974f1a160298711`, prior base `3b9bea5`. Repository is public. Compared Gradle catalog/settings/build/wrapper inputs from 3b9bea5 to historical `c25fe9c`: no difference. Current baseline [`dacbd983`](https://github.com/ThinhNguyen2005/Ghichuchitieu/tree/dacbd983791b61462cb28eba12889da1f24336d7) and candidate #111 [`8a9503ce`](https://github.com/ThinhNguyen2005/Ghichuchitieu/tree/8a9503ce1ec44ce75971929d5c79045d73b9ece4) preserve the dependency declarations, catalog, settings and Wrapper inputs. The app build additions since that historical baseline are opt-in JaCoCo and Room KSP task sequencing; #111 only changes Android test execution and UI. This is historic resolved inventory, not proof of fresh resolution on current main.

At **2026-12-31 04:57:01 UTC** an authorized live OSV querybatch over the verified artifact's 328 unique public Maven GAVs completed; one selected coordinate matched an advisory, in both flavors:

- `com.google.guava:guava:32.0.0-jre`
- [GHSA-xxph-c9ww-hj94 / CVE-2026-102554](https://github.com/advisories/GHSA-xxph-c9ww-hj94), High. Upstream [Google Guava security advisory](https://github.com/google/guava/security/advisories/GHSA-xxph-c9ww-hj94) concerns uncontrolled memory allocation in native Java deserialization; patched Android edition is **33.7.2-android** per [official releases](https://github.com/google/guava/releases).
- Actual dependency paths in both graphs: app → ML Kit genai-prompt 1.0.0-beta4 → kotlinx-coroutines-guava 1.11.0 → Guava (also path via genai-common 1.0.0-beta4). Maven POM of coroutines-guava 1.11.0 independently confirms it requests 32.0.0-jre.
- Current app source contains no Java ObjectInputStream/readObject route; Kotlin JSON serialization annotations are different. Actual dependency bytecode inclusion after R8 and reachable deserialization through ML Kit remain **unknown**, not a confirmed exploit or incident. No PoC performed.

A separate authoritative upstream cross-check found [GHSA-v5x9-67m3-7m56 / CVE-2026-118042](https://github.com/google/guava/security/advisories/GHSA-v5x9-67m3-7m56), published Oct 31 2026, upstream Low, hash-flooding. The advisory explicitly describes JRE variants through 33.7.2-jre and patched 33.8.0-jre; it was **not returned by the OSV querybatch** for our original GAV. The actual selected 32.0.0-jre falls within that stated range. We do not claim 33.7.2-android itself affected. The official [33.8.0 release](https://github.com/google/guava/releases/tag/v33.8.0) publishes an Android edition and its [fix commit 7cd44b3](https://github.com/google/guava/commit/7cd44b3506796c329f450e053673b74bed9db108) changes Android LinkedHashMultimap source/tests as well as JRE code. Choose 33.8.0-android to include the upstream fixes instead of stopping at the earlier 33.7.2-android. Applicability to the app remains unverified. The OSV coverage difference is why upstream advisory checks complement the scan.

## Scoped mitigation and evidence

Add one normal Gradle implementation dependency constraint on the Android Guava catalog alias; it influences the existing transitive component without forcing unrelated versions. No other dependency versions, plugin, production runtime code, repository or workflow changed. Exact candidate coordinate independently queried in OSV during this session: no returned matching IDs for `33.8.0-android`; that is **not** a scan of the candidate whole graph or guarantee of zero vulnerabilities.

Downloaded the actual upstream Guava Android 33.8.0, its failureaccess dependency, coroutines-guava/core JVM 1.11.0, compiled using Kotlin 2.2.10 on Java 21 (JVM target17), and executed [Bridge.kt](guava/Bridge.kt): **4/4** actual completion, coroutine future, asynchronous completion and cancellation propagation checks passed, printing the loaded guava-33.8.0-android.jar code source. Earlier 33.7.2 bridge also passed; that is no longer the target. This is local JVM compatibility evidence for the exact transitive bridge, not Android ML Kit model inference or Gradle APK compatibility. Standalone Gradle 9.5 fixture configuration accepted the ordinary catalog-backed constraint syntax; dependency resolution could not complete locally (JDK compiler capability / restricted Maven connectivity), so no selected graph is asserted from the failed fixture.

## Required before accepting the change

1. For both Full and Play, obtain actual CI resolved runtime graph (reuse #132 report once on main), or run the following against pinned clean checkout and exact supported JDK/Android SDK:

```sh
./gradlew :app:dependencyInsight --dependency com.google.guava:guava --configuration fullReleaseRuntimeClasspath
./gradlew :app:dependencyInsight --dependency com.google.guava:guava --configuration playReleaseRuntimeClasspath
```

Require selected Guava Android version 33.8.0-android (or a reviewed later fixed compatible edition), no vulnerable 32.0.0-jre in either resolved graph, no unresolved dependencies; inspect graph delta and rerun OSV on exact union. No automatic force/lenient fallback.

2. Actual clean Full/Play lint, Detekt, unit/instrumentation and debug APK compilation must pass. Check unsigned release/R8 compatibility where the existing isolated security audit permits; do not sign or publish. Validate ML Kit Gemini Nano/AICore on a supported Android device and use synthetic data, including cancellation/unsupported model behavior. Device feature and R8 results remain pending.
3. Document affected variant paths, remaining reachability and any reviewed mitigation exception with expiration. Do not close #117 solely because the scan completed. App-wide dependency verification metadata still requires independently verified checksums; no blind regeneration.

If resolution or runtime compatibility fails, retain a blocked PR and inspect exact dependency path rather than force or suppress scanner results. Rollback is reverting this two-line catalog addition and one constraint only; note previous version remains flagged.
