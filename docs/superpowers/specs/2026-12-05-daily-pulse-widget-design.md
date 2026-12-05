# Daily Pulse Widget Design (Nhịp ghi chép)

## Intent
Add a third Android home-screen widget focused on daily logging habit rather than monthly budget bars (`SpentGlanceWidgetReceiver`) or a single button (`QuickActionWidgetReceiver`). Keeping a daily streak is core to NotePay's manual tracking workflow.

## Layout & Mock (3x2, Deep Obsidian Low-Contrast Unified System)
```
┌──────────────────────────────┐
│ [🔥 12 ngày]     2/7 tuần này│
│ Chi hôm nay                  │
│ 245.000 ₫             [ + ]  │
│ 3 giao dịch · Cà phê sữa     │
│──────────────────────────────│
│ T2  T3  T4  T5  T6  T7  CN   │
│ ●   ●   ●   ◎   •   •   •    │
└──────────────────────────────┘
```
- Unified System: All 3 widgets (`QuickAction`, `SpentGlance`, `DailyPulse`) share a single deep-black low-contrast dark palette (`#0E0E10 → #080809`, muted `#1C1C20` squircle `+` button with `#1CFFFFFF` edge, `#7E8088` graphite labels) and harmonized editorial light palette, separated internally by a `1dp` hairline divider without inner boxes.
- Android 12+ Standards: Root `@android:id/background` + `clipToOutline="true"`, dynamic `values-v31/dimens.xml` (`system_app_widget_background_radius` / `system_app_widget_inner_radius`), 48dp hit target via `<inset android:inset="4dp">`, `previewLayout`, and `onAppWidgetOptionsChanged`.
- Header: Streak chip + week completion ratio (`N/7 tuần này`).
- Hero zone (`weight=1`): Micro-label + today's total expense (`tnum`) + transaction count paired with latest note/category or today's income (or retention nudge), aligned with the `+` squircle button.
- Week strip: Open ISO Monday–Sunday row with uniform circular dots (`●` logged, `◎` today pending, `•` missed/future) and group `contentDescription`.

## Approaches Considered
1. **Daily Pulse (Selected)**: Habit streak + today's spending + 7-day week dots + quick add. Complements existing widgets without overlapping.
2. **Upcoming Dues**: Top 3 nearest subscriptions/debts. Deferred so recurring/debt clutter stays in-app until requested.
3. **Both**: Deferred to keep scope focused and launcher picker clean.

## Data Sources & Refresh Triggers
- `DailyPulseCalculator` combines `StreakTrackerHelper.calculateStreak` (all `occurredAt` timestamps) with today's range query (`observeByRange`), wallet currencies, and cached/offline VND conversion rates (`CurrencyRateRepository.readCachedSnapshot() ?: offlineFallbackSnapshot()`).
- Refreshes on `APPWIDGET_UPDATE` (30-min interval), transaction/debt mutations (`TransactionRepositoryImpl`, `DebtRepositoryImpl`), privacy hide-balance toggle (`HomeViewModel.toggleBalanceHidden`), and backup restore (`DataImporter.importFromJson`).

## Privacy & Non-Goals
- Respects `AppSettingsDataStore.homeBalanceHidden` (`MoneyFormatter.format(..., showAmounts = !hidden)`).
- Never triggers network requests from widget updates.
- Non-goals: Jetpack Glance migration (stays RemoteViews matching existing widgets), per-wallet widget configuration, and exact midnight `AlarmManager` scheduling (`shortcut`: relies on 30-min `updatePeriodMillis`).
