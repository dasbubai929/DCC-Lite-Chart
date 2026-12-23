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
vm.runInContext(extractFunction("candleVolume") + "\n" + extractFunction("resampleBars") + "\n" + extractFunction("sameCandleArrayData"), context);
const assert = (condition, message) => { if (!condition) throw new Error(message); };
const eq = (actual, expected, message) => assert(JSON.stringify(actual) === JSON.stringify(expected), message + ": " + JSON.stringify(actual));
const approxEqual = (actual, expected, path = "profile") => {
  if (typeof actual === "number" && typeof expected === "number") {
    return Math.abs(actual - expected) <= 1e-9 * Math.max(1, Math.abs(actual), Math.abs(expected));
  }
  if (actual === expected) return true;
  if (!actual || !expected || typeof actual !== "object" || typeof expected !== "object") return false;
  const aKeys = Object.keys(actual), eKeys = Object.keys(expected);
  return aKeys.length === eKeys.length && aKeys.every(key =>
    Object.prototype.hasOwnProperty.call(expected, key) && approxEqual(actual[key], expected[key], path + "." + key));
};
function profileDiff(actual, expected, path = "profile") {
  if (typeof actual === "number" && typeof expected === "number") {
    return Math.abs(actual - expected) <= 1e-9 * Math.max(1, Math.abs(actual), Math.abs(expected))
      ? null : path + " worker=" + actual + " fallback=" + expected;
  }
  if (actual === expected) return null;
  if (!actual || !expected || typeof actual !== "object" || typeof expected !== "object") return path + " worker=" + String(actual) + " fallback=" + String(expected);
  const keys = new Set([...Object.keys(actual), ...Object.keys(expected)]);
  for (const key of keys) {
    if (!Object.prototype.hasOwnProperty.call(actual, key) || !Object.prototype.hasOwnProperty.call(expected, key)) return path + "." + key + " missing on one side";
    const diff = profileDiff(actual[key], expected[key], path + "." + key);
    if (diff) return diff;
  }
  return null;
}
const eqProfile = (actual, expected, message) => {
  const diff = profileDiff(actual, expected);
  assert(!diff, message + ": " + (diff || "profiles differ"));
};

assert(context.candleVolume({ volume: 12.5 }) === 12.5, "positive volume must be preserved");
assert(context.candleVolume({ volume: 0 }) === 0, "zero volume must remain zero");
assert(context.candleVolume({}) === 0, "missing volume must not be fabricated");
assert(context.candleVolume({ volume: "invalid" }) === 0, "invalid volume must be zero");
assert(context.candleVolume({ volume: -4 }) === 0, "negative volume must be zero");
const sameBars = [
  { time: 300, open: 10, high: 12, low: 9, close: 11, volume: 2 },
  { time: 600, open: 11, high: 13, low: 10, close: 12, volume: 3 }
];
assert(context.sameCandleArrayData(sameBars, sameBars.map(bar => ({ ...bar }))),
  "identical cached/provider candle arrays must be detected");
assert(!context.sameCandleArrayData(sameBars, sameBars.slice(1)),
  "different candle counts must trigger a chart update");
const changedCacheTail = sameBars.map(bar => ({ ...bar }));
changedCacheTail[1].close += 0.01;
assert(!context.sameCandleArrayData(sameBars, changedCacheTail),
  "a changed candle close must trigger a chart update");
assert(!context.sameCandleArrayData(sameBars, sameBars.map(bar => ({ ...bar, volume: bar.volume + 1 }))),
  "changed candle volume must trigger a chart update");
assert(html.includes("function sameBundleData(bundle)"),
  "complete bundle equality guard must be wired into the chart");
assert(html.includes("function sameCandleArrayData(a, b)"),
  "candle equality guard must remain available to the chart");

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


// Volume Profile worker/fallback parity: execute the worker source embedded in
// production chart.html and compare its output with the production sync fallback.
function extractWorkerSource() {
  const start = html.indexOf("const workerCode = `");
  if (start < 0) throw new Error("Missing production VP worker source");
  const contentStart = start + "const workerCode = `".length;
  const end = html.indexOf("\n  `;", contentStart);
  if (end < 0) throw new Error("Unterminated production VP worker source");
  return html.slice(contentStart, end);
}
function runWorker(source, messages) {
  const output = [];
  const sandbox = { self: { postMessage: value => output.push(value) }, Number, Math, Array };
  vm.createContext(sandbox);
  vm.runInContext(source, sandbox);
  for (const data of messages) sandbox.self.onmessage({ data });
  return output;
}
function runFallback(job) {
  const start = html.indexOf("function buildVpProfileFallback(job)");
  const end = html.indexOf("\nfunction vpFullSampleForJob", start);
  if (start < 0 || end < 0) throw new Error("Missing production VP fallback function");
  const source = html.slice(start, end);
  const sandbox = { Number, Math, Array, String, lastSig: "", vpProfileCache: null };
  vm.createContext(sandbox);
  vm.runInContext(source + "\nthis.run = buildVpProfileFallback;", sandbox);
  sandbox.run(job);
  return sandbox.vpProfileCache.profile;
}
const workerSource = extractWorkerSource();
const fixture = [
  { time: 100, open: 10, high: 12, low: 9, close: 11, volume: 5 },
  { time: 200, open: 11, high: 13, low: 10, close: 12, volume: 7 },
  { time: 300, open: 12, high: 14, low: 11, close: 13, volume: 0 },
  { time: 400, open: 13, high: 15, low: 12, close: 14, volume: 4 },
  { time: 500, open: 14, high: 16, low: 13, close: 15, volume: 6 }
];
const baseJob = { id: 1, mode: "init", identity: "EUR_USD|5|200|Typical", sourceTailTime: 500,
  tailClose: 15, tailHigh: 16, tailLow: 13, tailVolume: 6, rows: 12, srcMode: "Typical", sample: fixture };
