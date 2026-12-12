// The stock page's multi-chart wiring (stock-multi-chart.js) with stand-in charts: what it reads and saves, which chart
// is active, the indicator limits and chart 2's stock.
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

function setup({layout, slotIndicators = [], mainIndicators = [], width = 1440, otherLayouts = []}) {
    const dom = new JSDOM(HTML, {pretendToBeVisual: true, runScripts: 'outside-only', url: 'http://localhost/stock/AAPL'});
    const window = dom.window;
    Object.defineProperty(window, 'innerWidth', {value: width, configurable: true});
    const dialog = window.document.getElementById('chartSlotSymbolDialog');
    dialog.showModal = () => dialog.setAttribute('open', '');
    dialog.close = () => dialog.removeAttribute('open');
    const requests = [];
    window.fetch = async (url, options = {}) => {
        const method = options.method || 'GET';
        requests.push({url, method, body: options.body ? JSON.parse(options.body) : null});
        if (url.startsWith('/api/chart-state/layouts?scopes=')) {
            return {ok: true, status: 200, json: async () => ({layouts: [{scope: 'stock.multi', payload: layout},
                {scope: 'stock.slot2', payload: {indicators: slotIndicators}}, ...otherLayouts]})};
        }
        if (url.includes('/candles?')) {
            const list = url.includes('interval=1wk') ? candles(20, 7 * DAY, WEEK_START) : candles(40);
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
    const calls = {pageInterval: [], active: [], shown: []};
    const multi = window.StockWatchStockMultiChart.create({
        symbol: 'AAPL', chartView, panel: window.document.getElementById('priceChartPanel'),
        interval: () => pageInterval,
        headers: () => ({'Content-Type': 'application/json'}),
        status() {},
        changePageInterval: interval => { calls.pageInterval.push(interval); pageInterval = interval; multi.pageIntervalChanged(interval); },
        activeChanged: chart => calls.active.push(chart),
        intervalShown: interval => calls.shown.push(interval)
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
    assert.equal(requests[0].url, '/api/chart-state/layouts?scopes=stock,stock.multi,stock.slot2,stock.slot3,stock.slot4');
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

test('chart 2 gets its own stock while the symbol link is off, and the page\'s again when it is turned on', async () => {
    const unlinked = {...TWO_UP, links: {...TWO_UP.links, symbol: false}};
    const {requests, document} = setup({layout: unlinked});
    await settle();
    document.querySelector('.chart-layout-slot .chart-layout-slot-symbol').click();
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

    // While chart 1 is dragged chart 2 shows no crosshair (it would cost the drag its frames); it follows again after.
    const stage = document.getElementById('priceChartStage');
    chartView.chart.listeners.crosshair.forEach(callback => callback({time: day.time, point: {x: 10, y: 40}}));
    await frame();
    assert.equal(second.valuesAt, week.time);
    stage.dispatchEvent(new window.MouseEvent('pointerdown', {button: 0, bubbles: true}));
    chartView.chart.listeners.crosshair.forEach(callback => callback({time: candles(40)[12].time, point: {x: 30, y: 40}}));
    await frame();
    assert.equal(second.chart.crosshair, null);
    assert.equal(second.valuesAt, null);
    stage.dispatchEvent(new window.MouseEvent('pointerup', {button: 0, bubbles: true}));
    chartView.chart.listeners.crosshair.forEach(callback => callback({time: day.time, point: {x: 10, y: 40}}));
    await frame();
    assert.deepEqual(plain(second.chart.crosshair), {price: 60, time: week.time});

    // With the time link off nothing follows.
    document.querySelector('[data-chart-link="time"]').click();
    second.chart.timeScale().setVisibleLogicalRange({from: 0, to: 4});
    chartView.chart.listeners.range.forEach(callback => callback());
    await frame();
    assert.deepEqual(plain(second.chart.timeScale().getVisibleLogicalRange()), {from: 0, to: 4});
});

test('chart 1 has a head row like the others while several charts show; its interval buttons move the page', async () => {
    const {document, calls} = setup({layout: TWO_UP});
    await settle();
    const head = document.querySelector('.chart-layout-main-head');
    assert.equal(head.hidden, false);
    assert.equal(head.querySelector('.chart-layout-slot-symbol').textContent, 'AAPL');
    assert.equal(head.querySelector('.chart-layout-slot-remove'), null, 'chart 1 cannot be removed');
    const weekly = head.querySelectorAll('.chart-layout-slot-intervals button')[1];
    weekly.click();
    assert.deepEqual(calls.pageInterval, ['1wk']);
    assert.equal(document.querySelector('.chart-layout-main-head .chart-layout-slot-intervals button[aria-pressed="true"]').textContent, 'W');
});

test('a 2x2 layout builds charts 2 to 4 in its grid, and Alt+4 makes chart 4 active', async () => {
    const grid = {kind: '2x2', links: {symbol: true, interval: false, crosshair: true, time: true},
        slots: [{interval: '1d'}, {interval: '1wk'}, {interval: '1mo'}, {interval: '1d'}]};
    const {document, built, multi, window} = setup({layout: grid});
    await settle();
    assert.equal(document.querySelector('.chart-workbench-body').dataset.chartGrid, '2x2');
    assert.deepEqual(built.map(chart => chart.options.scope), ['stock.slot2', 'stock.slot3', 'stock.slot4']);
    document.dispatchEvent(new window.KeyboardEvent('keydown', {altKey: true, code: 'Digit4', bubbles: true}));
    assert.equal(multi.activeIndex(), 3);
});

test('on a phone the page interval buttons show and change the chart on screen', async () => {
    const {document, calls, multi} = setup({layout: TWO_UP, width: 390});
    await settle();
    assert.equal(document.querySelector('.chart-layout-main-head').hidden, true, 'one chart on screen needs no head row');
    assert.equal(calls.shown.at(-1), '1d');
    assert.equal(multi.changeShownInterval('1mo'), false, 'chart 1 is the page\'s own interval');
    document.querySelectorAll('.chart-layout-picker button')[1].click();
    assert.equal(calls.shown.at(-1), '1wk');
    assert.equal(multi.changeShownInterval('1mo'), true);
    assert.equal(multi.layout().slots[1].interval, '1mo');
    assert.equal(calls.shown.at(-1), '1mo');
    assert.deepEqual(calls.pageInterval, [], 'chart 1 and the page stay on daily');
});

test('removing a chart in the middle moves the later charts\' indicators up with them', async () => {
    const dwm = {kind: 'dwm', links: {symbol: true, interval: false, crosshair: true, time: true},
        slots: [{interval: '1d'}, {interval: '1wk'}, {interval: '1mo'}]};
    const ema = [{id: 'ema-2', type: 'EMA'}];
    const rsi = [{id: 'rsi-3', type: 'RSI'}];
    const {document, requests, built} = setup({layout: dwm, slotIndicators: ema,
        otherLayouts: [{scope: 'stock.slot3', payload: {version: 1, indicators: rsi, paneHeights: {}, extras: {}}}]});
    await settle();
    document.querySelectorAll('.chart-layout-slot-remove')[0].click();
    await settle();
    const lastPut = scope => requests.filter(request => request.method === 'PUT' && request.url === `/api/chart-state/layouts/${scope}`).at(-1)?.body;
    assert.deepEqual(plain(lastPut('stock.slot2').indicators), rsi, 'chart 3\'s indicators move to place 2');
    assert.deepEqual(plain(lastPut('stock.slot3').indicators), [], 'the place left free is cleared');
    const rebuilt = built.at(-1);
    assert.equal(rebuilt.options.scope, 'stock.slot2');
    assert.deepEqual(plain(rebuilt.indicatorManager.indicators), rsi);
    assert.equal(document.querySelector('.chart-workbench-body').dataset.chartGrid, '2h');
});

test('a chart that loads while the time link is on lines up with chart 1', async () => {
    const {window, built, chartView} = setup({layout: TWO_UP});
    chartView.chart.timeScale().setVisibleLogicalRange({from: 10, to: 19});
    await settle();
    await new Promise(resolve => window.requestAnimationFrame(() => resolve()));
    const weeks = candles(20, 7 * DAY, WEEK_START);
    const rightWeek = weeks.filter(bar => bar.timestamp <= candles(40)[19].timestamp).length - 1;
    assert.equal(built[0].chart.timeScale().getVisibleLogicalRange().to, rightWeek);
});

test('a drag whose frames run long moves the linked charts in turn; all catch up when it ends', async () => {
    const dwm = {kind: 'dwm', links: {symbol: true, interval: false, crosshair: true, time: true},
        slots: [{interval: '1d'}, {interval: '1wk'}, {interval: '1mo'}]};
    const {window, built, chartView, document} = setup({layout: dwm});
    await settle();
    const [weekly, monthly] = built;
    const moves = {weekly: 0, monthly: 0};
    const count = (chart, key) => {
        const timeScale = chart.chart.timeScale();
        const set = timeScale.setVisibleLogicalRange.bind(timeScale);
        timeScale.setVisibleLogicalRange = range => { moves[key]++; set(range); };
    };
    count(weekly, 'weekly');
    count(monthly, 'monthly');
    // Frames run by hand, at the given times.
    let queued = [];
    window.requestAnimationFrame = callback => { queued.push(callback); return queued.length; };
    const frameAt = time => { const run = queued; queued = []; run.forEach(callback => callback(time)); };
    const stage = document.getElementById('priceChartStage');
    const dragFrames = (gap, frames, start) => {
        for (let frame = 0; frame < frames; frame++) {
            chartView.chart.timeScale().setVisibleLogicalRange({from: 10 + frame, to: 30 + frame});
            chartView.chart.listeners.range.forEach(callback => callback());
            frameAt(start + frame * gap);
        }
    };

    // Fast frames: both charts follow on every frame.
    stage.dispatchEvent(new window.MouseEvent('pointerdown', {button: 0, bubbles: true}));
    dragFrames(16, 10, 1000);
    assert.deepEqual(moves, {weekly: 10, monthly: 10});
    stage.dispatchEvent(new window.MouseEvent('pointerup', {button: 0, bubbles: true}));
    frameAt(1200);

    // Long frames: after three, one linked chart moves at a time, then two frames move only chart 1.
    moves.weekly = moves.monthly = 0;
    stage.dispatchEvent(new window.MouseEvent('pointerdown', {button: 0, bubbles: true}));
    dragFrames(40, 15, 2000);
    // Frames 0-2 move both; from frame 3 (the third long gap) one chart every third frame: frames 3, 6, 9 and 12.
    assert.deepEqual(moves, {weekly: 3 + 2, monthly: 3 + 2}, 'the charts take turns');
    // Released: the charts left behind catch up on the next frame, to chart 1's last range.
    stage.dispatchEvent(new window.MouseEvent('pointerup', {button: 0, bubbles: true}));
    frameAt(3000);
    const expected = chart => {
        const Sync = window.StockWatchChartSync;
        return Sync.linkedRange({source: {times: chartView.store.bars().map(bar => bar.timestamp), interval: '1d', range: chartView.chart.timeScale().getVisibleLogicalRange()},
            target: {times: chart.store.bars().map(bar => bar.timestamp), interval: chart.interval, range: chart.chart.timeScale().getVisibleLogicalRange()}, sameSeries: false});
    };
    assert.deepEqual(plain(weekly.chart.timeScale().getVisibleLogicalRange()), plain(expected(weekly)));
    assert.deepEqual(plain(monthly.chart.timeScale().getVisibleLogicalRange()), plain(expected(monthly)));
    assert.equal(queued.length, 0, 'nothing left to do');
});

test('a linked chart whose bar under the crosshair stays the same is left alone', async () => {
    const {window, built, chartView} = setup({layout: TWO_UP});
    await settle();
    const weekly = built[0];
    const frame = () => new Promise(resolve => window.requestAnimationFrame(() => resolve()));
    let positions = 0;
    let legends = 0;
    const set = weekly.chart.setCrosshairPosition.bind(weekly.chart);
    weekly.chart.setCrosshairPosition = (...args) => { positions++; set(...args); };
    const show = weekly.showValuesAt.bind(weekly);
    weekly.showValuesAt = time => { legends++; show(time); };
    const days = candles(40);
    const weeks = candles(20, 7 * DAY, WEEK_START);
    const weekOf = day => weeks.filter(bar => bar.timestamp <= day.timestamp).at(-1).time;
    const hover = async (day, y) => {
        chartView.chart.listeners.crosshair.forEach(callback => callback({time: day.time, point: {x: 10, y}}));
        await frame();
    };
    // Two days of one week at the same height: the second move changes nothing on the weekly chart.
    const first = days.find((day, index) => index > 0 && weekOf(days[index + 1]) === weekOf(day));
    const next = days[days.indexOf(first) + 1];
    await hover(first, 40);
    assert.deepEqual({positions, legends}, {positions: 1, legends: 1});
    await hover(next, 40);
    assert.deepEqual({positions, legends}, {positions: 1, legends: 1});
    // Another height moves the horizontal line, but the legends stay on the same week.
    await hover(next, 55);
    assert.deepEqual({positions, legends}, {positions: 2, legends: 1});
    assert.deepEqual(plain(weekly.chart.crosshair), {price: 45, time: weekOf(next)});
    // Leaving clears it once; leaving again does nothing more.
    chartView.chart.listeners.crosshair.forEach(callback => callback({time: undefined, point: undefined}));
    await frame();
    assert.equal(weekly.chart.crosshair, null);
    assert.equal(weekly.valuesAt, null);
    let cleared = 0;
    const clear = weekly.clearValues.bind(weekly);
    weekly.clearValues = () => { cleared++; clear(); };
    chartView.chart.listeners.crosshair.forEach(callback => callback({time: undefined, point: undefined}));
    await frame();
    assert.equal(cleared, 0);
    // Back on the same day: shown again, since it was cleared in between.
    await hover(next, 55);
    assert.deepEqual({positions, legends}, {positions: 3, legends: 2});
    // The pointer on the weekly chart itself, then back on chart 1: the weekly chart is set again.
    weekly.chart.listeners.crosshair.forEach(callback => callback({time: weekOf(next), point: {x: 5, y: 50}}));
    await frame();
    await hover(next, 55);
    assert.deepEqual({positions, legends}, {positions: 4, legends: 3});
});
