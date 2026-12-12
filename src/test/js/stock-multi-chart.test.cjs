// The stock page's multi-chart wiring (stock-multi-chart.js) with stand-in charts: what it reads and saves, which chart
// is active, the indicator limits, replay and chart 2's stock.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const {JSDOM} = require('jsdom');
const {StockWatchI18n} = require('./i18n-stub.cjs');

const DAY = 86400;
const HTML = `<!doctype html><html><body>
<details id="chartLayoutMenu"><summary></summary><div>
  <button data-chart-layout="1"></button><button data-chart-layout="2h"></button><button data-chart-layout="2v"></button>
  <div data-chart-links hidden><button data-chart-link="symbol" aria-pressed="true"></button>
    <button data-chart-link="interval" aria-pressed="false"></button><button data-chart-link="crosshair" aria-pressed="true"></button>
    <button data-chart-link="time" aria-pressed="true"></button></div>
</div></details>
<dialog id="chartSlotSymbolDialog"><form id="chartSlotSymbolForm"><p id="chartSlotSymbolHelp"></p>
  <input id="chartSlotSymbolInput"><div id="chartSlotSymbolResults"></div><p id="chartSlotSymbolError"></p></form></dialog>
<div id="priceChartPanel"><div class="chart-workbench-body"><div id="drawingToolbarHost"></div><div id="priceChartStage"></div></div></div>
</body></html>`;

const settle = (ms = 30) => new Promise(resolve => setTimeout(resolve, ms));
const plain = value => JSON.parse(JSON.stringify(value));

function candles(count, step = DAY, start = 1_700_000_000) {
    return Array.from({length: count}, (_, index) => {
        const timestamp = start + index * step;
        return {timestamp, time: new Date(timestamp * 1000).toISOString().slice(0, 10), open: 1, high: 2 + index % 3, low: 0.5, close: 1.5 + index, volume: 10,
            openPrice: 1, highPrice: 2 + index % 3, lowPrice: 0.5, closePrice: 1.5 + index};
    });
}

// A stand-in LWC chart that records what the links do to it.
function fakeLwc() {
    const listeners = {crosshair: [], range: []};
    const timeScale = {
        range: null,
        subscribeVisibleLogicalRangeChange(callback) { listeners.range.push(callback); },
        setVisibleLogicalRange(range) { this.range = range; },
        getVisibleLogicalRange() { return this.range; }
    };
    return {
        listeners, crosshair: null, options: [],
        timeScale: () => timeScale,
        subscribeCrosshairMove(callback) { listeners.crosshair.push(callback); },
        setCrosshairPosition(price, time) { this.crosshair = {price, time}; },
        clearCrosshairPosition() { this.crosshair = null; },
        applyOptions(options) { this.options.push(options); },
        remove() {}
    };
}

function fakeManager(indicators = []) {
    return {
        indicators, limit: Infinity, note: '',
        drawnIndicators() { return this.indicators; },
        setRenderLimit(limit, note) { this.limit = limit; this.note = note; },
        snapshot() { return {indicators: this.indicators}; },
        refreshVolume() {}, dataChanged() {}, destroy() { this.destroyed = true; }
    };
}

