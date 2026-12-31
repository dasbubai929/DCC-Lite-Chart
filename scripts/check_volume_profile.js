const fs = require('fs');
const path = require('path');
const vm = require('vm');
const html = fs.readFileSync(path.resolve(__dirname, '../app/src/main/assets/chart.html'), 'utf8');
const inlineChartScript = html.split('<script>')[1]?.split('</script>')[0];
assert(inlineChartScript, 'inline chart script exists');
new vm.Script(inlineChartScript, { filename: 'chart.html:inline-script' });
assert(inlineChartScript.indexOf('window.onLiveTick = function') < inlineChartScript.indexOf('const tzList'), 'live tick bridge is registered before chart initialization');
const savedConfigGuard = "const hadSavedConfigBeforeBaseline = safeGetItem('dcc_ma_vwap_cfg_v8') !== null;";
assert(inlineChartScript.includes(savedConfigGuard), 'first-launch baseline guard is declared from saved config before migrations');
assert(inlineChartScript.indexOf(savedConfigGuard) < inlineChartScript.indexOf('let cfg = loadSavedConfig()'), 'saved-config existence is captured before config migrations');

const match = html.match(/function buildVolumeProfileBins\([^\n]*\}/);
const addMatch = html.match(/function addVolumeProfileCandleToBins\([\s\S]*?\n\}/);
const finishMatch = html.match(/function finishVolumeProfile\([\s\S]*?\n\}/);
if (!match || !addMatch || !finishMatch) throw new Error('Volume Profile core helpers not found in chart.html');

const clampNum = (value, min, max, fallback) => {
  const n = Number(value);
  return Number.isFinite(n) ? Math.max(min, Math.min(max, n)) : fallback;
};
const addBins = vm.runInNewContext('(' + addMatch[0] + ')', { Math, Number, clampNum });
const finishProfile = vm.runInNewContext('(' + finishMatch[0] + ')', { clampNum, Math });
const build = vm.runInNewContext('(' + match[0] + ')', { clampNum, addVolumeProfileCandleToBins:addBins, finishVolumeProfile:finishProfile });

// Independent transcription of DGT's source-row allocation and polarity rules.
// This oracle deliberately uses the Pine loop/index formula rather than the
// app's overlap implementation, so the two paths can be compared row by row.
function buildDgtReference(sample, low, high, rowCount, volumeType, pct) {
  const bins = new Array(rowCount).fill(0);
  const upBins = new Array(rowCount).fill(0);
  const downBins = new Array(rowCount).fill(0);
  const step = (high - low) / rowCount;
  for (const bar of sample) {
    const hi = Number(bar.high), lo = Number(bar.low), vol = Number(bar.volume);
    const range = Math.max(hi - lo, 0.01);
    const isUp = String(volumeType).toLowerCase().includes('pressure')
      ? (Number(bar.close) - lo) > (hi - Number(bar.close))
      : Number(bar.close) > Number(bar.open);
    const first = Math.max(Math.floor((lo - low) / step), 0);
    const last = Math.min(Math.floor((hi - low) / step), rowCount - 1);
    for (let i = first; i <= last; i++) {
      const price = low + i * step;
      let fraction;
      if (lo >= price && hi > price + step) fraction = (price + step - lo) / range;
      else if (hi <= price + step && lo < price) fraction = (hi - price) / range;
      else if (lo >= price && hi <= price + step) fraction = 1;
      else fraction = step / range;
      const allocated = vol * fraction;
      bins[i] += allocated;
      if (isUp) upBins[i] += allocated;
      else downBins[i] += allocated;
    }
  }
  return finishDgtReference(bins, upBins, downBins, pct);
}

function finishDgtReference(bins, upBins, downBins, pct) {
  let totalVol = 0, maxVol = 0, pocIdx = 0;
  for (let i = 0; i < bins.length; i++) {
    totalVol += bins[i];
    if (bins[i] > maxVol) { maxVol = bins[i]; pocIdx = i; }
  }
  let vaLow = pocIdx, vaHigh = pocIdx, vaVol = bins[pocIdx];
  const target = Math.max(totalVol, 1e-10) * Number(pct) / 100;
  let iterations = 0;
  while (vaVol < target && iterations < bins.length * 2) {
    iterations++;
    if (vaLow === 0 && vaHigh === bins.length - 1) break;
    const up = vaHigh < bins.length - 1 ? bins[vaHigh + 1] : 0;
    const down = vaLow > 0 ? bins[vaLow - 1] : 0;
    if (up >= down) { vaHigh++; vaVol += up; }
    else { vaLow--; vaVol += down; }
  }
  return { bins, upBins, downBins, totalVol, maxVol, pocIdx, vaLow, vaHigh };
}

const dgtFixtures = [
  {open:100,high:108,low:98,close:106,volume:73},
  {open:106,high:111,low:101,close:103,volume:45},
  {open:103,high:109,low:102,close:108,volume:29},
  {open:108,high:110,low:104,close:104,volume:51}
];
for (const method of ['Bar Polarity','Bar Buying/Selling Pressure']) {
  const appProfile = build(dgtFixtures,98,111,13,method,68);
  const dgtProfile = buildDgtReference(dgtFixtures,98,111,13,method,68);
  for (let i=0;i<13;i++) {
    near(appProfile.bins[i],dgtProfile.bins[i],1e-8,'DGT row volume allocation matches app row '+i+' ('+method+')');
    near(appProfile.upBins[i],dgtProfile.upBins[i],1e-8,'DGT buy volume matches app row '+i+' ('+method+')');
    near(appProfile.downBins[i],dgtProfile.downBins[i],1e-8,'DGT sell volume matches app row '+i+' ('+method+')');
  }
  assert(appProfile.pocIdx===dgtProfile.pocIdx && appProfile.vaLow===dgtProfile.vaLow && appProfile.vaHigh===dgtProfile.vaHigh,
    'DGT POC and 68% value-area boundaries match app ('+method+')');
}


function assert(condition, message) {
  if (!condition) throw new Error(message);
}
function near(actual, expected, tolerance, message) {
  assert(Math.abs(actual - expected) <= tolerance, message + ': expected ' + expected + ', got ' + actual);
}

assert(inlineChartScript.includes('const x = rawX + it.rel;') && inlineChartScript.includes('items.push({ text: k.name'), 'DO/PDH/PDL tags move with the latest chart candle instead of the pane edge');
assert(inlineChartScript.includes('ctx.lineTo(rawX, y)') && !inlineChartScript.includes('rightEdgeLabels'), 'key-level lines and labels share a chart-relative endpoint');
assert(html.includes('KL Lane Offset / Gap')&&html.includes('${cfg.labOffset}')&&html.includes("clampNum(cfg.labOffset, 0, 100, 9)"), 'chart-relative key-level spacing controls remain available');
const layoutMatch = html.match(/function calculateChartAnchoredVolumeProfileLayout\([\s\S]*?\n\}/);
assert(layoutMatch, 'chart-anchored Volume Profile layout helper exists');
const calculateProfileLayout = vm.runInNewContext('(' + layoutMatch[0] + ')', { Math, Number });
for (const scenario of [
  {left:120,width:180,side:150,bar:7,labels:84,sentiment:true},
  {left:260,width:180,side:150,bar:5,labels:90,sentiment:true},
  {left:500,width:260,side:220,bar:10,labels:100,sentiment:true},
  {left:220,width:120,side:0,bar:6,labels:0,sentiment:false},
  {left:900,width:180,side:150,bar:7,labels:84,sentiment:true}
]) {
  const layout = calculateProfileLayout(scenario.left,scenario.width,scenario.side,scenario.bar,scenario.labels,scenario.sentiment);
  assert(layout && Math.abs(layout.profileLeft-scenario.left)<1e-8, 'profile left edge remains attached to its chart coordinate');
  assert(Math.abs(layout.profileRight-(scenario.left+scenario.width))<1e-8, 'profile width remains stable when viewport space is tight');
  const expectedRightEdge = scenario.left + scenario.width + (scenario.sentiment && scenario.side > 0 ? 4 + scenario.side : 0) + (scenario.labels > 0 ? 2 * scenario.bar + 2 + scenario.labels : 0);
  assert(Math.abs(layout.rightEdge-expectedRightEdge)<1e-8, 'sentiment and price labels remain grouped with the profile when enabled, without adding phantom width when disabled');
}
assert(inlineChartScript.includes('profileRangeEndCenter + barPx / 2 + barPx'), 'profile keeps a one-bar gap from the profile range end');
assert(inlineChartScript.includes('ts.logicalToCoordinate(profileRangeEndIndex)'), 'profile anchor is transformed from chart logical coordinates');
assert(!inlineChartScript.includes('constrainVolumeProfileViewport') && !inlineChartScript.includes('setVisibleLogicalRange({from:range.from+shift'), 'Volume Profile never clamps or shifts the chart viewport');
assert(!inlineChartScript.includes('calculateNonOverlappingVolumeProfileLayout('), 'screen-space gutter layout is removed');
assert(html.includes('rightOffset: 14') && html.includes('DEFAULT_RIGHT_OFFSET = 14') && html.includes('to: n + DEFAULT_RIGHT_OFFSET') && !html.includes("upd('vpRightOffset'") && !html.includes('<span>Right Offset</span>'), 'chart keeps a fixed compact navigation margin without an obsolete VP/bar-offset setting');
const profileLabelXMatch = html.match(/function getProfilePriceLabelX\([\s\S]*?\n\}/);
assert(profileLabelXMatch, 'VP labels use a candle-spacing offset from the sentiment bars');
const getProfilePriceLabelX = vm.runInNewContext('(' + profileLabelXMatch[0] + ')', { Math });
const profileLabelX = getProfilePriceLabelX(200,40,8,true);
assert(profileLabelX===262 && profileLabelX-2-(200+4+40)===16, 'POC/VAH/VAL tags keep two chart bars between sentiment bars and label backgrounds');
assert(getProfilePriceLabelX(300,40,16,true)-profileLabelX===116, 'profile labels move with their anchor and zoom with chart bar spacing');
assert(inlineChartScript.includes('getProfilePriceLabelX(profileRight, maxSentimentWidth, barPx, sideWidth > 0)'), 'two-bar clearance starts after the widest rendered sentiment column');
assert(html.includes('vpSentimentWidthPct: 100') && html.includes('Maximum Sentiment Width (% of VP Width)') && html.includes('desiredMaxWidth * sentimentWidthPct / 100'), 'sentiment width follows the full DGT profile-width scale before safe gutter fitting');
assert(html.includes('vpSentimentMinWidthPct: 0') && html.includes('Minimum Visible Sentiment Width (% of VP Width)') && html.includes('sentimentMinWidth'), 'sentiment bars have no artificial minimum width');
assert(html.includes('vpNumBars: 100') && html.includes('cfg.vpNumBars === 72) cfg.vpNumBars = 100'), 'profile defaults and migrates to DGT 100 price rows');
assert(html.includes('const rowFillPct = clampNum(cfg.vpBarThickness, 10, 90, 80)') && html.includes('Profile Row Fill (%)') && html.includes('rowH*rowFillPct/100'), 'main profile rows use DGT 80% bin-height geometry');
assert(html.includes('Math.max(1, rowH * rowFillPct / 100)'), 'POC/VAH/VAL line thickness follows DGT row geometry');
assert(html.includes('vpBuySellColumnOpacity: 100') && html.includes('vpSentimentMinWidthPct: 0'), 'DGT sentiment defaults have full palette opacity and no artificial minimum width');
const sentimentMatch = html.match(/function calculateBuySellSentimentColumn\([\s\S]*?\n\}/);
assert(sentimentMatch && sentimentMatch[0].includes('2*buy-(buy+sell)') && sentimentMatch[0].includes('Math.abs(bbp)/maxVolume*width'), 'sentiment uses DGT signed buy-pressure delta and proportional width');
const calculateSentiment = vm.runInNewContext('(' + sentimentMatch[0] + ')', {Math,Number});
const positiveSentiment = calculateSentiment(75,25,100,120,0);
const negativeSentiment = calculateSentiment(25,75,100,120,0);
const balancedSentiment = calculateSentiment(50,50,100,120,0);
near(positiveSentiment.delta,50,1e-10,'DGT sentiment positive buy-minus-sell delta');
near(positiveSentiment.width,60,1e-10,'DGT sentiment width scales by absolute imbalance / maximum row volume');
near(negativeSentiment.delta,-50,1e-10,'DGT sentiment negative buy-minus-sell delta');
near(negativeSentiment.width,60,1e-10,'DGT negative sentiment width uses absolute imbalance');
near(balancedSentiment.width,0,1e-10,'balanced buy/sell row has zero DGT sentiment width');
assert(html.includes('function getVolumeProfileBuySellPalette()') && html.includes('buy: cfg.vpBuyColor') && html.includes('sell: cfg.vpSellColor'), 'Volume Profile defines one master buy/sell colour palette');
assert(html.includes('cfg.vpHistBuyColor') && html.includes('cfg.vpHistSellColor') && html.includes('hexToRgba(cfg.vpHistBuyColor') && html.includes('hexToRgba(cfg.vpHistSellColor') && html.includes('buyFill : sellFill'), 'bottom volume histogram uses its own customizable buy/sell colours and shared opacity');
assert(html.includes('const vpPalette = getVolumeProfileBuySellPalette()') && html.includes('const upColor = vpPalette.buy, downColor = vpPalette.sell'), 'profile and buy/sell sentiment use the same Volume Profile colours');
assert(html.includes('Buy Colour (Profile &amp; Sentiment)') && html.includes('Sell Colour (Profile &amp; Sentiment)') && html.includes('VOLUME HISTOGRAM'), 'settings separate Volume Histogram controls from Volume Profile & Sentiment colours');
assert(html.includes('const sentimentWidthPct = clampNum(cfg.vpSentimentWidthPct, 10, 120, 100)') && html.includes('max="120"') && html.includes('cfg.vpSentimentWidthPct != null ? cfg.vpSentimentWidthPct : 100'), 'sentiment histogram uses the DGT-equivalent profile width by default');
assert(html.includes('const sentimentBarH=Math.max(1,rowH*rowFillPct/100)') && html.includes('rowH-sentimentBarH'), 'sentiment rows use the same DGT 80% bin-height geometry and stay vertically centered');
assert(html.includes("buildDevelopingVolumeProfilePoc(sample,vpLow,vpHigh,rowCount,cfg.vpPolarityMethod||'Bar Polarity',rangeChartBars,getVolumeProfileTfSeconds(currentTf))"), 'developing POC uses chart-timeframe grouping over the selected lower-timeframe source candles');
assert(html.includes('for (const b of rangeChartBars)') && html.includes('rangeChartBars = candles.slice(startIndex, Math.max(startIndex + 1, lo))'), 'DGT profile range is fixed from the chart-timeframe OHLC range');
assert(html.includes('let developingPocCache=null') && html.includes('if(now-developingPocCache.updatedAt<150)return developingPocCache.points'), 'developing POC is cached and throttled during live candle updates');
assert(html.includes('const profileRangeBars = Math.max(1, rangeChartBars.length || candles.length);'), 'profile width uses chart-window bars consistently across source timeframes');
assert(inlineChartScript.includes('calculateChartAnchoredVolumeProfileLayout(') && inlineChartScript.includes('ts.logicalToCoordinate(profileRangeEndIndex)'), 'profile layout anchors to the selected profile range in chart logical coordinates');
assert(inlineChartScript.includes('layoutProfilePriceLabels(profileLabels)') && !inlineChartScript.includes('paneW - width - 2') && !inlineChartScript.includes('it.x + width > paneW'), 'profile price tags remain chart-anchored and are not hidden at viewport edges');
const profileLabelLayoutMatch = html.match(/function layoutProfilePriceLabels\([\s\S]*?\n\}/);
assert(profileLabelLayoutMatch, 'crowded profile price tags can be separated without changing their horizontal anchor');
const layoutProfilePriceLabels = vm.runInNewContext('(' + profileLabelLayoutMatch[0] + ')', { Math, Number });
const profileLabelLayout = layoutProfilePriceLabels([{x:-40,y:-25},{x:120,y:6},{x:120,y:7},{x:120,y:94},{x:120,y:125}]);
assert(profileLabelLayout.length===5 && profileLabelLayout.every(label=>label.drawY===label.y), 'POC/VAH/VAL tags preserve exact price coordinates even outside the viewport');
assert(profileLabelLayout[0].x===-40 && profileLabelLayout[0].drawY===-25 && profileLabelLayout[4].drawY===125, 'off-screen profile labels remain chart-anchored and naturally clipped');