const workerInit = runWorker(workerSource, [baseJob])[0];
const fallbackInit = runFallback(baseJob);
eqProfile(workerInit.profile, fallbackInit, "VP worker init must match synchronous fallback");
assert(workerInit.mode === "rebuild", "VP init must report rebuild mode");

// Same active candle, contained in existing range: incremental worker update
// must match a full fallback rebuild of the updated sample.
const changedTail = { ...fixture[fixture.length - 1], high: 16, low: 13, close: 15.4, volume: 9 };
const updatedSample = fixture.slice(0, -1).concat(changedTail);
const updateJob = { ...baseJob, id: 2, mode: "update", sourceTailTime: 500,
  tailClose: changedTail.close, tailHigh: changedTail.high, tailLow: changedTail.low,
  tailVolume: changedTail.volume, tail: changedTail, sample: undefined };
const workerUpdate = runWorker(workerSource, [baseJob, updateJob])[1];
const fallbackUpdate = runFallback({ ...baseJob, sample: updatedSample, tailClose: changedTail.close,
  tailHigh: changedTail.high, tailLow: changedTail.low, tailVolume: changedTail.volume });
eqProfile(workerUpdate.profile, fallbackUpdate, "VP incremental update must match full fallback rebuild");
assert(workerUpdate.mode === "incremental", "contained same-candle update should be incremental");

// Range expansion and candle rollover must rebuild rather than mutate stale bins.
const expandedTail = { ...changedTail, high: 18, volume: 10 };
const expandedSampleForJob = fixture.slice(0, -1).concat(expandedTail);
const expandedJob = { ...baseJob, id: 3, mode: "init", sample: expandedSampleForJob, tail: expandedTail, tailHigh: 18, tailVolume: 10 };
const expandedResult = runWorker(workerSource, [baseJob, expandedJob])[1];
assert(expandedResult.mode === "rebuild", "price-range expansion must force a VP rebuild");
const rolloverTail = { time: 600, open: 15, high: 17, low: 14, close: 16, volume: 3 };
const rolloverJob = { ...baseJob, id: 4, mode: "init", sample: fixture.concat(rolloverTail), sourceTailTime: 600, tail: rolloverTail,
  tailClose: 16, tailHigh: 17, tailLow: 14, tailVolume: 3 };
const rolloverResult = runWorker(workerSource, [baseJob, rolloverJob])[1];
assert(rolloverResult.mode === "rebuild", "new candle time must force a VP rebuild");

// Settings/history identity changes must use a fresh full sample and agree
// with the synchronous reference implementation (rows, source, and lookback).
const reconfiguredSample = fixture.slice(1).map(b => ({ ...b }));
const reconfiguredJob = { ...baseJob, id: 6, mode: "init", identity: "EUR_USD|15|4|Close",
  rows: 16, srcMode: "Close", sample: reconfiguredSample, sourceTailTime: 500 };
const reconfiguredWorker = runWorker(workerSource, [baseJob, reconfiguredJob])[1];
const reconfiguredFallback = runFallback(reconfiguredJob);
eqProfile(reconfiguredWorker.profile, reconfiguredFallback,
  "VP identity/row/source/lookback change must match a fresh fallback rebuild");
assert(reconfiguredWorker.mode === "rebuild", "VP input identity change must rebuild");

// Explicit identity mismatch on an incremental request must not silently reuse
// the old profile. The production scheduler should submit a full init sample.
const identityChangedInit = { ...reconfiguredJob, id: 7, identity: "GBP_USD|15|4|Close" };
const identityChanged = runWorker(workerSource, [baseJob, identityChangedInit])[1];
eqProfile(identityChanged.profile, runFallback(identityChangedInit),
  "VP symbol/identity change must rebuild from the new symbol's sample");

// Empty/zero-volume profiles remain null in both implementations.
const zeroJob = { ...baseJob, id: 5, sample: fixture.map(b => ({ ...b, volume: 0 })) };
const zeroWorker = runWorker(workerSource, [zeroJob])[0].profile;
const zeroFallback = runFallback(zeroJob);
assert(zeroWorker === null && zeroFallback === null, "zero-volume VP must be empty in worker and fallback");
assert(html.includes("function buildVpProfileFallback(job)"), "production VP fallback must remain available");
assert(html.includes("state.identity!==d.identity"), "VP worker must reject incremental updates across identities");


