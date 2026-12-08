// One chart's candles: the loaded bars and volume, their per-day de-duplication and the history paging state.
// Every part of a chart reads bars through bars(), so candle replay can later limit what all of them see at once.
(function (root) {
  'use strict';

  // "2026-11-30" for a candle's UTC day. Daily, weekly and monthly candles have one bar per date.
  function utcDay(timestamp) {
    const date = new Date(timestamp * 1000);
    return `${date.getUTCFullYear()}-${String(date.getUTCMonth() + 1).padStart(2, '0')}-${String(date.getUTCDate()).padStart(2, '0')}`;
  }

  // A server candle as the chart draws it. Missing prices fall back to the open, as a provider may omit them.
  function normalise(raw) {
    const time = utcDay(raw.timestamp);
    const open = raw.openPrice || 0;
    const high = raw.highPrice || open;
    const low = raw.lowPrice || open;
    const close = raw.closePrice || open;
    return {
      candle: {time, timestamp: raw.timestamp, open, high, low, close},
      volume: {time, value: raw.volume || 0, isUp: close >= open}
    };
  }

  class CandleStore {
    constructor() {
      this.reset();
    }

    // Empties the store for another interval. Paging starts over: there may be history to load again. `latest`, the
    // newest candle seen, stays until a new page replaces it, so the price header keeps a value if a load fails.
    reset() {
      this.candles = [];
      this.volumes = [];
      this.seenDates = new Set();
      this.fetching = false;
      this.loadingOlder = false;
      this.hasMore = true;
      this.cursor = null;
      if (!('latest' in this)) this.latest = null;
    }

    // The bars every consumer sees, oldest first. The array is replaced, never changed in place, when bars arrive,
    // so a consumer can tell new data by identity.
    bars() {
      return this.candles;
    }

    // Volume items matching bars() index for index.
    volume() {
      return this.volumes;
    }

    get length() {
      return this.candles.length;
    }

    first() {
      return this.candles[0] ?? null;
    }

    last() {
      return this.candles[this.candles.length - 1] ?? null;
    }

    // Replaces every bar with a first page. Its dates rebuild the de-duplication state rather than being filtered out
    // as duplicates of the page they replace. Returns the number of bars kept.
    replace(rawCandles) {
      this.seenDates.clear();
      const {candles, volumes} = this.accept(rawCandles);
      this.candles = candles;
      this.volumes = volumes;
      this.settle();
      return candles.length;
    }

    // Adds an older page in front. Dates already loaded are skipped. Returns the number of bars added.
    prepend(rawCandles) {
      const {candles, volumes} = this.accept(rawCandles);
      this.candles = [...candles, ...this.candles];
      this.volumes = [...volumes, ...this.volumes];
      this.settle();
      return candles.length;
    }

    // Candle replay: adds one newer bar at the end. A date already loaded, or one not after the newest bar, is skipped.
    // Returns the number of bars added (0 or 1).
    append(raw) {
      const item = normalise(raw);
      const last = this.last();
      if (this.seenDates.has(item.candle.time) || (last && item.candle.time <= last.time)) return 0;
      this.seenDates.add(item.candle.time);
      this.candles = [...this.candles, item.candle];
      this.volumes = [...this.volumes, item.volume];
      this.latest = {...item.candle};
      return 1;
    }

    // Candle replay: takes the newest bar off again (a step back). Returns the bar removed, or null.
    popNewest() {
      const last = this.last();
      if (!last) return null;
      this.seenDates.delete(last.time);
      this.candles = this.candles.slice(0, -1);
      this.volumes = this.volumes.slice(0, -1);
      this.latest = this.candles.length ? {...this.last()} : this.latest;
      return last;
    }

    accept(rawCandles) {
      const sorted = [...(rawCandles || [])].sort((a, b) => a.timestamp - b.timestamp);
      const candles = [];
      const volumes = [];
      sorted.forEach(raw => {
        const item = normalise(raw);
        if (this.seenDates.has(item.candle.time)) return;
        this.seenDates.add(item.candle.time);
        candles.push(item.candle);
        volumes.push(item.volume);
      });
      return {candles, volumes};
    }

    settle() {
      this.candles.sort((a, b) => a.time.localeCompare(b.time));
      this.volumes.sort((a, b) => a.time.localeCompare(b.time));
      if (this.candles.length) this.latest = {...this.candles[this.candles.length - 1]};
    }
  }

  CandleStore.utcDay = utcDay;
  CandleStore.normalise = normalise;

  if (typeof module !== 'undefined' && module.exports) module.exports = CandleStore;
  else root.StockWatchCandleStore = CandleStore;
})(typeof window === 'undefined' ? globalThis : window);
