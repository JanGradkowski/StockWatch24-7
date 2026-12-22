const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const { JSDOM } = require('jsdom');
const { StockWatchI18n } = require('./i18n-stub.cjs');
const source = fs.readFileSync('src/main/resources/static/js/custom-alert-trigger-chart.js', 'utf8');

// Without a chart library the script only offers its decisions, which is what these tests read.
function load() {
  const dom = new JSDOM('<body></body>', { runScripts: 'outside-only', url: 'https://stockwatch.test/custom-alerts/triggers/1' });
  dom.window.StockWatchI18n = StockWatchI18n;
  dom.window.eval(source);
  return { dom, chart: dom.window.StockWatchTriggerChart };
}

const value = (operator, extra = {}) => ({ kind: 'VALUE', operator, ...extra });

test('a threshold test is decided on each candle as the alert decided it', () => {
  const { dom, chart } = load();
  const rsi = [25, 31, 29, 45];
  const thirty = rsi.map(() => 30);
  assert.deepEqual(rsi.map((_, at) => chart.holds(value('ABOVE'), rsi, thirty, at)), [false, true, false, true]);
  assert.deepEqual(rsi.map((_, at) => chart.holds(value('BELOW'), rsi, thirty, at)), [true, false, true, false]);
  // A cross needs the candle before on the other side (or touching).
  assert.deepEqual(rsi.map((_, at) => chart.holds(value('CROSSES_ABOVE'), rsi, thirty, at)), [false, true, false, true]);
  assert.deepEqual(rsi.map((_, at) => chart.holds(value('CROSSES_BELOW'), rsi, thirty, at)), [false, false, true, false]);
  assert.equal(chart.holds(value('BETWEEN', { lower: 28, upper: 32 }), rsi, null, 1), true);
  assert.equal(chart.holds(value('OUTSIDE', { lower: 28, upper: 32 }), rsi, null, 3), true);
  assert.equal(chart.holds(value('ABOVE'), [NaN, 40], thirty, 0), false, 'an unknown value never passes');
  dom.window.close();
});

test('runs, changes and new extremes look back the configured number of candles', () => {
  const { dom, chart } = load();
  const closes = [10, 11, 12, 11, 13, 14];
  assert.equal(chart.holds(value('RISING', { candles: 2 }), closes, null, 2), true);
  assert.equal(chart.holds(value('RISING', { candles: 2 }), closes, null, 3), false);
  assert.equal(chart.holds(value('RISING', { candles: 2 }), closes, null, 1), false, 'not enough candles before');
  assert.equal(chart.holds(value('FALLING', { candles: 1 }), closes, null, 3), true);
  assert.equal(chart.holds(value('CHANGE_ABOVE', { candles: 5, percent: 40 }), closes, null, 5), true);
  assert.equal(chart.holds(value('CHANGE_ABOVE', { candles: 5, percent: 41 }), closes, null, 5), false);
  assert.equal(chart.holds(value('CHANGE_BELOW', { candles: 1, percent: 5 }), closes, null, 3), true);
  assert.equal(chart.holds(value('NEW_HIGH', { candles: 3 }), closes, null, 4), true);
  assert.equal(chart.holds(value('NEW_HIGH', { candles: 3 }), closes, null, 3), false);
  assert.equal(chart.holds(value('NEW_LOW', { candles: 2 }), [5, 4, 3], null, 2), true);
  dom.window.close();
});

test('a drop from the top is measured from the top itself and holds while the price stays down', () => {
  const { dom, chart } = load();
  const closes = [100, 120, 90, 95];
  const highs = [101, 125, 91, 96];
  const top = [...chart.extremesOf(highs, true, null)];
  assert.deepEqual(top, [101, 125, 125, 125]);
  const down25 = value('DOWN_FROM_HIGH', { percent: 25 });
  assert.deepEqual(closes.map((_, at) => chart.holds(down25, closes, top, at)), [false, false, true, false]);
  assert.deepEqual([...chart.passing(down25, closes, top)], [false, false, true, false], 'drawn along the candles, not as a marker');
  assert.equal(chart.holds(value('DOWN_FROM_HIGH', { percent: 20 }), [80], [100], 0), true, 'exactly 20% counts');
  assert.equal(chart.holds(down25, closes, [NaN, NaN, NaN, NaN], 2), false, 'an unknown top never passes');
  const bottom = [...chart.extremesOf([49, 38, 43, 59], false, null)];
  assert.equal(chart.holds(value('UP_FROM_LOW', { percent: 50 }), [50, 40, 44, 60], bottom, 3), true);
  // Over the last candles: unknown until the window is full.
  assert.deepEqual([...chart.extremesOf([5, 1, 4, 2], true, 2)].map(item => Number.isNaN(item) ? null : item), [null, 5, 4, 4]);
  dom.window.close();
});

