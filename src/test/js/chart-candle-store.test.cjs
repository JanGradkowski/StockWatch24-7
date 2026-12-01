const {test} = require('node:test');
const assert = require('node:assert/strict');
const CandleStore = require('../../main/resources/static/js/chart-candle-store.js');

const DAY = 86400;
const START = Date.UTC(2026, 0, 5) / 1000;

// Server candles as /api/stocks/{symbol}/candles returns them, oldest first unless shuffled.
function raw(days, {from = 0, close = index => 100 + index} = {}) {
  return Array.from({length: days}, (_, offset) => {
    const index = from + offset;
    return {timestamp: START + index * DAY, openPrice: 99 + index, highPrice: 102 + index,
      lowPrice: 98 + index, closePrice: close(index), volume: 1000 + index};
  });
}

test('a first page becomes the bars, oldest first, with volume to match', () => {
  const store = new CandleStore();
  const page = raw(5).reverse();
  assert.equal(store.replace(page), 5);
  assert.deepEqual(store.bars().map(bar => bar.time), ['2026-01-05', '2026-01-06', '2026-01-07', '2026-01-08', '2026-01-09']);
  assert.deepEqual(store.bars()[0], {time: '2026-01-05', timestamp: START, open: 99, high: 102, low: 98, close: 100});
  assert.deepEqual(store.volume()[0], {time: '2026-01-05', value: 1000, isUp: true});
  assert.equal(store.length, 5);
  assert.equal(store.first().time, '2026-01-05');
  assert.equal(store.last().time, '2026-01-09');
  assert.deepEqual(store.latest, store.last());
  assert.notEqual(store.latest, store.last(), 'latest is a copy');
  assert.equal(page[0].timestamp, START + 4 * DAY, 'the server page is not reordered in place');
});

test('older pages go in front and skip dates already loaded', () => {
  const store = new CandleStore();
  store.replace(raw(5, {from: 10}));
  const before = store.bars();
  assert.equal(store.prepend(raw(12)), 10, 'two of the twelve dates were already there');
  assert.equal(store.length, 15);
  assert.notEqual(store.bars(), before, 'a new array, so consumers can tell the data changed');
  assert.deepEqual(before.map(bar => bar.time).slice(0, 1), ['2026-01-15'], 'the old array is left as it was');
  assert.equal(store.bars()[0].time, '2026-01-05');
  assert.equal(store.volume().length, 15);
  assert.ok(store.bars().every((bar, index) => store.volume()[index].time === bar.time));
});

test('replacing rebuilds the per-date de-duplication, so the same dates load again', () => {
  const store = new CandleStore();
  store.replace(raw(5));
  assert.equal(store.replace(raw(5, {close: index => 200 + index})), 5, 'the new page is not filtered as duplicates');
  assert.equal(store.bars()[0].close, 200);
});

test('two candles on the same UTC date keep the first one', () => {
  const store = new CandleStore();
  const page = raw(2);
  page.push({...page[1], timestamp: page[1].timestamp + 3600, closePrice: 999});
  assert.equal(store.replace(page), 2);
  assert.equal(store.bars()[1].close, 101);
});

test('missing prices fall back to the open, and missing volume to zero', () => {
  const store = new CandleStore();
  store.replace([{timestamp: START, openPrice: 10, highPrice: null, lowPrice: 0, closePrice: undefined}]);
  assert.deepEqual(store.bars()[0], {time: '2026-01-05', timestamp: START, open: 10, high: 10, low: 10, close: 10});
  assert.deepEqual(store.volume()[0], {time: '2026-01-05', value: 0, isUp: true});
});

test('reset starts paging over but keeps the newest candle seen for the price header', () => {
  const store = new CandleStore();
  store.replace(raw(3));
  Object.assign(store, {fetching: true, loadingOlder: true, hasMore: false, cursor: START});
  store.reset();
  assert.deepEqual(store.bars(), []);
  assert.deepEqual(store.volume(), []);
  assert.equal(store.first(), null);
  assert.equal(store.last(), null);
  assert.deepEqual([store.fetching, store.loadingOlder, store.hasMore, store.cursor], [false, false, true, null]);
  assert.equal(store.latest.time, '2026-01-07');
  assert.equal(store.replace(raw(3)), 3, 'dates load again after a reset');
});

test('a new store has no bars and expects history', () => {
  const store = new CandleStore();
  assert.equal(store.length, 0);
  assert.equal(store.latest, null);
  assert.equal(store.hasMore, true);
  assert.equal(CandleStore.utcDay(START + DAY - 1), '2026-01-05');
});