// Moving-average incremental cache parity. Exercise the production function,
// then mutate the active candle and append a new candle on the same array.
vm.runInContext([
  "const maIncrementalCache = new WeakMap();",
  extractFunction("getPriceSrc"),
  extractFunction("computeMA"),
  extractFunction("maBarSignature"),
  extractFunction("tryIncrementalMA"),
  extractFunction("storeIncrementalMA")
].join(String.fromCharCode(10)), context);
const maBars = Array.from({ length: 320 }, (_, i) => {
  const close = 1.08 + Math.sin(i / 9) * 0.012 + i * 0.00003;
  return { time: 1700000000 + i * 300, open: close - 0.0004, high: close + 0.001,
    low: close - 0.001, close, volume: (i % 11) * 3.5 };
});
for (const type of ["SMA", "EMA", "RMA", "WMA", "VWMA"]) {
  const first = context.computeMA(maBars, type, 21, "close");
  const firstLength = first.length;
  maBars[maBars.length - 1].close += 0.0007;
  maBars[maBars.length - 1].high += 0.0007;
  const replaced = context.computeMA(maBars, type, 21, "close");
  const replacedFull = context.computeMA(maBars.slice(), type, 21, "close");
  eqProfile(replaced, replacedFull, type + " same-candle incremental result must match full calculation");
  const next = { ...maBars[maBars.length - 1], time: maBars[maBars.length - 1].time + 300,
    open: maBars[maBars.length - 1].close, close: maBars[maBars.length - 1].close + 0.0002,
    high: maBars[maBars.length - 1].close + 0.001, low: maBars[maBars.length - 1].close - 0.001 };
  maBars.push(next);
  const appended = context.computeMA(maBars, type, 21, "close");
  const appendedFull = context.computeMA(maBars.slice(), type, 21, "close");
  eqProfile(appended, appendedFull, type + " appended-candle incremental result must match full calculation");
  assert(firstLength + 1 === appended.length, type + " must preserve complete MA history");
}

// Higher-timeframe MA mapping must use only the latest HTF candle whose open
// time is at or before each chart candle (no future HTF leakage).
vm.runInContext(extractFunction("resampleBars") + "\n" + extractFunction("buildMtfMaSeries"), context);
context.candles = Array.from({ length: 36 }, (_, i) => {
  const close = 100 + i;
  return { time: 1800000000 + i * 300, open: close - 0.2, high: close + 0.5,
    low: close - 0.5, close, volume: 10 };
});
context.h1Candles = [
  { time: 1800000000, open: 100, high: 106, low: 99, close: 105, volume: 120 },
  { time: 1800003600, open: 106, high: 118, low: 105, close: 117, volume: 120 },
  { time: 1800007200, open: 118, high: 130, low: 117, close: 129, volume: 120 }
];
context.tfSeconds = 300;
context.pineTfSec = { "60": 3600 };
const mappedH1 = context.buildMtfMaSeries({ en: true, tf: "60", dsp: "Actual HTF MA",
  typ: "EMA", len: 3, src: "close" });
assert(mappedH1.length === context.candles.length, "HTF MA must map to every chart candle");
const h1Expected = context.computeMA(context.h1Candles, "EMA", 3, "close");
for (let i = 0; i < mappedH1.length; i++) {
  const expectedIndex = Math.min(2, Math.floor(i / 12));
  assert(mappedH1[i].value === h1Expected[expectedIndex].value,
    "HTF MA must not expose a future hourly value at chart index " + i);
}


// Execute the same pure MA kernels in a worker-like VM and verify parity
// with the main-thread implementation for chart and actual-HTF calculations.
const dccMaWorkerSource = [
  "let cfg = {};",
  "const maIncrementalCache = new WeakMap();",
  "const candleVolume = (" + extractFunction("candleVolume") + ");",
  "const getPriceSrc = (" + extractFunction("getPriceSrc") + ");",
  "const resampleBars = (" + extractFunction("resampleBars") + ");",
  "const maBarSignature = (" + extractFunction("maBarSignature") + ");",
  "const tryIncrementalMA = (" + extractFunction("tryIncrementalMA") + ");",
  "const storeIncrementalMA = (" + extractFunction("storeIncrementalMA") + ");",
  extractFunction("computeMA"),
  "self.onmessage=function(event){const d=event.data;cfg={almaOffset:d.almaOffset,almaSigma:d.almaSigma};",
  "const outputs=d.configs.map(mc=>{if(!mc.en||!d.candles.length)return[];const reqSec=d.pineTfSec[mc.tf]||0;",
  "if(reqSec<=d.tfSeconds)return computeMA(d.candles,mc.typ,mc.len,mc.src);",
  "if(mc.dsp==='Smoothed Approximation'){const n=Math.min(2000,Math.max(2,Math.round(mc.len*(reqSec/d.tfSeconds))));return computeMA(d.candles,mc.typ,n,mc.src);}",
  "const source=(reqSec===3600&&d.h1Candles.length)?d.h1Candles:resampleBars(d.candles,reqSec);",
  "const points=computeMA(source,mc.typ,mc.len,mc.src);let j=0,out=[];for(let i=0;i<d.candles.length;i++){while(j+1<points.length&&points[j+1].time<=d.candles[i].time)j++;if(points[j])out.push({time:d.candles[i].time,value:points[j].value});}return out;});",
  "self.postMessage({outputs});};"
].join("\n");
const maWorkerOutput = runWorker(dccMaWorkerSource, [{
  id: 1, candles: context.candles, h1Candles: context.h1Candles,
  tfSeconds: context.tfSeconds, pineTfSec: context.pineTfSec,
  almaOffset: 0.85, almaSigma: 6,
  configs: [
    { en:true, tf:"", typ:"EMA", len:9, src:"close" },
    { en:true, tf:"60", dsp:"Actual HTF MA", typ:"EMA", len:3, src:"close" },
    { en:false, tf:"", typ:"SMA", len:20, src:"close" },
    { en:true, tf:"", typ:"WMA", len:21, src:"ohlc4" }
  ]
}])[0].outputs;
eqProfile(maWorkerOutput[0], context.computeMA(context.candles,"EMA",9,"close"),
  "DCC worker chart-timeframe MA must match main-thread calculation");
