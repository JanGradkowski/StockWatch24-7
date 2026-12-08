const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const Replay = require('../../main/resources/static/js/chart-replay.js');

const DAY = 86400;
const cutTable = JSON.parse(fs.readFileSync(path.join(__dirname, '../resources/replay-fixtures/replay-cutoffs.json'), 'utf8'));

test('the cut rule matches the table the server is checked against', () => {
  assert.ok(cutTable.cases.length >= 14);
  for (const row of cutTable.cases) {
    for (const interval of ['1d', '1wk', '1mo']) {
      assert.equal(Replay.isoDate(Replay.cutoff(interval, row.asOf)), row.cutoffs[interval], `${row.asOf} (${row.note}) ${interval}`);
    }
  }
  assert.throws(() => Replay.cutoff('15min', '2024-03-13'), /Daily, weekly or monthly/);
  assert.throws(() => Replay.cutoff('1d', '2024-02-30'), /Invalid replay date/);
});

test('dates are strict ISO calendar days and bars complete at the end of their period', () => {
  assert.equal(Replay.dayStart('2024-02-29'), Date.UTC(2024, 1, 29) / 1000);
  for (const invalid of ['2023-02-29', '2024-1-05', '20240105', '', null, '2024-01-05T00:00']) {
    assert.ok(Number.isNaN(Replay.dayStart(invalid)), String(invalid));
  }
  assert.equal(Replay.periodEnd(Replay.dayStart('2024-03-13'), '1d'), '2024-03-13');
  assert.equal(Replay.periodEnd(Replay.dayStart('2024-03-11'), '1wk'), '2024-03-17');
  assert.equal(Replay.periodEnd(Replay.dayStart('2024-02-01'), '1mo'), '2024-02-29');
  assert.equal(Replay.addDays('2024-02-28', 2), '2024-03-01');
});

test('Shift and the arrow keys step and play, except while typing, in dialogs or on resize handles', () => {
  const plain = {closest: () => null};
  const field = {closest: selector => (selector.includes('input') ? {} : null)};
  const key = (k, extra = {}) => ({key: k, shiftKey: true, target: plain, ...extra});
  assert.equal(Replay.keyAction(key('ArrowRight')), 'next');
  assert.equal(Replay.keyAction(key('ArrowLeft')), 'previous');
  assert.equal(Replay.keyAction(key('ArrowDown')), 'toggle');
  assert.equal(Replay.keyAction(key('ArrowRight', {shiftKey: false})), null);
  assert.equal(Replay.keyAction(key('ArrowRight', {ctrlKey: true})), null);
  assert.equal(Replay.keyAction(key('ArrowRight', {target: field})), null);
  assert.equal(Replay.keyAction({key: 'Escape', shiftKey: false, target: plain}), 'cancel');
  assert.equal(Replay.keyAction(key('a')), null);
});

// ---- a controller over a synthetic daily history, with fake timers and a fake reveal endpoint ----

function weekdays(from, to) {
  const bars = [];
  for (let time = Replay.dayStart(from); time <= Replay.dayStart(to); time += DAY) {
    const weekday = new Date(time * 1000).getUTCDay();
    if (weekday === 0 || weekday === 6) continue;
    bars.push({timestamp: time, openPrice: 100, highPrice: 101, lowPrice: 99, closePrice: 100 + bars.length, volume: 1000});
  }
  return bars;
}

function harness({latestDay = '2024-12-31', failReveal = () => false, load = null} = {}) {
  const history = weekdays('2023-01-02', latestDay);
  const timers = [];
  let now = 0;
  const requests = [];
  const drawn = [];
  const recalculations = [];
  const changes = [];
  const controller = new Replay.ReplayController({
    interval: '1d',
    latestDay,
    clock: () => now,
    setTimer(fn, ms) {
      const timer = {at: now + ms, fn, id: timers.length + 1};
      timers.push(timer);
      return timer.id;
    },
    clearTimer(id) {
      const timer = timers.find(entry => entry.id === id);
      if (timer) timer.cancelled = true;
    },
    load: async day => {
      requests.push({load: day});
      if (load) await load(day);
    },
    async reveal({asOf, until}) {
      requests.push({asOf, until});
      if (failReveal(requests.length)) throw new Error('offline');
      // As ReplayService.reveal: bars with cutoff(asOf) <= ts < cutoff(until), at most 60.
      const start = Replay.cutoff('1d', asOf);
      const end = Replay.cutoff('1d', until);
      const found = history.filter(bar => bar.timestamp >= start && bar.timestamp < end);
      const bars = found.slice(0, 60);
      const through = bars.length ? [until, Replay.periodEnd(bars[bars.length - 1].timestamp, '1d')].sort()[0] : until;
      return {symbol: 'AAPL', interval: '1d', through, truncated: found.length > 60, bars, nonCausal: ['fractals'],
        indicators: [{id: 'rsi', series: [{key: 'value', points: bars.map(bar => ({timestamp: bar.timestamp, value: bar.closePrice / 2}))}], markers: []}]};
    },
    view: {
      append(step) {
        drawn.push(step.bar.timestamp);
        return {price: 1, volume: 1, 'rsi.value': step.indicators[0].series[0].points.length};
      },
      remove(counts) {
        assert.deepEqual(counts, {price: 1, volume: 1, 'rsi.value': 1});
        drawn.pop();
      }
    },
    recalculate: async day => { recalculations.push({day, at: now}); },
    onChange: snapshot => changes.push(snapshot)
  });
  async function flush() {
    for (let round = 0; round < 20; round++) await new Promise(resolve => setImmediate(resolve));
  }
  async function advance(ms) {
    const target = now + ms;
    for (;;) {
      const due = timers.filter(timer => !timer.cancelled && !timer.done && timer.at <= target).sort((a, b) => a.at - b.at)[0];
      if (!due) break;
      now = Math.max(now, due.at);
      due.done = true;
      due.fn();
      await flush();
    }
    now = target;
    await flush();
  }
  return {controller, requests, drawn, recalculations, changes, flush, advance, history};
}

