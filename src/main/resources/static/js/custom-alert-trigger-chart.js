(() => {
  'use strict';
  // A custom alert trigger on the candlestick chart of the signal pages, with every condition of the rule drawn
  // where it was decided: indicator lines in panes of their own, the side of a fixed threshold that passes
  // shaded, comparisons and runs traced in bold, a pattern's candles boxed or its turning points joined, filings
  // on the candles they were published in, and each window the rule looked back over. The candles and lines come
  // from /api/custom-alerts/triggers/{id}/chart, the rule and its deciding values from the trigger's evidence.

  /** One colour per condition, in rule order; the chart theme and custom-alerts.css give each its light partner. */
  const PALETTE = ['#a78bfa', '#ffbd59', '#60a5fa', '#f472b6', '#47d4df', '#ff8f70', '#e2aa65', '#7ea6ff'];
  const colorAt = index => PALETTE[index % PALETTE.length];
  /** Candles after the trigger whose close "What happened next" reports. */
  const FORWARD = [1, 5, 10, 20];
  /** Indicator panes besides price and volume: more would leave each too short to read on a laptop. */
  const MAX_PANELS = 3;
  /** Oscillators with a fixed range keep it on their pane (RSI from 0 to 100), so a marker cannot stretch it to 120. */
  const BOUNDED = { RSI: [0, 100], STOCHASTIC: [0, 100], STOCHASTIC_RSI: [0, 100], MFI: [0, 100], ULTIMATE_OSCILLATOR: [0, 100],
    CONNORS_RSI: [0, 100], SCHAFF_TREND_CYCLE: [0, 100], AROON: [0, 100], ADX_DMI: [0, 100], CHOPPINESS: [0, 100],
    RELATIVE_VOLATILITY_INDEX: [0, 100], WILLIAMS_R: [-100, 0], CMO: [-100, 100], RCI: [-100, 100], SMI: [-100, 100], AROON_OSCILLATOR: [-100, 100] };
  /** Candles shown before the trigger at most, and empty bars after the last candle so labels there stay inside the chart. */
  const LOOK_BACK = { wide: 120, narrow: 45 };
  const RIGHT_PADDING = { wide: 12, narrow: 8 };
  // Dark-theme colours; StockWatchCharts swaps them for their light partners.
  const UP = '#64e8bd';
  const DOWN = '#ff647c';
  const TRIGGER = '#b7f34a';
  const MUTED = '#8a94a6';

  /** The rule's conditions in reading order, the order of their colours. */
  function conditionsOf(definition) {
    return (definition?.groups || []).flatMap(group => group.conditions || []);
  }

  /** The longer candles a condition can read, by their name in the rule. */
  const LONGER = { '1wk': 'WEEKLY', '1mo': 'MONTHLY' };

  /**
   * The charts of a trigger: the alert's own candles first, then one for each longer candle size some conditions read,
   * each with the positions of its conditions in the rule. A condition whose longer candles had nothing to read stays
   * with the alert's own, where the legend says so.
   */
  function chartViews(data, conditions) {
    const longer = (data.longer || []).filter(view => Array.isArray(view.candles) && view.candles.length >= 2);
    const known = new Set(longer.map(view => view.interval));
    const homeOf = condition => known.has(LONGER[condition.timeframe]) ? LONGER[condition.timeframe] : data.interval;
    return [data, ...longer].map((view, at) => ({ view, own: at === 0,
      positions: conditions.map((condition, position) => homeOf(condition) === view.interval ? position : -1).filter(position => position >= 0) }));
  }

  /** For each condition that is a step of a sequence ("in order" group), its step number. */
  function stepsOf(definition) {
    const steps = new Map();
    (definition?.groups || []).filter(group => group.match === 'THEN')
      .forEach(group => (group.conditions || []).forEach((condition, index) => steps.set(condition.id, index + 1)));
    return steps;
  }

  /** A [time, value] list on the chart's candles: NaN where the line has no value. */
  function align(points, indexOf, length) {
    const values = new Array(length).fill(NaN);
    (points || []).forEach(([time, value]) => {
      const at = indexOf.get(Number(time));
      if (at !== undefined && value !== null && Number.isFinite(Number(value))) values[at] = Number(value);
    });
    return values;
  }

  const finite = (...values) => values.every(Number.isFinite);
  const pick = (values, at) => values && at >= 0 && at < values.length ? values[at] : NaN;

  function changeOf(values, from, to) {
    const start = pick(values, from);
    const end = pick(values, to);
    return finite(start, end) && start !== 0 ? (end - start) / Math.abs(start) * 100 : NaN;
  }

  /** Whether a value condition's test is true on candle {@code at}, decided as CustomAlertEvaluator.holds does. */
  function holds(condition, subject, compare, at) {
    const now = pick(subject, at);
    if (!Number.isFinite(now)) return false;
    const other = pick(compare, at);
    const count = Number(condition.candles) || 1;
    switch (condition.operator) {
      case 'ABOVE': return Number.isFinite(other) && now > other;
      case 'BELOW': return Number.isFinite(other) && now < other;
      case 'CROSSES_ABOVE': case 'CROSSES_BELOW': {
        const before = pick(subject, at - 1);
        const otherBefore = pick(compare, at - 1);
        if (!finite(before, otherBefore, other)) return false;
        return condition.operator === 'CROSSES_ABOVE' ? before <= otherBefore && now > other : before >= otherBefore && now < other;
      }
      case 'BETWEEN': return now >= condition.lower && now <= condition.upper;
      case 'OUTSIDE': return now < condition.lower || now > condition.upper;
      case 'RISING': case 'FALLING': {
        if (at - count < 0) return false;
        for (let step = 0; step < count; step++) {
          const later = pick(subject, at - step);
          const earlier = pick(subject, at - step - 1);
          if (!finite(later, earlier)) return false;
          if (condition.operator === 'RISING' ? later <= earlier : later >= earlier) return false;
        }
        return true;
      }
      case 'CHANGE_ABOVE': case 'CHANGE_BELOW': {
        const change = changeOf(subject, at - count, at);
        if (!Number.isFinite(change)) return false;
        return condition.operator === 'CHANGE_ABOVE' ? change >= condition.percent : change <= -condition.percent;
      }
      case 'NEW_HIGH': case 'NEW_LOW': {
        if (at - count < 0) return false;
        for (let previous = at - count; previous < at; previous++) {
          const earlier = pick(subject, previous);
          if (!Number.isFinite(earlier)) return false;
          if (condition.operator === 'NEW_HIGH' ? now <= earlier : now >= earlier) return false;
        }
        return true;
      }
      // {@code compare} is the top (bottom) itself, see extremesOf.
      case 'DOWN_FROM_HIGH': case 'UP_FROM_LOW': {
        if (!Number.isFinite(other) || other <= 0) return false;
        const change = (now - other) / Math.abs(other) * 100;
        return condition.operator === 'DOWN_FROM_HIGH' ? change <= -condition.percent + 1e-9 : change >= condition.percent - 1e-9;
      }
      default: return false;
    }
  }

  /** Tests measured from the subject's own top (bottom). */
  const FROM_EXTREME = ['DOWN_FROM_HIGH', 'UP_FROM_LOW'];

  /**
   * The highest (or lowest) of {@code values} on each candle, as CustomAlertEvaluator.extremes reads it: over the last
   * {@code candles} including it (NaN until that many are known), or over every candle up to it without them.
   */
  function extremesOf(values, highest, candles) {
    const span = Number(candles) >= 2 ? Number(candles) : 0;
    let best = NaN;
    return values.map((value, at) => {
      if (span) {
        if (at - span + 1 < 0) return NaN;
        const range = values.slice(at - span + 1, at + 1);
        if (!range.every(Number.isFinite)) return NaN;
        return highest ? Math.max(...range) : Math.min(...range);
      }
      if (Number.isFinite(value) && (!Number.isFinite(best) || (highest ? value > best : value < best))) best = value;
      return best;
    });
  }

  /** Tests decided on a single candle: marked there rather than traced along the line. */
  const momentary = operator => ['CROSSES_ABOVE', 'CROSSES_BELOW', 'CHANGE_ABOVE', 'CHANGE_BELOW', 'NEW_HIGH', 'NEW_LOW'].includes(operator);

  /**
   * The candles a value condition is drawn as passing on: every candle where its test holds, and for a rising or
   * falling run the whole run that ends there.
   */
  function passing(condition, subject, compare) {
    const length = subject.length;
    const passed = new Array(length).fill(false);
    if (momentary(condition.operator)) return passed;
    const run = ['RISING', 'FALLING'].includes(condition.operator) ? Number(condition.candles) || 1 : 0;
    for (let at = 0; at < length; at++) {
      if (!holds(condition, subject, compare, at)) continue;
      for (let index = Math.max(0, at - run); index <= at; index++) passed[index] = true;
    }
    return passed;
  }

  /** The candles a condition's window covers on the trigger candle: [first, last]. */
  function windowOf(condition, trigger) {
    const window = condition.window || { mode: 'LATEST' };
    const span = !window.mode || window.mode === 'LATEST' || window.mode === 'DAYS' ? 1 : Math.max(1, Number(window.candles) || 1);
    return [Math.max(0, trigger - span + 1), trigger];
  }

  /** The last candle starting at or before {@code seconds}; -1 when every candle starts later. */
  function atOrBefore(times, seconds) {
    let low = 0;
    let high = times.length;
    while (low < high) {
      const middle = (low + high) >>> 1;
      if (times[middle] <= seconds) low = middle + 1; else high = middle;
    }
    return low - 1;
  }

  /** The operand a value condition reads as {@code role} ("subject" or "compare"), and the server's line for it. */
  function operandOf(condition, role) {
    // A divergence reads one line, its RSI.
    if (condition.kind === 'DIVERGENCE') return role === 'subject' ? condition.indicator : null;
    return role === 'subject' ? condition.subject : condition.compare;
  }

  /**
   * Where each indicator line goes: over the candles (PRICE), over volume (VOLUME), or into a pane of its own that
   * the lines of one indicator with the same settings share (RSI and its moving average). Returns the pane order
   * and each line's pane index; -1 for a line past MAX_PANELS.
   */
  function panePlan(conditions, views, series) {
    const usesVolume = conditions.some(condition => condition.kind === 'VALUE'
      && [condition.subject, condition.compare].some(operand => operand?.kind === 'PRICE' && operand.field === 'VOLUME'));
    const owners = new Map();
    conditions.forEach(condition => ['subject', 'compare'].forEach(role => {
      const id = views[condition.id]?.[role];
      if (id && !owners.has(id)) owners.set(id, operandOf(condition, role));
    }));
    const volume = usesVolume || [...owners.keys()].some(id => series.get(id)?.placement === 'VOLUME');
    const panes = volume ? ['price', 'volume'] : ['price'];
    const paneOf = new Map();
    const hidden = [];
    owners.forEach((operand, id) => {
      const placement = series.get(id)?.placement;
      if (placement === 'PRICE') { paneOf.set(id, 0); return; }
      if (placement === 'VOLUME') { paneOf.set(id, 1); return; }
      const parameters = operand?.parameters || {};
      const key = `${operand?.type}:${JSON.stringify(Object.keys(parameters).sort().map(name => [name, parameters[name]]))}`;
      if (!panes.includes(key)) {
        if (panes.length - (volume ? 2 : 1) >= MAX_PANELS) { paneOf.set(id, -1); hidden.push(id); return; }
        panes.push(key);
      }
      paneOf.set(id, panes.indexOf(key));
    });
    return { panes, paneOf, volume, hidden };
  }

  /**
   * The legend's words for the trigger's trade: entered or only given at the trigger close, with or without a target,
   * and whether it was worked out after the fact with the alert's current plan.
   */
  function tradeKey(trade, i18n) {
    const target = trade.target !== undefined && trade.target !== null;
    const key = i18n.t(trade.planned ? (target ? 'ca.chart.tradeKeyPlanned' : 'ca.chart.tradeKeyPlannedNoTarget')
      : (target ? 'ca.chart.tradeKey' : 'ca.chart.tradeKeyNoTarget'));
    return trade.replayed ? i18n.t('ca.chart.tradeReplayed', key) : key;
  }

  /**
   * What the chart draws for the trigger's trade, as horizontal pieces at a price from one candle to another. The stop and
   * the target run from the trigger candle to the latest one, so they stay visible on a long chart: the levels given at
   * the trigger close until the entry, then those rebuilt at the entry (the piece with the price-axis label). The entry
   * runs from its candle to the exit, or the latest candle, so its length is the trade's. A piece that starts and ends
   * on the same candle (the trigger is the latest one) is drawn as a line across the chart.
   */
  function tradePieces(trade, times) {
    if (!trade || !times.length) return [];
    const known = new Set(times);
    const start = Number(trade.start ?? trade.from);
    const last = times[times.length - 1];
    if (!known.has(start)) return [];
    const pieces = [];
    const add = (kind, price, from, to, labelled) => {
      if (price === undefined || price === null || !Number.isFinite(Number(price))) return;
      pieces.push({ kind, price: Number(price), from, to, labelled });
    };
    if (trade.planned) {
      add('stop', trade.stop, start, last, true);
      add('target', trade.target, start, last, true);
      return pieces;
    }
    const entry = Number(trade.from);
    if (!known.has(entry)) return [];
    const exit = known.has(Number(trade.to)) ? Number(trade.to) : entry;
    if (exit > entry) add('entry', trade.entry, entry, exit, false);
    for (const [kind, given] of [['stop', trade.givenStop], ['target', trade.givenTarget]]) {
      if (trade[kind] === undefined || trade[kind] === null) continue;
      // Entered on the latest candle: one piece from the trigger, at the level the trade holds, rather than a line
      // across the whole chart.
      if (entry === last && entry > start) {
        add(kind, trade[kind], start, entry, true);
        continue;
      }
      if (entry > start) add(kind, given ?? trade[kind], start, entry, false);
      add(kind, trade[kind], entry, last, true);
    }
    return pieces;
  }

  window.StockWatchTriggerChart = Object.freeze({
    PALETTE, colorAt, conditionsOf, chartViews, stepsOf, align, holds, passing, windowOf, atOrBefore, panePlan, extremesOf, tradeKey, tradePieces
  });

  const page = document.querySelector('.ca-trigger-page');
  const host = document.querySelector('[data-ca-chart]');
  if (!page || !host || typeof LightweightCharts === 'undefined' || !window.StockWatchCharts) return;
  const i18n = window.StockWatchI18n;
  const text = window.StockWatchCustomAlerts;
  const el = text.element;
  const charts = window.StockWatchCharts;
  const LWC = LightweightCharts;
  const status = document.querySelector('[data-ca-chart-status]');
  const legend = document.querySelector('[data-ca-chart-legend]');
  const evidence = JSON.parse(page.dataset.evidence || '{}');
  const results = new Map((evidence.conditions || []).map(item => [item.id, item]));
  const everyCondition = conditionsOf(evidence.definition);
  const steps = stepsOf(evidence.definition);
  const describeLayer = (condition, definitions) => steps.has(condition.id)
    ? `${i18n.t('ca.chart.step', steps.get(condition.id))} · ${text.describeStep(condition, definitions)}` : text.describe(condition, definitions);
  const signed = value => `${value >= 0 ? '+' : ''}${text.number(value)}%`;
  const narrow = () => window.matchMedia('(max-width: 640px)').matches;
  /** A value short enough to sit beside a candle near the chart's edge: volumes as 42.3M. */
  const short = value => Math.abs(value) >= 100000
    ? new Intl.NumberFormat(i18n.tag || 'en', { notation: 'compact', maximumFractionDigits: 1 }).format(value) : text.number(value);
  /** The page's own accent, which the trigger's line, label and legend key use too. */
  const accent = () => getComputedStyle(page).getPropertyValue('--primary-color').trim() || TRIGGER;

  /** A themed colour with transparency, kept out of the chart theme's own translation (which would raise it). */
  function fill(color, alpha) {
    const hex = charts.color(color);
    const rgba = `rgba(${[1, 3, 5].map(at => parseInt(hex.slice(at, at + 2), 16)).join(',')},${alpha})`;
    charts.preserveColors([rgba]);
    return rgba;
  }

  async function load() {
    status.textContent = i18n.t('ca.chart.loading');
    try {
      const [response, catalog] = await Promise.all([
        fetch(`/api/custom-alerts/triggers/${encodeURIComponent(page.dataset.triggerId)}/chart`,
          { credentials: 'same-origin', headers: { Accept: 'application/json' } }),
        text.catalog().catch(() => ({ byType: new Map() }))
      ]);
      if (!response.ok) throw new Error(String(response.status));
      const data = await response.json();
      if (!Array.isArray(data.candles) || data.candles.length < 2) {
        host.hidden = true;
        status.textContent = i18n.t('ca.price.none');
        return;
      }
      status.textContent = '';
      show(data, catalog.byType);
    } catch (error) {
      host.hidden = true;
      status.textContent = i18n.t('ca.chart.failed');
    }
  }

  // Which chart is shown when conditions read different candles, kept while stepping through the alert's triggers.
  const VIEW_KEY = 'stockwatch.customAlertTriggerView';
  let carried = null;
  try {
    carried = JSON.parse(sessionStorage.getItem(VIEW_KEY) || 'null');
    sessionStorage.removeItem(VIEW_KEY);
  } catch { /* storage off */ }
  if (carried?.alert !== page.dataset.alertId) carried = null;

  /** Whether the trigger candle's close now differs from the one the alert read (a late print, an adjustment). */
  function isRevised(closeAtTrigger) {
    const recorded = Number(page.dataset.close);
    return Number.isFinite(recorded) && Math.abs(recorded - closeAtTrigger) > Math.max(0.005, Math.abs(recorded) * 0.0005);
  }

  /** What the rest of the page reads from the alert's own candles, whichever chart is open. */
  function tellPage(data) {
    const times = data.candles.map(candle => Number(candle[0]));
    const trigger = Math.max(0, atOrBefore(times, Number(data.trigger)));
    const closeAtTrigger = Number(data.candles[trigger][4]);
    const revised = isRevised(closeAtTrigger);
    // The header keeps the close the alert read, and says so when the candle was revised after the check.
    const closeItem = document.querySelector('[data-ca-close-item]');
    if (revised && closeItem) {
      const recorded = Number(page.dataset.close);
      const explanation = i18n.t('ca.trigger.closeRevised', text.number(recorded));
      closeItem.replaceChildren(el('span', null, i18n.t('ca.trigger.closeAtCheck', text.number(recorded), text.number(closeAtTrigger))),
        text.icon('info'), el('span', 'visually-hidden', explanation));
      closeItem.title = explanation;
    }
    // "What happened next" says how far its follow-up window has got, and when the next candle closes.
    document.dispatchEvent(new CustomEvent('stockwatch:trigger-chart', { detail: {
      candlesSince: Math.max(0, times.length - 1 - trigger), lastCandle: times[times.length - 1], interval: data.interval, revised } }));
  }

  /**
   * One chart at a time, on the alert's own candles or on the longer ones some conditions read, with a switch between them
   * when there are several: two charts of this size would be slow on a weak graphics card and too small on a phone.
   */
  function show(data, definitions) {
    const views = chartViews(data, everyCondition);
    const switcher = document.querySelector('[data-ca-chart-views]');
    let drawn = null;
    tellPage(data);
    const open = (view, remembered) => {
      drawn?.dispose();
      drawn = draw(view, definitions, remembered);
      switcher?.querySelectorAll('button').forEach(button => button.setAttribute('aria-pressed', String(button.dataset.interval === view.view.interval)));
    };
    if (switcher && views.length > 1) {
      switcher.replaceChildren(...views.map(view => {
        const button = el('button', null, i18n.t(`ca.chart.view.${view.view.interval}`));
        button.type = 'button';
        button.dataset.interval = view.view.interval;
        button.append(el('small', null, i18n.plural('ca.chart.view.conditions', view.positions.length, view.positions.length)));
        button.addEventListener('click', () => { if (button.getAttribute('aria-pressed') !== 'true') open(view, null); });
        return button;
      }));
      switcher.setAttribute('aria-label', i18n.t('ca.chart.views'));
      switcher.hidden = false;
      // Pointing at a condition that is drawn on another chart opens that chart.
      document.querySelector('[data-ca-evidence]')?.addEventListener('click', event => {
        const position = Number(event.target.closest?.('.ca-evidence-item')?.dataset.position ?? NaN);
        const home = views.find(view => view.positions.includes(position));
        if (home && home.view.interval !== drawn?.interval) open(home, null);
      });
    }
    const wanted = views.find(view => view.view.interval === carried?.interval && view.positions.length);
    open(wanted || views.find(view => view.positions.length) || views[0], carried);
  }

  function draw({ view: data, own, positions }, definitions, remembered) {
    const conditions = positions.map(position => everyCondition[position]);
    const listeners = new AbortController();
    const listen = { signal: listeners.signal };
    const bars = data.candles.map(([time, open, high, low, close, volume]) => ({
      time: Number(time), open: Number(open), high: Number(high), low: Number(low), close: Number(close),
      volume: volume === null || volume === undefined ? NaN : Number(volume)
    }));
    const times = bars.map(bar => bar.time);
    const indexOf = new Map(times.map((time, index) => [time, index]));
    const trigger = Math.max(0, atOrBefore(times, Number(data.trigger)));
    const series = new Map((data.series || []).map(item => [item.id, item]));
    const views = data.conditions || {};
    const plan = panePlan(conditions, views, series);
    const index = seconds => {
      const at = atOrBefore(times, Number(seconds));
      return Number.isFinite(Number(seconds)) && Number(seconds) > 0 ? at : -1;
    };

    // Taller with each pane, so the price pane keeps its height.
    const small = narrow();
    const priceHeight = small ? 280 : 360;
    const paneHeight = pane => pane === 'volume' ? (small ? 72 : 88) : (small ? 120 : 150);
    host.style.height = `${priceHeight + plan.panes.slice(1).reduce((sum, pane) => sum + paneHeight(pane), 0)}px`;

    const chart = charts.createChart(host, {
      autoSize: true,
      layout: { background: { type: 'solid', color: 'transparent' } },
      crosshair: { mode: 0 },
      // Candles are narrow on a phone: more space after the last one keeps a centred marker label inside the chart.
      timeScale: { rightOffset: small ? RIGHT_PADDING.narrow : RIGHT_PADDING.wide, timeVisible: false },
      handleScroll: true,
      handleScale: true
    });
    const closeAtTrigger = bars[trigger].close;
    const decimals = Math.abs(closeAtTrigger) < 1 ? 4 : 2;
    // Prices the axis always names: the trade's stop and target (filled in below).
    const named = [];
    const candles = chart.addCandlestickSeries({
      upColor: UP, downColor: DOWN, wickUpColor: UP, wickDownColor: DOWN, borderVisible: false, lastValueVisible: false, priceLineVisible: false,
      // Tick labels right beside the trigger close's tag stay blank, so the axis never shows two numbers on top of each other.
      // The axis formats every label with this, so the trigger close and the trade's levels are always named.
      priceFormat: { type: 'custom', minMove: 10 ** -decimals, formatter: value => {
        const label = text.number(Number(value.toFixed(decimals)));
        if (Math.abs(value - closeAtTrigger) < 10 ** -decimals / 2) return label;
        if (named.some(price => Math.abs(value - price) < 10 ** -decimals / 2)) return label;
        const at = candles.priceToCoordinate(value);
        const tag = candles.priceToCoordinate(closeAtTrigger);
        return at !== null && tag !== null && Math.abs(at - tag) < 14 ? '' : label;
      } }
    });
    candles.setData(bars.map(({ time, open, high, low, close }) => ({ time, open, high, low, close })));
    // The price axis names the trigger candle's close, the price the header quotes, not the latest close.
    const triggerClose = candles.createPriceLine({
      price: closeAtTrigger, color: accent(), lineWidth: 1, lineStyle: LWC.LineStyle.Dotted, axisLabelVisible: true, title: ''
    });
    const recorded = Number(page.dataset.close);
    const revised = own && isRevised(closeAtTrigger);

    // The trigger's paper trade (see tradePieces): dashed stop and target from the trigger on, named with their price on
    // the axis, and a solid entry line until the exit. The Trade plan panel repeats every value, so the chart is never
    // needed to read it.
    const trade = data.trade && indexOf.has(Number(data.trade.start ?? data.trade.from)) ? data.trade : null;
    if (trade) {
      const looks = { entry: [accent(), LWC.LineStyle.Solid, 'ca.chart.tradeEntry'], stop: [DOWN, LWC.LineStyle.Dashed, 'ca.chart.tradeStop'],
        target: [UP, LWC.LineStyle.Dashed, 'ca.chart.tradeTarget'] };
      const pieces = tradePieces(trade, times);
      pieces.filter(piece => piece.labelled).forEach(piece => named.push(piece.price));
      pieces.forEach(piece => {
        const [color, style, key] = looks[piece.kind];
        const title = piece.labelled ? i18n.t(key) : '';
        // Its own number format: the candles' one leaves the axis blank next to the trigger close's tag, which would hide
        // a stop or target close to that close. A piece on one candle is drawn across the chart.
        const line = chart.addLineSeries({ color, lineWidth: 2, lineStyle: style, lastValueVisible: piece.labelled, priceLineVisible: false,
          crosshairMarkerVisible: false, title, priceFormat: { type: 'custom', minMove: 10 ** -decimals, formatter: value => text.number(Number(value.toFixed(decimals))) } });
        const [from, to] = piece.from === piece.to ? [times[0], times[times.length - 1]] : [piece.from, piece.to];
        line.setData(from === to ? [{ time: from, value: piece.price }] : [{ time: from, value: piece.price }, { time: to, value: piece.price }]);
      });
    }

    let volumeSeries = null;
    if (plan.volume) {
      volumeSeries = chart.addHistogramSeries({
        color: 'rgba(138, 148, 166, 0.45)', priceFormat: { type: 'volume' }, lastValueVisible: false, priceLineVisible: false
      }, 1);
      volumeSeries.setData(bars.map(bar => Number.isFinite(bar.volume) ? { time: bar.time, value: bar.volume } : { time: bar.time }));
    }

    // ---------------------------------------------------------------- what each condition draws on

    const layers = conditions.map((condition, at) => ({
      condition, position: positions[at], color: colorAt(positions[at]), result: results.get(condition.id),
      visible: true, series: [], lines: [], overlays: [], fills: [], uses: new Set(), note: null
    }));
    const markers = new Map();
    // The last candle with a labelled marker: the opening view leaves room for its label.
    let lastLabelled = -1;
    const addMarker = (target, marker, layer = null) => {
      if (!target) return;
      if (marker.text && indexOf.has(Number(marker.time))) lastLabelled = Math.max(lastLabelled, indexOf.get(Number(marker.time)));
      if (!markers.has(target)) markers.set(target, []);
      markers.get(target).push({ marker, layer });
    };

    // Indicator lines: drawn once, in the colour of the first condition that tests them.
    const lines = new Map();
    layers.forEach(layer => {
      if (layer.condition.kind !== 'VALUE' && layer.condition.kind !== 'DIVERGENCE') return;
      ['subject', 'compare'].forEach(role => {
        const id = views[layer.condition.id]?.[role];
        if (!id) return;
        layer.uses.add(id);
        const view = series.get(id);
        const pane = plan.paneOf.get(id);
        if (lines.has(id) || !view || view.error || pane === undefined || pane < 0) return;
        const operand = operandOf(layer.condition, role);
        const bounds = pane > 0 ? BOUNDED[operand?.type] : null;
        // Below the price, only the rule's levels label the axis: a last-value label there would sit on top of them.
        // A divergence's RSI stays faint, so the line joining its two lows stands out on it.
        const faint = layer.condition.kind === 'DIVERGENCE';
        const options = {
          color: faint ? fill(layer.color, 0.5) : layer.color, lineWidth: faint ? 1 : 2, priceLineVisible: false, lastValueVisible: pane === 0,
          crosshairMarkerVisible: false,
          lineStyle: role === 'subject' ? LWC.LineStyle.Solid : LWC.LineStyle.Dashed
        };
        // A bounded pane's axis names only its ends and the rule's levels (RSI 30 and 70), so no tick label sits under them.
        const shown = new Set(bounds || []);
        if (bounds) {
          options.autoscaleInfoProvider = () => ({ priceRange: { minValue: bounds[0], maxValue: bounds[1] } });
          options.priceFormat = { type: 'custom', minMove: 1,
            formatter: value => Math.abs(value - Math.round(value)) < 0.01 && shown.has(Math.round(value)) ? String(Math.round(value)) : '' };
        }
        const line = view.style === 'HISTOGRAM'
          ? chart.addHistogramSeries({ color: layer.color, priceLineVisible: false, lastValueVisible: false }, pane)
          : chart.addLineSeries(options, pane);
        line.setData((view.points || []).filter(([time]) => indexOf.has(Number(time)))
          .map(([time, value]) => ({ time: Number(time), value: Number(value) })));
        // The indicator's own guide levels (RSI 30 and 70) stay faint, behind the rule's thresholds.
        if (pane > 0) (view.references || []).forEach(price => line.createPriceLine({
          price, color: MUTED, lineWidth: 1, lineStyle: LWC.LineStyle.Dotted, axisLabelVisible: false
        }));
        // A divergence's zone levels are named on the axis, and the upper one says which RSI the pane shows.
        if (faint && pane > 0) {
          const levels = [Number(operand?.parameters?.upper ?? 70), Number(operand?.parameters?.lower ?? 30)];
          levels.forEach((price, at) => {
            shown.add(Math.round(price));
            line.createPriceLine({ price, color: MUTED, lineWidth: 1, lineStyle: LWC.LineStyle.Dotted, axisLabelVisible: true,
              title: at === 0 ? i18n.t('ca.chart.rsiPane', operand?.parameters?.period ?? 14) : '' });
          });
        }
        if (bounds) line.priceScale().applyOptions({ scaleMargins: { top: 0.08, bottom: 0.08 } });
        lines.set(id, { line, pane, bounded: Boolean(bounds), shown, values: align(view.points, indexOf, bars.length) });
      });
    });

    const field = name => bars.map(bar => name === 'VOLUME' ? bar.volume : bar[String(name || 'CLOSE').toLowerCase()]);
    const valuesOf = (operand, id) => {
      if (!operand) return null;
      if (operand.kind === 'VALUE') return bars.map(() => Number(operand.value));
      if (operand.kind === 'PRICE') return field(operand.field);
      return lines.get(id)?.values || align(series.get(id)?.points, indexOf, bars.length);
    };
    /**
     * The top (bottom) a value was measured from on each candle: the server's for a price, which counts the history
     * before the chart; along the chart's own values for volume and indicators.
     */
    const extremeValues = (condition, view, subject) => {
      if (view.extremes) return align(view.extremes, indexOf, bars.length);
      const highest = condition.operator === 'DOWN_FROM_HIGH';
      const price = condition.subject?.kind === 'PRICE' && condition.subject.field !== 'VOLUME';
      return extremesOf(price ? field(highest ? 'HIGH' : 'LOW') : subject, highest, condition.candles);
    };
    /** The chart series a value condition's subject is drawn on, and its pane. */
    const targetOf = (operand, id) => {
      if (operand?.kind === 'PRICE') return operand.field === 'VOLUME' ? { series: volumeSeries, pane: 1, candles: false }
        : { series: candles, pane: 0, candles: true };
      const line = lines.get(id);
      return line ? { series: line.line, pane: line.pane, candles: line.pane === 0, bounded: line.bounded, shown: line.shown,
        histogram: series.get(id)?.style === 'HISTOGRAM' } : null;
    };

    const overlay = document.createElement('div');
    overlay.className = 'signal-chart-annotation-layer ca-chart-overlay';
    overlay.setAttribute('aria-hidden', 'true');
    host.append(overlay);
    const placed = [];
    let bandRows = 0;
    let stripRows = 0;
    let firstPoint = Infinity;

    /** A bracket along the top of the chart over the candles a condition looked back over, labelled. */
    function band(layer, from, to, label) {
      if (from > to || to < 0) return;
      const node = el('div', `ca-chart-band ca-color-${layer.position % PALETTE.length}`);
      const tag = el('span', null, label);
      node.append(tag);
      overlay.append(node);
      const item = { node, tag, from: Math.max(0, from), to, kind: 'band', row: bandRows++ };
      placed.push(item);
      layer.overlays.push(item);
    }

    /** Runs of candles where a price condition held, as a slim strip under the candles (a line over them would read as price). */
    function strip(layer, passed) {
      const row = stripRows++;
      let start = -1;
      passed.concat(false).forEach((pass, at) => {
        if (pass && start < 0) start = at;
        if (pass || start < 0) return;
        const node = el('div', `ca-chart-strip ca-color-${layer.position % PALETTE.length}`);
        overlay.append(node);
        const item = { node, from: start, to: at - 1, kind: 'strip', row };
        placed.push(item);
        layer.overlays.push(item);
        start = -1;
      });
    }

    /** A frame around a pattern's candles, from their highest high to their lowest low. */
    function box(layer, from, to, label) {
      from = Math.max(0, from);
      if (to < from) return;
      const node = el('div', `ca-chart-box ca-color-${layer.position % PALETTE.length}`);
      node.append(el('span', null, label));
      overlay.append(node);
      const range = bars.slice(from, to + 1);
      const item = { node, from, to, kind: 'box', high: Math.max(...range.map(bar => bar.high)), low: Math.min(...range.map(bar => bar.low)) };
      placed.push(item);
      layer.overlays.push(item);
    }

    // The axis label already gives the level; a title beside it would repeat it. An indicator's pane always shows
    // the rule's levels (RSI 30 and 70); a price pane does not, so a distant level cannot flatten the candles.
    const levels = new Map();
    const drawnLevels = new Map();
    function threshold(layer, target, price) {
      if (!target?.series || !Number.isFinite(price)) return;
      const key = price;
      if (!drawnLevels.has(target.series)) drawnLevels.set(target.series, new Set());
      if (drawnLevels.get(target.series).has(key)) return;
      drawnLevels.get(target.series).add(key);
      layer.lines.push(target.series.createPriceLine({
        price, color: layer.color, lineWidth: 1, lineStyle: LWC.LineStyle.Dashed, axisLabelVisible: true, title: ''
      }));
      if (target.bounded) target.shown.add(Math.round(price));
      if (target.pane === 0 || target.series === volumeSeries || target.bounded) return;
      if (!levels.has(target.series)) {
        const wanted = [];
        levels.set(target.series, wanted);
        target.series.applyOptions({ autoscaleInfoProvider: original => {
          const range = original();
          if (!range?.priceRange) return range;
          return { ...range, priceRange: { minValue: Math.min(range.priceRange.minValue, ...wanted),
            maxValue: Math.max(range.priceRange.maxValue, ...wanted) } };
        } });
      }
      levels.get(target.series).push(price);
    }

    function drawValue(layer) {
      const { condition, result } = layer;
      const facts = result?.facts || {};
      const view = views[condition.id] || {};
      const subject = valuesOf(condition.subject, view.subject);
      const compare = FROM_EXTREME.includes(condition.operator) ? extremeValues(condition, view, subject)
        : condition.compare ? valuesOf(condition.compare, view.compare) : null;
      const target = targetOf(condition.subject, view.subject);
      if (!target?.series) {
        layer.note = i18n.t(plan.hidden.includes(view.subject) ? 'ca.chart.notDrawn' : 'ca.chart.lineUnavailable');
        return;
      }
      const operator = condition.operator;
      const fixed = condition.compare?.kind === 'VALUE' ? Number(condition.compare.value) : NaN;
      const matched = Math.max(0, index(facts.at) >= 0 ? index(facts.at) : trigger);
      threshold(layer, target, fixed);
      if (['BETWEEN', 'OUTSIDE'].includes(operator)) {
        threshold(layer, target, Number(condition.lower));
        threshold(layer, target, Number(condition.upper));
      }
      const data = subject.map((value, at) => Number.isFinite(value) ? { time: times[at], value } : { time: times[at] });
      if (Number.isFinite(fixed) && ['ABOVE', 'BELOW', 'CROSSES_ABOVE', 'CROSSES_BELOW'].includes(operator)) {
        // The side of the threshold that passes, shaded between the line and the threshold.
        const above = operator === 'ABOVE' || operator === 'CROSSES_ABOVE';
        const strength = target.candles ? 0.16 : 0.3;
        const shade = chart.addSeries(LWC.BaselineSeries, {
          baseValue: { type: 'price', price: fixed }, lineVisible: false, lineWidth: 1, priceLineVisible: false,
          lastValueVisible: false, crosshairMarkerVisible: false, autoscaleInfoProvider: () => null,
          topLineColor: 'rgba(0,0,0,0)', bottomLineColor: 'rgba(0,0,0,0)'
        }, target.pane);
        const paint = () => shade.applyOptions(above
          ? { topFillColor1: fill(layer.color, strength), topFillColor2: fill(layer.color, strength / 3),
            bottomFillColor1: 'rgba(0,0,0,0)', bottomFillColor2: 'rgba(0,0,0,0)' }
          : { bottomFillColor1: fill(layer.color, strength / 3), bottomFillColor2: fill(layer.color, strength),
            topFillColor1: 'rgba(0,0,0,0)', topFillColor2: 'rgba(0,0,0,0)' });
        paint();
        shade.setData(data);
        layer.series.push(shade);
        layer.fills.push(paint);
      } else {
        // Where the test passes, an indicator's line is traced in bold; prices and volume get a strip.
        const passed = passing(condition, subject, compare);
        if (passed.some(Boolean) && (target.series === candles || target.series === volumeSeries)) {
          strip(layer, passed);
        } else if (passed.some(Boolean) && target.histogram) {
          // A histogram's bars that passed take the condition's colour; the others fade.
          target.series.setData(data.map((point, at) => 'value' in point
            ? { ...point, color: passed[at] ? layer.color : 'rgba(138, 148, 166, 0.35)' } : point));
        } else if (passed.some(Boolean)) {
          const trace = chart.addLineSeries({
            color: layer.color, lineWidth: 3, priceLineVisible: false, lastValueVisible: false,
            crosshairMarkerVisible: false, autoscaleInfoProvider: () => null
          }, target.pane);
          trace.setData(data.map((point, at) => passed[at] && 'value' in point ? point : { time: point.time }));
          layer.series.push(trace);
        }
      }
      const inLine = position => target.candles ? position : 'inBar';
      if (operator.startsWith('CROSSES')) {
        subject.forEach((value, at) => {
          if (at !== matched && holds(condition, subject, compare, at)) {
            addMarker(target.series, { time: times[at], position: inLine(operator === 'CROSSES_ABOVE' ? 'belowBar' : 'aboveBar'),
              color: layer.color, shape: 'circle', size: 0.6 }, layer);
          }
        });
      }
      const count = Number(condition.candles) || 1;
      if (operator.startsWith('CHANGE') && matched - count >= 0) {
        const bracket = chart.addLineSeries({
          color: layer.color, lineWidth: 2, lineStyle: LWC.LineStyle.Dashed, priceLineVisible: false, lastValueVisible: false,
          crosshairMarkerVisible: false, pointMarkersVisible: true
        }, target.pane);
        bracket.setData([matched - count, matched].filter(at => Number.isFinite(subject[at]))
          .map(at => ({ time: times[at], value: subject[at] })));
        layer.series.push(bracket);
      }
      if (operator.startsWith('NEW_') && matched - count >= 0) {
        const earlier = subject.slice(matched - count, matched).filter(Number.isFinite);
        if (earlier.length) {
          const level = operator === 'NEW_HIGH' ? Math.max(...earlier) : Math.min(...earlier);
          const ceiling = chart.addLineSeries({
            color: layer.color, lineWidth: 1, lineStyle: LWC.LineStyle.Dashed, priceLineVisible: false, lastValueVisible: false,
            crosshairMarkerVisible: false
          }, target.pane);
          ceiling.setData(times.slice(matched - count, matched + 1).map(time => ({ time, value: level })));
          layer.series.push(ceiling);
        }
      }
      if (FROM_EXTREME.includes(operator) && compare) {
        // The top (bottom) it was measured from, dashed, and the level the test needed, dotted, each named on the axis.
        // A top far above the candles (a stock 70% below its peak) would flatten them: only a level within about a
        // third of the price sizes the pane, and the legend names the top either way.
        const highest = operator === 'DOWN_FROM_HIGH';
        const factor = highest ? 1 - Number(condition.percent) / 100 : 1 + Number(condition.percent) / 100;
        const here = subject[matched];
        const near = value => Number.isFinite(here) && here > 0 && value > 0 && Math.max(value / here, here / value) <= 1.35;
        const levels = [[compare, LWC.LineStyle.Dashed, i18n.t(highest ? 'ca.chart.topLine' : 'ca.chart.bottomLine')],
          [compare.map(value => value * factor), LWC.LineStyle.Dotted, `${highest ? '−' : '+'}${text.number(Number(condition.percent))}%`]];
        levels.forEach(([values, style, title]) => {
          const line = chart.addLineSeries({
            color: layer.color, lineWidth: 1, lineStyle: style, priceLineVisible: false, lastValueVisible: true, title, crosshairMarkerVisible: false,
            autoscaleInfoProvider: original => near(values[matched]) ? original() : null
          }, target.pane);
          line.setData(values.map((value, at) => Number.isFinite(value) ? { time: times[at], value } : { time: times[at] }));
          layer.series.push(line);
        });
      }
      // The candle that decided it, with the value the evidence recorded.
      let caption = '';
      if (operator.startsWith('CHANGE') && facts.change != null) caption = i18n.plural('ca.chart.change', count, signed(facts.change), count);
      else if (operator.startsWith('NEW_')) caption = i18n.plural(`ca.chart.${operator === 'NEW_HIGH' ? 'newHigh' : 'newLow'}`, count, count);
      // Just the distance ("−37.51%"): the legend names the top and the axis the level, and a longer caption covered the candles.
      else if (FROM_EXTREME.includes(operator) && facts.change != null) caption = signed(Number(facts.change));
      else if (facts.value != null && target.candles && matched !== trigger) caption = short(Number(facts.value));
      const lower = ['BELOW', 'CROSSES_BELOW', 'FALLING', 'CHANGE_BELOW', 'NEW_LOW', 'DOWN_FROM_HIGH'].includes(operator);
      if (steps.has(condition.id) && facts.candles > 1 && (lower ? facts.low : facts.high) != null) {
        layer.value = i18n.t(lower ? 'ca.evidence.lowest' : 'ca.evidence.highest', short(Number(lower ? facts.low : facts.high)));
      } else if (FROM_EXTREME.includes(operator) && facts.extreme != null) {
        // The top itself, which may sit far above the candles drawn.
        layer.value = i18n.t(operator === 'DOWN_FROM_HIGH' ? 'ca.evidence.highest' : 'ca.evidence.lowest', short(Number(facts.extreme)));
      } else if (facts.value != null && !target.candles) layer.value = short(Number(facts.value));
      if (caption || !target.candles) {
        addMarker(target.series, { time: times[matched], position: 'aboveBar', color: layer.color, shape: 'circle',
          size: target.candles ? 0.8 : 1, text: caption }, layer);
      }
      if (stepBand(layer)) return;
      const [first, last] = windowOf(condition, trigger);
      if (last > first) band(layer, first, last, i18n.plural('ca.chart.window', last - first + 1, last - first + 1));
    }

    /** A step of a sequence is bracketed over the candles it held on, labelled with its number; false for other conditions. */
    function stepBand(layer) {
      const number = steps.get(layer.condition.id);
      if (!number) return false;
      const facts = layer.result?.facts || {};
      if (facts.from && facts.to) band(layer, index(facts.from), index(facts.to), i18n.t('ca.chart.step', number));
      return true;
    }

    function drawPattern(layer) {
      const { condition, result } = layer;
      const facts = result?.facts || {};
      const view = views[condition.id] || {};
      const [first, last] = windowOf(condition, trigger);
      if (!facts.pattern) {
        if (!steps.has(condition.id)) band(layer, first, last, i18n.t('ca.chart.noneFound'));
        return;
      }
      if (!stepBand(layer) && last > first) band(layer, first, last, i18n.plural('ca.chart.window', last - first + 1, last - first + 1));
      const name = facts.startType ? text.waveName(facts.type) : text.patternName(condition.family, facts.type);
      const bullish = facts.bullish !== false;
      const anchor = index(facts.anchorAt);
      const detected = index(facts.detectedAt);
      if (condition.family === 'CANDLESTICK') {
        if (anchor >= 0) box(layer, anchor - (view.formationCandles || 1) + 1, anchor, name);
        if (detected >= 0 && detected !== anchor) {
          addMarker(candles, { time: times[detected], position: bullish ? 'belowBar' : 'aboveBar', color: layer.color,
            shape: bullish ? 'arrowUp' : 'arrowDown', text: i18n.t('ca.chart.recognised') }, layer);
        }
      } else {
        const points = (view.points || []).filter(point => indexOf.has(Number(point.time)))
          .sort((a, b) => a.time - b.time).filter((point, at, all) => at === 0 || point.time !== all[at - 1].time);
        if (points.length >= 2) {
          firstPoint = Math.min(firstPoint, indexOf.get(Number(points[0].time)));
          const path = chart.addLineSeries({
            color: layer.color, lineWidth: 2, priceLineVisible: false, lastValueVisible: false, crosshairMarkerVisible: false,
            lineStyle: condition.family === 'HARMONIC_FORMATION' ? LWC.LineStyle.Dashed : LWC.LineStyle.Solid
          }, 0);
          path.setData(points.map(point => ({ time: Number(point.time), value: Number(point.price) })));
          points.filter(point => point.label && indexOf.has(Number(point.time))).forEach(point => { lastLabelled = Math.max(lastLabelled, indexOf.get(Number(point.time))); });
          path.setMarkers(points.filter(point => point.label).map(point => ({
            time: Number(point.time), position: point.pivot === 'HIGH' ? 'aboveBar' : 'belowBar', color: layer.color,
            shape: 'circle', size: 0.6, text: point.label
          })));
          layer.series.push(path);
        }
        // A wave under way: dashed from where it started to the candle that was read, where it had not ended yet. Its label sits
        // at the chart's right edge, where only the wave's name fits on a phone.
        if (facts.startType && points.length && Number(points[points.length - 1].time) < times[trigger]) {
          const start = points[points.length - 1];
          const running = chart.addLineSeries({ color: layer.color, lineWidth: 2, lineStyle: LWC.LineStyle.Dashed, priceLineVisible: false,
            lastValueVisible: false, crosshairMarkerVisible: false }, 0);
          running.setData([{ time: Number(start.time), value: Number(start.price) }, { time: times[trigger], value: closeAtTrigger }]);
          running.setMarkers([{ time: times[trigger], position: closeAtTrigger >= Number(start.price) ? 'aboveBar' : 'belowBar', color: layer.color,
            shape: 'circle', size: 0.6, text: small ? name : i18n.t('ca.chart.underWay', name) }]);
          lastLabelled = Math.max(lastLabelled, trigger);
          layer.series.push(running);
        }
        if (detected >= 0) {
          addMarker(candles, { time: times[detected], position: bullish ? 'belowBar' : 'aboveBar', color: layer.color,
            shape: bullish ? 'arrowUp' : 'arrowDown', text: points.length >= 2 ? '' : name }, layer);
        } else if (anchor >= 0) {
          addMarker(candles, { time: times[anchor], position: bullish ? 'belowBar' : 'aboveBar', color: layer.color,
            shape: 'circle', text: name }, layer);
        }
      }
      const confirmed = index(facts.confirmedAt);
      if (confirmed >= 0) {
        addMarker(candles, { time: times[confirmed], position: bullish ? 'aboveBar' : 'belowBar', color: layer.color,
          shape: 'square', size: 0.8, text: i18n.t('ca.chart.targetReached') }, layer);
      }
    }

    /**
     * A divergence: a line joining the two lows (highs) on the price, labelled 1 and 2, and one joining their RSI readings
     * in the RSI's pane; the candle that confirmed it, and for a breakout the level it closed beyond, dashed from the
     * second low to that candle.
     */
    function drawDivergence(layer) {
      const { condition, result } = layer;
      const facts = result?.facts || {};
      const [first, last] = windowOf(condition, trigger);
      if (!facts.first || !facts.second) {
        if (!steps.has(condition.id)) band(layer, first, last, i18n.t('ca.chart.noneFound'));
        return;
      }
      if (!stepBand(layer) && last > first) band(layer, first, last, i18n.plural('ca.chart.window', last - first + 1, last - first + 1));
      const bullish = facts.bullish !== false;
      const lows = [facts.first, facts.second].filter(point => indexOf.has(Number(point.at)));
      const join = (pane, values) => {
        const path = chart.addLineSeries({ color: layer.color, lineWidth: 2, priceLineVisible: false, lastValueVisible: false,
          crosshairMarkerVisible: false }, pane);
        path.setData(lows.map((point, at) => ({ time: Number(point.at), value: Number(values[at]) })));
        path.setMarkers(lows.map((point, at) => ({ time: Number(point.at), position: bullish ? 'belowBar' : 'aboveBar', color: layer.color,
          shape: 'circle', size: 0.6, text: String(at + 1) })));
        layer.series.push(path);
      };
      if (lows.length === 2) {
        firstPoint = Math.min(firstPoint, indexOf.get(Number(lows[0].at)));
        lastLabelled = Math.max(lastLabelled, indexOf.get(Number(lows[1].at)));
        join(0, lows.map(point => point.price));
        const rsi = lines.get(views[condition.id]?.subject);
        if (rsi && lows.every(point => point.rsi != null)) join(rsi.pane, lows.map(point => point.rsi));
      }
      const confirmed = index(facts.confirmedAt);
      if (confirmed < 0) return;
      // Named on the lows' side (the highs', when bearish), where the chart is clear: the move it confirms runs the other way.
      // A candle or two after the second low, that side holds the "2", so the name goes to the other side.
      const second = index(facts.second.at);
      const crowded = second >= 0 && Math.abs(confirmed - second) <= 2;
      // Under the lowest of the nearby candles (over the highest, above), so its name, wider than a candle, clears them. On
      // the trigger candle it stays by the candle, where the library stacks it with the trigger's arrow.
      const below = bullish !== crowded;
      const near = bars.slice(Math.max(0, confirmed - 4), confirmed + 5);
      const place = confirmed === trigger ? { position: below ? 'belowBar' : 'aboveBar' }
        : { position: below ? 'atPriceBottom' : 'atPriceTop', price: below ? Math.min(...near.map(bar => bar.low)) : Math.max(...near.map(bar => bar.high)) };
      addMarker(candles, { time: times[confirmed], ...place, color: layer.color,
        // On a phone the candles are too narrow for its name; the legend names it.
        shape: 'square', size: 0.8, text: small ? '' : i18n.t(`ca.chart.divergenceConfirm.${facts.confirm}`) }, layer);
      if (facts.confirm === 'BREAKOUT' && facts.level != null && second >= 0 && confirmed > second) {
        const level = chart.addLineSeries({ color: layer.color, lineWidth: 1, lineStyle: LWC.LineStyle.Dashed, priceLineVisible: false,
          lastValueVisible: false, crosshairMarkerVisible: false }, 0);
        level.setData([{ time: times[second], value: Number(facts.level) }, { time: times[confirmed], value: Number(facts.level) }]);
        layer.series.push(level);
      }
    }

    function drawOutlook(layer) {
      const facts = layer.result?.facts || {};
      if (facts.unavailable || !facts.classification) {
        layer.note = i18n.t('ca.evidence.outlookUnavailable');
        return;
      }
      addMarker(candles, { time: times[trigger], position: 'aboveBar', color: layer.color, shape: 'square', size: 0.8,
        text: i18n.t('ca.chart.outlook', `${facts.classification} · ${text.number(facts.score)}%`) }, layer);
    }

    function drawFilings(layer) {
      const { condition } = layer;
      const facts = layer.result?.facts || {};
      if (facts.notApplicable) {
        layer.note = i18n.t('ca.evidence.notApplicable');
        return;
      }
      if (facts.from && facts.to) {
        const from = Date.parse(`${facts.from}T00:00:00Z`) / 1000;
        const to = Date.parse(`${facts.to}T23:59:59Z`) / 1000;
        band(layer, Math.max(0, atOrBefore(times, from)), Math.min(trigger, atOrBefore(times, to)),
          i18n.plural('ca.chart.days', condition.days, condition.days));
      }
      const byCandle = new Map();
      (views[condition.id]?.filings || []).forEach(filing => {
        const at = atOrBefore(times, Date.parse(`${filing.date}T23:59:59Z`) / 1000);
        if (at < 0) return;
        if (!byCandle.has(at)) byCandle.set(at, []);
        byCandle.get(at).push(filing);
      });
      const purchase = condition.transaction === 'PURCHASE';
      const name = i18n.t(`ca.chart.filing.${condition.kind}.${purchase ? 'PURCHASE' : 'SALE'}`);
      byCandle.forEach((filings, at) => addMarker(candles, {
        time: times[at], position: purchase ? 'belowBar' : 'aboveBar', color: layer.color, shape: purchase ? 'arrowUp' : 'arrowDown',
        text: filings.length > 1 ? `${name} ×${filings.length}` : `${name}${filings[0].amount ? ` ${filings[0].amount}` : ''}`
      }, layer));
    }

    layers.forEach(layer => {
      if (own && layer.condition.timeframe) {
        // Nothing finished to read yet on its longer candles, so it has no chart.
        layer.note = i18n.t('ca.evidence.longerUnavailable');
        return;
      }
      switch (layer.condition.kind) {
        case 'VALUE': drawValue(layer); break;
        case 'PATTERN': drawPattern(layer); break;
        case 'DIVERGENCE': drawDivergence(layer); break;
        case 'OUTLOOK': drawOutlook(layer); break;
        default: drawFilings(layer);
      }
    });

    // ---------------------------------------------------------------- the trigger, what followed, other triggers

    // The trigger's label sits on the time axis, where it cannot cover a pattern's or a filing's label.
    const triggerMarker = { time: times[trigger], position: 'belowBar', color: accent(), shape: 'arrowUp' };
    charts.preserveColors([triggerMarker.color]);
    addMarker(candles, triggerMarker);
    // What followed is measured on the alert's own candles; on longer ones the arrow marks the candle that was read.
    const follow = own ? Number(page.dataset.outcomeCandles) || 10 : 0;
    const outcome = document.querySelector('[data-ca-next]');
    const settled = own && outcome?.dataset.outcomeStatus === 'COMPLETE' && outcome.dataset.outcome !== undefined && outcome.dataset.outcome !== '';
    const returns = JSON.parse(outcome?.dataset.returns || '{}');
    // The closes "What happened next" lists: 1, 5, 10 and 20 candles on, those inside the follow-up window, and its end.
    const marks = FORWARD.filter(count => count < follow).map(count => [count, returns[String(count)]]);
    if (settled) marks.push([follow, Number(outcome.dataset.outcome)]);
    const forward = [];
    marks.forEach(([count, value]) => {
      if (trigger + count >= bars.length || value === undefined || value === null) return;
      forward.push(count);
      // Dots only: "What happened next" lists the values, and labels on neighbouring candles would pile up.
      addMarker(candles, { time: times[trigger + count], position: 'belowBar', color: value >= 0 ? UP : DOWN, shape: 'circle', size: 0.5 });
    });
    const others = new Map((data.triggers || []).map(other => [`trigger-${other.id}`, other]));
    others.forEach((other, id) => {
      if (indexOf.has(Number(other.candle))) {
        addMarker(candles, { id, time: Number(other.candle), position: 'aboveBar', color: MUTED, shape: 'circle', size: 0.7 });
      }
    });
    // A dot is a small target: a click just above that candle's high opens the trigger too.
    chart.subscribeClick(param => {
      let other = others.get(param?.hoveredObjectId);
      if (!other && param?.point && param.time !== undefined && (param.paneIndex ?? 0) === 0) {
        const candidate = [...others.values()].find(item => Number(item.candle) === Number(param.time));
        const top = candidate ? candles.priceToCoordinate(bars[indexOf.get(Number(candidate.candle))].high) : null;
        if (top !== null && param.point.y <= top && param.point.y >= top - 32) other = candidate;
      }
      if (other) window.location.assign(`/custom-alerts/triggers/${other.id}${window.location.search}`);
    });
    if (own && trigger < bars.length - 1) {
      const after = el('div', `ca-chart-after${settled ? (Number(outcome.dataset.outcome) >= 0 ? ' is-up' : ' is-down') : ''}`);
      let label = null;
      if (settled) {
        label = el('span', 'ca-chart-after-result', i18n.t(small ? 'ca.chart.windowResultShort' : 'ca.chart.windowResult', text.signed(Number(outcome.dataset.outcome)), follow));
        after.append(label);
      }
      overlay.append(after);
      placed.push({ node: after, label, from: trigger + 1, to: Math.min(bars.length - 1, trigger + follow), kind: 'after' });
    }
    if (revised) {
      const seen = el('div', 'ca-chart-seen');
      seen.append(el('span', null, i18n.t('ca.chart.alertSaw', text.number(recorded))));
      overlay.append(seen);
      placed.push({ node: seen, from: Math.max(0, trigger - 2), to: trigger, kind: 'seen', price: recorded });
    }
    const line = el('div', 'ca-chart-trigger-line');
    const triggerName = own ? i18n.t('ca.chart.triggered') : i18n.t(`ca.chart.readCandle.${data.interval}`);
    const tag = el('div', 'ca-chart-trigger-tag', triggerName);
    overlay.append(line, tag);
    placed.push({ node: line, from: trigger, to: trigger, kind: 'line' }, { node: tag, from: trigger, to: trigger, kind: 'tag' });

    function applyMarkers() {
      markers.forEach((list, target) => target.setMarkers(list.filter(item => !item.layer || item.layer.visible).map(item => item.marker)));
    }
    applyMarkers();
    // Every pane exists once the lines are added: each gets its share of the height.
    chart.panes().forEach((pane, at) => pane.setStretchFactor(at === 0 ? priceHeight : paneHeight(plan.panes[at])));
    // Room above the candles for the window brackets and below them for the strips, so marker labels stay clear.
    candles.priceScale().applyOptions({ scaleMargins: {
      top: Math.min(0.42, 0.12 + (Math.min(bandRows, 4) * 24 + 34) / priceHeight),
      bottom: Math.min(0.25, 0.08 + (stripRows * 7 + 6) / priceHeight)
    } });

    // ---------------------------------------------------------------- overlays follow the chart

    let frame = 0;
    function layout() {
      frame = 0;
      const scale = chart.timeScale();
      const width = scale.width();
      const height = host.clientHeight - scale.height();
      const priceBottom = chart.panes()[0]?.getHeight?.() ?? height;
      const step = Math.abs((scale.logicalToCoordinate(1) ?? 0) - (scale.logicalToCoordinate(0) ?? 0)) || 6;
      placed.forEach(item => {
        const left = scale.logicalToCoordinate(item.from);
        const right = scale.logicalToCoordinate(item.to);
        const layerHidden = item.node.dataset.off === 'true';
        if (left === null || right === null || layerHidden) { item.node.hidden = true; return; }
        const start = Math.max(0, left - step / 2);
        const end = Math.min(width, right + step / 2);
        const point = item.kind === 'line' || item.kind === 'tag';
        if (end <= 0 || start >= width || (point && (left < 0 || left > width)) || (!point && end - start < 1)) {
          item.node.hidden = true;
          return;
        }
        item.node.hidden = false;
        if (item.kind === 'line') {
          item.node.style.left = `${left}px`;
          item.node.style.height = `${height}px`;
          return;
        }
        if (item.kind === 'tag') {
          const size = item.node.offsetWidth;
          item.node.style.left = `${Math.max(0, Math.min(width - size, left - size / 2))}px`;
          item.node.style.top = '4px';
          return;
        }
        item.node.style.left = `${start}px`;
        item.node.style.width = `${end - start}px`;
        if (item.kind === 'seen') {
          const top = candles.priceToCoordinate(item.price);
          if (top === null) { item.node.hidden = true; return; }
          item.node.style.top = `${top}px`;
          return;
        }
        if (item.kind === 'box') {
          const top = candles.priceToCoordinate(item.high);
          const bottom = candles.priceToCoordinate(item.low);
          if (top === null || bottom === null) { item.node.hidden = true; return; }
          item.node.style.top = `${top - 5}px`;
          item.node.style.height = `${Math.max(10, bottom - top + 10)}px`;
        } else if (item.kind === 'band') {
          item.node.style.top = `${30 + item.row * 24}px`;
          // A label wider than its bracket runs to the left when it would leave the chart.
          item.tag.classList.toggle('to-left', start + item.tag.offsetWidth + 8 > width);
        } else if (item.kind === 'strip') {
          item.node.style.top = `${priceBottom - 9 - item.row * 7}px`;
        } else {
          item.node.style.top = '0px';
          item.node.style.height = `${height}px`;
          if (item.label) {
            // In the price pane, under the brackets; against the window's right side when it would leave the chart.
            item.label.style.top = `${30 + bandRows * 24}px`;
            item.label.classList.toggle('to-right', start + item.label.offsetWidth + 12 > width);
          }
        }
      });
    }
    const schedule = () => { if (!frame) frame = window.requestAnimationFrame(layout); };
    chart.timeScale().subscribeVisibleLogicalRangeChange(schedule);
    chart.timeScale().subscribeSizeChange(schedule);
    // A price pane rescaled by dragging its axis moves the pattern frames too.
    chart.subscribeCrosshairMove(schedule);

    // Open on the trigger with what led to it: the earliest window, pattern or wave drawn (at most LOOK_BACK candles
    // back; a long wave count runs off the left edge rather than squeezing the candles), some candles after, and empty
    // bars after the last candle so the trigger's arrow and labels stay clear of the price axis.
    const wanted = Math.min(trigger - (small ? 30 : 60), firstPoint - 4,
      ...placed.filter(item => item.kind === 'band' || item.kind === 'box').map(item => item.from - 4));
    const earliest = Math.max(wanted, trigger - (small ? LOOK_BACK.narrow : LOOK_BACK.wide));
    // On the right: the follow-up window and every labelled marker with room for its label (about a dozen candles on a
    // phone), so neither a label nor the last month's name is cut by the price axis.
    const last = Math.max(trigger + (small ? 10 : 25), small ? trigger + follow + 2 : 0, lastLabelled >= 0 ? lastLabelled + (small ? 12 : 6) : 0);
    chart.timeScale().setVisibleLogicalRange({
      from: Math.max(-0.5, earliest), to: Math.min(bars.length - 1, last) + (small ? RIGHT_PADDING.narrow : RIGHT_PADDING.wide)
    });

    // ---------------------------------------------------------------- legend

    function setVisible(layer, visible) {
      layer.visible = visible;
      layer.series.forEach(item => item.applyOptions({ visible }));
      layer.lines.forEach(item => item.applyOptions({ lineVisible: visible, axisLabelVisible: visible }));
      layer.overlays.forEach(item => { item.node.dataset.off = String(!visible); });
      layer.uses.forEach(id => lines.get(id)?.line.applyOptions({
        visible: layers.some(other => other.visible && other.uses.has(id))
      }));
      applyMarkers();
      schedule();
    }

    const chips = layers.map(layer => {
      const met = Boolean(layer.result?.passed);
      const chip = el('button', `ca-chart-chip ca-color-${layer.position % PALETTE.length}${met ? ' is-met' : ''}`);
      chip.type = 'button';
      chip.setAttribute('aria-pressed', 'true');
      chip.dataset.position = String(layer.position);
      chip.append(el('i', 'ca-swatch'), el('span', 'ca-chart-state', met ? '✓' : '–'),
        el('span', null, describeLayer(layer.condition, definitions)));
      if (layer.value) chip.append(el('strong', 'ca-chart-value', layer.value));
      if (layer.note) chip.append(el('small', null, layer.note));
      chip.title = i18n.t('ca.chart.toggle');
      chip.setAttribute('aria-label', `${i18n.t(met ? 'ca.readout.met' : 'ca.readout.unmet')}: ${describeLayer(layer.condition, definitions)}`);
      chip.addEventListener('click', () => {
        const visible = chip.getAttribute('aria-pressed') !== 'true';
        chip.setAttribute('aria-pressed', String(visible));
        setVisible(layer, visible);
      });
      // A condition that did not decide the trigger (in an "any" group) is listed but starts hidden.
      if (!met) {
        chip.setAttribute('aria-pressed', 'false');
        setVisible(layer, false);
      }
      return chip;
    });
    const keys = [el('span', 'ca-chart-key trigger', triggerName)];
    if (own && trigger < bars.length - 1) keys.push(el('span', 'ca-chart-key after', i18n.plural('ca.chart.window.follow', follow, follow)));
    if (forward.length) {
      const counts = new Intl.ListFormat(i18n.tag || 'en', { type: 'conjunction' }).format(forward.map(String));
      keys.push(el('span', 'ca-chart-key forward', i18n.plural('ca.chart.forwardKey', forward.at(-1), counts)));
    }
    if ([...others.values()].some(other => indexOf.has(Number(other.candle)))) keys.push(el('span', 'ca-chart-key other', i18n.t('ca.chart.others')));
    if (trade) keys.push(el('span', 'ca-chart-key trade', tradeKey(trade, i18n)));
    // What a divergence draws: the two lows (highs) joined on price and RSI, and the candle that confirmed it.
    layers.filter(layer => layer.condition.kind === 'DIVERGENCE' && layer.result?.facts?.first).forEach(layer => {
      const facts = layer.result.facts;
      keys.push(el('span', 'ca-chart-key divergence', i18n.t(facts.bullish === false ? 'ca.chart.divergenceKey.highs' : 'ca.chart.divergenceKey.lows')));
      if (facts.confirmedAt) keys.push(el('span', 'ca-chart-key divergence-confirm', i18n.t(`ca.chart.divergenceKey.${facts.confirm}`)));
    });
    legend.replaceChildren(...chips, ...keys);

    // Pointing at a condition, on the chart or in "Why it triggered", lights up both, and its brackets and frames.
    const link = position => {
      chips.forEach(chip => chip.classList.toggle('is-linked', chip.dataset.position === position));
      document.querySelectorAll('.ca-evidence-item[data-position]').forEach(item => item.classList.toggle('is-linked', item.dataset.position === position));
      layers.forEach(layer => layer.overlays.forEach(item => item.node.classList.toggle('is-linked', String(layer.position) === position)));
    };
    const pointAt = selector => event => link(event.target.closest?.(selector)?.dataset.position ?? null);
    legend.addEventListener('mouseover', pointAt('.ca-chart-chip'), listen);
    legend.addEventListener('focusin', pointAt('.ca-chart-chip'), listen);
    legend.addEventListener('mouseleave', () => link(null), listen);
    legend.addEventListener('focusout', () => link(null), listen);
    const evidence = document.querySelector('[data-ca-evidence]');
    evidence?.addEventListener('mouseover', pointAt('.ca-evidence-item'), listen);
    evidence?.addEventListener('mouseleave', () => link(null), listen);
    evidence?.addEventListener('focusin', pointAt('.ca-evidence-item'), listen);
    evidence?.addEventListener('focusout', () => link(null), listen);
    // Touch screens have no hover: a tap on a card shows its marks for a moment, with the chart brought into view.
    let unlink = 0;
    evidence?.addEventListener('click', event => {
      const item = event.target.closest?.('.ca-evidence-item');
      if (!item || !window.matchMedia('(hover: none)').matches) return;
      link(item.dataset.position);
      const box = host.getBoundingClientRect();
      if (box.top < 0 || box.bottom > window.innerHeight) host.scrollIntoView({ block: 'center' });
      clearTimeout(unlink);
      unlink = setTimeout(() => link(null), 2000);
    }, listen);

    // Stepping to this alert's previous or next trigger keeps the chart, the conditions shown and the zoom around the trigger.
    document.querySelectorAll('.ca-trigger-pager a.ca-pager-step').forEach(link => link.addEventListener('click', () => {
      const range = chart.timeScale().getVisibleLogicalRange();
      try {
        sessionStorage.setItem(VIEW_KEY, JSON.stringify({ alert: page.dataset.alertId, interval: data.interval,
          shown: chips.map(chip => chip.getAttribute('aria-pressed') === 'true'),
          before: range ? trigger - range.from : null, after: range ? range.to - trigger : null }));
      } catch { /* storage off: the next trigger opens on its own view */ }
    }, listen));
    if (remembered && remembered.interval === data.interval) {
      if (Array.isArray(remembered.shown) && remembered.shown.length === chips.length) {
        chips.forEach((chip, at) => { if ((chip.getAttribute('aria-pressed') === 'true') !== remembered.shown[at]) chip.click(); });
      }
      if (Number.isFinite(remembered.before) && Number.isFinite(remembered.after)) {
        chart.timeScale().setVisibleLogicalRange({ from: Math.max(-0.5, trigger - remembered.before), to: trigger + remembered.after });
      }
    }

    window.addEventListener('stockwatch:themechange', () => {
      layers.forEach(layer => layer.fills.forEach(paint => paint()));
      // The page's accent follows the theme through CSS; the chart reads it again.
      window.requestAnimationFrame(() => {
        triggerMarker.color = accent();
        charts.preserveColors([triggerMarker.color]);
        triggerClose.applyOptions({ color: accent() });
        applyMarkers();
      });
      schedule();
    }, listen);

    layout();
    return { interval: data.interval, dispose() {
      listeners.abort();
      clearTimeout(unlink);
      if (frame) window.cancelAnimationFrame(frame);
      chart.remove();
      host.replaceChildren();
    } };
  }

  load();
})();
