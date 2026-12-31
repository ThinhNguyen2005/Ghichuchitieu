# Wave 10.2 — Money module experiment and HOLD decision (#122)

**Decision: HOLD / no production module extraction.** The exact Money value type can be compiled and consumed independently without changing its arithmetic or package; the current Gradle/Kotlin combination is outside the fully supported range for a JVM plugin and the measured Android build benefit is unknown. Do not introduce a second Money model, change arithmetic, add a JVM plugin to main, or upgrade the build stack merely to complete this experiment.

Baseline: `1f714d12d605c7f0775c38ffe4938391720900a1`, `settings.gradle.kts` includes only `:app`. Related [#135 ADR](https://github.com/ThinhNguyen2005/Ghichuchitieu/pull/135) documents the architecture intent without pretending existing domain boundaries are clean; [#115](https://github.com/ThinhNguyen2005/Ghichuchitieu/issues/115) is the matched Gradle/cache measurement baseline and [#120](https://github.com/ThinhNguyen2005/Ghichuchitieu/issues/120) the architecture rules pilot. Neither is replaced by this document. #86/#102 arithmetic fix is already merged into main; no release is asserted here. At review #103 `110212a`, #107 `581487b`, #108 `4f4a285` and #129 `e38d8e1` were open; #85 also remains open. Defer cross-cutting source moves until their storage/account/ledger invariants are settled.

## Dependency graph (observed from actual source)

```text
Money (value class, Long minor units) → java.math / Kotlin only
CurrencyParserEngine → Money, VietnameseAmountParser
VietnameseAmountParser → Money, StringUtils (java.text.Normalizer, java.util.regex.Pattern)
CurrencyAmountParser → Money, CurrencyConverter.zeroDecimalCurrencies
CurrencyConverter → Money, R.string, MoneyFormatter (UI/resource coupling)
MoneyFormatter → CurrencyConverter, Money, AndroidX Compose runtime/Snapshot state
VietnameseMoneyWordsFormatter → feature.transaction.form.calculator.AmountParser
Transaction/Wallet/BillSplit/Debt/Subscription mappers → Money ↔ entity Long
SharedWalletDtos / backup JSON → primitive Long amount fields
```

Source evidence: [`domain/money`](../app/src/main/java/com/notepay/domain/money), [`CurrencyConverter.kt`](../app/src/main/java/com/notepay/domain/model/CurrencyConverter.kt), [`StringUtils.kt`](../app/src/main/java/com/notepay/core/common/util/StringUtils.kt), [`MoneyFormatter.kt`](../app/src/main/java/com/notepay/core/designsystem/formatter/MoneyFormatter.kt), [`VietnameseMoneyWordsFormatter.kt`](../app/src/main/java/com/notepay/core/designsystem/formatter/VietnameseMoneyWordsFormatter.kt). `rg -l 'import com.notepay.domain.money.Money' app/src/main/java | wc -l` returned **82 files**; absence of a direct import does not establish absence of transitively consumed Money. Moving the whole package requires extracting currency policy from the Android-resource/Compose cycle, and moving `StringUtils` has non-money consumers. Do not duplicate `zeroDecimalCurrencies`, supported currency rates, parsing semantics or formatting code. Presentation formatter and UI resources belong in `:app`, not pure Kotlin. A narrow future boundary could first consolidate pure money arithmetic and parsing policies; no `Context`, Compose, `R`, Room, Hilt, remote DTO or feature dependency in that core. Keep the existing FQCN `com.notepay.domain.money.Money`, no API/ABI migration or serialization type duplication.

## Storage and serialization contract

`TransactionEntity.amountCents: Long` and `WalletEntity.initialBalanceCents: Long` are primitive persisted values. [`TransactionMapper`](../app/src/main/java/com/notepay/data/mapper/TransactionMapper.kt) maps `Money(entity.amountCents)` and writes `transaction.amount.amountInCents`; Wallet, BillSplit, Debt and Subscription mappers have the same primitive boundary. [`SharedWalletDtos`](../app/src/main/java/com/notepay/data/remote/supabase/dto/SharedWalletDtos.kt) uses serialized `amount_minor: Long`; [`DataExporter`](../app/src/main/java/com/notepay/data/backup/DataExporter.kt) / [`DataImporter`](../app/src/main/java/com/notepay/data/backup/DataImporter.kt) use primitive `amountCents`. No `@TypeConverter` for Money was found under `data/local`; it is not stored as a Room value class. These are static source observations, not runtime proof. A future move must preserve generated Room schema/identity hashes, actual DAO/mappers and backup and wire fixtures (including overflow, signs and precision); no migration should be necessary solely for moving the pure class. #103, #107 and #85 schema work require exact contemporary baselines before this assertion can be independently tested.

## Experiment on the exact baseline

An isolated scratch Gradle project (not included in production settings, no published artifact) contained `:core-money` and `:consumer`. Copied unchanged Money and its existing test from pinned main, same package, no stubs or substitute model. The consumer imported `Money` and compiled `Money(value).amountInCents` and `first + second`. The main project targets JVM 17, uses Kotlin 2.2.10 and Android's built-in Kotlin; wrapper Gradle 9.5.0. We used JDK 21.0.13.1, `org.jetbrains.kotlin.jvm` 2.2.10 in both isolated modules, JVM target 17, JUnit 4.13.2 and Truth 1.4.5.

Actual command in scratch (existing repository unchanged):

```sh
gradle --no-daemon --console=plain --max-workers=2 :core-money:test :consumer:compileKotlin
```

Actual Gradle 9.5 output: `Plugin [id: 'org.jetbrains.kotlin.jvm', version: '2.2.10'] was not found ... could not resolve plugin artifact 'org.jetbrains.kotlin.jvm:org.jetbrains.kotlin.jvm.gradle.plugin:2.2.10'` in Maven Central and Gradle Central Plugin Repository, **BUILD FAILED in 7s**, before any compilation. This observed resolution failure is not proof of a Gradle API incompatibility. Independently, the [official Kotlin Gradle compatibility table](https://kotlinlang.org/docs/gradle-configure-project.html) says KGP 2.2.0–2.2.10 is fully supported on Gradle 7.6.3–8.14 (AGP 7.3.1–8.10.0); 9.5 is outside this tested range. Newer JVM plugin only, separate compiler version or a broad AGP/KSP/Hilt/Detekt upgrade are not justified by this issue. Earlier incompatible Kotlin upgrade PR #73 was closed; do not recreate that risk. Do not infer successful Android built-in Kotlin support implies external KGP support.

Fallback **real compiler** test (not Gradle): ran `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler` from official Kotlin 2.2.10 compiler-embeddable with `-no-stdlib -no-reflect -jvm-target 17` and exact stdlib, using real JUnit/Truth/Guava jars. Tests were the unchanged repository `MoneyTest.kt`, not recreated arithmetic or mocked platform APIs. Compared one compilation containing Money + consumer + tests against separate library JAR compilation and consumer/tests compiled against the library on classpath. Executed JUnitCore independently with each artifact set:

| Control | Result |
|---|---|
| Monolithic real Kotlin compiler JUnit | 7/7 pass |
| Separate money.jar + tests-consumer.jar JUnit | 7/7 pass |
| Money.class and Money$Companion.class | both byte-identical to monolithic compilation |
| Consumer JAR | no duplicate Money class; actual separate consumer compiled |
| Android/Gradle module integration | **Not run/passed**, plugin resolution stopped before compile |
| #86 additional currency conversion, parser, Room/backup integration | **Not rerun**, these require real Android/resource/Compose or app integration; no stubs used |

Input SHA-256 `Money.kt`: `473ab0626448769b547733641f06446335f17ed092977ac52c81cef9c4c2bcc3`; `MoneyTest.kt`: `0ec71e2fa502f77ed5d691fb5d557fd9a4ce4a1d4be3ce1cea4648cfa46516fd`. Separate and monolithic `Money.class` SHA-256 both `5c326fc12f9d08a764052d6df7d5d97dff9ba7d0ec4552b88db816b25ad34111`; companion both `dede7ac514cb95870c2ce6b108dd34c71c6801216164908315bd39b6e1d9cd5f`. This is a narrow source/ABI/behavior proof only. Test runtime by itself is **not** a build performance comparison.

## Acceptance to revisit extraction

1. Resolve #115 measurement baseline and coordinate #120 architecture rule; use supported KGP/Gradle/JDK/toolchain with independent dependency compatibility verification rather than changing existing Kotlin to force a module.
2. After storage/reconciliation/outbox PRs settle, create a disposable branch from current main. Move (not copy) candidate pure sources and exact tests; ensure one canonical type, no dependency on `:app`, no Android/Compose/resources, same package and existing mappers/schema. First extract genuine pure currency policy if necessary, not duplicated lists or conversion formulas.
3. Run actual `:core-money:test`, Full and Play unit/compile/lint/dev APK, all #86 tests plus actual Room/mapper/backup/wire and integration tests. Compare compiler compatibility and schema/JSON before/after from same baseline; no migration or change of amounts. Reproduce the #86 boundary and rounding controls unchanged.
4. Measure matched clean/warm/no-op + single Composable edit + pure Money body edit (no public ABI change) + deliberate public ABI edit, three or more repetitions per variant in identical JDK/SDK/runner/RAM/workers/dependency/cache conditions. Compare #115 configuration time, total time, task/cache outcomes, module recompilation and peak memory. Compare baseline and pilot inside same runner and order-balanced; no arbitrary heap tweaks or remote cache. Do not use direct JVM test duration as speedup. Retain module only if improvement repeats and ownership simplifies without production regressions or unacceptable configuration overhead; otherwise revert the isolated experiment.

**No matched Android build/config/cache timings exist from this experiment.** No extraction, dependency bump, Gradle settings, schema, runtime or build workflow change is proposed; this document records HOLD, not implemented modularization. #122 remains open for a supported, measurable pilot if the team chooses to revisit. Rollback of this documentation-only change is a normal revert; the scratch experiment never touched main or production.
