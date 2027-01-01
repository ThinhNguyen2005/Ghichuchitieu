# Visual Regression & Adaptive Layout Plan (Issue #95)

This document records the automated layout-invariant matrix added now on top of `origin/main` (executed on the API 34 emulator in Android CI) and the follow-up golden-image (screenshot regression) setup deferred until **PR #80** merges so we avoid modifying `app/build.gradle.kts` and `gradle/libs.versions.toml` concurrently.

## 1. What Runs Today (API 34 Emulator CI)

`app/src/androidTest/java/com/notepay/ui/AdaptiveLargeFontMatrixTest.kt` runs inside the existing Full & Play instrumentation CI jobs (introduced in #88 / PR #104) with zero new dependencies:

| Dimension | Values Covered |
| --- | --- |
| Widths | `320.dp` (compact/narrow phone), `411.dp` (standard phone), `840.dp` (scrollable wide **canvas fixture**, not tablet viewport) |
| Font scales | `1.0f` (100%), `1.3f` (130%), `2.0f` (200%) via `LocalDensity` override |
| Themes | Light (`darkTheme = false`) and Dark (`darkTheme = true`), `reduceMotion = true` |
| Locales | Vietnamese (`LocaleHelper.LANG_VI`) and English (`LocaleHelper.LANG_EN`) |
| Monetary fixtures | `-999.999.999.999 đ`, `999.999.999.999 đ`, `-$999,999,999.99` via `MoneyFormatter.formatCustom(...)` |
| States | Primary CTA + money card, `CreateNewActionCard` + hero money, `NotePayStatusBanner` (Error & Offline), `EmptyStateWithAction`, Loading card, `DetailPaneEmptyState`, `GradientBottomActionBar`, `NotePayBottomBar`, `NotePayNavigationRail`, `ConfirmDeleteDialog` |

The CI emulator standard suite uses a 432dp-wide OS display so 411dp cannot silently clamp. Each matrix cell asserts its measured host width. The 840dp canvas checks component constraints but is not a viewport/device claim.

Verified invariants per matrix cell:
- No crash, zero-size node, or clipping outside parent container bounds (`positionInRoot` + `size`, `2px` rounding tolerance).
- Minimum interactive touch target `>= 48.dp` (`size` for explicitly sized controls; `touchBoundsInRoot` for Material 3 `Button`/`TextButton` controls relying on `minimumInteractiveComponentSize`).
- No unexpected text overflow or truncation (`didExceedMaxLines == false`, `didOverflowHeight == false`, no ellipsized lines, per-line `getLineLeft`/`getLineRight` within `size.width <= constraints.maxWidth`) on unconstrained financial amounts, status messages, and loading titles. (Raw `TextLayoutResult.didOverflowWidth` reports false positives on wrap-content single-line `Text` because Compose sets `multiParagraph.width = constraints.maxWidth` while shrinking `size.width` to intrinsic text width.)
- Non-overlap fixture checks: monetary amount sits above `GradientBottomActionBar`; bottom tabs do not overlap `FloatingAddButton`; wide canvas cards do not overlap horizontally. These are not Home route/inset acceptance.

### Real emulator configuration check

In Full and Play, `.github/qa/notepay-adaptive-viewport.sh` separately repeats the production `BillSplitCreateSheet` flow at 320×640dp and 840×1180dp with actual Android font scale 2.0 (API 34), without overriding `LocalDensity`. The test asserts the observed configuration and measured Activity host width, scrolls the transaction/participant list, checks initial long remaining balance, long over-limit balance with disabled save, and exact balance; verifies each rendered status and CTA text layout has no ellipsis or clipped lines and compares actual summary/save bounds, injects a physical touch event at the save CTA, and checks the exact callback. The independent baseline must pass at least 51 tests with no skips. CI checks all eight adaptive matrix methods by name, including debt-card amount readability. It also requires the BillSplit production flow, the intentional ellipsis negative control, and the save-and-retry regression test. Each targeted profile must execute its named test with no failure/skip, and its JUnit XML is retained separately. These are emulator configurations, not actual phone/tablet hardware or whole-app Home/navigation coverage; screen reader, keyboard inset variants and all production route states still require separate acceptance.

## 2. Audit Findings to Track Separately

These production-code issues were noted while reading `origin/main` and are intentionally **not** modified in this test-only PR:

1. **`NotePayNavigationRail.kt` label typography (`10.sp` / `16.sp` lineHeight):**
   - `MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp)` is below the `12sp` minimum in `AGENTS.md` §Hard rules #3 and inherits `lineHeight = 16.sp`, which scales to `32.sp` at `fontScale = 2.0f` inside a fixed `56.dp` `RailItemHeight`.
2. **`BillSplitTransactionSelector.kt` un-ellipsized row amount:**
   - `TransactionPickerRow` renders `MoneyFormatter.format(transaction.amount)` inside a `Row` next to `Column(weight(1f))` without `maxLines` / width constraints. Verify visually on `320.dp` at `2.0f` with `-999.999.999.999 đ` once PR #80 merges (`BillSplitSections.kt` / `BillSplitTransactionSelector.kt`).
3. **TalkBack & real-device checks remain manual:**
   - Screen-reader traversal order, IME inset occlusion on real soft keyboards, foldable hinge posture, and live multi-window resize stay separate from emulator layout-invariant tests.

## 3. Deferred Golden-Image Rollout (After PR #80 Merges)

Once PR #80 merges (including `ThemeTraits`, `SeasonalEvent`, `BillSplitSections.kt`, and `DebtorDetailCards.kt`), add JVM screenshot tests using **Roborazzi** (fits existing Robolectric/unit-test setup with `isIncludeAndroidResources = true`) or **Paparazzi**:

### Step A — Dependencies (`gradle/libs.versions.toml` & `app/build.gradle.kts`)
1. Add pinned Roborazzi plugin + `roborazzi`, `roborazzi-compose`, and `roborazzi-junit-rule` entries in `gradle/libs.versions.toml` (never inline versions).
2. Enable `roborazzi` plugin in `app/build.gradle.kts` and configure output directory (e.g. `app/src/test/screenshots/`).
3. Keep `testFullDebugUnitTest` / `verifyRoborazziFullDebug` fast by running deterministic fixtures with animations disabled and fixed clock/locale/fontScale.

### Step B — Target Screens & Synthetic Fixture Spec
Capture fixed, PII-free fixtures for:
- **Home** (`loading`, `empty`, `error`, `offline`, `long VND balances`)
- **Stats** (`loading`, `empty`, `populated long labels`)
- **BillSplit** (`BillSplitSections.kt`: unpaid/paid/empty, long debtor names & amounts)
- **DebtorDetail** (`DebtorDetailCards.kt`: settled, overdue, long note)
- **Appearance** (light/dark, theme colors, seasonal toggle)

Matrix per screen:
- Languages: `vi`, `en`
- Themes: `light`, `dark`
- Font scales: `1.0f`, `1.3f`, `2.0f`
- Form factors: `320x640dp` (narrow phone), `411x915dp` (standard phone), `915x411dp` (landscape phone), `840x1180dp` (tablet/foldable expanded)
- Verify CTA, bottom bar/rail, IME, and insets never obscure monetary amounts.

### Step C — Baseline Approval & Update Workflow
1. Record approved golden PNGs on Linux CI (avoid macOS/Windows font rasterization drift):
   - `./gradlew :app:recordRoborazziFullDebug`
2. Verify in PR CI:
   - `./gradlew :app:verifyRoborazziFullDebug`
3. Upload diff artifacts (`*_compare.png`, `*_actual.png`) on failure in `.github/workflows/android.yml`.
4. Commit updated baselines only with an explicit note in the PR description explaining the intentional visual change.