function setup({layout, slotIndicators = [], mainIndicators = []}) {
    const dom = new JSDOM(HTML, {pretendToBeVisual: true, runScripts: 'outside-only', url: 'http://localhost/stock/AAPL'});
    const window = dom.window;
    Object.defineProperty(window, 'innerWidth', {value: 1440, configurable: true});
    const dialog = window.document.getElementById('chartSlotSymbolDialog');
    dialog.showModal = () => dialog.setAttribute('open', '');
    dialog.close = () => dialog.removeAttribute('open');
    const requests = [];
    window.fetch = async (url, options = {}) => {
        const method = options.method || 'GET';
        requests.push({url, method, body: options.body ? JSON.parse(options.body) : null});
        if (url.startsWith('/api/chart-state/layouts?scopes=')) {
            return {ok: true, status: 200, json: async () => ({layouts: [{scope: 'stock.multi', payload: layout},
                {scope: 'stock.slot2', payload: {indicators: slotIndicators}}]})};
        }
        if (url.includes('/candles?')) {
            const weekly = url.includes('interval=1wk');
            let list = weekly ? candles(20, 7 * DAY, WEEK_START) : candles(40);
            // As the server does in candle replay: only the bars complete by the end of the day.
            const asOf = /asOf=(\d{4}-\d{2}-\d{2})/.exec(url)?.[1];
            if (asOf) {
                const end = Date.parse(`${asOf}T00:00:00Z`) / 1000 + DAY;
                list = list.filter(bar => bar.timestamp + (weekly ? 7 * DAY : DAY) <= end);
            }
            return {ok: true, status: 200, json: async () => ({candles: list, hasMore: false})};
        }
        return {ok: true, status: 200, json: async () => ({})};
    };
    const built = [];
    window.StockWatchI18n = StockWatchI18n;
    window.StockWatchCandleStore = class {
        constructor() { this.items = []; }
        replace(items) { this.items = [...items]; }
        prepend(items) { this.items = [...items, ...this.items]; return items.length; }
        bars() { return this.items; }
    };
    window.StockWatchChartInstance = class {
        static chartType(type) { return type; }
        constructor(options) {
            this.options = options;
            this.symbol = options.symbol;
            this.store = options.store;
            this.priceOnlyActive = () => false;
            this.chartType = 'candles';
            built.push(this);
        }
        get interval() { return this.options.interval(); }
        mount() {
            this.chart = fakeLwc();
            this.priceSeries = {coordinateToPrice: y => 100 - y};
        }
        showValuesAt(time) { this.valuesAt = time; }
        clearValues() { this.valuesAt = null; }
        createDrawingManager() { this.drawingManager = {persist() {}, destroy() {}}; }
        createIndicatorManager() {
            const manager = fakeManager();
            this.indicatorManager = manager;
            // As the real manager does: its layout arrives later, then it says its indicators changed.
            void this.options.indicatorFetchers.layout().then(saved => {
                manager.indicators = saved?.indicators || [];
                manager.onIndicatorsChanged?.();
                this.options.hooks.layoutLoaded?.(saved || {});
            });
        }
        setPriceSeriesData() {}
        setChartType(type) { this.chartType = type; }
        applyTheme() {}
        priceOnlyActive() { return false; }
    };
    window.eval(fs.readFileSync('src/main/resources/static/js/chart-layout.js', 'utf8'));
    window.eval(fs.readFileSync('src/main/resources/static/js/chart-sync.js', 'utf8'));
    window.eval(fs.readFileSync('src/main/resources/static/js/stock-multi-chart.js', 'utf8'));
    const mainStore = new window.StockWatchCandleStore();
    mainStore.replace(candles(40));
    const chartView = {indicatorManager: fakeManager(mainIndicators), drawingManager: {persist() {}}, chartType: 'candles', symbol: 'AAPL',
        interval: '1d', store: mainStore, chart: fakeLwc(), priceSeries: {coordinateToPrice: y => 100 - y},
        priceOnlyActive: () => false, showValuesAt(time) { this.valuesAt = time; }, clearValues() { this.valuesAt = null; }};
    let pageInterval = '1d';
    const calls = {pageInterval: [], active: []};
    const multi = window.StockWatchStockMultiChart.create({
        symbol: 'AAPL', chartView, panel: window.document.getElementById('priceChartPanel'),
        interval: () => pageInterval,
        headers: () => ({'Content-Type': 'application/json'}),
        status() {},
        changePageInterval: interval => { calls.pageInterval.push(interval); pageInterval = interval; multi.pageIntervalChanged(interval); },
        activeChanged: chart => calls.active.push(chart)
    });
    return {window, requests, built, chartView, multi, calls, document: window.document};
}

// Mondays at 00:00 UTC, as weekly bars are.
const WEEK_START = 1_699_833_600;

const TWO_UP = {kind: '2h', links: {symbol: true, interval: false, crosshair: true, time: true},
    slots: [{symbolMode: 'page', interval: '1d'}, {symbolMode: 'page', interval: '1wk'}]};

