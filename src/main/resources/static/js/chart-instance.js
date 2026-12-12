// One stock chart: its Lightweight Charts chart, the main price series and chart type, the price-only view (Renko,
// Line break, Kagi, Point & Figure), the price scale, split markers, the volume pane switch, lines that follow the price
// scale, the legends, the drawing and indicator managers and the chart image. The page around it (toolbar, signal
// overlays, data loading, height and side panel) talks to it through `hooks`, so several charts can later share a page.
(function (root) {
  'use strict';

  const i18n = () => root.StockWatchI18n;
  const PRICE_SCALE_MODES = Object.freeze({ normal: 'Normal', log: 'Logarithmic', percent: 'Percentage', indexed: 'IndexedTo100' });
  const currentTheme = () => root.document.documentElement.dataset.theme;

  function themeOptions(theme = currentTheme()) {
    const light = theme === 'light';
    return {
      layout: {
        textColor: light ? '#526158' : '#858c82',
        fontFamily: '"Geist", ui-sans-serif, -apple-system, BlinkMacSystemFont, Segoe UI, sans-serif',
        background: { type: 'solid', color: 'transparent' }
      },
      grid: {
        vertLines: { color: light ? 'rgba(31, 48, 37, 0.09)' : 'rgba(255, 255, 255, 0.035)' },
        horzLines: { color: light ? 'rgba(31, 48, 37, 0.09)' : 'rgba(255, 255, 255, 0.035)' }
      },
      crosshair: { mode: 0 },
      rightPriceScale: {
        borderColor: light ? 'rgba(27, 43, 33, 0.14)' : 'rgba(255, 255, 255, 0.07)'
      },
      timeScale: {
        borderColor: light ? 'rgba(27, 43, 33, 0.14)' : 'rgba(255, 255, 255, 0.07)'
      }
    };
  }

  function seriesThemeOptions(theme = currentTheme()) {
    const light = theme === 'light';
    return {
      candles: {
        upColor: light ? '#078568' : '#64e8bd',
        downColor: light ? '#d23f59' : '#ff647c',
        wickUpColor: light ? '#078568' : '#64e8bd',
        wickDownColor: light ? '#d23f59' : '#ff647c',
        borderVisible: false
      },
      line: {
        color: light ? '#477a12' : '#b7f34a',
        lineWidth: 2,
        crosshairMarkerVisible: true
      },
      volumeUp: light ? 'rgba(7, 133, 104, 0.64)' : 'rgba(100, 232, 189, 0.72)',
      volumeDown: light ? 'rgba(210, 63, 89, 0.58)' : 'rgba(255, 100, 124, 0.72)'
    };
  }

  function priceColors(theme = currentTheme()) {
    const seriesTheme = seriesThemeOptions(theme);
    return {
      up: seriesTheme.candles.upColor,
      down: seriesTheme.candles.downColor,
      line: seriesTheme.line.color,
      neutral: theme === 'light' ? '#2869bc' : '#60a5fa'
    };
  }

  function formatPlainPrice(price) {
    const value = Number(price);
    return i18n().number(value, Math.abs(value) < 1 ? 4 : 2);
  }

  /** "2026-11-30" for a chart time given as that string, seconds or {year, month, day}. */
  function chartTimeKey(time) {
    if (typeof time === 'string') return time;
    if (typeof time === 'number') return new Date(time * 1000).toISOString().slice(0, 10);
    if (time && Number.isInteger(time.year) && Number.isInteger(time.month) && Number.isInteger(time.day)) {
      return `${time.year}-${String(time.month).padStart(2, '0')}-${String(time.day).padStart(2, '0')}`;
    }
    return '';
  }

  class ChartInstance {
    /**
     * @param options.symbol the chart's symbol
     * @param options.interval function returning the chart's interval ('1d', '1wk', '1mo')
     * @param options.store the chart's StockWatchCandleStore
     * @param options.parts the chart's elements: {stage, container, priceOnlyContainer, priceOnlyLegend, body, toolbarHost}
     * @param options.readOnly true shows a shared chart: drawings and indicators are shown, never edited or saved
     * @param options.drawingStore the drawings' store when they are not the account's ({load, persist})
     * @param options.indicatorFetchers {layout(), indicators()} when the indicators are not the account's
     * @param options.hooks what the page does when the chart changes; every hook is optional:
     *   priceRepaint() the price pane repainted: overlays drawn as HTML follow it;
     *   seriesReplaced() a new main series replaced the old one (chart type changed);
     *   chartTypeChanging(type) before a new chart type is shown;
     *   scaleChanged() the price scale settings changed (toolbar buttons follow);
     *   stageHeightChanged() the price-only view opened or closed, which changes the chart's parts;
     *   panesChanged() an indicator pane was added, removed or moved;
     *   status(message) a short message for the chart's status line;
     *   layoutLoaded(extras), paneHeightsChanged(), demoTrade(request), drawingAlert(drawing), indicatorAlert(config).
     */
    constructor(options) {
      this.symbol = options.symbol;
      // Several charts on one page: each saves its own layout (scope), shares the account's per-indicator defaults
      // (typeDefaults, saved only by the chart that owns them) and lets the page choose the active chart.
      this.scope = options.scope || 'stock';
      this.typeDefaults = options.typeDefaults || null;
      this.ownsTypeDefaults = options.ownsTypeDefaults !== false;
      this.activateOnHover = options.activateOnHover !== false;
      this.readOnly = options.readOnly === true;
      this.drawingStore = options.drawingStore || null;
      this.indicatorFetchers = options.indicatorFetchers || null;
      this.intervalOf = options.interval;
      this.store = options.store;
      this.parts = options.parts;
      this.hooks = options.hooks || {};
      this.chart = null;
      this.priceSeries = null;
      this.volumeSeries = null;
      this.drawingManager = null;
      this.indicatorManager = null;
      this.chartType = 'candles';
      // The main series' type. A price-only type shows its own chart over the time-based one and leaves the main
      // series, its indicators and drawings as they are.
      this.seriesType = 'candles';
      this.currency = 'USD';
      this.volumeEnabled = true;
      this.scale = { mode: 'normal', invert: false, auto: true };
      this.logScaleApplied = false;
      this.splits = { enabled: true, data: [] };
      this.priceOnly = { chart: null, series: null, kind: null, items: [], fitPending: false, settings: { box: null, lines: 3 } };
      this.anchoredOverlays = new Set();
      this.anchorCache = { candles: null, length: -1, type: null, lastClose: null, anchors: [] };
      this.baselineFrame = null;
      this.repaintQueued = false;
      // Candle replay's day (an ISO date) while the chart stands on it; null for the live chart.
      this.replayDay = null;
      // A shared chart's last day (an ISO date): its image says so instead of today's date.
      this.pricesUpTo = null;
      // Elliott and harmonic points, candlestick hit areas and the volume profile are HTML or their own canvas. The
      // price pane draws this view on every repaint, scale changes (invert, log, percentage) included, and they follow.
      const views = [{ zOrder: () => 'bottom', renderer: () => ({ draw: () => this.followRepaint() }) }];
      this.repaintHook = { paneViews: () => views };
      this.legendInfo = param => this.priceLegendInfo(param);
    }

    get interval() {
      return this.intervalOf();
    }

    /** Creates the chart (price, volume and indicator panes share its time axis and crosshair) and its main series. */
    mount() {
      const options = themeOptions();
      this.chart = root.StockWatchCharts.createChart(this.parts.container, {
        ...options,
        layout: { ...options.layout, panes: { enableResize: true } }
      });
      const removeChartSeries = this.chart.removeSeries.bind(this.chart);
      this.chart.removeSeries = series => {
        this.anchoredOverlays.delete(series);
        removeChartSeries(series);
      };
      this.chart.timeScale().subscribeVisibleLogicalRangeChange(() => this.scheduleBaselineUpdate());
      this.priceSeries = this.createPriceSeries();
      return this.chart;
    }

    followRepaint() {
      if (this.repaintQueued) return;
      this.repaintQueued = true;
      queueMicrotask(() => {
        this.repaintQueued = false;
        this.hooks.priceRepaint?.();
      });
    }

    /** Price-pane height in pixels; overlays positioned over the price pane stay inside it. */
    pricePaneHeight() {
      try {
        const height = this.chart.panes()[0].getHeight();
        if (Number.isFinite(height) && height > 0) return height;
      } catch (ignored) {
        // Before the first layout the stage height is the best estimate.
      }
      return this.parts.stage.clientHeight;
    }

    // ---- main price series and chart types

    setPriceSeriesData() {
      if (!this.priceSeries) return;
      this.priceSeries.setData(StockWatchChartTypes.data(this.seriesType, this.store.bars(), priceColors()));
      if (this.seriesType === 'baseline') this.scheduleBaselineUpdate();
      this.reanchorPriceOverlays();
      this.renderPriceOnlyChart();
    }

    /** The price axis shows the currency; volume and indicator panes keep their own number formats. */
    priceSeriesFormat() {
      // Phones need the axis width for the chart, so the currency is left off there.
      const narrow = root.matchMedia?.('(max-width: 600px)');
      return {
        type: 'custom',
        minMove: 0.01,
        formatter: price => (narrow?.matches ? i18n().number(price, 2) : `${i18n().number(price, 2)} ${this.currency}`)
      };
    }

    setCurrency(currency) {
      this.currency = currency;
      this.priceSeries?.applyOptions({ priceFormat: this.priceSeriesFormat() });
    }

    createPriceSeries() {
      const series = StockWatchChartTypes.create(this.chart, this.seriesType, priceColors(), { priceFormat: this.priceSeriesFormat() });
      // Indicators and overlays draw above the price.
      series.setSeriesOrder?.(0);
      series.attachPrimitive?.(this.repaintHook);
      return series;
    }

    /** The main series' bars as {time, close}: what overlay lines on its scale are measured from. */
    priceAnchors() {
      const candles = this.store.bars();
      const cache = this.anchorCache;
      const lastClose = candles[candles.length - 1]?.close ?? null;
      if (cache.candles !== candles || cache.length !== candles.length || cache.type !== this.seriesType
              || cache.lastClose !== lastClose) {
        const points = StockWatchChartTypes.data(this.seriesType, candles, priceColors());
        this.anchorCache = {
          candles, length: candles.length, type: this.seriesType, lastClose,
          anchors: points.map(point => ({ time: point.time, close: Number.isFinite(point.close) ? point.close : point.value }))
        };
      }
      return this.anchorCache.anchors;
    }

    /**
     * A line on the price scale (Elliott waves, harmonic patterns, candlestick trends) that stays with the candles in
     * every scale mode; a plain line series is measured from its own first point in percentage and indexed scales.
     */
    addPriceOverlayLine(options) {
      const series = StockWatchChartTypes.addAnchoredLine(this.chart, options, () => this.priceAnchors());
      this.anchoredOverlays.add(series);
      return series;
    }

    reanchorPriceOverlays() {
      this.anchoredOverlays.forEach(series => {
        try { series.reanchor(); } catch (error) { this.anchoredOverlays.delete(series); }
      });
    }

    static chartType(type) {
      return StockWatchChartTypes.TYPES.includes(type) ? type : 'candles';
    }

    /** Shows the chart type; the page updates its toolbar and saves the choice. */
    setChartType(type) {
      const next = ChartInstance.chartType(type);
      this.chartType = next;
      if (!this.chart) return;
      this.hooks.chartTypeChanging?.(next);
      if (StockWatchChartTypes.isPriceOnly(next)) {
        this.showPriceOnlyView();
        return;
      }
      this.hidePriceOnlyView();
      if (next === this.seriesType) return;
      this.seriesType = next;
      const previous = this.priceSeries;
      this.priceSeries = this.createPriceSeries();
      this.setPriceSeriesData();
      this.drawingManager?.setSeries(this.priceSeries);
      if (previous) this.chart.removeSeries(previous);
      this.indicatorManager?.setPriceSeries(this.priceSeries);
      this.applySplitMarkers();
      this.applyPriceScale();
      this.hooks.seriesReplaced?.();
    }

    /** A baseline chart splits above and below the close of the first visible candle. */
    scheduleBaselineUpdate() {
      if (this.seriesType !== 'baseline' || this.baselineFrame !== null) return;
      this.baselineFrame = requestAnimationFrame(() => {
        this.baselineFrame = null;
        // Read at frame time: an older page may have been added since this was scheduled.
        const candles = this.store.bars();
        const range = this.chart?.timeScale().getVisibleLogicalRange();
        if (!range || !candles.length || this.seriesType !== 'baseline') return;
        const index = Math.max(0, Math.min(candles.length - 1, Math.ceil(range.from)));
        this.priceSeries.applyOptions({ baseValue: { type: 'price', price: candles[index].close } });
      });
    }

    // ---- price-only view: Renko, Line break, Kagi, Point & Figure

    priceOnlyActive() {
      return Boolean(this.priceOnly.chart) && StockWatchChartTypes.isPriceOnly(this.chartType);
    }

    /** Price-only positions are numbered; their labels show the date of the candle that completed each one. */
    priceOnlyDate(time) {
      const item = this.priceOnly.items[StockWatchChartTypes.elementIndex(time)];
      if (!item) return '';
      // "25 Oct '22", like the drawing tools' date labels.
      const date = new Date(item.timestamp * 1000);
      return `${date.getUTCDate()} ${i18n().date(date, { month: 'short', timeZone: 'UTC' })} '${String(date.getUTCFullYear()).slice(-2)}`;
    }

    ensurePriceOnlyChart() {
      if (this.priceOnly.chart) return;
      const options = themeOptions();
      this.priceOnly.chart = root.StockWatchCharts.createChart(this.parts.priceOnlyContainer, {
        ...options,
        timeScale: { ...options.timeScale, tickMarkFormatter: time => this.priceOnlyDate(time) },
        localization: { timeFormatter: time => this.priceOnlyDate(time) }
      });
    }

    showPriceOnlyView() {
      this.ensurePriceOnlyChart();
      // Show the newest elements once data is there (it may still be loading).
      this.priceOnly.fitPending = true;
      this.parts.stage.classList.add('price-only-view');
      this.parts.body?.classList.add('price-only-view');
      this.parts.priceOnlyContainer.hidden = false;
      this.parts.priceOnlyLegend.hidden = false;
      this.drawingManager?.setMode?.('cursor');
      this.priceOnly.kind = null;
      this.renderPriceOnlyChart();
      this.applyPriceScale();
      this.hooks.stageHeightChanged?.();
    }

    hidePriceOnlyView() {
      if (!this.parts.stage.classList.contains('price-only-view')) return;
      this.parts.stage.classList.remove('price-only-view');
      this.parts.body?.classList.remove('price-only-view');
      this.parts.priceOnlyContainer.hidden = true;
      this.parts.priceOnlyLegend.hidden = true;
      this.hooks.stageHeightChanged?.();
    }

    renderPriceOnlyChart() {
      const priceOnly = this.priceOnly;
      if (!this.priceOnlyActive() || !this.store.bars().length) return;
      const result = StockWatchChartTypes.priceOnly(this.chartType, this.store.bars(), priceOnly.settings);
      priceOnly.items = result.items;
      if (priceOnly.kind !== result.series) {
        if (priceOnly.series) priceOnly.chart.removeSeries(priceOnly.series);
        const colors = priceColors();
        priceOnly.series = result.series === 'candles'
                ? priceOnly.chart.addSeries(LightweightCharts.CandlestickSeries,
                        { ...StockWatchChartTypes.options('candles', colors), priceFormat: this.priceSeriesFormat() })
                : priceOnly.chart.addCustomSeries(result.series === 'kagi'
                        ? new StockWatchChartTypes.KagiView() : new StockWatchChartTypes.PointFigureView(),
                        { upColor: colors.up, downColor: colors.down, priceFormat: this.priceSeriesFormat(), priceLineVisible: false });
        priceOnly.kind = result.series;
      }
      priceOnly.series.setData(result.data);
      if (priceOnly.fitPending && priceOnly.items.length) {
        priceOnly.fitPending = false;
        priceOnly.chart.timeScale().setVisibleLogicalRange({ from: Math.max(0, priceOnly.items.length - 120), to: priceOnly.items.length - 1 + 3 });
      }
      this.renderPriceOnlyLegend(result);
    }

    renderPriceOnlyLegend(result) {
      const doc = root.document;
      const settings = this.priceOnly.settings;
      const chartType = this.chartType;
      const title = doc.createElement('strong');
      title.textContent = `${this.symbol} · ${i18n().t(`draw.interval.${this.interval}`)} · ${i18n().t(`sw.chartType.${chartType}`)}`;
      const field = doc.createElement('label');
      field.className = 'price-only-field';
      const caption = doc.createElement('span');
      const input = doc.createElement('input');
      input.type = 'number';
      input.min = chartType === 'lineBreak' ? '1' : '0';
      input.max = chartType === 'lineBreak' ? '10' : '';
      input.step = chartType === 'lineBreak' ? '1' : 'any';
      input.inputMode = 'decimal';
      if (chartType === 'lineBreak') {
        caption.textContent = i18n().t('sw.priceOnly.lines');
        input.value = String(settings.lines);
      } else {
        caption.textContent = i18n().t('sw.priceOnly.box');
        input.placeholder = i18n().t('sw.priceOnly.auto', formatPlainPrice(result.box));
        input.value = settings.box ? String(settings.box) : '';
        input.setAttribute('aria-describedby', 'priceOnlyNote');
      }
      input.addEventListener('change', () => {
        const value = Number(input.value);
        if (this.chartType === 'lineBreak') {
          settings.lines = Number.isInteger(value) && value >= 1 && value <= 10 ? value : 3;
        } else {
          settings.box = Number.isFinite(value) && value > 0 ? value : null;
        }
        this.indicatorManager?.setExtra('priceOnly', { ...settings });
        this.renderPriceOnlyChart();
      });
      field.append(caption, input);
      const note = doc.createElement('span');
      note.id = 'priceOnlyNote';
      note.className = 'price-only-note';
      note.textContent = i18n().t(chartType === 'pointFigure' ? 'sw.priceOnly.notePointFigure' : 'sw.priceOnly.note');
      this.parts.priceOnlyLegend.replaceChildren(title, field, note);
    }

    /** Box size and line count saved with the layout; invalid values fall back to automatic and 3 lines. */
    setPriceOnlySettings(saved) {
      const box = Number(saved?.box);
      const lines = Number(saved?.lines);
      this.priceOnly.settings.box = Number.isFinite(box) && box > 0 ? box : null;
      this.priceOnly.settings.lines = Number.isInteger(lines) && lines >= 1 && lines <= 10 ? lines : 3;
    }

    // ---- price scale

    applyPriceScale() {
      if (!this.chart) return;
      const mode = LightweightCharts.PriceScaleMode[PRICE_SCALE_MODES[this.scale.mode] || 'Normal'];
      const scale = { mode, invertScale: this.scale.invert, autoScale: this.scale.auto };
      this.chart.priceScale('right').applyOptions(scale);
      this.priceOnly.chart?.priceScale('right').applyOptions(scale);
      // Lines on the price scale leave out values at or below zero while it is logarithmic (a Bollinger lower band below
      // zero otherwise stretches it far below the candles), so they are built again when it switches to or from log.
      const log = this.scale.mode === 'log';
      if (log !== this.logScaleApplied) {
        this.logScaleApplied = log;
        this.reanchorPriceOverlays();
        this.indicatorManager?.priceScaleChanged();
      }
      this.hooks.scaleChanged?.();
    }

    /** Dragging the price axis switches automatic scaling off inside the chart; the settings follow. */
    syncAutoScale() {
      if (this.chart) this.scale.auto = this.chart.priceScale('right').options().autoScale !== false;
    }

    togglePriceScale(key) {
      if (key === 'invert') this.scale.invert = !this.scale.invert;
      else if (key === 'auto') this.scale.auto = true;
      else this.scale.mode = this.scale.mode === key ? 'normal' : key;
      this.applyPriceScale();
      this.indicatorManager?.setExtra('scale', { mode: this.scale.mode, invert: this.scale.invert });
    }

    /** A scale saved with the layout: {mode, invert}. */
    setSavedScale(saved) {
      this.scale.mode = Object.hasOwn(PRICE_SCALE_MODES, saved.mode) ? saved.mode : 'normal';
      this.scale.invert = saved.invert === true;
      this.applyPriceScale();
    }

    // ---- split markers

    setSplitData(splits) {
      this.splits.data = Array.isArray(splits) ? splits : [];
      this.applySplitMarkers();
    }

    applySplitMarkers() {
      if (!this.priceSeries?.setMarkers) return;
      const markers = [];
      if (this.splits.enabled) {
        const candles = this.store.bars();
        this.splits.data.forEach(split => {
          const candle = candles.find(item => item.timestamp > Number(split.lastTimestamp));
          if (!candle) return;
          markers.push({
            time: candle.time,
            position: 'aboveBar',
            shape: 'square',
            size: 0.8,
            color: '#ffbd59',
            text: i18n().t('sw.splitMarker', split.numerator, split.denominator)
          });
        });
      }
      this.priceSeries.setMarkers(markers);
    }

    setSplitMarkers(enabled, persist = true) {
      this.splits.enabled = enabled;
      this.applySplitMarkers();
      if (persist) this.indicatorManager?.setExtra('splits', enabled);
    }

    // ---- volume pane

    volumeHooks() {
      return {
        onCreate: series => { this.volumeSeries = series; },
        onRemove: () => { this.volumeSeries = null; }
      };
    }

    themedVolumeData(theme = currentTheme()) {
      const seriesTheme = seriesThemeOptions(theme);
      return this.store.volume().map(item => ({
        time: item.time,
        value: item.value,
        color: item.isUp ? seriesTheme.volumeUp : seriesTheme.volumeDown
      }));
    }

    setVolumeEnabled(enabled, persist = true) {
      this.volumeEnabled = enabled;
      this.indicatorManager?.setVolume(enabled, this.volumeHooks());
      if (persist) this.indicatorManager?.setExtra('volume', enabled);
    }

    // ---- candle replay: one bar more or less, drawn without setting the main series' data again

    /** Adds a revealed bar (a server candle) after the newest one. Returns what it drew: {price, volume}. */
    appendReplayBar(raw) {
      if (!this.store.append(raw)) return { price: 0, volume: 0 };
      const counts = { price: 0, volume: 0 };
      if (this.priceSeries) {
        // A chart type may colour or smooth a bar from the ones before it (Heikin Ashi, hollow candles): the newest
        // point of the whole series is the one to add.
        const points = StockWatchChartTypes.data(this.seriesType, this.store.bars(), priceColors());
        const point = points[points.length - 1];
        if (point && point.time === this.store.last().time) {
          this.priceSeries.update(point);
          counts.price = 1;
        }
      }
      if (this.volumeSeries) {
        const volume = this.store.volume()[this.store.volume().length - 1];
        const theme = seriesThemeOptions();
        this.volumeSeries.update({ time: volume.time, value: volume.value, color: volume.isUp ? theme.volumeUp : theme.volumeDown });
        counts.volume = 1;
      }
      this.afterReplayBar();
      return counts;
    }

    /** Takes back the newest bar, popping exactly what appendReplayBar drew for it. */
    popReplayBar(counts) {
      if (!this.store.popNewest()) return;
      if (counts?.price) this.priceSeries?.pop(counts.price);
      if (counts?.volume) this.volumeSeries?.pop(counts.volume);
      this.afterReplayBar();
    }

    afterReplayBar() {
      if (this.seriesType === 'baseline') this.scheduleBaselineUpdate();
      if (this.splits.data.length) this.applySplitMarkers();
      this.renderPriceOnlyChart();
    }

    // ---- theme

    applyTheme(theme) {
      if (!this.chart) return;
      this.chart.applyOptions(themeOptions(theme));
      this.priceSeries.applyOptions(StockWatchChartTypes.options(this.seriesType, priceColors(theme)));
      if (this.priceOnly.chart) {
        this.priceOnly.chart.applyOptions(themeOptions(theme));
        this.priceOnly.kind = null;
      }
      this.setPriceSeriesData();
      this.indicatorManager?.refreshVolume();
      this.applySplitMarkers();
    }

    // ---- drawings, indicators and legends

    chartBars() {
      const volume = this.store.volume();
      return this.store.bars().map((candle, index) => ({
        time: candle.timestamp,
        open: candle.open,
        high: candle.high,
        low: candle.low,
        close: candle.close,
        volume: volume[index]?.value
      }));
    }

    createDrawingManager(features) {
      if (typeof root.StockWatchDrawing === 'undefined') return null;
      const symbol = this.symbol;
      // Drawings used to be kept per interval in this browser; they move into the account once.
      const legacyKeys = ['1d', '1wk', '1mo'].map(interval => ({ key: `stock:${symbol}:${interval}`, interval }));
      const manager = new root.StockWatchDrawing.DrawingManager({
        chart: this.chart,
        series: this.priceSeries,
        container: this.parts.stage,
        // Every chart of the symbol on the page shares one store, so they show the same drawings.
        store: this.drawingStore || root.StockWatchDrawing.ServerDrawingStore.shared(symbol, legacyKeys),
        readOnly: this.readOnly,
        // A shared chart has no drawing tools.
        ui: this.readOnly ? false : undefined,
        interval: this.interval,
        bars: () => this.chartBars(),
        priceFormatter: formatPlainPrice,
        features,
        activateOnHover: this.activateOnHover,
        toolbarHost: this.parts.toolbarHost
      });
      manager.on('demo-trade', request => this.hooks.demoTrade?.(request));
      manager.on('alert-request', drawing => this.hooks.drawingAlert?.(drawing));
      this.drawingManager = manager;
      return manager;
    }

    createIndicatorManager() {
      if (typeof root.StockWatchIndicatorManager === 'undefined') return null;
      const manager = new root.StockWatchIndicatorManager({
        chart: this.chart,
        priceSeries: this.priceSeries,
        stage: this.parts.stage,
        symbol: this.symbol,
        interval: this.interval,
        scope: this.scope,
        typeDefaults: this.typeDefaults,
        ownsTypeDefaults: this.ownsTypeDefaults,
        readOnly: this.readOnly,
        fetchers: this.indicatorFetchers,
        candles: () => this.store.bars(),
        anchors: () => this.priceAnchors(),
        volume: () => this.themedVolumeData(),
        priceFormatter: formatPlainPrice,
        drawings: this.drawingManager,
        onPanesChanged: () => this.hooks.panesChanged?.()
      });
      manager.onLayoutLoaded = extras => this.hooks.layoutLoaded?.(extras);
      manager.onPaneHeightsChanged = () => this.hooks.paneHeightsChanged?.();
      manager.onStatus = message => this.hooks.status?.(message);
      if (this.hooks.indicatorAlert) manager.onAlertRequest = config => this.hooks.indicatorAlert(config);
      this.indicatorManager = manager;
      manager.setVolume(this.volumeEnabled, this.volumeHooks());
      manager.setPriceInfo(this.legendInfo);
      return manager;
    }

    candleIndexAt(time) {
      const candles = this.store.bars();
      const key = chartTimeKey(time);
      let low = 0;
      let high = candles.length - 1;
      while (low <= high) {
        const middle = (low + high) >> 1;
        const value = candles[middle].time;
        if (value === key) return middle;
        if (value < key) low = middle + 1; else high = middle - 1;
      }
      return -1;
    }

    /** The price legend's first row: symbol, interval and the candle under the crosshair (else the latest). */
    priceLegendInfo(param) {
      const candles = this.store.bars();
      const title = `${this.symbol} · ${i18n().t(`draw.interval.${this.interval}`)}`;
      if (!candles.length) return { title };
      let index = param?.time ? this.candleIndexAt(param.time) : -1;
      if (index < 0) index = candles.length - 1;
      const candle = candles[index];
      const previous = index > 0 ? candles[index - 1].close : candle.open;
      const change = previous ? (candle.close - previous) / previous * 100 : 0;
      const colors = priceColors();
      const tone = candle.close >= candle.open ? colors.up : colors.down;
      return {
        title,
        values: [
          { label: i18n().t('sw.legend.open'), value: formatPlainPrice(candle.open), color: tone },
          { label: i18n().t('sw.legend.high'), value: formatPlainPrice(candle.high), color: tone },
          { label: i18n().t('sw.legend.low'), value: formatPlainPrice(candle.low), color: tone },
          { label: i18n().t('sw.legend.close'), value: formatPlainPrice(candle.close), color: tone },
          { value: `${change > 0 ? '+' : ''}${i18n().number(change, 2)}%`, color: change >= 0 ? colors.up : colors.down }
        ]
      };
    }

    /**
     * Legends and the data window at a time the pointer is not on, as when a linked chart's crosshair moves there:
     * Lightweight Charts 5.2.1 raises no crosshair event for setCrosshairPosition.
     */
    showValuesAt(time) {
      this.indicatorManager?.showValuesAt(time);
    }

    /** Legends and the data window show the newest candle again. */
    clearValues() {
      this.indicatorManager?.showValuesAt(null);
    }

    // ---- image

    /** The chart as an image: a title line, the chart with its legends, and the market-data credit. */
    /** The chart as an image; {credit: false} leaves the credit out (a tile of a layout image, which adds it once). */
    imageCanvas({credit = true} = {}) {
      if (!this.chart) return null;
      const priceOnly = this.priceOnlyActive();
      const container = priceOnly ? this.parts.priceOnlyContainer : this.parts.container;
      const light = root.StockWatchCharts.isLight();
      const styles = getComputedStyle(root.document.body);
      // In candle replay the image says which day the chart stands on, and a shared chart the day its prices end,
      // not today's date.
      const day = iso => i18n().date(new Date(`${iso}T00:00:00Z`), { year: 'numeric', month: 'short', day: 'numeric', timeZone: 'UTC' });
      const stamp = this.replayDay
        ? i18n().t('replay.imageHeader', day(this.replayDay))
        : this.pricesUpTo
          ? i18n().t('share.view.pricesUpTo', day(this.pricesUpTo))
          : i18n().date(new Date(), { year: 'numeric', month: 'short', day: 'numeric' });
      const typeName = priceOnly ? ` · ${i18n().t(`sw.chartType.${this.chartType}`)}` : '';
      const legends = priceOnly ? [] : [...this.parts.stage.querySelectorAll('.ind-legend:not([hidden])')].map(legend => ({
        top: parseFloat(legend.style.top) || 0,
        left: parseFloat(legend.style.left) || 0,
        lines: [...legend.querySelectorAll('.ind-legend-row')].map(row => {
          const name = row.querySelector('.ind-legend-name')?.textContent || '';
          const values = [...row.querySelectorAll('.ind-legend-value')].map(item => item.textContent).join('  ');
          return `${name}  ${values}`.trim();
        })
      }));
      return root.StockWatchChartSnapshot.compose({
        chartCanvas: (priceOnly ? this.priceOnly.chart : this.chart).takeScreenshot(true),
        cssWidth: container.clientWidth,
        title: `${this.symbol} · ${i18n().t(`draw.interval.${this.interval}`)}${typeName} · ${stamp} · StockWatch 24/7`,
        legends,
        credit: credit ? i18n().t('sw.snapshot.credit') : '',
        background: light ? '#ffffff' : '#0d1117',
        color: styles.color || (light ? '#182230' : '#e8edf3'),
        mutedColor: light ? '#5b6573' : '#9aa4b2'
      });
    }

    imageName() {
      return root.StockWatchChartSnapshot.fileName(this.symbol, this.interval);
    }
  }

  ChartInstance.themeOptions = themeOptions;
  ChartInstance.seriesThemeOptions = seriesThemeOptions;
  ChartInstance.priceColors = priceColors;
  ChartInstance.formatPlainPrice = formatPlainPrice;
  ChartInstance.chartTimeKey = chartTimeKey;
  ChartInstance.PRICE_SCALE_MODES = PRICE_SCALE_MODES;

  if (typeof module !== 'undefined' && module.exports) module.exports = ChartInstance;
  else root.StockWatchChartInstance = ChartInstance;
})(typeof window === 'undefined' ? globalThis : window);
