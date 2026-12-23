const fs = require('fs');
const vm = require('vm');
const html = fs.readFileSync('app/src/main/assets/chart.html', 'utf8');
const match = html.match(/function buildVolumeProfileBins\([\s\S]*?\n}\n/);
if (!match) throw new Error('Volume Profile core function not found in chart.html');

const clampNum = (value, min, max, fallback) => {
  const n = Number(value);
  return Number.isFinite(n) ? Math.max(min, Math.min(max, n)) : fallback;
};
const build = vm.runInNewContext('(' + match[0] + ')', { clampNum });

function assert(condition, message) {
  if (!condition) throw new Error(message);
}
function near(actual, expected, tolerance, message) {
  assert(Math.abs(actual - expected) <= tolerance, message + ': expected ' + expected + ', got ' + actual);
}

const uniform = build([{open:1,high:10,low:0,close:9,volume:100}], 0, 10, 10, 'Both', 70);
near(uniform.totalVol, 100, 1e-8, 'uniform candle volume conservation');
for (const row of uniform.bins) near(row, 10, 1e-8, 'uniform row allocation');

const flat = build([{open:5,high:5,low:5,close:5,volume:25}], 0, 10, 10, 'Both', 70);
near(flat.totalVol, 25, 1e-8, 'flat candle volume conservation');
near(flat.bins[5], 25, 1e-8, 'flat candle correct price row');

const directional = [
  {open:1,high:4,low:0,close:3,volume:30},
  {open:3,high:5,low:1,close:2,volume:70}
];
near(build(directional,0,5,5,'Bullish',70).totalVol,30,1e-8,'bullish filter');
near(build(directional,0,5,5,'Bearish',70).totalVol,70,1e-8,'bearish filter');

const mixed = build([
  {open:1,high:9,low:1,close:8,volume:80},
  {open:4,high:5,low:4,close:4.5,volume:20}
], 1, 9, 8, 'Both', 70);
near(mixed.totalVol,100,1e-8,'mixed candle volume conservation');
assert(mixed.pocIdx >= 0 && mixed.pocIdx < 8,'POC index bounds');
assert(mixed.vaLow <= mixed.pocIdx && mixed.vaHigh >= mixed.pocIdx,'value area contains POC');
console.log('Volume Profile regression checks passed.');


const dailyMatch = html.match(/function getOandaDailySessionStart\([\s\S]*?\n}\n/);
const rangeMatch = html.match(/function getDailyVolumeProfileStartIndex\([\s\S]*?\n}\n/);
const sampleMatch = html.match(/function selectVolumeProfileCandles\([\s\S]*?\n}\n/);
if (!dailyMatch || !rangeMatch || !sampleMatch) throw new Error('Daily-session Volume Profile helpers not found');
const getOandaDailySessionStart = vm.runInNewContext('(' + dailyMatch[0] + ')', { Intl, Date });
const getDailyVolumeProfileStartIndex = vm.runInNewContext('(' + rangeMatch[0] + ')', {
  getOandaDailySessionStart,
  Math,
  String,
  Number
});
const selectVolumeProfileCandles = vm.runInNewContext('(' + sampleMatch[0] + ')', {
  getDailyVolumeProfileStartIndex,
  clampNum,
  Array,
  Number,
  Math
});
function epoch(value) { return Math.floor(Date.parse(value) / 1000); }
assert(getOandaDailySessionStart(epoch('2026-01-15T21:59:00Z')) === epoch('2026-01-14T22:00:00Z'), 'OANDA winter session before boundary');
assert(getOandaDailySessionStart(epoch('2026-01-15T22:00:00Z')) === epoch('2026-01-15T22:00:00Z'), 'OANDA winter session at boundary');
assert(getOandaDailySessionStart(epoch('2026-07-15T20:59:00Z')) === epoch('2026-07-14T21:00:00Z'), 'OANDA summer session before boundary');
assert(getOandaDailySessionStart(epoch('2026-07-15T21:00:00Z')) === epoch('2026-07-15T21:00:00Z'), 'OANDA summer session at boundary');
const oandaBars = [
  {time:epoch('2026-01-14T21:55:00Z')},
  {time:epoch('2026-01-14T22:00:00Z')},
  {time:epoch('2026-01-15T12:00:00Z')},
  {time:epoch('2026-01-15T21:55:00Z')}
];
assert(getDailyVolumeProfileStartIndex(oandaBars,'OANDA LIVE') === 1, 'OANDA profile starts at current broker session');
const m1Bars = Array.from({length:1500}, (_,i) => ({time:epoch('2026-01-14T22:00:00Z') + i*60,open:1,high:2,low:0,close:1,volume:1}));
const dailyM1 = selectVolumeProfileCandles(m1Bars,'Daily Session','OANDA LIVE',288,NaN,NaN);
assert(dailyM1.length === 60, 'Daily Session VP selects only current-session M1 candles after the NY reset');
const rollingM1 = selectVolumeProfileCandles(m1Bars,'Rolling Lookback','OANDA LIVE',1440,NaN,NaN);
assert(rollingM1.length === 1440 && rollingM1[0].time === m1Bars[60].time, 'Rolling Lookback depth counts M1 bars');
const visibleM1 = selectVolumeProfileCandles(m1Bars,'Visible Range','OANDA LIVE',288,m1Bars[100].time,m1Bars[199].time);
assert(visibleM1.length === 100, 'Visible Range maps chart time bounds onto M1 candles');
const binanceM1 = Array.from({length:2880}, (_,i) => ({time:epoch('2026-01-14T00:00:00Z') + i*60,open:1,high:2,low:0,close:1,volume:1}));
const dailyBinance = selectVolumeProfileCandles(binanceM1,'Daily Session','BINANCE',1440,NaN,NaN);
assert(dailyBinance.length === 1440 && dailyBinance[0].time === binanceM1[1440].time, 'Binance Daily Session VP resets at UTC midnight using M1 data');
const binanceBars = [
  {time:epoch('2026-01-14T23:55:00Z')},
  {time:epoch('2026-01-15T00:00:00Z')},
  {time:epoch('2026-01-15T00:05:00Z')}
];
assert(getDailyVolumeProfileStartIndex(binanceBars,'BINANCE') === 1, 'Binance profile resets at UTC midnight');