test('one request reads the layout and chart 2\'s indicators; chart 2 loads its candles with a background refresh', async () => {
    const {requests, document, built} = setup({layout: TWO_UP});
    await settle();
    assert.equal(requests[0].url, '/api/chart-state/layouts?scopes=stock,stock.multi,stock.slot2,stock.slot3');
    const candleRequest = requests.find(request => request.url.includes('/candles?'));
    assert.match(candleRequest.url, /^\/api\/stocks\/AAPL\/candles\?interval=1wk&limit=\d+&refresh=background$/);
    assert.equal(document.querySelector('.chart-workbench-body').dataset.chartGrid, '2h');
    assert.deepEqual([...document.querySelectorAll('.chart-layout-slot')].map(slot => slot.getAttribute('aria-label')), ['Chart 2: AAPL, weekly']);
    assert.equal(built.length, 1);
    assert.equal(built[0].options.scope, 'stock.slot2');
    // The link toggles show while two charts are on screen.
    assert.equal(document.querySelector('[data-chart-links]').hidden, false);
});

test('the active chart takes the toolbar and the drawing rail; a chart that is not active draws at most 12 indicators', async () => {
    const twenty = Array.from({length: 20}, (_, index) => ({id: `ema-${index}`, type: 'EMA'}));
    const five = Array.from({length: 5}, (_, index) => ({id: `rsi-${index}`, type: 'RSI'}));
    const {multi, chartView, built, calls, document} = setup({layout: TWO_UP, mainIndicators: twenty, slotIndicators: five});
    await settle();
    const second = built[0];
    assert.equal(chartView.indicatorManager.limit, 20);
    assert.equal(second.indicatorManager.limit, 5);

    multi.activate(1);
    await settle();
    assert.equal(multi.activeChart(), second);
    assert.equal(calls.active.at(-1), second);
    assert.equal(document.querySelector('.chart-layout-slot').getAttribute('aria-current'), 'true');
    assert.equal(document.getElementById('drawingToolbarHost').hidden, true);
    assert.equal(chartView.indicatorManager.limit, 12);
    assert.equal(chartView.indicatorManager.note, '+8 hidden while this chart isn\'t active');
    assert.equal(second.indicatorManager.limit, 5);

    // Adding is refused once the charts shown together would pass 40.
    assert.equal(chartView.indicatorManager.canAdd(15), true);
    assert.equal(chartView.indicatorManager.canAdd(16), false);
});

test('in candle replay chart 2 follows chart 1\'s day: complete weeks as of it, then the unfinished week from the daily bars', async () => {
    const {window, multi, requests, calls, built, chartView, document} = setup({layout: TWO_UP});
    await settle();
    multi.activate(1);
    const saves = () => requests.filter(request => request.method === 'PUT').length;
    const before = saves();

    multi.setReplaying(true);
    assert.equal(calls.active.at(-1), chartView, 'replay runs on chart 1');
    multi.activate(1);
    assert.equal(multi.activeIndex(), 0, 'and stays there');
    assert.equal(document.querySelectorAll('.chart-layout-slot').length, 1, 'the layout stays');
    assert.equal(document.getElementById('chartLayoutMenu').hidden, true);

    const daily = candles(40);
    const day = daily[20].time;
    const end = Date.parse(`${day}T00:00:00Z`) / 1000 + DAY;
    multi.replayLoad(day);
    await settle();
    const second = built.at(-1);
    assert.ok(requests.some(request => request.url.includes('interval=1wk') && request.url.includes(`asOf=${day}`)));
    const bars = () => second.store.bars();
    assert.ok(bars().every(bar => bar.timestamp < end), 'nothing after the replay day');
    const monday = window.StockWatchChartSync.periodStart(end - DAY, '1wk');
    const partial = bars().at(-1);
    assert.equal(partial.timestamp, monday, 'the unfinished week');
    assert.equal(partial.closePrice, daily[20].close, 'closes on the replay day');
    assert.equal(partial.highPrice, Math.max(...daily.filter(bar => bar.timestamp >= monday && bar.timestamp < end).map(bar => bar.high)));
    assert.equal(bars().filter(bar => bar.timestamp === monday).length, 1);

    // A step forward moves the unfinished week on.
    multi.replayDayChanged(daily[21].time);
    await new Promise(resolve => window.requestAnimationFrame(() => resolve()));
    assert.equal(bars().at(-1).closePrice, daily[21].close);
    assert.ok(bars().every(bar => bar.timestamp < Date.parse(`${daily[21].time}T00:00:00Z`) / 1000 + DAY));
    await settle(1100);
    assert.equal(saves(), before, 'nothing saved during replay');

    multi.setReplaying(false);
    await settle();
    assert.ok(requests.filter(request => request.url.includes('interval=1wk')).at(-1).url.endsWith('refresh=background'), 'live again');
    assert.equal(document.getElementById('chartLayoutMenu').hidden, false);
});