const uniform = build([{open:1,high:10,low:0,close:9,volume:100}], 0, 10, 10, 'Both', 70);
assert(!Object.hasOwn(uniform,'gaps') && !Object.hasOwn(uniform,'supply') && !Object.hasOwn(uniform,'demand') && !Object.hasOwn(uniform,'hvn') && !Object.hasOwn(uniform,'lvn'), 'profile results omit removed gap, zone, and node data');
near(uniform.totalVol, 100, 1e-8, 'uniform candle volume conservation');
for (const row of uniform.bins) near(row, 10, 1e-8, 'uniform row allocation');
near(uniform.upBins.reduce((a,b)=>a+b,0),100,1e-8,'bar polarity classifies a bullish candle as up volume');
near(uniform.downBins.reduce((a,b)=>a+b,0),0,1e-8,'bar polarity classifies a bullish candle with no down volume');

const flat = build([{open:5,high:5,low:5,close:5,volume:25}], 0, 10, 10, 'Both', 70);
near(flat.totalVol, 25, 1e-8, 'flat candle volume conservation');
near(flat.bins[5], 25, 1e-8, 'flat candle correct price row');

const directional = [
  {open:1,high:4,low:0,close:3,volume:30},
  {open:3,high:5,low:1,close:2,volume:70}
];
const directionalProfile = build(directional,0,5,5,'Both',70);
near(directionalProfile.totalVol,100,1e-8,'directional sample volume conservation');
near(directionalProfile.upBins.reduce((a,b)=>a+b,0),30,1e-8,'bar polarity classifies up candles using close greater than open');
near(directionalProfile.downBins.reduce((a,b)=>a+b,0),70,1e-8,'bar polarity classifies down candles using close less than or equal to open');
const pressure = build([{open:1,high:10,low:0,close:2,volume:50}],0,10,10,'Bar Buying/Selling Pressure',68);
near(pressure.upBins.reduce((a,b)=>a+b,0),0,1e-8,'buying/selling pressure classifies a low-close candle as down volume even when close exceeds open');
near(pressure.downBins.reduce((a,b)=>a+b,0),50,1e-8,'pressure method preserves full down-volume allocation');

const mixed = build([
  {open:1,high:9,low:1,close:8,volume:80},
  {open:4,high:5,low:4,close:4.5,volume:20}
], 1, 9, 8, 'Both', 70);
near(mixed.totalVol,100,1e-8,'mixed candle volume conservation');
assert(mixed.pocIdx >= 0 && mixed.pocIdx < 8,'POC index bounds');
assert(mixed.vaLow <= mixed.pocIdx && mixed.vaHigh >= mixed.pocIdx,'value area contains POC');

const profileResult = finishProfile([0,1,4,12,4,1,0],[0,1,2,7,2,1,0],[0,0,2,5,2,0,0],70);
assert(profileResult.vaLow <= profileResult.pocIdx && profileResult.vaHigh >= profileResult.pocIdx,'value area contains POC');
assert(profileResult.totalVol > 0 && profileResult.maxVol === 12,'profile exposes peak and total volume');

const pocBuilderMatch = html.match(/function buildDevelopingVolumeProfilePoc\([\s\S]*?\n\}/);
const historyFpMatch = html.match(/function getVolumeProfileHistoryFingerprint\([\s\S]*?\n\}/);
assert(pocBuilderMatch && historyFpMatch, 'developing POC path builder and history fingerprint helper exist');
const _fpF64 = new Float64Array(1);
const _fpU32 = new Uint32Array(_fpF64.buffer);
const historyFp = vm.runInNewContext('(' + historyFpMatch[0] + ')', {String,Number,Math,_vpFpF64:_fpF64,_vpFpU32:_fpU32});
const buildDevelopingPoc = vm.runInNewContext('(' + pocBuilderMatch[0] + ')', {addVolumeProfileCandleToBins:addBins,getVolumeProfileHistoryFingerprint:historyFp,Math,Number,Array,performance:{now:()=>1000},developingPocCache:null});
const developingChartBars = [
  {time:100,open:1,high:4,low:0,close:3,volume:30},
  {time:400,open:3,high:5,low:1,close:2,volume:70},
  {time:700,open:2,high:5,low:1,close:4,volume:20}
];
const developingSourceBars = [
  {time:100,open:1,high:4,low:0,close:3,volume:30},
  {time:160,open:3,high:5,low:1,close:2,volume:70},
  {time:400,open:2,high:5,low:1,close:4,volume:20}
];
const developingPath = buildDevelopingPoc(developingSourceBars,0,5,5,'Bar Polarity',developingChartBars,300);
assert(developingPath.length===3 && developingPath[0].time===100 && developingPath[0].price===2 && developingPath[1].time===400 && developingPath[2].time===700, 'developing POC is accumulated from source candles and stepped at chart-timeframe boundaries like DGT');
assert(developingPath.every(p=>p.price>=0&&p.price<=5), 'developing POC keeps DGT fixed profile price bins instead of expanding its range while progressing');
const mutatedHistorySource = [
  {time:100,open:1,high:1,low:0,close:0.5,volume:5000},
  {time:160,open:3,high:5,low:1,close:2,volume:70},
  {time:400,open:2,high:5,low:1,close:4,volume:20}
];
const mutatedPath = buildDevelopingPoc(mutatedHistorySource,0,5,5,'Bar Polarity',developingChartBars,300);
assert(mutatedPath[1].price !== developingPath[1].price, 'developing POC cache invalidates when historical candle OHLC/volume changes');
assert(html.includes('rangeChartBars = candles.slice(startIndex, Math.max(startIndex + 1, lo))') && html.includes('for (const b of rangeChartBars)'), 'DGT profile price range is taken from chart-timeframe bars, not the lower-timeframe source bars');
assert(html.includes("buildDevelopingVolumeProfilePoc(sample,vpLow,vpHigh,rowCount,cfg.vpPolarityMethod||'Bar Polarity',rangeChartBars,getVolumeProfileTfSeconds(currentTf))"), 'developing POC receives grouped chart bars and the chart timeframe');
assert(html.includes('if(now-developingPocCache.updatedAt<150)return developingPocCache.points'), 'developing POC recomputation is throttled between live source-candle changes to protect chart frame rate');
const tfSecondsMatch = html.match(/function getVolumeProfileTfSeconds\([\s\S]*?\n\}/);
const smartTfMatch = html.match(/function getSmartVolumeProfileTf\([\s\S]*?\n\}/);
assert(tfSecondsMatch&&smartTfMatch, 'smart lower-timeframe selection helpers exist');
const getTfSeconds = vm.runInNewContext('(' + tfSecondsMatch[0] + ')',{String});
const getSmartTf = vm.runInNewContext('(' + smartTfMatch[0] + ')',{String,clampNum,getVolumeProfileTfSeconds:getTfSeconds});
assert(getSmartTf(360,'M5')==='M1', 'smart LTF selects M1 for a 360-bar M5 profile when under the 5000-source-bar limit');
assert(!html.includes('<span>Source Timeframe</span>') && html.includes('function getActiveVolumeProfileSourceTf(){return getSmartVolumeProfileTf(getVolumeProfileRequiredLookbackBars(),currentTf);}'), 'Volume Profile source timeframe is automatic and has no manual settings control');
assert(html.includes('AndroidBridge.setVolumeProfileAutoSource(currentTf,getVolumeProfileRequiredLookbackBars())') && html.includes('getSmartVolumeProfileTf(getVolumeProfileRequiredLookbackBars(),currentTf)'), 'automatic source timeframe and complete FRVP history requirement are synchronized with the native data loader');
assert(html.includes("vpPocMode: 'Developing POC'"), 'all POC modes remain available');
assert(!html.includes('Current candle body colours')&&!html.includes('Current chart theme colours'), 'VP settings contain no hardcoded palette instructions');
assert(!inlineChartScript.includes("chart.addPane(true)") && !inlineChartScript.includes("volumePane"), 'volume histogram does not create a fragile extra chart pane');
assert(inlineChartScript.includes("LightweightCharts.HistogramSeries") && inlineChartScript.includes("priceScaleId: 'vol'") && inlineChartScript.includes("function syncNativeVolumeHistogram("), 'bottom volume histogram uses native LWC HistogramSeries + LineSeries on dedicated vol overlay scale');
assert(inlineChartScript.includes("function calculateDgtVolumeHistogram(rangeBars, heightScale, anchorLow, anchorHigh)") && inlineChartScript.includes("function drawDgtVolumeHistogram("), 'DGT histogram calculation and wrapper exist');
assert(inlineChartScript.includes("const pCHR = pHSTv !== 0 ? (pHSTv - pLSTv) / pHSTv : 0") && inlineChartScript.includes("const vhVO = 1 / 20") && inlineChartScript.includes("const vhHT = 11 - safeScale;"), 'DGT price-range, baseline offset and 1-10 height scale formula are preserved');
assert(inlineChartScript.includes('Number(bar.close) > Number(bar.open) ? buyFill : sellFill'), 'bottom histogram follows DGT strict up-bar polarity; dojis are down volume');
assert(inlineChartScript.includes("const bottomAnchorPrice = baselinePrice - dgtUnitPrice;"), 'DGT geometry computes upright bar unit height normalized by peak volume');
assert(!inlineChartScript.includes('histogramBottomAnchorPrice'), 'histogram no longer floats with a captured price coordinate');
assert(inlineChartScript.includes("chart.priceScale('vol').applyOptions(") && inlineChartScript.includes('const heightFrac = Math.min(0.40, Math.max(0.05, 0.02 + heightScale * 0.025));'), 'native vol overlay price scale controls height via the 1-10 scale');
assert(inlineChartScript.includes('volumeHistSeries.update(') && inlineChartScript.includes('volumeMaSeries.update('), 'native volume histogram and Volume MA support O(1) live tail updates');
assert(inlineChartScript.includes("syncNativeVolumeHistogram(rangeBars)"), 'histogram delegates rendering to native LWC HistogramSeries');
assert(inlineChartScript.includes("drawDgtVolumeHistogram(ctx, ts, paneW, paneH, histBars, histLow, histHigh)"), 'free-moving histogram renders over the active Volume Profile range and price anchor');
assert(inlineChartScript.includes('histBars = rangeChartBars;') && inlineChartScript.includes('histLow = vpLow;') && inlineChartScript.includes('histHigh = vpHigh;'), 'histogram range tracks Anchored Daily, Visible Range, Look Back, and FRVP');
assert(inlineChartScript.includes("const bottomSafe = Math.ceil((chart.timeScale().height() || 24) + 10) + 'px';") && inlineChartScript.includes("const dashboardBottom = Math.ceil((chart.timeScale().height() || 24) + 10) + 'px';"), 'bottom dashboards sit cleanly above the time axis without a dead strip offset');
assert(inlineChartScript.includes('function applyBottomHistogramScaleMargin()') && inlineChartScript.includes("scaleMargins: { top: 0.22, bottom: showHist ? 0.22 : 0.14 }"), 'price scale keeps candles vertically balanced while reserving bottom breathing room for the histogram');
assert(inlineChartScript.includes("if (key === 'vpHistogramScale' || key === 'vpShowVolumeHist') applyBottomHistogramScaleMargin()"), 'changing histogram scale or visibility updates chart layout cleanly');
assert(inlineChartScript.includes("clampNum(cfg.vpHistogramScale, 1, 10, 4)"), 'histogram height uses DGT 1-10 scale with compact default 4');
assert(inlineChartScript.includes('function tickLoaderProgress()') && inlineChartScript.includes('loader-elapsed'), 'loading overlay smoothly tracks elapsed time and progress');
assert(!html.includes('#loader.error .progress-card { display:none; }'), 'error state keeps the loading card visible');
assert(inlineChartScript.includes("DCC chart unhandled rejection:"), 'runtime diagnostics capture unhandled promise rejections');

const dgtStart = html.indexOf('function calculateDgtVolumeHistogram(');
const dgtEnd = html.indexOf('\n}', dgtStart);
const dgtSource = dgtStart >= 0 && dgtEnd > dgtStart ? html.slice(dgtStart, dgtEnd + 2) : '';
assert(dgtSource, 'DGT histogram calculation helper can be isolated for deterministic tests');
const calculateDgt = vm.runInNewContext('(' + dgtSource + ')', { Math, Number, Array });
const dgtFixture = [
  {time:1,open:106,high:110,low:105,close:109,volume:12},
  {time:2,open:109,high:112,low:101,close:108,volume:40},
  {time:3,open:108,high:111,low:103,close:110,volume:25}
];
const dgtCompact = calculateDgt(dgtFixture, 4, 101, 112);
const dgtDefault = calculateDgt(dgtFixture, 8, 101, 112);
const dgtTall = calculateDgt(dgtFixture, 10, 101, 112);
assert(dgtCompact && dgtDefault && dgtTall, 'free-moving histogram computes geometry across height scale values');
near(dgtDefault.pHSTv,112,1e-10,'histogram uses active VP high anchor');
near(dgtDefault.pLSTv,101,1e-10,'histogram uses active VP low anchor');
near(dgtDefault.vHST,40,1e-10,'histogram normalizes by peak volume in active range');
near(dgtDefault.pCHR,11/112,1e-10,'DGT pCHR price-range ratio');
near(dgtDefault.baselinePrice,101-101*(11/112)/20,1e-10,'peak bar sits below vpLow by DGT offset');
near(dgtDefault.dgtUnitPrice,Math.abs(dgtDefault.baselinePrice)*(11/112)/3,1e-10,'DGT height=8 matches divisor 3');
near(dgtDefault.bottomAnchorPrice,dgtDefault.baselinePrice - dgtDefault.dgtUnitPrice,1e-10,'bars stand upright below baselinePrice');
assert(dgtCompact.dgtUnitPrice < dgtDefault.dgtUnitPrice && dgtDefault.dgtUnitPrice < dgtTall.dgtUnitPrice, 'DGT 1-10 scale increases bar height monotonically');
assert(dgtDefault.baselinePrice < 101, 'histogram peak stays strictly below vpLow without colliding with candles');
const noVolume = calculateDgt([{time:1,high:2,low:1,volume:null}], 4, 1, 2);
assert(noVolume===null, 'empty volume history safely skips histogram rendering');
assert(html.includes("vpShowPriceLabels: true") && html.includes("POC") && html.includes("VAH") && html.includes("VAL"), 'profile price labels include POC, VAH and VAL');
assert(!html.includes('Value Area Fill') && !html.includes('vpShowVaFill!==false'), 'value-area background fill is excluded from settings and rendering');
assert(html.includes("tablePosInput: 'Top Left'"), 'dashboard default avoids the lower volume pane');
assert(html.includes("Histogram Height (1–10)"), 'settings UI exposes DGT 1-10 Volume Histogram Height scale');
console.log('Volume Profile regression checks passed.');



