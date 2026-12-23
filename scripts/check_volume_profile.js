const fs = require('fs');
const vm = require('vm');
const html = fs.readFileSync('app/src/main/assets/chart.html', 'utf8');
const match = html.match(/function buildVolumeProfileBins\\([\\s\\S]*?\\n      }\\n/);
if (!match) throw new Error('Volume Profile core function not found in chart.html');

const clampNum = (value, min, max, fallback) => {
  const n = Number(value);
  return Number.isFinite(n) ? Math.max(min, Math.min(max, n)) : fallback;
};
const build = vm.runInNewContext('(' + match[0].replace(/^function /, 'function ') + ')', { clampNum });

function assert(condition, message) {
  if (!condition) throw new Error(message);
}
function near(actual, expected, tolerance, message) {
  assert(Math.abs(actual - expected) <= tolerance, message + ': expected ' + expected + ', got ' + actual);
}

// A 100-unit candle spread evenly over ten equal rows must conserve its total.
const uniform = build([{open:1,high:10,low:0,close:9,volume:100}], 0, 10, 10, 'Both', 70);
near(uniform.totalVol, 100, 1e-8, 'uniform candle volume conservation');
for (const row of uniform.bins) near(row, 10, 1e-8, 'uniform row allocation');

// A zero-range candle must not be silently discarded.
const flat = build([{open:5,high:5,low:5,close:5,volume:25}], 0, 10, 10, 'Both', 70);
near(flat.totalVol, 25, 1e-8, 'flat candle volume conservation');
near(flat.bins[5], 25, 1e-8, 'flat candle correct price row');

// Bullish/bearish filters must retain only the matching candle totals.
const directional = [
  {open:1,high:4,low:0,close:3,volume:30},
  {open:3,high:5,low:1,close:2,volume:70}
];
near(build(directional,0,5,5,'Bullish',70).totalVol,30,1e-8,'bullish filter');
near(build(directional,0,5,5,'Bearish',70).totalVol,70,1e-8,'bearish filter');

// Unequal candle ranges still allocate their full volume, never one full copy per row.
const mixed = build([
  {open:1,high:9,low:1,close:8,volume:80},
  {open:4,high:5,low:4,close:4.5,volume:20}
], 1, 9, 8, 'Both', 70);
near(mixed.totalVol,100,1e-8,'mixed candle volume conservation');
assert(mixed.pocIdx >= 0 && mixed.pocIdx < 8,'POC index bounds');
assert(mixed.vaLow <= mixed.pocIdx && mixed.vaHigh >= mixed.pocIdx,'value area contains POC');
console.log('Volume Profile regression checks passed (volume conservation, flat candles, direction filters, POC and value-area bounds).');