test('a rising run is traced over all its candles, and one-candle tests are left to markers', () => {
  const { dom, chart } = load();
  const closes = [10, 11, 12, 11, 13];
  assert.deepEqual([...chart.passing(value('RISING', { candles: 2 }), closes, null)], [true, true, true, false, false]);
  assert.deepEqual([...chart.passing(value('ABOVE'), closes, closes.map(() => 11.5), null)], [false, false, true, false, true]);
  assert.ok(chart.passing(value('CROSSES_ABOVE'), closes, closes.map(() => 11.5)).every(item => !item));
  assert.ok(chart.passing(value('NEW_HIGH', { candles: 2 }), closes, null).every(item => !item));
  dom.window.close();
});

test('windows end on the trigger candle and never start before the first candle', () => {
  const { dom, chart } = load();
  assert.deepEqual([...chart.windowOf({ window: { mode: 'LATEST', candles: 1 } }, 50)], [50, 50]);
  assert.deepEqual([...chart.windowOf({ window: { mode: 'ANY', candles: 5 } }, 50)], [46, 50]);
  assert.deepEqual([...chart.windowOf({ window: { mode: 'EVERY', candles: 5 } }, 2)], [0, 2]);
  assert.deepEqual([...chart.windowOf({}, 7)], [7, 7], 'conditions without a window decide on the trigger candle');
  dom.window.close();
});

test('a date falls on the candle that contains it', () => {
  const { dom, chart } = load();
  const weeks = [100, 200, 300];
  assert.equal(chart.atOrBefore(weeks, 250), 1);
  assert.equal(chart.atOrBefore(weeks, 300), 2);
  assert.equal(chart.atOrBefore(weeks, 50), -1);
  assert.equal(chart.atOrBefore(weeks, 999), 2);
  dom.window.close();
});

test('lines of one indicator share a pane, price lines sit on the candles, and panes stop at three', () => {
  const { dom, chart } = load();
  const indicator = (type, parameters, output = 'value') => ({ kind: 'INDICATOR', type, parameters, output });
  const conditions = [
    { id: 'a', kind: 'VALUE', subject: indicator('RSI', { period: 14 }), operator: 'ABOVE', compare: { kind: 'VALUE', value: 30 } },
    { id: 'b', kind: 'VALUE', subject: indicator('RSI', { period: 14 }, 'ma'), operator: 'RISING', candles: 2 },
    { id: 'c', kind: 'VALUE', subject: { kind: 'PRICE', field: 'CLOSE' }, operator: 'ABOVE', compare: indicator('SMA', { period: 200 }) },
    { id: 'd', kind: 'VALUE', subject: indicator('MACD', {}, 'macd'), operator: 'CROSSES_ABOVE', compare: indicator('MACD', {}, 'signal') },
    { id: 'e', kind: 'VALUE', subject: indicator('CCI', { period: 20 }), operator: 'BELOW', compare: { kind: 'VALUE', value: -100 } },
    { id: 'f', kind: 'VALUE', subject: indicator('MFI', { period: 14 }), operator: 'BELOW', compare: { kind: 'VALUE', value: 20 } }
  ];
  const views = { a: { subject: 's0' }, b: { subject: 's1' }, c: { compare: 's2' }, d: { subject: 's3', compare: 's4' },
    e: { subject: 's5' }, f: { subject: 's6' } };
  const series = new Map([['s0', 'PANEL'], ['s1', 'PANEL'], ['s2', 'PRICE'], ['s3', 'PANEL'], ['s4', 'PANEL'], ['s5', 'PANEL'], ['s6', 'PANEL']]
    .map(([id, placement]) => [id, { id, placement }]));
  const plan = chart.panePlan(conditions, views, series);
  assert.equal(plan.volume, false);
  assert.equal(plan.paneOf.get('s0'), plan.paneOf.get('s1'), 'RSI and its moving average share a pane');
  assert.equal(plan.paneOf.get('s2'), 0, 'a moving average is drawn over the candles');
  assert.equal(plan.paneOf.get('s3'), plan.paneOf.get('s4'));
  assert.notEqual(plan.paneOf.get('s0'), plan.paneOf.get('s3'));
  assert.equal(plan.panes.length, 4, 'price and three indicator panes');
  assert.equal(plan.paneOf.get('s6'), -1, 'the fourth indicator pane is left out');
  assert.deepEqual([...plan.hidden], ['s6']);
  dom.window.close();
});

test('a volume condition adds the volume pane right under the price', () => {
  const { dom, chart } = load();
  const conditions = [{ id: 'a', kind: 'VALUE', subject: { kind: 'PRICE', field: 'VOLUME' }, operator: 'ABOVE', compare: { kind: 'VALUE', value: 1e6 } }];
  const plan = chart.panePlan(conditions, {}, new Map());
  assert.equal(plan.volume, true);
  assert.deepEqual([...plan.panes], ['price', 'volume']);
  dom.window.close();
});