const boundsMatch = html.match(/function getDailyVolumeProfileSessionBounds\([\s\S]*?\n}\n/);
const startMatch = html.match(/function getDailyVolumeProfileStartIndex\([\s\S]*?\n}\n/);
const sampleMatch = html.match(/function selectVolumeProfileCandles\([\s\S]*?\n}\n/);
const liveMatch = html.match(/function updateLiveVolumeProfileCandle\([\s\S]*?\n}\n/);
const oandaMatch = html.match(/function getOandaDailySessionStart\([\s\S]*?\n}\n/);
if (!boundsMatch || !startMatch || !sampleMatch || !oandaMatch || !liveMatch) throw new Error('Daily VP helpers not found');
const getOandaDailySessionStart = vm.runInNewContext('(' + oandaMatch[0] + ')', { Intl, Date });
const getDailyVolumeProfileSessionBounds = vm.runInNewContext('(' + boundsMatch[0] + ')', { getOandaDailySessionStart, Math, Number, String });
const getDailyVolumeProfileStartIndex = vm.runInNewContext('(' + startMatch[0] + ')', { getDailyVolumeProfileSessionBounds, Math, Number });
const bsEarlyMatch = html.match(/function findFirstBarAtOrAfter\([\s\S]*?function sliceBarsInTimeRange\([\s\S]*?\n\}/);
const bsEarlyCtx = vm.runInNewContext(bsEarlyMatch[0] + '; ({ sliceBarsInTimeRange })', { Number });
const selectVolumeProfileCandles = vm.runInNewContext('(' + sampleMatch[0] + ')', { getDailyVolumeProfileStartIndex, sliceBarsInTimeRange: bsEarlyCtx.sliceBarsInTimeRange, clampNum, Array });
const updateLiveVolumeProfileCandle = vm.runInNewContext('(' + liveMatch[0] + ')', { Math, Number, getDailyVolumeProfileSessionBounds });
function epoch(value) { return Math.floor(Date.parse(value) / 1000); }
assert(getOandaDailySessionStart(epoch('2026-01-15T21:59:00Z')) === epoch('2026-01-14T22:00:00Z'), 'OANDA winter session before boundary');
assert(getOandaDailySessionStart(epoch('2026-01-15T22:00:00Z')) === epoch('2026-01-15T22:00:00Z'), 'OANDA winter session at boundary');
assert(getOandaDailySessionStart(epoch('2026-07-15T20:59:00Z')) === epoch('2026-07-14T21:00:00Z'), 'OANDA summer session before boundary');
assert(getOandaDailySessionStart(epoch('2026-07-15T21:00:00Z')) === epoch('2026-07-15T21:00:00Z'), 'OANDA summer session at boundary');
const winter = getDailyVolumeProfileSessionBounds(epoch('2026-01-15T12:00:00Z'), 'OANDA LIVE');
assert(winter.start === epoch('2026-01-14T22:00:00Z') && winter.end === epoch('2026-01-15T22:00:00Z'), 'OANDA winter daily line spans exact session');
const summer = getDailyVolumeProfileSessionBounds(epoch('2026-07-15T12:00:00Z'), 'OANDA LIVE');
assert(summer.start === epoch('2026-07-14T21:00:00Z') && summer.end === epoch('2026-07-15T21:00:00Z'), 'OANDA summer daily line spans exact DST session');
const oandaBars = [
  {time:epoch('2026-01-14T21:55:00Z')},
  {time:epoch('2026-01-14T22:00:00Z')},
  {time:epoch('2026-01-15T12:00:00Z')},
  {time:epoch('2026-01-15T21:55:00Z')}
];
assert(getDailyVolumeProfileStartIndex(oandaBars,'OANDA LIVE') === 1, 'OANDA Daily VP starts at broker session boundary');
assert(selectVolumeProfileCandles(oandaBars,'OANDA LIVE','Anchored Daily').length === 3, 'OANDA Anchored Daily VP selects only current session bars');
assert(selectVolumeProfileCandles(oandaBars,'OANDA LIVE','Look Back',0,0,2).length === 2, 'Look Back selects the configured trailing number of source bars');
assert(selectVolumeProfileCandles(oandaBars,'OANDA LIVE','Visible Range',epoch('2026-01-14T22:00:00Z'),epoch('2026-01-15T12:00:00Z'),500).length === 2, 'Visible Range selects source bars inside visible chart time bounds');
const binanceBars = [
  {time:epoch('2026-01-14T23:55:00Z')},
  {time:epoch('2026-01-15T00:00:00Z')},
  {time:epoch('2026-01-15T00:05:00Z')}
];
const binanceBounds = getDailyVolumeProfileSessionBounds(epoch('2026-01-15T12:00:00Z'),'BINANCE');
assert(binanceBounds.start === epoch('2026-01-15T00:00:00Z') && binanceBounds.end === epoch('2026-01-16T00:00:00Z'), 'Binance daily line spans UTC day');
assert(getDailyVolumeProfileStartIndex(binanceBars,'BINANCE') === 1, 'Binance Daily VP resets at UTC midnight');
assert(selectVolumeProfileCandles(binanceBars,'BINANCE','Anchored Daily').length === 2, 'Binance Anchored Daily VP selects only current UTC day');
const marketSpecMatch = html.match(/function marketDaySpec\(symbol, sourceTag\) \{[\s\S]*?\n\}/);
const tradingDateMatch = html.match(/function marketTradingDateParts\(epochSec, spec\) \{[\s\S]*?\n\}/);
const zonedPartsMatch = html.match(/function zonedParts\(epochSec, zone\) \{[\s\S]*?\n\}/);
const shiftDateMatch = html.match(/function shiftLocalDate\(y, m, d, delta\) \{[\s\S]*?\n\}/);
assert(marketSpecMatch && tradingDateMatch && zonedPartsMatch && shiftDateMatch, 'provider-aware AVWAP market-day helpers exist');
const zonedFormatterCache = new Map();
const zonedParts = vm.runInNewContext('(' + zonedPartsMatch[0] + ')', {Intl,Date,zonedFormatterCache,Number});
const shiftLocalDate = vm.runInNewContext('(' + shiftDateMatch[0] + ')', {Date});
const isCryptoJsMatch = html.match(/function isCryptoSymbolJs\(symbol\) \{[\s\S]*?\n\}/);
assert(isCryptoJsMatch, 'isCryptoSymbolJs helper exists');
const isCryptoSymbolJs = vm.runInNewContext('(' + isCryptoJsMatch[0] + ')', {String});
const marketDaySpec = vm.runInNewContext('(' + marketSpecMatch[0] + ')', {String, isCryptoSymbolJs});
const marketTradingDateParts = vm.runInNewContext('(' + tradingDateMatch[0] + ')', {zonedParts,shiftLocalDate});
const oandaMarket = marketDaySpec('EUR_USD','OANDA LIVE');
assert(oandaMarket.zone === 'America/New_York' && oandaMarket.hour === 17, 'OANDA AVWAP uses 17:00 New York trading-day rollover');
const binanceMarket = marketDaySpec('BTCUSDT','BINANCE');
assert(binanceMarket.zone === 'UTC' && binanceMarket.hour === 0, 'Binance AVWAP uses UTC midnight rollover');
function sameDate(actual, year, month, day, label) {
  assert(actual.year === year && actual.month === month && actual.day === day, label + ': got ' + JSON.stringify(actual));
}
sameDate(marketTradingDateParts(epoch('2026-01-15T21:59:00Z'),oandaMarket),2026,1,14,'OANDA winter minute before rollover belongs to prior trading day');
sameDate(marketTradingDateParts(epoch('2026-01-15T22:00:00Z'),oandaMarket),2026,1,15,'OANDA winter rollover begins new trading day');
sameDate(marketTradingDateParts(epoch('2026-07-15T20:59:00Z'),oandaMarket),2026,7,14,'OANDA summer minute before DST-adjusted rollover belongs to prior trading day');
sameDate(marketTradingDateParts(epoch('2026-07-15T21:00:00Z'),oandaMarket),2026,7,15,'OANDA summer rollover follows daylight saving');
sameDate(marketTradingDateParts(epoch('2026-01-14T23:59:00Z'),binanceMarket),2026,1,14,'Binance final UTC minute remains in current day');
sameDate(marketTradingDateParts(epoch('2026-01-15T00:00:00Z'),binanceMarket),2026,1,15,'Binance UTC midnight starts new day');
assert(/const avwapMarketSpec = marketDaySpec\(currentSymbol, currentSource\)/.test(html), 'daily, weekly and monthly AVWAP anchors use active provider calendar');
assert(/buildMarketDailyLevels\(candles, currentSymbol, currentSource\)/.test(html), 'daily open and prior-day levels use active provider calendar');

assert(html.includes("value=\"Anchored Daily\"") && html.includes("value=\"Look Back\"") && html.includes("value=\"Visible Range\""), 'all three VP modes are selectable');
assert(html.includes('vpLookbackBars: 360, vpNumBars: 100') && html.includes('vpVaPercent: 68'), 'M5 VP defaults use DGT 360 bars, 100 rows and 68% value area');
assert(html.includes("vpBuyColor: '#F7F7F7'") && html.includes("vpSellColor: '#8396B1'"), 'buy/sell VP colours default to the DCC candle palette');
assert(html.includes('const upColor = vpPalette.buy, downColor = vpPalette.sell') && html.includes('const pocColor = cfg.vpPocColor'), 'profile buy/sell master colours and independent POC colour are configurable');
const sentimentColumnMatch = html.match(/function calculateBuySellSentimentColumn\([\s\S]*?\n\}/);
assert(sentimentColumnMatch, 'DGT signed sentiment column calculation exists');
const calculateSentimentColumn = vm.runInNewContext('(' + sentimentColumnMatch[0] + ')', { Math, Number });
const buySentiment = calculateSentimentColumn(70,30,100,20);
assert(buySentiment.delta===40 && buySentiment.width===8, 'buy sentiment width reflects net buying volume rather than a second raw buy histogram');
assert(calculateSentimentColumn(51,49,100,20,3).width===3, 'minimum sentiment width keeps small non-zero buy/sell imbalances visible');
assert(calculateSentimentColumn(50,50,100,20,3).width===0, 'minimum sentiment width does not create bars for balanced volume');
const sellSentiment = calculateSentimentColumn(30,70,100,20);
assert(sellSentiment.delta===-40 && sellSentiment.width===8, 'sell sentiment is represented by one signed row bar');
assert(calculateSentimentColumn(40,40,100,20).width===0, 'balanced buying and selling produce no duplicate sentiment bar');
assert(calculateSentimentColumn(200,0,100,20).width===20, 'sentiment width stays within its backing column');
assert(html.includes('cfg.vpShowSentiment !== false') && !html.includes("cfg.vpShowSentiment !== false && cfg.vpShowBuySellColumns") && !html.includes("upd('vpShowBuySellColumns'") && html.includes('const sentimentLeft = profileRight + 4;'), 'one sentiment visibility setting controls the signed sentiment column');
assert(html.includes('ctx.fillStyle=sentiment.delta>0?upColor:downColor;') && html.includes('ctx.fillRect(sentimentLeft,barY,sentiment.width,pixelBarH);'), 'one buy-or-sell colored bar is drawn per price row');
assert(!html.includes('buyColumnLeft') && !html.includes('sellColumnLeft') && !html.includes('sentimentBase=profileRight-maxWidth'), 'redundant dual columns and the legacy foreground sentiment column are removed');
assert((html.match(/ctx\.fillRect\(sentimentLeft,barY,sentiment\.width,pixelBarH\);/g)||[]).length===1, 'the back sentiment histogram has exactly one drawing call');
const liveOverlayStart = html.indexOf('function renderLiveOverlayFrame()');
assert(liveOverlayStart>0 && !html.slice(liveOverlayStart).includes('calculateBuySellSentimentColumn'), 'live price overlay does not redraw the profile sentiment layer');
assert(html.indexOf('ctx.clearRect(0, 0, w, h);') < html.indexOf('// DGT\'s sentiment profile'), 'the profile canvas is cleared before each full overlay redraw');
assert(html.includes('cfg.vpShowSentiment,cfg.vpBuySellColumnOpacity,cfg.vpSentimentWidthPct,cfg.vpSentimentMinWidthPct,cfg.vpBuyColor,cfg.vpSellColor'), 'live overlay signature invalidates when sentiment visibility, width or styling changes');
assert(html.includes("upd('vpBuyColor',this.value)") && html.includes("upd('vpSellColor',this.value)") && html.includes("upd('vpPocColor',this.value)") && html.includes("upd('vpVahColor',this.value)") && html.includes("upd('vpValColor',this.value)"), 'Volume Profile tab exposes colour pickers for remaining profile components');
assert(!html.includes('detectVolumeProfileNodes') && !html.includes('High Volume Nodes') && !html.includes('Low Volume Nodes') && !html.includes('HVN Threshold') && !html.includes('LVN Threshold') && !html.includes('Node Separation'), 'HVN/LVN calculations and settings are fully removed');
assert(html.includes('vpShowSentiment') && !html.includes("upd('vpShowBuySellColumns'"), 'sentiment profile remains available through one visibility control');
const removedVpFields = ['vpSourceTf','vpRightOffset','vpDisplayPoc','vpShowVaFill','vpShowBuySellColumns','vpShowSupplyDemand','vpSupplyDemandThreshold','vpShowProfileGaps','vpGapSensitivity','vpGapColor','vpSupplyColor','vpDemandColor'];
const removedNodeFields = ['vpShowHvn','vpShowLvn','vpHvnThreshold','vpLvnThreshold','vpNodeMinGap','vpHvnColor','vpLvnColor'];
const obsoleteVpCleanup = html.match(/const obsoleteVpKeys=\[([^\]]*)\]/);
assert(obsoleteVpCleanup, 'saved-config migration removes obsolete Volume Profile fields');
for (const key of [...removedVpFields,...removedNodeFields]) {
  const occurrences = html.match(new RegExp('\\b' + key + '\\b', 'g')) || [];
  assert(occurrences.length===1 && obsoleteVpCleanup[1].includes("'" + key + "'"), key + ' exists only in cleanup for stored settings');
}
assert(!html.includes('function detectVolumeProfileGaps') && !html.includes('Supply &amp; Demand Zones') && !html.includes('Supply / Demand Threshold') && !html.includes('Gap Sensitivity') && !html.includes('<span>Profile Gaps</span>'), 'removed profile features have no calculation, rendering, or settings UI');
assert(html.includes('Sentiment Profile') && html.includes('vpShowSentiment') && html.includes('vpBuySellColumnOpacity'), 'sentiment visibility and opacity remain configurable through the single Volume Profile control');
assert(html.includes('Bar Buying/Selling Pressure') && html.includes('close>open'), 'both original DGT volume polarity methods are supported');
assert(!html.includes('PROFILE COLOURS & OPACITY') && !html.includes("upd('vpVolumeType'") && !html.includes("upd('vpBarColor'"), 'legacy duplicate VP colour and volume filter controls are removed');
assert(html.includes("for(const tf of ['M1','M5','M15','M30','H1','H4','D'])") && html.includes("total/getVolumeProfileTfSeconds(tf)<5000"), 'automatic VP source uses supported intervals and DGT 5,000-intrabar threshold');
assert(html.includes("upd('vpLookbackBars'"), 'lookback bar count is configurable');
const sourceM1 = Array.from({length:20},(_,i)=>({time:epoch('2026-01-15T12:00:00Z')+i*60}));
const chartM5 = [{time:epoch('2026-01-15T12:10:00Z')},{time:epoch('2026-01-15T12:15:00Z')},{time:epoch('2026-01-15T12:20:00Z')}];
const chartLookback = selectVolumeProfileCandles(sourceM1,'OANDA LIVE','Look Back',0,0,2,chartM5);
assert(chartLookback.length===5 && chartLookback[0].time===chartM5[1].time,'Lookback bars are measured on chart timeframe while sampling the selected source timeframe');

const liveBars = [{time:epoch('2026-01-15T12:00:00Z'),open:1.1,high:1.101,low:1.099,close:1.1,volume:10}];
updateLiveVolumeProfileCandle(liveBars,1.102,epoch('2026-01-15T12:00:35Z'),2.5,1.103,1.098);
assert(liveBars.length===1 && liveBars[0].high===1.103 && liveBars[0].low===1.098 && liveBars[0].close===1.102 && liveBars[0].volume===12.5,'live M1 candle updates OHLC and accumulates trade volume');
updateLiveVolumeProfileCandle(liveBars,1.103,epoch('2026-01-15T12:01:00Z'),1.25,1.104,1.102);
assert(liveBars.length===2 && liveBars[1].time===epoch('2026-01-15T12:01:00Z') && liveBars[1].volume===1.25,'live M1 candle rolls into next minute');
const h1Live = [{time:epoch('2026-01-15T12:00:00Z'),open:1.1,high:1.101,low:1.099,close:1.1,volume:10}];
updateLiveVolumeProfileCandle(h1Live,1.102,epoch('2026-01-15T12:30:00Z'),2.5,1.103,1.098,3600);
assert(h1Live.length===1 && h1Live[0].close===1.102 && h1Live[0].volume===12.5,'live H1 profile source updates its current candle and volume');
updateLiveVolumeProfileCandle(h1Live,1.103,epoch('2026-01-15T13:00:00Z'),1.25,1.104,1.102,3600);
assert(h1Live.length===2 && h1Live[1].time===epoch('2026-01-15T13:00:00Z') && h1Live[1].volume===1.25,'live H1 profile source starts the next candle with live volume');
const oandaDailyLive = [{time:epoch('2026-01-14T22:00:00Z'),open:1,high:1,low:1,close:1,volume:1}];
updateLiveVolumeProfileCandle(oandaDailyLive,1.1,epoch('2026-01-15T22:00:30Z'),2,1.2,1.05,86400,'OANDA LIVE');
assert(oandaDailyLive.length===2 && oandaDailyLive[1].time===epoch('2026-01-15T22:00:00Z'),'live OANDA daily source rolls at the DST-aware 17:00 New York boundary');
const binanceDailyLive = [{time:epoch('2026-01-14T00:00:00Z'),open:1,high:1,low:1,close:1,volume:1}];
updateLiveVolumeProfileCandle(binanceDailyLive,1.1,epoch('2026-01-15T00:00:30Z'),2,1.2,1.05,86400,'BINANCE');
assert(binanceDailyLive.length===2 && binanceDailyLive[1].time===epoch('2026-01-15T00:00:00Z'),'live Binance daily source rolls at UTC midnight');

