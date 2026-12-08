// Candle replay draws in a layer of its own (docs/charting-multichart-replay-sharing-plan.md R3, N9): the account's
// drawings and their alerts must come out of a replay exactly as they went in. The real drawing manager, account
// store and chart alerts run against a fake server that records every request; stock-replay.js enters and leaves the
// session layer as the page does.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const {JSDOM} = require('jsdom');
const {StockWatchI18n} = require('./i18n-stub.cjs');

const SCRIPTS = ['chart-drawing-core.js', 'chart-drawing-kit.js', 'chart-drawing-tools-lines.js', 'chart-drawing-icons.js', 'chart-alerts.js',
  'chart-replay.js', 'stock-replay.js'];
const DAY = 86400;
const plain = value => JSON.parse(JSON.stringify(value));

function weekdays(count, start = Date.UTC(2024, 0, 1) / 1000) {
  const times = [];
  for (let time = start; times.length < count; time += DAY) {
    const weekday = new Date(time * 1000).getUTCDay();
    if (weekday !== 0 && weekday !== 6) times.push(time);
  }
  return times;
}

const TIMES = weekdays(60);
const line = (id, price = 300) => ({id, type: 'trendLine', points: [{time: TIMES[5], price}, {time: TIMES[9], price: price + 20}], style: {color: '#60a5fa'}});

/**
 * A page with the drawing scripts, chart alerts and a server holding one drawing ("saved") with an alert on it.
 * server.conflict: the next save of "saved" was changed on another device (409). Delays are virtual milliseconds.
 */
