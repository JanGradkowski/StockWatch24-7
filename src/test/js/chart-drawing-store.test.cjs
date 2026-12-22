const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const {JSDOM} = require('jsdom');
const {StockWatchI18n} = require('./i18n-stub.cjs');

const SCRIPT = fs.readFileSync('src/main/resources/static/js/chart-drawing-core.js', 'utf8');
const wait = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds));
const line = (price, id = 'd1') => ({id, type: 'horizontalLine', version: 2, points: [{time: 1700000000, price}], style: {}});

/** A page of one account; {@code storage} is what the browser already holds. */
function page({account = 'account-a', storage = {}} = {}) {
    const sync = account ? `<span id="accountThemeSync" data-account="${account}" hidden></span>` : '';
    const dom = new JSDOM(`<!doctype html><html><body>${sync}</body></html>`,
        {pretendToBeVisual: true, runScripts: 'outside-only', url: 'http://localhost/'});
    const {window} = dom;
    window.StockWatchI18n = StockWatchI18n;
    Object.entries(storage).forEach(([key, value]) => window.localStorage.setItem(key, value));
    window.eval(SCRIPT);
    return window;
}

const stored = window => Object.fromEntries(Array.from({length: window.localStorage.length},
    (_, index) => window.localStorage.key(index)).map(key => [key, window.localStorage.getItem(key)]));

/** Answers like ChartStateService: a save with an old version is refused with 409. */
function server(window, {latency = 0, rows = new Map()} = {}) {
    const state = {rows, log: [], online: true, latency, capacity: 1000, invalid: () => false};
    window.fetch = async (url, options = {}) => {
        const target = new URL(url, 'http://localhost');
        const method = options.method || 'GET';
        const id = decodeURIComponent(target.pathname.split('/').pop());
        const answer = (status, body = {}) => ({ok: status < 300, status, json: async () => body});
        if (!state.online) throw new TypeError('offline');
        await wait(state.latency / 2);
        let result;
        if (method === 'GET') {
            result = answer(200, {drawings: [...rows].map(([key, row]) => ({id: key, version: row.version, payload: row.payload}))});
        } else if (target.pathname.endsWith('/import')) {
            const {drawings} = JSON.parse(options.body);
            const refused = options.body.length > 65536 ? 413 : drawings.length > 200 || drawings.some(state.invalid) ? 400
                : new Set([...rows.keys(), ...drawings.map(drawing => drawing.id)]).size > state.capacity ? 409 : 0;
            if (!refused) drawings.forEach(drawing => { if (!rows.has(drawing.id)) rows.set(drawing.id, {version: 1, payload: drawing}); });
            result = answer(refused || 200, {imported: drawings.length});
        } else if (method === 'PUT') {
            const expected = target.searchParams.get('version');
            const row = rows.get(id);
            if (row && expected && Number(expected) !== row.version) result = answer(409);
            else {
                rows.set(id, {version: (row?.version || 0) + 1, payload: JSON.parse(options.body)});
                result = answer(200, {version: rows.get(id).version});
            }
        } else {
            rows.delete(id);
            result = answer(204);
        }
        state.log.push(`${method} ${result.status}`);
        await wait(state.latency / 2);
        return result;
    };
    return state;
}

const priceOf = (rows, id = 'd1') => rows.get(id)?.payload.points[0].price;

test('an edit made while the last one is still being saved is kept', async () => {
    const window = page();
    const {rows, log} = server(window, {latency: 60, rows: new Map([['d1', {version: 3, payload: line(100)}]])});
    const store = new window.StockWatchDrawing.ServerDrawingStore('AAPL');
    await store.load();

    const first = store.persist([line(110)]);
    await wait(20);
    const second = store.persist([line(120)]);

    assert.equal((await first).status, 'saved');
    assert.equal((await second).status, 'saved');
    assert.equal(priceOf(rows), 120);
    assert.deepEqual(log, ['GET 200', 'PUT 200', 'PUT 200']);
    assert.equal(Object.keys(store.pending).length, 0);
});

test('a drawing deleted while it is being saved is deleted, and one brought back is saved again', async () => {
    const window = page();
    const {rows} = server(window, {latency: 40});
    const store = new window.StockWatchDrawing.ServerDrawingStore('AAPL');
    await store.load();

    void store.persist([line(110)]);
    await wait(10);
    await store.persist([]);
    assert.equal(rows.size, 0);

    void store.persist([line(130)]);
    await wait(10);
    void store.persist([]);
    await wait(10);
    await store.persist([line(140)]);
    assert.equal(priceOf(rows), 140);
});

test('an edit made while the drawings are loading does not end in a conflict', async () => {
    const window = page();
    const {rows} = server(window, {latency: 60, rows: new Map([['d1', {version: 3, payload: line(100)}]])});
    const store = new window.StockWatchDrawing.ServerDrawingStore('AAPL');
    await store.load();
    const reload = store.load();
    await wait(10);
    assert.equal((await store.persist([line(110)])).status, 'saved');
    await reload;
    assert.equal((await store.persist([line(120)])).status, 'saved');
    assert.equal(priceOf(rows), 120);
});

test('a change from another device still wins and is reported', async () => {
    const window = page();
    const {rows} = server(window, {rows: new Map([['d1', {version: 3, payload: line(100)}]])});
    const store = new window.StockWatchDrawing.ServerDrawingStore('AAPL');
    await store.load();
    rows.set('d1', {version: 4, payload: line(200)});

    assert.equal((await store.persist([line(110)])).status, 'conflict');
    assert.equal(priceOf(rows), 200);
    assert.equal((await store.load())[0].points[0].price, 200);
});

