// Candle replay (docs/charting-multichart-replay-sharing-plan.md §2.4, §8): the chart stands at the end of a past
// day D and steps forward one candle at a time. This file holds the page-independent part: the cut rule shared with
// the server, the state machine, the buffer of bars fetched ahead with `POST /api/replay/reveal`, the per-step counts
// a step back pops, the play pacing and the throttled recalculation of non-causal indicators. The page supplies
// the chart adapter (`view`) and the requests.
(function (root) {
  'use strict';

  const DAY = 86400;
  const SPEEDS = [1, 2, 3, 5, 10];
  // Bars kept ahead of the chart: enough for 3 s of play at 10 per second, and one reveal response's worth.
  const BUFFER_BARS = 60;
  const REFILL_BELOW = 30;
  // Non-causal indicators are recalculated as of D at most this often, on the trailing edge (R15, N6).
  const RECALCULATE_EVERY_MS = 2000;

  function isoDate(seconds) {
    const date = new Date(seconds * 1000);
    return `${date.getUTCFullYear()}-${String(date.getUTCMonth() + 1).padStart(2, '0')}-${String(date.getUTCDate()).padStart(2, '0')}`;
  }

  // Midnight UTC of an ISO date, in seconds; NaN for anything that isn't one.
  function dayStart(iso) {
    const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(String(iso || ''));
    if (!match) return NaN;
    const seconds = Date.UTC(Number(match[1]), Number(match[2]) - 1, Number(match[3])) / 1000;
    return isoDate(seconds) === iso ? seconds : NaN;
  }

  function addDays(iso, days) {
    return isoDate(dayStart(iso) + days * DAY);
  }

  // cutoff(interval, D) = firstIncompleteCandleTimestamp(interval, D + 1): bars with a timestamp before it were complete
  // at the end of D. The same table checks this and CandleCompletionService (replay-fixtures/replay-cutoffs.json).
  function cutoff(interval, iso) {
    const next = dayStart(iso) + DAY;
    if (!Number.isFinite(next)) throw new Error('Invalid replay date.');
    const date = new Date(next * 1000);
    if (interval === '1d') return next;
    if (interval === '1wk') {
      const weekday = date.getUTCDay(); // 0 Sunday … 6 Saturday
      // On a weekend the week just ended is complete, so the forming week is the next one.
      const toMonday = weekday === 6 ? 2 : weekday === 0 ? 1 : 1 - weekday;
      return next + toMonday * DAY;
    }
    if (interval === '1mo') return Date.UTC(date.getUTCFullYear(), date.getUTCMonth(), 1) / 1000;
    throw new Error('Daily, weekly or monthly candles only.');
  }

  // The last day of the period a bar opens; the bar is complete at the end of it (as ReplayService.periodEnd).
  function periodEnd(timestamp, interval) {
    if (interval === '1wk') return isoDate(timestamp + 6 * DAY);
    if (interval === '1mo') {
      const date = new Date(timestamp * 1000);
      return isoDate(Date.UTC(date.getUTCFullYear(), date.getUTCMonth() + 1, 1) / 1000 - DAY);
    }
    return isoDate(timestamp);
  }

  // Calendar days that hold about `bars` candles of an interval, with room for holidays.
  function spanDays(interval, bars) {
    if (interval === '1wk') return bars * 7;
    if (interval === '1mo') return bars * 31;
    return Math.ceil(bars * 7 / 5) + 4;
  }

  // What a key press asks of the replay, or null. Typing, dialogs and resize handles keep their keys.
  function keyAction(event) {
    if (!event || event.altKey || event.ctrlKey || event.metaKey) return null;
    const target = event.target;
    if (target && typeof target.closest === 'function'
        && target.closest('input, textarea, select, [contenteditable=""], [contenteditable="true"], [role="dialog"], dialog, [role="separator"]')) {
      return null;
    }
    if (event.key === 'Escape' && !event.shiftKey) return 'cancel';
    if (!event.shiftKey) return null;
    if (event.key === 'ArrowRight') return 'next';
    if (event.key === 'ArrowLeft') return 'previous';
    if (event.key === 'ArrowDown') return 'toggle';
    return null;
  }

  /**
   * One replay of one chart. States: off → selecting → loading → paused ⇄ playing → ended; error (retry) from loading
   * or when the buffer runs dry and its refill fails.
   *
   * options:
   * - interval: '1d' | '1wk' | '1mo'
   * - latestDay: the newest day a replay may stand on (yesterday), ISO
   * - load(D): reloads the chart as of D (candles, splits, indicators); resolves when drawn
   * - reveal({asOf, until}): resolves to one RevealedSlot ({bars, indicators, nonCausal, through, truncated})
   * - view: {append(step) → counts, remove(counts, D)}: draws a step and undoes exactly what it drew (D: the day after)
   * - recalculate(D): recalculates the non-causal indicators as of D
   * - needsRecalculation(): optional; true while some values do not stand on D yet (late answers, a step back)
   * - onChange(snapshot), clock(), setTimer(fn, ms), clearTimer(id)
   */
  class ReplayController {
    constructor(options) {
      this.options = options;
      this.interval = options.interval;
      this.clock = options.clock || (() => Date.now());
      this.setTimer = options.setTimer || ((fn, ms) => setTimeout(fn, ms));
      this.clearTimer = options.clearTimer || (id => clearTimeout(id));
      this.state = 'off';
      this.speed = 1;
      this.day = null;
      this.reset();
    }

    reset() {
      this.buffer = [];
      this.history = [];
      this.fetchedThrough = null;
      this.exhausted = false;
      this.refilling = null;
      this.refillError = null;
      this.waiting = false;
      this.error = null;
      this.startDay = null;
      // A new start or a new buffer: answers to older requests are dropped.
      this.generation = (this.generation || 0) + 1;
      this.nonCausal = [];
      this.cancelTimers();
      this.recalculation = {lastAt: -Infinity, timer: null, running: false, pending: false};
    }

    cancelTimers() {
      if (this.playTimer != null) this.clearTimer(this.playTimer);
      this.playTimer = null;
      if (this.recalculation && this.recalculation.timer != null) this.clearTimer(this.recalculation.timer);
      if (this.recalculation) this.recalculation.timer = null;
    }

    snapshot() {
      return {state: this.state, day: this.day, speed: this.speed, startDay: this.startDay, buffered: this.buffer.length,
        canStepBack: this.history.length > 0, error: this.error, nonCausal: [...this.nonCausal]};
    }

    emit() {
      if (typeof this.options.onChange === 'function') this.options.onChange(this.snapshot());
    }

    set(state) {
      this.state = state;
      this.emit();
    }

    select() {
      if (this.state !== 'off') return;
      this.set('selecting');
    }

    cancel() {
      if (this.state === 'selecting') this.set('off');
    }

    // Starts (or jumps to) day D: the chart reloads as of D and the buffer fills with the bars after it.
    async start(day) {
      if (!Number.isFinite(dayStart(day))) throw new Error('Invalid replay date.');
      if (day > this.options.latestDay) day = this.options.latestDay;
      this.reset();
      // A later start (another interval, Retry, a jump, even to the same day) or an exit supersedes this one.
      const generation = this.generation;
      this.day = day;
      this.startDay = day;
      this.set('loading');
      try {
        await this.options.load(day);
        if (generation !== this.generation) return;
        this.fetchedThrough = day;
        await this.refill();
        if (generation !== this.generation || this.state !== 'loading') return;
        this.set(this.buffer.length || !this.exhausted ? 'paused' : 'ended');
      } catch (failure) {
        if (generation !== this.generation) return;
        this.error = 'load';
        this.set('error');
      }
    }

    async retry() {
      if (this.state !== 'error') return;
      if (this.error === 'load') return this.start(this.startDay);
      this.error = null;
      this.refillError = null;
      this.set('paused');
      await this.refill();
    }

    exit() {
      if (this.state === 'off') return;
      this.reset();
      this.day = null;
      this.set('off');
    }

    // The indicators changed: bars fetched ahead carry the old set's values, so they are fetched again from D. After a
    // failed load there is no chart as of D to go on from: Retry or another day loads it.
    rebuffer() {
      if (!['paused', 'playing', 'ended', 'error'].includes(this.state) || this.error === 'load') return Promise.resolve();
      this.stopPlaying();
      this.generation++;
      this.refilling = null;
      this.refillError = null;
      this.buffer = [];
      this.exhausted = false;
      this.fetchedThrough = this.day;
      if (this.state === 'error') this.state = 'paused';
      this.error = null;
      this.emit();
      this.scheduleRecalculation();
      return this.refill();
    }

    // The steps revealed after `day`, oldest first: what a late answer calculated as of `day` has not seen. Empty when
    // the chart did not step on from `day` since it last loaded (the answer was asked for before a jump).
    stepsAfter(day) {
      const from = this.history.findIndex(record => record.day === day);
      return from < 0 ? [] : this.history.slice(from).map(record => record.step);
    }

    // Fetches the next bars when the buffer runs low. One request at a time; the server caps it at 60 bars and says
    // through which day it computed them, where the next request starts.
    refill() {
      if (this.refilling) return this.refilling;
      if (this.exhausted || this.buffer.length >= REFILL_BELOW || this.fetchedThrough == null) return Promise.resolve();
      const asOf = this.fetchedThrough;
      if (asOf >= this.options.latestDay) {
        this.exhausted = true;
        return Promise.resolve();
      }
      const wanted = Math.max(1, BUFFER_BARS - this.buffer.length);
      const until = [addDays(asOf, spanDays(this.interval, wanted)), this.options.latestDay].sort()[0];
      const generation = this.generation;
      this.refilling = Promise.resolve(this.options.reveal({asOf, until})).then(slot => {
        if (generation !== this.generation || this.state === 'off') return;
        this.refillError = null;
        this.nonCausal = Array.isArray(slot.nonCausal) ? slot.nonCausal : [];
        this.buffer.push(...steps(slot));
        this.fetchedThrough = slot.through || until;
        if (!slot.truncated && this.fetchedThrough >= this.options.latestDay) this.exhausted = true;
      }, failure => {
        if (generation !== this.generation) return;
        this.refillError = failure || new Error('reveal failed');
      }).finally(() => {
        if (generation === this.generation) this.refilling = null;
      }).then(() => {
        if (generation !== this.generation || this.state === 'off') return;
        // A request that brought no bars (a holiday stretch) moves the start on; ask again.
        if (!this.refillError && this.buffer.length < REFILL_BELOW && !this.exhausted && this.fetchedThrough > asOf) {
          return this.refill();
        }
        if (this.refillError && !this.buffer.length && (this.state === 'playing' || this.waiting)) {
          this.waiting = false;
          this.stopPlaying();
          this.error = 'reveal';
          this.set('error');
        } else if (this.waiting && this.buffer.length) {
          this.waiting = false;
          if (this.state === 'paused') this.next();
        } else if (!this.buffer.length && this.exhausted && (this.state === 'playing' || this.state === 'paused')) {
          this.stopPlaying();
          this.set('ended');
        }
        this.emit();
      });
      return this.refilling;
    }

    // Reveals the next bar. Returns false when none is buffered yet (a refill is under way) or the end is reached.
    next() {
      if (this.state !== 'paused' && this.state !== 'playing' && this.state !== 'ended') return false;
      if (!this.buffer.length) {
        if (this.exhausted) {
          this.stopPlaying();
          if (this.state !== 'ended') this.set('ended');
          return false;
        }
        if (this.refillError && this.state !== 'playing') {
          this.error = 'reveal';
          this.set('error');
          return false;
        }
        this.waiting = this.state === 'paused';
        this.refill();
        return false;
      }
      this.reveal(1);
      return true;
    }

    // Draws up to `count` buffered bars in one go and moves D to the day the last of them completed.
    reveal(count) {
      const steps = this.buffer.splice(0, Math.min(count, this.buffer.length));
      steps.forEach(step => {
        const counts = this.options.view.append(step);
        this.history.push({step, counts, day: this.day});
        this.day = step.day;
      });
      if (steps.length) {
        if (this.state === 'ended') this.state = 'paused';
        this.scheduleRecalculation();
        this.refill();
        this.emit();
      }
      return steps.length;
    }

    // Undoes the newest step, popping exactly what it drew; the bar goes back to the front of the buffer.
    previous() {
      if (!this.history.length || this.state === 'off' || this.state === 'selecting' || this.state === 'loading') return false;
      if (this.state === 'playing') this.pause();
      const record = this.history.pop();
      this.options.view.remove(record.counts, record.day);
      this.buffer.unshift(record.step);
      this.day = record.day;
      if (this.state === 'ended' || this.state === 'error') this.state = 'paused';
      this.scheduleRecalculation();
      this.emit();
      return true;
    }

    play() {
      if (this.state !== 'paused') return;
      this.set('playing');
      this.lastStepAt = this.clock();
      this.tick();
    }

    pause() {
      if (this.state !== 'playing') return;
      this.stopPlaying();
      this.set('paused');
    }

    toggle() {
      if (this.state === 'playing') this.pause();
      else if (this.state === 'paused') this.play();
    }

    stopPlaying() {
      if (this.playTimer != null) this.clearTimer(this.playTimer);
      this.playTimer = null;
      if (this.state === 'playing') this.state = 'paused';
    }

    setSpeed(speed) {
      if (!SPEEDS.includes(speed)) return;
      this.speed = speed;
      if (this.state === 'playing') this.lastStepAt = this.clock();
      this.emit();
    }

    // Reveals every bar due since the last step. A slow frame reveals several bars at once instead of falling behind.
    tick() {
      this.playTimer = null;
      if (this.state !== 'playing') return;
      const now = this.clock();
      const due = Math.floor((now - this.lastStepAt) * this.speed / 1000);
      if (due > 0) {
        const shown = this.reveal(Math.min(due, BUFFER_BARS));
        if (shown) this.lastStepAt += shown * 1000 / this.speed;
        if (shown < due) {
          // Nothing more buffered: wait for the refill (or stop at the end) without banking the missed time.
          this.lastStepAt = now;
          if (!this.buffer.length && this.exhausted) {
            this.stopPlaying();
            this.set('ended');
            return;
          }
          if (!this.buffer.length && this.refillError) {
            this.stopPlaying();
            this.error = 'reveal';
            this.set('error');
            return;
          }
          this.refill();
        }
      }
      const wait = Math.max(0, this.lastStepAt + 1000 / this.speed - this.clock());
      this.playTimer = this.setTimer(() => this.tick(), wait);
    }

    // At most one recalculation every 2 s, sent on the trailing edge for the D current at that moment.
    scheduleRecalculation() {
      if (typeof this.options.recalculate !== 'function') return;
      if (!this.nonCausal.length && !(typeof this.options.needsRecalculation === 'function' && this.options.needsRecalculation())) return;
      const recalculation = this.recalculation;
      recalculation.pending = true;
      if (recalculation.timer != null || recalculation.running) return;
      const wait = Math.max(0, recalculation.lastAt + RECALCULATE_EVERY_MS - this.clock());
      recalculation.timer = this.setTimer(() => this.runRecalculation(), Math.max(wait, 0));
    }

    runRecalculation() {
      const recalculation = this.recalculation;
      recalculation.timer = null;
      if (!recalculation.pending || this.state === 'off') return;
      recalculation.pending = false;
      recalculation.running = true;
      recalculation.lastAt = this.clock();
      const generation = this.startDay;
      Promise.resolve().then(() => this.options.recalculate(this.day)).catch(() => {}).finally(() => {
        if (generation !== this.startDay || this.recalculation !== recalculation) return;
        recalculation.running = false;
        if (recalculation.pending) {
          const wait = Math.max(0, recalculation.lastAt + RECALCULATE_EVERY_MS - this.clock());
          recalculation.timer = this.setTimer(() => this.runRecalculation(), wait);
        }
      });
    }
  }

  // The bars of a reveal response as steps: each bar with the causal indicator points and markers at its time.
  function steps(slot) {
    const bars = Array.isArray(slot && slot.bars) ? slot.bars : [];
    const interval = slot && slot.interval;
    return bars.map(bar => {
      const time = bar.timestamp;
      const indicators = (slot.indicators || []).map(indicator => ({
        id: indicator.id,
        series: (indicator.series || []).map(series => ({key: series.key,
          points: (series.points || []).filter(point => point.timestamp === time)})),
        markers: (indicator.markers || []).filter(marker => marker.timestamp === time)
      }));
      return {bar, day: periodEnd(time, interval), indicators};
    });
  }

  const Replay = {SPEEDS, BUFFER_BARS, REFILL_BELOW, RECALCULATE_EVERY_MS, isoDate, dayStart, addDays, cutoff, periodEnd,
    spanDays, keyAction, steps, ReplayController};

  if (typeof module !== 'undefined' && module.exports) module.exports = Replay;
  else root.StockWatchReplay = Replay;
})(typeof window === 'undefined' ? globalThis : window);
