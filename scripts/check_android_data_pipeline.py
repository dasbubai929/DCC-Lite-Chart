#!/usr/bin/env python3
"""Guard Android market-data performance and cancellation invariants."""
from pathlib import Path
import sys

client = Path("app/src/main/java/com/oanda/litechart/OandaClient.kt").read_text(encoding="utf-8")
activity = Path("app/src/main/java/com/oanda/litechart/MainActivity.kt").read_text(encoding="utf-8")

checks = {
    "access-ordered parsed candle cache": "LinkedHashMap<String, JSONArray>" in client,
    "parsed candle cache has byte bound": "candleCacheMaxBytes" in client and "candleCacheMaxEntries" in client,
    "disk cache is reused through parsed cache": "private fun loadCachedSeries(key: String)" in client and "val stored = loadCachedSeries(key)" in client,
    "unchanged history skips disk serialization": "if (!sameCandleHistory(stored!!, mergedHistory)) writeDiskCache(key, mergedHistory)" in client,
    "overlapping chart/MTF timeframes are deduplicated": "uniqueTimeframes.entries.map" in client and "fetchedByTimeframe.getValue(tf)" in client,
    "older-only Binance and OANDA backfill paths exist": "fetchOlderBinanceCandles" in client and "fetchOlderOandaCandles" in client,
    "cold starts defer older history until recent chart load": "initialHistoryCount" in activity and "Loading older history" in activity,
    "history work remains bounded and interruptible": "historyRequestSlots.withPermit" in client and "runInterruptible" in client,
    "coroutine cancellation is rethrown": "catch (e: CancellationException)" in client and "throw e" in client,
    "stale chart responses are generation-guarded": "requestGen != dataGen" in activity,
    "memory pressure clears parsed and bundle caches": "fun trimMemoryCache()" in client and "bundleCacheBytes = 0L" in client,
}
failed = [name for name, passed in checks.items() if not passed]
for name, passed in checks.items():
    print(("PASS" if passed else "FAIL") + "  " + name)
if failed:
    print(f"\n{len(failed)} Android data-pipeline invariant(s) failed.", file=sys.stderr)
    sys.exit(1)
print(f"\nAndroid data-pipeline invariants OK ({len(checks)} checks).")