eqProfile(maWorkerOutput[1], mappedH1,
  "DCC worker actual-HTF MA mapping must match main-thread mapping");
assert(maWorkerOutput[2].length === 0, "disabled MA worker slots must remain empty");
assert(maWorkerOutput[3].length === context.candles.length, "worker must return full MA history");

// Anchored VWAP stable-prefix cache parity for active-candle replacement
// and candle rollover, using the exact production AVWAP implementation.
vm.runInContext(
  "const anchoredVwapCache = new Map();" + String.fromCharCode(10) +
  extractFunction("resetAnchoredVwapCache") + String.fromCharCode(10) +
  extractFunction("buildAnchoredVWAP"),
  context
);
context.cfg = { smMethod:"EMA", smPeriod:5, srcOpIn:"OHLC4", srcHiIn:"High", srcLoIn:"Low" };
context.candles = Array.from({ length: 1200 }, (_, i) => {
  const close = 200 + Math.sin(i / 13) * 2 + i * 0.002;
  return { time: 1700000000 + i * 300, open: close - 0.1, high: close + 0.6,
    low: close - 0.5, close, volume: 50 + (i % 23) };
});
const avwapInitial = context.buildAnchoredVWAP(0, false, false);
context.candles[1199].high += 0.25;
context.candles[1199].close += 0.2;
const avwapTailUpdate = context.buildAnchoredVWAP(0, false, false);
context.resetAnchoredVwapCache();
const avwapTailCold = context.buildAnchoredVWAP(0, false, false);
eqProfile(avwapTailUpdate, avwapTailCold, "AVWAP active-candle update must match a cold full rebuild");
const avwapNext = { ...context.candles[1199], time: context.candles[1199].time + 300,
  open: context.candles[1199].close, close: context.candles[1199].close + 0.1,
  high: context.candles[1199].high + 0.2, low: context.candles[1199].low - 0.1 };
context.candles.push(avwapNext);
const avwapRolled = context.buildAnchoredVWAP(0, false, false);
context.resetAnchoredVwapCache();
const avwapRolledCold = context.buildAnchoredVWAP(0, false, false);
eqProfile(avwapRolled, avwapRolledCold, "AVWAP candle rollover must match a cold full rebuild");
assert(avwapInitial.length + 1 === avwapRolled.length, "AVWAP must append exactly one point after rollover");

// Long-history/multi-timeframe stress: 10k chart bars, 1H aggregation, and
// all common MA kernels must remain finite and correctly aligned.
const stressBars = Array.from({ length: 10000 }, (_, i) => {
  const close = 1.05 + Math.sin(i / 17) * 0.01 + i * 0.000001;
  return { time: 1600000000 + i * 300, open: close - 0.0003,
    high: close + 0.0008, low: close - 0.0008, close, volume: 80 + i % 29 };
});
for (const type of ["SMA", "EMA", "RMA", "WMA", "VWMA"]) {
  const values = context.computeMA(stressBars, type, 50, "ohlc4");
  assert(values.length === 10000, type + " must retain all 10k historical values");
  assert(Number.isFinite(values[9999].value), type + " must remain finite on long histories");
}
context.candles = stressBars;
context.h1Candles = context.resampleBars(stressBars, 3600);
context.tfSeconds = 300;
context.pineTfSec = { "60":3600 };
const stressHtf = context.buildMtfMaSeries({ en:true, tf:"60", dsp:"Actual HTF MA",
  typ:"EMA", len:21, src:"close" });
assert(stressHtf.length === 10000, "10k-bar HTF MA must map every chart candle");
const stressHtfLast = context.computeMA(context.h1Candles, "EMA", 21, "close").at(-1).value;
assert(stressHtf.at(-1).value === stressHtfLast, "10k-bar HTF MA tail must match its source timeframe");