test('starting loads the chart as of D and fills the buffer with the bars after it', async () => {
  const {controller, requests, flush} = harness();
  controller.select();
  assert.equal(controller.state, 'selecting');
  await controller.start('2024-03-13');
  await flush();
  assert.equal(controller.state, 'paused');
  assert.equal(controller.day, '2024-03-13');
  assert.deepEqual(requests[0], {load: '2024-03-13'});
  assert.equal(requests[1].asOf, '2024-03-13');
  assert.ok(requests[1].until > '2024-03-13' && requests[1].until <= '2024-12-31');
  assert.ok(controller.buffer.length >= Replay.REFILL_BELOW, `buffered ${controller.buffer.length}`);
  assert.ok(controller.buffer.length <= Replay.BUFFER_BARS + Replay.REFILL_BELOW);
  assert.ok(controller.buffer.every(step => step.bar.timestamp >= Replay.cutoff('1d', '2024-03-13')));
});

test('a step reveals one bar and moves D; a step back pops exactly what it drew', async () => {
  const {controller, drawn, flush} = harness();
  await controller.start('2024-03-13');
  await flush();
  assert.equal(controller.next(), true);
  assert.equal(controller.day, '2024-03-14');
  assert.deepEqual(drawn, [Replay.dayStart('2024-03-14')]);
  controller.next();
  controller.next();
  assert.equal(controller.day, '2024-03-18', 'the weekend is skipped');
  assert.equal(controller.previous(), true);
  assert.equal(controller.day, '2024-03-15');
  assert.deepEqual(drawn, [Replay.dayStart('2024-03-14'), Replay.dayStart('2024-03-15')]);
  controller.previous();
  controller.previous();
  assert.equal(controller.day, '2024-03-13');
  assert.equal(controller.previous(), false, 'nothing before the start day');
  assert.deepEqual(drawn, []);
  assert.equal(controller.buffer[0].bar.timestamp, Replay.dayStart('2024-03-14'), 'popped bars return to the buffer');
});

test('playing at 5 candles per second reveals five a second, several at once after a slow frame', async () => {
  const {controller, drawn, flush, advance} = harness();
  await controller.start('2024-03-13');
  await flush();
  controller.setSpeed(5);
  controller.play();
  assert.equal(controller.state, 'playing');
  await advance(1000);
  assert.equal(drawn.length, 5);
  // A frame that comes 600 ms late reveals the three bars due in it together.
  controller.pause();
  const before = drawn.length;
  controller.play();
  controller.playTimer = null; // the scheduled tick is lost (a long task)
  await advance(600);
  controller.tick();
  await flush();
  assert.equal(drawn.length - before, 3);
  controller.pause();
  assert.equal(controller.state, 'paused');
  controller.setSpeed(4);
  assert.equal(controller.speed, 5, 'only the offered speeds');
});

test('the buffer refills from where the last response reached, and play continues across refills', async () => {
  const {controller, requests, drawn, flush, advance} = harness();
  await controller.start('2023-06-01');
  await flush();
  controller.setSpeed(10);
  controller.play();
  await advance(15_000);
  assert.ok(drawn.length >= 140, `revealed ${drawn.length}`);
  const reveals = requests.filter(request => 'asOf' in request);
  assert.ok(reveals.length >= 3);
  for (let index = 1; index < reveals.length; index++) {
    assert.ok(reveals[index].asOf > reveals[index - 1].asOf, 'each request starts where the previous reached');
  }
  // Revealed bars are consecutive trading days: nothing skipped, nothing twice.
  for (let index = 1; index < drawn.length; index++) assert.ok(drawn[index] > drawn[index - 1]);
  assert.equal(new Set(drawn).size, drawn.length);
});