test('the trade legend says whether the trade was entered, has a target and was replayed', () => {
  const { dom, chart } = load();
  const key = trade => chart.tradeKey(trade, StockWatchI18n);
  assert.equal(key({ entry: 100, stop: 96, target: 108 }), 'Trade: dashed stop and target from the trigger on, solid entry line until the exit');
  assert.equal(key({ entry: 100, stop: 96 }),
    'Trade: dashed stop from the trigger on, solid entry line until the exit; no target, it closes at the end of the window');
  assert.equal(key({ entry: 100, stop: 96, target: 108, planned: true }), 'Stop and target given at the trigger close; the trade starts at the next open');
  assert.equal(key({ entry: 100, stop: 96, planned: true }), 'Stop given at the trigger close (no target); the trade starts at the next open');
  assert.equal(key({ entry: 100, stop: 96, target: null, replayed: true }),
    'Trade: dashed stop from the trigger on, solid entry line until the exit; no target, it closes at the end of the window (replayed with your current plan)');
  dom.window.close();
});

test('the stop and the target run from the trigger to the latest candle, the entry until the exit', () => {
  const { dom, chart } = load();
  const times = [10, 20, 30, 40, 50, 60];
  // Array.from: the script runs in the page's realm, and its arrays are not this realm's.
  const pieces = trade => Array.from(chart.tradePieces(trade, times), ({ kind, price, from, to, labelled }) => `${kind} ${price} ${from}-${to}${labelled ? ' labelled' : ''}`);
  // Entered at 20 and ended at 30: the levels given at the close of 10 until the entry, then those rebuilt at the entry.
  assert.deepEqual(pieces({ start: 10, from: 20, to: 30, entry: 100, stop: 95, target: 110, givenStop: 96, givenTarget: 112 }), [
    'entry 100 20-30', 'stop 96 10-20', 'stop 95 20-60 labelled', 'target 112 10-20', 'target 110 20-60 labelled']);
  // A time exit has no target; a trade that entered and ended on one candle draws no entry line.
  assert.deepEqual(pieces({ start: 10, from: 20, to: 20, entry: 100, stop: 95, givenStop: 96 }), ['stop 96 10-20', 'stop 95 20-60 labelled']);
  // Entered on the latest candle: from the trigger at the level the trade holds, not a line across the chart.
  assert.deepEqual(pieces({ start: 50, from: 60, to: 60, entry: 100, stop: 95, target: 110, givenStop: 96, givenTarget: 112 }),
    ['stop 95 50-60 labelled', 'target 110 50-60 labelled']);
  // Waiting for the next open: the given levels from the trigger on; on the latest candle they are lines across the chart.
  assert.deepEqual(pieces({ start: 40, from: 40, to: 40, entry: 100, stop: 95, target: 110, planned: true }),
    ['stop 95 40-60 labelled', 'target 110 40-60 labelled']);
  assert.deepEqual(pieces({ start: 60, from: 60, to: 60, entry: 100, stop: 95, planned: true }), ['stop 95 60-60 labelled']);
  // A trade whose candles are not on the chart draws nothing.
  assert.deepEqual(pieces({ start: 5, from: 20, to: 30, entry: 100, stop: 95 }), []);
  dom.window.close();
});

test('a divergence draws its RSI in the pane an RSI level test of the same settings uses', () => {
  const { dom, chart } = load();
  const rsi = { kind: 'INDICATOR', type: 'RSI', parameters: { period: 14 }, output: 'value' };
  const conditions = [
    { id: 'a', kind: 'DIVERGENCE', indicator: rsi, direction: 'BULLISH' },
    { id: 'b', kind: 'VALUE', subject: rsi, operator: 'BELOW', compare: { kind: 'VALUE', value: 40 } }
  ];
  const plan = chart.panePlan(conditions, { a: { subject: 's0' }, b: { subject: 's0' } }, new Map([['s0', { id: 's0', placement: 'PANEL' }]]));
  assert.equal(plan.paneOf.get('s0'), 1, 'the RSI pane right under the price');
  assert.equal(plan.panes.length, 2);
  dom.window.close();
});

test('conditions on longer candles get a chart of their own; one with nothing to read stays with the alert\'s', () => {
  const { dom, chart } = load();
  const candle = [1, 1, 1, 1, 1, 1];
  const view = interval => ({ interval, candles: [candle, candle] });
  const conditions = [value('ABOVE', { timeframe: '1wk' }), value('ABOVE'), value('ABOVE', { timeframe: '1mo' }), value('BELOW', { timeframe: '1wk' })];
  const views = data => JSON.parse(JSON.stringify(chart.chartViews(data, conditions).map(item => [item.view.interval, item.own, item.positions])));
  assert.deepEqual(views({ ...view('DAILY'), longer: [view('WEEKLY')] }), [['DAILY', true, [1, 2]], ['WEEKLY', false, [0, 3]]]);
  assert.deepEqual(views({ ...view('DAILY'), longer: [view('WEEKLY'), view('MONTHLY')] }),
    [['DAILY', true, [1]], ['WEEKLY', false, [0, 3]], ['MONTHLY', false, [2]]]);
  assert.deepEqual(views({ ...view('DAILY'), longer: [{ ...view('WEEKLY'), candles: [candle] }] }), [['DAILY', true, [0, 1, 2, 3]]], 'one candle is no chart');
  assert.deepEqual(views(view('DAILY')), [['DAILY', true, [0, 1, 2, 3]]], 'triggers from before have no longer charts');
  dom.window.close();
});
