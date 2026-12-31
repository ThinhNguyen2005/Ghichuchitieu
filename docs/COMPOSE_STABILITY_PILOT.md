# Compose stability and allocation pilot (#99)

The scope is the approved measured approach: no added production counters and no new stability annotations. This PR is stacked on #80 `123d51164e5dd8a32bffe160820f355a6607a9cd`; merge/rebase only after that prerequisite is accepted. Baseline Android runtime fixtures/commands belong to [#91 / PR #151](https://github.com/ThinhNguyen2005/Ghichuchitieu/pull/151) (`7283612`), not a second benchmark module. The local compiler baseline is main `1f714d12d605c7f0775c38ffe4938391720900a1`.

## Direct compiler observations

Generated real reports using Kotlin + Compose compiler plugin **2.2.10**, target JVM 17, actual AndroidX runtime 1.12.1, and kotlinx-collections-immutable-jvm 0.5.2 (catalog from #80). The compile inputs are the actual HomeUiState and its transitive domain model/generator source files from each pinned commit, not stubs. The two control copies remove only the existing `@Immutable` on HomeUiState. Raw classes/module reports are in [compose-stability](compose-stability/).

| Class/field | Main | #80 |
| --- | --- | --- |
| HomeUiState (existing annotation) | stable | stable |
| HomeUiState (without that annotation; control only) | unstable | unstable |
| activeWallet / wallets / recentTransactions | unstable | unstable |
| walletsSummary / smartTips collection fields | unstable List | stable ImmutableList |
| WalletSummary, SmartTipItem, Category and Money | stable | stable |
| Wallet, Transaction | unstable | unstable |

The reports identify Kotlin `Instant` fields (Wallet.createdAt, Transaction.occurredAt / createdAt) as the unstable fields in those classes. This is compiler inference, not evidence that Instant mutates or that every consumer recomposes. Persistent lists help but do not make unknown element types stable. No blanket annotation, custom stability configuration, or domain model rewrite was added. The report submodule deliberately has zero composables; zero here is **not** a runtime skipping/recomposition count.

Full Android compiler reports: in a clean checkout of the baseline and accepted candidate, compile both flavors separately with the already-existing metrics flag.

```sh
./gradlew -Pnotepay.enableComposeMetrics=true :app:compileFullDebugKotlin
# Save app/build/compose_compiler under a name that includes SHA + FullDebug before the next run.
./gradlew -Pnotepay.enableComposeMetrics=true :app:compilePlayDebugKotlin
# Save separate PlayDebug reports.
```

For the smaller local report compiler, the exact source paths are HomeUiState.kt, HomeSmartTipGenerator.kt, Money.kt and Wallet.kt, Transaction.kt, Category.kt, CategoryType.kt, TransactionType.kt, AccountNature.kt, WalletType.kt, WalletPurpose.kt, SharedWalletModels.kt under their production packages. Extract with `git show SHA:app/src/main/java/com/notepay/<relative path>`. Invoke Kotlin 2.2.10 `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler` with JVM target 17, `-opt-in=kotlin.time.ExperimentalTime`, the runtime/annotation/immutable jars, `-Xplugin=<compose-compiler-plugin-embeddable-2.2.10.jar>`, and both plugin options `plugin:androidx.compose.compiler.plugins.kotlin:reportsDestination=<dir>` and `...:metricsDestination=<dir>`. Use `-module-name notepay_home` and save the compiled candidate model jar. For controls remove exactly `@Immutable\ndata class HomeUiState(` (only in the disposable copy).

## Allocation sub-operation evidence

The local runner is OpenJDK **21.0.13.1**, target JVM 17, fixed heap 256 MiB. The reproducible [AllocationPilot.kt](compose-stability/AllocationPilot.kt) uses that real compiled candidate HomeUiState, real SmartTip generator, real persistent library, and real Compose Offset. It reads per-thread allocated bytes via HotSpot ThreadMXBean (not timing), forces the copied state to escape, warms each path three times, and measures five alternating samples of 100,000 operations each. Fixture projection mirrors #91's 100/1,000/10,000 FOOD expense records, amount formula and wallet balance. Timestamp, tip day and input metadata are fixed for the JVM projection; this is not a seeded Android database or physical-device sample.

| Operation | Cases | Before median bytes/op | After |
| --- | --- | ---: | ---: |
| Preference-state copy rebuilding identical immutable tip pool | 100/1,000/10,000 transactions; 11 tips each | 199.97952 | 104.0 |
| Four Blossom anchors, concatenate & iterate for each draw vs cached list | same Offset sequence | 95.97952 | 15.97952 |

Every one of the five samples gave the displayed value for each branch in this controlled run. Actual device allocations may differ; these are marginal allocation observations, not total screen allocations or frame timing. The first check also compares real tip selection and state equality across more than two rotation cycles.

Compile/run the probe using the candidate model jar, immutable 0.5.2, Kotlin stdlib 2.2.10 and the exact Compose ui-geometry/ui-util 1.12.1 jars on the classpath. No Android UI classes are mocked. Run `java -Xms256m -Xmx256m -cp <probe.jar:model.jar:dependencies> AllocationPilotKt` with JDK21.

Two changes are justified:
1. Freeze the tip pool once at the Home data snapshot, then reuse it on purely preference changes (rotation, theme/background settings). Keep creation of new snapshots and tip selection logic intact. Production ViewModel regression verifies shared reference and selected item after rotation/background change.
2. Build the four Blossom anchors inside drawWithCache, outside onDrawBehind. The draw loop, positions/order and overlay conditional/reduced-motion behavior are unchanged.

AppSurfaceCard's static-card interaction source is remembered once per composition, not allocated on each draw. A source reading alone cannot establish its cost or the effect of removing it on pressed state and semantics; #92 already owns card semantics. Leave it unchanged until the actual runtime profile demonstrates a worthwhile allocation improvement.

## Remaining Android acceptance

Use #91 actual lab packages, same APK variant / SDK / device / system settings and three fixture sizes; run before and after on accepted base + scoped patch and retain raw trace/metrics. Capture real Home initial state, rotate tip, switch wallet and scroll Recent Transactions, recording actual composition/skipping from Layout Inspector or Compose composition tracing on a suitable instrumented lab variant. No production instrumentation/counters; if runtime tooling cannot produce actual counts for the variant, report that metric unavailable rather than deriving it from compiler reports. Confirm Home content/selection, press feedback, reduced motion and Blossom overlay visually. Track static-card interaction-source allocations and per-draw overlay allocations from the actual runtime allocation recording, and compare #91 FrameTimingMetric/MemoryUsageMetric separately. No fixed threshold or performance win is asserted before that Android measurement. The current PR does not add or run another device benchmark.

Sources: [Compose stability diagnosis](https://developer.android.com/develop/ui/compose/performance/stability/diagnose), [fix stability](https://developer.android.com/develop/ui/compose/performance/stability/fix), [Compose tooling](https://developer.android.com/develop/ui/compose/performance/tooling), [Macrobenchmark](https://developer.android.com/topic/performance/benchmarking/macrobenchmark-overview).