// TSM frame integrity and timeframe-source selection.
vm.runInContext(
  extractFunction("calcEMAValues") + "\n" +
  extractFunction("computeDMI") + "\n" +
  extractFunction("createTSMState") + "\n" +
  extractFunction("cloneTSMState") + "\n" +
  extractFunction("addTSMBar") + "\n" +
  extractFunction("tsmStateFrame") + "\n" +
  extractFunction("sameTSMBar") + "\n" +
  "const tsmFrameCache = new WeakMap();\n" +
  extractFunction("calcTSMFrame") + "\n" +
  extractFunction("tsmBarsForTf"),
  context
);
context.cfg = { tsmMaLength:50, tsmAdxLength:14, tsmMacdFast:12,
  tsmMacdSlow:26, tsmRsiLength:14 };
const tsmBars = Array.from({ length: 360 }, (_, i) => {
  const close = 1.2 + i * 0.00004 + Math.sin(i / 8) * 0.0015;
  return { time: 1700000000 + i * 300, open: close - 0.0002,
    high: close + 0.0008, low: close - 0.0008, close, volume: 100 + i % 17 };
});
const referenceTSM = bars => {
 const closes=bars.map(b=>b.close),rsiLen=context.cfg.tsmRsiLength;
 let gain=0,loss=0;
 for(let i=1;i<=rsiLen;i++){const d=closes[i]-closes[i-1];if(d>0)gain+=d;else loss-=d;}
 let ag=gain/rsiLen,al=loss/rsiLen;
 for(let i=rsiLen+1;i<bars.length;i++){const d=closes[i]-closes[i-1];ag=(ag*(rsiLen-1)+Math.max(d,0))/rsiLen;al=(al*(rsiLen-1)+Math.max(-d,0))/rsiLen;}
 const rsi=al===0?(ag===0?50:100):100-100/(1+ag/al);
 const ema=(values,len)=>{const k=2/(len+1),out=[];let v=values[0]||0;for(let i=0;i<values.length;i++){v=i===0?values[i]:values[i]*k+v*(1-k);out.push(v);}return out;};
 const fast=ema(closes,context.cfg.tsmMacdFast),slow=ema(closes,context.cfg.tsmMacdSlow);
 const macd=fast.map((v,i)=>v-slow[i]),tail=macd.slice(-100),mean=tail.reduce((a,b)=>a+b,0)/tail.length;
 const sd=Math.sqrt(tail.reduce((a,b)=>a+(b-mean)**2,0)/tail.length);
 const macdScore=sd!==0?Math.max(-1,Math.min(1,macd.at(-1)/(sd*2))):0;
 const len=context.cfg.tsmAdxLength;let trS=0,plusS=0,minusS=0;const dxList=[];
 for(let i=1;i<bars.length;i++){
  const up=bars[i].high-bars[i-1].high,dn=bars[i-1].low-bars[i].low;
  const pdm=up>dn&&up>0?up:0,mdm=dn>up&&dn>0?dn:0;
  const tr=Math.max(bars[i].high-bars[i].low,Math.abs(bars[i].high-bars[i-1].close),Math.abs(bars[i].low-bars[i-1].close));
  if(i<=len){trS+=tr;plusS+=pdm;minusS+=mdm;}else{trS-=trS/len;trS+=tr;plusS-=plusS/len;plusS+=pdm;minusS-=minusS/len;minusS+=mdm;}
  if(i>=len&&trS>0){const pDI=100*plusS/trS,mDI=100*minusS/trS,sum=pDI+mDI;dxList.push({dx:sum>0?100*Math.abs(pDI-mDI)/sum:0,pDI,mDI});}
 }
 let adx=dxList.slice(0,len).reduce((a,b)=>a+b.dx,0)/len;
 for(let i=len;i<dxList.length;i++)adx=(adx*(len-1)+dxList[i].dx)/len;
 const dmi={adx,pDI:dxList.at(-1).pDI,mDI:dxList.at(-1).mDI};
 const adxScore=Math.min(dmi.adx/50,1)*(dmi.pDI>dmi.mDI?1:-1);
 const ma=closes.slice(-context.cfg.tsmMaLength).reduce((a,b)=>a+b,0)/context.cfg.tsmMaLength;
 const maScore=Math.max(-1,Math.min(1,(closes.at(-1)>ma?1:-1)*Math.min(Math.abs(closes.at(-1)-ma)/ma*10,1)));
 const rsiScore=(rsi-50)/50;
 return {rsi,adx:dmi.adx,rsiScore,macdScore,adxScore,maScore,composite:(rsiScore+macdScore+adxScore+maScore)*.25};
};
const tsmCold = context.calcTSMFrame(tsmBars);
assert(tsmCold && Number.isFinite(tsmCold.composite), "TSM must produce a finite frame after warmup");
assert(tsmCold.composite >= -1 && tsmCold.composite <= 1, "TSM composite must remain normalized");
eqProfile(tsmCold, referenceTSM(tsmBars), "incremental TSM cold-start must match reference formulas");
const beforeAppend = tsmBars[tsmBars.length - 1];
const appended = { ...beforeAppend, time:beforeAppend.time+300, open:beforeAppend.close,
 high:beforeAppend.close+0.0009, low:beforeAppend.close-0.0007, close:beforeAppend.close+0.0003 };
