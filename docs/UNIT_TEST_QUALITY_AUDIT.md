# Unit test quality audit — 2026-12-31

## Baseline and interpretation

Source: `cbd87a88c92678b560feac9be2dab150f8f4e632`, with unchanged JVM test
source in the #133 integration and `a404a586339ca8473067b05baee2fa5e2d11a595`.
[Raw baseline coverage run](https://github.com/ThinhNguyen2005/Ghichuchitieu/actions/runs/52936060122),
artifact 18318780498 SHA-256:
`e9c4b06a78d41e3edcdfdbefdf06991bcd9f2fd4644ea1efb1b93f6a8c29262e`.

814 Full executions, 758 Play executions; 758 matching class/method identities,
814 unique identities across 143 classes, 1,572 executions total.
A named test can cover several inputs, and matching names across flavors do not
prove the same execution behavior. An assertion-free early return can be
recorded as PASS. Do not equate the number with verified behaviors.

| Reviewed source scope | Unique named cases | Classes | Evidence/limits |
|---|---:|---:|---|
| Domain (except notification) + AI | 242 | 40 | Production methods, exact assertions or controlled seam contracts. 30 classes/179 methods use no MockK; 10 classes/63 methods use mocks in their suites. No full mutation score. |
| Data, service, worker, domain notification | 247 | 37 | 191 shared, 56 Full-only; 146 methods in Room-backed suites, 34 persistence-backed, remaining 67 parser/worker/service/orchestration/manifest seams. Not every method in a suite opens the database. |
| Feature, core, UI, platform | 325 | 66 | 35 KEEP classes/193 methods, 30 KEEP-and-strengthen classes/126 methods, one mixed replace-one-and-strengthen class/6 old methods. These are class-level actions, **not** a claim all 126 methods are defective. |
| Total | 814 | 143 | Source review and XML identity matching, not exhaustive semantic proof. |

## This test-only change

- Split flavor-specific notification-security assertions into the corresponding source sets. A mismatched flavor must fail, not return a false PASS.
- Notification capture: exercise a supported sender with both negative promo/balance-only and positive controls; verify actual own package, independent 24-hour/7-day expiry and 200/100 count boundaries, genuine pending/dedupe behavior. Use synthetic fixtures.
- Error sanitization: inject a synthetic raw-provider marker and require it not to reach the exposed error string/cause.
- Consolidate stale ACK and future-version backup checks into stronger existing tests, preserving decoded amount/note/operation, second push, purge and unchanged-state controls. Retain unique legacy-v1 and v3 negative-amount fixtures. No production behavior changes.
- Replace a test-private QR memo implementation with the real BillSplitEngine and known outputs. Check independent CRC-16/CCITT-FALSE vectors, complete TLV values and actual QR bitmap decode; reject tampered CRC and blank bitmap. QR checks are offline, not payment-provider acceptance.
- Strengthen no-write, cancellation, undo, currency and date boundary assertions. Rename claims that exceed the test's actual meaning (nonce format smoke, repository delegation).
- Fix parser mask oracle, dispatcher identity, and daily-pulse exchange-rate expected value. Expected values may not simply call the same function under test.

Expected after test-only changes: approximately 813 Full/757 Play executions
(1,570 total, 814 unique names). Confirm against actual JUnit XML, not prediction.
Two redundant method identities are consolidated, variant no-op executions
removed, two new QR negative controls added. A count change alone is not
acceptance: require exact added/renamed methods and strengthened original
invariants to pass both flavors without skips.

## Executed local deliberate-regression controls

Isolated temporary copies only; production source in the repository was not modified.

- Actual Kotlin 2.2.10/JUnit 4 Money source + existing tests: baseline 7/7.
  Three independently compiled mutants (unchecked addition, lost remainder,
  zero treated as positive) each caused a failure.
- Actual VietnameseAmountParser, CurrencyParserEngine, StringUtils, Money and
  original tests: baseline 22/22; negative-sign and fractional-scale mutants
  failed, but ignoring masked ranges survived all 22. The old one-digit
  month fixture did not actually exercise the mask. With a year-bearing date
  and positive/negative mask control, rewritten exact suite passed 22/22
  baseline and all three deliberate faults failed.
- Actual shared-wallet error normalizer/exception plus rewritten tests in a
  controlled JVM harness using real MockK/JUnit/Truth, with SDK RestException
  and unrelated model boundary stubs: baseline 2/2; raw-message leakage
  mutant failed. Not a live Supabase SDK/provider or device test.

The above probes establish value for those exact defects only, not a mutation
score for all 814. Local Gradle compilation is blocked by the unavailable
JetBrains JDK21 toolchain/Android SDK in the isolated environment. The full
test suite and new UI/Room cases must be run on current GitHub Actions before
merge. Maintain the ordinary Full/Play, coverage and relevant build gates.

## Remaining high-risk behavior, separated from test-only cleanup

The coordinated owner/restore v15 work must replace historical tests that
accept shared-wallet demotion to local, unsafe clearing of pending outbox,
or same-operation/wrong-wallet collision. Those expectations are not evidence
of safe account isolation; do not silently change them in this test-only PR
without the production model and corresponding real Room/local Auth migration.
The v14 tests can document legacy behavior, not certify v15.

Natural-entry partial batch/retry and subscription renewal expense-before-due-date
paths have source-confirmed duplicate-risk mechanisms; they require atomic
or idempotent real Room controls, including stale origin/restore and repeated
submission, in the coordinated owner work. Export destination and account
boundary, provider delivery, hardware OCR/AICore, device notification timing and
physical accessibility remain separate acceptance.

Budget percentage multiplication and asset adjustment arithmetic should get
independent Long-boundary controls and production correction rather than
increasing nominal coverage. No current user incident is inferred.

## CI strategy

Keep high-value financial, Room migration, rollback and account-boundary
tests. Avoid duplicate execution between ordinary and coverage workflows
only after proving coverage artifacts are generated from the same exact
unit run, exact variant, raw JUnit identities and gates. A low-risk PR
optimization may run common pure tests once and affected variant contracts;
release/data/auth/Gradle changes require both variants. This change does
not weaken CI or implement conditional skips.
