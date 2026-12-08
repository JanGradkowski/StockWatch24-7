// Candle replay must never show a bar, an indicator value or a marker from after the day the chart stands on
// (docs/charting-multichart-replay-sharing-plan.md §8). The stock page's real chart modules run in JSDOM over a fake
// Lightweight Charts that records everything drawn, against a fake server built from the recorded as-of fixtures that
// answers after random delays. Seeded random sequences of steps, step backs, play, jumps, interval switches,
// indicator changes and failed requests check after every action that nothing stored, drawn or asked for reaches past
// the day, that a step back takes back exactly what its step drew, and that the legends are not stale.
//
// 150 sequences by default (about 30 s); CI runs the plan's 500 (REPLAY_SEQUENCES=500, about 100 s). A failure names
// its seed: REPLAY_SEED=<seed> REPLAY_SEQUENCES=1 REPLAY_TRACE=1 runs only that one and prints what led to it.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const {JSDOM} = require('jsdom');
const {StockWatchI18n} = require('./i18n-stub.cjs');
const {replayMarkup} = require('./replay-page-markup.cjs');
const FIXTURE = require('../resources/replay-fixtures/as-of-twins.json');

const SCRIPTS = ['chart-theme.js', 'chart-drawing-core.js', 'chart-drawing-icons.js', 'chart-types.js', 'chart-indicators.js',
  'chart-candle-store.js', 'chart-instance.js', 'chart-replay.js', 'stock-replay.js'];
const SEQUENCES = Number(process.env.REPLAY_SEQUENCES) || 150;
const FIRST_SEED = Number(process.env.REPLAY_SEED) || 1;
// The newest replay day: the day before "now".
const LATEST = '2024-03-27';
const NOW = new Date('2024-03-28T12:00:00Z');
const iso = seconds => new Date(seconds * 1000).toISOString().slice(0, 10);
// Values made in the page's window have its prototypes; they are compared as plain data.
const plain = value => JSON.parse(JSON.stringify(value));

const line = (key, color) => ({key, style: 'LINE', color, width: 2, lineStyle: 0, visible: true});
const CATALOG = {formulaFunctions: [], formulaSeries: [], indicators: [
  {type: 'RSI', shortName: 'RSI', category: 'MOMENTUM', placement: 'PANEL', visibleRangeDependent: false, shapes: false,
    inputs: [{key: 'period', kind: 'INTEGER', defaultValue: 14, min: 2, max: 500, step: 1},
      {key: 'upper', kind: 'DECIMAL', defaultValue: 70, min: 0, max: 100, step: 1},
      {key: 'lower', kind: 'DECIMAL', defaultValue: 30, min: 0, max: 100, step: 1}],
    outputs: [line('value', '#a78bfa')], fills: [], references: [50], zones: {upperInput: 'upper', lowerInput: 'lower'}},
  {type: 'SMA', shortName: 'SMA', category: 'MOVING_AVERAGES', placement: 'PRICE', visibleRangeDependent: false, shapes: false,
    inputs: [{key: 'period', kind: 'INTEGER', defaultValue: 9, min: 1, max: 500, step: 1},
      {key: 'source', kind: 'SOURCE', defaultValue: 'close', choiceSet: 'source', options: ['close']}],
    outputs: [line('value', '#60a5fa')], fills: [], references: []},
  {type: 'RATIO', shortName: 'Ratio', category: 'STATISTICS', placement: 'PANEL', visibleRangeDependent: false, shapes: false,
    inputs: [{key: 'symbol', kind: 'SYMBOL', defaultValue: 'SPY'}], outputs: [line('value', '#ff9f43')], fills: [], references: []},
  {type: 'WILLIAMS_FRACTALS', shortName: 'Fractals', category: 'TREND', placement: 'PRICE', visibleRangeDependent: false, shapes: false,
    inputs: [{key: 'periods', kind: 'INTEGER', defaultValue: 2, min: 1, max: 20, step: 1}],
    outputs: [{key: 'upFractal', style: 'MARKERS', color: '#64e8bd', visible: true, shape: 'arrowDown', position: 'aboveBar'},
      {key: 'downFractal', style: 'MARKERS', color: '#ff647c', visible: true, shape: 'arrowUp', position: 'belowBar'}],
    fills: [], references: []}
]};
const LAYOUT = {extras: {}, paneHeights: {}, indicators: [
  {id: 'rsi', type: 'RSI', inputs: {}, pane: 'own'},
  {id: 'rsiSmooth', type: 'SMA', inputs: {period: 5, source: 'ind:rsi:value'}, pane: 'own'},
  {id: 'ratio', type: 'RATIO', inputs: {symbol: 'RPLB'}, pane: 'own'},
  {id: 'fractals', type: 'WILLIAMS_FRACTALS', inputs: {}, pane: 'price'},
  {id: 'higher', type: 'SMA', inputs: {period: 10}, pane: 'price'}
].map(config => ({styles: {}, fills: {}, visible: true, intervals: null, ...config}))};
const NON_CAUSAL_TYPES = new Set(['WILLIAMS_FRACTALS']);