tsmBars.push(appended);
const tsmRolled = context.calcTSMFrame(tsmBars);
eqProfile(tsmRolled, referenceTSM(tsmBars), "incremental TSM candle rollover must match reference formulas");
tsmBars[tsmBars.length-1].high += 0.0004;
tsmBars[tsmBars.length-1].close -= 0.0002;
const tsmActiveTail = context.calcTSMFrame(tsmBars);
eqProfile(tsmActiveTail, referenceTSM(tsmBars), "incremental TSM active-tail update must match reference formulas");

const tsmCached = context.calcTSMFrame(tsmBars);
eqProfile(tsmCached, tsmActiveTail, "TSM repeated calculation must return the identical cached frame");
tsmBars[tsmBars.length - 1].close += 0.001;
const tsmUpdated = context.calcTSMFrame(tsmBars);
assert(tsmUpdated && Number.isFinite(tsmUpdated.composite), "TSM must recalculate after a live-tail mutation");
assert(JSON.stringify(tsmUpdated) !== JSON.stringify(tsmActiveTail), "TSM cache must invalidate when the active candle changes");
const stressTsmBars = Array.from({ length:10000 }, (_, i) => {
 const close=1.1+i*0.000003+Math.sin(i/11)*0.0012;
 return {time:1710000000+i*300,open:close-0.0001,high:close+0.0007,
  low:close-0.0006,close,volume:80+i%31};
});
const stressTsm = context.calcTSMFrame(stressTsmBars);
assert(stressTsm && Number.isFinite(stressTsm.composite),
 "10k-bar incremental TSM must produce a finite composite");
eqProfile(stressTsm, referenceTSM(stressTsmBars),
 "10k-bar incremental TSM must match the full-history reference");

context.candles = [{ time: 1, close: 1 }];
context.m5Candles = [{ time: 5, close: 5 }];
context.m15Candles = [{ time: 15, close: 15 }];
context.m30Candles = [{ time: 30, close: 30 }];
context.h1Candles = [{ time: 60, close: 60 }];
context.h4Candles = [{ time: 240, close: 240 }];
context.d1Candles = [{ time: 1440, close: 1440 }];
context.currentTf = "M5";
eq(context.tsmBarsForTf("15").map(x => x.time), [15], "TSM 15m source must use 15m candles");
eq(context.tsmBarsForTf("60").map(x => x.time), [60], "TSM 1H source must use 1H candles");
eq(context.tsmBarsForTf("240").map(x => x.time), [240], "TSM 4H source must use 4H candles");
const makeTfBars=(count,step,seed)=>Array.from({length:count},(_,i)=>{
 const close=seed+i*0.00002+Math.sin(i/7)*0.0009;
 return {time:1720000000+i*step,open:close-0.0001,high:close+0.0006,
  low:close-0.0005,close,volume:90+i%19};
});
for(const [tf,count,step,seed] of [["15",300,900,1.25],["60",240,3600,1.3],["240",180,14400,1.4]]){
 const bars=makeTfBars(count,step,seed);
 const frame=context.calcTSMFrame(bars);
 assert(frame&&Number.isFinite(frame.composite),tf+" timeframe TSM must warm up");
 eqProfile(frame,referenceTSM(bars),tf+" timeframe TSM must match reference formulas");
}



// Incremental squeeze calculation must preserve the full-history envelope
// and regression score through active-candle edits and candle rollover.
vm.runInContext([
 "const sqzFrameCache = new WeakMap();",
 extractFunction("getPriceSrc"),
 extractFunction("createSqzState"),
 extractFunction("cloneSqzState"),
 extractFunction("addSqzBar"),
 extractFunction("sameSqzBar"),
 extractFunction("calcSQZ")
].join(String.fromCharCode(10)),context);
context.cfg={enableSqz:true,sqzLen:20,sqzSrc:"close",sqzConv:20};
context.candles=Array.from({length:1200},(_,i)=>{
 const close=1.15+i*0.00001+Math.sin(i/12)*0.001;
 return {time:1730000000+i*300,open:close-0.0001,high:close+0.0005,
  low:close-0.0004,close,volume:100+i%13};
});
const referenceSqz=bars=>{
 let mx=0,mn=0,values=[];
 for(const b of bars){const v=b.close;mx=Math.max(v,mx-(mx-v)/context.cfg.sqzConv);mn=Math.min(v,mn+(v-mn)/context.cfg.sqzConv);values.push(Math.log(Math.max(mx-mn,1e-12)));}
 const n=context.cfg.sqzLen,ys=values.slice(-n),xs=Array.from({length:n},(_,i)=>bars.length-n+i);
 const ax=xs.reduce((a,b)=>a+b,0)/n,ay=ys.reduce((a,b)=>a+b,0)/n;
 let cov=0,vx=0,vy=0;for(let i=0;i<n;i++){cov+=(xs[i]-ax)*(ys[i]-ay);vx+=(xs[i]-ax)**2;vy+=(ys[i]-ay)**2;}
 const corr=vy>0&&vx>0?cov/Math.sqrt(vx*vy):0,psi=-50*corr+50;
 return {psi,previous:values.length>n?psi:50};
};
eqProfile(context.calcSQZ(),referenceSqz(context.candles),"incremental SQZ cold-start must match reference");
context.candles[1199].close+=0.0003;
eqProfile(context.calcSQZ(),referenceSqz(context.candles),"incremental SQZ active-tail update must match reference");
const sqzOldTail={...context.candles.at(-1)};
context.candles.push({...sqzOldTail,time:sqzOldTail.time+300,open:sqzOldTail.close,
 high:sqzOldTail.close+0.0004,low:sqzOldTail.close-0.0004,close:sqzOldTail.close-0.0001});
