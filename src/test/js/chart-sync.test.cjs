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
