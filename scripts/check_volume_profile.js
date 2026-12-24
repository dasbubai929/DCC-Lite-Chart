const assert = require('assert');
const fs = require('fs');
const vm = require('vm');

const html = fs.readFileSync('app/src/main/assets/chart.html', 'utf8');
const inlineScript = html.match(/<script>([\s\S]*?)<\/script>/)?.[1];
assert(inlineScript, 'inline chart script exists');
new vm.Script(inlineScript, { filename: 'chart.html:inline-script' });

const match = html.match(/function buildVolumeProfileBins\([\s\S]*?\n}\n/);
assert(match, 'Volume Profile bin builder exists');
const clampNum = (value, min, max, fallback) => {
  const n = Number(value);
  return Number.isFinite(n) ? Math.max(min, Math.min(max, n)) : fallback;
};
const build = vm.runInNewContext(`(${match[0]})`, { clampNum, Math });

function near(actual, expected, message) {
  assert(Math.abs(actual - expected) < 1e-8, `${message}: expected ${expected}, got ${actual}`);
}

const directional = [
  {open:1,high:4,low:0,close:3,volume:30},
  {open:3,high:5,low:1,close:2,volume:70}
];
const profile = build(directional, 0, 5, 5, 'Both', 70);
near(profile.totalVol, 100, 'total volume is conserved');
near(profile.buyBins.reduce((sum, volume) => sum + volume, 0), 30, 'buy volume is tracked independently');
near(profile.sellBins.reduce((sum, volume) => sum + volume, 0), 70, 'sell volume is tracked independently');
near(profile.deltaBins[2], -10, 'sentiment is signed per price row');
near(build(directional, 0, 5, 5, 'Bullish', 70).totalVol, 30, 'bullish filter remains effective');
near(build(directional, 0, 5, 5, 'Bearish', 70).totalVol, 70, 'bearish filter remains effective');

const uniform = build([{open:1,high:10,low:0,close:9,volume:100}], 0, 10, 10, 'Both', 70);
near(uniform.totalVol, 100, 'uniform candle volume is conserved');
uniform.bins.forEach(volume => near(volume, 10, 'uniform candle volume is distributed evenly'));
const flat = build([{open:5,high:5,low:5,close:5,volume:25}], 0, 10, 10, 'Both', 70);
near(flat.totalVol, 25, 'flat candle volume is conserved');
near(flat.bins[5], 25, 'flat candle is assigned to its price row');

const mixed = build([
  {open:1,high:9,low:1,close:8,volume:80},
  {open:4,high:5,low:4,close:4.5,volume:20}
], 1, 9, 8, 'Both', 70);
near(mixed.totalVol, 100, 'mixed candle volume is conserved');
assert(mixed.pocIdx >= 0 && mixed.pocIdx < 8, 'POC index is in range');
assert(mixed.vaLow <= mixed.pocIdx && mixed.vaHigh >= mixed.pocIdx, 'value area contains POC');

const renderSource = html.slice(html.indexOf('function renderOverlayFrame()'));
assert(renderSource.indexOf('ctx.clearRect(0, 0, w, h);') < renderSource.indexOf('buildVolumeProfileBins(sample'), 'changed renders clear old profile columns before drawing');
assert((renderSource.match(/ctx\.fillRect\(profileRight, barY, sentimentWidth, pixelBarH\);/g) || []).length === 1, 'sentiment renders once beside the histogram baseline');
assert(renderSource.includes('Math.min(requestedProfileRight, paneW - maxWidth)'), 'profile placement reserves space for the sentiment column');
console.log('Volume Profile regression checks passed.');