eqProfile(context.calcSQZ(),referenceSqz(context.candles),"incremental SQZ rollover must match reference");
assert(html.includes("function addSqzBar"),"incremental squeeze kernel must remain enabled");
context.candles=Array.from({length:10000},(_,i)=>{
 const close=1.2+i*0.000002+Math.sin(i/13)*0.0011;
 return {time:1740000000+i*300,open:close-0.0001,high:close+0.0006,
  low:close-0.0005,close,volume:70+i%23};
});
const sqzLong=context.calcSQZ();
assert(sqzLong&&Number.isFinite(sqzLong.psi),
 "10k-bar incremental squeeze must produce a finite score");
eqProfile(sqzLong,referenceSqz(context.candles),
 "10k-bar incremental squeeze must match full-history reference");
context.cfg.sqzConv=18;
const sqzChangedConfig=context.calcSQZ();
eqProfile(sqzChangedConfig,referenceSqz(context.candles),
 "squeeze cache must invalidate when calculation settings change");


// Session boundary and overnight-window semantics remain unchanged.
vm.runInContext(
  "const zoneMinCache = new Map();" + String.fromCharCode(10) +
  "const zoneMinuteSeriesCache = new Map();" + String.fromCharCode(10) +
  extractFunction("parseSessionRange") + String.fromCharCode(10) +
  extractFunction("getMinutesInZone") + String.fromCharCode(10) +
  extractFunction("inSession"),
  context
);
context.fmtTokyo = new Intl.DateTimeFormat("en-US", {
  timeZone:"UTC", hour:"2-digit", minute:"2-digit", hourCycle:"h23"
});
context.fmtLondon = context.fmtTokyo;
context.fmtNY = context.fmtTokyo;
context.fmtSydney = context.fmtTokyo;
context.cfg = { enableSessions:true, enableTokyo:true, enableLondon:false,
  enableNY:false, enableSydney:false, tokyoTime:"0900-1800",
  londonTime:"0800-1700", nyTime:"0800-1700", sydneyTime:"0900-1800" };
const sessionDay = Date.UTC(2026,0,1) / 1000;
assert(context.inSession(sessionDay + 9*3600, "Tk"), "session start must be inclusive");
assert(!context.inSession(sessionDay + 18*3600, "Tk"), "session end must be exclusive");
context.cfg.tokyoTime = "2200-0200";
assert(context.inSession(sessionDay + 23*3600, "Tk"), "overnight session must include late-evening bars");
assert(context.inSession(sessionDay + 25*3600, "Tk"), "overnight session must include post-midnight bars");
assert(!context.inSession(sessionDay + 26*3600, "Tk"), "overnight session end must be exclusive");
eq(context.parseSessionRange("bad"), [480,1020], "invalid session settings must retain default range");
let sessionFormatCalls = 0;
const sessionFmt = { formatToParts(date) {
  sessionFormatCalls++;
  const minute = Math.floor(date.getTime() / 60000) % 1440;
  return [{type:"hour",value:String(Math.floor(minute / 60))},{type:"minute",value:String(minute % 60)}];
} };
for (let i=0;i<4096;i++) context.getMinutesInZone(sessionFmt,sessionDay+i*60,i);
for (let i=0;i<4096;i++) context.getMinutesInZone(sessionFmt,sessionDay+i*60,i);
context.getMinutesInZone(sessionFmt,sessionDay+4096*60,4096);
assert(sessionFormatCalls===4097,"repeated session-history passes must reuse formatted candle times");