assert(html.includes('const lineStartX = startX;') && html.includes('startX = profileLeft'), 'POC retains its profile-edge default anchor while VA lines can supply the exchange-day start');
assert(html.includes('const lineEndX = endX;'), 'profile level renderer supports chart-anchored line endpoints');
assert(html.includes('drawVpLine(vaHigh, vpLow + (vaHigh + 1) * step, vahColor, vahBarLeft - vaLineGap, null, levelStartX, 0.9)') && html.includes('drawVpLine(vaLow, vpLow + vaLow * step, valColor, valBarLeft - vaLineGap, null, levelStartX, 0.9)'), 'VAH and VAL lines start at levelStartX (exchange day open for Anchored Daily, range start for Look Back/Visible Range/FRVP), stop 4px before their exact profile row bar, and use 90% of POC row-based thickness');
assert(html.includes('drawVpLine(pocIdx, vpLow + (pocIdx + 0.5) * step, pocColor, profileRangeEndCenter, null, levelStartX, 1)'), 'Last (Line) POC spans from levelStartX to profileRangeEndCenter like DGT');
assert(html.includes('const lineEndX = profileLabelX;') === false, 'no hard-coded extension of every level line through the sentiment profile to labels');
assert(!html.includes('if (!Number.isFinite(y) || y < 0 || y > paneH) return;'), 'off-screen VP level lines are not suppressed by viewport bounds');
assert(html.includes('ctx.fillRect(lineStartX, lineY, lineEndX - lineStartX, pixelLineH);'), 'profile level lines span from their chart anchor to their configured endpoint');
assert(html.includes('dataVer++') && html.includes('updateLiveVolumeProfileCandle(vpCandles'), 'live VP updates invalidate and redraw overlay');

const incrementalMatch = html.match(/function getIncrementalVolumeProfile\([^\n]*\}/);
const historyFingerprintMatch = html.match(/function getVolumeProfileHistoryFingerprint\([\s\S]*?\n\}/);
const applyMatch = html.match(/function addVolumeProfileCandleToBins\([\s\S]*?\n\}/);
const snapshotMatch = html.match(/function snapshotVolumeProfileCandle\([^\n]*\}/);
const finishMatch2 = html.match(/function finishVolumeProfile\([\s\S]*?\n\}/);
assert(incrementalMatch && historyFingerprintMatch && applyMatch && snapshotMatch && finishMatch2, 'incremental VP cache helpers exist');
const historyFingerprint = vm.runInNewContext('(' + historyFingerprintMatch[0] + ')', {Math,Number,String,_vpFpF64:_fpF64,_vpFpU32:_fpU32});
const addToBins = vm.runInNewContext('(' + applyMatch[0] + ')', {Math,Number,clampNum});
const snapshot = vm.runInNewContext('(' + snapshotMatch[0] + ')', {Number});
const finishIncremental = vm.runInNewContext('(' + finishMatch2[0] + ')', {clampNum,Math});
let incrementalCache = null;
const getIncremental = vm.runInNewContext('(' + incrementalMatch[0] + ')', {
  Math,Number,clampNum,
  get incrementalVpCache(){return incrementalCache;},
  set incrementalVpCache(v){incrementalCache=v;},
  addVolumeProfileCandleToBins:addToBins,
  getVolumeProfileHistoryFingerprint:historyFingerprint,
  snapshotVolumeProfileCandle:snapshot,
  finishVolumeProfile:finishIncremental
});
const incrementalBars = [
  {time:1,open:2,high:4,low:1,close:3,volume:10},
  {time:2,open:3,high:5,low:2,close:4,volume:20}
];
const firstIncremental = getIncremental(incrementalBars,0,10,10,'Both',70,'M5:Daily');
const initialBins = firstIncremental.bins.slice();
const initialUpBins = firstIncremental.upBins.slice(), initialDownBins = firstIncremental.downBins.slice();
incrementalBars[1] = {...incrementalBars[1],high:6,close:2,volume:25};
const updatedIncremental = getIncremental(incrementalBars,0,10,10,'Both',70,'M5:Daily');
const fullAfterTick = build(incrementalBars,0,10,10,'Both',70);
for (let i=0;i<10;i++) {
  near(updatedIncremental.bins[i],fullAfterTick.bins[i],1e-8,'incremental live-bin update matches full rebuild');
  near(updatedIncremental.upBins[i],fullAfterTick.upBins[i],1e-8,'incremental live buy-bin update matches full rebuild');
  near(updatedIncremental.downBins[i],fullAfterTick.downBins[i],1e-8,'incremental live sell-bin update matches full rebuild');
}
assert(initialBins.some((v,i)=>Math.abs(v-updatedIncremental.bins[i])>1e-8),'live candle update changes only cached profile contribution');
assert(initialUpBins.some((v,i)=>updatedIncremental.upBins[i]<v-1e-8) && initialDownBins.some((v,i)=>updatedIncremental.downBins[i]>v+1e-8),'a live candle polarity reversal moves volume from buy rows to sell rows');
assert(html.includes('getIncrementalVolumeProfile(sample,'), 'render path uses cached incremental VP calculation');
const liveTickHandler = inlineChartScript.match(/window\.onLiveTick = function\([\s\S]*?\n};/);
assert(liveTickHandler && !liveTickHandler[0].includes('__dccVpInvalidateAt') && liveTickHandler[0].includes('dataVer++;'), 'each live tick invalidates the overlay without a timer throttle');
assert(liveTickHandler[0].includes('updateLiveVolumeProfileCandle(vpCandles,') && liveTickHandler[0].includes('h1Candles.length && h1Candles !== vpCandles') && liveTickHandler[0].includes('updateLiveVolumeProfileCandle(h1Candles'), 'VP source bars and H1 bars update with live ticks');
assert(liveTickHandler[0].includes('last.volume = Number(last.volume || 0) + liveVolumeDelta') && liveTickHandler[0].includes('volume: liveVolumeDelta'), 'live chart candles accumulate the feed volume delta');
assert(liveTickHandler[0].includes("currentTf === 'D' ? getDailyVolumeProfileSessionBounds(epochSec, currentSource) : null"), 'live daily chart candles use the provider session boundary');
assert(!liveTickHandler[0].includes('else return;'), 'live VP ticks are not discarded when chart candle timestamps are behind the stream');


// Historical source-candle corrections must invalidate the incremental cache,
// even when the source timeframe, count, first/last timestamps and price range stay fixed.
const historicalCorrectionBars = [
  {time:11,open:2,high:4,low:1,close:3,volume:10},
  {time:12,open:3,high:5,low:2,close:4,volume:20},
  {time:13,open:4,high:6,low:3,close:5,volume:30}
];
const beforeHistoricalCorrection = getIncremental(historicalCorrectionBars,0,10,10,'Both',70,'M5:Look Back');
historicalCorrectionBars[0] = {...historicalCorrectionBars[0],high:8,close:1,volume:17};
const afterHistoricalCorrection = getIncremental(historicalCorrectionBars,0,10,10,'Both',70,'M5:Look Back');
const rebuiltHistoricalCorrection = build(historicalCorrectionBars,0,10,10,'Both',70);
assert(beforeHistoricalCorrection.bins.some((v,i)=>Math.abs(v-afterHistoricalCorrection.bins[i])>1e-8),'historical candle correction changes cached profile rows');
for(let i=0;i<10;i++) near(afterHistoricalCorrection.bins[i],rebuiltHistoricalCorrection.bins[i],1e-8,'historical correction invalidates cache and matches full rebuild');
assert(html.includes('const profileRangeBars = Math.max(1, rangeChartBars.length || candles.length);'),'profile width is based on chart-window bars, not source timeframe candle count');
assert(html.includes('getVolumeProfileHistoryFingerprint(sample)'),'incremental cache fingerprints historical source candles');

console.log('Daily Volume Profile regression checks passed.');

// The VP must be chart-coordinate anchored, pan/zoom with time scale, and never
// manipulate the user's visible logical range to reserve a screen-space gutter.
assert(html.includes('function calculateChartAnchoredVolumeProfileLayout('), 'VP uses chart-coordinate layout');
assert(html.includes('profileRangeEndCenter + barPx / 2 + barPx'), 'VP keeps exactly one bar-width gap after its profile range');
assert(!html.includes('constrainVolumeProfileViewport'), 'VP does not clamp or shift the chart viewport');
assert(!html.includes('setVisibleLogicalRange({from:range.from+shift'), 'VP never forces a screen-space viewport reservation');
assert(html.includes('ts.logicalToCoordinate(profileRangeEndIndex)'), 'VP anchor follows chart logical coordinates while panning and zooming');

// Fixed Range Volume Profile drawing integration.
assert(html.includes('data-tool="frvp"') && html.includes('Fixed Range Volume Profile'), 'FRVP is available in the chart drawing toolbar');
assert(html.includes("d.type === 'frvp'") && html.includes("drawings.filter(d => d && d.type !== 'frvp')"), 'FRVP is a single-instance drawing and replacing it removes the previous instance');
assert(html.includes('if (dd && dd.type === \'frvp\' && dd.p1 && dd.p2) { activeFrvpForSig = dd; break; }') && html.includes('const activeFrvp = activeFrvpForSig;'), 'completed FRVP drawing activates the fixed-range profile');
assert(html.includes('sliceBarsInTimeRange(vpSourceBars, frvpStartTime, frvpSampleEndTime)'), 'FRVP samples only source candles inside its selected time range, including the final chart candle');
assert(html.includes('if (activeFrvp && candles.length)') && html.includes('rangeChartBars = sliceBarsInTimeRange(candles, frvpStartTime, frvpEndTime)'), 'FRVP price range uses exactly the chart candles between its two drawing anchors');
assert(html.includes("cfg.vpNumBars") && html.includes("cfg.vpPolarityMethod || 'Bar Polarity'") && html.includes("cfg.vpVaPercent"), 'FRVP and the main chart profile share row count, polarity, and value-area settings through one calculation path');
assert(html.includes('getIncrementalVolumeProfile(sample, vpLow, vpHigh, rowCount, cfg.vpPolarityMethod || \'Bar Polarity\', cfg.vpVaPercent'), 'FRVP uses the same incremental Volume Profile calculation engine as Visible Range');
assert(inlineChartScript.includes('const lineStartX = startX;') && inlineChartScript.includes('const lineEndX = endX;'), 'profile lines support independent chart-anchored start and end coordinates');
assert(inlineChartScript.includes('getDailyVolumeProfileSessionBounds(profileAnchorTime, currentSource).start') && inlineChartScript.includes('const isAnchoredDaily = !activeFrvp && cfg.vpMode === \'Anchored Daily\';') && inlineChartScript.includes('const rangeStartTime = rangeChartBars.length ? Number(rangeChartBars[0].time) : null;'), 'VAH/VAL lines use exchange day open for Anchored Daily and rangeChartBars[0] for Look Back, Visible Range and FRVP');
assert(inlineChartScript.includes('const lineH = baseLineH * clampNum(thicknessScale, 0.1, 1, 1);') && inlineChartScript.includes('vahBarLeft - vaLineGap, null, levelStartX, 0.9)') && inlineChartScript.includes('valBarLeft - vaLineGap, null, levelStartX, 0.9)'), 'VAH/VAL strokes are 90% of the POC row-based line thickness while retaining mode-aware anchoring and stopping 4px before their exact VP row bar');
assert(html.includes('const DRAWING_HIT_SLOP = 6;') && html.includes('const DRAWING_HANDLE_HIT_SLOP = 12;'), 'drawing stroke selection uses a tight tolerance with a separate endpoint-handle target');
assert(html.includes('const nearSegment = (x1,y1,x2,y2) => pointToSegDist(x,y,x1,y1,x2,y2) <= tol;'), 'selection hit testing measures distance to the actual rendered stroke');
assert(html.includes('nearSegment(left,top,right,top)') && html.includes('nearSegment(right,top,right,bottom)'), 'rectangle selection is limited to its visible border strokes');
assert(html.includes('!!d.showMidline && nearSegment(left,(a.y+b.y)/2,right,(a.y+b.y)/2)'), 'rectangle midline is selectable only when it is visible');
assert(html.includes('const hitLeft = a.x >= -tol && a.x <= paneW + tol && Math.abs(x - a.x) <= tol;') && html.includes('const hitRight = b.x >= -tol && b.x <= paneW + tol && Math.abs(x - b.x) <= tol;'), 'FRVP selection is limited to its two real vertical boundaries when in view');
assert(html.includes('fibLevels(d).some(lv=>') && html.includes('nearSegment(xStart,levelY,xEnd,levelY)'), 'Fibonacci selection follows visible level lines');
assert(!inlineChartScript.includes("d.type === 'gann'"), 'dead Gann drawing branches are removed');
assert(html.includes('if (pointHitsDrawing(drawings[i], x, y)) { found = i; break; }'), 'chart click selection uses the same precise hit testing as direct drawing editing');
assert(html.includes("selectedDrawHandle = 'p1'") && html.includes("selectedDrawHandle = 'p2'"), 'stroke touches select one of the existing anchor handles for repositioning');
assert(!html.includes('previousHandleTouch') && html.includes('Math.hypot(x - a.x, y - a.y) <= DRAWING_HANDLE_HIT_SLOP'), 'handle hit testing strictly matches current rendered anchor coordinates');
assert(html.includes('drawHandle(dctx, s1.x, s1.y);') && html.includes('drawHandle(dctx, s2.x, s2.y);'), 'anchor handles stay strictly locked to their snapped chart anchor coordinates');
assert(!html.includes('function drawTouchPointer(c, x, y)'), 'no extra touch-pointer graphic is rendered');
assert(html.includes('Math.hypot(x - a.x, y - a.y) <= DRAWING_HANDLE_HIT_SLOP'), 'endpoint handles remain independently draggable');
assert(html.includes("hasSel && selected && selected.type !== 'frvp' ? '' : 'none'"), 'FRVP uses the drawing selection UI without a redundant customization dialog');
assert(html.includes('function getVolumeProfileRequiredLookbackBars()'), 'FRVP expands the shared source-history requirement to cover the loaded chart history');
assert(html.includes('if(hasFrvp)return Math.max(1,candles.length||clampNum(cfg.vpLookbackBars,1,100000,360));'), 'FRVP uses the shared automatic source timeframe policy across its anchored range');
assert(html.includes('AndroidBridge.setVolumeProfileAutoSource(currentTf,getVolumeProfileRequiredLookbackBars())'), 'FRVP source timeframe and history request are synchronized through the Android bridge');
assert(html.includes('const frvpSourceReady = !activeFrvp || (vpSourceBars.length > 0 && Number(vpSourceBars[0].time) <= frvpStartTime);'), 'FRVP does not display a misleading partial profile while lower-timeframe history loads');
assert(html.includes('if (!activeFrvp && !rangeChartBars.length) rangeChartBars = sample;'), 'FRVP never substitutes lower-timeframe candles for its anchored chart-candle price range');
assert(html.includes('syncVolumeProfileSourceRequirement();'), 'source requirement refreshes after FRVP create, delete, restore and symbol load');
assert(html.includes('bundle.vpAutoTf === getActiveVolumeProfileSourceTf()'), 'sameBundleData validates vpAutoTf against getActiveVolumeProfileSourceTf');
assert(html.includes('vpShowVolumeMa: true, vpVolumeMaLength: 21, vpVolumeMaColor: \'#2962FF\'') && html.includes("upd('vpShowVolumeMa'") && html.includes("upd('vpVolumeMaLength'") && html.includes("upd('vpVolumeMaColor'"), 'configurable Volume Histogram MA defaults and controls exist');