async function page({conflict = false, saveDelay = 20, loadDelay = 20} = {}) {
  const dom = new JSDOM('<!doctype html><html><head><meta name="_csrf" content="t"><meta name="_csrf_header" content="X-CSRF-TOKEN"></head>'
    + '<body><div id="chart"></div></body></html>', {pretendToBeVisual: true, runScripts: 'outside-only', url: 'http://localhost/stock/AAPL'});
  const window = dom.window;
  let now = 0;
  let sequence = 0;
  const timers = new Map();
  window.setTimeout = (fn, ms = 0, ...args) => { const id = ++sequence; timers.set(id, {id, at: now + Math.max(0, Number(ms) || 0), fn: () => fn(...args)}); return id; };
  window.clearTimeout = id => timers.delete(id);
  window.requestAnimationFrame = fn => window.setTimeout(() => fn(now), 16);
  window.cancelAnimationFrame = id => window.clearTimeout(id);
  window.StockWatchI18n = StockWatchI18n;

  const server = {
    drawings: new Map([['saved', {version: 1, payload: line('saved')}]]),
    alerts: [{id: 7, symbol: 'AAPL', sourceKind: 'DRAWING', sourceId: 'saved', label: 'Trend line', definition: {geometry: 'LINE'}, active: true}],
    conflict
  };
  const requests = [];
  const reply = (status, body, delay) => new window.Promise(resolve => window.setTimeout(() => resolve({
    ok: status >= 200 && status < 300, status, json: async () => plain(body), text: async () => JSON.stringify(body)}), delay));
  window.fetch = (url, options = {}) => {
    const method = options.method || 'GET';
    const body = options.body ? JSON.parse(options.body) : null;
    requests.push({url, method, body});
    const address = new URL(url, 'http://localhost');
    if (address.pathname === '/api/chart-state/drawings' && method === 'GET') {
      const drawings = [...server.drawings].map(([id, entry]) => ({id, version: entry.version, payload: plain(entry.payload)}));
      return reply(200, {drawings}, loadDelay);
    }
    if (address.pathname === '/api/chart-state/drawings/import' && method === 'POST') {
      body.drawings.forEach(drawing => server.drawings.set(drawing.id, {version: 1, payload: drawing}));
      return reply(200, {imported: body.drawings.length}, saveDelay);
    }
    const drawing = /^\/api\/chart-state\/drawings\/([^/]+)$/.exec(address.pathname);
    if (drawing && method === 'PUT') {
      const id = decodeURIComponent(drawing[1]);
      const entry = server.drawings.get(id);
      const version = Number(address.searchParams.get('version')) || 0;
      if (server.conflict && id === 'saved') {
        server.conflict = false;
        server.drawings.set(id, {version: entry.version + 1, payload: line('saved', 350)});
        return reply(409, {error: 'Changed on another device.'}, saveDelay);
      }
      if (entry && version !== entry.version) return reply(409, {error: 'Changed on another device.'}, saveDelay);
      server.drawings.set(id, {version: (entry?.version || 0) + 1, payload: body});
      return reply(200, {id, version: (entry?.version || 0) + 1}, saveDelay);
    }
    if (drawing && method === 'DELETE') {
      server.drawings.delete(decodeURIComponent(drawing[1]));
      return reply(204, {}, saveDelay);
    }
    if (address.pathname === '/api/chart-alerts' && method === 'GET') return reply(200, {alerts: plain(server.alerts)}, saveDelay);
    const alert = /^\/api\/chart-alerts\/(\d+)$/.exec(address.pathname);
    if (alert && method === 'PATCH') {
      const target = server.alerts.find(item => String(item.id) === alert[1]);
      Object.assign(target, body);
      return reply(200, plain(target), saveDelay);
    }
    if (address.pathname === '/api/chart-alerts' && method === 'DELETE') {
      server.alerts = server.alerts.filter(item => item.sourceId !== address.searchParams.get('source'));
      return reply(204, {}, saveDelay);
    }
    return reply(404, {error: `No fake for ${method} ${url}`}, saveDelay);
  };
  SCRIPTS.forEach(name => window.eval(fs.readFileSync(`src/main/resources/static/js/${name}`, 'utf8')));

  const tick = () => new Promise(resolve => setImmediate(resolve));
  async function advance(ms) {
    const end = now + ms;
    await tick();
    for (;;) {
      let next = null;
      timers.forEach(timer => { if (timer.at <= end && (!next || timer.at < next.at || (timer.at === next.at && timer.id < next.id))) next = timer; });
      if (!next) break;
      timers.delete(next.id);
      now = Math.max(now, next.at);
      next.fn();
      await tick();
    }
    now = end;
    await tick();
  }
  async function until(promise) {
    let done = false;
    promise.then(() => { done = true; }, () => { done = true; });
    for (let guard = 0; !done && guard < 1000; guard++) await advance(10);
    assert.ok(done, 'finished');
    return promise;
  }

  // The chart the drawings sit on: x = logical × 10 px, y = 500 − price.
  const container = window.document.getElementById('chart');
  container.getClientRects = () => [{}];
  const pane = window.document.createElement('div');
  container.append(pane);
  pane.getBoundingClientRect = () => ({left: 0, top: 0, right: 800, bottom: 500, width: 800, height: 500});
  const bars = TIMES.map((time, index) => ({time: new Date(time * 1000).toISOString().slice(0, 10), open: 300 + index, high: 304 + index,
    low: 298 + index, close: 302 + index}));
  const series = {
    data: () => bars, priceToCoordinate: price => 500 - price, coordinateToPrice: y => 500 - y,
    attachPrimitive: primitive => primitive.attached?.({requestUpdate() {}}), detachPrimitive() {},
    getPane: () => ({getHTMLElement: () => pane}),
    priceScale: () => ({options: () => ({mode: 0}), setAutoScale() {}, setVisibleRange() {}}),
    priceFormatter: () => ({format: price => Number(price).toFixed(2)}), subscribeDataChanged() {}, unsubscribeDataChanged() {}
  };
  const chart = {chartElement: () => container, timeScale: () => ({logicalToCoordinate: logical => logical * 10, coordinateToLogical: x => x / 10,
    options: () => ({barSpacing: 10}), subscribeVisibleLogicalRangeChange() {}, unsubscribeVisibleLogicalRangeChange() {},
    setVisibleLogicalRange() {}, fitContent() {}})};
  const Drawing = window.StockWatchDrawing;
  const manager = new Drawing.DrawingManager({chart, series, container, store: Drawing.ServerDrawingStore.shared('AAPL'), interval: '1d'});
  await until(manager.ready);
  const alerts = window.StockWatchChartAlerts;
  await until(alerts.attach({symbol: 'AAPL', interval: () => '1d', drawings: manager}));
  // The alert follows the drawing's shape: one sync before the test brings the server's copy up to date.
  manager.emit('change', manager.drawings);
  await advance(3000);
  requests.length = 0;

  const Replay = window.StockWatchStockReplay;
  const sessionStore = () => {
    const store = new Drawing.SessionDrawingStore('stockwatch:replay-drawings:AAPL');
    store.clear();
    return store;
  };
  const enter = store => until(Replay.enterDrawingSession({manager, alerts, store}));
  const exit = keep => until(Replay.exitDrawingSession({manager, alerts, symbol: 'AAPL', keep, fetchImpl: window.fetch,
    headers: () => ({'Content-Type': 'application/json', 'X-CSRF-TOKEN': 't'})}));
  // Writes to the account's drawings and alerts: everything but reads.
  const writes = () => requests.filter(request => request.method !== 'GET'
    && (request.url.startsWith('/api/chart-state/') || request.url.startsWith('/api/chart-alerts'))).map(request => `${request.method} ${request.url}`);
  return {window, manager, alerts, server, requests, advance, until, enter, exit, writes, sessionStore};
}

/** In replay: a new drawing, moved, and another change of it. */
async function drawInReplay({manager, advance}) {
  manager.change(() => { manager.drawings.push(line('practice', 280)); });
  await advance(100);
  manager.update('practice', drawing => { drawing.points.forEach(point => { point.price += 5; }); });
  await advance(100);
  manager.update('practice', drawing => { drawing.style = {...drawing.style, color: '#ff647c'}; });
  await advance(5000);
}

