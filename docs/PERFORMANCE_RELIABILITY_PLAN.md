# DCC Lite Chart — Performance and Calculation Integrity Plan

## Scope and safety contract

This project improves chart responsiveness and indicator correctness without changing trading rules, defaults, saved settings, alert semantics, drawings, or backup compatibility. Work is performed on `beta`; `main` is not modified without explicit approval.

A faster result is not acceptable if it changes historical values, live-bar behavior, HTF alignment, or alert decisions unintentionally. Every optimization must state its invalidation rules and be compared against the existing implementation on identical candle fixtures before it replaces the reference path.

## Current architecture (Beta baseline)

- Android/Kotlin host: `MainActivity.kt`, `OandaClient.kt`, `PriceAlertService.kt`.
- WebView chart: `app/src/main/assets/chart.html`.
- Chart renderer: bundled Lightweight Charts library.
- Indicator calculations and custom overlays currently live in the chart page's JavaScript.
- Live prices are batched by the Android host and delivered to JavaScript; the chart updates the candle immediately and schedules a full `recalcAllDCC()` pass.
- VP has a dedicated worker and active-candle volume update path, but gap-zone metadata is still refreshed against the cached lookback and the worker state needs parity tests.
- No dedicated automated indicator regression suite currently exists in `app/src/test` or `app/src/androidTest`.

## Findings to address

1. **Full-history work is still coupled to live updates.** `recalcAllDCC()` recalculates several moving averages, session ranges, swing/lookback anchors, daily/weekly/monthly anchors, VWAP paths, daily levels, ADX/TSM/SQZ and dashboard values. A live tick can therefore trigger repeated scans over the entire loaded history.
2. **Rendering and calculation have different lifecycles but are not fully isolated.** The overlay animation loops should only draw cached outputs; calculation must not be hidden inside render callbacks.
3. **HTF data consistency needs explicit validation.** Resampling, source timeframe selection, bucket boundaries, partial candles, and the choice of closed/live HTF bars must be consistent across MA, ADX, TSM, AVWAP and VP.
4. **Volume semantics need preservation.** OANDA candle volume is broker-provided activity/tick volume, not centralized traded volume. Binance volume is exchange volume. Resampling must sum real source volume and must not silently fabricate volume for missing/zero-volume bars.
5. **Live updates need back-pressure and ordering guarantees.** A slow calculation must never overwrite a newer candle snapshot; intermediate ticks may be coalesced for calculations while the latest OHLC and price display remain current.
6. **Network/history loading needs bounded concurrency and cancellation.** Switching symbol/timeframe should cancel stale work, avoid duplicate requests/streams, and prevent old results being applied after a newer selection.
7. **Failure paths must be observable.** Worker errors, stale responses, malformed bars, gaps and calculation exceptions should fail safely and leave the chart usable.

## Target architecture

### A. Canonical market-data layer

- Normalize every candle to finite `time/open/high/low/close/volume` values.
- Sort chronologically, deduplicate by candle open time, validate OHLC bounds, and explicitly mark the forming candle.
- Keep one canonical series per symbol/timeframe; derive HTF series with documented bucket rules where provider-native data is unavailable.
- Preserve provider-native volume and source metadata. Never convert missing volume to synthetic volume for volume-based indicators.
- Attach a monotonically increasing data revision to every accepted history/tail update.

### B. Calculation engine

- Create a calculation worker that owns indicator state and receives an initial history snapshot once per symbol/timeframe/config revision.
- After initialization, send only changed candle data and explicit config changes.
- Maintain per-indicator state (rolling sums, EMA/RMA seeds, extrema deques, cumulative PV/volume, session state and HTF bucket state) with deterministic reset/invalidation rules.
- Rebuild only when an input that affects historical output changes: symbol, timeframe, history window, indicator parameters, source, session/timezone rules, or a price-range/binning change where required.
- Tag every result with data/config revisions; discard stale results.
- Keep a reference/full-recalculation implementation for parity testing and safe fallback.

### C. Render pipeline

- Renderers consume immutable, already-computed snapshots.
- Separate candle updates, indicator-line updates, VP drawing, labels, drawings and dashboard refreshes.
- Update only series tails when the history prefix is unchanged; use full setData only for history replacement or a proven prefix change.
- Avoid canvas clears, DOM writes, style writes and label rebuilds when the visual signature is unchanged.
- Use a single coordinated animation scheduler rather than independent full-screen loops competing for frame time.
- Keep pan/zoom/crosshair interactions independent of calculation completion.

### D. Android/data pipeline