function mulberry32(seed) {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6D2B79F5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

// ---- what the server knows: every recorded bar and causal value, per interval

function recordedHistory() {
  const truth = {};
  const of = interval => (truth[interval] ||= {bars: new Map(), points: new Map(), templates: new Map()});
  const addPoints = (entry, view) => (view.series || []).forEach(series => series.points.forEach(point => {
    const key = `${view.id}:${series.key}`;
    if (!entry.points.has(key)) entry.points.set(key, new Map());
    entry.points.get(key).set(point.timestamp, point.value);
  }));
  FIXTURE.exchanges.forEach(({url, response}) => {
    const candles = /^\/api\/stocks\/RPLA\/candles\?interval=(\w+)&/.exec(url);
    if (candles) response.candles.forEach(candle => of(candles[1]).bars.set(candle.timestamp, candle));
    const batch = /^\/api\/stocks\/RPLA\/chart-indicators\?interval=(\w+)$/.exec(url);
    if (batch) {
      response.indicators.forEach(view => {
        of(batch[1]).templates.set(view.id, view);
        if (view.causal) addPoints(of(batch[1]), view);
      });
    }
    if (url === '/api/replay/reveal') {
      response.slots.forEach(slot => {
        slot.bars.forEach(bar => of(slot.interval).bars.set(bar.timestamp, bar));
        slot.indicators.forEach(view => addPoints(of(slot.interval), view));
      });
    }
  });
  Object.values(truth).forEach(entry => { entry.bars = [...entry.bars.values()].sort((a, b) => a.timestamp - b.timestamp); });
  return truth;
}

/** The values of one output, by timestamp: recorded for the layout's indicators, the close for SMAs added later. */
function truthPoints(truth, interval, config, key) {
  const entry = truth[interval];
  return entry.points.get(`${config.id}:${key}`)
    || new Map(entry.bars.map(bar => [bar.timestamp, bar.closePrice]));
}

function fakeServer(truth, Replay, random) {
  const causal = config => !NON_CAUSAL_TYPES.has(config.type);
  const failing = () => random() < 0.04;

  // A view as the server calculates it as of `day`, from `from`. Non-causal fractals mark bars up to the day and always
  // the newest one, so values calculated as of a later day show if they ever reach the chart.
  function viewAsOf(interval, day, from, config) {
    const entry = truth[interval];
    const cut = Replay.cutoff(interval, day);
    const template = entry.templates.get(config.id);
    const bars = entry.bars.filter(bar => bar.timestamp >= (from ?? 0) && bar.timestamp < cut);
    if (!causal(config)) {
      const markers = [];
      bars.forEach((bar, index) => {
        if (index % 5 === 0 || index === bars.length - 1) markers.push({key: 'upFractal', timestamp: bar.timestamp, price: bar.highPrice});
        if (index % 5 === 2) markers.push({key: 'downFractal', timestamp: bar.timestamp, price: bar.lowPrice});
      });
      return {id: config.id, type: config.type, label: 'Fractals 2', placement: 'PRICE', parameters: config.parameters, series: [],
        references: [], markers, shapes: [], causal: false};
    }
    const keys = template ? template.series.map(series => series.key) : ['value'];
    return {id: config.id, type: config.type, label: template?.label || config.type, placement: template?.placement || 'PRICE',
      parameters: config.parameters, references: template?.references || [], markers: [], shapes: [], causal: true,
      series: keys.map(key => {
        const values = truthPoints(truth, interval, config, key);
        return {key, label: key, style: 'LINE', points: [...values].filter(([timestamp]) => timestamp >= (from ?? 0) && timestamp < cut)
          .sort((a, b) => a[0] - b[0]).map(([timestamp, value]) => ({timestamp, value}))};
      })};
  }

  function candles(url) {
    const query = new URL(url, 'http://localhost').searchParams;
    const interval = query.get('interval');
    const asOf = query.get('asOf');
    const limit = Number(query.get('limit')) || 50;
    const entry = truth[interval];
    const first = iso(entry.bars[0].timestamp);
    if (asOf && (asOf < first || asOf > LATEST)) return {status: 400, body: {error: `Candle replay covers ${first} to ${LATEST}.`}};
    const cut = asOf ? Replay.cutoff(interval, asOf) : Infinity;
    const before = Number(query.get('before')) || Infinity;
    const all = entry.bars.filter(bar => bar.timestamp < cut && bar.timestamp < before);
    const page = all.slice(-limit);
    return {status: 200, body: {candles: page, nextCursor: page[0]?.timestamp ?? null, hasMore: all.length > page.length, source: 'CACHE',
      failureMessage: null}};
  }

  function reveal(body) {
    if (failing()) return {status: 500, body: {error: 'Something went wrong.'}};
    const slot = body.slots[0];
    const interval = slot.interval;
    const start = Replay.cutoff(interval, body.asOf);
    const end = Replay.cutoff(interval, body.until);
    const found = truth[interval].bars.filter(bar => bar.timestamp >= start && bar.timestamp < end);
    const truncated = found.length > 60;
    const bars = found.slice(0, 60);
    const lastDay = bars.length ? Replay.periodEnd(bars[bars.length - 1].timestamp, interval) : body.until;
    const through = lastDay < body.until ? lastDay : body.until;
    const times = new Set(bars.map(bar => bar.timestamp));
    const indicators = [];
    const nonCausal = [];
    (slot.indicators || []).forEach(config => {
      if (!bars.length || !causal(config)) {
        nonCausal.push(config.id);
        return;
      }
      const view = viewAsOf(interval, through, bars[0].timestamp, config);
      indicators.push({id: view.id, series: view.series.map(series => ({...series, points: series.points.filter(point => times.has(point.timestamp))})),
        markers: []});
    });
    return {status: 200, body: {slots: [{symbol: slot.symbol, interval, through, truncated, bars, indicators, nonCausal}]}};
  }

  return function answer(url, method, body) {
    if (url === '/api/chart-indicators/catalog') return {status: 200, body: CATALOG};
    if (url.startsWith('/api/chart-state/layouts/')) return method === 'GET' ? {status: 200, body: {payload: LAYOUT}} : {status: 200, body: {}};
    if (url.startsWith('/api/stocks/RPLA/candles?')) return candles(url);
    if (url.startsWith('/api/stocks/RPLA/splits?')) return {status: 200, body: [{lastTimestamp: 1654214400, numerator: 4, denominator: 1}]};
    const batch = /^\/api\/stocks\/RPLA\/chart-indicators\?interval=(\w+)$/.exec(url);
    if (batch) {
      return {status: 200, body: {interval: batch[1],
        indicators: body.indicators.map(config => viewAsOf(batch[1], body.asOf || LATEST, body.from, config))}};
    }
    if (url === '/api/replay/reveal') return reveal(body);
    if (url === '/api/replay/indicators') {
      if (failing()) return {status: 500, body: {error: 'Something went wrong.'}};
      return {status: 200, body: {asOf: body.asOf, slots: body.slots.map(slot => ({interval: slot.interval,
        indicators: slot.indicators.map(config => viewAsOf(slot.interval, body.asOf, slot.from, config))}))}};
    }
    return {status: 404, body: {error: `No fake for ${method} ${url}`}};
  };
}

// ---- time: every timer of the page runs on a virtual clock

class FakeClock {
  constructor() {
    this.now = 1_000_000;
    this.sequence = 0;
    this.timers = new Map();
  }

  setTimeout(fn, ms = 0, ...args) {
    const id = ++this.sequence;
    this.timers.set(id, {id, at: this.now + Math.max(0, Number(ms) || 0), fn: () => fn(...args)});
    return id;
  }

  clearTimeout(id) {
    this.timers.delete(id);
  }

  next() {
    let best = null;
    this.timers.forEach(timer => { if (!best || timer.at < best.at || (timer.at === best.at && timer.id < best.id)) best = timer; });
    return best;
  }
}

// ---- Lightweight Charts, as a recorder that throws where the library throws

const timeKey = time => {
  if (typeof time === 'string') return Date.parse(`${time}T00:00:00Z`) / 1000;
  if (typeof time === 'number') return time;
  return Date.UTC(time.year, time.month - 1, time.day) / 1000;
};

function fakeLibrary(win, charts) {
  function makeSeries(chart, definition, options, pane) {
    const series = {
      definition, pane, settings: {...options}, rows: [], plugins: [], primitives: [], lines: [],
      setData(data) {
        for (let index = 1; index < data.length; index++) {
          if (!(timeKey(data[index].time) > timeKey(data[index - 1].time))) {
            throw new Error(`data must be asc ordered by time, index=${index}, time=${data[index].time}, prev time=${data[index - 1].time}`);
          }
        }
        series.rows = data.map(item => ({...item}));
      },
      update(item) {
        const last = series.rows[series.rows.length - 1];
        if (last && timeKey(item.time) < timeKey(last.time)) throw new Error(`Cannot update oldest data, last time=${last.time}, new time=${item.time}`);
        if (last && timeKey(item.time) === timeKey(last.time)) series.rows[series.rows.length - 1] = {...item};
        else series.rows.push({...item});
      },
      pop(count = 1) {
        if (count > series.rows.length) throw new Error('Cannot pop more bars than the series holds');
        return series.rows.splice(series.rows.length - count, count);
      },
      data: () => series.rows,
      applyOptions(next) { Object.assign(series.settings, next); },
      options: () => series.settings,
      createPriceLine(settings) {
        const handle = {settings, applyOptions(next) { Object.assign(handle.settings, next); }, options: () => handle.settings};
        series.lines.push(handle);
        return handle;
      },
      removePriceLine(handle) { series.lines = series.lines.filter(item => item !== handle); },
      attachPrimitive(primitive) { series.primitives.push(primitive); primitive.attached?.({chart, series, requestUpdate() {}}); },
      detachPrimitive(primitive) { series.primitives = series.primitives.filter(item => item !== primitive); primitive.detached?.(); },
      setSeriesOrder() {},
      priceScale: () => ({applyOptions() {}, options: () => ({mode: 0})}),
      priceFormatter: () => ({format: value => Number(value).toFixed(2)}),
      priceToCoordinate: price => 500 - price,
      coordinateToPrice: y => 500 - y,
      barsInLogicalRange: () => ({barsBefore: 10, barsAfter: 0}),
      paneIndex: () => chart.paneList.indexOf(series.pane)
    };
    return series;
  }

  function createChart() {
    const chart = {series: [], paneList: [], clicks: [], settings: {}};
    const makePane = () => {
      const node = win.document.createElement('div');
      const pane = {stretch: 1, setStretchFactor(value) { pane.stretch = value; }, getStretchFactor: () => pane.stretch, setPreserveEmptyPane() {},
        getHeight: () => 120, getHTMLElement: () => node, paneIndex: () => chart.paneList.indexOf(pane),
        moveTo(index) { chart.paneList.splice(chart.paneList.indexOf(pane), 1); chart.paneList.splice(index, 0, pane); },
        getSeries: () => chart.series.filter(item => item.pane === pane)};
      return pane;
    };
    chart.paneList.push(makePane());
    const element = win.document.createElement('div');
    Object.assign(chart, {
      panes: () => [...chart.paneList],
      addPane() { const pane = makePane(); chart.paneList.push(pane); return pane; },
      removePane(index) {
        const pane = chart.paneList[index];
        chart.series.filter(item => item.pane === pane).forEach(item => chart.removeSeries(item));
        chart.paneList.splice(index, 1);
      },
      swapPanes(first, second) { [chart.paneList[first], chart.paneList[second]] = [chart.paneList[second], chart.paneList[first]]; },
      addSeries(definition, options = {}, index = 0) {
        while (chart.paneList.length <= index) chart.paneList.push(makePane());
        const series = makeSeries(chart, definition, options, chart.paneList[index]);
        chart.series.push(series);
        return series;
      },
      addCustomSeries: (view, options = {}, index = 0) => chart.addSeries('Custom', options, index),
      removeSeries(series) { chart.series = chart.series.filter(item => item !== series); },
      subscribeCrosshairMove() {}, unsubscribeCrosshairMove() {},
      subscribeClick(handler) { chart.clicks.push(handler); }, unsubscribeClick() {},
      subscribeDblClick() {}, unsubscribeDblClick() {},
      chartElement: () => element,
      applyOptions(next) { Object.assign(chart.settings, next); },
      options: () => chart.settings,
      priceScale: () => ({applyOptions() {}, options: () => ({mode: 0}), width: () => 60}),
      timeScale: () => ({height: () => 26, width: () => 800, getVisibleLogicalRange: () => ({from: 0, to: 59}), setVisibleLogicalRange() {},
        subscribeVisibleLogicalRangeChange() {}, unsubscribeVisibleLogicalRangeChange() {}, logicalToCoordinate: logical => logical * 10,
        coordinateToLogical: x => x / 10, timeToCoordinate: () => 100, coordinateToTime: () => null, getVisibleRange: () => null,
        fitContent() {}, scrollToRealTime() {}, applyOptions() {}, options: () => ({})}),
      takeScreenshot: () => win.document.createElement('canvas'),
      resize() {},
      remove() {}
    });
    charts.push(chart);
    return chart;
  }

  return {
    createChart,
    createSeriesMarkers(series, markers = []) {
      const plugin = {list: [...markers], setMarkers(next) { plugin.list = [...next]; }, markers: () => plugin.list,
        detach() { series.plugins = series.plugins.filter(item => item !== plugin); }};
      series.plugins.push(plugin);
      return plugin;
    },
    LineSeries: 'Line', HistogramSeries: 'Histogram', AreaSeries: 'Area', CandlestickSeries: 'Candlestick', BarSeries: 'Bar',
    BaselineSeries: 'Baseline', LineType: {Simple: 0, WithSteps: 1, Curved: 2}, LineStyle: {Solid: 0, Dotted: 1, Dashed: 2},
    PriceScaleMode: {Normal: 0, Logarithmic: 1, Percentage: 2, IndexedTo100: 3}, CrosshairMode: {Normal: 0, Magnet: 1},
    ColorType: {Solid: 'solid'}, customSeriesDefaultOptions: {}
  };
}

// ---- the stock page around the chart: what stock-workspace.js does for candle replay

async function createPage() {
  const markup = replayMarkup();
  const dom = new JSDOM(`<!doctype html><html lang="en" data-theme="dark"><body><main class="stock-page">
    <div id="priceChartPanel" class="chart-wrapper">
      <div class="chart-toolbar">${markup.button}<button id="candlestickOverlayToggle" type="button">Candlesticks</button></div>
      <div id="stage"><div id="container"></div><div id="priceOnly"></div><div id="priceOnlyLegend"></div></div>
      <div id="toolbarHost"></div>
      <div class="chart-footer-bar">${markup.bar}</div>
    </div></main>${markup.dialog}</body></html>`, {pretendToBeVisual: true, runScripts: 'outside-only', url: 'http://localhost/stock/RPLA'});
  const win = dom.window;
  const doc = win.document;
  const clock = new FakeClock();
  win.setTimeout = (fn, ms, ...args) => clock.setTimeout(fn, ms, ...args);
  win.clearTimeout = id => clock.clearTimeout(id);
  win.requestAnimationFrame = fn => clock.setTimeout(() => fn(clock.now), 16);
  win.cancelAnimationFrame = id => clock.clearTimeout(id);
  win.Date.now = () => clock.now;
  win.matchMedia = () => ({matches: false, addEventListener() {}, removeEventListener() {}});
  win.StockWatchI18n = StockWatchI18n;
  const charts = [];
  win.LightweightCharts = fakeLibrary(win, charts);

  const env = {win, doc, clock, charts, requests: [], log: [], violations: [], checks: 0, seed: 0, random: Math.random};
  const truth = recordedHistory();
  let answer = null;
  win.fetch = (url, options = {}) => {
    const method = options.method || 'GET';
    const body = options.body ? JSON.parse(options.body) : null;
    env.requests.push({url, method, body});
    const what = `${url} ${body?.asOf || ''} ${body?.until || ''}`;
    env.log.push(`${clock.now} send ${what}`);
    env.checkRequest?.(url, body);
    const {status, body: reply} = answer(url, method, body);
    const roll = env.random();
    const delay = roll < 0.5 ? env.random() * 120 : roll < 0.9 ? 120 + env.random() * 600 : 700 + env.random() * 2500;
    const text = JSON.stringify(reply);
    return new win.Promise(resolve => clock.setTimeout(() => {
      env.log.push(`${clock.now} answer ${status} ${what}`);
      resolve({ok: status < 400, status, json: async () => JSON.parse(text)});
    }, delay));
  };
  SCRIPTS.forEach(name => win.eval(fs.readFileSync(`src/main/resources/static/js/${name}`, 'utf8')));
  const Replay = win.StockWatchReplay;
  answer = fakeServer(truth, Replay, () => env.random());

  const tick = () => new Promise(resolve => setImmediate(resolve));
  env.settle = tick;
  /** Runs every timer due within `ms` of virtual time, letting promises settle in between. */
  env.advance = async ms => {
    const end = clock.now + Math.max(0, ms);
    await env.settle();
    for (;;) {
      const timer = clock.next();
      if (!timer || timer.at > end) break;
      clock.timers.delete(timer.id);
      clock.now = Math.max(clock.now, timer.at);
      try {
        timer.fn();
      } catch (error) {
        env.violations.push(`a timer threw: ${error.stack}`);
      }
      await env.settle();
    }
    clock.now = end;
    await env.settle();
  };
  env.until = async promise => {
    let done = false;
    promise.then(() => { done = true; }, () => { done = true; });
    for (let guard = 0; !done && guard < 10000; guard++) await env.advance(50);
    return promise;
  };

  const state = {interval: '1d', replayAsOf: null, loadError: null, aside: false};
  const store = new win.StockWatchCandleStore();
  const part = id => doc.getElementById(id);
  const view = new win.StockWatchChartInstance({symbol: 'RPLA', interval: () => state.interval, store,
    parts: {stage: part('stage'), container: part('container'), priceOnlyContainer: part('priceOnly'), priceOnlyLegend: part('priceOnlyLegend'),
      body: part('stage'), toolbarHost: part('toolbarHost')}, hooks: {}});
  view.mount();
  const manager = view.createIndicatorManager();
  await env.until(manager.ready);

  // loadChartData: one page of candles (as of the replay's day), the series, the indicators and the split markers.
  let loadSequence = 0;
  async function loadSplits() {
    const interval = state.interval;
    const asOf = state.replayAsOf ? `&asOf=${state.replayAsOf}` : '';
    const response = await win.fetch(`/api/stocks/RPLA/splits?interval=${interval}${asOf}`);
    if (!response.ok || interval !== state.interval) return;
    view.setSplitData(await response.json());
  }
  async function loadChart() {
    const sequence = ++loadSequence;
    const interval = state.interval;
    state.loadError = null;
    store.reset();
    store.fetching = true;
    const asOf = state.replayAsOf ? `&asOf=${state.replayAsOf}` : '';
    const response = await win.fetch(`/api/stocks/RPLA/candles?interval=${interval}&limit=50${asOf}`);
    const body = await response.json();
    if (!response.ok) {
      state.loadError = body.error || null;
      return false;
    }
    if (sequence !== loadSequence || interval !== state.interval || !body.candles.length) return false;
    store.replace(body.candles);
    view.setPriceSeriesData();
    manager.refreshVolume();
    manager.dataChanged();
    view.applySplitMarkers();
    store.fetching = false;
    void loadSplits();
    return true;
  }
  const page = {
    symbol: 'RPLA', chartView: view, store, headers: () => ({'Content-Type': 'application/json'}), interval: () => state.interval,
    alerts: null,
    load: async day => {
      state.replayAsOf = day;
      if (!await loadChart()) throw new Error(state.loadError || 'The chart could not load.');
    },
    live: async () => {
      state.replayAsOf = null;
      await loadChart();
    },
    dayChanged: day => { state.replayAsOf = day; },
    reloadSplits: () => loadSplits(),
    setAside: active => { state.aside = active; },
    status: message => { state.status = message; },
    disable: '#candlestickOverlayToggle'
  };
  const replay = win.StockWatchStockReplay.create(page, {documentRef: doc, fetchImpl: win.fetch, now: () => NOW});
  await env.until(loadChart());
  await env.advance(3000);

  async function changeInterval(interval) {
    if (state.interval === interval) return;
    state.interval = interval;
    manager.setInterval(interval);
    if (replay.replaying()) {
      await replay.intervalChanged(interval);
      return;
    }
    await loadChart();
  }

  Object.assign(env, {truth, Replay, state, store, view, manager, replay, page, changeInterval, chart: charts[0]});
  env.checkRequest = (url, body) => checkRequest(env, url, body);
  return env;
}

// ---- the checks

function checkRequest(env, url, body) {
  const controller = env.replay?.controller();
  const replaying = controller && !['off', 'selecting'].includes(controller.state);
  const asOf = new URL(url, 'http://localhost').searchParams.get('asOf') || body?.asOf || null;
  if (url.startsWith('/api/stocks/')) {
    if (replaying && !asOf) env.violations.push(`${url} went out without asOf while replaying on ${controller.day}`);
    else if (replaying && asOf > controller.day) env.violations.push(`${url} asked as of ${asOf} while the chart stands on ${controller.day}`);
    else if (!replaying && asOf) env.violations.push(`${url} asked as of ${asOf} on the live chart`);
  }
  if (url === '/api/replay/reveal' && body.until > LATEST) env.violations.push(`a reveal asked until ${body.until}, after ${LATEST}`);
  if (url === '/api/replay/indicators' && (!replaying || body.asOf > controller.day)) {
    env.violations.push(`a recalculation as of ${body.asOf} went out while the chart stands on ${controller?.day ?? 'the live day'}`);
  }
}

function check(env, label) {
  const {replay, store, view, manager, state, Replay, truth, chart, doc} = env;
  const where = `${label} (REPLAY_SEED=${env.seed})`;
  assert.deepEqual(plain(env.violations), [], where);
  const controller = replay.controller();
  if (!controller || ['off', 'selecting', 'loading'].includes(controller.state)) return;
  if (controller.state === 'error' && controller.error === 'load') return;
  const day = controller.day;
  const interval = state.interval;
  const cut = Replay.cutoff(interval, day);
  // REPLAY_TRACE=1 adds what happened just before: the actions, requests and answers, and the day each view stands on.
  const trace = process.env.REPLAY_TRACE ? `\n${env.log.slice(-60).join('\n')}\nviews as of ${JSON.stringify(plain([...manager.viewAsOf]))}` : '';
  const at = `${where}: ${interval} on ${day}, ${controller.state}${trace}`;
  assert.equal(manager.replayDay, day, `${at}: the indicators stand on the chart's day`);
  assert.equal(view.replayDay, day, `${at}: the chart knows its day`);
  assert.equal(state.replayAsOf, day, `${at}: the page asks as of the chart's day`);

  // Every bar up to the day, and none after it.
  const bars = store.bars();
  assert.ok(bars.length, `${at}: the chart has bars`);
  const expected = truth[interval].bars.filter(bar => bar.timestamp >= bars[0].timestamp && bar.timestamp < cut).map(bar => iso(bar.timestamp));
  assert.deepEqual(plain(bars.map(bar => bar.time)), expected, `${at}: the stored bars`);
  assert.deepEqual(plain(view.chartBars().map(bar => bar.time)), plain(bars.map(bar => bar.timestamp)), `${at}: the bars drawings see`);

  // Nothing drawn reaches past the day: no point of any series, no marker.
  chart.series.forEach(series => {
    series.rows.forEach(row => assert.ok(timeKey(row.time) < cut, `${at}: a ${series.definition} series draws ${row.time}`));
    series.plugins.forEach(plugin => plugin.list.forEach(marker => assert.ok(timeKey(marker.time) < cut,
      `${at}: a marker on ${marker.time}`)));
  });

  // The price and volume series hold exactly the stored bars (a step back popped what its step drew).
  const pricePoints = env.win.StockWatchChartTypes.data(view.seriesType, bars, {up: '#0f0', down: '#f00', line: '#00f', neutral: '#888'});
  const fields = row => ['time', 'open', 'high', 'low', 'close', 'value'].filter(key => key in row).map(key => row[key]);
  assert.deepEqual(plain(view.priceSeries.rows.map(fields)), plain(pricePoints.map(fields)), `${at}: the price series (${view.seriesType})`);
  if (manager.volumeSeries) {
    assert.deepEqual(plain(manager.volumeSeries.rows.map(row => [row.time, row.value])), plain(store.volume().map(item => [item.time, item.value])),
      `${at}: the volume series`);
  }

  manager.indicators.forEach(config => {
    const indicatorView = manager.views.get(config.id);
    if (!indicatorView || indicatorView.error) return;
    // A causal indicator standing on the day has every value up to it, and none after.
    if (indicatorView.causal && manager.viewAsOf.get(config.id) === day) {
      (indicatorView.series || []).forEach(series => {
        const times = series.points.map(point => point.timestamp);
        if (!times.length) return;
        const values = truthPoints(truth, interval, config, series.key);
        const wanted = [...values.keys()].filter(timestamp => timestamp >= times[0] && timestamp < cut).sort((a, b) => a - b);
        assert.deepEqual(plain(times), wanted, `${at}: ${config.id}.${series.key} values`);
        series.points.forEach(point => assert.equal(point.value, values.get(point.timestamp), `${at}: ${config.id} on ${iso(point.timestamp)}`));
      });
    }
    // What is drawn is the view (lines on the price scale also carry whitespace for candles without a value).
    const visuals = manager.visuals.get(config.id);
    if (!visuals) return;
    (indicatorView.series || []).forEach(series => {
      const drawn = visuals.outputs.get(series.key);
      if (!drawn) return;
      assert.deepEqual(plain(drawn.rows.filter(row => Number.isFinite(row.value)).map(row => row.time)), plain(series.points.map(point => iso(point.timestamp))), `${at}: ${config.id}.${series.key} drawn`);
    });
  });

  // The legends and the data window show what the chart holds: filling them in again changes nothing. Building the
  // legends again (their rows and notes) is slower, so that part runs on every fourth check.
  const legends = manager.legendHost.textContent;
  const dataWindow = manager.dataWindow?.textContent ?? null;
  if (++env.checks % 4 === 0) manager.renderLegends();
  manager.updateLegendValues();
  assert.equal(manager.legendHost.textContent, legends, `${at}: the legends were stale`);
  assert.equal(manager.dataWindow?.textContent ?? null, dataWindow, `${at}: the data window was stale`);

  if (['paused', 'playing', 'ended'].includes(controller.state)) {
    const close = env.win.StockWatchChartInstance.formatPlainPrice(bars[bars.length - 1].close);
    assert.ok(doc.getElementById('candleReplayDay').textContent.includes(close), `${at}: the day line shows the close ${close}`);
  }
}

function checkLive(env, label) {
  const {replay, manager, view, doc, state, store, truth} = env;
  const where = `${label} (REPLAY_SEED=${env.seed})`;
  assert.deepEqual(plain(env.violations), [], where);
  assert.equal(replay.controller(), null, `${where}: replay ended`);
  assert.equal(manager.replayDay, null, `${where}: the indicators are live`);
  assert.equal(view.replayDay, null, `${where}: the chart is live`);
  assert.equal(doc.getElementById('candleReplayBar').hidden, true, `${where}: the replay bar is hidden`);
  assert.equal(doc.getElementById('candlestickOverlayToggle').disabled, false, `${where}: set-aside controls are back`);
  assert.equal(state.aside, false, `${where}: the side panels are back`);
  const bars = truth[state.interval].bars;
  assert.equal(store.last()?.timestamp, bars[bars.length - 1].timestamp, `${where}: the live chart shows the newest bar`);
}

// ---- the sequences

function randomDay(random, interval) {
  const [from, to] = interval === '1wk' && random() < 0.3 ? ['2023-08-01', '2024-01-05'] : ['2024-01-22', LATEST];
  const start = Date.parse(`${from}T00:00:00Z`);
  const days = Math.round((Date.parse(`${to}T00:00:00Z`) - start) / 86400000);
  return iso(start / 1000 + Math.floor(random() * (days + 1)) * 86400);
}

async function runSequence(env, seed) {
  const random = mulberry32(seed);
  env.seed = seed;
  env.random = random;
  env.win.Math.random = random;
  const {win, doc, replay, manager, view, state} = env;
  const pick = list => list[Math.floor(random() * list.length)];
  const node = id => doc.getElementById(id);
  const key = name => doc.body.dispatchEvent(new win.KeyboardEvent('keydown', {key: name, shiftKey: true, bubbles: true, cancelable: true}));
  const submit = form => form.dispatchEvent(new win.Event('submit', {bubbles: true, cancelable: true}));
  const added = () => manager.indicators.filter(config => !LAYOUT.indicators.some(item => item.id === config.id));

  // On the live chart: an interval and a chart type, then the start.
  if (random() < 0.4) {
    await env.until(env.changeInterval(pick(['1d', '1wk'])));
    await env.advance(1500);
  }
  view.setChartType(pick(['candles', 'candles', 'heikinAshi', 'line', 'baseline']));
  manager.toggleDataWindow(random() < 0.5);
  node('candleReplayButton').click();
  if (random() < 0.25) {
    const bars = env.store.bars();
    const bar = bars[Math.floor(random() * bars.length)];
    env.chart.clicks.forEach(handler => handler({time: bar.time}));
  } else {
    node('candleReplayDate').value = randomDay(random, state.interval);
    submit(node('candleReplayPicker'));
  }
  await env.advance(random() * 800);
  check(env, 'start');

  const actions = 12 + Math.floor(random() * 24);
  for (let index = 0; index < actions; index++) {
    const roll = random();
    let label;
    if (roll < 0.3) {
      label = 'next';
      key('ArrowRight');
    } else if (roll < 0.47) {
      label = 'previous';
      key('ArrowLeft');
    } else if (roll < 0.55) {
      label = 'play or pause';
      key('ArrowDown');
      await env.advance(200 + random() * 3500);
    } else if (roll < 0.66) {
      label = 'wait';
      await env.advance(random() * 2500);
    } else if (roll < 0.7) {
      label = 'speed';
      node('candleReplaySpeed').value = pick(['1', '2', '5', '10']);
      node('candleReplaySpeed').dispatchEvent(new win.Event('change', {bubbles: true}));
    } else if (roll < 0.78) {
      label = 'jump';
      node('candleReplayJumpDate').value = random() < 0.03 ? '2019-01-02' : randomDay(random, state.interval);
      submit(node('candleReplayJumpForm'));
    } else if (roll < 0.82) {
      label = 'interval';
      void env.changeInterval(state.interval === '1d' ? '1wk' : '1d');
    } else if (roll < 0.86) {
      label = 'add an indicator';
      if (added().length < 3) manager.add(pick(['SMA', 'WILLIAMS_FRACTALS']), {inputs: {period: 3}});
    } else if (roll < 0.89) {
      label = 'remove an indicator';
      const extra = added();
      if (extra.length) manager.remove(pick(extra).id);
    } else if (roll < 0.93) {
      label = 'retry';
      node('candleReplayRetry').click();
    } else {
      label = 'five steps';
      for (let step = 0; step < 5; step++) key('ArrowRight');
    }
    env.log.push(`${env.clock.now} ${label} → ${env.replay.controller()?.state} ${env.replay.controller()?.day}`);
    await env.advance(random() * 400);
    check(env, `action ${index + 1}: ${label}`);
  }

  node(random() < 0.5 ? 'candleReplayExit' : 'candleReplayLive').click();
  await env.advance(4000);
  added().forEach(config => manager.remove(config.id));
  await env.advance(2000);
  checkLive(env, 'back to live');
}

test(`candle replay never shows a bar, value or marker after its day (${SEQUENCES} random sequences)`, {timeout: 600000}, async () => {
  const env = await createPage();
  for (let seed = FIRST_SEED; seed < FIRST_SEED + SEQUENCES; seed++) await runSequence(env, seed);
});
