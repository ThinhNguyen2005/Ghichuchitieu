# Design-system API scope and role audit (#94)

Scope: main `1f714d1`; #80 `123d511`; #92 `5ad5df9`; #93 `0e256ca`. Historical report referenced `2138fd2`. The historical primitives removed by #80's provenance fix `65e6553` must not be restored.

## Actual consumers

| API in 2138fd2 | Production consumers at that historical commit | Historical tests | Current main / #80 |
| --- | --- | --- | --- |
| ThemeTraits.monochrome / colorAccents | Only default adapters `accentColor` / `surfaceColor`, no feature consumer | ThemeTraitsTest defaults | Removed |
| ThemeTraits.outlines | Adapter used by CardBorder, not an accessible user setting | ThemeTraitsTest, state border | Removed |
| ThemeTraits.blur | Unused adapter, no feature consumer | ThemeTraitsTest defaults | Removed |
| ConnectedShapes | No production consumer | ConnectedShapesTest only | Removed |
| distinctFromCard / LocalCardBackground | No caller of distinctFromCard; AppSurfaceCard supplied local | CardBackgroundTest exercised separation, not UI | Removed; independent WCAG fix in #93, not restoration |
| CardBorder | AppSurfaceCard default; NotePayModalBottomSheet; BillSplitSections (2); DebtorDetailCards (1) | ThemeTraitsTest used state border | Removed by #80, existing strokes restored |
| AppSurfaceCard | Actual shared component remains | None at main; #92 covers semantics separately | Keep |

Main's 13 source call sites for AppSurfaceCard: HomeScreen (budget projection), AnimatedStreakBadge, HomeHeroSection, HomeTransactionFeed, SmartInsightsCard, StreakStatusSheet, StatsDashboard (4), UtilitiesScreen (3). No dedicated preview at baseline. #80 changes accessibility role without the removed primitives; #92 owns actual card semantics. This patch does not modify AppSurfaceCard itself. The count is an inventory, not an efficiency metric.

## Scoped implementation

- Spacing: remove aliases `spaceTiny`, `paddingSmall`, `paddingLarge` (zero consumers across main and the three open branches); migrate sole `paddingMedium` caller BankQrSection to existing `spaceLarge` (16dp unchanged); use `spaceMedium` (12dp unchanged) for its 4+8dp spacing. Keep 48dp touch-target token.
- Shape: remove `card`, `cardAlt`, `chip` (no call sites, only declarations and duplicate default construction). Retain live `input`, `row`, `sheetTop` roles; input/row reuse the existing 16dp corner token. Existing radii/defaults are unchanged.
- Typography: retain actual `AppTheme.typography` semantic amount/display-serif/eyebrow styles and standard Material styles; #80 consolidates their source and is the owner of that migration. Do not remove Material styles simply because the AppTheme mirror has no caller.
- Motion: retain #109's runtime lifecycle/reduced-motion gate and current surface press-scale API. No animation, duration or shadow policy change.
- Colors: use semantic theme palette. #93 owns the measured alpha-composited contrast change. A decorative border is a presentation choice, and must not erase a state-specific border.
- `chooseSurfaceOutline` separates optional decorative and meaningful state stroke (selected/error/warning). It gives the state stroke priority and permits omitting decorative entirely. First real consumer: Home budget projection, whose current status stroke width/color do not change; textual status is already present. No new global preference/switch is invented. The helper deliberately does not claim contrast for a given stroke.
- Two light/dark state previews render the actual AppSurfaceCard component with clickable, disabled, selected and error examples. Selected/error omit decorative outline and retain state stroke. They are real preview sources, not rendered screenshots.

## Proof and remaining acceptance

Compiled the production `SurfaceOutline.kt` with JVM target 17 using genuine AndroidX Compose Foundation and Graphics 1.12.1 from the app BOM; 6/6 real BorderStroke equality/control checks passed (selected and error with/without decoration; decorative only; neither). Added the corresponding JUnit cases to the normal Full/Play tests. Source comparison shows no change to spacing, shape radii, motion, state colors or enabled/click semantics at the two migrated flows.

```sh
./gradlew :app:testFullDebugUnitTest --tests '*SurfaceOutlineTest' :app:testPlayDebugUnitTest --tests '*SurfaceOutlineTest'
```

Still required before complete issue acceptance: compile/test on actual CI commit, render both state previews, capture before/after BankQrSection and Home budget projection on an emulator/device with matching font scale, theme and synthetic data; check real enabled/disabled/selected/error accessibility states. No screenshots, physical-device results or performance measurements are asserted.
