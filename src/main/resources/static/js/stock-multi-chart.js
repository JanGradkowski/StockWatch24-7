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
    let replaying = false;
    // Chart 1's own interval while replay borrows the active chart's.
    let replayRestore = null;
    const extras = new Map();

    // ---- indicator limits (N5, R7): 40 per layout of several charts, 12 drawn on a chart that isn't active

    function chartsInOrder() {
      return [{index: 0, manager: chartView.indicatorManager},
        ...[...extras.values()].sort((a, b) => a.index - b.index).map(entry => ({index: entry.index, manager: entry.chart.indicatorManager}))];
    }

    function limited() {
      return Layout.isMulti(layout) && !replaying && extras.size > 0;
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
      root.StockWatchDrawing?.setActive(managerOf(index) || null);
      paintActive();
      placeRail();
      scheduleLimits();
      options.activeChanged?.(index === 0 ? chartView : extras.get(index).chart);
    }

    // The drawing rail belongs to the active chart: another chart's rail takes chart 1's place beside the charts.
    function placeRail() {
      const multi = Layout.isMulti(layout) && !replaying;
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
      const multi = Layout.isMulti(layout) && !replaying;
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
      const index = ['Digit1', 'Digit2', 'Digit3'].indexOf(event.code);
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
      const head = element('div', 'chart-layout-slot-head');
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
      const remove = element('button', 'chart-icon-button chart-layout-slot-remove', {type: 'button',
        'aria-label': i18n().t('multi.remove'), title: i18n().t('multi.remove')});
      remove.textContent = '×';
      remove.addEventListener('click', () => removeChart(index));
      head.append(name, intervals, remove);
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
      extraHost.append(section);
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
      const entry = {index, section, stage, container, priceOnlyContainer, message, rail: toolbarHost, store, chart, controller: null};
      boxes?.observe(container);
      boxes?.observe(priceOnlyContainer);
      section.addEventListener('pointerdown', () => activate(index), true);
      section.addEventListener('focusin', () => activate(index));
      extras.set(index, entry);
      void load(entry);
      return entry;
    }

    function dispose(entry) {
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
          void indicators.saveLayout?.();
        }
        if (typeof indicators.snapshot === 'function') saved[Layout.slotScope(entry.index)] = JSON.parse(JSON.stringify(indicators.snapshot()));
      }
      indicators?.destroy?.();
      drawings?.destroy?.();
      entry.chart.chart?.remove();
      entry.section.remove();
      entry.rail.remove();
      extras.delete(entry.index);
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
    function timeline(entry) {
      const chart = entry.chart;
      const priceOnly = chart.priceOnlyActive();
      return {
        timeScale: (priceOnly ? chart.priceOnly.chart : chart.chart).timeScale(),
        times: priceOnly ? chart.priceOnly.items.map(item => item.timestamp) : entry.store.bars().map(bar => bar.timestamp)
      };
    }

    async function showDateRange(preset) {
      const entry = extras.get(activeIndex);
      const bars = entry?.store.bars() || [];
      if (!bars.length) return;
      const start = root.StockWatchChartTypes.rangeStart(preset, bars[bars.length - 1].timestamp);
      await historyFrom(entry, start ?? Number.NEGATIVE_INFINITY);
      const view = timeline(entry);
      const first = start === null ? 0 : Math.max(0, root.StockWatchChartTypes.nearestIndex(view.times, start));
      view.timeScale.setVisibleLogicalRange({from: first, to: view.times.length - 1 + 3});
    }

    /** Centres the active extra chart on a day; true when the day is before its history. */
    async function goToDate(seconds) {
      const entry = extras.get(activeIndex);
      if (!entry?.store.bars().length) return false;
      await historyFrom(entry, seconds);
      const view = timeline(entry);
      const index = root.StockWatchChartTypes.nearestIndex(view.times, seconds);
      const range = view.timeScale.getVisibleLogicalRange();
      const span = range ? Math.max(20, range.to - range.from) : INITIAL_VISIBLE_CANDLES;
      view.timeScale.setVisibleLogicalRange({from: index - span / 2, to: index + span / 2});
      return seconds < entry.store.bars()[0].timestamp;
    }

    // Extra charts are as tall as chart 1, which the page sizes and the user can resize.
    const heights = new Set();
    // Side by side, a chart's header counts towards its height, so both charts end on the same line.
    function slotHeight(stage) {
      const main = mainStage.getBoundingClientRect().height || mainStage.offsetHeight;
      if (layout.kind !== '2h') return main;
      const head = stage.parentElement?.querySelector('.chart-layout-slot-head');
      return Math.max(160, main - (head ? head.offsetHeight + 4 : 0));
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

    function rendered() {
      return Layout.renderedSlots(layout, root.innerWidth || 1280, phone() ? phoneFocus : activeIndex);
    }

    function paintPicker(multi) {
      picker.hidden = !(multi && phone());
      if (picker.hidden) return;
      picker.replaceChildren(...layout.slots.map((_, index) => {
        const button = element('button', 'view-toggle', {type: 'button', 'aria-pressed': String(index === phoneFocus)});
        button.classList.toggle('active', index === phoneFocus);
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
      const multi = Layout.isMulti(layout) && !replaying;
      if (phoneFocus >= layout.slots.length) phoneFocus = 0;
      const shown = multi ? rendered() : [0];
      // One chart on screen (a phone) uses the single-chart grid, so it gets the full width.
      body.dataset.chartGrid = shown.length > 1 ? layout.kind : '1';
      extraHost.hidden = !shown.some(index => index > 0);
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
      // The layout stays as saved while replaying, so its menu is put away until replay ends.
      if (menu) menu.hidden = replaying;
      paintMenu();
      paintActive();
      placeRail();
    }

    let lastShare = 1;
    function heightShare() {
      return Layout.isMulti(layout) && !replaying && layout.kind === '2v' && rendered().length > 1 ? 0.5 : 1;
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
      });
    }

    function scheduleSave() {
      root.clearTimeout(saveTimer);
      if (!Layout.shouldSaveLayout(replaying)) return;
      saveTimer = root.setTimeout(save, SAVE_DELAY_MS);
    }

    async function save() {
      root.clearTimeout(saveTimer);
      if (!Layout.shouldSaveLayout(replaying)) return false;
      try {
        const response = await fetch(`/api/chart-state/layouts/${Layout.LAYOUT_SCOPE}`, {
          method: 'PUT', credentials: 'same-origin', headers: options.headers(), body: JSON.stringify(layout)
        });
        return response.ok;
      } catch (error) {
        return false;
      }
    }

    function setKind(kind) {
      const next = Layout.setKind(layout, kind);
      if (next === layout) return;
      layout = next;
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
      scheduleSave();
    }

    function changeInterval(index, interval, fromPage = false) {
      applyLayout(Layout.changeInterval(layout, index, interval), fromPage);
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

    function removeChart(index) {
      layout = Layout.removeSlot(layout, index);
      // Charts after the removed one move up a place; rebuild them with their new scopes.
      [...extras.values()].forEach(dispose);
      activeIndex = 0;
      render();
      scheduleSave();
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
      render();
    }

    function pageIntervalChanged(interval) {
      // In replay chart 1 borrows an interval; the layout keeps its own.
      if (replaying || layout.slots[0].interval === interval) return;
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
      showDateRange,
      goToDate,
      heightShare,
      /**
       * Candle replay runs on chart 1 until replay knows several charts (R4, N4): the other charts are flushed and
       * put away, chart 1 takes the active chart's interval, and none of it is saved. Leaving replay brings the layout
       * back as it was, chart 1's interval included.
       */
      setReplaying(on) {
        const next = Boolean(on);
        if (next === replaying) return;
        if (next) {
          const multi = Layout.isMulti(layout);
          const collapse = Layout.replayCollapse(layout, activeIndex, symbol);
          root.clearTimeout(saveTimer);
          replaying = true;
          replayRestore = collapse.restoreInterval;
          render();
          if (!multi) return;
          if (collapse.otherSymbol) {
            options.status?.(i18n().t('multi.replayOtherSymbol', collapse.otherSymbol));
          } else {
            options.status?.(i18n().t('multi.replayCollapsed'));
            if (collapse.interval !== options.interval()) options.changePageInterval?.(collapse.interval);
          }
          return;
        }
        replaying = false;
        const restore = replayRestore;
        replayRestore = null;
        render();
        if (restore && Layout.isMulti(layout) && options.interval() !== restore) options.changePageInterval?.(restore);
      }
    };
  }

  const StockMultiChart = {create};
  if (typeof module !== 'undefined' && module.exports) module.exports = StockMultiChart;
  else root.StockWatchStockMultiChart = StockMultiChart;
})(typeof window === 'undefined' ? globalThis : window);