test('chart 2 gets its own stock while the symbol link is off, and the page\'s again when it is turned on', async () => {
    const unlinked = {...TWO_UP, links: {...TWO_UP.links, symbol: false}};
    const {requests, document} = setup({layout: unlinked});
    await settle();
    document.querySelector('.chart-layout-slot-symbol').click();
    assert.equal(document.getElementById('chartSlotSymbolDialog').hasAttribute('open'), true);
    assert.equal(document.getElementById('chartSlotSymbolHelp').textContent, 'Only this chart changes. The rest of the page stays on AAPL.');
    document.getElementById('chartSlotSymbolInput').value = 'msft';
    document.getElementById('chartSlotSymbolForm').dispatchEvent(new document.defaultView.Event('submit', {cancelable: true}));
    await settle();
    assert.ok(requests.some(request => request.url.startsWith('/api/stocks/MSFT/candles?interval=1wk')));
    assert.equal(document.querySelector('.chart-layout-slot').getAttribute('aria-label'), 'Chart 2: MSFT, weekly');
    await settle(1000);
    const saved = requests.filter(request => request.method === 'PUT' && request.url === '/api/chart-state/layouts/stock.multi').at(-1);
    assert.deepEqual(plain(saved.body.slots[1]), {symbolMode: 'fixed', symbol: 'MSFT', interval: '1wk'});

    document.querySelector('[data-chart-link="symbol"]').click();
    await settle();
    assert.equal(document.querySelector('.chart-layout-slot').getAttribute('aria-label'), 'Chart 2: AAPL, weekly');
    assert.equal(document.querySelector('[data-chart-link="symbol"]').getAttribute('aria-pressed'), 'true');
});

test('the crosshair and the dates follow the chart being moved, on each chart\'s own interval', async () => {
    const {window, built, chartView, document} = setup({layout: TWO_UP});
    await settle();
    const second = built[0];
    const frame = () => new Promise(resolve => window.requestAnimationFrame(() => resolve()));
    // Hovering chart 1 on the day of its 10th candle puts chart 2's crosshair on the week that contains it.
    const day = candles(40)[9];
    chartView.chart.listeners.crosshair.forEach(callback => callback({time: day.time, point: {x: 10, y: 40}}));
    await frame();
    const weeks = candles(20, 7 * DAY, WEEK_START);
    const week = weeks.filter(bar => bar.timestamp <= day.timestamp).at(-1);
    assert.deepEqual(plain(second.chart.crosshair), {price: 60, time: week.time});
    assert.equal(second.valuesAt, week.time);
    // Leaving chart 1 clears it.
    chartView.chart.listeners.crosshair.forEach(callback => callback({time: undefined, point: undefined}));
    await frame();
    assert.equal(second.chart.crosshair, null);
    assert.equal(second.valuesAt, null);

    // Scrolling chart 1 moves chart 2's right edge to the same week, keeping its own number of bars.
    second.chart.timeScale().setVisibleLogicalRange({from: 5, to: 15});
    chartView.chart.timeScale().setVisibleLogicalRange({from: 10, to: 19});
    document.getElementById('priceChartStage').dispatchEvent(new window.Event('pointerdown'));
    chartView.chart.listeners.range.forEach(callback => callback());
    await frame();
    const rightWeek = weeks.filter(bar => bar.timestamp <= candles(40)[19].timestamp).length - 1;
    assert.deepEqual(plain(second.chart.timeScale().getVisibleLogicalRange()), {from: rightWeek - 10, to: rightWeek});

    // With the time link off nothing follows.
    document.querySelector('[data-chart-link="time"]').click();
    second.chart.timeScale().setVisibleLogicalRange({from: 0, to: 4});
    chartView.chart.listeners.range.forEach(callback => callback());
    await frame();
    assert.deepEqual(plain(second.chart.timeScale().getVisibleLogicalRange()), {from: 0, to: 4});
});
