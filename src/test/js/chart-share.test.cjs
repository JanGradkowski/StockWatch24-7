// Shared chart links in the browser (docs/charting-multichart-replay-sharing-plan.md §2.5, §4.3, §5): the token's trip
// through the tab's storage, what the share dialog sends, and the states of the Settings list.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const Shared = require('../../main/resources/static/js/shared-chart.js');
const Dialog = require('../../main/resources/static/js/chart-share-dialog.js');
const Settings = require('../../main/resources/static/js/shared-chart-settings.js');

// A made-up token of the right shape (43 base64url characters), plain enough not to read as a secret.
const TOKEN = 'sharetest'.repeat(5).slice(0, 43);

function tab(hash, stored = null) {
  const items = new Map(stored ? [[Shared.TOKEN_KEY, stored]] : []);
  const replaced = [];
  return {
    replaced,
    items,
    location: {hash, pathname: '/shared-chart', search: ''},
    history: {state: null, replaceState: (state, title, url) => replaced.push(url)},
    sessionStorage: {
      getItem: key => (items.has(key) ? items.get(key) : null),
      setItem: (key, value) => items.set(key, value),
      removeItem: key => items.delete(key)
    }
  };
}

test('a token in the address moves into the tab storage and out of the address bar', () => {
  assert.equal(TOKEN.length, 43);
  const env = tab(`#${TOKEN}`);
  assert.equal(Shared.takeToken(env), TOKEN);
  assert.equal(env.items.get(Shared.TOKEN_KEY), TOKEN);
  assert.deepEqual(env.replaced, ['/shared-chart']);
});

test('after sign-in the stored token opens the chart; nothing in the address is touched', () => {
  const env = tab('', TOKEN);
  assert.equal(Shared.takeToken(env), TOKEN);
  assert.deepEqual(env.replaced, []);
});

test('a fragment that is not a token forgets the stored one, so an older chart never opens instead', () => {
  const env = tab('#not-a-token', TOKEN);
  assert.equal(Shared.takeToken(env), null);
  assert.equal(env.items.has(Shared.TOKEN_KEY), false);
  assert.deepEqual(env.replaced, ['/shared-chart']);
  assert.equal(Shared.takeToken(tab('', 'tampered value')), null);
  assert.equal(Shared.takeToken(tab('')), null);
});

test('without storage the token still opens the chart once', () => {
  const env = tab(`#${TOKEN}`);
  Object.defineProperty(env, 'sessionStorage', {get() { throw new Error('blocked'); }});
  assert.equal(Shared.takeToken(env), TOKEN);
  Shared.forgetToken(env);
});

test('a 401 and a redirect to the login form both mean signed out', () => {
  assert.equal(Shared.signedOut({status: 401}), true);
  assert.equal(Shared.signedOut({status: 200, redirected: true}), true);
  assert.equal(Shared.signedOut({status: 404}), false);
  assert.equal(Shared.signedOut({status: 200}), false);
});

test('a snapshot chart becomes the layout the indicator manager reads, chart settings in its extras', () => {
  const layout = Shared.layoutOf({
    symbol: 'AAPL', interval: '1d', chartType: 'line', scale: {mode: 'log'}, volume: false,
    indicators: [{id: 'sma', type: 'SMA'}], paneHeights: {rsi: 90}, drawings: [{id: 'x'}]
  });
  assert.deepEqual(layout, {
    version: 1,
    indicators: [{id: 'sma', type: 'SMA'}],
    paneHeights: {rsi: 90},
    extras: {chartType: 'line', scale: {mode: 'log'}, volume: false}
  });
  assert.deepEqual(Shared.layoutOf({}), {version: 1, indicators: [], paneHeights: {}, extras: {}});
  assert.equal(Shared.utcDay(Date.UTC(2026, 11, 8) / 1000), '2026-12-08');
});

test('the dialog shares the drawings shown on the chart, never hidden ones or more than 200', () => {
  const drawings = [
    {id: 'a'}, {id: 'hidden', hidden: true}, {id: 'weekly', intervals: ['1wk']},
    ...Array.from({length: 250}, (_, index) => ({id: `d${index}`}))
  ];
  const manager = {
    drawings,
    visible: drawing => !drawing.hidden && (!drawing.intervals || drawing.intervals.includes('1d'))
  };
  const ids = Dialog.drawingIds(manager);
  assert.equal(ids.length, Dialog.MAX_DRAWINGS);
  assert.equal(ids[0], 'a');
  assert.ok(!ids.includes('hidden') && !ids.includes('weekly'));
  assert.deepEqual(Dialog.drawingIds(null), []);
});

test('the dialog sends one chart with its scope, range and trimmed optional text', () => {
  const body = Dialog.requestBody({
    expiresInDays: '7', title: '  Breakout ', note: '', byline: '   ', symbol: 'AAPL', interval: '1wk',
    visibleRange: {from: 100, to: 200}, drawingIds: ['a']
  });
  assert.deepEqual(body, {
    expiresInDays: 7, title: 'Breakout', note: null, byline: null, kind: '1', links: {},
    slots: [{scope: 'stock', symbol: 'AAPL', interval: '1wk', visibleRange: {from: 100, to: 200}, drawingIds: ['a']}]
  });
  const noRange = Dialog.requestBody({symbol: 'SPY', interval: '1d', visibleRange: {from: null, to: null}});
  assert.equal(noRange.slots[0].visibleRange, null);
  assert.equal(noRange.expiresInDays, 30);
  assert.deepEqual(noRange.slots[0].drawingIds, []);
});

test('the Settings list tells active, turned-off and expired links apart', () => {
  const now = Date.parse('2026-12-09T12:00:00Z');
  assert.equal(Settings.state({expiresAt: '2027-01-08T12:00:00Z'}, now), 'active');
  assert.equal(Settings.state({expiresAt: '2026-12-09T11:59:59Z'}, now), 'expired');
  assert.equal(Settings.state({expiresAt: '2027-01-08T12:00:00Z', revokedAt: '2026-12-09T10:00:00Z'}, now), 'off');
});

test('a layout of two or three charts is shared with its kind, links and every chart', () => {
  const body = Dialog.requestBody({
    expiresInDays: '30', title: '', symbol: 'AAPL', interval: '1d',
    layout: {kind: 'dwm', links: {symbol: true, interval: false, crosshair: true, time: true}, slots: [
      {scope: 'stock', symbol: 'AAPL', interval: '1d', visibleRange: {from: 10, to: 20}, drawingIds: ['a']},
      {scope: 'stock.slot2', symbol: 'AAPL', interval: '1wk', visibleRange: null, drawingIds: []},
      {scope: 'stock.slot3', symbol: 'AAPL', interval: '1mo', visibleRange: {from: null, to: 5}}
    ]}
  });
  assert.equal(body.kind, 'dwm');
  assert.deepEqual(body.links, {symbol: true, interval: false, crosshair: true, time: true});
  assert.deepEqual(body.slots.map(slot => [slot.scope, slot.interval, slot.visibleRange, slot.drawingIds]), [
    ['stock', '1d', {from: 10, to: 20}, ['a']], ['stock.slot2', '1wk', null, []], ['stock.slot3', '1mo', null, []]]);
});
