// Crosshair and time links between charts on one page (docs/charting-multichart-replay-sharing-plan.md §2.3): pure
// functions over bar timestamps (seconds, ascending). stock-multi-chart.js moves the charts; nothing here touches the
// DOM or a chart.
(function (root) {
  'use strict';

  const RANK = {'1d': 0, '1wk': 1, '1mo': 2};

  // A chart time in seconds: LWC passes numbers, 'YYYY-MM-DD' strings or business-day objects.
  function toSeconds(time) {
    if (typeof time === 'number') return time;
    if (typeof time === 'string') return Date.parse(`${time.slice(0, 10)}T00:00:00Z`) / 1000;
    if (time && typeof time === 'object' && Number.isFinite(time.year)) return Date.UTC(time.year, time.month - 1, time.day) / 1000;
    return NaN;
  }

  // How the other chart's interval compares with this one's: 'same', 'higher' (longer bars) or 'lower'.
  function relation(fromInterval, toInterval) {
    const from = RANK[fromInterval] ?? 0;
    const to = RANK[toInterval] ?? 0;
    if (from === to) return 'same';
    return to > from ? 'higher' : 'lower';
  }

  // The last index whose time is at or before t, or -1.
  function lastAtOrBefore(times, t) {
    let low = 0;
    let high = times.length - 1;
    let found = -1;
    while (low <= high) {
      const middle = (low + high) >> 1;
      if (times[middle] <= t) {
        found = middle;
        low = middle + 1;
      } else {
        high = middle - 1;
      }
    }
    return found;
  }

  /**
   * The bar of another chart that shows moment t: the same time on the same interval (or the bar before it, for a
   * stock with other trading days); on a longer interval the bar that contains t (the last one starting at or before
   * t); on a shorter interval the first bar starting at or after t. -1 when the chart has no such bar.
   */
  function mapIndex(times, t, rel) {
    if (!Array.isArray(times) || !times.length || !Number.isFinite(t)) return -1;
    const last = lastAtOrBefore(times, t);
    if (rel !== 'lower') return last;
    if (last >= 0 && times[last] === t) return last;
    return last + 1 < times.length ? last + 1 : -1;
  }

  /**
   * The visible logical range a linked chart takes when another chart moves. The same stock on the same interval
   * takes the same range. Otherwise its right edge goes to the bar that shows the source's right-edge time, and it
   * keeps its own number of bars (its own bar spacing); a source scrolled past its newest bar keeps that margin.
   */
  function linkedRange({source, target, sameSeries}) {
    const range = source?.range;
    if (!range || !Number.isFinite(range.from) || !Number.isFinite(range.to)) return null;
    if (sameSeries) return {from: range.from, to: range.to};
    const sourceTimes = source.times || [];
    const targetTimes = target?.times || [];
    if (!sourceTimes.length || !targetTimes.length) return null;
    const newest = sourceTimes.length - 1;
    const edge = Math.max(0, Math.min(Math.floor(range.to), newest));
    const margin = edge === newest ? Math.max(0, range.to - newest) : 0;
    let index = mapIndex(targetTimes, sourceTimes[edge], relation(source.interval, target.interval));
    if (index < 0) index = sourceTimes[edge] < targetTimes[0] ? 0 : targetTimes.length - 1;
    const width = target.range && Number.isFinite(target.range.to - target.range.from)
      ? target.range.to - target.range.from
      : range.to - range.from;
    const to = index + margin;
    return {from: to - width, to};
  }

  /**
   * The visible logical range that shows the dates [fromSeconds, newest] on a chart: the date-range link applies a
   * range preset or a date to every chart in its own bars. fromSeconds null shows the whole history.
   */
  function rangeForDates(times, fromSeconds, margin = 3) {
    if (!Array.isArray(times) || !times.length) return null;
    const newest = times.length - 1;
    if (fromSeconds == null) return {from: 0, to: newest + margin};
    const first = mapIndex(times, fromSeconds, 'lower');
    return {from: first < 0 ? newest : first, to: newest + margin};
  }

  /** A view centred on one date, keeping the chart's own number of visible bars. */
  function rangeAround(times, seconds, currentRange, fallbackSpan = 150) {
    if (!Array.isArray(times) || !times.length) return null;
    let index = mapIndex(times, seconds, 'same');
    if (index < 0) index = 0;
    const span = currentRange && Number.isFinite(currentRange.to - currentRange.from)
      ? Math.max(20, currentRange.to - currentRange.from)
      : fallbackSpan;
    return {from: index - span / 2, to: index + span / 2};
  }

  const ChartSync = {toSeconds, relation, mapIndex, linkedRange, rangeForDates, rangeAround};
  if (typeof module !== 'undefined' && module.exports) module.exports = ChartSync;
  else root.StockWatchChartSync = ChartSync;
})(typeof window === 'undefined' ? globalThis : window);
