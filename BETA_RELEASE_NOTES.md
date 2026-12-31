<!--
Release notes for the next beta pre-release.

Before pushing to the beta branch, replace the "What's new" section below with
what changed in this build. The workflow appends the version, pre-release tag,
commit and channel automatically when it publishes the GitHub pre-release.
-->

## What's new

- **Zero-Duplicate Top & Bottom Bars:**
  - **Top bar:** `Status dot` · `Symbol (Watchlist)` · `Reload` · `Settings` (removed duplicate `alertBtn` and `timeframeBtn`).
  - **Bottom bar:** `Timeframe` · `Drawing` · `Alerts` · `AI News`.
- **Live Timeframe Pill Badge:** Bottom `Timeframe` button now renders a live timeframe badge (`M5`, `H1`, `D`, etc.) that animates and updates whenever the chart timeframe changes.
- **Alerts Bell & Counter Badge:** Bottom `Alerts` button now uses the `ic_bell` icon with a live alert count badge.
- **3-Gesture Drawing Button:** Replaced the conflicting `OnTouchListener` + `OnLongClickListener` with a unified gesture state machine:
  - **Single tap:** Opens the drawing tools menu.
  - **Double tap:** Toggles hide/unhide all chart drawings (with `#D67A80` active-hidden tint).
  - **Double tap & hold:** Triggers haptic feedback and opens the Delete All Chart Drawings confirmation dialog.

## Notes

- Validated with `scripts/check_volume_profile.js`, JVM unit tests, and Android Lint in CI.
