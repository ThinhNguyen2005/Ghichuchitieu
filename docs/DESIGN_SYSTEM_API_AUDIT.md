# Design-system API scope and role audit (#94)

Current inventory uses main `56afc8a`, which includes #80 (`cbd87a8`). The earlier review used main `1f714d1` and the #80, #92, and #93 review heads `123d511`, `5ad5df9`, and `0e256ca`. Historical consumers below were checked at `2138fd2`. The primitives removed by #80's provenance fix `65e6553` stay removed.

## Actual consumers

| API in 2138fd2 | Production consumers at that historical commit | Historical tests | Current main / #80 |
| --- | --- | --- | --- |
| ThemeTraits.monochrome / colorAccents | Only default adapters `accentColor` / `surfaceColor`, no feature consumer | ThemeTraitsTest defaults | Removed |
| ThemeTraits.outlines | Adapter used by CardBorder, not an accessible user setting | ThemeTraitsTest, state border | Removed |
| ThemeTraits.blur | Unused adapter, no feature consumer | ThemeTraitsTest defaults | Removed |
| ConnectedShapes | No production consumer | ConnectedShapesTest only | Removed |
| distinctFromCard / LocalCardBackground | No caller of distinctFromCard; AppSurfaceCard supplied local | CardBackgroundTest exercised separation, not UI | Removed; independent WCAG fix in #93, not restoration |
| CardBorder | AppSurfaceCard default; NotePayModalBottomSheet; BillSplitSections (2); DebtorDetailCards (1) | ThemeTraitsTest used state border | Removed by #80, existing strokes restored |
| AppSurfaceCard | Shared card used by feature screens | See current instrumentation coverage below | Keep |

Main has 23 production calls to `AppSurfaceCard`. Home accounts for six (`HomeScreen` budget projection, `AnimatedStreakBadge`, `HomeHeroSection`, `HomeTransactionFeed`, `SmartInsightsCard`, `StreakStatusSheet`), `StatsDashboard` has four, and `UtilitiesScreen` has three. #80 adds seven in `BillSplitSections` and three in `DebtorDetailCards`. `AdaptiveLargeFontMatrixTest` exercises the card in instrumentation. This patch adds two previews covering four states. #92 owns broader card semantics, and this patch leaves the `AppSurfaceCard` API intact. These call counts document usage only.

## Scoped implementation

- Spacing: remove unused aliases `spaceTiny`, `paddingSmall`, `paddingLarge`. Migrate the sole `paddingMedium` caller `BankQrSection` to `spaceLarge` (16 dp) and use `spaceMedium` (12 dp) for its 4+8 dp spacing. Keep the 48 dp touch target.
- Shape: remove `card`, `cardAlt`, `chip` (no call sites, only declarations and duplicate default construction). Retain live `input`, `row`, `sheetTop` roles; input/row reuse the existing 16dp corner token. Existing radii/defaults are unchanged.
- Typography: retain actual `AppTheme.typography` semantic amount/display-serif/eyebrow styles and standard Material styles; #80 consolidates their source and is the owner of that migration. Do not remove Material styles simply because the AppTheme mirror has no caller.
- Motion: retain #109's runtime lifecycle/reduced-motion gate and current surface press-scale API. No animation, duration or shadow policy change.
- Colors: use semantic theme palette. #93 owns the measured alpha-composited contrast change. A decorative border is a presentation choice, and must not erase a state-specific border.
- `chooseSurfaceOutline` separates optional decorative and meaningful state stroke (selected/error/warning). It gives the state stroke priority and permits omitting decorative entirely. First real consumer: Home budget projection, whose current status stroke width/color do not change; textual status is already present. No new global preference/switch is invented. The helper deliberately does not claim contrast for a given stroke.
- Light and dark previews show clickable, disabled, selected and error states using `AppSurfaceCard`. The selected state has a contrast-safe neutral stroke, a sand-highlighted check mark and selected semantics. The error state uses the semantic error stroke, an icon, localized text and an accessibility error message. Both examples supply their state outline with the decorative outline omitted.

## Proof and remaining acceptance

The earlier isolated JVM 17 check compiled `SurfaceOutline.kt` against AndroidX Compose Foundation and Graphics 1.12.1 from the app BOM. All six `BorderStroke` checks passed for selected and error with and without decoration, decoration only, and neither. The corresponding JUnit cases run in Full and Play. Source comparison shows identical spacing, shape radii, motion, state colors and click semantics in the two production flows.

```sh
./gradlew :app:testFullDebugUnitTest --tests '*SurfaceOutlineTest' :app:testPlayDebugUnitTest --tests '*SurfaceOutlineTest'
```

The unit cases verify stroke selection. For issue acceptance, record CI on the final commit, render both previews, inspect enabled, disabled, selected and error semantics, and capture before/after `BankQrSection` and Home budget projection with matching themes, font scales and synthetic data. Record the device or renderer, Android API when applicable, variant and commands. This audit does not include screenshots, device or TalkBack results, or performance measurements.