// Mode-aware Smart LTF lookback sizing checks.
const reqLbMatch = html.match(/function getVolumeProfileRequiredLookbackBars\([\s\S]*?\n\}/);
assert(reqLbMatch, 'mode-aware lookback requirement helper exists');
const runReqLb = (opts) => vm.runInNewContext('(' + reqLbMatch[0] + ')()', {
  drawings: opts.drawings || [],
  candles: opts.candles || new Array(1000).fill({}),
  cfg: { vpMode: opts.vpMode, vpLookbackBars: opts.vpLookbackBars ?? 360 },
  currentTf: opts.currentTf || 'H1',
  chart: opts.lr ? { timeScale: () => ({ getVisibleLogicalRange: () => opts.lr }) } : undefined,
  getVolumeProfileTfSeconds: getTfSeconds,
  clampNum, Array, Math
});
assert(getSmartTf(runReqLb({ vpMode: 'Anchored Daily', currentTf: 'H1' }), 'H1') === 'M1', 'H1 Anchored Daily selects M1 instead of downgrading to M5');
assert(runReqLb({ vpMode: 'Visible Range', currentTf: 'M5', lr: { from: 400, to: 999 } }) === 600, 'Visible Range sizes from visible left edge to latest candle');
assert(runReqLb({ vpMode: 'Look Back', currentTf: 'M5', vpLookbackBars: 240 }) === 240, 'Look Back uses vpLookbackBars');
assert(runReqLb({ vpMode: 'Anchored Daily', currentTf: 'H1', drawings: [{ type: 'frvp', p1: {}, p2: {} }] }) === 1000, 'active FRVP overrides mode to cover full chart history');

// Volume Histogram MA rolling SMA checks.
const volMaMatch = html.match(/function calculateDgtVolumeHistogramMa\([\s\S]*?\n\}/);
assert(volMaMatch, 'Volume Histogram MA calculator exists');
const calcVolMa = vm.runInNewContext('(' + volMaMatch[0] + ')', { Array, Math, Number });
const maBars = [10, 20, 30, 40, 50].map(v => ({ volume: v }));
const maFull = calcVolMa(maBars, 0, 3);
assert(maFull[0] === null && maFull[1] === null && maFull[2] === 20 && maFull[3] === 30 && maFull[4] === 40, 'Volume Histogram MA computes exact rolling SMA with leading nulls');
const maSlice = calcVolMa(maBars, 3, 3);
assert(maSlice.length === 2 && maSlice[0] === 30 && maSlice[1] === 40, 'Volume Histogram MA warms up from prior bars before startIndex');
console.log('Volume Histogram MA and mode-aware VP checks passed.');

// Fast chart-loading helpers (compact tuples, sampled diff, tail-only updates, patch APIs).
const normMatch = html.match(/function normalizeCandleSeries\([\s\S]*?\n\}/);
const ptMatch = html.match(/function sameCandlePoint\([\s\S]*?\n\}/);
const arrMatch = html.match(/function sameCandleArrayData\([\s\S]*?\n\}/);
const tailMatch = html.match(/function isTailOnlyCandleUpdate\([\s\S]*?\n\}/);
assert(normMatch && ptMatch && arrMatch && tailMatch, 'fast chart-loading helper functions exist');
const loadSandbox = vm.runInNewContext(
  `(${normMatch[0]}); const sameCandlePoint = (${ptMatch[0]}); const sameCandleArrayData = (${arrMatch[0]}); const isTailOnlyCandleUpdate = (${tailMatch[0]}); ({ normalizeCandleSeries: ${normMatch[0]}, sameCandleArrayData, isTailOnlyCandleUpdate })`,
  { Array, Math, Number }
);
const expanded = loadSandbox.normalizeCandleSeries([[100, 1, 3, 0.5, 2, 50], [200, 2, 4, 1.5, 3, 75]]);
assert(expanded.length === 2 && expanded[0].time === 100 && expanded[1].close === 3 && expanded[1].volume === 75, 'normalizeCandleSeries expands compact candle tuples accurately');
const passthrough = [{ time: 100, open: 1, high: 2, low: 0.5, close: 1.5, volume: 10 }];
assert(loadSandbox.normalizeCandleSeries(passthrough) === passthrough, 'normalizeCandleSeries passes existing candle objects through untouched');
const largeA = Array.from({ length: 200 }, (_, i) => ({ time: i * 60, open: 10, high: 12, low: 9, close: 11, volume: i + 1 }));
const largeB = largeA.map(c => ({ ...c }));
assert(loadSandbox.sameCandleArrayData(largeA, largeB) === true, 'sameCandleArrayData matches identical large histories');
largeB[199].close = 11.5;
assert(loadSandbox.sameCandleArrayData(largeA, largeB) === false, 'sameCandleArrayData detects forming tail change');
assert(loadSandbox.isTailOnlyCandleUpdate(largeA, largeB) === true, 'isTailOnlyCandleUpdate allows forming-bar patch');
const largeC = largeA.slice();
largeC[199] = { ...largeC[199], time: largeC[199].time - 60 };
assert(loadSandbox.isTailOnlyCandleUpdate(largeA, largeC) === false, 'isTailOnlyCandleUpdate blocks non-monotonic timestamps');
assert(inlineChartScript.includes('window.patchMtfBundle = function(') && inlineChartScript.includes('window.patchVpSource = function(') && inlineChartScript.includes('window.setChartSyncing = function('), 'non-blocking MTF, VP, and sync-state bridge APIs exist');
assert(inlineChartScript.includes('function clearIndicatorSeriesForSwitch()') && inlineChartScript.includes('clearIndicatorSeriesForSwitch();') && inlineChartScript.includes('lineSeriesSnapshots.delete(s);'), 'market/timeframe switches clear stale MA/VWAP values before fitting the new price scale');
assert(inlineChartScript.includes('function enableRightAutoScale()') && inlineChartScript.includes('fitGeneration') && inlineChartScript.includes('runRecalc();') && inlineChartScript.includes('enableRightAutoScale();') && inlineChartScript.includes("chart.priceScale('right').applyOptions({ autoScale: false });"), 'autoScale stays enabled through indicator recalculation and settles before manual pan lock');
console.log('Fast chart-loading regression checks passed.');

// Hour-bucket getMinutesInZone DST + half-hour timezone accuracy.
const gmzMatch = html.match(/function getMinutesInZone\([\s\S]*?\n\}/);
assert(gmzMatch, 'getMinutesInZone helper exists');
const gmzMap = new Map();
const getMins = vm.runInNewContext('(' + gmzMatch[0] + ')', { zoneMinCache: gmzMap, Map, Date, Math, Number, parseInt });
const fmtNY = new Intl.DateTimeFormat('en-GB', { timeZone: 'America/New_York', hour: '2-digit', minute: '2-digit', hour12: false });
const fmtIST = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', hour: '2-digit', minute: '2-digit', hour12: false });
// 2026-03-08 06:30 UTC -> 01:30 EST (90m); 07:30 UTC -> 03:30 EDT (210m)
assert(getMins(fmtNY, Date.UTC(2026, 2, 8, 6, 30) / 1000) === 90, 'getMinutesInZone handles pre-DST New York time');
assert(getMins(fmtNY, Date.UTC(2026, 2, 8, 7, 30) / 1000) === 210, 'getMinutesInZone handles post-DST New York spring-forward');
// 2026-06-01 00:15 UTC -> 05:45 IST (345m)
assert(getMins(fmtIST, Date.UTC(2026, 5, 1, 0, 15) / 1000) === 345, 'getMinutesInZone handles half-hour Asia/Kolkata offset');

// calcSQZ computes distinct previous PSI instead of echoing current psi.
const sqzMatch = html.match(/function calcSQZ\(\)\{[\s\S]*?\n\}/);
assert(sqzMatch, 'calcSQZ exists');
const sqzBars = Array.from({ length: 40 }, (_, i) => ({ close: 100 + Math.sin(i / 2) * (i < 30 ? 5 : 1 + (i - 30) * 0.8) }));
const sqzOut = vm.runInNewContext('(' + sqzMatch[0] + ')()', {
  cfg: { enableSqz: true, sqzLen: 10, sqzConv: 40, sqzSrc: 'close' },
  candles: sqzBars,
  getPriceSrc: b => b.close,
  Array, Math
});
assert(sqzOut && Number.isFinite(sqzOut.psi) && Number.isFinite(sqzOut.previous) && sqzOut.psi !== sqzOut.previous, 'calcSQZ returns distinct current and previous PSI values');

