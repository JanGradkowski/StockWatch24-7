// The stock page: its state, chart loading, toolbar, layout and demo trades. The scripts in stock-workspace/ load before
// this one and hold only functions, so everything they share with this file exists once this file has run.
  const i18n = window.StockWatchI18n;
  const encodedTicker = encodeURIComponent(ticker);
  const csrfToken = document.querySelector('meta[name="_csrf"]').content;
  const csrfHeader = document.querySelector('meta[name="_csrf_header"]').content;
  const stockPageLoader = document.getElementById('stockPageLoader');
  const stockLoaderStatus = document.getElementById('stockLoaderStatus');
  const stockWorkspace = document.querySelector('.stock-page');
  const stockLoaderBackground = stockPageLoader
    ? Array.from(document.body.children).filter(element => element !== stockPageLoader
      && !['SCRIPT', 'STYLE', 'LINK'].includes(element.tagName) && !element.inert)
    : [];
  stockLoaderBackground.forEach(element => { element.inert = true; });

  // Elliott structure labels stay English in the API (the script compares them); this shows their name.
  const ELLIOTT_STRUCTURE_KEYS = {
    'Motive 1-2-3-4-5': 'motive',
    'Motive diagonal 1-2-3-4-5': 'diagonal',
    'Motive leading diagonal 1-2-3-4-5': 'leadingDiagonal',
    'Motive ending diagonal 1-2-3-4-5': 'endingDiagonal',
    'Corrective zigzag A-B-C': 'zigzag',
    'Corrective flat A-B-C': 'flat',
    'Double zigzag W-X-Y': 'doubleZigzag',
    'Double-three combination W-X-Y': 'doubleThree',
    'Triple zigzag W-X-Y-X-Z': 'tripleZigzag',
    'Triple-three combination W-X-Y-X-Z': 'tripleThree',
    'Contracting triangle A-B-C-D-E': 'contractingTriangle',
    'Barrier triangle A-B-C-D-E': 'barrierTriangle',
    'Expanding triangle A-B-C-D-E': 'expandingTriangle',
    'Provisional motive 1-2-3-4-5': 'provisionalMotive',
    'Provisional corrective A-B-C': 'provisionalCorrective'
  };

  function structureName(label) {
    const key = ELLIOTT_STRUCTURE_KEYS[label];
    return key ? i18n.t(`sw.structure.${key}`) : label;
  }

  // Message-key suffix for a chart interval ('1d', '1wk', '1mo').
  function apiIntervalEnum(interval) {
    return ({ '1wk': 'WEEKLY', '1mo': 'MONTHLY' })[interval] || 'DAILY';
  }

  function tradeSignalDisplayLabel(value, lowercase = false) {
    const normalized = String(value || '').toUpperCase();
    if (normalized === 'SELL' || normalized === 'BUY') return i18n.t(lowercase ? `signalSideLower.${normalized}` : `signalSide.${normalized}`);
    return String(value || '');
  }

  document.querySelectorAll('[data-alert-signal="SELL"]').forEach(input => {
    const label = input.closest('label');
    const copy = label?.querySelector('.alert-eye-label');
    if (copy && copy.textContent.trim().toLowerCase() === i18n.t('sw.sellWord').toLowerCase()) copy.textContent = i18n.t('sw.sellShortWord');
    const ariaLabel = input.getAttribute('aria-label');
    if (ariaLabel) input.setAttribute('aria-label', ariaLabel.replace(new RegExp(i18n.t('sw.sellSignals'), 'gi'), i18n.t('sw.sellShortSignals')));
  });
  let stockLoaderFinished = false;
  const stockLoaderSafetyTimer = window.setTimeout(() => {
    finishStockPageLoading(i18n.t('sw.slowData'));
  }, 25000);

  function updateStockLoadingStatus(message) {
    if (!stockLoaderFinished && stockLoaderStatus) {
      stockLoaderStatus.textContent = message;
    }
  }

  function finishStockPageLoading(message) {
    if (stockLoaderFinished) return;
    stockLoaderFinished = true;
    window.clearTimeout(stockLoaderSafetyTimer);
    if (stockLoaderStatus) {
      stockLoaderStatus.textContent = message;
    }
    if (stockWorkspace) {
      stockWorkspace.setAttribute('aria-busy', 'false');
    }
    document.body.classList.remove('stock-is-loading');
    stockLoaderBackground.forEach(element => { element.inert = false; });
    if (stockPageLoader) {
      stockPageLoader.classList.add('is-complete');
      window.setTimeout(() => stockPageLoader.remove(), 700);
    }
  }

  function secureJsonHeaders() {
    return { 'Content-Type': 'application/json', [csrfHeader]: csrfToken };
  }

  const INITIAL_CANDLE_LIMIT = 1000;
  const INITIAL_VISIBLE_CANDLES = 150;
  const HISTORY_PAGE_LIMIT = 500;
  const HISTORY_PREFETCH_THRESHOLD = 120;

  let elliottConfirmationSeries;
  let historicalElliottSeries = [];
  let historicalElliottGroups = new Map();
  const ELLIOTT_CANDIDATE_COLOR = '#94a3b8';
  let harmonicFormationSeries = [];
  let harmonicFormationOverlays = [];
  let harmonicHitTargetFrame = null;
  let harmonicCardHovered = false;
  let harmonicCardPinned = false;
  let activeHarmonicOverlays = [];
  let activeHarmonicOverlayIndex = 0;
  let harmonicCardHideTimer = null;
  let elliottHierarchyOverlay = null;
  let elliottSignalCards = new Map();
  let activeElliottSegment = null;
  let elliottCardPinned = false;
  let elliottCardHovered = false;
  let elliottCardHideTimer = null;
  let elliottHitTargetFrame = null;
  let historicalCandlestickOverlayEnabled = false;
  let historicalCandlestickOverlayHistory = null;
  let historicalCandlestickOverlaySignals = [];
  let historicalCandlestickOverlayRequestSequence = 0;
  let historicalCandlestickHitTargetFrame = null;
  let historicalCandlestickTrendSeries = null;
  let historicalCandlestickFormationSeries = null;
  let activeHistoricalCandlestickSignals = [];
  let activeHistoricalCandlestickSignalIndex = 0;
  let historicalCandlestickCardPinned = false;
  let historicalCandlestickCardHovered = false;
  let historicalCandlestickCardHideTimer = null;
  let currentInterval = '1d';
  // Several charts on the page (charts.multi.enabled); null while that is off.
  let stockMultiChart = null;
  let pendingStockDemoTradeSide = 'BUY';
  let stockDemoTradeSizeMode = 'none';
  let pendingStockDemoTradeRequestId = null;
  let pendingStockDemoTradeInterval = '1d';
  let elliottOverlaysEnabled = true;
  let elliottSubwavesEnabled = false;
  let harmonicOverlaysEnabled = false;
  let chartLoadController = null;
  let chartRequestSequence = 0;
  let elliottRequestSequence = 0;
  let harmonicRequestSequence = 0;
  let patternRangeLoader = null;
  let patternRangeTimer = null;
  let patternRangeSignature = '';

  function visiblePatternRange(paddingCandles = 20) {
    const candles = candleStore.bars();
    if (!candles.length) return null;
    const visible = chartView.chart?.timeScale().getVisibleLogicalRange();
    const times = chartView.chart?.timeScale().getVisibleRange?.();
    const boundary = (time, inclusive) => {
      const date = chartTimeKey(time);
      let low = 0;
      let high = candles.length;
      while (low < high) {
        const middle = (low + high) >>> 1;
        const candleDate = chartTimeKey(candles[middle].time);
        if (candleDate < date || inclusive && candleDate === date) low = middle + 1;
        else high = middle;
      }
      return low;
    };
    const first = Math.max(0, (times ? boundary(times.from, false) : Math.floor(visible?.from ?? 0)) - paddingCandles);
    const last = Math.min(candles.length - 1,
            (times ? boundary(times.to, true) - 1 : Math.ceil(visible?.to ?? candles.length - 1)) + paddingCandles);
    if (first > last) return null;
    return {from: Number(candles[first].timestamp), to: Number(candles[last].timestamp)};
  }

  function loadPatternRange(family, interval) {
    patternRangeLoader ||= new PatternRangeLoader(encodedTicker);
    return patternRangeLoader.load(family, interval, visiblePatternRange());
  }

  function schedulePatternRangeRefresh() {
    clearTimeout(patternRangeTimer);
    patternRangeTimer = setTimeout(() => {
      const range = visiblePatternRange();
      if (!range || candleStore.fetching) return;
      const signature = `${currentInterval}:${range.from}:${range.to}`;
      if (signature === patternRangeSignature) return;
      patternRangeSignature = signature;
      void Promise.all([
        refreshHistoricalElliottOverlays(currentInterval),
        refreshHistoricalCandlestickOverlay(currentInterval),
        refreshHarmonicOverlays(currentInterval)
      ]);
    }, 180);
  }
  let historyRetryTimer = null;
  let historyRetryAttempts = 0;
  let anchoredVolumeProfileEnabled = false;
  let anchoredVolumeProfile = null;
  let anchoredVolumeProfileAnchorTimestamp = null;
  let anchoredVolumeProfileRequestSequence = 0;
  let anchoredVolumeProfileRenderFrame = null;
  const ANCHORED_PROFILE_RIGHT_OFFSET_BARS = 30;
  // The whole chart's height when the user set one with the resize handle; otherwise it fits the window.
  // Panes share it, so adding indicators never makes the chart taller (TradingView works the same way).
  let chosenChartHeight = null;
  let fittedWindowHeight = null;
  const CHART_HEIGHT_MAX_DEFAULT = 900;
  // The side panel's width when the user moved the splitter between it and the chart (they share a row from
  // 1360px); otherwise it is 440px. The chart takes the rest of the row. app.css applies the same limits, so a
  // width chosen on a large screen still leaves the chart 640px when the window narrows.
  let chosenSidePanelWidth = null;
  const SIDE_PANEL_WIDTH = { min: 360, max: 720, default: 440 };
  const CHART_MIN_WIDTH = 640;
  // A press on a resize handle changes nothing until the pointer has moved this far, so a click or a wobble
  // never leaves the chart a few pixels off its default.
  const RESIZE_DRAG_THRESHOLD = 4;
  let chartResizeObserver = null;
  let generalChartResizeFrame = null;

  // Bars, volume and history paging for the chart; every reader goes through candleStore.bars().
  const candleStore = new StockWatchCandleStore();

  // Colours and number formats shared with the chart instance.
  const priceColors = StockWatchChartInstance.priceColors;
  const formatPlainPrice = StockWatchChartInstance.formatPlainPrice;

  // The page's chart: series, chart type, scale, legends and managers. The page keeps the toolbar, the signal overlays,
  // data loading and the layout around it, and hears about changes through these hooks.
  const chartView = new StockWatchChartInstance({
    symbol: ticker,
    interval: () => currentInterval,
    store: candleStore,
    parts: {
      stage: document.getElementById('priceChartStage'),
      container: document.getElementById('priceChartContainer'),
      priceOnlyContainer: document.getElementById('priceOnlyChartContainer'),
      priceOnlyLegend: document.getElementById('priceOnlyLegend'),
      body: document.querySelector('.chart-workbench-body'),
      toolbarHost: document.getElementById('drawingToolbarHost')
    },
    hooks: {
      priceRepaint: () => {
        scheduleElliottHitTargetPositioning();
        scheduleHarmonicHitTargetPositioning();
        scheduleHistoricalCandlestickHitTargetPositioning();
        if (anchoredVolumeProfileEnabled) scheduleAnchoredVolumeProfileRender();
      },
      seriesReplaced: () => {
        scheduleAnchoredVolumeProfileRender();
        scheduleElliottHitTargetPositioning();
        scheduleHistoricalCandlestickHitTargetPositioning();
        scheduleHarmonicHitTargetPositioning();
      },
      // Candlestick signals describe real candles, so they need a chart that draws them.
      chartTypeChanging: type => {
        if (historicalCandlestickOverlayEnabled && !StockWatchChartTypes.isOhlc(type)) disableHistoricalCandlestickOverlay();
      },
      scaleChanged: () => updatePriceScaleButtons(),
      stageHeightChanged: () => updateStageHeight(),
      panesChanged: () => {
        updateStageHeight();
        updateChartSizeReset();
      },
      paneHeightsChanged: () => updateChartSizeReset(),
      layoutLoaded: extras => applyChartPreferences(extras),
      status: message => showChartStatus(message),
      demoTrade: ({ side, stop, target }) => openStockDemoTradeDialog(side, true, { stop, target }),
      drawingAlert: drawing => {
        if (typeof StockWatchChartAlerts !== 'undefined') StockWatchChartAlerts.openForDrawing(drawing);
      },
      indicatorAlert: typeof StockWatchChartAlerts === 'undefined' ? null : config => StockWatchChartAlerts.openForIndicator(config)
    }
  });

  const persistedAlertState = new Map();
  let alertStateLoaded = false;
  let alertSaveInProgress = false;
  let alertSavePromise = null;
  let outlookFollowStateLoaded = false;
  let technicalFollowAllBusy = false;
  let trackedAlertSummary = '';
  let pendingNavigationAction = null;
  let pageExitAllowed = false;
  let alertBeforeUnloadRegistered = false;
  let congressionalActivityEligible = false;
  let congressionalFollowing = false;
  let congressionalActivityBusy = false;
  let insiderActivityEligible = false;
  let insiderFollowing = false;
  let insiderActivityBusy = false;
  let historicalCandlestickRequestController = null;
  let selectedHistoricalCandlestickInterval = null;
  const HISTORICAL_CANDLESTICK_LOOKBACK_MIN = 1;
  const HISTORICAL_CANDLESTICK_LOOKBACK_MAX = 750;
  const HISTORICAL_CANDLESTICK_DEFAULT_LOOKBACKS = {
    '1d': 60,
    '1wk': 104,
    '1mo': 120
  };

  function showChartStatus(message) {
    const status = document.getElementById('chartStatus');
    if (!status) return;
    status.textContent = message || '';
    clearTimeout(showChartStatus.timer);
    if (message) showChartStatus.timer = setTimeout(() => { status.textContent = ''; }, 6000);
  }

  // ---- main price series and chart types

  /** Marks a chart type in the toolbar. */
  function paintChartType(next) {
    document.querySelectorAll('[data-chart-type]').forEach(button => {
      const active = button.dataset.chartType === next;
      // Not "active": that class marks menus with an overlay switched on.
      button.classList.toggle('is-selected', active);
      button.setAttribute('aria-pressed', String(active));
    });
    document.getElementById('chartTypeLabel').textContent = i18n.t(`sw.chartType.${next}`);
  }

  /**
   * Shows a chart type on a chart (chart 1 unless the toolbar acts on another) and marks it in the toolbar when that
   * chart is the active one; persist saves it with that chart's layout.
   */
  function setChartType(type, persist = true, target = chartView) {
    const next = StockWatchChartInstance.chartType(type);
    if (target === activeChart()) paintChartType(next);
    if (persist) target.indicatorManager?.setExtra('chartType', next);
    target.setChartType(next);
  }

  // ---- price-only view: Renko, Line break, Kagi, Point & Figure

  // ---- price scale

  function updatePriceScaleButtons() {
    const target = activeChart();
    target.syncAutoScale();
    const scale = target.scale;
    document.querySelectorAll('[data-chart-scale]').forEach(button => {
      const key = button.dataset.chartScale;
      const active = key === 'invert' ? scale.invert : (key === 'auto' ? scale.auto : scale.mode === key);
      button.classList.toggle('active', active);
      button.setAttribute('aria-pressed', String(active));
    });
  }

  function togglePriceScale(key) {
    activeChart().togglePriceScale(key);
    updatePriceScaleButtons();
  }

  // ---- date ranges

  /** Loads older pages until {@code seconds} is on the chart or the history ends. */
  async function ensureHistoryFrom(seconds) {
    const interval = currentInterval;
    let attempts = 0;
    let announced = false;
    while (attempts++ < 400 && candleStore.hasMore && currentInterval === interval
            && candleStore.bars().length && candleStore.bars()[0].timestamp > seconds) {
      if (!announced) {
        showChartStatus(i18n.t('sw.loadingOlderHistory'));
        announced = true;
      }
      if (candleStore.loadingOlder || candleStore.fetching) {
        await new Promise(resolve => setTimeout(resolve, 150));
        continue;
      }
      const before = candleStore.bars().length;
      await loadOlderData({ refreshOverlays: false });
      if (candleStore.bars().length === before && !candleStore.hasMore) break;
    }
    if (announced) {
      showChartStatus('');
      await Promise.all([
        refreshHistoricalElliottOverlays(interval),
        refreshHistoricalCandlestickOverlay(interval),
        refreshHarmonicOverlays(interval)
      ]);
    }
  }

  async function showDateRange(preset) {
    // Another chart is active, or the charts share dates: the layout moves them, each loading its own history.
    if (stockMultiChart?.handlesDates()) {
      await stockMultiChart.showDateRange(preset, ensureHistoryFrom);
      return;
    }
    if (!candleStore.bars().length) return;
    const last = candleStore.bars()[candleStore.bars().length - 1].timestamp;
    const start = StockWatchChartTypes.rangeStart(preset, last);
    await ensureHistoryFrom(start ?? Number.NEGATIVE_INFINITY);
    if (chartView.priceOnlyActive()) {
      const first = start === null ? 0 : chartView.priceOnly.items.findIndex(item => item.timestamp >= start);
      const from = first < 0 ? Math.max(0, chartView.priceOnly.items.length - 1) : first;
      chartView.priceOnly.chart.timeScale().setVisibleLogicalRange({ from, to: chartView.priceOnly.items.length - 1 + 3 });
      return;
    }
    if (start === null) {
      chartView.chart.timeScale().setVisibleLogicalRange({ from: 0, to: candleStore.bars().length - 1 + 3 });
      return;
    }
    const index = StockWatchChartTypes.nearestIndex(candleStore.bars().map(candle => candle.timestamp), start);
    chartView.chart.timeScale().setVisibleLogicalRange({ from: index, to: candleStore.bars().length - 1 + 3 });
  }

  /** Opened from a chart alert in Latest signals: show the candle that triggered it, then mark it read. */
  async function openChartAlertFromUrl() {
    const id = new URLSearchParams(window.location.search).get('chartAlert');
    if (!/^\d{1,18}$/.test(id || '')) return;
    try {
      const response = await fetch(`/api/chart-alerts/events/${id}`);
      if (response.ok) {
        const trigger = await response.json();
        const interval = { DAILY: '1d', WEEKLY: '1wk', MONTHLY: '1mo' }[trigger.interval] || '1d';
        if (interval !== currentInterval) await changeInterval(interval);
        await ensureHistoryFrom(trigger.candleTimestamp);
        const index = StockWatchChartTypes.nearestIndex(candleStore.bars().map(candle => candle.timestamp), trigger.candleTimestamp);
        if (index >= 0) {
          const range = chartView.chart.timeScale().getVisibleLogicalRange();
          const span = range ? Math.max(20, range.to - range.from) : INITIAL_VISIBLE_CANDLES;
          chartView.chart.timeScale().setVisibleLogicalRange({ from: index - span * 0.7, to: index + span * 0.3 });
        }
        showChartStatus(i18n.t('alert.status.opened', trigger.label));
        await fetch(`/api/chart-alerts/events/${id}/read`, { method: 'POST', headers: secureJsonHeaders() });
      }
    } catch (error) {
      console.warn('Chart alert could not be opened', error);
    }
    // The address keeps no reference to the alert once it has been shown.
    const url = new URL(window.location.href);
    url.searchParams.delete('chartAlert');
    window.history.replaceState(null, '', url);
  }

  async function goToDate(event) {
    event.preventDefault();
    const value = document.getElementById('goToDateInput').value;
    const seconds = Date.parse(`${value}T00:00:00Z`) / 1000;
    if (Number.isFinite(seconds) && stockMultiChart?.handlesDates()) {
      if (await stockMultiChart.goToDate(seconds, ensureHistoryFrom)) showChartStatus(i18n.t('sw.dateBeforeHistory'));
      return;
    }
    if (!Number.isFinite(seconds) || !candleStore.bars().length) return;
    await ensureHistoryFrom(seconds);
    if (seconds < candleStore.bars()[0].timestamp) showChartStatus(i18n.t('sw.dateBeforeHistory'));
    const chart = chartView.priceOnlyActive() ? chartView.priceOnly.chart : chartView.chart;
    const times = chartView.priceOnlyActive() ? chartView.priceOnly.items.map(item => item.timestamp) : candleStore.bars().map(candle => candle.timestamp);
    const index = StockWatchChartTypes.nearestIndex(times, seconds);
    const range = chart.timeScale().getVisibleLogicalRange();
    const span = range ? Math.max(20, range.to - range.from) : INITIAL_VISIBLE_CANDLES;
    chart.timeScale().setVisibleLogicalRange({ from: index - span / 2, to: index + span / 2 });
  }

  // ---- screenshot, full screen, data window

  // The image is of every chart on screen, laid out as they are; one chart gives an image of that chart.
  function chartImage() {
    return stockMultiChart?.layoutImage?.() || {canvas: activeChart().imageCanvas(), name: activeChart().imageName()};
  }

  function downloadChartImage() {
    const {canvas, name} = chartImage();
    if (canvas) StockWatchChartSnapshot.download(canvas, name);
  }

  // Runs inside the click, so Safari still counts the clipboard write as the user's own action.
  function copyChartImage() {
    const {canvas, name} = chartImage();
    if (!canvas) return;
    const fallBack = () => {
      StockWatchChartSnapshot.download(canvas, name);
      showChartStatus(i18n.t('sw.snapshot.copyFallback'));
    };
    if (!StockWatchChartSnapshot.canCopy()) {
      fallBack();
      return;
    }
    StockWatchChartSnapshot.copy(canvas).then(() => showChartStatus(i18n.t('sw.snapshot.copied')), fallBack);
  }

  function chartIsFullscreen() {
    return document.fullscreenElement === document.getElementById('priceChartPanel');
  }

  async function toggleChartFullscreen() {
    try {
      if (chartIsFullscreen()) await document.exitFullscreen();
      else await document.getElementById('priceChartPanel').requestFullscreen();
    } catch (error) {
      showChartStatus(i18n.t('sw.fullscreenUnavailable'));
    }
  }

  function onChartFullscreenChange() {
    const active = chartIsFullscreen();
    const button = document.getElementById('chartFullscreenButton');
    button.setAttribute('aria-pressed', String(active));
    button.title = i18n.t(active ? 'sw.exitFullscreen' : 'sw.fullscreen');
    button.setAttribute('aria-label', button.title);
    updateStageHeight();
  }

  function toggleDataWindow() {
    const manager = activeChart().indicatorManager;
    if (!manager) return;
    const open = manager.toggleDataWindow();
    document.getElementById('dataWindowToggle').setAttribute('aria-pressed', String(open));
    manager.setExtra('dataWindow', open);
  }

  // ---- stage height: one height for the whole chart, whatever panes it has

  /** Without a chosen height the chart fills the window below the panel heading, with room for its footer. */
  function defaultChartHeight() {
    fittedWindowHeight ??= window.innerHeight;
    const narrow = window.matchMedia?.('(max-width: 699px)').matches === true;
    return Math.round(Math.min(CHART_HEIGHT_MAX_DEFAULT, Math.max(narrow ? 360 : 420, fittedWindowHeight - 180)));
  }

  /** Phone address bars change the window height while scrolling; only a real resize refits the chart. */
  function refitChartToWindow() {
    if (chosenChartHeight !== null || fittedWindowHeight === null
        || Math.abs(window.innerHeight - fittedWindowHeight) < 150) return false;
    fittedWindowHeight = window.innerHeight;
    updateStageHeight();
    return true;
  }

  function currentChartHeight() {
    return chosenChartHeight ?? defaultChartHeight();
  }

  function updateStageHeight() {
    const stage = document.getElementById('priceChartStage');
    if (!stage) return;
    // Two stacked charts share the chart height, so both stay in view; the handle still sizes the whole.
    const share = stockMultiChart?.heightShare?.() ?? 1;
    stage.style.height = chartIsFullscreen() ? '' : `${Math.round(currentChartHeight() * share)}px`;
    const handle = document.getElementById('priceChartPanel').querySelector('.chart-resize-handle');
    handle?.setAttribute('aria-valuenow', String(currentChartHeight()));
    scheduleGeneralWorkspaceChartResize();
  }

  // ---- split markers

  async function loadSplitMarkers(interval) {
    let splits = [];
    try {
      const response = await fetch(`/api/stocks/${encodedTicker}/splits?interval=${encodeURIComponent(interval)}`);
      if (response.ok) splits = await response.json();
    } catch (ignored) {
      // Markers are optional context; the chart works without them.
    }
    if (interval !== currentInterval) return;
    chartView.setSplitData(splits);
  }

  function updateSplitMarkersToggle() {
    const button = document.getElementById('splitMarkersToggle');
    button.classList.toggle('is-selected', chartView.splits.enabled);
    button.setAttribute('aria-pressed', String(chartView.splits.enabled));
  }

  function toggleSplitMarkers() {
    chartView.setSplitMarkers(!chartView.splits.enabled);
    updateSplitMarkersToggle();
  }

  // ---- volume pane

  function updateVolumeChartToggle() {
    const button = document.getElementById('volumeChartToggle');
    const enabled = activeChart().volumeEnabled;
    button.classList.toggle('active', enabled);
    button.setAttribute('aria-pressed', String(enabled));
    button.textContent = i18n.t(enabled ? 'sw.volumeOn' : 'sw.volume');
  }

  function toggleVolumeChart() {
    const target = activeChart();
    target.setVolumeEnabled(!target.volumeEnabled);
    updateVolumeChartToggle();
  }

  // ---- saved chart preferences (kept with the indicator layout)

  function applyChartPreferences(extras = {}) {
    const wide = window.matchMedia?.('(min-width: 700px)').matches !== false;
    if (wide && Number.isFinite(extras.chartHeight)) {
      chosenChartHeight = Math.min(1200, Math.max(260, extras.chartHeight));
    } else if (wide && Number.isFinite(extras.priceHeight) && extras.priceHeight > defaultChartHeight()) {
      // Saved before panes shared the chart: it was the price pane's height, so only a taller one is kept.
      chosenChartHeight = Math.min(1200, extras.priceHeight);
    }
    if (Number.isFinite(extras.sidePanelWidth)) chooseSidePanelWidth(extras.sidePanelWidth, false);
    if (typeof extras.volume === 'boolean' && extras.volume !== chartView.volumeEnabled) {
      chartView.setVolumeEnabled(extras.volume, false);
      updateVolumeChartToggle();
    }
    if (extras.scale && typeof extras.scale === 'object') chartView.setSavedScale(extras.scale);
    if (typeof extras.splits === 'boolean') {
      chartView.setSplitMarkers(extras.splits, false);
      updateSplitMarkersToggle();
    }
    if (extras.dataWindow === true) {
      chartView.indicatorManager.toggleDataWindow(true);
      document.getElementById('dataWindowToggle').setAttribute('aria-pressed', 'true');
    }
    if (extras.priceOnly && typeof extras.priceOnly === 'object') chartView.setPriceOnlySettings(extras.priceOnly);
    if (typeof extras.chartType === 'string') setChartType(extras.chartType, false);
    updateStageHeight();
    updateChartSizeReset();
  }

  // The chart the toolbar acts on: chart 1, or with several charts the active one.
  function activeChart() {
    return stockMultiChart?.activeChart() || chartView;
  }

  function createStockMultiChart() {
    if (typeof StockWatchStockMultiChart === 'undefined') return null;
    return StockWatchStockMultiChart.create({
      symbol: ticker,
      chartView,
      panel: document.getElementById('priceChartPanel'),
      interval: () => currentInterval,
      headers: secureJsonHeaders,
      status: showChartStatus,
      changePageInterval: interval => changeInterval(interval),
      activeChanged: chart => paintActiveToolbar(chart),
      intervalShown: interval => paintIntervalButtons(interval),
      layoutChanged: () => updateStageHeight()
    });
  }

  /**
   * The toolbar shows what the active chart uses: its chart type, volume, price scale and data window. Buy/Short
   * signals and Chart tools stay with chart 1 (their overlays are bound to it), and their menus say so.
   */
  function paintActiveToolbar(chart = activeChart()) {
    paintChartType(chart.chartType);
    updateVolumeChartToggle();
    updatePriceScaleButtons();
    document.getElementById('dataWindowToggle').setAttribute('aria-pressed', String(Boolean(chart.indicatorManager?.dataWindow)));
    document.querySelectorAll('[data-chart-one-note]').forEach(note => { note.hidden = chart === chartView; });
  }

  // ---- compare

  function initializeCompareDialog() {
    const dialog = document.getElementById('compareSymbolDialog');
    const input = document.getElementById('compareSymbolInput');
    const results = document.getElementById('compareSymbolResults');
    const error = document.getElementById('compareSymbolError');
    let searchTimer = null;
    let searchSequence = 0;

    const add = value => {
      const symbol = String(value || '').trim().toUpperCase();
      if (!/^[A-Z0-9.^=-]{1,20}$/.test(symbol)) {
        error.textContent = i18n.t('sw.compare.invalid');
        input.focus();
        return;
      }
      // Compare draws on the active chart, against that chart's own stock.
      const target = activeChart();
      if (symbol === String(target.symbol || ticker).toUpperCase()) {
        error.textContent = i18n.t('sw.compare.same');
        input.focus();
        return;
      }
      if (!target.indicatorManager?.add('COMPARE', { inputs: { symbol } })) {
        error.textContent = i18n.t('sw.compare.failed');
        return;
      }
      dialog.close();
      showChartStatus(i18n.t('sw.compare.added', symbol));
    };

    const search = async query => {
      const sequence = ++searchSequence;
      try {
        const response = await fetch(`/api/stocks/search/local?q=${encodeURIComponent(query)}`);
        const items = response.ok ? await response.json() : [];
        if (sequence !== searchSequence) return;
        results.replaceChildren(...items.slice(0, 8).map(item => {
          const symbol = String(item.symbol || '');
          const option = document.createElement('button');
          option.type = 'button';
          option.className = 'compare-symbol-option';
          option.setAttribute('role', 'option');
          const code = document.createElement('strong');
          code.textContent = symbol;
          const name = document.createElement('span');
          name.textContent = String(item.name || '');
          option.append(code, name);
          option.addEventListener('click', () => add(symbol));
          return option;
        }));
      } catch (ignored) {
        results.replaceChildren();
      }
    };

    document.getElementById('compareSymbolButton').addEventListener('click', () => {
      input.value = '';
      error.textContent = '';
      results.replaceChildren();
      dialog.showModal();
      input.focus();
    });
    input.addEventListener('input', () => {
      error.textContent = '';
      clearTimeout(searchTimer);
      const query = input.value.trim();
      if (query.length < 1) {
        results.replaceChildren();
        return;
      }
      searchTimer = setTimeout(() => search(query), 200);
    });
    document.getElementById('compareSymbolForm').addEventListener('submit', event => {
      event.preventDefault();
      add(input.value);
    });
    for (const id of ['closeCompareSymbolDialogBtn', 'cancelCompareSymbolBtn']) {
      document.getElementById(id).addEventListener('click', () => dialog.close());
    }
  }

  // ---- drawings and indicators

  function createDrawingManager() {
    return chartView.createDrawingManager({ alerts: typeof StockWatchChartAlerts !== 'undefined', demoTrade: true });
  }

  function createIndicatorManager() {
    return chartView.createIndicatorManager();
  }

  /** Overlays toggled from the toolbar appear in the price legend with a remove button. */
  function renderChartOverlayChips() {
    const items = [];
    if (historicalCandlestickOverlayEnabled) {
      items.push({
        label: i18n.t('sw.candlestickSignals'),
        removeLabel: i18n.t('sw.removeCandlestickSignals'),
        onRemove: () => {
          disableHistoricalCandlestickOverlay();
          document.getElementById('candlestickOverlayToggle').focus({ preventScroll: true });
        }
      });
    }
    chartView.indicatorManager?.setOverlays(items);
  }

  async function initCharts() {
    let completionMessage = i18n.t('sw.ready');
    try {
      updateStockLoadingStatus(i18n.t('sw.preparingCharts'));
      const stage = document.getElementById('priceChartStage');
      stage.style.height = `${currentChartHeight()}px`;
      // One chart holds the price, volume and indicator panes, so they share the time axis and crosshair.
      chartView.mount();

      chartView.chart.timeScale().subscribeVisibleLogicalRangeChange(range => {
        maybeLoadOlderForVisibleRange(range);
        schedulePatternRangeRefresh();
        scheduleAnchoredVolumeProfileRender();
        scheduleElliottHitTargetPositioning();
        scheduleHistoricalCandlestickHitTargetPositioning();
        scheduleHarmonicHitTargetPositioning();
      });
      chartView.chart.subscribeClick(handleAnchoredVolumeProfileChartClick);
      chartView.chart.subscribeClick(handleElliottWaveChartClick);

      const elliottCard = document.getElementById('elliottWaveHoverCard');
      elliottCard.addEventListener('mouseenter', () => {
        elliottCardHovered = true;
        clearTimeout(elliottCardHideTimer);
      });
      elliottCard.addEventListener('mouseleave', () => {
        elliottCardHovered = false;
        if (!elliottCardPinned) scheduleElliottCardHide();
      });
      document.getElementById('elliottWaveCardClose').addEventListener('click', hideElliottWaveCard);
      const harmonicCard = document.getElementById('harmonicFormationHoverCard');
      harmonicCard.addEventListener('mouseenter', () => {
        harmonicCardHovered = true;
        clearTimeout(harmonicCardHideTimer);
      });
      harmonicCard.addEventListener('mouseleave', () => {
        harmonicCardHovered = false;
        if (!harmonicCardPinned) scheduleHarmonicFormationCardHide();
      });
      document.getElementById('harmonicFormationCardClose')
              .addEventListener('click', hideHarmonicFormationCard);
      document.getElementById('previousHarmonicFormation')
              .addEventListener('click', () => moveHarmonicFormationCard(-1));
      document.getElementById('nextHarmonicFormation')
              .addEventListener('click', () => moveHarmonicFormationCard(1));
      document.addEventListener('keydown', event => {
        if (event.key === 'Escape' && activeElliottSegment) hideElliottWaveCard();
        if (event.key === 'Escape' && !harmonicCard.hidden) hideHarmonicFormationCard();
      });

      if (typeof StockWatchElliottHierarchyOverlay !== 'undefined') {
        elliottHierarchyOverlay = new StockWatchElliottHierarchyOverlay({
          chart: chartView.chart,
          container: stage,
          symbol: ticker,
          interval: currentInterval,
          color: ELLIOTT_SUBWAVE_COLOR,
          renderTime: timestampToChartDate,
          statusElement: document.getElementById('elliottOverlayStatus'),
          onWaveClick: showElliottHierarchyWaveCard,
          createLine: options => chartView.addPriceOverlayLine(options)
        });
      }
      // This series exists only to anchor confirmation markers; a transparent line never connects them.
      elliottConfirmationSeries = chartView.addPriceOverlayLine({
        color: 'rgba(0, 0, 0, 0)',
        lastValueVisible: false,
        priceLineVisible: false
      });
      createDrawingManager();
      createIndicatorManager();
      if (typeof StockWatchChartAlerts !== 'undefined') {
        void StockWatchChartAlerts.attach({
          symbol: ticker,
          interval: () => currentInterval,
          drawings: chartView.drawingManager,
          indicators: chartView.indicatorManager,
          onStatus: showChartStatus
        });
      }
      stage.addEventListener('pointerup', () => setTimeout(updatePriceScaleButtons, 0));
      stage.addEventListener('wheel', () => setTimeout(updatePriceScaleButtons, 0), { passive: true });

      // Load currency metadata first
      updateStockLoadingStatus(i18n.t('sw.loadingMarket'));
      try {
        const micQuery = selectedMic ? `?micCode=${encodeURIComponent(selectedMic)}` : '';
        const metaRes = await fetch(`/api/stocks/${encodedTicker}/meta${micQuery}`);
        if (metaRes.ok) {
          const metaJson = await metaRes.json();
          const instrumentType = String(metaJson.instrumentType || 'EQUITY').toUpperCase();
          const instrumentTypeDisplay = document.getElementById('instrumentTypeDisplay');
          instrumentTypeDisplay.dataset.instrumentType = instrumentType;
          instrumentTypeDisplay.textContent = i18n.t(`sw.instrument.${instrumentType === 'INDEX' || instrumentType === 'ETF' ? instrumentType : 'EQUITY'}`);
          showInstrumentIdentity(metaJson);
          updateTickerAlertsEligibility(instrumentType);
          await Promise.all([
            configureCongressionalActivity(instrumentType),
            configureInsiderActivity(instrumentType)
          ]);
          if (metaJson.currency) {
            chartView.setCurrency(metaJson.currency);
          }
        }
      } catch (e) { console.warn("Currency fallback to USD"); }

      // The saved indicator layout also holds the chart type, scale and pane heights.
      updateStockLoadingStatus(i18n.t('sw.preparingIndicators'));
      await chartView.indicatorManager?.ready;
      updateStageHeight();

      updateStockLoadingStatus(i18n.t('sw.loadingHistory'));
      await loadChartData('1d');
      void refreshLiveQuote();
      updateStockLoadingStatus(i18n.t('sw.loadingAlerts'));
      await Promise.all([loadAlertState(), loadOutlookFollowState()]);

      await reopenHistoricalCandlestickResultsFromUrl();
      await openChartAlertFromUrl();

    } catch (err) {
      console.error("Initialization error:", err);
      completionMessage = i18n.t('sw.someDataUnavailable');
    } finally {
      finishStockPageLoading(completionMessage);
    }
  }

  async function loadChartData(interval) {
    const requestId = ++chartRequestSequence;
    if (chartLoadController) chartLoadController.abort();
    chartLoadController = new AbortController();
    candleStore.reset();
    candleStore.fetching = true;
    clearTimeout(historyRetryTimer);
    historyRetryTimer = null;
    historyRetryAttempts = 0;
    elliottRequestSequence++;
    patternRangeLoader?.reset();
    patternRangeSignature = '';
    clearElliottOverlays();
    updateElliottOverlayToggle();
    harmonicRequestSequence++;
    clearHarmonicOverlays();
    updateHarmonicOverlayToggle();
    historicalCandlestickOverlayRequestSequence++;
    clearHistoricalCandlestickOverlayVisuals();
    anchoredVolumeProfileRequestSequence++;
    anchoredVolumeProfile = null;
    anchoredVolumeProfileAnchorTimestamp = null;
    clearAnchoredVolumeProfileCanvas();
    updateAnchoredVolumeProfileToggle();

    try {
      document.querySelector('.ticker-name').nextElementSibling.innerText =
              i18n.t(`sw.loadingData.${apiIntervalEnum(interval)}`);

      const response = await fetch(`/api/stocks/${encodedTicker}/candles?interval=${encodeURIComponent(interval)}&limit=${INITIAL_CANDLE_LIMIT}`, {
        signal: chartLoadController.signal
      });
      if (!response.ok) throw new Error("HTTP error");
      const page = normaliseCandlePage(await response.json());
      if (requestId !== chartRequestSequence || currentInterval !== interval) return;
      const data = page.candles;

      if (!data || data.length === 0) {
        document.querySelector('.ticker-name').nextElementSibling.innerText = page.failureMessage || i18n.t('sw.noHistoricalData');
        candleStore.hasMore = false;
        return;
      }

      candleStore.cursor = page.nextCursor ?? data[0].timestamp;
      candleStore.hasMore = pageMayHaveMore(page, data, INITIAL_CANDLE_LIMIT);
      processAndSetData(data, false);
      showNewestCandles(INITIAL_VISIBLE_CANDLES);
      updatePriceHeaderFromLatestCandle();
      void loadSplitMarkers(interval);

      document.querySelector('.ticker-name').nextElementSibling.innerText = i18n.t(`sw.intervalLabel.${apiIntervalEnum(interval)}`);

      // Candle pagination must become available as soon as the candle series is
      // rendered. Elliott analysis is a separate request and must not suppress
      // left-scroll events while it is still running.
      candleStore.fetching = false;
      chartLoadController = null;
      scheduleViewportHistoryFill();

      await Promise.all([
        refreshHistoricalElliottOverlays(interval),
        refreshHistoricalCandlestickOverlay(interval),
        refreshHarmonicOverlays(interval)
      ]);
      if (anchoredVolumeProfileEnabled && candleStore.bars().length > 0) {
        await requestAnchoredVolumeProfile(
                candleStore.bars()[candleStore.bars().length - 1].timestamp);
      }

    } catch (err) {
      if (err.name === 'AbortError') return;
      console.error("Data load error:", err);
      document.querySelector('.ticker-name').nextElementSibling.innerText = i18n.t('sw.chartLoadFailed');
    } finally {
      if (requestId === chartRequestSequence) {
        candleStore.fetching = false;
        chartLoadController = null;
      }
    }
  }

  async function loadOlderData({ refreshOverlays = true } = {}) {
    if (candleStore.loadingOlder || !candleStore.cursor || !candleStore.hasMore) return;
    candleStore.loadingOlder = true;
    const requestedInterval = currentInterval;
    const requestedCursor = candleStore.cursor;
    let pageAdvanced = false;

    try {
      const response = await fetch(`/api/stocks/${encodedTicker}/candles?interval=${encodeURIComponent(requestedInterval)}&before=${encodeURIComponent(requestedCursor)}&limit=${HISTORY_PAGE_LIMIT}`);
      if (!response.ok) throw new Error("HTTP error");
      const page = normaliseCandlePage(await response.json());
      if (currentInterval !== requestedInterval || candleStore.cursor !== requestedCursor) return;
      const data = page.candles;

      if (data && data.length > 0) {
        clearTimeout(historyRetryTimer);
        historyRetryTimer = null;
        historyRetryAttempts = 0;
        const nextCursor = page.nextCursor ?? data[0].timestamp;
        if (!Number.isFinite(nextCursor) || nextCursor >= requestedCursor) {
          throw new Error("Historical candle cursor did not move backwards");
        }
        candleStore.cursor = nextCursor;
        pageAdvanced = true;
        candleStore.hasMore = pageMayHaveMore(page, data, HISTORY_PAGE_LIMIT);
        processAndSetData(data, true);
        if (refreshOverlays) await Promise.all([
          refreshHistoricalElliottOverlays(requestedInterval),
          refreshHistoricalCandlestickOverlay(requestedInterval),
          refreshHarmonicOverlays(requestedInterval)
        ]);
      } else {
        candleStore.hasMore = Boolean(page.hasMore);
        if (candleStore.hasMore && page.source === 'CACHE_REFRESH_IN_PROGRESS') {
          scheduleHistoryRetry(requestedInterval, requestedCursor);
        }
      }
    } catch(e) {
      console.error("Pagination error:", e);
    } finally {
      candleStore.loadingOlder = false;
      if (pageAdvanced && candleStore.hasMore) {
        scheduleViewportHistoryFill();
      }
    }
  }

  function processAndSetData(rawData, isPrepend) {
    // Logical coordinates retain whitespace outside the first loaded candle.
    // A time range is clamped to the old first date and would hide every page
    // just prepended to the chart.
    const visibleLogicalRange = isPrepend
            ? chartView.chart.timeScale().getVisibleLogicalRange()
            : null;
    // The store de-duplicates candles per UTC date; a full replacement rebuilds that state from the new page.
    const added = isPrepend ? candleStore.prepend(rawData) : candleStore.replace(rawData);
    updateAnchoredVolumeProfileToggle();

    try {
      // The chart type decides what the main series shows; the candles themselves stay unchanged.
      chartView.setPriceSeriesData();
      chartView.indicatorManager?.refreshVolume();
      chartView.indicatorManager?.dataChanged();
      chartView.applySplitMarkers();
    } catch (err) {
      console.error("TradingView setData Crash:", err);
    }

    if (visibleLogicalRange && added > 0) {
      chartView.chart.timeScale().setVisibleLogicalRange({
        from: visibleLogicalRange.from + added,
        to: visibleLogicalRange.to + added
      });
    }
    scheduleAnchoredVolumeProfileRender();
    if (historicalCandlestickOverlayEnabled) {
      rebuildHistoricalCandlestickHitTargets();
    }
  }

  function maybeLoadOlderForVisibleRange(range) {
    if (!range || candleStore.fetching || candleStore.loadingOlder || !candleStore.hasMore || !chartView.priceSeries) return;

    // This is Lightweight Charts' supported infinite-history signal. Unlike
    // comparing raw logical indexes, barsBefore remains correct when another
    // series changes the chart's shared time scale.
    const barsInfo = chartView.priceSeries.barsInLogicalRange(range);
    const barsBefore = barsInfo?.barsBefore;
    if ((Number.isFinite(barsBefore) && barsBefore < HISTORY_PREFETCH_THRESHOLD)
            || (!Number.isFinite(barsBefore) && range.from < HISTORY_PREFETCH_THRESHOLD)) {
      void loadOlderData();
    }
  }

  function pageMayHaveMore(page, data, pageLimit) {
    // A full page is enough evidence to try the next cursor even if an older
    // server or stale cache omitted/incorrectly reported the hasMore flag. One
    // final empty request safely switches pagination off at the true beginning.
    return Boolean(page.hasMore) || data.length >= pageLimit;
  }

  function scheduleViewportHistoryFill() {
    requestAnimationFrame(() => {
      if (!chartView.chart) return;
      maybeLoadOlderForVisibleRange(chartView.chart.timeScale().getVisibleLogicalRange());
    });
  }

  function scheduleHistoryRetry(interval, cursor) {
    if (historyRetryAttempts >= 4) return;
    clearTimeout(historyRetryTimer);
    const delay = 500 * (2 ** historyRetryAttempts);
    historyRetryAttempts++;
    historyRetryTimer = setTimeout(() => {
      historyRetryTimer = null;
      if (currentInterval === interval && candleStore.cursor === cursor && candleStore.hasMore) {
        loadOlderData();
      }
    }, delay);
  }

  function showNewestCandles(count) {
    const candles = candleStore.bars();
    if (!chartView.chart || candles.length === 0) return;
    const lastIndex = candles.length - 1;
    chartView.chart.timeScale().setVisibleLogicalRange({
      from: Math.max(0, candles.length - count),
      to: lastIndex + 4
    });
  }

  // The header shows the provider's latest quote when there is one. Until then (or when no quote is
  // available) it shows the newest candle's close, labelled as such, with the change against the
  // previous candle of the selected interval.
  const LIVE_QUOTE_REFRESH_MS = 60_000;
  const LIVE_QUOTE_IDLE_MS = 15 * 60_000;
  const QUOTE_SOURCES = new Set(['Twelve Data', 'Yahoo Finance']);
  let liveQuote = null;
  let liveQuoteTimer = null;
  let liveQuoteFetchedAt = 0;
  let liveQuoteStarted = false;

  function renderQuoteHeader(label, price, changePercent, meta) {
    document.getElementById('quoteLabel').textContent = label;
    document.getElementById('livePriceDisplay').textContent = `${i18n.number(price, 2)} ${chartView.currency}`;
    const changeEl = document.getElementById('liveChangeDisplay');
    changeEl.textContent = `${changePercent > 0 ? '+' : ''}${i18n.number(changePercent, 2)}%`;
    changeEl.className = 'price-change ' + (changePercent >= 0 ? 'positive' : 'negative');
    document.getElementById('quoteMeta').textContent = meta;
  }

  function updatePriceHeaderFromLatestCandle() {
    const candles = candleStore.bars();
    if (liveQuote) {
      renderLiveQuote();
      return;
    }
    if (!candleStore.latest) return;
    const previous = candles.length > 1 ? candles[candles.length - 2].close : candleStore.latest.open;
    const changePercent = previous > 0 ? ((candleStore.latest.close - previous) / previous) * 100 : 0;
    const candleDate = i18n.date(Date.parse(`${candleStore.latest.time}T00:00:00Z`),
        {year: 'numeric', month: 'short', day: 'numeric', timeZone: 'UTC'});
    renderQuoteHeader(i18n.t('sw.quote.lastClose'), candleStore.latest.close, changePercent,
        i18n.t(`sw.quote.candleMeta.${apiIntervalEnum(currentInterval)}`, candleDate));
  }

  function renderLiveQuote() {
    const quotedAt = Number(liveQuote.quotedAt ?? liveQuote.timestamp) * 1000;
    const sameDay = new Date(quotedAt).toDateString() === new Date().toDateString();
    const when = Number.isFinite(quotedAt)
        ? i18n.date(quotedAt, sameDay ? {timeStyle: 'short'} : {dateStyle: 'medium', timeStyle: 'short'})
        : '';
    const meta = liveQuote.marketOpen === false
        ? i18n.t('sw.quote.closedMeta', when)
        : i18n.t('sw.quote.liveMeta', when);
    renderQuoteHeader(i18n.t('sw.quote.live'), Number(liveQuote.price), Number(liveQuote.changePercent) || 0, meta);
  }

  function scheduleLiveQuote(delay) {
    window.clearTimeout(liveQuoteTimer);
    liveQuoteTimer = window.setTimeout(refreshLiveQuote, delay);
  }

  /** Polls once a minute while the tab is visible; a closed market or a missing quote is checked rarely. */
  async function refreshLiveQuote() {
    liveQuoteStarted = true;
    // A page opened in a background tab waits; the visibility handler starts it when the tab is shown.
    if (document.hidden) return;
    liveQuoteFetchedAt = Date.now();
    let next = LIVE_QUOTE_REFRESH_MS;
    try {
      const response = await fetch(`/api/stocks/${encodedTicker}/live`);
      if (!response.ok) throw new Error(`HTTP ${response.status}`);
      const update = await response.json();
      // A stored candle is not a quote; the candle header already shows that close. Yahoo Finance is the fallback.
      if (QUOTE_SOURCES.has(update?.source) && Number.isFinite(Number(update.price))) {
        liveQuote = update;
        renderLiveQuote();
        if (update.marketOpen === false) next = LIVE_QUOTE_IDLE_MS;
      } else {
        next = LIVE_QUOTE_IDLE_MS;
      }
    } catch (err) {
      next = LIVE_QUOTE_IDLE_MS;
      console.warn('Live quote unavailable', err);
    }
    scheduleLiveQuote(next);
  }

  document.addEventListener('visibilitychange', () => {
    if (!document.hidden && liveQuoteStarted && Date.now() - liveQuoteFetchedAt >= LIVE_QUOTE_REFRESH_MS) {
      window.clearTimeout(liveQuoteTimer);
      void refreshLiveQuote();
    }
  });

  async function changeInterval(newInterval) {
    if (currentInterval === newInterval) return;
    currentInterval = newInterval;
    paintIntervalButtons(newInterval);
    // With several charts the buttons may show another chart's interval (a phone showing chart 2); it repaints them.
    stockMultiChart?.pageIntervalChanged(newInterval);
    chartView.drawingManager?.setInterval(newInterval);
    chartView.indicatorManager?.setInterval(newInterval);

    await loadChartData(newInterval);
  }

  function paintIntervalButtons(interval) {
    document.querySelectorAll('[data-chart-interval]').forEach(button => {
      button.classList.toggle('active', button.dataset.chartInterval === interval);
    });
  }

  const STOCK_WORKSPACE_SECTIONS = ['general', 'technical-analysis', 'ticker-alerts'];

  function stockWorkspaceSectionFromHash() {
    const requestedSection = window.location.hash.slice(1).toLowerCase();
    return STOCK_WORKSPACE_SECTIONS.includes(requestedSection) ? requestedSection : 'general';
  }

  function scheduleGeneralWorkspaceChartResize() {
    if (generalChartResizeFrame !== null) return;
    generalChartResizeFrame = window.requestAnimationFrame(() => {
      generalChartResizeFrame = null;
      resizeGeneralWorkspaceCharts();
    });
  }

  function resizeGeneralWorkspaceCharts() {
    updateSideResizerValue();
    if (!chartView.chart) return;
    const priceContainer = document.getElementById('priceChartContainer');
    if (priceContainer.clientWidth && priceContainer.clientHeight) {
      chartView.chart.resize(priceContainer.clientWidth, priceContainer.clientHeight);
    }
    const priceOnlyContainer = document.getElementById('priceOnlyChartContainer');
    if (chartView.priceOnlyActive() && priceOnlyContainer.clientWidth && priceOnlyContainer.clientHeight) {
      chartView.priceOnly.chart.resize(priceOnlyContainer.clientWidth, priceOnlyContainer.clientHeight);
    }
    chartView.indicatorManager?.applyPaneHeights();
    chartView.indicatorManager?.positionLegends();
    scheduleAnchoredVolumeProfileRender();
    scheduleElliottHitTargetPositioning();
    scheduleHistoricalCandlestickHitTargetPositioning();
    scheduleHarmonicHitTargetPositioning();
  }

  /** The price chart's handle sizes the whole chart; its panes share that height. */
  function resizableHeight(handle, target) {
    return handle.dataset.chartResizeTarget === 'priceChartStage'
            ? currentChartHeight()
            : target.getBoundingClientRect().height;
  }

  /** A height from the resize handle, or null to fit the window again. */
  function chooseChartHeight(height) {
    chosenChartHeight = height;
    chartView.indicatorManager?.setExtra('chartHeight', height);
    chartView.indicatorManager?.setExtra('priceHeight', null);
    updateStageHeight();
    updateChartSizeReset();
  }

  // ---- chart width: the splitter between the chart and the side panel

  function sideBySideLayout() {
    return document.documentElement.classList.contains('stock-workspace-side-by-side');
  }

  /** The side panel's limits in this window: 360–720px, leaving the chart at least 640px (app.css does the same). */
  function sidePanelWidthLimits() {
    const page = document.querySelector('.stock-page');
    const style = window.getComputedStyle(page);
    const row = page.clientWidth - parseFloat(style.paddingLeft) - parseFloat(style.paddingRight);
    const gutter = document.getElementById('stockSideResizer')?.offsetWidth || 20;
    const max = Math.max(SIDE_PANEL_WIDTH.min, Math.min(SIDE_PANEL_WIDTH.max, row - gutter - CHART_MIN_WIDTH));
    return { min: SIDE_PANEL_WIDTH.min, max, row, gutter };
  }

  /** The side panel's width as laid out (the tabs above it share its column). */
  function currentSidePanelWidth() {
    return document.querySelector('.stock-workspace-navigation')?.getBoundingClientRect().width
            || chosenSidePanelWidth || SIDE_PANEL_WIDTH.default;
  }

  /** Sets the side panel's width (null for the default) without reading the layout back, so a drag never forces one. */
  function applySidePanelWidth(width) {
    chosenSidePanelWidth = Number.isFinite(width)
            ? Math.round(Math.min(SIDE_PANEL_WIDTH.max, Math.max(SIDE_PANEL_WIDTH.min, width)))
            : null;
    const page = document.querySelector('.stock-page');
    if (chosenSidePanelWidth === null) page.style.removeProperty('--stock-side-width');
    else page.style.setProperty('--stock-side-width', `${chosenSidePanelWidth}px`);
  }

  /** A width for the side panel from the splitter, or null for the default; {@code save} keeps it with the layout. */
  function chooseSidePanelWidth(width, save = true) {
    applySidePanelWidth(width);
    if (save) chartView.indicatorManager?.setExtra('sidePanelWidth', chosenSidePanelWidth);
    updateSideResizerValue();
    updateChartSizeReset();
  }

  /** The splitter reports the chart's width, within the range the side panel's limits leave it. */
  function updateSideResizerValue() {
    const resizer = document.getElementById('stockSideResizer');
    if (!resizer || !sideBySideLayout()) return;
    const { min, max, row, gutter } = sidePanelWidthLimits();
    const chartWidth = document.getElementById('generalWorkspacePanel').getBoundingClientRect().width;
    resizer.setAttribute('aria-valuemin', String(Math.round(row - gutter - max)));
    resizer.setAttribute('aria-valuemax', String(Math.round(row - gutter - min)));
    resizer.setAttribute('aria-valuenow', String(Math.round(chartWidth)));
  }

  function initializeSideResizer() {
    const resizer = document.getElementById('stockSideResizer');
    if (!resizer) return;
    let startWidth = 0;
    let previewWidth = 0;
    let limits = null;
    const clearPreview = () => resizer.style.removeProperty('--resizer-shift');
    // While dragging, only the splitter's guide line follows the pointer; the chart and the side panel take the new
    // width once, on release. Applied live, every step changed the chart's visible range, so the chart re-rendered,
    // its overlays reloaded and the page re-laid out each frame: about 20 fps on a CPU slowed down four times.
    attachResizeDrag(resizer, {
      axis: 'x',
      bodyClass: 'chart-panel-resizing-width',
      onStart: () => {
        limits = sidePanelWidthLimits();
        startWidth = currentSidePanelWidth();
        previewWidth = startWidth;
      },
      // The splitter is the chart's right edge: dragging it right widens the chart and narrows the side panel.
      onMove: delta => {
        previewWidth = Math.min(limits.max, Math.max(limits.min, startWidth - delta));
        resizer.style.setProperty('--resizer-shift', `${startWidth - previewWidth}px`);
      },
      onCancel: clearPreview,
      onEnd: () => {
        clearPreview();
        if (Math.round(previewWidth) !== Math.round(startWidth)) chooseSidePanelWidth(previewWidth);
      }
    });
    resizer.addEventListener('keydown', event => {
      const { min, max } = sidePanelWidthLimits();
      const width = currentSidePanelWidth();
      const step = event.shiftKey ? 50 : 10;
      let next = null;
      if (event.key === 'ArrowLeft') next = width + step;
      if (event.key === 'ArrowRight') next = width - step;
      if (event.key === 'Home') next = max;
      if (event.key === 'End') next = min;
      if (next === null) return;
      event.preventDefault();
      chooseSidePanelWidth(Math.min(max, Math.max(min, next)));
    });
    resizer.addEventListener('dblclick', () => chooseSidePanelWidth(null));
    updateSideResizerValue();
  }

  // ---- "Reset size": the chart's height, width and pane split back to their defaults

  /** A chosen width counts only while the chart shares its row: a narrower window shows the chart at full width. */
  function chartSizeIsCustom() {
    return chosenChartHeight !== null || (chosenSidePanelWidth !== null && sideBySideLayout())
            || chartView.indicatorManager?.hasCustomPaneHeights?.() === true;
  }

  function updateChartSizeReset() {
    const button = document.getElementById('chartSizeReset');
    if (!button) return;
    const custom = chartSizeIsCustom();
    // Focus would fall to the page when the button it is on disappears; the height handle is next to it.
    if (!custom && document.activeElement === button) {
      document.querySelector('#priceChartPanel .chart-resize-handle')?.focus({ preventScroll: true });
    }
    button.hidden = !custom;
  }

  function resetChartSize() {
    chooseChartHeight(null);
    chooseSidePanelWidth(null);
    chartView.indicatorManager?.resetPaneHeights?.();
    updateChartSizeReset();
  }

  /**
   * Pointer drags on a resize handle. Nothing changes until the pointer has moved RESIZE_DRAG_THRESHOLD pixels; then
   * onMove gets the distance from where the drag started, at most once a frame. Escape during the drag, or a pointer
   * the browser cancels, calls onCancel to put back the size the drag started from.
   */
  function attachResizeDrag(handle, { axis, bodyClass, onStart, onMove, onCancel, onEnd }) {
    let drag = null;
    let frame = null;
    const position = event => (axis === 'x' ? event.clientX : event.clientY);
    const flush = () => {
      frame = null;
      if (drag?.moved) onMove(drag.delta);
    };
    const finish = commit => {
      if (!drag) return;
      if (frame !== null) {
        window.cancelAnimationFrame(frame);
        frame = null;
        if (commit && drag.moved) onMove(drag.delta);
      }
      const { pointerId, moved } = drag;
      drag = null;
      handle.classList.remove('is-resizing');
      document.body.classList.remove(bodyClass);
      if (handle.hasPointerCapture?.(pointerId)) handle.releasePointerCapture(pointerId);
      if (!moved) return;
      if (commit) onEnd?.();
      else onCancel();
    };

    handle.addEventListener('pointerdown', event => {
      if (event.button !== 0 || drag) return;
      drag = { pointerId: event.pointerId, start: position(event), delta: 0, moved: false };
      onStart();
      handle.setPointerCapture(event.pointerId);
      handle.classList.add('is-resizing');
      document.body.classList.add(bodyClass);
      event.preventDefault();
    });
    handle.addEventListener('pointermove', event => {
      if (!drag || event.pointerId !== drag.pointerId) return;
      drag.delta = position(event) - drag.start;
      if (!drag.moved && Math.abs(drag.delta) < RESIZE_DRAG_THRESHOLD) return;
      drag.moved = true;
      frame ??= window.requestAnimationFrame(flush);
    });
    handle.addEventListener('pointerup', () => finish(true));
    handle.addEventListener('pointercancel', () => finish(false));
    handle.addEventListener('lostpointercapture', () => finish(true));
    // Capture phase, so Escape ends the drag before it closes menus or cards on the page.
    document.addEventListener('keydown', event => {
      if (event.key !== 'Escape' || !drag) return;
      event.preventDefault();
      event.stopPropagation();
      finish(false);
    }, true);
  }

  function setResizableChartHeight(handle, requestedHeight) {
    const target = document.getElementById(handle.dataset.chartResizeTarget);
    if (!target) return;
    const minimum = Number(handle.dataset.chartResizeMin);
    const maximum = Number(handle.dataset.chartResizeMax);
    const nextHeight = Math.round(Math.min(maximum, Math.max(minimum, requestedHeight)));
    if (handle.dataset.chartResizeTarget === 'priceChartStage') {
      chooseChartHeight(nextHeight);
      return;
    }
    target.style.height = `${nextHeight}px`;
    handle.setAttribute('aria-valuenow', String(nextHeight));
    scheduleGeneralWorkspaceChartResize();
  }

  function initializeResizableCharts() {
    const handles = [...document.querySelectorAll('[data-chart-resize-target]')];
    if (!handles.length) return;

    if (typeof ResizeObserver !== 'undefined') {
      chartResizeObserver?.disconnect();
      chartResizeObserver = new ResizeObserver(entries => {
        entries.forEach(entry => {
          if (!entry.contentRect.height) return;
          const handle = handles.find(candidate =>
                  candidate.dataset.chartResizeTarget === entry.target.id);
          handle?.setAttribute('aria-valuenow', String(Math.round(resizableHeight(handle, entry.target))));
        });
        scheduleGeneralWorkspaceChartResize();
      });
    }

    handles.forEach(handle => {
      const target = document.getElementById(handle.dataset.chartResizeTarget);
      if (!target) return;
      chartResizeObserver?.observe(target);
      const initialHeight = resizableHeight(handle, target)
              || Number(handle.dataset.chartResizeDefault);
      handle.setAttribute('aria-valuenow', String(Math.round(initialHeight)));

      let startHeight = 0;
      let startChosen = null;
      attachResizeDrag(handle, {
        axis: 'y',
        bodyClass: 'chart-panel-resizing',
        onStart: () => {
          startHeight = resizableHeight(handle, target);
          startChosen = chosenChartHeight;
        },
        onMove: delta => setResizableChartHeight(handle, startHeight + delta),
        onCancel: () => {
          if (handle.dataset.chartResizeTarget === 'priceChartStage') chooseChartHeight(startChosen);
          else setResizableChartHeight(handle, startHeight);
        }
      });

      handle.addEventListener('keydown', event => {
        const currentHeight = resizableHeight(handle, target);
        const step = event.shiftKey ? 50 : 10;
        let nextHeight = null;
        if (event.key === 'ArrowUp') nextHeight = currentHeight - step;
        if (event.key === 'ArrowDown') nextHeight = currentHeight + step;
        if (event.key === 'Home') nextHeight = Number(handle.dataset.chartResizeMin);
        if (event.key === 'End') nextHeight = Number(handle.dataset.chartResizeMax);
        if (nextHeight === null) return;
        event.preventDefault();
        setResizableChartHeight(handle, nextHeight);
      });

      handle.addEventListener('dblclick', () => {
        if (handle.dataset.chartResizeTarget === 'priceChartStage') chooseChartHeight(null);
        else setResizableChartHeight(handle, Number(handle.dataset.chartResizeDefault));
      });
    });

    initializeSideResizer();
    document.getElementById('chartSizeReset')?.addEventListener('click', resetChartSize);
    updateChartSizeReset();
  }

  // Wide screens keep the chart in view and show the other sections in a side panel beside it (app.css lays
  // the page out); the Chart tab is hidden there, so choosing it shows technical analysis beside the chart.
  const STOCK_WORKSPACE_SIDE_BY_SIDE = window.matchMedia('(min-width: 1360px)');

  function activateStockWorkspace(section, updateHash = true, moveFocus = false) {
    const requestedSection = STOCK_WORKSPACE_SECTIONS.includes(section) ? section : 'general';
    const sideBySide = STOCK_WORKSPACE_SIDE_BY_SIDE.matches;
    const nextSection = sideBySide && requestedSection === 'general' ? 'technical-analysis' : requestedSection;
    const tabs = [...document.querySelectorAll('[data-stock-workspace-tab]')];

    document.documentElement.classList.toggle('stock-workspace-side-by-side', sideBySide);
    updateChartSizeReset();
    tabs.forEach(tab => {
      const isActive = tab.dataset.stockWorkspaceTab === nextSection;
      tab.classList.toggle('active', isActive);
      tab.setAttribute('aria-selected', String(isActive));
      tab.tabIndex = isActive ? 0 : -1;
      if (isActive && moveFocus) tab.focus();
    });

    document.querySelectorAll('[data-stock-workspace-panel]').forEach(panel => {
      const isActive = panel.dataset.stockWorkspacePanel === nextSection
        || (sideBySide && panel.dataset.stockWorkspacePanel === 'general');
      panel.hidden = !isActive;
      panel.classList.toggle('active', isActive);
    });

    if (updateHash && !(sideBySide && requestedSection === 'general') && window.location.hash !== `#${nextSection}`) {
      window.history.replaceState(null, '', `${window.location.pathname}${window.location.search}#${nextSection}`);
    }

    if (nextSection === 'general' || sideBySide) {
      window.requestAnimationFrame(() => window.requestAnimationFrame(resizeGeneralWorkspaceCharts));
    }
  }

  function initializeStockWorkspaceTabs() {
    const tabs = [...document.querySelectorAll('[data-stock-workspace-tab]')];
    tabs.forEach((tab, index) => {
      tab.addEventListener('click', () => activateStockWorkspace(tab.dataset.stockWorkspaceTab));
      tab.addEventListener('keydown', event => {
        let nextIndex = null;
        if (event.key === 'ArrowRight') nextIndex = (index + 1) % tabs.length;
        if (event.key === 'ArrowLeft') nextIndex = (index - 1 + tabs.length) % tabs.length;
        if (event.key === 'Home') nextIndex = 0;
        if (event.key === 'End') nextIndex = tabs.length - 1;
        if (nextIndex === null) return;
        event.preventDefault();
        activateStockWorkspace(tabs[nextIndex].dataset.stockWorkspaceTab, true, true);
      });
    });

    window.addEventListener('hashchange', () => {
      activateStockWorkspace(stockWorkspaceSectionFromHash(), false);
    });
    STOCK_WORKSPACE_SIDE_BY_SIDE.addEventListener('change', () => {
      activateStockWorkspace(stockWorkspaceSectionFromHash(), false);
    });
    activateStockWorkspace(stockWorkspaceSectionFromHash(), false);
  }

  /** A stop or target price for the dialog's fields, rounded to the precision prices are shown with. */
  function demoPlanText(value) {
    const number = Number(value);
    if (!Number.isFinite(number) || number <= 0) return '';
    return String(Number(number.toFixed(number < 1 ? 6 : 4)));
  }

  /** {@code fromChart}: opened from a long or short position drawn on the chart, whose stop and target prefill the plan. */
  function openStockDemoTradeDialog(side, fromChart = false, plan = {}) {
    const dialog = document.getElementById('stockDemoTradeDialog');
    const status = document.getElementById('stockDemoTradeStatus');
    const sizeInput = document.getElementById('stockDemoTradeSizeInput');
    const sizeField = document.getElementById('stockDemoTradeSizeField');
    const confirmButton = document.getElementById('confirmStockDemoTrade');
    pendingStockDemoTradeSide = side === 'SELL' ? 'SELL' : 'BUY';
    pendingStockDemoTradeInterval = currentInterval;
    pendingStockDemoTradeRequestId = crypto.randomUUID();
    stockDemoTradeSizeMode = 'none';
    document.querySelectorAll('[data-stock-demo-size-mode]').forEach(option => {
      option.classList.toggle('active', option.dataset.stockDemoSizeMode === 'none');
      option.setAttribute('aria-pressed', String(option.dataset.stockDemoSizeMode === 'none'));
    });
    sizeField.hidden = true;
    sizeInput.value = '';
    document.getElementById('stockDemoTradeStop').value = demoPlanText(plan.stop);
    document.getElementById('stockDemoTradeTarget').value = demoPlanText(plan.target);
    document.getElementById('stockDemoTradeDialogTitle').textContent =
            i18n.t(pendingStockDemoTradeSide === 'BUY' ? 'outlook.demoBuyTitle' : 'outlook.demoSellTitle', ticker);
    document.getElementById('stockDemoTradeExplanation').textContent =
            i18n.t(pendingStockDemoTradeSide === 'BUY' ? 'outlook.demoBuyText' : 'outlook.demoSellText');
    status.textContent = i18n.t(`sw.demo.analysisSaved.${apiIntervalEnum(pendingStockDemoTradeInterval)}`);
    // The trade records the current quote; the drawn entry, target and stop stay on the chart.
    // The quote the trade will record, so the stop and target can be set against it.
    const quote = document.getElementById('livePriceDisplay').textContent.trim();
    if (/[0-9]/.test(quote)) status.textContent = `${i18n.t('sw.demo.quote', quote)} ${status.textContent}`;
    if (fromChart) status.textContent = `${status.textContent} ${i18n.t('sw.demo.fromPosition')}`;
    confirmButton.disabled = false;
    confirmButton.textContent = i18n.t('outlook.createDemoTrade');
    dialog.showModal();
  }

  function initializeStockDemoTrading() {
    const dialog = document.getElementById('stockDemoTradeDialog');
    const status = document.getElementById('stockDemoTradeStatus');
    const sizeInput = document.getElementById('stockDemoTradeSizeInput');
    const sizeField = document.getElementById('stockDemoTradeSizeField');
    const confirmButton = document.getElementById('confirmStockDemoTrade');

    document.querySelectorAll('[data-stock-demo-trade]').forEach(button => {
      button.addEventListener('click', () => openStockDemoTradeDialog(button.dataset.stockDemoTrade));
    });

    document.getElementById('cancelStockDemoTrade').addEventListener('click', () => dialog.close());
    document.getElementById('closeStockDemoTradeBtn').addEventListener('click', () => dialog.close());
    document.querySelectorAll('[data-stock-demo-size-mode]').forEach(button => {
      button.addEventListener('click', () => {
        stockDemoTradeSizeMode = button.dataset.stockDemoSizeMode;
        document.querySelectorAll('[data-stock-demo-size-mode]').forEach(option => {
          option.classList.toggle('active', option === button);
          option.setAttribute('aria-pressed', String(option === button));
        });
        sizeField.hidden = stockDemoTradeSizeMode === 'none';
        document.getElementById('stockDemoTradeSizeLabel').textContent =
                i18n.t(stockDemoTradeSizeMode === 'quantity' ? 'outlook.numberOfShares' : 'outlook.virtualAmount');
        document.getElementById('stockDemoTradeSizeHelp').textContent =
                i18n.t(stockDemoTradeSizeMode === 'quantity' ? 'outlook.amountFromPrice' : 'outlook.quantityFromPrice');
      });
    });

    confirmButton.addEventListener('click', async () => {
      const size = sizeInput.value;
      if (stockDemoTradeSizeMode !== 'none' && (!size || Number(size) <= 0)) {
        status.textContent = i18n.t('outlook.positiveSize');
        return;
      }
      confirmButton.disabled = true;
      confirmButton.textContent = i18n.t('outlook.capturingQuote');
      try {
        const response = await fetch(`/api/virtual-trades/${encodedTicker}`, {
          method: 'POST',
          headers: secureJsonHeaders(),
          body: JSON.stringify({
            side: pendingStockDemoTradeSide,
            interval: pendingStockDemoTradeInterval,
            quantity: stockDemoTradeSizeMode === 'quantity' ? size : null,
            notionalValue: stockDemoTradeSizeMode === 'notional' ? size : null,
            clientRequestId: pendingStockDemoTradeRequestId,
            stopPrice: document.getElementById('stockDemoTradeStop').value || null,
            targetPrice: document.getElementById('stockDemoTradeTarget').value || null
          })
        });
        if (!response.ok) {
          const error = await response.json().catch(() => ({}));
          throw new Error(error.message || error.detail || error.error || i18n.t('outlook.createFailed'));
        }
        const trade = await response.json();
        window.location.assign(trade.detailUrl);
      } catch (error) {
        status.textContent = error.message || i18n.t('outlook.createFailed');
        confirmButton.disabled = false;
        confirmButton.textContent = i18n.t('outlook.createDemoTrade');
      }
    });
  }

  window.addEventListener('resize', () => {
    if (!refitChartToWindow()) scheduleGeneralWorkspaceChartResize();
  });

  window.addEventListener('stockwatch:themechange', event => {
    if (!chartView.chart) return;
    chartView.applyTheme(event.detail?.theme);
    scheduleAnchoredVolumeProfileRender();
  });

  document.querySelectorAll('[data-chart-type]').forEach(button => {
    button.addEventListener('click', () => setChartType(button.dataset.chartType, true, activeChart()));
  });
  document.querySelectorAll('[data-chart-range]').forEach(button => {
    button.addEventListener('click', () => showDateRange(button.dataset.chartRange));
  });
  document.querySelectorAll('[data-chart-scale]').forEach(button => {
    button.addEventListener('click', () => togglePriceScale(button.dataset.chartScale));
  });
  document.querySelectorAll('[data-chart-icon]').forEach(button => {
    const names = { data: 'dataWindow', camera: 'camera', fullscreen: 'fullscreen', draw: 'trendLine', layout: 'chartLayout' };
    if (typeof StockWatchDrawingIcons !== 'undefined') button.append(StockWatchDrawingIcons.icon(names[button.dataset.chartIcon], 16));
  });
  document.getElementById('goToDateForm').addEventListener('submit', goToDate);
  document.getElementById('openIndicatorBrowser').addEventListener('click', () => activeChart().indicatorManager?.openBrowser());
  document.getElementById('dataWindowToggle').addEventListener('click', toggleDataWindow);
  document.getElementById('chartImageDownload').addEventListener('click', downloadChartImage);
  document.getElementById('chartImageCopy').addEventListener('click', copyChartImage);
  // Share link… (chart-share-dialog.js, when shared links are on): the chart as saved, read-only, for signed-in users.
  if (typeof StockWatchShareDialog !== 'undefined') {
    StockWatchShareDialog.attach({
      symbol: ticker,
      interval: () => currentInterval,
      chart: chartView,
      layout: () => stockMultiChart?.shareLayout?.() || null,
      menu: document.getElementById('chartImageMenu')
    });
  }
  // The menu closes after a choice; focus goes back to the camera button instead of a hidden menu item.
  document.querySelectorAll('#chartImageMenu .chart-control-menu-item').forEach(item => item.addEventListener('click', () => {
    document.getElementById('chartImageButton').focus({ preventScroll: true });
  }));
  document.getElementById('chartFullscreenButton').addEventListener('click', toggleChartFullscreen);
  // On phones the drawing rail is folded away until asked for; wider screens always show it.
  document.getElementById('drawingRailToggle').addEventListener('click', event => {
    const host = document.getElementById('drawingToolbarHost');
    const open = host.classList.toggle('is-open');
    event.currentTarget.setAttribute('aria-expanded', String(open));
    event.currentTarget.setAttribute('aria-pressed', String(open));
    requestAnimationFrame(() => { if (!refitChartToWindow()) scheduleGeneralWorkspaceChartResize(); });
  });
  document.getElementById('splitMarkersToggle').addEventListener('click', toggleSplitMarkers);
  document.getElementById('chartAlertsButton').addEventListener('click', () => {
    if (typeof StockWatchChartAlerts !== 'undefined') StockWatchChartAlerts.openManager();
  });
  document.addEventListener('fullscreenchange', onChartFullscreenChange);
  document.addEventListener('keydown', event => {
    // "/" opens the indicator list, as on TradingView.
    if (event.key !== '/' || event.ctrlKey || event.metaKey || event.altKey) return;
    if (event.target.closest?.('input, textarea, select, [contenteditable="true"], dialog')) return;
    if (document.getElementById('generalWorkspacePanel').hidden) return;
    event.preventDefault();
    activeChart().indicatorManager?.openBrowser();
  });
  // On a phone showing another chart than chart 1, the interval buttons act on that chart.
  document.querySelectorAll('[data-chart-interval]').forEach(button => {
    button.addEventListener('click', () => {
      if (stockMultiChart?.changeShownInterval(button.dataset.chartInterval)) return;
      changeInterval(button.dataset.chartInterval);
    });
  });
  document.getElementById('elliottOverlayToggle').addEventListener('click', toggleElliottOverlays);
  document.getElementById('elliottSubwaveToggle').addEventListener('click', toggleElliottSubwaves);
  document.getElementById('harmonicOverlayToggle').addEventListener('click', toggleHarmonicOverlays);
  document.getElementById('candlestickOverlayToggle')
          .addEventListener('click', showHistoricalCandlestickViewPicker);
  document.getElementById('anchoredVolumeProfileToggle')
          .addEventListener('click', toggleAnchoredVolumeProfile);
  document.getElementById('volumeChartToggle')
          .addEventListener('click', toggleVolumeChart);
  document.querySelectorAll('.chart-control-menu .chart-control-menu-item').forEach(button => {
    button.addEventListener('click', () => button.closest('.chart-control-menu')?.removeAttribute('open'));
  });
  document.addEventListener('click', event => {
    document.querySelectorAll('.chart-control-menu[open]').forEach(menu => {
      if (!menu.contains(event.target)) menu.removeAttribute('open');
    });
  });
  document.addEventListener('keydown', event => {
    if (event.key !== 'Escape') return;
    document.querySelectorAll('.chart-control-menu[open]').forEach(menu => menu.removeAttribute('open'));
  });
  document.getElementById('followCongressionalActivityBtn')
          .addEventListener('click', toggleCongressionalActivityFollow);
  document.getElementById('showCongressionalHistoryBtn')
          .addEventListener('click', showCongressionalHistory);
  document.getElementById('closeCongressionalHistoryBtn')
          .addEventListener('click', () => document.getElementById('congressionalHistoryDialog').close());
  document.getElementById('followInsiderActivityBtn')
          .addEventListener('click', toggleInsiderActivityFollow);
  document.getElementById('showInsiderHistoryBtn')
          .addEventListener('click', showInsiderHistory);
  document.getElementById('closeInsiderHistoryBtn')
          .addEventListener('click', () => document.getElementById('insiderHistoryDialog').close());
  for (const id of ['closeHistoricalCandlestickLookbackBtn', 'cancelHistoricalScanBtn']) {
    document.getElementById(id).addEventListener('click', () => document.getElementById('historicalCandlestickLookbackDialog').close());
  }
  document.getElementById('historicalScanInterval').addEventListener('change', event => {
    showHistoricalCandlestickLookbackPicker(event.target.value);
  });
  document.getElementById('historicalScanView').addEventListener('change', updateHistoricalCandlestickLookbackPreview);
  document.getElementById('historicalCandlestickLookbackInput')
          .addEventListener('input', updateHistoricalCandlestickLookbackPreview);
  document.getElementById('historicalCandlestickLookbackForm')
          .addEventListener('submit', submitHistoricalCandlestickLookback);
  document.getElementById('closeHistoricalCandlestickResultsBtn')
          .addEventListener('click', () => document.getElementById('historicalCandlestickResultsDialog').close());
  document.getElementById('changeHistoricalCandlestickIntervalBtn')
          .addEventListener('click', showHistoricalCandlestickIntervalPicker);

  const historicalCandlestickCard = document.getElementById('historicalCandlestickHoverCard');
  historicalCandlestickCard.addEventListener('mouseenter', () => {
    historicalCandlestickCardHovered = true;
    clearTimeout(historicalCandlestickCardHideTimer);
  });
  historicalCandlestickCard.addEventListener('mouseleave', () => {
    historicalCandlestickCardHovered = false;
    if (!historicalCandlestickCardPinned) scheduleHistoricalCandlestickCardHide();
  });
  document.getElementById('historicalCandlestickCardClose')
          .addEventListener('click', hideHistoricalCandlestickCard);
  document.getElementById('previousHistoricalCandlestickSignal')
          .addEventListener('click', () => moveHistoricalCandlestickCard(-1));
  document.getElementById('nextHistoricalCandlestickSignal')
          .addEventListener('click', () => moveHistoricalCandlestickCard(1));
  document.addEventListener('keydown', event => {
    if (event.key === 'Escape' && activeHistoricalCandlestickSignals.length) {
      hideHistoricalCandlestickCard();
    }
  });
  window.requestStockWatchNavigation = destination => {
    requestGuardedNavigation(() => window.location.assign(destination));
  };
  bindUnsavedAlertGuards();

  window.onload = async () => {
    await initCharts();
    stockMultiChart = createStockMultiChart();
    initializeResizableCharts();
    initializeStockWorkspaceTabs();
    initializeStockDemoTrading();
    initializeCompareDialog();
  };