- Use one bounded request pipeline for history fetches, with cancellation and request-generation checks.
- Keep network, disk serialization and JSON parsing off the UI thread.
- Avoid reading/writing the full candle cache for every live tick; persist at controlled history/bar boundaries.
- Ensure one stream per symbol/account and close it deterministically on switch/pause/destroy.
- Coalesce tick delivery to the WebView while preserving the latest price/high/low and correct candle bucket.
- Do not let stale history responses replace data for a newer symbol/timeframe.

## Delivery phases

### Phase 0 — Baseline and safeguards
- Capture Beta commit/build baseline.
- Add a calculation/performance inventory and a reference test harness.
- Record representative fixtures for normal FX, metals, indices and crypto; include gaps, zero volume, DST/session boundaries, timeframe rollovers and long histories.
- Add JS syntax checks and Kotlin compilation to CI.

### Phase 1 — Data correctness
- Centralize candle validation, ordering, deduplication and HTF aggregation.
- Fix volume handling so missing/zero values are not invented.
- Verify live candle updates do not double-count volume and do not mutate closed candles.
- Add tests for bucket boundaries and provider-specific volume semantics.

### Phase 2 — Calculation isolation
- Move pure indicator calculations into a dedicated worker.
- Initialize once per dataset/config revision; use incremental state for live updates.
- Preserve current formulas first; only change formulas when a test demonstrates a correctness defect and the intended reference behavior is established.
- Compare worker output against the reference implementation within explicit numeric tolerances.

### Phase 3 — Rendering isolation
- Make overlay renderers pure consumers of cached results.
- Consolidate render scheduling and avoid redundant canvas/DOM work.
- Verify chart pan, zoom, manual vertical scaling, crosshair and drawings remain responsive while calculations run.

### Phase 4 — Android and network hardening
- Bound/cancel history requests; prevent stale results.
- Audit stream lifecycle, tick batching, persistence and WebView bridge payload size.
- Verify symbol/timeframe switches, background/foreground and reconnect behavior.

### Phase 5 — Regression and release gate
- Run build, JS syntax checks, indicator fixture parity tests, data-pipeline tests and manual device scenarios.
- Test all enabled indicators individually and together on M5/M15/H1/H4/D1, including long histories and active VP.
- Check no JS console errors, no stale worker responses, no duplicate streams, and no lost drawings/settings/alerts/backups.
- Promote to Main only after user approval.

## Acceptance criteria

- No indicator formula or signal rule changes without a documented, tested reason.
- Live price/candle display remains responsive while calculations are running.
- Live calculation messages are incremental after initial worker setup; no full-history serialization on ordinary ticks.
- Stale calculation results are rejected by revision.
- Historical and live values match the reference implementation within documented tolerances.
- No fabricated volume; no double-counted ticks/volume.
- No regression in symbol/timeframe selection, alert service, drawings, backups, settings persistence, chart scaling or navigation.
- CI build and automated checks pass; manual device validation is recorded separately from CI.

## Explicit non-goals

- Replacing Lightweight Charts or rebuilding the UI from scratch without measured evidence.
- Changing trading logic, thresholds, default parameters or alert timing merely to improve speed.
- Claiming real traded-volume/order-flow accuracy for OANDA tick-volume candles.
- Treating a successful APK build as proof of smooth device performance or indicator correctness.

## Beta engineering completion — 2026-12-23

The following additional data-path work is now implemented on `beta`:

- Added an access-ordered parsed-candle cache with both entry and estimated-byte limits. The cache stores the full persisted series, not only the currently visible tail, so requesting a longer history cannot silently discard older cached candles.
- Reused the parsed-series cache during cache-first startup and provider refreshes, avoiding repeated JSON parsing when revisiting recently used markets/timeframes.
- Deduplicated overlapping timeframe fetches. When the selected chart timeframe is also one of the MTF context feeds (for example M5), the provider history is fetched once and shared; the MTF slot is still limited to its existing 2,000-bar window.
- Added staged cold-start loading: a recent 2,000-bar chart is made interactive first, then the requested older history is backfilled using provider-specific older-only pagination. Warm starts with a complete cached bundle continue directly to the full requested history.
- Avoided rewriting a candle-history file when the provider refresh produces no OHLCV/time changes.
- Added a CI guard for cache bounds, timeframe request deduplication, bounded/interruptible history work, cancellation propagation, stale-response generation checks and memory-pressure cache release.

The existing chart formulas, thresholds, defaults, live-volume semantics, alert rules, saved drawings and backup format are unchanged by these optimizations.

### Validation boundary

GitHub Actions validates JavaScript syntax, chart-data regression fixtures, the Android data-pipeline invariants and Android compilation. These checks do not replace physical-device profiling. Touch latency, frame pacing, actual memory pressure, background/foreground reconnects and provider behavior on the user's network remain the final device-test items.
