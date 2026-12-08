const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const {JSDOM} = require('jsdom');
const {StockWatchI18n} = require('./i18n-stub.cjs');

// chart-alerts.js in a page with a fake server: GET lists a symbol's alerts, DELETE removes a drawing's alerts.
function page(serverAlerts) {
    const dom = new JSDOM('<!doctype html><html><head><meta name="_csrf" content="t"><meta name="_csrf_header" content="X-CSRF-TOKEN"></head><body></body></html>',
        {runScripts: 'outside-only', url: 'http://localhost/'});
    const window = dom.window;
    const requests = [];
    window.StockWatchI18n = StockWatchI18n;
    window.fetch = async (url, options = {}) => {
        requests.push({url, method: options.method || 'GET'});
        const symbol = new URL(url, 'http://localhost').searchParams.get('symbol');
        const body = (options.method || 'GET') === 'GET' ? {alerts: serverAlerts[symbol] || []} : {};
        return {ok: true, status: 200, json: async () => body, text: async () => JSON.stringify(body)};
    };
    // Syncs wait 1.2 s after a change; the tests run them at once.
    window.setTimeout = callback => { callback(); return 1; };
    window.clearTimeout = () => {};
    window.eval(fs.readFileSync('src/main/resources/static/js/chart-alerts.js', 'utf8'));
    return {window, api: window.StockWatchChartAlerts, requests};
}

function drawings(ids) {
    const listeners = new Set();
    return {drawings: ids.map(id => ({id, type: 'horizontalLine', points: [{time: 1, price: 10}]})), mapper: null,
        on(name, listener) { listeners.add(listener); return () => listeners.delete(listener); },
        change() { listeners.forEach(listener => listener()); }, listenerCount: () => listeners.size};
}

const alert = (symbol, sourceId) => ({id: `${symbol}-${sourceId}`, symbol, sourceKind: 'DRAWING', sourceId, label: sourceId,
    definition: {geometry: 'LINE'}, active: true});
const settle = () => new Promise(resolve => setTimeout(resolve, 10));
const deletes = requests => requests.filter(request => request.method === 'DELETE').map(request => request.url);

test('each symbol on the page keeps its own alerts and follows its own drawings', async () => {
    const {api, requests} = page({AAPL: [alert('AAPL', 'a1')], MSFT: [alert('MSFT', 'm1')]});
    const apple = drawings(['a1']);
    const microsoft = drawings(['m1']);
    await api.attach({symbol: 'AAPL', interval: () => '1d', drawings: apple});
    await api.attach({symbol: 'MSFT', interval: () => '1d', drawings: microsoft});
    assert.deepEqual(api.alerts('AAPL').map(item => item.id), ['AAPL-a1']);
    assert.deepEqual(api.alerts('MSFT').map(item => item.id), ['MSFT-m1']);
    assert.deepEqual(api.alerts().map(item => item.id), ['MSFT-m1'], 'the dialogs use the symbol attached last');
    // Deleting MSFT's drawing removes only MSFT's alert, although AAPL's chart is the other one on the page.
    microsoft.drawings = [];
    microsoft.change();
    await settle();
    assert.deepEqual(deletes(requests), ['/api/chart-alerts?symbol=MSFT&source=m1']);
    assert.deepEqual(api.alerts('AAPL').map(item => item.id), ['AAPL-a1']);
    assert.deepEqual(api.alerts('MSFT'), []);
});

test('while suspended no pending or later change deletes an alert; resuming syncs nothing by itself', async () => {
    const {api, requests} = page({AAPL: [alert('AAPL', 'a1')]});
    const manager = drawings(['a1']);
    await api.attach({symbol: 'AAPL', interval: () => '1d', drawings: manager});
    api.suspend();
    manager.drawings = [];
    manager.change();
    await settle();
    assert.deepEqual(deletes(requests), [], 'replay swaps the drawings out: the alert must survive');
    manager.drawings = [{id: 'a1', type: 'horizontalLine', points: [{time: 1, price: 10}]}];
    api.resume();
    await settle();
    assert.deepEqual(deletes(requests), []);
    assert.equal(api.alerts('AAPL').length, 1);
});

test('a chart that stops following no longer moves or deletes alerts', async () => {
    const {api, requests} = page({AAPL: [alert('AAPL', 'a1')]});
    const first = drawings(['a1']);
    const second = drawings(['a1']);
    await api.attach({symbol: 'AAPL', interval: () => '1d', drawings: first});
    api.follow(second);
    assert.equal(second.listenerCount(), 1);
    api.follow(second);
    assert.equal(second.listenerCount(), 1, 'following twice listens once');
    api.unfollow(second);
    assert.equal(second.listenerCount(), 0, 'the unsubscribe from on() is used');
    second.change();
    await settle();
    assert.deepEqual(deletes(requests), []);
});
