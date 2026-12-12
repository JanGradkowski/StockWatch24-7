// The multi-chart layout model (docs/charting-multichart-replay-sharing-plan.md §2.3): which charts a stock page
// shows, what each one holds, where each chart's indicators are saved, and the limits that keep a layout light on weak
// GPUs. Everything here is pure, so node tests cover the rules; the slot DOM, activation and retargeting build on it.
(function (root) {
  'use strict';

  const VERSION = 1;
  // Layout kind → number of charts. The 1 + 2 and 2×2 grids came with PR 12, after the §6 measurements.
  const KINDS = Object.freeze({'1': 1, '2h': 2, '2v': 2, dwm: 3, '1+2': 3, '2x2': 4});
  const INTERVALS = Object.freeze(['1d', '1wk', '1mo']);
  const DWM_INTERVALS = INTERVALS;
  const SYMBOL = /^[A-Z0-9][A-Z0-9.^=-]{0,19}$/;
  const MAX_SLOTS = 4;

  // Saved scopes: chart 1 keeps the page's own scope (its indicators and layout extras), the layout itself has one,
  // and every other chart has its own.
  const PAGE_SCOPE = 'stock';
  const LAYOUT_SCOPE = 'stock.multi';

  // N5 and R7: a layout of several charts renders at most 40 indicators, and a chart that isn't active at most 12.
  const MAX_LAYOUT_INDICATORS = 40;
  const INACTIVE_SLOT_INDICATORS = 12;

  // Phones render one chart at a time and tablets two (§2.3); D·W·M and 1 + 2 use columns only when they stay readable.
  const PHONE_MAX_WIDTH = 700;
  const TABLET_MAX_WIDTH = 1024;
  const DWM_COLUMNS_MIN_WIDTH = 1200;
  const DWM_ROW_MIN_HEIGHT = 260;

  const DEFAULT_LINKS = Object.freeze({crosshair: true, time: true, symbol: true, interval: false});
  const MIN_WEIGHT = 0.25;
  const MAX_WEIGHT = 4;

  function slotScope(index) {
    return index === 0 ? PAGE_SCOPE : `stock.slot${index + 1}`;
  }

  // Everything a stock page reads in one request (GET /api/chart-state/layouts?scopes=…, at most 8).
  function scopesToRead() {
    const scopes = [PAGE_SCOPE, LAYOUT_SCOPE];
    for (let index = 1; index < MAX_SLOTS; index++) scopes.push(slotScope(index));
    return scopes;
  }

  function normalSymbol(value) {
    const symbol = typeof value === 'string' ? value.trim().toUpperCase() : '';
    return SYMBOL.test(symbol) ? symbol : null;
  }

  function normalInterval(value, fallback = '1d') {
    return INTERVALS.includes(value) ? value : fallback;
  }

  function defaultInterval(kind, index, pageInterval) {
    if (kind === 'dwm') return DWM_INTERVALS[index];
    return index === 0 ? normalInterval(pageInterval) : '1d';
  }

  function normalSlot(raw, kind, index, pageInterval) {
    const source = raw && typeof raw === 'object' ? raw : {};
    const symbol = index === 0 ? null : normalSymbol(source.symbol);
    return {
      symbolMode: symbol && source.symbolMode === 'fixed' ? 'fixed' : 'page',
      symbol: symbol && source.symbolMode === 'fixed' ? symbol : null,
      interval: normalInterval(source.interval, defaultInterval(kind, index, pageInterval))
    };
  }

  function normalLinks(raw, kind) {
    const source = raw && typeof raw === 'object' ? raw : {};
    const links = {};
    for (const key of Object.keys(DEFAULT_LINKS)) {
      links[key] = typeof source[key] === 'boolean' ? source[key] : DEFAULT_LINKS[key];
    }
    if (kind === 'dwm') links.interval = false;
    return links;
  }

  function normalWeights(raw, count) {
    const source = Array.isArray(raw) ? raw : [];
    return Array.from({length: count}, (_, index) => {
      const weight = Number(source[index]);
      return Number.isFinite(weight) && weight >= MIN_WEIGHT && weight <= MAX_WEIGHT ? weight : 1;
    });
  }

  // A saved stock.multi payload as the page uses it; anything missing or invalid falls back to one chart.
  function normalizeLayout(payload, pageInterval = '1d') {
    const source = payload && typeof payload === 'object' ? payload : {};
    const kind = Object.prototype.hasOwnProperty.call(KINDS, source.kind) ? source.kind : '1';
    const count = KINDS[kind];
    const rawSlots = Array.isArray(source.slots) ? source.slots : [];
    const slots = Array.from({length: count}, (_, index) => normalSlot(rawSlots[index], kind, index, pageInterval));
    // Chart 1 always follows the page, so a link to /stock/MSFT shows MSFT whatever was saved.
    if (pageInterval && kind !== 'dwm') slots[0].interval = normalInterval(pageInterval, slots[0].interval);
    // Links hold on load too: the page may open on another interval than the one saved.
    const links = normalLinks(source.links, kind);
    if (links.symbol) slots.forEach(slot => { slot.symbolMode = 'page'; slot.symbol = null; });
    if (links.interval) slots.forEach(slot => { slot.interval = slots[0].interval; });
    return {version: VERSION, kind, slots, links, weights: normalWeights(source.weights, count)};
  }

  function isMulti(layout) {
    return Boolean(layout) && KINDS[layout.kind] > 1;
  }

  function slotSymbol(slot, pageSymbol) {
    return slot && slot.symbolMode === 'fixed' && slot.symbol ? slot.symbol : pageSymbol;
  }

  // A chart added to a layout shows the first of daily, weekly and monthly that the charts before it don't (daily once
  // all three show), so it adds a view instead of repeating one.
  function unusedInterval(slots) {
    return INTERVALS.find(interval => !slots.some(slot => slot.interval === interval)) || INTERVALS[0];
  }

  // Switching kinds keeps the charts that stay and adds new ones that follow the page. D·W·M sets the three intervals
  // and turns the interval link off; leaving it keeps whatever intervals the charts had. With the interval link on,
  // new charts take chart 1's interval.
  function setKind(layout, kind) {
    if (!Object.prototype.hasOwnProperty.call(KINDS, kind)) return layout;
    const count = KINDS[kind];
    const links = {...layout.links};
    if (kind === 'dwm') links.interval = false;
    const slots = [];
    for (let index = 0; index < count; index++) {
      const kept = layout.slots[index];
      const slot = kept ? {...kept} : {symbolMode: 'page', symbol: null, interval: links.interval ? layout.slots[0].interval : unusedInterval(slots)};
      if (kind === 'dwm') slot.interval = DWM_INTERVALS[index];
      slots.push(slot);
    }
    return {...layout, kind, slots, links, weights: normalWeights([], count)};
  }

  // A new symbol for chart `index`. Chart 1, or any chart while the symbol link is on, opens that stock's page with the
  // layout kept; with the link off another chart keeps its own symbol.
  function changeSymbol(layout, index, rawSymbol) {
    const symbol = normalSymbol(rawSymbol);
    if (!symbol || !layout.slots[index]) return {layout, navigate: null};
    if (index === 0 || layout.links.symbol) return {layout, navigate: symbol};
    const slots = layout.slots.map((slot, at) => (at === index ? {...slot, symbolMode: 'fixed', symbol} : slot));
    return {layout: {...layout, slots}, navigate: null};
  }

  // A new interval for chart `index`; with the interval link on, every chart takes it.
  function changeInterval(layout, index, interval) {
    if (!INTERVALS.includes(interval) || !layout.slots[index]) return layout;
    const all = layout.links.interval && layout.kind !== 'dwm';
    const slots = layout.slots.map((slot, at) => (all || at === index ? {...slot, interval} : slot));
    return {...layout, slots};
  }

  // Turning the symbol link on brings every chart back to the page symbol; D·W·M keeps the interval link off.
  function setLink(layout, key, on) {
    if (!Object.prototype.hasOwnProperty.call(DEFAULT_LINKS, key)) return layout;
    const value = Boolean(on) && !(key === 'interval' && layout.kind === 'dwm');
    const links = {...layout.links, [key]: value};
    const slots = key === 'symbol' && value
      ? layout.slots.map(slot => ({...slot, symbolMode: 'page', symbol: null}))
      : layout.slots;
    let next = {...layout, links, slots};
    if (key === 'interval' && value) next = changeInterval(next, 0, layout.slots[0].interval);
    return next;
  }

  function removeSlot(layout, index) {
    if (index === 0 || !layout.slots[index]) return layout;
    const remaining = layout.slots.filter((_, at) => at !== index);
    // What is left: one chart, two side by side, or (from the 2×2 grid) 1 + 2.
    const kind = remaining.length === 1 ? '1' : remaining.length === 2 ? '2h' : '1+2';
    return {...layout, kind, slots: remaining, weights: normalWeights([], remaining.length)};
  }

  // How many indicators each chart draws (N5, R7). The active chart is served first, then the others in order; a chart
  // that isn't active draws at most 12, and the layout at most 40. Nothing is deleted: the counts say what is hidden.
  function renderLimits(counts, activeIndex = 0, multi = counts.length > 1) {
    const result = counts.map(count => ({count, render: count, inactiveHidden: 0, overCapHidden: 0}));
    if (!multi) return result;
    const order = [activeIndex, ...counts.map((_, index) => index).filter(index => index !== activeIndex)];
    let budget = MAX_LAYOUT_INDICATORS;
    for (const index of order) {
      const entry = result[index];
      if (!entry) continue;
      const allowed = index === activeIndex ? entry.count : Math.min(entry.count, INACTIVE_SLOT_INDICATORS);
      entry.inactiveHidden = entry.count - allowed;
      entry.render = Math.min(allowed, budget);
      entry.overCapHidden = allowed - entry.render;
      budget -= entry.render;
    }
    return result;
  }

  // Adding indicators (one, or an INDICATOR_SET template) is refused when the layout would go over 40.
  function canAddIndicators(counts, adding = 1, multi = counts.length > 1) {
    if (!multi) return true;
    const total = counts.reduce((sum, count) => sum + count, 0);
    return total + adding <= MAX_LAYOUT_INDICATORS;
  }

  function viewport(width) {
    if (width < PHONE_MAX_WIDTH) return 'phone';
    return width < TABLET_MAX_WIDTH ? 'tablet' : 'desktop';
  }

  // Phones offer one chart or two shown one at a time; every viewport offers the layouts below.
  function kindsFor(width) {
    return viewport(width) === 'phone' ? ['1', '2h'] : Object.keys(KINDS);
  }

  // The charts actually rendered: one at a time on phones (the one picked in the segmented control), two on tablets
  // (chart 1 and the one in focus), all of them on wider screens.
  function renderedSlots(layout, width, focusIndex = 0) {
    const count = layout.slots.length;
    const focus = focusIndex >= 0 && focusIndex < count ? focusIndex : 0;
    const view = viewport(width);
    if (count === 1) return [0];
    if (view === 'phone') return [focus];
    if (view === 'tablet' && count > 2) return focus === 0 ? [0, 1] : [0, focus];
    return layout.slots.map((_, index) => index);
  }

  function dwmArrangement(width) {
    return width >= DWM_COLUMNS_MIN_WIDTH ? 'columns' : 'rows';
  }

  // How the charts on screen sit (the chart body's data-chart-grid). One chart on screen uses the single-chart layout,
  // a tablet's two charts of a bigger layout sit side by side, and D·W·M and 1 + 2 turn into rows where columns would
  // be cramped.
  function arrangement(kind, shownCount, width) {
    if (shownCount < 2) return '1';
    if (shownCount < (KINDS[kind] || 1)) return '2h';
    const columns = dwmArrangement(width) === 'columns';
    if (kind === 'dwm') return columns ? 'dwm-columns' : 'dwm-rows';
    if (kind === '1+2') return columns ? 'one-two-columns' : 'one-two-rows';
    return kind;
  }

  // Chart 1's share of the chart height the page sets: stacked rows split it, so the whole layout stays in view.
  const HEIGHT_SHARES = Object.freeze({'2v': 0.5, 'dwm-rows': 1 / 3, 'one-two-rows': 0.5, '2x2': 0.5});
  function heightShare(grid) {
    return HEIGHT_SHARES[grid] || 1;
  }

  // "Chart 2: MSFT, weekly": the slot's role="group" label, from the translated template ({0} chart, {1} symbol,
  // {2} interval name).
  function slotLabel(index, symbol, intervalName, template) {
    return String(template || '')
      .replace('{0}', String(index + 1))
      .replace('{1}', symbol || '')
      .replace('{2}', intervalName || '');
  }

  const ChartLayout = {
    VERSION, KINDS, INTERVALS, PAGE_SCOPE, LAYOUT_SCOPE, MAX_SLOTS, MAX_LAYOUT_INDICATORS, INACTIVE_SLOT_INDICATORS,
    PHONE_MAX_WIDTH, TABLET_MAX_WIDTH, DWM_COLUMNS_MIN_WIDTH, DWM_ROW_MIN_HEIGHT, DEFAULT_LINKS,
    slotScope, scopesToRead, normalizeLayout, isMulti, slotSymbol, setKind, changeSymbol, changeInterval, setLink,
    removeSlot, renderLimits, canAddIndicators, viewport, kindsFor, renderedSlots, dwmArrangement, arrangement,
    heightShare, slotLabel
  };

  if (typeof module !== 'undefined' && module.exports) module.exports = ChartLayout;
  else root.StockWatchChartLayout = ChartLayout;
})(typeof window === 'undefined' ? globalThis : window);
