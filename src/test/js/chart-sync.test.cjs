const {test} = require('node:test');
const assert = require('node:assert/strict');
const Sync = require('../../main/resources/static/js/chart-sync.js');

const DAY = 86400;
const at = iso => Date.parse(`${iso}T00:00:00Z`) / 1000;
// Mon 2 Dec 2024 to Fri 13 Dec 2024 (weekdays), the weeks starting on those Mondays, and the months.
const daily = ['2024-12-02', '2024-12-03', '2024-12-04', '2024-12-05', '2024-12-06',
  '2024-12-09', '2024-12-10', '2024-12-11', '2024-12-12', '2024-12-13'].map(at);
const weekly = ['2024-11-25', '2024-12-02', '2024-12-09'].map(at);
const monthly = ['2024-10-01', '2024-11-01', '2024-12-01'].map(at);

test('times in every form LWC uses come back as seconds', () => {
  assert.equal(Sync.toSeconds(at('2024-12-04')), at('2024-12-04'));
  assert.equal(Sync.toSeconds('2024-12-04'), at('2024-12-04'));
  assert.equal(Sync.toSeconds({year: 2024, month: 12, day: 4}), at('2024-12-04'));
  assert.ok(Number.isNaN(Sync.toSeconds(undefined)));
});

test('a moment maps to the same bar, the bar that contains it on a longer interval, and the first bar after it on a shorter one', () => {
  assert.equal(Sync.relation('1d', '1d'), 'same');
  assert.equal(Sync.relation('1d', '1wk'), 'higher');
  assert.equal(Sync.relation('1mo', '1d'), 'lower');
  // Thursday 5 December: the same day, the week of 2 December, the month of December.
  assert.equal(Sync.mapIndex(daily, at('2024-12-05'), 'same'), 3);
  assert.equal(Sync.mapIndex(weekly, at('2024-12-05'), 'higher'), 1);
  assert.equal(Sync.mapIndex(monthly, at('2024-12-05'), 'higher'), 2);
  // The week of 9 December starts on its Monday; December starts on Monday 2 December.
  assert.equal(Sync.mapIndex(daily, at('2024-12-09'), 'lower'), 5);
  assert.equal(Sync.mapIndex(daily, at('2024-12-01'), 'lower'), 0);
  // A Saturday on another stock's daily chart: the Friday before.
  assert.equal(Sync.mapIndex(daily, at('2024-12-07'), 'same'), 4);
  // Nothing to show: before the history on a longer interval, after it on a shorter one.
  assert.equal(Sync.mapIndex(weekly, at('2024-11-01'), 'higher'), -1);
  assert.equal(Sync.mapIndex(daily, at('2024-12-20'), 'lower'), -1);
  assert.equal(Sync.mapIndex([], at('2024-12-05'), 'same'), -1);
});

test('a linked chart takes the same range for the same series, otherwise the right-edge time with its own bar count', () => {
  const source = {times: daily, interval: '1d', range: {from: 2, to: 6}};
  assert.deepEqual(Sync.linkedRange({source, target: {times: daily, interval: '1d', range: {from: 0, to: 9}}, sameSeries: true}),
    {from: 2, to: 6});
  // Right edge Tuesday 10 December: the week of 9 December, keeping 2 weekly bars in view.
  assert.deepEqual(Sync.linkedRange({source, target: {times: weekly, interval: '1wk', range: {from: 0, to: 2}}, sameSeries: false}),
    {from: 0, to: 2});
  // Scrolled 3 bars past the newest daily bar: the weekly chart keeps that margin after its newest bar.
  const pastNewest = {times: daily, interval: '1d', range: {from: 5, to: 12}};
  assert.deepEqual(Sync.linkedRange({source: pastNewest, target: {times: weekly, interval: '1wk', range: {from: 0, to: 1}}, sameSeries: false}),
    {from: 4, to: 5});
  assert.equal(Sync.linkedRange({source: {times: daily, interval: '1d', range: null}, target: {times: weekly}}), null);
});

test('the date-range link shows the same dates on every chart in its own bars', () => {
  assert.deepEqual(Sync.rangeForDates(daily, at('2024-12-09')), {from: 5, to: 12});
  assert.deepEqual(Sync.rangeForDates(weekly, at('2024-12-09')), {from: 2, to: 5});
  assert.deepEqual(Sync.rangeForDates(monthly, null), {from: 0, to: 5});
  assert.deepEqual(Sync.rangeAround(daily, at('2024-12-05'), {from: 0, to: 40}), {from: -17, to: 23});
  assert.equal(Sync.rangeForDates([], 0), null);
  assert.equal(DAY, 86400);
});

test('a chart following replay shows its complete bars, then the unfinished week built from daily bars up to the day', () => {
  assert.equal(Sync.periodStart(at('2024-12-05') + 3600, '1wk'), at('2024-12-02'));
  assert.equal(Sync.periodStart(at('2024-12-08'), '1wk'), at('2024-12-02'), 'Sunday belongs to the week before');
  assert.equal(Sync.periodStart(at('2024-12-05'), '1mo'), at('2024-12-01'));
  assert.equal(Sync.periodStart(at('2024-12-05') + 3600, '1d'), at('2024-12-05'));
  const raw = (iso, open, high, low, close, volume = 10) => ({timestamp: at(iso), openPrice: open, highPrice: high, lowPrice: low, closePrice: close, volume});
  const base = [raw('2024-11-18', 1, 2, 0.5, 1.5), raw('2024-11-25', 1.5, 3, 1, 2)];
  const days = [raw('2024-11-29', 2, 2.2, 1.9, 2.1), raw('2024-12-02', 2.1, 2.5, 2, 2.4), raw('2024-12-03', 2.4, 2.9, 2.3, 2.8),
    raw('2024-12-04', 2.8, 2.85, 1.8, 2.0), raw('2024-12-09', 2.0, 2.1, 1.9, 2.05)];
  // On Wednesday 4 December: the two complete weeks, then Monday to Wednesday as one bar; nothing from 9 December.
  const bars = Sync.followerBars({base, daily: days, interval: '1wk', end: at('2024-12-05')});
  assert.equal(bars.length, 3);
  assert.deepEqual(bars[2], {timestamp: at('2024-12-02'), openPrice: 2.1, highPrice: 2.9, lowPrice: 1.8, closePrice: 2.0, volume: 30});
  // Stepping back to Monday: the unfinished week is Monday alone.
  assert.deepEqual(Sync.followerBars({base, daily: days, interval: '1wk', end: at('2024-12-03')})[2].closePrice, 2.4);
  // A daily chart of another stock takes the daily bars after its own as they are.
  const daily = Sync.followerBars({base: [raw('2024-12-02', 5, 6, 4, 5.5)], daily: days, interval: '1d', end: at('2024-12-05')});
  assert.deepEqual(daily.map(bar => bar.timestamp), [at('2024-12-02'), at('2024-12-03'), at('2024-12-04')]);
  // Never a bar at or after the end, even in the complete bars.
  assert.equal(Sync.followerBars({base, daily: [], interval: '1wk', end: at('2024-11-26')}).length, 2);
  assert.equal(Sync.followerBars({base, daily: [], interval: '1wk', end: at('2024-11-25')}).length, 1);
});
