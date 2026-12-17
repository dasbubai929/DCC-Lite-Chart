#!/usr/bin/env node
"use strict";

// Focused regression tests for the chart's canonical volume helpers.
// The production functions are extracted from chart.html so tests exercise
// the exact code shipped in the WebView rather than a duplicated reimplementation.
const fs = require("fs");
const vm = require("vm");
const html = fs.readFileSync("app/src/main/assets/chart.html", "utf8");

function extractFunction(name) {
  const marker = "function " + name + "(";
  const start = html.indexOf(marker);
  if (start < 0) throw new Error("Missing production function: " + name);
  const open = html.indexOf("{", start);
  let depth = 0, quote = null, escaped = false, lineComment = false, blockComment = false;
  for (let i = open; i < html.length; i++) {
    const c = html[i], n = html[i + 1];
    if (lineComment) { if (c === "\n") lineComment = false; continue; }
    if (blockComment) { if (c === "*" && n === "/") { blockComment = false; i++; } continue; }
    if (quote) {
      if (escaped) escaped = false;
      else if (c === "\\") escaped = true;
      else if (c === quote) quote = null;
      continue;
    }
    if (c === "/" && n === "/") { lineComment = true; i++; continue; }
    if (c === "/" && n === "*") { blockComment = true; i++; continue; }
    if (c === "\"" || c === "'" || c === "`") { quote = c; continue; }
    if (c === "{") depth++;
    if (c === "}" && --depth === 0) return html.slice(start, i + 1);
  }
  throw new Error("Unterminated production function: " + name);
}

const context = {};
vm.createContext(context);
vm.runInContext(extractFunction("candleVolume") + "\n" + extractFunction("resampleBars"), context);
const assert = (condition, message) => { if (!condition) throw new Error(message); };
const eq = (actual, expected, message) => assert(JSON.stringify(actual) === JSON.stringify(expected), message + ": " + JSON.stringify(actual));

assert(context.candleVolume({ volume: 12.5 }) === 12.5, "positive volume must be preserved");
assert(context.candleVolume({ volume: 0 }) === 0, "zero volume must remain zero");
assert(context.candleVolume({}) === 0, "missing volume must not be fabricated");
assert(context.candleVolume({ volume: "invalid" }) === 0, "invalid volume must be zero");
assert(context.candleVolume({ volume: -4 }) === 0, "negative volume must be zero");

const bars = [
  { time: 300, open: 10, high: 12, low: 9, close: 11, volume: 2.5 },
  { time: 420, open: 11, high: 13, low: 10, close: 12, volume: 0 },
  { time: 599, open: 12, high: 14, low: 11, close: 13 },
  { time: 600, open: 13, high: 15, low: 12, close: 14, volume: 4 }
];
const aggregated = context.resampleBars(bars, 300);
eq(aggregated, [
  { time: 300, open: 10, high: 14, low: 9, close: 13, volume: 2.5 },
  { time: 600, open: 13, high: 15, low: 12, close: 14, volume: 4 }
], "resampling must preserve OHLC and sum only real volume");
eq(context.resampleBars([{ time: 1, open: 1, high: 1, low: 1, close: 1 }], 60)[0].volume, 0,
  "all-missing-volume bucket must remain zero");

// Guard the Android/WebView live-volume contract against accidental regressions.
const kotlin = fs.readFileSync("app/src/main/java/com/oanda/litechart/OandaClient.kt", "utf8");
const activity = fs.readFileSync("app/src/main/java/com/oanda/litechart/MainActivity.kt", "utf8");
assert(kotlin.includes('json.optString("q", "0")'), "Binance aggregate trade quantity must be consumed");
assert(kotlin.includes("onTick(mid, epochSec, 1.0)"), "OANDA must remain explicitly tick-activity based");
assert(activity.includes("tkVolumeDelta += volumeDelta"), "Android batching must accumulate volume deltas");
assert(activity.includes("$hi, $lo, $volume"), "Android bridge must pass the accumulated volume");
assert(html.includes("window.onLiveTick = function(price, epochSec, hi, lo, volumeDelta)"),
  "chart live tick must accept provider volume delta");
console.log("Chart data integrity tests passed.");
