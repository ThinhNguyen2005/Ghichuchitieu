# Contrast contract (#93)

Baseline: main `3b9bea5`. `CardBackground.ensureMinSeparation` was not present in main; #80's provenance follow-up `65e6553` explicitly removes it and its obsolete tests. Do not restore that code. A luminance difference is not a contrast ratio and neither approach can infer an unknown photograph pixel.

Use the actual opaque painted fill with `contrastOn()` (WCAG ratio after Compose source-over alpha compositing). `readableOn()` preserves passing content and only adjusts failing colors, measuring each adjustment and using an opaque black/white endpoint as fallback. It deliberately only supports the attainable AA interval [1, 4.5] for arbitrary opaque RGB backgrounds. Translucent/unknown backgrounds and invalid input ratios are rejected. Use 4.5:1 for text, 3:1 for meaningful icon/state indicators; a decorative swatch need not meet text contrast itself.

Applied to wallet card labels, negative amounts, estimated VND, menu/active status and tinted icons; role badges; category avatars and picker selected/unselected icon/label states; Home quick-action tile and greeting/day labels (their own opaque backing intentionally protects against photographic and preset pixels).

## Before/after evidence

Standalone execution of the production helper against AndroidX Compose Graphics **1.12.1** (from the project's BOM, JVM target 17) and literal palette constants extracted from the actual checkout. 170 color pairs across five static themes/light and dark, the actual wallet swatches and representative text/state roles. This is code-level color math, not an Android screenshot or full UI instrumentation result.

| Representative role | Before | After |
| --- | ---: | ---: |
| Lowest wallet/theme text pair | 2.842 | 4.523 |
| iOS light muted text on white | 3.261 | 4.523 |
| Green wallet swatch icon on its tinted white fill | 1.977 | 4.076 |
| Lowest wallet/icon or active state boundary | 1.255 | 3.013 |
| Worst modeled Home text over extreme photo colors, existing mid-scrim vs opaque local backing | 1.000 | 5.218 |

Ratios are shown rounded for reading only; tests check the unrounded threshold. Photo experiment samples black, white and red pixels with the old mid-scrim alpha (Sand light background / black in dark), not the complete renderer, all themes' gradient pixels or a device. New JUnit `ContentContrastTest` exercises real `resolveAppColors`, `WalletUiHelper.colorList`, alpha handling, values near threshold, invalid inputs and backing invariants on all six theme IDs. Dynamic tests use fallback or supplied color schemes, not system wallpaper sampling.

```sh
./gradlew :app:testFullDebugUnitTest :app:testPlayDebugUnitTest --tests '*ContentContrastTest'
```

Still to verify on an actual device/emulator: photo/preset screenshots, theme transition, font scaling, TalkBack, visual fit of opaque text backgrounds, and colors from real Android dynamic wallpaper. This scoped pilot is not an app-wide accessibility certification; remaining text outside these components (other pages and translucent surfaces) must be measured separately. No production setting or runtime data changed.

Sources: [WCAG text contrast](https://www.w3.org/WAI/WCAG22/Understanding/contrast-minimum), [non-text contrast](https://www.w3.org/WAI/WCAG22/Understanding/non-text-contrast), [Compose Color API](https://developer.android.com/reference/kotlin/androidx/compose/ui/graphics/Color).
