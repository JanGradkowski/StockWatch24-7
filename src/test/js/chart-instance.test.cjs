const {test, beforeEach} = require('node:test');
const assert = require('node:assert/strict');
const {StockWatchI18n} = require('./i18n-stub.cjs');
const CandleStore = require('../../main/resources/static/js/chart-candle-store.js');

// The browser globals chart-instance.js reads, as small fakes that record what the chart does.
const PRICE_ONLY = new Set(['renko', 'lineBreak', 'kagi', 'pointFigure']);
function fakeSeries(type) {
  return {type, options: {}, markers: [], primitives: [], data: [],
    setData(data) { this.data = data; }, setMarkers(markers) { this.markers = markers; },
    applyOptions(options) { Object.assign(this.options, options); }, setSeriesOrder(order) { this.order = order; },
    attachPrimitive(primitive) { this.primitives.push(primitive); }};
}
function fakeChart() {
  const chart = {series: [], scaleOptions: {}, rangeListeners: [],
    removeSeries(series) { chart.removed = (chart.removed || []).concat(series); chart.series = chart.series.filter(item => item !== series); },
    addSeries(definition, options) { const series = fakeSeries(definition); series.options = {...options}; chart.series.push(series); return series; },
    addCustomSeries(view, options) { return chart.addSeries('custom', options); },
    applyOptions(options) { chart.options = options; },
    priceScale: () => ({applyOptions(options) { Object.assign(chart.scaleOptions, options); }, options: () => chart.scaleOptions}),
    panes: () => [{getHeight: () => 412}],
    takeScreenshot: () => ({width: 800, height: 400}),
    timeScale: () => ({subscribeVisibleLogicalRangeChange(callback) { chart.rangeListeners.push(callback); },
      getVisibleLogicalRange: () => ({from: 1.2, to: 3}), setVisibleLogicalRange(range) { chart.visible = range; }})};
  return chart;
}
function element() {
  const classes = new Set();
  return {hidden: true, children: [], clientHeight: 500, clientWidth: 800, style: {}, attributes: {}, listeners: {},
    classList: {add: name => classes.add(name), remove: name => classes.delete(name), contains: name => classes.has(name)},
    replaceChildren(...items) { this.children = items; }, append(...items) { this.children.push(...items); },
    setAttribute(key, value) { this.attributes[key] = value; }, addEventListener(type, listener) { this.listeners[type] = listener; },
    querySelectorAll: () => []};
}
const charts = [];
Object.assign(globalThis, {
  StockWatchI18n,
  document: {documentElement: {dataset: {theme: 'dark'}}, createElement: element, body: {}},
  matchMedia: () => ({matches: false}),
  requestAnimationFrame: callback => { callback(); return 1; },
  LightweightCharts: {PriceScaleMode: {Normal: 0, Logarithmic: 1, Percentage: 2, IndexedTo100: 3}, CandlestickSeries: 'Candlestick'},
  StockWatchCharts: {createChart: () => { const chart = fakeChart(); charts.push(chart); return chart; }, isLight: () => false},
  StockWatchChartTypes: {
    TYPES: ['candles', 'hollow', 'line', 'area', 'baseline', 'renko', 'lineBreak', 'kagi', 'pointFigure'],
    isPriceOnly: type => PRICE_ONLY.has(type), isOhlc: type => ['candles', 'hollow'].includes(type),
    create: (chart, type) => chart.addSeries(type, {}),
    data: (type, candles) => candles.map(candle => ({time: candle.time, close: candle.close, value: candle.close})),
    options: type => ({type}),
    addAnchoredLine(chart, options, anchors) {
      const line = chart.addSeries('anchored', options);
      line.reanchor = () => { line.reanchored = (line.reanchored || 0) + 1; line.anchors = anchors(); };
      return line;
    },
    priceOnly: (type, candles) => ({series: 'candles', box: 2, items: candles.map(candle => ({timestamp: candle.timestamp})),
      data: candles.map(candle => ({time: candle.time, close: candle.close}))}),
    elementIndex: time => time
  }
});
const ChartInstance = require('../../main/resources/static/js/chart-instance.js');

const DAY = 86400;
const START = Date.UTC(2026, 0, 5) / 1000;
function setup() {
  const store = new CandleStore();
  store.replace(Array.from({length: 5}, (_, index) => ({timestamp: START + index * DAY, openPrice: 100 + index,
    highPrice: 103 + index, lowPrice: 99 + index, closePrice: 101 + index * 2, volume: 10 + index})));
  const calls = [];
  const hook = name => (...args) => calls.push([name, ...args]);
  const parts = {stage: element(), container: element(), priceOnlyContainer: element(), priceOnlyLegend: element(), body: element(),
    toolbarHost: element()};
  const view = new ChartInstance({symbol: 'AAPL', interval: () => '1d', store, parts,
    hooks: {priceRepaint: hook('priceRepaint'), seriesReplaced: hook('seriesReplaced'), chartTypeChanging: hook('chartTypeChanging'),
      scaleChanged: hook('scaleChanged'), stageHeightChanged: hook('stageHeightChanged')}});
  const extras = [];
  view.mount();
  view.drawingManager = {setSeries(series) { this.series = series; }, setMode(mode) { this.mode = mode; }};
  view.indicatorManager = {setPriceSeries(series) { this.series = series; }, setExtra: (key, value) => extras.push([key, value]),
    priceScaleChanged() { this.scaleChanges = (this.scaleChanges || 0) + 1; }, showValuesAt(time) { this.valuesAt = time; },
    setVolume(enabled) { this.volume = enabled; }, refreshVolume() {}};
  return {view, store, calls, parts, extras, chart: charts[charts.length - 1]};
}