test('an edit just before replay is saved once; nothing drawn in replay reaches the account, and Discard drops it', async () => {
  const env = await page();
  const {manager, server, advance, enter, exit, writes, sessionStore} = env;
  manager.update('saved', drawing => { drawing.style = {...drawing.style, color: '#ffbd59'}; });
  await advance(100);
  const store = sessionStore();
  await enter(store);
  assert.deepEqual(writes(), ['PUT /api/chart-state/drawings/saved?symbol=AAPL&version=1'], 'the edit is saved as replay starts, once');
  assert.equal(server.drawings.get('saved').payload.style.color, '#ffbd59');
  assert.equal(manager.inSessionLayer, true);
  assert.deepEqual(plain(manager.drawings), [], 'the replay layer starts empty');

  await drawInReplay(env);
  assert.deepEqual(plain(store.drawings.map(drawing => drawing.id)), ['practice'], 'replay drawings stay in the tab');
  assert.deepEqual(writes(), ['PUT /api/chart-state/drawings/saved?symbol=AAPL&version=1'], 'no save, alert update or delete while replaying');

  const result = await exit(false);
  await advance(5000);
  assert.deepEqual(plain(result), {kept: 0, failed: false});
  assert.equal(manager.inSessionLayer, false);
  assert.deepEqual(plain(manager.drawings.map(drawing => drawing.id)), ['saved'], 'the account drawings are back');
  assert.equal(manager.drawings[0].style.color, '#ffbd59');
  assert.deepEqual(writes(), ['PUT /api/chart-state/drawings/saved?symbol=AAPL&version=1'], 'Discard writes nothing');
  assert.deepEqual(plain(server.alerts.map(alert => alert.id)), [7], 'the alert on the account drawing survives');
});

test('Keep adds the replay drawings to the account in one import, under new ids', async () => {
  const env = await page();
  const {manager, server, advance, enter, exit, writes, sessionStore, requests} = env;
  await enter(sessionStore());
  await drawInReplay(env);
  assert.deepEqual(writes(), [], 'nothing written while replaying');
  const result = await exit(true);
  await advance(5000);
  assert.deepEqual(plain(result), {kept: 1, failed: false});
  assert.deepEqual(writes(), ['POST /api/chart-state/drawings/import?symbol=AAPL'], 'exactly one import');
  const imported = requests.find(request => request.url.startsWith('/api/chart-state/drawings/import')).body.drawings;
  assert.equal(imported.length, 1);
  assert.notEqual(imported[0].id, 'practice', 'a new id: the replay layer\'s ids never reach the account');
  assert.equal(imported[0].style.color, '#ff647c');
  assert.deepEqual(plain(manager.drawings.map(drawing => drawing.id).sort()), [imported[0].id, 'saved'].sort(), 'reloaded with the import');
  assert.ok(server.drawings.has(imported[0].id));
  assert.deepEqual(plain(server.alerts.map(alert => alert.id)), [7]);
});

test('a save conflict just before replay: its reload finishes first and no account drawing enters the replay layer', async () => {
  const env = await page({conflict: true, loadDelay: 600});
  const {manager, server, advance, enter, exit, writes, sessionStore} = env;
  manager.update('saved', drawing => { drawing.style = {...drawing.style, color: '#ffbd59'}; });
  await advance(100);
  const store = sessionStore();
  await enter(store);
  assert.deepEqual(writes(), ['PUT /api/chart-state/drawings/saved?symbol=AAPL&version=1'], 'one save, refused');
  assert.equal(manager.inSessionLayer, true);
  await advance(2000);
  assert.deepEqual(plain(manager.drawings), [], 'the reload of the other device\'s copy did not land in the replay layer');
  assert.deepEqual(plain(store.drawings), []);
  await drawInReplay(env);
  await exit(false);
  await advance(5000);
  assert.deepEqual(plain(manager.drawings.map(drawing => drawing.points[0].price)), [350], 'the other device\'s copy is shown after replay');
  assert.equal(server.drawings.get('saved').payload.points[0].price, 350);
  assert.deepEqual(writes(), ['PUT /api/chart-state/drawings/saved?symbol=AAPL&version=1'], 'nothing else written');
});

test('an edit whose save is already on its way when replay starts is still sent once', async () => {
  const env = await page({saveDelay: 300});
  const {manager, advance, enter, exit, writes, sessionStore} = env;
  manager.update('saved', drawing => { drawing.style = {...drawing.style, color: '#ffbd59'}; });
  // The save goes out 350 ms after the edit and takes 300 ms; replay starts in between.
  await advance(400);
  await enter(sessionStore());
  await drawInReplay(env);
  await exit(false);
  await advance(5000);
  assert.deepEqual(writes(), ['PUT /api/chart-state/drawings/saved?symbol=AAPL&version=1']);
  assert.equal(manager.drawings[0].style.color, '#ffbd59');
});
