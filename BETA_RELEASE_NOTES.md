<!--
Release notes for the next beta pre-release.

Before pushing to the beta branch, replace the "What's new" section below with
what changed in this build. The workflow appends the version, pre-release tag,
commit and channel automatically when it publishes the GitHub pre-release.
-->

## What's new

- **Fixed double-scaled text sizing across the entire app** — `UiTheme.sp()` returns pixels, but `TextView.textSize` expects SP, causing ~2.75–3× oversized/clipped text across the top header, alert badge, bottom navigation bar, watchlist, timeframe sheet, alerts sheet, overflow menu, and API dialog. Fixed `UiTheme.styleTextView()`, `UiTheme.sheetHeader()`, `UnifiedBottomSheet.actionButton()`, and all 36 `MainActivity.kt` call sites to use plain SP values.
- **Balanced top header bar & button dimensions** — standardized `symbolBtn`, `timeframeBtn`, `reloadBtn`, `alertBtn`, `settingsBtn`, `drawBtn`, and `overflowBtn` to a uniform `32dp` height (`40dp` compact header total), lowered `symbolBtn` `minWidth` from `120dp` to `72dp` so nothing overflows on 360dp phones, resized the alert badge (`14dp` height, `8.5sp` text) and bell icon (`18dp`), and aligned button margins cleanly.
- **Fixed bottom navigation bar layout & behavior** — removed the hardcoded `28dp` `safeBottomInset()` gap stacked on top of `fitsSystemWindows = true`, added a `1dp` top divider, switched to sleek `52dp` height with `20dp` icons and subtle active-tab pill highlighting instead of 4 glued-together grey boxes, replaced the Alerts tab's chart icon with `ic_bell`, tracked `activeAiNewsDialog` for cleanup, allowed reopening modal tabs, and reset the active highlight back to Chart when sheets dismiss.
- **Fixed broken/misaligned vector icons** — centered the three dots vertically in `ic_overflow.xml` (previously crooked at `y=4/8/16`) and replaced the malformed path in `ic_watchlist.xml` with a clean list icon.
- **Sheet & button polish** — added horizontal padding to timeframe chips, uniform `20dp` icons and `48dp` minimum row height in the overflow sheet, larger touch target + ripple on the watchlist `⋮` button, explicit `12.5sp` text size on the alert price input, `6dp` spacing between alert Edit/Delete buttons, and balanced padding on clickable `UnifiedBottomSheet.actionRow()` rows.

## Notes

- All Volume Profile, JVM unit tests, and Android Lint checks continue to run in CI on every beta push.