beforeEach(() => { charts.length = 0; });

test('mounting creates the chart and a price series that tells the page when it repaints', async () => {
  const {view, chart, calls} = setup();
  assert.equal(view.chart, chart);
  assert.equal(view.priceSeries.type, 'candles');
  assert.equal(view.priceSeries.order, 0, 'indicators and overlays draw above the price');
  const draw = () => view.priceSeries.primitives[0].paneViews()[0].renderer().draw();
  draw();
  draw();
  await Promise.resolve();
  assert.deepEqual(calls.filter(call => call[0] === 'priceRepaint'), [['priceRepaint']], 'one call per microtask');
  assert.equal(view.pricePaneHeight(), 412);
});

test('a new chart type replaces the main series everywhere and tells the page', () => {
  const {view, chart, calls} = setup();
  const before = view.priceSeries;
  view.setChartType('line');
  assert.equal(view.chartType, 'line');
  assert.equal(view.seriesType, 'line');
  assert.notEqual(view.priceSeries, before);
  assert.deepEqual(chart.removed, [before]);
  assert.equal(view.drawingManager.series, view.priceSeries);
  assert.equal(view.indicatorManager.series, view.priceSeries);
  assert.deepEqual(view.priceSeries.data.map(point => point.close), [101, 103, 105, 107, 109]);
  assert.deepEqual(calls.map(call => call[0]).filter(name => name !== 'scaleChanged'), ['chartTypeChanging', 'seriesReplaced']);
  view.setChartType('line');
  assert.equal(chart.removed.length, 1, 'the same type keeps its series');
  view.setChartType('nonsense');
  assert.equal(view.chartType, 'candles', 'an unknown type falls back to candles');
});

test('price-only types open their own view and leave the main series alone', () => {
  const {view, parts, calls, chart} = setup();
  const series = view.priceSeries;
  view.setChartType('renko');
  assert.ok(view.priceOnlyActive());
  assert.equal(view.priceSeries, series);
  assert.ok(parts.stage.classList.contains('price-only-view'));
  assert.equal(parts.priceOnlyContainer.hidden, false);
  assert.equal(view.drawingManager.mode, 'cursor', 'drawing tools pause over the price-only view');
  assert.equal(view.priceOnly.items.length, 5);
  assert.equal(charts.length, 2, 'the price-only view has its own chart');
  assert.ok(calls.some(call => call[0] === 'stageHeightChanged'));
  view.setChartType('candles');
  assert.equal(view.priceOnlyActive(), false);
  assert.equal(parts.priceOnlyContainer.hidden, true);
  assert.equal(chart.removed, undefined, 'back to the same main series type');
});

test('the price scale is applied to both charts, saved with the layout and shown in the toolbar', () => {
  const {view, chart, calls, extras} = setup();
  const line = view.addPriceOverlayLine({color: 'red'});
  view.togglePriceScale('log');
  assert.equal(chart.scaleOptions.mode, 1);
  assert.equal(line.reanchored, 1, 'lines on the price scale are rebuilt when it switches to log');
  assert.equal(view.indicatorManager.scaleChanges, 1);
  assert.deepEqual(extras.at(-1), ['scale', {mode: 'log', invert: false}]);
  assert.ok(calls.some(call => call[0] === 'scaleChanged'));
  view.togglePriceScale('invert');
  assert.equal(chart.scaleOptions.invertScale, true);
  assert.equal(line.reanchored, 1, 'only a switch to or from log rebuilds them');
  view.setSavedScale({mode: 'weird', invert: false});
  assert.equal(view.scale.mode, 'normal');
  chart.scaleOptions.autoScale = false;
  view.syncAutoScale();
  assert.equal(view.scale.auto, false, 'dragging the axis switched automatic scaling off');
});

test('overlay lines stop being rebuilt once the chart removes them', () => {
  const {view, chart} = setup();
  const line = view.addPriceOverlayLine({});
  chart.removeSeries(line);
  view.reanchorPriceOverlays();
  assert.equal(line.reanchored, undefined);
});

