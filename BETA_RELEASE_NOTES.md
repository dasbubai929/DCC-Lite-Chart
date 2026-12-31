<!--
Release notes for the next beta pre-release.

Before pushing to the beta branch, replace the "What's new" section below with
what changed in this build. The workflow appends the version, pre-release tag,
commit and channel automatically when it publishes the GitHub pre-release.
-->

## What's new

- **Allowed screenshots on the chart screen:** Removed `FLAG_SECURE` from `MainActivity` so screenshots work normally while keeping `FLAG_SECURE` on the API key settings sheet.
- **Fixed all unresponsive buttons:**
  - Fixed `View.addPressFeedback()` in `UiTheme.kt` clearing `isPressed` before `View.onTouchEvent()` ran, which prevented bottom navigation button clicks from firing.
  - Fixed `UnifiedBottomSheet.show()` never calling `dialog.show()` (and fixed `showTimeframeSheet()` overwriting the dismiss listener), which broke the Timeframe switcher and other unified sheets.
- **Reorganized Top & Bottom Navigation (no duplicates):**
  - **Top bar:** `Status dot` · `Symbol (Watchlist)` · `Timeframe` · `Reload` · `Alerts` · `Settings`. Removed the unused 3-dot overflow menu button and moved Drawing tools out of the top bar.
  - **Bottom bar:** `Chart` · `Watchlist` · `Drawing` (replaces `Alerts` in the bottom bar; tap opens drawing tools, long-press toggles drawings hidden/visible) · `AI News`.

## Notes

- Validated with `scripts/check_volume_profile.js`, JVM unit tests, and Android Lint in CI.