test('the newest completed candle ends the replay; stepping back resumes it', async () => {
  const {controller, flush, advance} = harness({latestDay: '2024-03-20'});
  await controller.start('2024-03-13');
  await flush();
  controller.setSpeed(10);
  controller.play();
  await advance(3000);
  assert.equal(controller.state, 'ended');
  assert.equal(controller.day, '2024-03-20');
  assert.equal(controller.next(), false);
  controller.previous();
  assert.equal(controller.state, 'paused');
  assert.equal(controller.day, '2024-03-19');
});

test('a failed refill shows Retry only once the buffer is empty, and Retry fetches again', async () => {
  const {controller, requests, flush} = harness({failReveal: count => count === 2});
  await controller.start('2024-03-13');
  await flush();
  assert.equal(controller.state, 'paused', 'no bars yet, but no step was asked for either');
  assert.equal(controller.next(), false);
  await flush();
  assert.equal(controller.state, 'error');
  assert.equal(controller.error, 'reveal');
  await controller.retry();
  await flush();
  assert.equal(controller.state, 'paused');
  assert.ok(controller.buffer.length > 0);
  assert.equal(requests.filter(request => 'asOf' in request).length, 2);
  assert.equal(controller.next(), true);
});

test('non-causal indicators are recalculated at most every 2 s, on the trailing edge, for the latest D', async () => {
  const {controller, recalculations, flush, advance} = harness();
  await controller.start('2024-03-13');
  await flush();
  for (let step = 0; step < 5; step++) {
    controller.next();
    await advance(300);
  }
  await advance(5000);
  assert.ok(recalculations.length >= 1 && recalculations.length <= 2, JSON.stringify(recalculations));
  assert.equal(recalculations[recalculations.length - 1].day, controller.day);
  for (let index = 1; index < recalculations.length; index++) {
    assert.ok(recalculations[index].at - recalculations[index - 1].at >= Replay.RECALCULATE_EVERY_MS);
  }
});

test('exiting stops play and ignores responses that arrive afterwards', async () => {
  const {controller, drawn, flush, advance} = harness();
  await controller.start('2024-03-13');
  await flush();
  controller.play();
  await advance(1000);
  controller.exit();
  const shown = drawn.length;
  await advance(5000);
  assert.equal(controller.state, 'off');
  assert.equal(drawn.length, shown);
  assert.equal(controller.buffer.length, 0);
});

test('a later start supersedes one still loading, even on the same day (another interval, Retry)', async () => {
  const pending = [];
  const {controller, flush} = harness({load: () => new Promise(resolve => pending.push(resolve))});
  const first = controller.start('2024-03-13');
  const second = controller.start('2024-03-13');
  pending[0]();
  await first;
  await flush();
  assert.equal(controller.state, 'loading', 'the first start does not end the second while its chart loads');
  pending[1]();
  await second;
  await flush();
  assert.equal(controller.state, 'paused');
});

test('changed indicators fetch the buffer again from D, but not after a failed load', async () => {
  let fail = true;
  const {controller, requests, flush} = harness({load: async () => { if (fail) throw new Error('HTTP 400'); }});
  await controller.start('2024-03-13');
  await flush();
  assert.equal(controller.state, 'error');
  const before = requests.length;
  await controller.rebuffer();
  await flush();
  assert.equal(controller.state, 'error', 'still the load error: there is no chart as of D to go on from');
  assert.equal(requests.length, before, 'nothing is revealed');
  fail = false;
  await controller.retry();
  await flush();
  assert.equal(controller.state, 'paused');
  controller.next();
  controller.next();
  const fetched = requests.length;
  await controller.rebuffer();
  await flush();
  assert.deepEqual({asOf: requests[fetched].asOf}, {asOf: controller.day}, 'the buffer is fetched again from D');
  assert.ok(controller.buffer.every(step => step.day > controller.day));
});

test('a late answer catches up only along the steps made from its own day', async () => {
  const {controller, flush} = harness();
  await controller.start('2024-03-11');
  await flush();
  controller.next();
  controller.next();
  assert.deepEqual(controller.stepsAfter('2024-03-11').map(step => step.day), ['2024-03-12', '2024-03-13']);
  assert.deepEqual(controller.stepsAfter('2024-03-12').map(step => step.day), ['2024-03-13']);
  await controller.start('2024-03-20');
  await flush();
  controller.next();
  assert.deepEqual(controller.stepsAfter('2024-03-11'), [], 'asked before the jump: its values stay as of their day');
  assert.deepEqual(controller.stepsAfter('2024-03-20').map(step => step.day), ['2024-03-21']);
});