assert(inlineChartScript.includes('function recalcMtfOnly()') && inlineChartScript.includes('recalcMtfOnly();'), 'patchMtfBundle uses lightweight recalcMtfOnly');
assert(inlineChartScript.includes('function ensureLegendNodes()') && inlineChartScript.includes('window.setConnectionState = function(') && inlineChartScript.includes('window.closeTopOverlay = function(') && inlineChartScript.includes('function getSavedZoomBarCount('), 'legend DOM reuse, connection pill, Back overlay dismiss, and zoom memory exist');
assert(!inlineChartScript.includes('DRAWING_DOUBLE_TAP_SLOP') && !inlineChartScript.includes('findDrawingAtPoint') && !inlineChartScript.includes('selectDrawingForQuickEdit'), 'drawing double-tap quick-edit shortcut is removed');
assert(inlineChartScript.includes('function fitRightPriceScaleToVisibleCandles(') && inlineChartScript.includes('function autoFitPriceScaleOnly()') && inlineChartScript.includes('function resetChartToDefaultView()') && inlineChartScript.includes('function toggleFullscreenMode()') && inlineChartScript.includes('axisPendingDoubleTapTimer'), 'chart double-tap toggles fullscreen, axis double-tap resets default view, and axis triple-tap auto-fits vertical scale');
assert((inlineChartScript.match(/autoscaleInfoProvider: \(\) => null/g) || []).length >= 5, 'MA and Anchored VWAP overlay series are excluded from right price-scale auto-fit');
const isCryptoMatch = html.match(/function isCryptoSymbolJs\([\s\S]*?\n\}/);
const precMatch = html.match(/function getPricePrecision\([\s\S]*?\n\}/);
assert(isCryptoMatch && precMatch, 'isCryptoSymbolJs and getPricePrecision helpers exist');
const getPrec = vm.runInNewContext(isCryptoMatch[0] + '\n(' + precMatch[0] + ')', { String, Number, Math });
assert(getPrec('USD_JPY', 155.123) === 3 && getPrec('GBP_JPY', 194.5) === 3, 'JPY pairs use 3 decimal precision');
assert(getPrec('XAG_USD', 31.456) === 3 && getPrec('XAU_USD', 2650.12) === 2 && getPrec('BTC_USD', 95000) === 2 && getPrec('EUR_USD', 1.08452) === 5, 'XAG, XAU, crypto, and major forex use expected precision');
assert(getPrec('DOGEUSDT', 0.31245) === 5 && getPrec('XRPUSDT', 2.1543) === 4 && getPrec('ADAUSDT', 0.8542) === 5 && getPrec('PEPEUSDT', 0.00001823) === 8, 'low-priced crypto pairs use magnitude-based precision');
assert(inlineChartScript.includes('function getCachedHtfBarsForSeconds(') && inlineChartScript.includes('getCachedHtfBarsForSeconds(reqSec) || resampleBars(candles, reqSec)'), 'buildMtfMaSeries reuses loaded HTF candle caches');
assert(inlineChartScript.includes('const rowY = new Array(rowCount + 1);') && inlineChartScript.includes('const sentimentRows = sideWidth ? new Array(rowCount) : null;'), 'VP render loop precomputes row coordinates and sentiment once per frame');
assert(inlineChartScript.includes('function getCachedVpHistoryFingerprint(') && !inlineChartScript.includes('candles.findIndex(c => Number(c.time) === Number(profileRangeEndCandle.time))'), 'VP history fingerprint is memoized and range-end lookup uses binary search');
// Binary-search range helpers
const bsMatch = html.match(/function findFirstBarAtOrAfter\([\s\S]*?function sliceBarsInTimeRange\([\s\S]*?\n\}/);
assert(bsMatch, 'binary-search timestamp helpers exist');
const bsCtx = vm.runInNewContext(bsMatch[0] + '; ({ findFirstBarAtOrAfter, findLastBarAtOrBefore, findBarIndexByTime, sliceBarsInTimeRange })', { Number });
const bsBars = [{ time: 10 }, { time: 20 }, { time: 30 }, { time: 40 }, { time: 50 }];
assert(bsCtx.findBarIndexByTime(bsBars, 30) === 2 && bsCtx.findBarIndexByTime(bsBars, 25) === -1, 'findBarIndexByTime finds exact timestamp or -1');
const bsSlice = bsCtx.sliceBarsInTimeRange(bsBars, 15, 40);
assert(bsSlice.length === 3 && bsSlice[0].time === 20 && bsSlice[2].time === 40, 'sliceBarsInTimeRange returns exact inclusive range');
assert(!inlineChartScript.includes('candles.findIndex(c => c.time === anchor.time)') && !inlineChartScript.includes('candles.findIndex(c => Number(c.time) === frvpEndTime)'), 'shiftAnchor and FRVP lookup use binary search');
assert(inlineChartScript.includes('cfg.vpPocColor,cfg.vpVahColor,cfg.vpValColor,cfg.vpShowPriceLabels'), 'vpSig tracks VP color and label visibility settings');
assert(inlineChartScript.includes('const preDragSnapshot = cloneDrawings();') && inlineChartScript.includes('if (st.preDragSnapshot)'), 'drawing undo snapshots only commit after actual drag movement');
assert(inlineChartScript.includes('function scheduleOverlayLoop()') && inlineChartScript.includes('function scheduleLiveOverlayLoop()') && inlineChartScript.includes("document.addEventListener('visibilitychange'"), 'overlay rAF loops pause when hidden and resume on visibilitychange');
assert(inlineChartScript.includes('MAGNET_STORAGE_KEY') && inlineChartScript.includes('function snapPriceToBarOhlc(') && !html.includes('id="btn-draw-magnet"') && html.includes('id="btn-draw-magnet-bar"'), 'OHLC Magnet snap toggle lives only in the individual drawing edit menu (#draw-manage)');
assert(inlineChartScript.includes('drawHandle(dctx, s1.x, s1.y);') && inlineChartScript.includes('drawHandle(dctx, s2.x, s2.y);') && inlineChartScript.includes('const MAGNET_SNAP_PX = 12;'), 'Magnet uses 12px snap radius and locks handles strictly to snapped anchor coordinates');
assert(inlineChartScript.includes('function fibRatio(d, value) { return d.reverse ? Number(value) : 1-Number(value); }') && inlineChartScript.includes("if (type === 'fib') delete clean.reverse;") && inlineChartScript.includes("if (type === 'fib') drawing.reverse = false;"), 'Fib follows TradingView retracement convention and never leaks reverse through the global template');
assert(inlineChartScript.includes('const containedIdx = Math.max(0, findLastBarAtOrBefore(candles, ptTime));') && inlineChartScript.includes('if (xEnd > xStart && xEnd > 0 && xStart < paneW)'), 'anchorToScreen preserves LTF-to-HTF positions and off-screen Fib levels are skipped');
assert(inlineChartScript.includes("dctx.setLineDash([4, 4]);") && inlineChartScript.includes("if (JSON.stringify(d) !== beforeJson)"), 'rect midline is dashed and no-op Save does not pollute drawing undo history');
assert(inlineChartScript.includes('const d1RolledBehind = lastD1Sec < currentDayStart - 3600;'), 'chart legend guards previous D1 close across daily session rollover');
assert(inlineChartScript.includes('function loadDrawingsForSymbol(sym, legacyName)') && inlineChartScript.includes('loadDrawingsForSymbol(symbol, legacyDisplayName)'), 'drawings migrate seamlessly from legacy display names to canonical market symbols');
assert(inlineChartScript.includes('fibSettings') && inlineChartScript.includes('drawingTemplates') && inlineChartScript.includes('zoomBars'), 'backup/restore preserves Fib settings, drawing templates, and zoom preferences');
// Initial Balance (IB Levels) checks
assert(html.includes('onclick="switchTab(3)">IB Levels</button>') && html.includes('<div class="tab-pane" id="pane-9">'), 'IB Levels tab button and pane-9 exist');
assert(html.indexOf('Volume Profile</button>') < html.indexOf('IB Levels</button>') && html.indexOf('IB Levels</button>') < html.indexOf('Trend Strength</button>'), 'IB Levels tab sits immediately after Volume Profile');
assert(inlineChartScript.includes('const SETTINGS_PANE_GROUPS = [[0], [1], [2], [9], [3,4], [5], [6], [7], [8]];') && inlineChartScript.includes('panes.length !== 10') && inlineChartScript.includes("querySelectorAll('.tab-pane').length === 10"), 'settings tab grouping and 10-pane guard match IB Levels placement');
assert(inlineChartScript.includes('ctx.lineWidth = 0.5;') && inlineChartScript.includes('ctx.setLineDash([2, 2]);') && inlineChartScript.includes('ctx.setLineDash([]);'), 'IB lines render at fixed 0.5px, faint dotted while developing and solid once locked');
assert(!html.includes('ibWidth') && !html.includes('ibLineStyle') && !html.includes('ibStyle'), 'IB line style/width customization controls are intentionally omitted');
assert(!html.includes('ibSel') && html.includes("upd('ibShowSyd'") && html.includes("upd('ibShowTok'") && html.includes("upd('ibShowLon'") && html.includes("upd('ibShowNy'") && html.includes("upd('ibView'"), 'IB uses SYD/TOK/LDN/NY checkboxes without Session dropdown while keeping Display mode intact');
assert(inlineChartScript.includes('if (ib.isOpen && ib.x2 >= lastBarTime) {\n            x2 = rawX;') && inlineChartScript.includes('if (x2 > rawX) x2 = rawX;'), 'IB line endpoints match Key levels/VWAPs at rawX and never extend past current candle');
assert(inlineChartScript.includes('fillRoundBadge(ctx, it.x - 3, it.drawY - 6, it.w, 12, 3.5, hexToRgba(cfg.cBg || \'#ece1cd\', 0.92), hexToRgba(it.col || \'#8C8174\', 0.38));'), 'IB labels use staggered rounded badge backgrounds matching Key levels and VWAPs');
const parseSessMatch = html.match(/function parseSessionRange\([\s\S]*?\n\}/);
const ibHelpersMatch = html.match(/const ibZoneFmtCache = new Map\(\);[\s\S]*?function computeInitialBalanceLevels\([\s\S]*?\n\}/);
assert(parseSessMatch && ibHelpersMatch, 'IB helper functions exist');
const ibCtx = vm.runInNewContext(
  bsMatch[0] + '\n' + parseSessMatch[0] + '\n' + ibHelpersMatch[0] +
  '\nfunction getDailyVolumeProfileSessionBounds(sec, src) { const s = Math.floor(sec / 86400) * 86400; return { start: s, end: s + 86400 }; }' +
  '\n({ normalizeIbSession, getIbSessionWindow, computeInitialBalanceLevels })',
  { Map, Date, Intl, Math, Number, String, Array, RegExp }
);
assert(ibCtx.normalizeIbSession('0930-1600', '0800-1700') === '0930-1600', 'normalizeIbSession accepts valid HHMM-HHMM');
assert(ibCtx.normalizeIbSession('2500-1700', '0800-1700') === '0800-1700' && ibCtx.normalizeIbSession('bad', '0800-1700') === '0800-1700', 'normalizeIbSession rejects invalid session strings');
const fullDayRef = Math.floor(Date.UTC(2026, 0, 15, 14, 0, 0) / 1000);
const fullDayWin = ibCtx.getIbSessionWindow('0000-0000', 'UTC', fullDayRef);
assert(fullDayWin.end - fullDayWin.start === 86400, '0000-0000 session spans full 24 hours');
const overnightRef = Math.floor(Date.UTC(2026, 0, 15, 2, 0, 0) / 1000);
const overnightWin = ibCtx.getIbSessionWindow('2200-0600', 'UTC', overnightRef);
assert(overnightWin.start === Math.floor(Date.UTC(2026, 0, 14, 22, 0, 0) / 1000) && overnightWin.end === Math.floor(Date.UTC(2026, 0, 15, 6, 0, 0) / 1000), 'midnight-crossing IB session rolls back to previous day start');
const nyWinterWin = ibCtx.getIbSessionWindow('0800-1700', 'America/New_York', Math.floor(Date.UTC(2026, 0, 15, 15, 0, 0) / 1000));
const nySummerWin = ibCtx.getIbSessionWindow('0800-1700', 'America/New_York', Math.floor(Date.UTC(2026, 6, 15, 15, 0, 0) / 1000));
assert(nyWinterWin.start === Math.floor(Date.UTC(2026, 0, 15, 13, 0, 0) / 1000) && nySummerWin.start === Math.floor(Date.UTC(2026, 6, 15, 12, 0, 0) / 1000), 'getIbSessionWindow handles New York DST transitions accurately');
const sampleDayBars = [];
const dayStart = Math.floor(Date.UTC(2026, 0, 14, 20, 0, 0) / 1000);
for (let t = dayStart; t <= Math.floor(Date.UTC(2026, 0, 15, 16, 0, 0) / 1000); t += 1800) {
  sampleDayBars.push({ time: t, open: 100, high: 100 + (t - dayStart) / 3600, low: 99, close: 100 });
}
const baseIbCfg = { ibShow: true, ibShowSyd: true, ibShowTok: true, ibShowLon: true, ibShowNy: true, ibDurSel: 'H1', ibView: "All of today's sessions", ibSydSess: '0800-1700', ibTokSess: '0900-1800', ibLonSess: '0800-1700', ibNySess: '0800-1700', ibIdxSess: '0930-1600', ibOilSess: '0900-1700' };
const us30Ib = ibCtx.computeInitialBalanceLevels(sampleDayBars, 1800, 'US30_USD', 'OANDA', baseIbCfg);
assert(us30Ib.map(x => x.name).join(',') === 'SYD,TOK,LDN,US' && us30Ib.find(x => x.name === 'US').start === Math.floor(Date.UTC(2026, 0, 15, 14, 30, 0) / 1000), 'US30_USD respects checkboxes and keeps US cash hours for NY');
const us30OnlyNy = ibCtx.computeInitialBalanceLevels(sampleDayBars, 1800, 'US30_USD', 'OANDA', { ...baseIbCfg, ibShowSyd: false, ibShowTok: false, ibShowLon: false, ibShowNy: true });
assert(us30OnlyNy.length === 1 && us30OnlyNy[0].name === 'US', 'Unchecking SYD/TOK/LDN leaves only US cash session on US30_USD');
const oilIb = ibCtx.computeInitialBalanceLevels(sampleDayBars, 1800, 'WTICO_USD', 'OANDA', baseIbCfg);
assert(oilIb.map(x => x.name).join(',') === 'SYD,TOK,LDN,NY' && oilIb.find(x => x.name === 'NY').start === Math.floor(Date.UTC(2026, 0, 15, 14, 0, 0) / 1000), 'WTICO_USD respects checkboxes and keeps Oil NY hours');
const eurAll = ibCtx.computeInitialBalanceLevels(sampleDayBars, 1800, 'EUR_USD', 'OANDA', baseIbCfg);
assert(eurAll.map(x => x.name).join(',') === 'SYD,TOK,LDN,NY' && eurAll.every(x => !x.forming), 'EUR_USD shows all checked sessions locked after IB close');
const eurCustom = ibCtx.computeInitialBalanceLevels(sampleDayBars, 1800, 'EUR_USD', 'OANDA', { ...baseIbCfg, ibShowSyd: false, ibShowTok: false });
assert(eurCustom.map(x => x.name).join(',') === 'LDN,NY', 'EUR_USD freely mixes selected IB checkboxes');
const eurLiveOnly = ibCtx.computeInitialBalanceLevels(sampleDayBars, 1800, 'EUR_USD', 'OANDA', { ...baseIbCfg, ibView: 'Live session only' });
assert(eurLiveOnly.length === 1 && eurLiveOnly[0].name === 'NY', 'Live session only displays the most recently started open session');
const formingBars = sampleDayBars.filter(b => b.time <= Math.floor(Date.UTC(2026, 0, 15, 13, 30, 0) / 1000));
const formingIb = ibCtx.computeInitialBalanceLevels(formingBars, 1800, 'EUR_USD', 'OANDA', baseIbCfg);
assert(formingIb.find(x => x.name === 'NY').forming === true && formingIb.find(x => x.name === 'LDN').forming === false, 'IB distinguishes developing vs locked sessions accurately');
assert(ibCtx.computeInitialBalanceLevels(sampleDayBars, 3600, 'EUR_USD', 'OANDA', baseIbCfg).length === 0, 'IB hides on timeframes above M30');

// Batch audit regression tests
// 1. calcSQZ seeded from price avoids zero-anchor distortion on high-priced BTC bars
const btcSqzBars = Array.from({ length: 40 }, (_, i) => ({ close: 95000 + Math.sin(i / 3) * 120 }));
const btcSqzOut = vm.runInNewContext('(' + sqzMatch[0] + ')()', {
  cfg: { enableSqz: true, sqzLen: 10, sqzConv: 40, sqzSrc: 'close' },
  candles: btcSqzBars,
  getPriceSrc: b => b.close,
  Array, Math
});
assert(btcSqzOut && Number.isFinite(btcSqzOut.psi) && Number.isFinite(btcSqzOut.previous), 'calcSQZ produces finite PSI for high-priced BTC bars');

// 2. Monday PDH/PDL resolves Friday's trading day on OANDA when weekend has no bars
const localEpochMatch = html.match(/function localDateEpoch\([\s\S]*?\n\}/);
const dailyLevelsMatch = html.match(/function buildMarketDailyLevels\([\s\S]*?\n\}/);
assert(localEpochMatch && dailyLevelsMatch, 'localDateEpoch and buildMarketDailyLevels exist');
const localDateEpochFn = vm.runInNewContext('(' + localEpochMatch[0] + ')', { zonedParts, Date, Math });
const buildDailyFn = vm.runInNewContext('(' + dailyLevelsMatch[0] + ')', {
  marketDaySpec, marketTradingDateParts, localDateEpoch: localDateEpochFn, zonedParts, shiftLocalDate, Math, Number, String, Date, Map, Intl,
  isFinite: Number.isFinite
});
// Friday 2026-01-16 bars followed by Monday 2026-01-19 bars (skipping Sat/Sun)
const monBars = [
  { time: Math.floor(Date.UTC(2026, 0, 16, 12, 0, 0) / 1000), open: 1.090, high: 1.095, low: 1.085, close: 1.092 },
  { time: Math.floor(Date.UTC(2026, 0, 16, 16, 0, 0) / 1000), open: 1.092, high: 1.099, low: 1.088, close: 1.094 },
  { time: Math.floor(Date.UTC(2026, 0, 19, 12, 0, 0) / 1000), open: 1.094, high: 1.096, low: 1.091, close: 1.095 }
];
const monLevels = buildDailyFn(monBars, 'EUR_USD', 'OANDA LIVE');
assert(monLevels && monLevels.previous && monLevels.previous.high === 1.099 && monLevels.previous.low === 1.085, 'Monday PDH/PDL uses Friday trading day when weekend has no bars');

// 3. sameCandleArrayData catches a modified bar in the middle of the series
const sameCandlePointMatch = html.match(/function sameCandlePoint\([\s\S]*?\n\}/);
const sameCandlesMatch = html.match(/function sameCandleArrayData\([\s\S]*?\n\}/);
assert(sameCandlePointMatch && sameCandlesMatch, 'sameCandlePoint and sameCandleArrayData exist');
const sameCandlePointFn = vm.runInNewContext('(' + sameCandlePointMatch[0] + ')', { Number });
const sameCandlesFn = vm.runInNewContext('(' + sameCandlesMatch[0] + ')', { sameCandlePoint: sameCandlePointFn, Number, Array });
const seqA = Array.from({ length: 120 }, (_, i) => ({ time: i * 60, open: 10, high: 12, low: 9, close: 11, volume: 100 }));
const seqB = seqA.map((b, i) => i === 57 ? { ...b, close: 11.5 } : { ...b });
assert(sameCandlesFn(seqA, seqA.map(b => ({ ...b }))) === true, 'sameCandleArrayData returns true for identical series');
assert(sameCandlesFn(seqA, seqB) === false, 'sameCandleArrayData detects middle-bar modification');

// 4. tsmTf4 defaults to 'D' (not '1D') and pickReadableTextColor selects contrasting text
assert(inlineChartScript.includes("tsmTf4:'D'"), "DEFAULT_CFG.tsmTf4 defaults to 'D'");
const pickTextMatch = html.match(/function pickReadableTextColor\([\s\S]*?\n\}/);
assert(pickTextMatch, 'pickReadableTextColor helper exists');
const pickText = vm.runInNewContext('(' + pickTextMatch[0] + ')', { String, Number, parseInt });
assert(pickText('#FFFFFF') === '#141A24' && pickText('#000000') === '#FFFFFF', 'pickReadableTextColor picks dark ink on white and light ink on black');

// 5. OANDA token EditText remains unmasked plain text per user preference
const mainKt = fs.readFileSync(require('path').resolve(__dirname, '../app/src/main/java/com/oanda/litechart/MainActivity.kt'), 'utf8');
assert(!mainKt.includes('TYPE_TEXT_VARIATION_PASSWORD') && !mainKt.includes('PasswordTransformationMethod'), 'OANDA tokenInput stays unmasked plain text');
assert(!mainKt.includes('settings.allowFileAccess = true'), 'WebView allowFileAccess is disabled');

// Deep audit (beta-build-565) regression checks
// A. ES2017 / older WebView compatibility (minSdk 26)
assert(!/\?\?/.test(inlineChartScript), 'inline chart script avoids ES2020 nullish coalescing (??)');
assert(!/\?\.[A-Za-z_$\[\(]/.test(inlineChartScript), 'inline chart script avoids ES2020 optional chaining (?.)');
const inlineCss = (html.match(/<style>([\s\S]*?)<\/style>/) || ['', ''])[1];
assert(!/\binset\s*:\s*0\b/.test(inlineCss), 'CSS avoids bare inset: 0 shorthand for older WebViews');
assert(!inlineChartScript.includes('editing-active'), 'dead editing-active class toggles are removed');
assert(!inlineChartScript.includes('subscribeVisiblePriceRangeChange'), 'dead subscribeVisiblePriceRangeChange listener is removed');

// B. DEFAULT_CFG baseline uses DGT values directly (fresh installs & Reset)
const defCfgMatch = html.match(/const DEFAULT_CFG = \{[\s\S]*?\n\};/);
const defAssignMatch = html.match(/Object\.assign\(DEFAULT_CFG, \{[\s\S]*?\}\);/);
assert(defCfgMatch && defAssignMatch, 'DEFAULT_CFG declaration and baseline Object.assign exist');
const defaultCfgObj = vm.runInNewContext(defCfgMatch[0] + '\n' + defAssignMatch[0] + '\nDEFAULT_CFG;', { Object });
assert(defaultCfgObj.vpBarThickness === 80 && defaultCfgObj.vpBarLenMult === 31 && defaultCfgObj.vpHistogramScale === 4, 'DEFAULT_CFG ships DGT VP defaults directly');
assert(defaultCfgObj.vpNumBars === 100 && defaultCfgObj.vpPocMode === 'Developing POC' && defaultCfgObj.vpShowSentiment === true, 'DEFAULT_CFG ships DGT row count, POC mode, and sentiment defaults');

// C. renderTSMOverlay maps '' -> 'Chart' and 'D' -> '1D'
const tsmOverlayMatch = html.match(/function renderTSMOverlay\([\s\S]*?\n\}/);
assert(tsmOverlayMatch && tsmOverlayMatch[0].includes("'CHART':'Chart'") && tsmOverlayMatch[0].includes("'D':'1D'"), "renderTSMOverlay maps ''/CHART to Chart and D to 1D");

// D. inSession treats 0000-0000 as full 24h session
const inSessMatch = html.match(/function inSession\([\s\S]*?\n\}/);
assert(inSessMatch, 'inSession helper exists');
const inSessionFn = vm.runInNewContext(parseSessMatch[0] + '\n(' + inSessMatch[0] + ')', {
  cfg: { enableSessions: true, enableNY: true, nyTime: '0000-0000' },
  fmtNY, getMinutesInZone: getMins,
  Number, Math, parseInt, String
});
assert(inSessionFn(Date.UTC(2026, 0, 15, 0, 0) / 1000, 'Ny') === true && inSessionFn(Date.UTC(2026, 0, 15, 12, 0) / 1000, 'Ny') === true && inSessionFn(Date.UTC(2026, 0, 15, 23, 59) / 1000, 'Ny') === true, 'inSession returns true for 0000-0000 24h range');

// E. Fractional crypto volumes preserved in VWMA and buildAnchoredVWAP
const avwapMatch = html.match(/function buildAnchoredVWAP\([\s\S]*?\n\}/);
assert(avwapMatch && !avwapMatch[0].includes('Math.max(vol || 1, 1)') && !avwapMatch[0].includes('Math.max(c.volume || 1, 1)'), 'buildAnchoredVWAP preserves fractional crypto volumes');
assert(!inlineChartScript.includes('Math.max(c.volume || 1, 1)'), 'VWMA and resampling preserve fractional crypto volumes');

// F. Real NY 17:00 getDailyVolumeProfileSessionBounds with computeInitialBalanceLevels (no UTC mock)
const oandaDayStartMatch = html.match(/function getOandaDailySessionStart\([\s\S]*?\n\}/);
const dailyVpBoundsMatch = html.match(/function getDailyVolumeProfileSessionBounds\([\s\S]*?\n\}/);
assert(oandaDayStartMatch && dailyVpBoundsMatch && oandaDayStartMatch[0].includes('local.hour === 24'), 'getOandaDailySessionStart includes hour === 24 guard');
assert(dailyVpBoundsMatch[0].includes('isCryptoSymbolJs(currentSymbol)'), 'getDailyVolumeProfileSessionBounds treats OANDA crypto as UTC 00:00');
const realIbCtx = vm.runInNewContext(
  isCryptoMatch[0] + '\n' +
  'const currentSymbol = "EUR_USD";\n' +
  bsMatch[0] + '\n' + parseSessMatch[0] + '\n' +
  'const nyZoneFmtCache = new Map();\n' +
  oandaDayStartMatch[0] + '\n' +
  dailyVpBoundsMatch[0] + '\n' +
  ibHelpersMatch[0] + '\n' +
  '({ getDailyVolumeProfileSessionBounds, computeInitialBalanceLevels })',
  { Map, Date, Intl, Math, Number, String, Array, RegExp, zonedParts: (sec, tz) => {
      const parts = new Intl.DateTimeFormat('en-US', { timeZone: tz, year:'numeric', month:'2-digit', day:'2-digit', hour:'2-digit', minute:'2-digit', hour12:false }).formatToParts(new Date(sec * 1000));
      const get = t => Number((parts.find(p => p.type === t) || {}).value || 0);
      let hour = get('hour'); if (hour === 24) hour = 0;
      return { year: get('year'), month: get('month'), day: get('day'), hour, minute: get('minute') };
    }
  }
);
const winterNyDay = realIbCtx.getDailyVolumeProfileSessionBounds(Math.floor(Date.UTC(2026, 0, 15, 10, 0, 0) / 1000), 'OANDA');
assert(winterNyDay.start === Math.floor(Date.UTC(2026, 0, 14, 22, 0, 0) / 1000), 'real NY 17:00 EST daily session starts at 22:00 UTC');
const summerNyDay = realIbCtx.getDailyVolumeProfileSessionBounds(Math.floor(Date.UTC(2026, 6, 15, 10, 0, 0) / 1000), 'OANDA');
assert(summerNyDay.start === Math.floor(Date.UTC(2026, 6, 14, 21, 0, 0) / 1000), 'real NY 17:00 EDT daily session starts at 21:00 UTC');
const realEurIb = realIbCtx.computeInitialBalanceLevels(sampleDayBars, 1800, 'EUR_USD', 'OANDA', baseIbCfg);
assert(realEurIb.some(x => x.name === 'SYD') && realEurIb.some(x => x.name === 'LDN') && realEurIb.some(x => x.name === 'NY'), 'computeInitialBalanceLevels works with real NY 17:00 daily bounds');

// G. Non-adjacent ibLabels horizontal overlap detection
assert(inlineChartScript.includes('const ibHorzOverlap = (a, b) => a.x < b.x + b.w && a.x + a.w > b.x;') && inlineChartScript.includes('for (let j = 0; j < i; j++)'), 'ibLabels collision pass compares against all previously placed labels');

// H. Event-driven overlay rAF, H-Line contrast, and Kotlin invariants
assert(inlineChartScript.includes('if (performance.now() < overlayInteractionUntil) scheduleOverlayLoop();') && inlineChartScript.includes('function syncCountdownTimer()'), 'overlay loops are event-driven with 1s countdown timer');
assert(inlineChartScript.includes('drawAxisTag(p.toFixed(priceDec),candleSeries.priceToCoordinate(p),hCol,pickReadableTextColor(hCol));'), 'H-Line drag tag uses contrasting text color');
assert(inlineChartScript.includes('const HLINE_HIT_SLOP = 14;') && inlineChartScript.includes('abortActiveDrawingDragForPinch'), 'H-Line uses consistent slop and aborts drag for pinch-zoom');

const oandaKt = fs.readFileSync(path.resolve(__dirname, '../app/src/main/java/com/oanda/litechart/OandaClient.kt'), 'utf8');
const alertKt = fs.readFileSync(path.resolve(__dirname, '../app/src/main/java/com/oanda/litechart/AlertStore.kt'), 'utf8');
const alertServiceKt = fs.readFileSync(path.resolve(__dirname, '../app/src/main/java/com/oanda/litechart/PriceAlertService.kt'), 'utf8');
const networkUtilsKt = fs.readFileSync(path.resolve(__dirname, '../app/src/main/java/com/oanda/litechart/NetworkUtils.kt'), 'utf8');
assert(oandaKt.includes('fun getInstance(') && oandaKt.includes('seriesCacheMaxBytes = 36L * 1024L * 1024L') && oandaKt.includes('keyMutexes'), 'OandaClient is singleton with 36MB cache and per-key mutexes');
assert(alertKt.includes('object AlertStore') && alertServiceKt.includes('isOandaMarketClosedNy(') && alertServiceKt.includes('EXTRA_RESET_AUTH_BACKOFF'), 'AlertStore is standalone; PriceAlertService keeps NY DST market hours and auth backoff reset');
assert(mainKt.includes('window.completeChartLoading') && mainKt.includes('streamGen.incrementAndGet()') && mainKt.includes('AlertStore.'), 'MainActivity handles warm-switch completion, onPause streamGen bump, and AlertStore sync');

// I. MA crossover bias (replaces Price vs MA & removes maBiasMode)
const maBiasMatch = html.match(/function evaluateMaCrossoverBias\([\s\S]*?\n\}/);
assert(maBiasMatch, 'evaluateMaCrossoverBias helper exists');
const evalMaBias = vm.runInNewContext('(' + maBiasMatch[0] + ')', { Array, Number });
assert(defaultCfgObj.biasUseMA12 === true && defaultCfgObj.biasUseMA34 === true && !('maBiasMode' in defaultCfgObj), 'DEFAULT_CFG uses biasUseMA12/biasUseMA34 without maBiasMode');
assert(!html.includes("upd('maBiasMode'") && html.includes("upd('biasUseMA12'") && html.includes("upd('biasUseMA34'"), 'Settings UI replaces M1-M4 and Verdict Mode with MA1/2 and MA3/4 checkboxes');
assert(!inlineChartScript.includes('close > v ? 1 : close < v ? -1 : 0'), 'Price-vs-MA bias calculation is completely removed');
const fullOn = { biasUseMA12: true, biasUseMA34: true, ma1: { bias: true }, ma2: { bias: true }, ma3: { bias: true }, ma4: { bias: true } };
assert(evalMaBias([10, 9, 20, 18], fullOn).text === 'MA1/2▲ MA3/4▲   LONG 2/2' && evalMaBias([10, 9, 20, 18], fullOn).isLong, 'both bullish pairs yield LONG 2/2');
assert(evalMaBias([9, 10, 18, 20], fullOn).text === 'MA1/2▼ MA3/4▼   SHORT 2/2' && evalMaBias([9, 10, 18, 20], fullOn).isShort, 'both bearish pairs yield SHORT 2/2');
assert(evalMaBias([10, 9, 18, 20], fullOn).text === 'MA1/2▲ MA3/4▼   NEUT' && !evalMaBias([10, 9, 18, 20], fullOn).isLong, 'split pairs yield NEUT');
assert(evalMaBias([10, 9, 20, 20], fullOn).text === 'MA1/2▲ MA3/4•   NEUT', 'bullish + equal pair yields NEUT without Majority mode');
assert(evalMaBias([10, 9, 18, 20], { ...fullOn, biasUseMA34: false }).text === 'MA1/2▲   LONG 1/1', 'only MA1/2 checked yields LONG 1/1');
assert(evalMaBias([10, 9, 18, 20], { ...fullOn, biasUseMA12: false }).text === 'MA3/4▼   SHORT 1/1', 'only MA3/4 checked yields SHORT 1/1');
assert(evalMaBias([10, 9, 18, 20], { ...fullOn, biasUseMA12: false, biasUseMA34: false }).text === 'N/A', 'no pairs checked yields N/A');
assert(evalMaBias([10, null, 18, 20], fullOn).text === 'MA3/4▼   SHORT 1/1', 'missing MA in pair skips only that pair');
assert(evalMaBias([10, 9, 20, 18], { ...fullOn, ma2: { bias: false } }).text === 'MA3/4▲   LONG 1/1', 'per-MA bias=false disables its pair');
assert(inlineChartScript.includes('merged.biasUseMA12 = safeParsed.biasUseMA1 !== false && safeParsed.biasUseMA2 !== false;'), 'normalizeConfig migrates legacy biasUseMA1..4 flags');

// J. Deep audit v2 (beta-build-567) invariants & regression tests
// 1. Trailing-timer frame scheduler (no silent 33ms dropped frames)
assert(inlineChartScript.includes('let overlayThrottleTimer = null;') && inlineChartScript.includes('let liveOverlayThrottleTimer = null;'), 'overlay & live overlay loops use trailing throttle timers instead of dropping frames');
// 2. Visible Range VP includes rightmost visible bar intrabars
assert(inlineChartScript.includes('const visibleEndTime = veCandle ? Number(veCandle.time) + Math.max(1, getVolumeProfileTfSeconds(currentTf)) - 1 : undefined;'), 'Visible Range VP includes full rightmost candle span');
// 3. 0000-0000 session range in recalcAllDCC & chronological lastSessKey
assert(inlineChartScript.includes('state.startM === state.endM') && inlineChartScript.includes('state.lastActiveIdx >= latestSessBarIdx'), 'recalcAllDCC handles 0000-0000 and picks chronological lastSessKey');
// 4. NaN safety in evaluateMaCrossoverBias
assert(evalMaBias([NaN, 10, 20, 18], fullOn).text === 'MA3/4▲   LONG 1/1', 'evaluateMaCrossoverBias skips NaN values cleanly');
// 5. resetDccConfig calls runRecalc & syncs native/UI state
assert(/window\.resetDccConfig = function\(\)[\s\S]*?runRecalc\(\);[\s\S]*?renderDrawings\(\);/.test(inlineChartScript), 'resetDccConfig triggers runRecalc and full UI/overlay sync');
// 6. updateLiveVolumeProfileCandle preserves zero-volume ticks (0, not 1)
const zeroVolBars = [{ time: 1700000040, open: 10, high: 10, low: 10, close: 10, volume: 5 }];
updateLiveVolumeProfileCandle(zeroVolBars, 10.5, 1700000045, 0, 10.5, 10, 60);
assert(zeroVolBars[0].volume === 5, 'updateLiveVolumeProfileCandle preserves explicit 0 volume ticks');
// 7. formatTz hour === 24 guard & clampNum empty string guard
assert(inlineChartScript.includes("if (h === '24') h = '00';"), 'formatTz guards hour 24 -> 00');
const clampMatch = html.match(/function clampNum\([^)]*\)\{[^\n]*\}/);
assert(clampMatch, 'clampNum helper exists');
const clampFn = vm.runInNewContext('(' + clampMatch[0] + ')', { Math, Number });
assert(clampFn('', 0, 100, 80) === 80 && clampFn('   ', 0, 100, 80) === 80 && clampFn('0', 0, 100, 80) === 0, 'clampNum returns fallback for blank strings and keeps explicit 0');
// 8. Retired AutoDST keys removed from DEFAULT_CFG & VP keys moved to VISUAL_ONLY_KEYS
assert(!('londonAutoDST' in defaultCfgObj) && !('nyAutoDST' in defaultCfgObj) && !('sydneyAutoDST' in defaultCfgObj), 'retired AutoDST keys removed from DEFAULT_CFG');
assert(inlineChartScript.includes("'vpMode','vpLookbackBars','vpNumBars','vpVaPercent','vpPolarityMethod','vpPocMode'"), 'VP-only keys live in VISUAL_ONLY_KEYS');
// 9. isCryptoSymbolJs recognizes OANDA non-BTC/ETH crypto pairs
const isCryptoFn = vm.runInNewContext('(' + isCryptoMatch[0] + ')', { String });
assert(isCryptoFn('SOL_USD') === true && isCryptoFn('LTC_USD') === true && isCryptoFn('EUR_USD') === false, 'isCryptoSymbolJs matches marketDaySpec crypto coverage');
// 10. Kotlin & Android invariants for beta-build-567
const manifestXml = fs.readFileSync(path.resolve(__dirname, '../app/src/main/AndroidManifest.xml'), 'utf8');
assert(manifestXml.includes('uiMode|density'), 'AndroidManifest handles uiMode/density configChanges');
assert(fs.existsSync(path.resolve(__dirname, '../app/src/main/res/drawable/ic_alert_chart.xml')), 'monochrome ic_alert_chart notification icon exists');
assert(mainKt.includes('mtfSyncPending') && mainKt.includes('vpSyncPending'), 'MainActivity tracks pending MTF/VP sync across pause/resume');
assert(mainKt.includes('!mtfSyncPending && !vpSyncPending'), 'reloadFeed does not short-circuit when MTF/VP sync is pending');
assert(mainKt.includes('settings.allowContentAccess = false') && mainKt.includes('shouldOverrideUrlLoading'), 'WebView disables content access and allowlists local assets');
assert(mainKt.includes('val safeSpread = if (spread.isFinite() && spread >= 0.0) spread else -1.0'), 'MainActivity passes -1.0 for unknown spread instead of 0.0');
assert(mainKt.includes('!url.startsWith("file:///android_asset/")'), 'shouldOverrideUrlLoading blocks non-asset origins');
assert(oandaKt.includes('entry.tuples === tuples') && oandaKt.includes('cacheEpoch') && oandaKt.includes('accountMutex'), 'OandaClient guards disk writes, cache epoch, and accountId resolution');
assert(alertServiceKt.includes('nextOandaPollAtMs') && alertServiceKt.includes('nextBinancePollAtMs') && alertServiceKt.includes('R.drawable.ic_alert_chart') && alertServiceKt.includes('batchBadRequest'), 'PriceAlertService uses per-provider poll deadlines, custom alert icon, and 400-only fallback');

// 11. beta-build-568 audit polish, cleanup, and upgrade-safety invariants
const buildGradle = fs.readFileSync(path.resolve(__dirname, '../app/build.gradle.kts'), 'utf8');
const themesXml = fs.readFileSync(path.resolve(__dirname, '../app/src/main/res/values/themes.xml'), 'utf8');
assert(buildGradle.includes('1_800_000_000 + ciRun') && buildGradle.includes('versionName = "1.0.$ciRun"'), 'build.gradle.kts uses upgrade-safe deterministic versionCode/versionName');
assert(fs.existsSync(path.resolve(__dirname, '../app/proguard-rules.pro')), 'app/proguard-rules.pro exists for JavascriptInterface preservation');
assert(!inlineChartScript.includes('lastDrawingTap'), 'drawing double-tap quick-edit is removed');
assert(inlineChartScript.includes("mode = 'move-shape'"), 'selected two-point drawings support whole-shape body drag');
assert(inlineChartScript.includes('openResetConfirmModal') && !html.includes("confirm('Reset all chart settings"), 'styled dark reset confirmation modal replaces window.confirm');
assert(inlineChartScript.includes('POC Opacity (%)') && inlineChartScript.includes('vp-lookback-row') && inlineChartScript.includes('tsm-pos-row'), 'POC Opacity control and conditional row IDs exist');
assert(inlineChartScript.includes('btn-fib-add-level') && inlineChartScript.includes('normalizeIbSession') && inlineChartScript.includes('function escAttr('), 'Fib level add button, IB validation, and escAttr exist');
assert(!html.includes('inset: 0;'), 'avoid CSS inset shorthand for older Android WebView compatibility');
assert(mainKt.includes('import androidx.appcompat.app.AlertDialog') && !mainKt.includes('import android.app.AlertDialog'), 'MainActivity uses AppCompat AlertDialog matching Theme.OandaLite.Dialog');
assert(themesXml.includes('android:colorAccent'), 'themes.xml sets android:colorAccent alongside colorAccent');
assert(mainKt.includes('TYPE_TEXT_FLAG_NO_SUGGESTIONS'), 'OANDA token input disables keyboard suggestions while remaining unmasked');
assert(mainKt.includes('registerForActivityResult') && !mainKt.includes('onActivityResult('), 'backup export/import uses Activity Result API');
assert(mainKt.includes('onAuthError') && mainKt.includes('AtomicBoolean') && oandaKt.includes('onAuthError?.invoke(resp.code)'), 'auth error handling stops retry loop cleanly and thread-safely');
assert(mainKt.includes('ACTION_APP_NOTIFICATION_SETTINGS'), 'alert sheet surfaces blocked-notification banner with settings link');

// 12. beta-build-571 audit hardening invariants
const marketUtilsKt = fs.readFileSync(path.resolve(__dirname, '../app/src/main/java/com/oanda/litechart/MarketSymbolUtils.kt'), 'utf8');
assert(marketUtilsKt.includes('object MarketSymbolUtils') && marketUtilsKt.includes('SOL') && marketUtilsKt.includes('WTICO'), 'MarketSymbolUtils centralizes crypto and oil/gas precision');
assert(oandaKt.includes('MarketSymbolUtils.isCryptoSymbol') && oandaKt.includes('MarketSymbolUtils.toBinanceSymbol'), 'OandaClient delegates crypto helpers to MarketSymbolUtils');
assert(alertServiceKt.includes('MarketSymbolUtils.isCryptoSymbol') && alertServiceKt.includes('MarketSymbolUtils.toBinanceSymbol') && alertServiceKt.includes('MarketSymbolUtils.formatPrice'), 'PriceAlertService delegates crypto and formatting helpers to MarketSymbolUtils');
assert(mainKt.includes('MarketSymbolUtils.formatPrice'), 'MainActivity delegates price formatting to MarketSymbolUtils');
assert(inlineChartScript.includes("up.startsWith('XAG') || up.startsWith('WTICO') || up.startsWith('BCO') || up.startsWith('NATGAS')"), 'chart.html getPricePrecision formats WTICO/BCO/NATGAS to 3 decimals');
assert(inlineChartScript.includes('ALLOWED_DRAWING_TYPES') && inlineChartScript.includes('backupSnapshot') && inlineChartScript.includes('shouldReplaceDrawings'), 'importChartBackup validates drawing types/timestamps, rolls back on QuotaExceededError, and protects against empty wipes');
assert(inlineChartScript.includes('if (cw <= 0 || ch <= 0) return;'), 'handleChartContainerResize guards zero-size layout passes');
assert(oandaKt.includes('resp.code == 429') && oandaKt.includes('Retry-After'), 'streamOandaHttp honors Retry-After on HTTP 429');
assert(alertServiceKt.includes('override fun onTimeout(startId: Int)'), 'PriceAlertService overrides onTimeout defensively');
assert(mainKt.includes('pending_backup_export.json') && mainKt.includes('Export expired'), 'MainActivity persists pending backup export across process death');

// 13. Compact header, narrower price scale, balanced default zoom, and fullscreen gestures
assert(mainKt.includes('fun toggleFullscreen()') && mainKt.includes('WindowInsetsCompat.Type.statusBars()') && mainKt.includes('if (isFullscreen)'), 'MainActivity implements fullscreen header+status-bar toggle with Back exit');
assert(mainKt.includes('headerContainer') && mainKt.includes('headerContent') && mainKt.includes('UiTheme.HEADER_BTN_SIZE'), 'MainActivity wraps compact top header for animated fullscreen collapse');
assert(inlineChartScript.includes('const DEFAULT_VISIBLE_BARS = 65;') && inlineChartScript.includes('const DEFAULT_RIGHT_OFFSET = 14;'), 'chart uses wider default visible bars and compact right offset');
assert(inlineChartScript.includes("({tiny:'6px',small:'7px',normal:'8.5px'}[dashSize] || '6px')"), 'dashboard table uses compact font sizing');
assert(inlineChartScript.includes('const VERTICAL_FIT_PAD_MULT = 1.85;') && inlineChartScript.includes('const VERTICAL_FIT_MIN_BARS = 28;') && inlineChartScript.includes('fitRightPriceScaleToVisibleCandles(initialTargetRange)'), 'double-tap, triple-tap, and initial load share compact ~30% vertical fit');

// 14. Full audit #1-#18 fixes (alert provider wake, IB live colors, shiftAnchor, lifecycle, backup IO, hardening)
assert(alertServiceKt.includes('nextOandaPollAtMs == Long.MAX_VALUE') && alertServiceKt.includes('nextBinancePollAtMs == Long.MAX_VALUE') && alertServiceKt.includes('coroutineScope {'), 'PriceAlertService resets Long.MAX_VALUE poll timestamps and polls OANDA/Binance concurrently');
assert(oandaKt.includes('badWatchlistSymbolUntilMs') && oandaKt.includes('badWatchlistSymbolBackoffMs'), 'OandaClient quarantines HTTP 400/404 watchlist symbols with backoff');
assert(marketUtilsKt.includes('SUI|ARB|OP|NEAR|ATOM|UNI|PEPE') && inlineChartScript.includes('SUI|ARB|OP|NEAR|ATOM|UNI|PEPE'), 'MarketSymbolUtils and chart.html share expanded crypto base tickers');
assert(mainKt.includes('dataJob?.cancel()') && mainKt.includes('Lifecycle.State.STARTED'), 'MainActivity cancels dataJob onPause and guards mtfJob launch');
assert(mainKt.includes('LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES'), 'MainActivity uses shortEdges cutout mode in fullscreen');
assert(mainKt.includes('lifecycleScope.launch(Dispatchers.IO)') && mainKt.includes('tmp.renameTo(target)'), 'MainActivity writes pending backup file atomically off the UI thread');
assert(inlineChartScript.includes("const ibColor = (ib.name === 'SYD' ? cfg.ibSydColor"), 'IB session colors resolve live from cfg during overlay render');
assert(inlineChartScript.includes('const contained = findLastBarAtOrBefore(candles, Number(anchor.time));'), 'shiftAnchor falls back to containing HTF bar instead of teleporting to live bar');
assert(inlineChartScript.includes('LEGACY_MIGRATION_FLAGS') && inlineChartScript.includes('if (hadSavedConfigBeforeBaseline)'), 'legacy migrations run only on existing installs and flags are marked on fresh installs');
assert(inlineChartScript.includes('fixedObstacles') && inlineChartScript.includes('ibHorzOverlap(cur, obs)'), 'IB labels avoid overlapping VWAP/key-level/VP labels');
assert(inlineChartScript.includes('const chgSign = chgZero ?') && inlineChartScript.includes('const pctSign = pctZero ?'), 'legend daily change suppresses negative sign when rounded to zero');
assert(inlineChartScript.includes('normHex(merged[k]) || defVal') && inlineChartScript.includes('Number.isFinite(n) ? n : defVal'), 'normalizeConfig sanitizes all hex colors and numeric config fields');
assert(inlineChartScript.includes('if (magnetBtn) magnetBtn.style.display = (hasSel || hasTool)'), 'OHLC Magnet toggle is available while a drawing tool is active');
assert(inlineChartScript.includes('tickMarkFormatter:') && inlineChartScript.includes('applyCanvasSettings()'), 'applyCanvasSettings refreshes time-axis tick formatter for timezone changes');
assert(inlineChartScript.includes('setVisibleLogicalRange({ from: prevLr.from - excess, to: prevLr.to - excess })'), 'onLiveTick overflow trim preserves visible logical range');
assert(inlineChartScript.includes('function getMedianCandleRange(startIdx, endIdx)'), 'getMedianCandleRange measures the visible window');

// 15. Native Histogram (Option B), Section 2/3/4 upgrades
assert(inlineChartScript.includes('Math.max(1, Math.min(window.devicePixelRatio || 1, 4))') && !inlineChartScript.includes('Math.min(window.devicePixelRatio || 1, 2)'), 'all overlay canvases use full DPR up to 4x');
assert(inlineChartScript.includes('cfg.cBg, cfg.cLines, cfg.lblSizeTxt'), 'overlay sig includes cfg.cLines');
assert(inlineChartScript.includes('const x1Direct = ts.timeToCoordinate(b.t1), x2Direct = ts.timeToCoordinate(b.t2);'), 'session boxes fall back to getChartTimeCoordinate when partially off-screen');
assert(inlineChartScript.includes('if (Math.abs(fibP1 - fibP2) < 1e-12)'), 'Fib customization rejects identical anchor prices');
assert(inlineChartScript.includes('function updateTabSearchBadges(') && html.includes('.tab-badge'), 'settings search displays match count badges on tab chips');
assert(inlineChartScript.includes('btn-draw-lock') && inlineChartScript.includes('btn-draw-dup') && !html.includes('btn-draw-hide-all') && !html.includes('btn-draw-unhide-all'), 'drawing lock and duplicate exist; Hide/Show buttons moved to header long-press');
assert(!html.includes('btn-draw-popup-undo') && !html.includes('btn-draw-popup-redo') && inlineChartScript.includes("drawManage.classList.toggle('visible', hasSel || hasTool || drawHistorySessionActive);"), 'drawing popup contains only tools; Undo/Redo stay in #draw-manage with history session support');
assert(html.includes('grid-template-columns: repeat(5, minmax(52px, 60px))') && html.includes('@keyframes uiFadeOut') && html.includes('@keyframes uiPopOut'), 'drawing popup uses single-row 5-tool grid with smooth pop-out/fade-out closing animation');
assert(inlineChartScript.includes("m.style.transition = 'none';") && inlineChartScript.includes('void m.offsetHeight;'), 'settings modal forces pre-frame translateY(105%) reflow for smooth slide-up open animation');
assert(html.includes('id="draw-undo-toast"') && inlineChartScript.includes('}, 3500);') && inlineChartScript.includes("showDrawUndoToast('Drawing deleted'"), 'deleting a drawing shows a 3.5s Undo toast pill');
assert(mainKt.includes('navButtons["draw"]') && mainKt.includes('setDrawingsHiddenState') && mainKt.includes('#D67A80') && inlineChartScript.includes('window.toggleDrawingsHidden'), 'bottom Draw button 3-gesture handler toggles hidden drawings with muted red tint');
const uiThemeKt = fs.readFileSync(path.resolve(__dirname, '../app/src/main/java/com/oanda/litechart/ui/UiTheme.kt'), 'utf8');
const unifiedSheetKt = fs.readFileSync(path.resolve(__dirname, '../app/src/main/java/com/oanda/litechart/ui/UnifiedBottomSheet.kt'), 'utf8');
assert(unifiedSheetKt.includes('dialog.show()'), 'UnifiedBottomSheet.show displays the dialog');
assert(!uiThemeKt.includes('v.isPressed = false'), 'addPressFeedback does not clear pressed state before View.onTouchEvent fires click');
assert(!mainKt.includes('FLAG_SECURE') && !mainKt.includes('overflowBtn'), 'MainActivity allows screenshots and removes unused overflowBtn');
assert(inlineChartScript.includes('if (tool) {\n    drawHistorySessionActive = false;\n    hideDrawUndoToast();\n    if (drawingsHidden)'), 'activating a drawing tool ends Undo session, clears stale toast, and automatically unhides drawings');
assert(inlineChartScript.includes('Math.max(idx1, idx2) + 3 >= candles.length ? -3 : 3'), 'duplicate drawing shifts left when near live edge');
assert(mainKt.includes('editAboveChip') && mainKt.includes('editModeChips') && !mainKt.includes('simple_spinner_dropdown_item'), 'Edit Alert dialog uses dark-themed Above/Below and MID/BID/ASK chips');
assert(mainKt.includes('selectMarket(0)') && alertServiceKt.includes('badSymbolUntilMs.clear()'), 'backup restore switches away from removed active symbol and credential reset clears bad-symbol quarantine');
assert(inlineChartScript.includes('(n === prevN + 1 && lastT > prevLastT)'), 'native volume histogram supports O(1) new-bar append');
assert(inlineChartScript.includes('if (!d || d.locked) return false;'), 'locked drawings resist drag editing');
assert(inlineChartScript.includes("parts.push('R ' + f(rng))") && inlineChartScript.includes("parts.push('V ' +"), 'interactive crosshair readout displays % change, range, and volume');
assert(mainKt.includes('settings.textZoom = 100'), 'WebView locks textZoom to 100 for system font size resilience');
assert(mainKt.includes('activeAlertPriceRefresh'), 'open alert sheet refreshes current price on live ticks');
assert(mainKt.includes('fun getWatchlistAndAlertsJson()') && mainKt.includes('fun restoreWatchlistAndAlertsJson(') && inlineChartScript.includes('getWatchlistAndAlertsJson') && inlineChartScript.includes('restoreWatchlistAndAlertsJson'), 'JSON backup includes watchlist and price alerts');
assert(mainKt.includes('"All Alerts"') && mainKt.includes('showEditAlertPopup') && mainKt.includes('triggerMode'), 'alert sheet supports All Alerts view, edit popup, repeat, and Bid/Ask/Mid trigger mode');
assert(alertServiceKt.includes('badSymbolUntilMs') && alertServiceKt.includes('data class AlertQuote') && alertServiceKt.includes('rearmIds'), 'PriceAlertService supports bad-symbol quarantine, Bid/Ask/Mid quotes, and repeat auto-rearm');
assert(mainKt.includes('listOf(activeWatchlistDialog, activeAiNewsDialog, activeAlertDialog, activeTimeframeDialog, activeApiDialog, activePopupDialog).forEach'), 'onNewIntent dismisses all open dialogs before switching symbols');

// 16. Pre-stable audit fixes & drawing management UX
assert(inlineChartScript.includes('function safeSetItem(') && inlineChartScript.includes('FORBIDDEN_KEYS'), 'chart.html wraps legacy localStorage writes and blocks prototype-pollution keys on backup import');
assert(html.includes('id="clear-drawings-confirm-overlay"') && html.includes('id="btn-clear-all-drawings"') && !html.includes('cDrawOpacity"'), 'clear-current modal and clear-all button exist; retired global drawing opacity removed from Settings');
assert(inlineChartScript.includes('if (!anchor) return false;'), 'tryBeginSelectedDrawingDrag guards null anchor before locking chart');
assert(inlineChartScript.includes('btn-draw-alert') && mainKt.includes('fun openAlertDialogWithPrice('), 'H-Line quick-edit bar opens Alert dialog pre-filled with line price');
assert(mainKt.includes('override fun onRenderProcessGone(') && mainKt.includes('pendingImportBackupJson'), 'MainActivity recovers from WebView renderer kills and queues backup imports across recreation');
assert(mainKt.includes('Triple("draw", R.drawable.ic_draw, "Drawing")') && mainKt.includes('window.openDrawingPopup()'), 'bottom Drawing button opens drawing popup');
assert(alertServiceKt.includes('repeatRearmCooldownMs') && alertServiceKt.includes('commitSync = true') && alertServiceKt.includes('isQuoteFresh('), 'PriceAlertService enforces repeat cooldown, synchronous commit, and stale-quote filtering');
assert(oandaKt.includes('hostCooldownUntilMs') && networkUtilsKt.includes('cont.resume(response) { response.close() }') && oandaKt.includes('executeCancellable(') && alertServiceKt.includes('executeCancellable('), 'HTTP clients enforce shared host 429/418 cooldowns and safe cancellable response close');
assert(html.includes('z-index: 240;') && html.includes('id="view-fit-pill"') && inlineChartScript.includes('function animateChartViewRange(') && inlineChartScript.includes("animateChartViewRange(targetRange, targetPrice, 260, 'Default View')") && inlineChartScript.includes("animateChartViewRange(null, targetPrice, 220, 'Auto Fit')"), 'Undo toast sits above Settings (z-index 240) and double/triple-tap use smooth dual-axis glide with confirmation pill');
assert(mainKt.includes('bottomTfBadgeTv') && mainKt.includes('openClearCurrentChartConfirm') && mainKt.includes('toggleDrawingsHidden') && !mainKt.includes('topBar.addView(alertBtn)'), 'bottom nav shows live TF badge, bell alerts, no duplicate top alertBtn, and 3-gesture Drawing button');
assert(inlineChartScript.includes('vpShowVolumeHist') && inlineChartScript.includes('vpHistOpacity') && inlineChartScript.includes('prevBarChanged'), 'bottom histogram supports toggle, shared opacity, separate colors, and n-2 updates');

console.log('Performance, DST offset, SQZ, IB Levels, audit v1/v2/v3/v4 fixes, and UX polish checks passed.');