test('changes made offline wait and are sent once the server answers', async () => {
    const window = page();
    const state = server(window);
    const store = new window.StockWatchDrawing.ServerDrawingStore('AAPL');
    await store.load();
    state.online = false;
    assert.equal((await store.persist([line(110), line(50, 'd2')])).status, 'pending');
    state.online = true;
    assert.equal((await store.flush()).status, 'saved');
    assert.deepEqual([priceOf(state.rows), priceOf(state.rows, 'd2')], [110, 50]);
    window.clearTimeout(store.retryTimer);
});

test('what one account could not send is never shown to, or saved for, the next one on this browser', async () => {
    const first = page({account: 'account-a'});
    server(first).online = false;
    const offline = new first.StockWatchDrawing.ServerDrawingStore('AAPL');
    await offline.load();
    await offline.persist([line(77)]);
    first.clearTimeout(offline.retryTimer);
    const left = stored(first);
    assert.ok(Object.values(left).some(value => value.includes('77')), 'kept for the account itself');

    const second = page({account: 'account-b', storage: left});
    const other = server(second);
    const store = new second.StockWatchDrawing.ServerDrawingStore('AAPL');
    assert.equal((await store.load()).length, 0);
    await store.flush();
    assert.equal(other.rows.size, 0);

    // Back on their own account, the drawing is there and goes out.
    const again = page({account: 'account-a', storage: stored(second)});
    const own = server(again);
    const back = new again.StockWatchDrawing.ServerDrawingStore('AAPL');
    assert.equal((await back.load())[0].points[0].price, 77);
    await back.flush();
    assert.equal(priceOf(own.rows), 77);
});

test('copies from before the keys named an account are dropped', async () => {
    const window = page({storage: {
        'stockwatch:drawings:v2:pending:AAPL': JSON.stringify({d1: line(77)}),
        'stockwatch:drawings:v2:server-cache:AAPL': JSON.stringify([line(77)])
    }});
    const {rows} = server(window);
    const store = new window.StockWatchDrawing.ServerDrawingStore('AAPL');
    assert.equal((await store.load()).length, 0);
    await store.flush();
    assert.equal(rows.size, 0);
    assert.ok(!Object.values(stored(window)).some(value => value.includes('77')));
});

const OLD_KEY = 'stockwatch:drawings:v2:stock:AAPL:1d';
const LEGACY = [{key: 'stock:AAPL:1d', interval: '1d'}];
const old = (count, extra = {}) => Array.from({length: count}, (_, index) => ({...line(100 + index, `old-${index}`), ...extra}));
const kept = window => JSON.parse(window.localStorage.getItem(OLD_KEY) || '[]').map(drawing => drawing.id);

test('every old browser drawing reaches the account, however many there are', async () => {
    const window = page({storage: {[OLD_KEY]: JSON.stringify(old(450))}});
    const {rows, log} = server(window);
    const loaded = await new window.StockWatchDrawing.ServerDrawingStore('AAPL', LEGACY).load();

    assert.equal(rows.size, 450);
    assert.equal(loaded.length, 450);
    assert.deepEqual([...rows.get('old-449').payload.intervals], ['1d']);
    assert.ok(log.filter(entry => entry === 'POST 200').length >= 3);
    assert.equal(log.some(entry => entry === 'POST 400' || entry === 'POST 413'), false);
    assert.equal(window.localStorage.getItem(OLD_KEY), null);
});

test('large old drawings are sent in requests the server accepts', async () => {
    const window = page({storage: {[OLD_KEY]: JSON.stringify(old(12, {note: 'ż'.repeat(9000)}))}});
    const {rows, log} = server(window);
    await new window.StockWatchDrawing.ServerDrawingStore('AAPL', LEGACY).load();
    assert.equal(rows.size, 12);
    assert.equal(log.includes('POST 413'), false);
    assert.equal(window.localStorage.getItem(OLD_KEY), null);
});

test('a drawing the server refuses stays in the browser and holds up no other', async () => {
    const window = page({storage: {[OLD_KEY]: JSON.stringify(old(60))}});
    const state = server(window);
    state.invalid = drawing => drawing.id === 'old-17';
    const loaded = await new window.StockWatchDrawing.ServerDrawingStore('AAPL', LEGACY).load();

    assert.equal(state.rows.size, 59);
    assert.equal(loaded.length, 59);
    assert.deepEqual(kept(window), ['old-17']);
    assert.ok(state.log.length <= 15, `took ${state.log.length} requests`);
});

test('old drawings wait in the browser while the account is full or the server cannot be reached', async () => {
    const window = page({storage: {[OLD_KEY]: JSON.stringify(old(450))}});
    const state = server(window);
    state.capacity = 250;
    const store = new window.StockWatchDrawing.ServerDrawingStore('AAPL', LEGACY);
    const loaded = await store.load();
    assert.equal(store.offline, false);
    assert.equal(state.rows.size + kept(window).length, 450);
    assert.equal(loaded.length, state.rows.size);
    assert.equal(state.log.filter(entry => entry === 'POST 409').length, 1);

    const answer = window.fetch;
    window.fetch = (url, options = {}) => options.method === 'POST' ? Promise.reject(new TypeError('offline')) : answer(url, options);
    const again = new window.StockWatchDrawing.ServerDrawingStore('AAPL', LEGACY);
    assert.equal((await again.load()).length, state.rows.size);
    assert.equal(again.offline, false);
    assert.equal(state.rows.size + kept(window).length, 450);

    window.fetch = answer;
    state.capacity = 1000;
    await new window.StockWatchDrawing.ServerDrawingStore('AAPL', LEGACY).load();
    assert.equal(state.rows.size, 450);
    assert.equal(window.localStorage.getItem(OLD_KEY), null);
});