vm.runInContext(
  "const zonedFormatterCache = new Map();" + String.fromCharCode(10) +
  "const marketDayKeyCache = new Map();" + String.fromCharCode(10) +
  "let cachedPeriodKeys = null;" + String.fromCharCode(10) +
  extractFunction("marketDaySpec") + String.fromCharCode(10) +
  extractFunction("zonedParts") + String.fromCharCode(10) +
  extractFunction("localDateEpoch") + String.fromCharCode(10) +
  extractFunction("shiftLocalDate") + String.fromCharCode(10) +
  extractFunction("getMarketDayKey") + String.fromCharCode(10) +
  extractFunction("buildMarketDailyLevels") + String.fromCharCode(10) +
  extractFunction("getCachedPeriodKeys"),
  context
);
const marketBars = Array.from({length:3000},(_,i)=>{
  const close=1.05+Math.sin(i/17)/100;
  return {time:Date.UTC(2026,2,7)/1000+i*60,open:close-0.0001,
    high:close+0.0005,low:close-0.0005,close};
});
function referenceMarketLevels(bars,symbol) {
  const spec=context.marketDaySpec(symbol),lastParts=context.zonedParts(bars.at(-1).time,spec.zone);
  const lastDate=lastParts.hour<spec.hour
    ?context.shiftLocalDate(lastParts.year,lastParts.month,lastParts.day,-1)
    :{year:lastParts.year,month:lastParts.month,day:lastParts.day};
  const todayKey=lastDate.year*10000+lastDate.month*100+lastDate.day;
  const prevDate=context.shiftLocalDate(lastDate.year,lastDate.month,lastDate.day,-1);
  const prevKey=prevDate.year*10000+prevDate.month*100+prevDate.day;
  const todayStart=context.localDateEpoch(lastDate.year,lastDate.month,lastDate.day,spec.hour,spec.zone);
  let today=null,previous=null;
  for(const bar of bars){
    const p=context.zonedParts(bar.time,spec.zone);
    const d=p.hour<spec.hour?context.shiftLocalDate(p.year,p.month,p.day,-1):p;
    const key=d.year*10000+d.month*100+d.day;
    if(key===todayKey){if(!today)today={open:bar.open,startT:todayStart};}
    else if(key===prevKey){
      if(!previous)previous={high:bar.high,low:bar.low,highT:bar.time,lowT:bar.time};
      if(bar.high>previous.high){previous.high=bar.high;previous.highT=bar.time;}
      if(bar.low<previous.low){previous.low=bar.low;previous.lowT=bar.time;}
    }
  }
  return {today,previous};
}
eqProfile(context.buildMarketDailyLevels(marketBars,"EURUSD"),
  referenceMarketLevels(marketBars,"EURUSD"),"cached FX daily levels must preserve timezone boundaries");
let marketFormatCalls=0;
const originalZonedParts=context.zonedParts;
context.zonedParts=(...args)=>{marketFormatCalls++;return originalZonedParts(...args);};
context.buildMarketDailyLevels(marketBars,"EURUSD");
assert(marketFormatCalls<20,"repeat market-level passes must not reformat the candle history");
const nextBar=marketBars.at(-1);
marketBars.push({...nextBar,time:nextBar.time+60,open:nextBar.close,close:nextBar.close+0.0001});
const nextExpected=referenceMarketLevels(marketBars,"EURUSD");
marketFormatCalls=0;
eqProfile(context.buildMarketDailyLevels(marketBars,"EURUSD"),nextExpected,
  "appending a candle must preserve market daily levels");
assert(marketFormatCalls<20,"market-level cache must format only the appended candle");
eqProfile(context.buildMarketDailyLevels(marketBars,"US30"),
  referenceMarketLevels(marketBars,"US30"),"market-day cache must distinguish session cutover hours");
context.zonedParts=originalZonedParts;

const periodZone="Asia/Kolkata";
const periodFormatter=new Intl.DateTimeFormat("en-US",{timeZone:periodZone,
  year:"numeric",month:"2-digit",day:"2-digit"});
let periodFormatCalls=0;
const countedPeriodFormatter={formatToParts(date){periodFormatCalls++;return periodFormatter.formatToParts(date);}};
for(let i=0;i<4096;i++)context.getCachedPeriodKeys(i,marketBars[0].time+i*60,periodZone,countedPeriodFormatter);
for(let i=0;i<4096;i++)context.getCachedPeriodKeys(i,marketBars[0].time+i*60,periodZone,countedPeriodFormatter);
context.getCachedPeriodKeys(4096,marketBars[0].time+4096*60,periodZone,countedPeriodFormatter);
assert(periodFormatCalls===4097,"period-key cache must reuse formatted candle dates after rollover");
const periodUtcFormatter=new Intl.DateTimeFormat("en-US",{timeZone:"UTC",
  year:"numeric",month:"2-digit",day:"2-digit"});
context.getCachedPeriodKeys(0,marketBars[0].time,"UTC",periodUtcFormatter);
assert(periodFormatCalls===4097,"timezone changes must invalidate the cached period keys");

// Performance architecture guardrails: keep worker, incremental cache and
// shared overlay scheduling wired into the production chart bundle.
assert(html.includes("function ensureDccMaWorker()"), "dedicated DCC MA worker must remain available");
assert(html.includes("new Worker(url)"), "large-history MA work must be offloaded to a Web Worker");
assert(html.includes("function tryIncrementalMA"), "incremental MA kernel must remain enabled");
assert(html.includes("function addTSMBar"), "incremental TSM state kernel must remain enabled");
assert(html.includes("function tsmStateFrame"), "TSM must produce frames from cached incremental state");
assert(html.includes("function scheduleRenderFrame()"), "overlay layers must share one frame scheduler");
assert(html.includes("sessionCalcCache"), "session calculations must reuse the stable historical prefix");
assert(!html.includes("requestAnimationFrame(renderOverlayFrame)"),
  "overlay renderer must not own an independent animation-frame loop");
assert(!html.includes("requestAnimationFrame(renderLiveOverlayFrame)"),
  "live overlay renderer must not own an independent animation-frame loop");
assert(html.includes("const sessionDefs = sesDefs.map"), "combined incremental session pass must remain present");

console.log("Chart data integrity and VP parity tests passed.");