test('split markers sit on the first candle after the split and follow the switch', () => {
  const {view, extras} = setup();
  view.setSplitData([{lastTimestamp: START + DAY, numerator: 4, denominator: 1}]);
  assert.equal(view.priceSeries.markers.length, 1);
  assert.equal(view.priceSeries.markers[0].time, '2026-01-07');
  view.setSplitMarkers(false);
  assert.deepEqual(view.priceSeries.markers, []);
  assert.deepEqual(extras.at(-1), ['splits', false]);
  view.setSplitMarkers(true, false);
  assert.equal(view.priceSeries.markers.length, 1);
  assert.deepEqual(extras.at(-1), ['splits', false], 'a saved setting is applied without saving it again');
  view.setSplitData('not a list');
  assert.deepEqual(view.priceSeries.markers, []);
});

test('the price legend shows the candle under the crosshair, else the newest', () => {
  const {view} = setup();
  const values = info => info.values.map(item => item.value);
  const newest = view.priceLegendInfo(null);
  assert.equal(newest.title, 'AAPL · Daily');
  assert.equal(values(newest)[3], '109.00');
  const second = view.priceLegendInfo({time: '2026-01-06'});
  assert.deepEqual(values(second), ['101.00', '104.00', '100.00', '103.00', '+1.98%']);
  assert.deepEqual(values(view.priceLegendInfo({time: START + DAY})), values(second), 'seconds find the same candle');
  assert.equal(view.candleIndexAt({year: 2026, month: 1, day: 7}), 2);
  assert.equal(view.candleIndexAt('2025-01-01'), -1);
});

test('values at a time set in code go to the legends; clearing shows the newest again', () => {
  const {view} = setup();
  view.showValuesAt('2026-01-06');
  assert.equal(view.indicatorManager.valuesAt, '2026-01-06');
  view.clearValues();
  assert.equal(view.indicatorManager.valuesAt, null);
});

test('the currency shows on the price axis except on phones', () => {
  const {view} = setup();
  view.setCurrency('EUR');
  assert.equal(view.priceSeries.options.priceFormat.formatter(12.5), '12.50 EUR');
});

test('volume follows the switch and is saved unless it came from the layout', () => {
  const {view, extras} = setup();
  view.setVolumeEnabled(false);
  assert.equal(view.indicatorManager.volume, false);
  assert.deepEqual(extras.at(-1), ['volume', false]);
  view.setVolumeEnabled(true, false);
  assert.equal(view.volumeEnabled, true);
  assert.deepEqual(extras.at(-1), ['volume', false]);
  assert.deepEqual(view.themedVolumeData().map(item => item.value), [10, 11, 12, 13, 14]);
});

test('two charts on one page keep their own state and pass their layout and drawing options on', () => {
  const first = setup();
  const second = setup();
  first.view.setChartType('line');
  first.view.togglePriceScale('log');
  first.view.setSplitData([{lastTimestamp: START, numerator: 2, denominator: 1}]);
  assert.equal(second.view.chartType, 'candles');
  assert.equal(second.view.scale.mode, 'normal');
  assert.deepEqual(second.view.priceSeries.markers, []);
  assert.notEqual(first.view.chart, second.view.chart);

  // Managers: the second chart saves its own layout, shares the page's per-type defaults and does not activate on hover.
  const made = {indicators: [], drawings: [], stores: []};
  globalThis.StockWatchIndicatorManager = function (options) {
    made.indicators.push(options);
    Object.assign(this, {setVolume() {}, setPriceInfo() {}});
  };
  globalThis.StockWatchDrawing = {
    ServerDrawingStore: {shared: (symbol, keys) => { made.stores.push([symbol, keys.length]); return {symbol}; }},
    DrawingManager: function (options) { made.drawings.push(options); this.on = () => () => {}; }
  };
  const defaults = {};
  const store = new CandleStore();
  const parts = {stage: element(), container: element(), priceOnlyContainer: element(), priceOnlyLegend: element(), toolbarHost: element()};
  const slot = new ChartInstance({symbol: 'AAPL', interval: () => '1wk', store, parts, scope: 'stock.slot2', typeDefaults: defaults,
    ownsTypeDefaults: false, activateOnHover: false});
  slot.mount();
  slot.createDrawingManager({alerts: true});
  slot.createIndicatorManager();
  assert.equal(made.indicators[0].scope, 'stock.slot2');
  assert.equal(made.indicators[0].typeDefaults, defaults);
  assert.equal(made.indicators[0].ownsTypeDefaults, false);
  assert.equal(made.drawings[0].activateOnHover, false);
  assert.deepEqual(made.stores, [['AAPL', 3]], "one shared store per symbol on the page, with this browser's old keys");
  const page = new ChartInstance({symbol: 'AAPL', interval: () => '1d', store, parts});
  assert.deepEqual([page.scope, page.typeDefaults, page.ownsTypeDefaults, page.activateOnHover], ['stock', null, true, true],
    "the page's first chart keeps today's behaviour");
  delete globalThis.StockWatchIndicatorManager;
  delete globalThis.StockWatchDrawing;
});
