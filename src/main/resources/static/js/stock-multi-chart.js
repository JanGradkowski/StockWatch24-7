// Several charts on the stock page (docs/charting-multichart-replay-sharing-plan.md §2.3, §5): the layout menu, the
// extra charts with their own candles and saved indicators, and which chart is active. Loaded only while
// charts.multi.enabled is on; the rules come from chart-layout.js.
//
// The toolbar acts on the active chart, except Buy/Short signals and Chart tools, whose overlays stay with chart 1.
// The crosshair and time links come with chart-sync.js (PR 10).
(function (root) {
  'use strict';

  const Layout = root.StockWatchChartLayout;
  const i18n = () => root.StockWatchI18n;
  const INITIAL_CANDLE_LIMIT = 1000;
  const INITIAL_VISIBLE_CANDLES = 150;
  const HISTORY_PAGE_LIMIT = 500;
  // Older candles load when fewer than this many bars are left to the left of the view.
  const HISTORY_PREFETCH_BARS = 30;
  const SAVE_DELAY_MS = 900;

  function element(tag, className, attributes = {}) {
    const node = root.document.createElement(tag);
    if (className) node.className = className;
    for (const [name, value] of Object.entries(attributes)) node.setAttribute(name, value);
    return node;
  }

  function create(options) {
    const {symbol, chartView, panel} = options;
    const body = panel.querySelector('.chart-workbench-body');
    const mainStage = panel.querySelector('#priceChartStage');
    const menu = root.document.getElementById('chartLayoutMenu');
    const mainRail = panel.querySelector('#drawingToolbarHost');
    const extraHost = element('div', 'chart-layout-extra');
    extraHost.hidden = true;
    mainStage.after(extraHost);

    let layout = Layout.normalizeLayout(null, options.interval());
    let saved = {};
    let activeIndex = 0;
    // Phones show one chart at a time: the one picked in the segmented control above the charts.
    let phoneFocus = 0;
    const picker = element('div', 'chart-layout-picker', {role: 'group', 'aria-label': i18n().t('multi.picker')});
    picker.hidden = true;
    body.before(picker);
    let saveTimer = null;
    // A layout change still waiting for its save goes out as the page closes (keepalive outlives the page).
    root.addEventListener('pagehide', () => {
      if (saveTimer) void save({keepalive: true});
    });
    const extras = new Map();
    // Chart 1's head row (its stock and interval), shown like the other charts' heads while several are on screen.
    const mainHead = header(0);
    mainHead.hidden = true;
    mainStage.before(mainHead);

    // ---- indicator limits (N5, R7): 40 per layout of several charts, 12 drawn on a chart that isn't active

    function chartsInOrder() {
      return [{index: 0, manager: chartView.indicatorManager},
        ...[...extras.values()].sort((a, b) => a.index - b.index).map(entry => ({index: entry.index, manager: entry.chart.indicatorManager}))];
    }

    function limited() {
      return Layout.isMulti(layout) && extras.size > 0;
    }

    function applyLimits() {
      limitsQueued = false;
      const list = chartsInOrder();
      const multi = limited();
      const counts = list.map(item => item.manager?.drawnIndicators?.().length || 0);
      const position = Math.max(0, list.findIndex(item => item.index === activeIndex));
      const limits = Layout.renderLimits(counts, position, multi);
      list.forEach((item, at) => {
        const limit = limits[at];
        const notes = [];
        if (multi && limit.inactiveHidden) notes.push(i18n().t('multi.hiddenInactive', limit.inactiveHidden));
        if (multi && limit.overCapHidden) notes.push(i18n().t('multi.overLimit', limit.overCapHidden));
        item.manager?.setRenderLimit?.(multi ? limit.render : Infinity, notes.join(' · '));
        // Charts that aren't active skip band and cloud fills (R7); activating one draws them again.
        item.manager?.setFillsOff?.(multi && at !== position);
      });
    }

    let limitsQueued = false;
    function scheduleLimits() {
      if (limitsQueued) return;
      limitsQueued = true;
      root.queueMicrotask(applyLimits);
    }

    // Adding indicators (one, or a saved set) is refused when the charts shown together would pass 40.
    function canAdd(adding) {
      if (!limited()) return true;
      const counts = chartsInOrder().map(item => item.manager?.indicators?.length || 0);
      return Layout.canAddIndicators(counts, adding, true);
    }

    function watchIndicators(manager) {
      if (!manager) return;
      manager.canAdd = canAdd;
      manager.onIndicatorsChanged = scheduleLimits;
    }
    watchIndicators(chartView.indicatorManager);

    // ---- crosshair and time links (chart-sync.js)

    const Sync = root.StockWatchChartSync;
    const timesCache = new WeakMap();

    // Bar times of a chart in seconds, kept until its candles change.
    function timesOf(instance) {
      const bars = instance.store?.bars?.() || [];
      const cached = timesCache.get(instance);
      if (cached && cached.length === bars.length && cached.first === bars[0]?.timestamp && cached.last === bars[bars.length - 1]?.timestamp) {
        return cached.times;
      }
      const times = bars.map(bar => bar.timestamp);
      timesCache.set(instance, {length: bars.length, first: bars[0]?.timestamp, last: bars[bars.length - 1]?.timestamp, times});
      return times;
    }

    function chartList() {
      return [{index: 0, instance: chartView},
        ...[...extras.values()].sort((a, b) => a.index - b.index).map(entry => ({index: entry.index, instance: entry.chart}))];
    }

    function linked(key) {
      return Boolean(Sync) && Layout.isMulti(layout) && extras.size > 0 && Boolean(layout.links[key]);
    }

    // A chart of another stock hides its horizontal crosshair line: the price would be the other stock's.
    const horizontalHidden = new Set();
    function showHorizontal(instance, visible) {
      if (visible !== horizontalHidden.has(instance)) return;
      instance.chart?.applyOptions({crosshair: {horzLine: {visible, labelVisible: visible}}});
      if (visible) horizontalHidden.delete(instance);
      else horizontalHidden.add(instance);
    }

    // What each linked chart's crosshair shows ({time, price}, or null once cleared), so a move that lands on the same
    // bar at the same price leaves it and its legends alone: a weekly chart's bar changes on one daily move in five, a
    // monthly chart's on one in twenty-one. A chart's entry is dropped while the pointer is on it.
    const shownCrosshair = new WeakMap();

    function clearCrosshair(instance) {
      if (shownCrosshair.get(instance) === null) return;
      shownCrosshair.set(instance, null);
      instance.chart?.clearCrosshairPosition?.();
      instance.clearValues?.();
      showHorizontal(instance, true);
    }

    let pendingCrosshair = null;
    let crosshairFrame = null;
    let applyingCrosshair = false;
    // While a chart is dragged (panned, or a drawing moved) the other charts show no crosshair: mirroring it every
    // frame on top of the time link's redraw cost three charts most of their frame budget (plan §6), and a drag moves
    // the view rather than reading values. It comes back with the next move after the pointer is released.
    let pointerHeld = false;
    let crosshairsCleared = false;
    function onCrosshair(sourceIndex, param) {
      if (applyingCrosshair || !linked('crosshair')) return;
      if (pointerHeld) {
        if (!crosshairsCleared) {
          crosshairsCleared = true;
          chartList().forEach(({index, instance}) => { if (index !== sourceIndex && instance.chart) clearCrosshair(instance); });
        }
        return;
      }
      crosshairsCleared = false;
      pendingCrosshair = {sourceIndex, param};
      if (crosshairFrame === null) crosshairFrame = root.requestAnimationFrame(applyCrosshair);
    }
    // The charts a drag left behind (see pacedTargets) catch up as soon as it ends.
    const dragEnded = () => {
      pointerHeld = false;
      if (behind.size) scheduleRangeSync();
    };
    root.addEventListener('pointerup', dragEnded, true);
    root.addEventListener('pointercancel', dragEnded, true);

    // LWC raises no crosshair event for a position set in code (R9), so legends are moved with showValuesAt.
    function applyCrosshair() {
      crosshairFrame = null;
      const pending = pendingCrosshair;
      pendingCrosshair = null;
      if (!pending || !linked('crosshair')) return;
      applyingCrosshair = true;
      try {
        const list = chartList();
        const source = list.find(item => item.index === pending.sourceIndex)?.instance;
        const param = pending.param;
        const t = source && param?.point && param.time !== undefined ? Sync.toSeconds(param.time) : NaN;
        if (source) {
          shownCrosshair.delete(source);
          showHorizontal(source, true);
        }
        list.forEach(({index, instance}) => {
          if (index === pending.sourceIndex || !instance.chart || !instance.priceSeries) return;
          if (!Number.isFinite(t) || instance.priceOnlyActive?.()) {
            clearCrosshair(instance);
            return;
          }
          const at = Sync.mapIndex(timesOf(instance), t, Sync.relation(source.interval, instance.interval));
          const bar = at >= 0 ? instance.store.bars()[at] : null;
          if (!bar) {
            clearCrosshair(instance);
            return;
          }
          const sameSymbol = instance.symbol === source.symbol;
          const raw = sameSymbol ? source.priceSeries?.coordinateToPrice(param.point.y) : null;
          const price = Number.isFinite(raw) ? raw : bar.close;
          const shown = shownCrosshair.get(instance);
          showHorizontal(instance, sameSymbol);
          if (shown?.time === bar.time && shown.price === price) return;
          shownCrosshair.set(instance, {time: bar.time, price});
          instance.chart.setCrosshairPosition(price, bar.time, instance.priceSeries);
          if (shown?.time !== bar.time) instance.showValuesAt(bar.time);
        });
      } finally {
        applyingCrosshair = false;
      }
    }

    // The chart the user is moving drives the time link; the charts it moves are not heard back.
    let driver = 0;
    let rangeFrame = null;
    let rangeHeld = 0;
    // Charts not yet moved to the driver's latest range.
    const behind = new Set();
    function onRange(sourceIndex) {
      if (sourceIndex !== driver || rangeHeld > 0 || !linked('time')) return;
      lineUpCharts();
    }

    // Every linked chart moves to the driver's range on the next frame: after the driver moves, or a chart loads.
    function lineUpCharts() {
      chartList().forEach(({index}) => { if (index !== driver) behind.add(index); });
      scheduleRangeSync();
    }

    function applyRange(time) {
      rangeFrame = null;
      if (rangeHeld > 0 || !linked('time')) return;
      const list = chartList();
      const source = list.find(item => item.index === driver)?.instance;
      if (!source?.chart || source.priceOnlyActive?.()) return;
      const targets = list.filter(({index, instance}) => index !== driver && behind.has(index) && instance.chart && !instance.priceOnlyActive?.());
      const sourceView = {times: timesOf(source), interval: source.interval, range: source.chart.timeScale().getVisibleLogicalRange()};
      pacedTargets(targets, time).forEach(({index, instance}) => {
        behind.delete(index);
        const timeScale = instance.chart.timeScale();
        const next = Sync.linkedRange({source: sourceView,
          target: {times: timesOf(instance), interval: instance.interval, range: timeScale.getVisibleLogicalRange()},
          sameSeries: instance.symbol === source.symbol && instance.interval === source.interval});
        if (next) timeScale.setVisibleLogicalRange(next);
      });
      // Charts left behind follow on the next frames, whether or not the driver moves again.
      if ([...behind].some(index => targets.some(target => target.index === index))) scheduleRangeSync();
      else behind.clear();
    }

    // Pacing (plan §6). Every linked chart redraws in full when its range changes, so with the time link on a drag
    // costs about one chart's redraw per chart on screen, every frame. (Lightweight Charts 5.2.1 even redraws it twice,
    // on two frames in a row: it applies a range while painting, and that asks for another paint.) While the browser
    // keeps up, every linked chart follows on every frame. Once a drag's frames run long (a slow CPU), the chart under
    // the pointer keeps its frame rate: the linked charts follow one at a time, two frames apart, and all catch up when
    // the pointer is released.
    const LONG_FRAME_MS = 25;
    const LONG_FRAMES_TO_PACE = 3;
    const FRAMES_BETWEEN = 2;
    let lastRangeTime = null;
    let longFrames = 0;
    let pacing = false;
    let framesToWait = 0;
    let lastFollowed = -1;
    function pacedTargets(targets, time) {
      const gap = Number.isFinite(time) && lastRangeTime !== null ? time - lastRangeTime : 0;
      lastRangeTime = Number.isFinite(time) ? time : null;
      if (!pointerHeld) return targets;
      // A pause in the pointer's movement is not a long frame.
      if (gap > LONG_FRAME_MS && gap < 120) longFrames++;
      if (longFrames >= LONG_FRAMES_TO_PACE) pacing = true;
      if (!pacing || !targets.length) return targets;
      if (framesToWait > 0) {
        framesToWait--;
        return [];
      }
      framesToWait = FRAMES_BETWEEN;
      const next = targets.find(target => target.index > lastFollowed) || targets[0];
      lastFollowed = next.index;
      return [next];
    }

    function startDrag() {
      pointerHeld = true;
      longFrames = 0;
      pacing = false;
      framesToWait = 0;
      lastRangeTime = null;
    }

    function scheduleRangeSync() {
      if (linked('time') && rangeFrame === null) rangeFrame = root.requestAnimationFrame(applyRange);
    }

    // While the date-range link sets every chart itself, the time link stays out of the way for two frames.
    function holdRangeLink() {
      rangeHeld++;
      root.requestAnimationFrame(() => root.requestAnimationFrame(() => { rangeHeld = Math.max(0, rangeHeld - 1); }));
    }

    function watchMoves(index, instance, stage) {
      instance.chart?.subscribeCrosshairMove(param => onCrosshair(index, param));
      instance.chart?.timeScale().subscribeVisibleLogicalRangeChange(() => onRange(index));
      const drive = () => { driver = index; };
      stage.addEventListener('pointerdown', event => {
        drive();
        if (event.button === 0) startDrag();
      }, true);
      stage.addEventListener('wheel', drive, {capture: true, passive: true});
      stage.addEventListener('touchstart', drive, {capture: true, passive: true});
    }
    watchMoves(0, chartView, mainStage);

    function managerOf(index) {
      return index === 0 ? chartView.drawingManager : extras.get(index)?.chart.drawingManager;
    }

    // ---- activation (R16): the previous chart's pending drawing edit is saved before another chart takes the keys.

    function activate(index) {
      if (index === activeIndex || (index !== 0 && !extras.has(index))) return;
      const previous = managerOf(activeIndex);
      if (previous) {
        root.clearTimeout(previous.persistTimer);
        void previous.persist?.();
      }
      activeIndex = index;
      driver = index;
      root.StockWatchDrawing?.setActive(managerOf(index) || null);
      paintActive();
      placeRail();
      scheduleLimits();
      options.activeChanged?.(index === 0 ? chartView : extras.get(index).chart);
    }

    // The drawing rail belongs to the active chart: another chart's rail takes chart 1's place beside the charts.
    function placeRail() {
      const multi = Layout.isMulti(layout);
      extras.forEach(entry => {
        const active = multi && entry.index === activeIndex;
        if (active && entry.rail.previousElementSibling !== mainRail) mainRail.after(entry.rail);
        if (!active && entry.rail.parentElement !== entry.section) entry.section.append(entry.rail);
        entry.rail.hidden = !active;
      });
      if (mainRail) mainRail.hidden = multi && activeIndex !== 0;
      syncRailOpen();
    }

    // On phones the rail folds away behind the drawing-tools button, which opens chart 1's rail host; the active
    // chart's rail follows it.
    function syncRailOpen() {
      const open = Boolean(mainRail?.classList.contains('is-open'));
      extras.forEach(entry => entry.rail.classList.toggle('is-open', open));
    }
    if (mainRail && typeof root.MutationObserver === 'function') {
      new root.MutationObserver(syncRailOpen).observe(mainRail, {attributes: true, attributeFilter: ['class']});
    }

    function paintActive() {
      const multi = Layout.isMulti(layout);
      mainStage.classList.toggle('is-active-chart', multi && activeIndex === 0);
      if (multi && activeIndex === 0) mainStage.setAttribute('aria-current', 'true');
      else mainStage.removeAttribute('aria-current');
      extras.forEach((entry, index) => {
        entry.section.classList.toggle('is-active-chart', index === activeIndex);
        if (index === activeIndex) entry.section.setAttribute('aria-current', 'true');
        else entry.section.removeAttribute('aria-current');
      });
    }

    mainStage.addEventListener('pointerdown', () => activate(0), true);
    mainStage.addEventListener('focusin', () => activate(0));
    root.document.addEventListener('keydown', event => {
      if (!event.altKey || event.ctrlKey || event.metaKey || !Layout.isMulti(layout)) return;
      const index = ['Digit1', 'Digit2', 'Digit3', 'Digit4'].indexOf(event.code);
      if (index < 0 || index >= layout.slots.length) return;
      event.preventDefault();
      activate(index);
      (index === 0 ? mainStage : extras.get(index)?.stage)?.focus({preventScroll: true});
    });

    // ---- one extra chart

    function slotLabel(index) {
      const slot = layout.slots[index];
      return Layout.slotLabel(index, Layout.slotSymbol(slot, symbol), i18n().t(`multi.interval.${slot.interval}`),
        i18n().t('multi.slotLabel'));
    }

    function header(index) {
      const slot = layout.slots[index];
      const head = element('div', index === 0 ? 'chart-layout-slot-head chart-layout-main-head' : 'chart-layout-slot-head');
      // The stock this chart shows; its button opens a compare-style search (plan §5).
      const name = element('button', 'chart-layout-slot-symbol', {type: 'button', 'aria-haspopup': 'dialog',
        title: i18n().t('multi.changeSymbol')});
      name.textContent = Layout.slotSymbol(slot, symbol);
      name.addEventListener('click', () => openSymbolDialog(index));
      const intervals = element('div', 'chart-layout-slot-intervals', {role: 'group', 'aria-label': i18n().t('multi.intervals')});
      for (const interval of Layout.INTERVALS) {
        const button = element('button', 'view-toggle chart-range-button', {type: 'button', 'aria-pressed': String(interval === slot.interval)});
        button.classList.toggle('active', interval === slot.interval);
        button.textContent = i18n().t(`multi.intervalShort.${interval}`);
        button.title = i18n().t(`multi.interval.${interval}`);
        button.addEventListener('click', () => changeInterval(index, interval));
        intervals.append(button);
      }
      head.append(name, intervals);
      if (index === 0) {
        // Chart 1 stays; its head sits outside its stage, so it says which chart it belongs to and activates it.
        head.setAttribute('role', 'group');
        head.setAttribute('aria-label', slotLabel(0));
        head.addEventListener('pointerdown', () => activate(0), true);
        return head;
      }
      const remove = element('button', 'chart-icon-button chart-layout-slot-remove', {type: 'button',
        'aria-label': i18n().t('multi.remove'), title: i18n().t('multi.remove')});
      remove.textContent = '×';
      remove.addEventListener('click', () => removeChart(index));
      head.append(remove);
      return head;
    }

    // An extra chart follows its box: the grid switching between side by side and stacked, the window, the splitter.
    const resizing = new Set();
    let resizeFrame = null;
    function resizeExtras() {
      resizeFrame = null;
      resizing.forEach(target => {
        const entry = [...extras.values()].find(item => item.container === target || item.priceOnlyContainer === target);
        if (!entry || !target.clientWidth || !target.clientHeight) return;
        const chart = target === entry.container ? entry.chart.chart : entry.chart.priceOnly?.chart;
        chart?.resize(target.clientWidth, target.clientHeight);
      });
      resizing.clear();
    }
    const boxes = typeof root.ResizeObserver === 'function' ? new root.ResizeObserver(records => {
      records.forEach(record => resizing.add(record.target));
      if (resizeFrame === null) resizeFrame = root.requestAnimationFrame(resizeExtras);
    }) : null;

    function build(index) {
      const section = element('section', 'chart-layout-slot', {role: 'group', 'data-slot': String(index + 1)});
      section.setAttribute('aria-label', slotLabel(index));
      const stage = element('div', 'price-chart-stage chart-layout-slot-stage', {tabindex: '-1'});
      const container = element('div', 'price-chart-container');
      const priceOnlyContainer = element('div', 'price-only-chart-container');
      priceOnlyContainer.hidden = true;
      const priceOnlyLegend = element('div', 'price-only-legend', {'aria-live': 'polite'});
      priceOnlyLegend.hidden = true;
      // The rail of an extra chart is built but hidden until the rail follows the active chart.
      const toolbarHost = element('div', 'chart-drawing-rail-host chart-layout-slot-rail');
      toolbarHost.hidden = true;
      const message = element('p', 'chart-layout-slot-message', {role: 'status'});
      message.hidden = true;
      stage.append(container, priceOnlyContainer, priceOnlyLegend);
      section.append(header(index), stage, message, toolbarHost);
      section.dataset.slotIndex = String(index);
      // Charts are built as their turn comes, so each goes in before the first chart with a higher number.
      const after = [...extraHost.children].find(child => Number(child.dataset.slotIndex) > index);
      extraHost.insertBefore(section, after || null);
      matchHeight(stage);

      const scope = Layout.slotScope(index);
      const store = new root.StockWatchCandleStore();
      const chart = new root.StockWatchChartInstance({
        symbol: Layout.slotSymbol(layout.slots[index], symbol),
        interval: () => layout.slots[index].interval,
        store,
        scope,
        typeDefaults: chartView.indicatorManager?.sharedDefaults || null,
        ownsTypeDefaults: false,
        activateOnHover: false,
        indicatorFetchers: {layout: async () => saved[scope] || null},
        parts: {stage, container, priceOnlyContainer, priceOnlyLegend, body: section, toolbarHost},
        hooks: {
          status: options.status,
          // The chart type, volume, price scale and data window saved with this chart's layout.
          layoutLoaded: saved => {
            if (typeof saved?.chartType === 'string') chart.setChartType(root.StockWatchChartInstance.chartType(saved.chartType));
            if (typeof saved?.volume === 'boolean' && saved.volume !== chart.volumeEnabled) chart.setVolumeEnabled(saved.volume, false);
            if (saved?.scale && typeof saved.scale === 'object') chart.setSavedScale(saved.scale);
            if (saved?.dataWindow === true) chart.indicatorManager?.toggleDataWindow(true);
            if (activeIndex === index) options.activeChanged?.(chart);
          },
          scaleChanged: () => {
            if (activeIndex === index) options.activeChanged?.(chart);
          }
        }
      });
      chart.mount();
      chart.createDrawingManager({});
      chart.createIndicatorManager();
      watchIndicators(chart.indicatorManager);
      chart.chart.timeScale().subscribeVisibleLogicalRangeChange(range => {
        if (range && range.from < HISTORY_PREFETCH_BARS) void loadOlder(entry);
      });
      watchMoves(index, chart, stage);
      const entry = {index, section, stage, container, priceOnlyContainer, message, rail: toolbarHost, store, chart, controller: null};
      boxes?.observe(container);
      boxes?.observe(priceOnlyContainer);
      section.addEventListener('pointerdown', () => activate(index), true);
      section.addEventListener('focusin', () => activate(index));
      extras.set(index, entry);
      void load(entry);
      return entry;
    }

    /** Removes an extra chart; the promise settles once a pending save of its indicators has gone out. */
    function dispose(entry) {
      let flushed = null;
      entry.controller?.abort();
      boxes?.unobserve(entry.container);
      boxes?.unobserve(entry.priceOnlyContainer);
      if (activeIndex === entry.index) activate(0);
      const drawings = entry.chart.drawingManager;
      if (drawings) {
        root.clearTimeout(drawings.persistTimer);
        void drawings.persist?.();
      }
      // Its indicators: a pending save goes out now, and the layout is kept for when this chart comes back.
      const indicators = entry.chart.indicatorManager;
      if (indicators) {
        if (indicators.saveTimer) {
          root.clearTimeout(indicators.saveTimer);
          flushed = indicators.saveLayout?.() || null;
        }
        if (typeof indicators.snapshot === 'function') saved[Layout.slotScope(entry.index)] = JSON.parse(JSON.stringify(indicators.snapshot()));
      }
      indicators?.destroy?.();
      drawings?.destroy?.();
      entry.chart.chart?.remove();
      entry.section.remove();
      entry.rail.remove();
      extras.delete(entry.index);
      return flushed;
    }

    function showMessage(entry, text) {
      entry.message.textContent = text;
      entry.message.hidden = !text;
    }

    // Stored candles at once; the provider refresh runs behind them (refresh=background, R17).
    async function load(entry) {
      const slot = layout.slots[entry.index];
      const slotSymbol = Layout.slotSymbol(slot, symbol);
      entry.controller?.abort();
      const controller = new AbortController();
      entry.controller = controller;
      showMessage(entry, '');
      try {
        const response = await fetch(`/api/stocks/${encodeURIComponent(slotSymbol)}/candles?interval=${encodeURIComponent(slot.interval)}`
          + `&limit=${INITIAL_CANDLE_LIMIT}&refresh=background`, {credentials: 'same-origin', signal: controller.signal});
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        const page = await response.json();
        if (controller.signal.aborted) return;
        const candles = Array.isArray(page) ? page : (Array.isArray(page?.candles) ? page.candles : []);
        if (!candles.length) {
          showMessage(entry, page?.failureMessage || i18n().t('multi.noPrices'));
          return;
        }
        entry.store.replace(candles);
        entry.store.cursor = page?.nextCursor ?? Math.min(...candles.map(candle => candle.timestamp));
        entry.store.hasMore = Boolean(page?.hasMore) || candles.length >= INITIAL_CANDLE_LIMIT;
        entry.chart.setPriceSeriesData();
        entry.chart.indicatorManager?.refreshVolume?.();
        entry.chart.indicatorManager?.dataChanged?.();
        const count = entry.store.bars().length;
        entry.chart.chart.timeScale().setVisibleLogicalRange({from: Math.max(0, count - INITIAL_VISIBLE_CANDLES), to: count + 3});
        // With the time link on, a chart that has just loaded lines up with the one being moved.
        lineUpCharts();
      } catch (error) {
        if (error?.name === 'AbortError') return;
        showMessage(entry, i18n().t('multi.pricesFailed'));
      }
    }

    // Scrolling back loads older candles, as on chart 1; the view stays on the same bars.
    async function loadOlder(entry) {
      const store = entry.store;
      if (store.loadingOlder || !store.cursor || !store.hasMore) return;
      store.loadingOlder = true;
      const slot = layout.slots[entry.index];
      const cursor = store.cursor;
      try {
        const response = await fetch(`/api/stocks/${encodeURIComponent(Layout.slotSymbol(slot, symbol))}/candles`
          + `?interval=${encodeURIComponent(slot.interval)}&before=${encodeURIComponent(cursor)}&limit=${HISTORY_PAGE_LIMIT}`,
          {credentials: 'same-origin', signal: entry.controller?.signal});
        if (!response.ok) return;
        const page = await response.json();
        if (!extras.has(entry.index) || store.cursor !== cursor) return;
        const candles = Array.isArray(page?.candles) ? page.candles : [];
        if (!candles.length) {
          // While the provider is still filling the history, a later scroll asks again.
          store.hasMore = Boolean(page?.hasMore) && page?.source === 'CACHE_REFRESH_IN_PROGRESS';
          return;
        }
        const next = page.nextCursor ?? Math.min(...candles.map(candle => candle.timestamp));
        if (!Number.isFinite(next) || next >= cursor) {
          store.hasMore = false;
          return;
        }
        const timeScale = entry.chart.chart.timeScale();
        const range = timeScale.getVisibleLogicalRange();
        const added = store.prepend(candles);
        store.cursor = next;
        store.hasMore = Boolean(page.hasMore) || candles.length >= HISTORY_PAGE_LIMIT;
        entry.chart.setPriceSeriesData();
        entry.chart.indicatorManager?.refreshVolume?.();
        entry.chart.indicatorManager?.dataChanged?.();
        if (range && added) timeScale.setVisibleLogicalRange({from: range.from + added, to: range.to + added});
      } catch (error) {
        /* a later scroll tries again */
      } finally {
        store.loadingOlder = false;
      }
    }

    // ---- the toolbar's date ranges and go-to-date on the active extra chart

    // Loads older pages until `seconds` is on the chart, its history ends, or a page adds nothing.
    async function historyFrom(entry, seconds) {
      for (let attempt = 0; attempt < 200 && extras.get(entry.index) === entry; attempt++) {
        const bars = entry.store.bars();
        if (!bars.length || bars[0].timestamp <= seconds || !entry.store.hasMore) return;
        if (entry.store.loadingOlder) {
          await new Promise(resolve => root.setTimeout(resolve, 100));
          continue;
        }
        const before = bars.length;
        await loadOlder(entry);
        if (entry.store.bars().length === before) return;
      }
    }

    // The series the view moves along: the candles, or the bricks or columns of a price-only type.
    function timeline(instance) {
      const priceOnly = instance.priceOnlyActive();
      return {
        timeScale: (priceOnly ? instance.priceOnly.chart : instance.chart).timeScale(),
        times: priceOnly ? instance.priceOnly.items.map(item => item.timestamp) : timesOf(instance)
      };
    }

    // The date-range link: with the time link on, a range or a date applies to every chart in its own bars;
    // otherwise to the active chart only.
    function dateTargets() {
      const list = chartList();
      return linked('time') ? list : list.filter(item => item.index === activeIndex);
    }

    function handlesDates() {
      return activeIndex > 0 || linked('time');
    }

    async function historyFor(index, seconds, ensureMainHistory) {
      if (index === 0) await ensureMainHistory?.(seconds);
      else if (extras.has(index)) await historyFrom(extras.get(index), seconds);
    }

    async function showDateRange(preset, ensureMainHistory) {
      const active = chartList().find(item => item.index === activeIndex)?.instance;
      const bars = active?.store?.bars() || [];
      if (!bars.length) return;
      const start = root.StockWatchChartTypes.rangeStart(preset, bars[bars.length - 1].timestamp);
      const targets = dateTargets();
      holdRangeLink();
      await Promise.all(targets.map(item => historyFor(item.index, start ?? Number.NEGATIVE_INFINITY, ensureMainHistory)));
      holdRangeLink();
      targets.forEach(({instance}) => {
        if (!instance.chart) return;
        const view = timeline(instance);
        const range = Sync.rangeForDates(view.times, start);
        if (range) view.timeScale.setVisibleLogicalRange(range);
      });
    }

    /** Centres the charts on a day; true when the day is before a chart's history. */
    async function goToDate(seconds, ensureMainHistory) {
      const targets = dateTargets().filter(item => item.instance.chart && item.instance.store?.bars().length);
      if (!targets.length) return false;
      holdRangeLink();
      await Promise.all(targets.map(item => historyFor(item.index, seconds, ensureMainHistory)));
      holdRangeLink();
      let beforeHistory = false;
      targets.forEach(({instance}) => {
        const view = timeline(instance);
        const range = Sync.rangeAround(view.times, seconds, view.timeScale.getVisibleLogicalRange(), INITIAL_VISIBLE_CANDLES);
        if (range) view.timeScale.setVisibleLogicalRange(range);
        if (seconds < (instance.store.bars()[0]?.timestamp ?? Number.NEGATIVE_INFINITY)) beforeHistory = true;
      });
      return beforeHistory;
    }

    // Extra charts are as tall as chart 1, which the page sizes and the user can resize. Every chart has a head row,
    // so side by side they start and end on the same lines; in 1 + 2 the two charts beside chart 1 share its height.
    const heights = new Set();
    function slotHeight(stage) {
      // On a phone showing another chart, chart 1's stage is hidden but keeps the height the page gave it.
      const main = mainStage.getBoundingClientRect().height || mainStage.offsetHeight || parseFloat(mainStage.style.height) || 0;
      if (body.dataset.chartGrid !== 'one-two-columns') return main;
      const section = stage.parentElement;
      const gap = node => parseFloat(root.getComputedStyle(node).rowGap) || 0;
      const head = section?.querySelector('.chart-layout-slot-head')?.offsetHeight || 0;
      const column = mainHead.offsetHeight + gap(body) + main - gap(extraHost);
      return Math.max(120, Math.floor(column / 2 - head - (section ? gap(section) : 0)));
    }

    function sizeStages() {
      heights.forEach(stage => {
        if (!stage.isConnected) heights.delete(stage);
        else stage.style.height = `${slotHeight(stage)}px`;
      });
    }

    function matchHeight(stage) {
      heights.add(stage);
      stage.style.height = `${slotHeight(stage)}px`;
    }
    if (typeof root.ResizeObserver === 'function') new root.ResizeObserver(sizeStages).observe(mainStage);

    // ---- the layout

    function phone() {
      return Layout.viewport(root.innerWidth || 1280) === 'phone';
    }

    // Phones show one chart and tablets two (chart 1 and the one picked); the picker chooses.
    function rendered() {
      return Layout.renderedSlots(layout, root.innerWidth || 1280, phoneFocus);
    }

    // How the charts sit (Layout.arrangement): D·W·M and 1 + 2 use columns when the chart area is wide enough.
    function arrangement(shown) {
      return Layout.arrangement(layout.kind, shown.length, body.clientWidth || root.innerWidth || 1280);
    }

    function paintPicker(multi) {
      const shown = rendered();
      picker.hidden = !(multi && shown.length < layout.slots.length);
      if (picker.hidden) return;
      // Pressed: the charts on screen (on a tablet, chart 1 and the one picked).
      picker.replaceChildren(...layout.slots.map((_, index) => {
        const button = element('button', 'view-toggle', {type: 'button', 'aria-pressed': String(shown.includes(index))});
        button.classList.toggle('active', shown.includes(index));
        button.textContent = i18n().t('multi.chartN').replace('{0}', String(index + 1));
        button.addEventListener('click', () => {
          phoneFocus = index;
          render();
          activate(index);
        });
        return button;
      }));
    }

    function render() {
      const multi = Layout.isMulti(layout);
      if (phoneFocus >= layout.slots.length) phoneFocus = 0;
      const shown = multi ? rendered() : [0];
      // One chart on screen (a phone) uses the single-chart grid, so it gets the full width.
      body.dataset.chartGrid = arrangement(shown);
      extraHost.hidden = !shown.some(index => index > 0);
      paintMainHead();
      paintPicker(multi);
      const wanted = new Set(shown.filter(index => index > 0));
      extras.forEach(entry => {
        if (!wanted.has(entry.index)) dispose(entry);
      });
      wanted.forEach(index => {
        if (!extras.has(index)) build(index);
      });
      mainStage.hidden = !shown.includes(0);
      // Stacked charts split chart 1's height; the page sizes chart 1 and this sizes the others to match.
      const share = heightShare();
      if (share !== lastShare) {
        lastShare = share;
        options.layoutChanged?.();
      }
      sizeStages();
      scheduleLimits();
      paintMenu();
      paintActive();
      placeRail();
      paintShownInterval();
    }

    let lastShare = 1;
    /**
     * One image of the charts on screen, in their on-screen order and arrangement, or null with one chart on screen
     * (the page then takes the active chart's own image).
     */
    function layoutImage() {
      if (!Layout.isMulti(layout)) return null;
      const shown = rendered();
      if (shown.length < 2) return null;
      const views = shown.map(index => (index === 0 ? {instance: chartView, stage: mainStage}
        : {instance: extras.get(index)?.chart, stage: extras.get(index)?.stage})).filter(view => view.instance?.chart && view.stage);
      if (views.length < 2) return null;
      // Each chart's image goes where the chart sits on screen; its title band fits in the head row above the chart.
      const ratio = root.devicePixelRatio || 1;
      const boxes = views.map(view => view.stage.getBoundingClientRect());
      const left = Math.min(...boxes.map(box => box.left));
      const top = Math.min(...boxes.map(box => box.top));
      const tiles = [];
      const places = [];
      views.forEach((view, at) => {
        const tile = view.instance.imageCanvas({credit: false});
        if (!tile) return;
        tiles.push(tile);
        places.push({x: Math.round((boxes[at].left - left) * ratio), y: Math.round((boxes[at].top - top) * ratio)});
      });
      const instances = views.map(view => view.instance);
      const light = root.StockWatchCharts?.isLight?.();
      const styles = root.getComputedStyle(root.document.body);
      const canvas = root.StockWatchChartSnapshot.composeLayout({
        tiles, places, ratio,
        credit: i18n().t('sw.snapshot.credit'), background: light ? '#ffffff' : '#0d1117',
        color: styles.color || (light ? '#182230' : '#e8edf3'), mutedColor: light ? '#5b6573' : '#9aa4b2'
      });
      const name = root.StockWatchChartSnapshot.fileName(options.symbol, layout.kind === 'dwm' ? 'D-W-M' : instances.map(instance => instance.interval).join('+'));
      return {canvas, name};
    }

    /** What a share link of this layout holds, or null for one chart: every chart, shown or not on this screen. */
    function shareLayout() {
      if (!Layout.isMulti(layout)) return null;
      return {
        kind: layout.kind,
        links: {...layout.links},
        slots: layout.slots.map((slot, index) => ({
          scope: Layout.slotScope(index),
          symbol: Layout.slotSymbol(slot, options.symbol),
          interval: index === 0 ? options.interval() : slot.interval,
          chart: index === 0 ? chartView : extras.get(index)?.chart || null
        }))
      };
    }

    // Stacked charts split the chart height: two rows take half each, D·W·M in rows a third (each at least 260 px, CSS).
    function heightShare() {
      return Layout.isMulti(layout) ? Layout.heightShare(body.dataset.chartGrid) : 1;
    }

    function paintMenu() {
      if (!menu) return;
      const allowed = Layout.kindsFor(root.innerWidth || 1280);
      menu.querySelectorAll('[data-chart-layout]').forEach(button => {
        const kind = button.dataset.chartLayout;
        button.hidden = !allowed.includes(kind);
        button.setAttribute('aria-pressed', String(kind === layout.kind));
        button.classList.toggle('is-selected', kind === layout.kind);
      });
      const links = menu.querySelector('[data-chart-links]');
      if (links) links.hidden = !Layout.isMulti(layout);
      menu.querySelectorAll('[data-chart-link]').forEach(button => {
        const on = Boolean(layout.links[button.dataset.chartLink]);
        button.setAttribute('aria-pressed', String(on));
        button.classList.toggle('is-selected', on);
        // D·W·M keeps its three intervals, so the interval link stays off there.
        button.disabled = button.dataset.chartLink === 'interval' && layout.kind === 'dwm';
      });
    }

    function scheduleSave() {
      root.clearTimeout(saveTimer);
      saveTimer = null;
      saveTimer = root.setTimeout(() => {
        saveTimer = null;
        void save();
      }, SAVE_DELAY_MS);
    }

    async function save({keepalive = false} = {}) {
      root.clearTimeout(saveTimer);
      saveTimer = null;
      try {
        const response = await fetch(`/api/chart-state/layouts/${Layout.LAYOUT_SCOPE}`, {
          method: 'PUT', credentials: 'same-origin', headers: options.headers(), body: JSON.stringify(layout), keepalive
        });
        return response.ok;
      } catch (error) {
        return false;
      }
    }

    function setKind(kind) {
      const next = Layout.setKind(layout, kind);
      if (next === layout) return;
      const before = layout;
      layout = next;
      // D·W·M puts chart 1 on daily, and the other charts' intervals may have changed.
      if (layout.slots[0].interval !== options.interval()) options.changePageInterval?.(layout.slots[0].interval);
      layout.slots.forEach((slot, at) => {
        if (at > 0 && extras.has(at) && before.slots[at] && slot.interval !== before.slots[at].interval) dispose(extras.get(at));
      });
      if (!layout.slots[activeIndex]) activate(0);
      render();
      scheduleSave();
    }

    /**
     * A new layout from an interval, symbol or link change: chart 1's interval is the page's own switch (with the
     * interval link on the page moves too), and an extra chart whose stock or interval changed is built again.
     */
    function applyLayout(next, fromPage = false) {
      if (next === layout) return;
      const before = layout;
      layout = next;
      if (!fromPage && layout.slots[0].interval !== before.slots[0].interval) options.changePageInterval?.(layout.slots[0].interval);
      layout.slots.forEach((slot, at) => {
        const old = before.slots[at];
        if (at === 0 || !old || !extras.has(at)) return;
        if (slot.interval === old.interval && Layout.slotSymbol(slot, symbol) === Layout.slotSymbol(old, symbol)) return;
        const wasActive = activeIndex === at;
        dispose(extras.get(at));
        build(at);
        if (wasActive) activate(at);
      });
      paintMenu();
      paintActive();
      paintMainHead();
      paintShownInterval();
      scheduleSave();
    }

    function changeInterval(index, interval, fromPage = false) {
      applyLayout(Layout.changeInterval(layout, index, interval), fromPage);
    }

    // Chart 1's head row shows while several charts are on screen, with its interval pressed.
    function paintMainHead() {
      mainHead.hidden = !Layout.isMulti(layout) || body.dataset.chartGrid === '1';
      mainHead.setAttribute('aria-label', slotLabel(0));
      mainHead.querySelectorAll('.chart-layout-slot-intervals button').forEach((button, at) => {
        const on = Layout.INTERVALS[at] === layout.slots[0].interval;
        button.setAttribute('aria-pressed', String(on));
        button.classList.toggle('active', on);
      });
    }

    // The page's interval buttons act on the chart on screen: chart 1, or on a phone the chart picked to show.
    function intervalTarget() {
      const shown = Layout.isMulti(layout) ? rendered() : [0];
      return shown.length === 1 ? shown[0] : 0;
    }

    function paintShownInterval() {
      options.intervalShown?.(layout.slots[intervalTarget()]?.interval || options.interval());
    }

    /** An interval from the page's buttons for the chart on screen; false when that is chart 1 (the page's own). */
    function changeShownInterval(interval) {
      const index = intervalTarget();
      if (index === 0) return false;
      changeInterval(index, interval);
      return true;
    }

    // ---- a chart's stock: a compare-style search; with the symbol link on, the page opens the stock instead

    const symbolDialog = root.document.getElementById('chartSlotSymbolDialog');
    let symbolTarget = 1;
    let symbolSearchTimer = null;
    let symbolSearchSequence = 0;

    function symbolPart(id) {
      return symbolDialog?.querySelector(`#${id}`);
    }

    function openSymbolDialog(index) {
      if (!symbolDialog) return;
      symbolTarget = index;
      const input = symbolPart('chartSlotSymbolInput');
      input.value = '';
      symbolPart('chartSlotSymbolError').textContent = '';
      symbolPart('chartSlotSymbolResults').replaceChildren();
      symbolPart('chartSlotSymbolHelp').textContent = layout.links.symbol
        ? i18n().t('multi.symbolLinked') : i18n().t('multi.symbolOwn', symbol);
      symbolDialog.showModal();
      input.focus();
    }

    async function chooseSymbol(value) {
      const result = Layout.changeSymbol(layout, symbolTarget, value);
      if (!result.navigate && result.layout === layout) {
        symbolPart('chartSlotSymbolError').textContent = i18n().t('sw.compare.invalid');
        symbolPart('chartSlotSymbolInput').focus();
        return;
      }
      symbolDialog.close();
      if (result.navigate) {
        if (result.navigate === String(symbol).toUpperCase()) return;
        await save();
        root.location.assign(`/stock/${encodeURIComponent(result.navigate)}`);
        return;
      }
      applyLayout(result.layout);
    }

    async function searchSymbols(query) {
      const sequence = ++symbolSearchSequence;
      const results = symbolPart('chartSlotSymbolResults');
      try {
        const response = await fetch(`/api/stocks/search/local?q=${encodeURIComponent(query)}`, {credentials: 'same-origin'});
        const items = response.ok ? await response.json() : [];
        if (sequence !== symbolSearchSequence) return;
        results.replaceChildren(...(Array.isArray(items) ? items : []).slice(0, 8).map(item => {
          const option = element('button', 'compare-symbol-option', {type: 'button', role: 'option'});
          const code = element('strong');
          code.textContent = String(item.symbol || '');
          const name = element('span');
          name.textContent = String(item.name || '');
          option.append(code, name);
          option.addEventListener('click', () => void chooseSymbol(code.textContent));
          return option;
        }));
      } catch (error) {
        results.replaceChildren();
      }
    }

    if (symbolDialog) {
      const input = symbolPart('chartSlotSymbolInput');
      input.addEventListener('input', () => {
        symbolPart('chartSlotSymbolError').textContent = '';
        root.clearTimeout(symbolSearchTimer);
        const query = input.value.trim();
        if (!query) {
          symbolPart('chartSlotSymbolResults').replaceChildren();
          return;
        }
        symbolSearchTimer = root.setTimeout(() => void searchSymbols(query), 200);
      });
      symbolPart('chartSlotSymbolForm').addEventListener('submit', event => {
        event.preventDefault();
        void chooseSymbol(input.value);
      });
      symbolDialog.querySelectorAll('[data-chart-slot-symbol-close]').forEach(button => button.addEventListener('click', () => symbolDialog.close()));
    }

    const EMPTY_LAYOUT = Object.freeze({version: 1, indicators: [], paneHeights: {}, extras: {}});

    function putLayout(scope, payload) {
      return fetch(`/api/chart-state/layouts/${scope}`, {method: 'PUT', credentials: 'same-origin', headers: options.headers(),
        body: JSON.stringify(payload)}).then(response => response.ok, () => false);
    }

    function removeChart(index) {
      const count = layout.slots.length;
      layout = Layout.removeSlot(layout, index);
      // Charts after the removed one move up a place and are built again with their new scopes. Each chart's
      // indicators are saved under its place, so they move up with it and the place left free at the end is cleared,
      // once any pending save has gone out.
      const flushed = [...extras.values()].map(dispose);
      const moved = [];
      for (let at = index; at < count - 1; at++) {
        saved[Layout.slotScope(at)] = saved[Layout.slotScope(at + 1)] || EMPTY_LAYOUT;
        moved.push(Layout.slotScope(at));
      }
      if (moved.length) {
        saved[Layout.slotScope(count - 1)] = EMPTY_LAYOUT;
        moved.push(Layout.slotScope(count - 1));
      }
      activeIndex = 0;
      render();
      scheduleSave();
      void Promise.allSettled(flushed).then(() => Promise.all(moved.map(scope => putLayout(scope, saved[scope]))));
    }

    menu?.addEventListener('click', event => {
      // A link toggle keeps the menu open, so both can be set in one go.
      const link = event.target.closest('[data-chart-link]');
      if (link) {
        applyLayout(Layout.setLink(layout, link.dataset.chartLink, link.getAttribute('aria-pressed') !== 'true'));
        return;
      }
      const button = event.target.closest('[data-chart-layout]');
      if (!button) return;
      setKind(button.dataset.chartLayout);
      menu.removeAttribute('open');
    });
    root.addEventListener('resize', () => {
      if (Layout.isMulti(layout)) render();
    });
    root.addEventListener('stockwatch:themechange', event => extras.forEach(entry => entry.chart.applyTheme(event.detail?.theme)));

    // One read for chart 1's neighbours and the layout itself (GET /api/chart-state/layouts?scopes=…).
    async function start() {
      try {
        const response = await fetch(`/api/chart-state/layouts?scopes=${Layout.scopesToRead().join(',')}`, {credentials: 'same-origin'});
        if (response.ok) {
          const result = await response.json();
          saved = {};
          (result.layouts || []).forEach(entry => { saved[entry.scope] = entry.payload; });
        }
      } catch (error) {
        saved = {};
      }
      layout = Layout.normalizeLayout(saved[Layout.LAYOUT_SCOPE], options.interval());
      // A saved D·W·M view opens with chart 1 on its own interval.
      if (layout.kind === 'dwm' && layout.slots[0].interval !== options.interval()) options.changePageInterval?.(layout.slots[0].interval);
      render();
    }

    function pageIntervalChanged(interval) {
      if (layout.slots[0].interval === interval) return;
      changeInterval(0, interval, true);
    }

    void start();
    return {
      layout: () => layout,
      activeIndex: () => activeIndex,
      // The chart the toolbar acts on: chart 1's instance, or the active extra chart's.
      activeChart: () => (activeIndex === 0 ? chartView : extras.get(activeIndex)?.chart || chartView),
      activate,
      setKind,
      pageIntervalChanged,
      changeShownInterval,
      showDateRange,
      goToDate,
      handlesDates,
      layoutImage,
      shareLayout,
      heightShare
    };
  }

  const StockMultiChart = {create};
  if (typeof module !== 'undefined' && module.exports) module.exports = StockMultiChart;
  else root.StockWatchStockMultiChart = StockMultiChart;
})(typeof window === 'undefined' ? globalThis : window);
