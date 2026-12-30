<!--
Release notes for the next beta pre-release.

Before pushing to the beta branch, replace the "What's new" section below with
what changed in this build. The workflow appends the version, pre-release tag,
commit and channel automatically when it publishes the GitHub pre-release.
-->

## What's new

- P2 refactor: Extracted `MarketRepository` and `AlertRepository` from MainActivity; added `MainViewModel` holding UI state (markets, symbol/timeframe, connection, alert badge) via StateFlow. MainActivity now delegates data persistence to repositories and observes ViewModel state.
- P3 refactor: Replaced foreground-service alert polling with WorkManager. Added `AlertPollWorker` (periodic price polling + alert evaluation) and `AlertWorkerController` (enqueue/cancel). `PriceAlertService` kept for backwards compatibility but no longer started as a foreground service.
- Extracted `AlertStore` from `PriceAlertService.kt` into its own file for shared use by repositories and workers.
- Fix Kotlin compilation errors in MainActivity.kt that blocked the beta CI build:
  - Replace 4-argument `Triple` in overflow sheet with dedicated `OverflowItem` data class.
  - Fix `this` reference inside `.apply { }` blocks on views — use `this@MainActivity` so `UiTheme.dp/sp/pill/ripplePill` receive a `Context` instead of a `View`.
- Beta pre-releases now show these repository-versioned release notes instead of a generic automated message.
- Each pre-release body ends with auto-generated build metadata: app version (`1.0.<run>`), pre-release tag (`beta-build-<run>`), commit SHA and channel.
- The same notes appear in the GitHub Actions run summary for easy review.
- The APK version continues to increment automatically from the Actions run number.

## Notes

- Fix: `overflowBtn` was declared as `lateinit` but never initialized, causing `UninitializedPropertyAccessException` on app launch. Added overflow button creation and `ic_overflow` drawable.
- Fix: Added crash logger — uncaught exceptions are written to `Android/data/com.oanda.litechart/cache/dcc_crash_log.txt` (readable from Termux) to diagnose silent crashes without adb/logcat.
- Fix: Made `aiNewsRepo` lazy in MainViewModel (eager init of AiNewsRepository was crashing ViewModel construction).
- Fix: Reverted ViewModel initialization to `by viewModel()` with `AndroidViewModelFactory` for proper `Application` injection.
- App behavior preserved: alerts still poll and fire via WorkManager instead of a foreground service.
