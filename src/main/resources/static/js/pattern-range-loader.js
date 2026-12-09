(function (root) {
  'use strict';

  /** Waits `ms`, or rejects with an AbortError as soon as `signal` aborts. */
  function pause(ms, signal) {
    return new Promise((resolve, reject) => {
      const aborted = () => {
        clearTimeout(timer);
        reject(signal.reason instanceof Error ? signal.reason : new DOMException('Aborted', 'AbortError'));
      };
      const timer = setTimeout(() => {
        signal?.removeEventListener('abort', aborted);
        resolve();
      }, ms);
      if (signal?.aborted) aborted();
      else signal?.addEventListener('abort', aborted, {once: true});
    });
  }

  class PatternRangeLoader {
    /**
     * `wait(ms, signal)` paces the polls of a candle replay scan (tests pass their own clock). A chunk as of a replay
     * day is answered 202 while the server's scan runs; the loader asks again every 2 s until it is there
     * (docs/charting-multichart-replay-sharing-plan.md §4.1).
     */
    constructor(ticker, request = (...args) => fetch(...args), {wait = pause, pollMs = 2000} = {}) {
      this.ticker = ticker;
      this.request = request;
      this.wait = wait;
      this.pollMs = pollMs;
      this.cache = new Map();
      this.pending = new Map();
    }

    ranges(interval, from, to) {
      const span = ({'1d': 128, '1wk': 448, '1mo': 992}[interval] || 128) * 86400;
      const ranges = [];
      for (let start = Math.floor(from / span) * span; start <= to; start += span) {
        ranges.push({from: Math.max(1, start), to: start + span - 1});
      }
      return ranges;
    }

    cancel(family) {
      for (const [key, entry] of this.pending) {
        if (!family || entry.family === family) {
          entry.controller.abort();
          this.pending.delete(key);
        }
      }
    }

    reset() {
      this.cancel();
      this.cache.clear();
    }

    /**
     * The family's items over `range`. With `asOf` (a candle replay day) every chunk is asked as of that day and keyed
     * by it; `onAnalysing` is called while the server is still scanning.
     */
    async load(family, interval, range, {asOf = null, onAnalysing = null} = {}) {
      if (!range) return {};
      const definitions = {
        candles: ['candlestick-patterns/history/range', 'signals'],
        waves: ['elliott-waves/history/range', 'structures'],
        candidates: ['elliott-waves/candidates/range', 'candidates'],
        harmonics: ['harmonic-formations/history/range', 'formations']
      };
      const [path, field] = definitions[family];
      const chunks = this.ranges(interval, range.from, range.to);
      const day = asOf ? `@${asOf}` : '';
      const keyOf = chunk => `${family}:${interval}${day}:${chunk.from}:${chunk.to}`;
      const keys = new Set(chunks.map(keyOf));
      for (const [key, entry] of this.pending) {
        if (entry.family === family && !keys.has(key)) {
          entry.controller.abort();
          this.pending.delete(key);
        }
      }
      const pages = await Promise.all(chunks.map(chunk => {
        const key = keyOf(chunk);
        const saved = this.cache.get(key);
        // A result as of a replay day never changes; a live one is kept for a minute.
        if (saved && (asOf || Date.now() - saved.at < 60000)) return saved.data;
        const pending = this.pending.get(key);
        if (pending) return pending.promise;
        const controller = new AbortController();
        const entry = {family, controller};
        const url = `/api/stocks/${this.ticker}/${path}?interval=${encodeURIComponent(interval)}`
          + `&from=${chunk.from}&to=${chunk.to}` + (asOf ? `&asOf=${encodeURIComponent(asOf)}` : '');
        const fetchSettled = async () => {
          // A replay scan is asked about again every 2 s; a busy poll bucket (429) waits longer, a few times.
          for (let limited = 0; ;) {
            const response = await this.request(url, {signal: controller.signal, cache: 'no-store'});
            if (!asOf || (response.status !== 202 && (response.status !== 429 || limited >= 5))) return response;
            if (response.status === 429) limited += 1;
            else onAnalysing?.();
            await this.wait(response.status === 429 ? this.pollMs * 3 : this.pollMs, controller.signal);
          }
        };
        entry.promise = fetchSettled()
          .then(async response => {
            if (!response.ok) throw new Error('Pattern range could not be loaded');
            const data = await response.json();
            if (!controller.signal.aborted) {
              this.cache.delete(key);
              this.cache.set(key, {data, at: Date.now()});
              while (this.cache.size > 96) this.cache.delete(this.cache.keys().next().value);
            }
            return data;
          }).finally(() => {
            if (this.pending.get(key) === entry) this.pending.delete(key);
          });
        this.pending.set(key, entry);
        return entry.promise;
      }));
      const unique = new Map();
      for (const page of pages) for (const item of page[field] || []) {
        const points = item.points || [];
        const start = Number(item.signalTimestamp ?? points[0]?.timestamp);
        const end = Number(item.signalTimestamp ?? points[points.length - 1]?.timestamp);
        if (end < range.from || start > range.to) continue;
        const key = item.structureId || JSON.stringify([item.pattern, item.tradeSignal, item.direction,
          item.structureLabel, item.signalTimestamp, points]);
        unique.set(key, item);
      }
      return {...pages[0], [field]: [...unique.values()],
        completedCandlesLoaded: pages.reduce((count, page) => count + (page.completedCandlesLoaded || 0), 0)};
    }
  }

  PatternRangeLoader.pause = pause;
  if (typeof module !== 'undefined' && module.exports) module.exports = PatternRangeLoader;
  else root.PatternRangeLoader = PatternRangeLoader;
})(typeof window === 'undefined' ? globalThis : window);
