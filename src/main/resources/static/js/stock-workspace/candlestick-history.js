// Past candlestick signals on the stock page: the chart overlay, its card and the results dialog.
// Functions only: the page's state and start-up code are in ../stock-workspace.js, which loads last.

  function showHistoricalCandlestickViewPicker() {
    if (historicalCandlestickOverlayEnabled) {
      disableHistoricalCandlestickOverlay();
      return;
    }
    showHistoricalCandlestickLookbackPicker(currentInterval);
  }

  async function enableHistoricalCandlestickOverlay() {
    historicalCandlestickOverlayEnabled = true;
    if (!StockWatchChartTypes.isOhlc(chartView.chartType)) setChartType('candles');
    updateHistoricalCandlestickOverlayToggle();
    await refreshHistoricalCandlestickOverlay(currentInterval);
    if (historicalCandlestickOverlayEnabled) {
      document.getElementById('candlestickOverlayToggle').focus({ preventScroll: true });
    }
  }

  function disableHistoricalCandlestickOverlay() {
    historicalCandlestickOverlayEnabled = false;
    patternRangeLoader?.cancel('candles');
    historicalCandlestickOverlayRequestSequence++;
    historicalCandlestickOverlayHistory = null;
    historicalCandlestickOverlaySignals = [];
    clearHistoricalCandlestickOverlayVisuals();
    document.getElementById('candlestickOverlayStatus').textContent = '';
    updateHistoricalCandlestickOverlayToggle();
  }

  function updateHistoricalCandlestickOverlayToggle() {
    const button = document.getElementById('candlestickOverlayToggle');
    button.classList.toggle('active', historicalCandlestickOverlayEnabled);
    button.setAttribute('aria-pressed', String(historicalCandlestickOverlayEnabled));
    button.textContent = i18n.t(historicalCandlestickOverlayEnabled ? 'sw.toggle.candlesOn' : 'sw.toggle.candlesOff');
    renderChartOverlayChips();
  }

  async function refreshHistoricalCandlestickOverlay(interval) {
    if (!historicalCandlestickOverlayEnabled) return;
    const requestId = ++historicalCandlestickOverlayRequestSequence;
    const status = document.getElementById('candlestickOverlayStatus');
    status.classList.remove('error', 'warning');
    status.textContent = i18n.t(`sw.candles.loading.${apiIntervalEnum(interval)}`);
    try {
      const history = await loadPatternRange('candles', interval);
      if (requestId !== historicalCandlestickOverlayRequestSequence
              || !historicalCandlestickOverlayEnabled
              || currentInterval !== interval) return;
      clearHistoricalCandlestickOverlayVisuals();
      historicalCandlestickOverlayHistory = history;
      historicalCandlestickOverlaySignals = Array.isArray(history.signals) ? history.signals : [];
      rebuildHistoricalCandlestickHitTargets();
      updateHistoricalCandlestickOverlayStatus();
    } catch (error) {
      if (error.name === 'AbortError') return;
      if (requestId !== historicalCandlestickOverlayRequestSequence) return;
      status.classList.add('error');
      status.textContent = error.message || i18n.t('sw.candles.overlayFailed');
      console.warn('Historical candlestick overlay failed', error);
    }
  }

  function updateHistoricalCandlestickOverlayStatus() {
    if (!historicalCandlestickOverlayEnabled || !historicalCandlestickOverlayHistory) return;
    const loadedTimestamps = new Set(candleStore.bars().map(candle => Number(candle.timestamp)));
    const loadedSignalCount = historicalCandlestickOverlaySignals
            .filter(signal => loadedTimestamps.has(Number(signal.signalTimestamp))).length;
    const total = historicalCandlestickOverlaySignals.length;
    const olderNotice = loadedSignalCount < total
            ? i18n.plural('sw.candles.partlyLoaded', loadedSignalCount, loadedSignalCount)
            : i18n.t('sw.candles.allLoaded');
    document.getElementById('candlestickOverlayStatus').textContent = total === 0
            ? i18n.t(`sw.candles.none.${apiIntervalEnum(currentInterval)}`)
            : `${i18n.plural('sw.candles.shown', total, total)} ${olderNotice}`;
  }

  function clearHistoricalCandlestickOverlayVisuals() {
    const targetLayer = document.getElementById('historicalCandlestickHitTargets');
    if (targetLayer) targetLayer.replaceChildren();
    hideHistoricalCandlestickCard();
    historicalCandlestickTrendSeries?.setData([]);
    historicalCandlestickFormationSeries?.setData([]);
  }

  function rebuildHistoricalCandlestickHitTargets() {
    const targetLayer = document.getElementById('historicalCandlestickHitTargets');
    if (!targetLayer) return;
    targetLayer.replaceChildren();
    if (!historicalCandlestickOverlayEnabled) return;
    const loadedTimestamps = new Set(candleStore.bars().map(candle => Number(candle.timestamp)));
    historicalCandlestickOverlaySignals
            .filter(signal => loadedTimestamps.has(Number(signal.signalTimestamp)))
            .forEach(signal => {
              const button = document.createElement('button');
              const direction = String(signal.tradeSignal || '').toLowerCase();
              button.type = 'button';
              button.className = `historical-candlestick-hit-target ${direction}`;
              button.textContent = i18n.t(direction === 'sell' ? 'sw.marker.sellShort' : 'sw.marker.buy');
              button._historicalCandlestickSignal = signal;
              button._historicalCandlestickCluster = [signal];
              button.setAttribute('aria-label', `${signal.patternLabel}, ${signal.typeLabel}, ${signal.signalPeriodLabel}`);
              button.addEventListener('mouseenter', () => showHistoricalCandlestickCardFromTarget(button, false));
              button.addEventListener('mouseleave', () => {
                if (!historicalCandlestickCardPinned) scheduleHistoricalCandlestickCardHide();
              });
              button.addEventListener('focus', () => showHistoricalCandlestickCardFromTarget(button, false));
              button.addEventListener('blur', () => {
                if (!historicalCandlestickCardPinned) scheduleHistoricalCandlestickCardHide();
              });
              button.addEventListener('click', event => {
                event.stopPropagation();
                showHistoricalCandlestickCardFromTarget(button, true);
              });
              targetLayer.append(button);
            });
    scheduleHistoricalCandlestickHitTargetPositioning();
    updateHistoricalCandlestickOverlayStatus();
  }

  function scheduleHistoricalCandlestickHitTargetPositioning() {
    if (historicalCandlestickHitTargetFrame !== null) return;
    historicalCandlestickHitTargetFrame = requestAnimationFrame(() => {
      historicalCandlestickHitTargetFrame = null;
      positionHistoricalCandlestickHitTargets();
    });
  }

  function positionHistoricalCandlestickHitTargets() {
    if (!chartView.chart || !chartView.priceSeries || !historicalCandlestickOverlayEnabled) return;
    const stage = document.getElementById('priceChartStage');
    // Measured once: reading them after a button was hidden forced a layout per button.
    const stageWidth = stage.clientWidth;
    const paneHeight = chartView.pricePaneHeight();
    const candleByTimestamp = new Map(candleStore.bars().map(candle => [Number(candle.timestamp), candle]));
    const candidates = [];
    document.querySelectorAll('.historical-candlestick-hit-target').forEach(button => {
      button.hidden = true;
      const signal = button._historicalCandlestickSignal;
      const candle = candleByTimestamp.get(Number(signal?.signalTimestamp));
      if (!signal || !candle) return;
      const x = chartView.chart.timeScale().timeToCoordinate(candle.time);
      const buy = String(signal.tradeSignal).toUpperCase() === 'BUY';
      const candlePrice = buy ? Number(candle.low) : Number(candle.high);
      const candleY = chartView.priceSeries.priceToCoordinate(candlePrice);
      const y = Number(candleY) + (buy ? 22 : -22);
      if (!Number.isFinite(x) || !Number.isFinite(y)
              || x < 0 || x > stageWidth || y < 0 || y > paneHeight) return;
      candidates.push({button, signal, x, y, buy});
    });
    candidates.sort((left, right) => left.x - right.x || left.y - right.y);
    const clusters = [];
    for (const candidate of candidates) {
      const previous = clusters[clusters.length - 1];
      const joinsPrevious = previous
              && previous.buy === candidate.buy
              && Math.abs(candidate.x - previous.lastX) < 28;
      if (joinsPrevious) {
        previous.items.push(candidate);
        previous.lastX = candidate.x;
      } else {
        clusters.push({buy: candidate.buy, lastX: candidate.x, items: [candidate]});
      }
    }
    clusters.forEach(cluster => {
      const representative = cluster.items[0];
      const signals = cluster.items.map(item => item.signal);
      const averageX = cluster.items.reduce((sum, item) => sum + item.x, 0) / cluster.items.length;
      const edgeY = cluster.buy
              ? Math.max(...cluster.items.map(item => item.y))
              : Math.min(...cluster.items.map(item => item.y));
      representative.button.hidden = false;
      representative.button._historicalCandlestickCluster = signals;
      representative.button.textContent = signals.length > 1
              ? String(signals.length)
              : i18n.t(cluster.buy ? 'sw.marker.buy' : 'sw.marker.sell');
      representative.button.classList.toggle('cluster', signals.length > 1);
      representative.button.title = signals.length > 1
              ? i18n.plural(cluster.buy ? 'sw.cluster.BUY' : 'sw.cluster.SELL', signals.length, signals.length)
              : i18n.t('sw.openDetails', signals[0].patternLabel);
      representative.button.style.left = `${averageX}px`;
      representative.button.style.top = `${edgeY}px`;
    });
  }

  function showHistoricalCandlestickCardFromTarget(button, pinned) {
    const signals = button._historicalCandlestickCluster || [button._historicalCandlestickSignal];
    const point = {
      x: Number.parseFloat(button.style.left),
      y: Number.parseFloat(button.style.top)
    };
    showHistoricalCandlestickCard(signals, 0, point, pinned);
  }

  function showHistoricalCandlestickCard(signals, index, point, pinned) {
    if (!signals?.length) return;
    hideHarmonicFormationCard();
    hideElliottWaveCard();
    clearTimeout(historicalCandlestickCardHideTimer);
    historicalCandlestickCardPinned = pinned;
    activeHistoricalCandlestickSignals = signals;
    activeHistoricalCandlestickSignalIndex = Math.max(0, Math.min(signals.length - 1, index));
    renderActiveHistoricalCandlestickCard();
    const card = document.getElementById('historicalCandlestickHoverCard');
    card.hidden = false;
    positionHistoricalCandlestickCard(point || historicalCandlestickSignalCoordinate(
            activeHistoricalCandlestickSignals[activeHistoricalCandlestickSignalIndex]));
  }

  function renderActiveHistoricalCandlestickCard() {
    const signal = activeHistoricalCandlestickSignals[activeHistoricalCandlestickSignalIndex];
    if (!signal) return;
    document.getElementById('historicalCandlestickCardTitle').textContent = signal.patternLabel || signal.pattern;
    document.getElementById('historicalCandlestickCardStage').textContent =
            `${signal.signalPeriodLabel} - ${signal.typeLabel || tradeSignalDisplayLabel(signal.tradeSignal)} - ${signal.formationLabel}`;
    const status = document.getElementById('historicalCandlestickCardStatus');
    status.className = `elliott-wave-card-status ${signal.statusClass || 'pending'}`;
    status.textContent = signal.statusLabel || i18n.t('sw.awaitingOutcome');
    const outcome = historicalCandlestickCardOutcome(signal);
    const outcomeValue = document.getElementById('historicalCandlestickCardOutcomeValue');
    outcomeValue.textContent = outcome.value;
    outcomeValue.className = outcome.valueClass;
    document.getElementById('historicalCandlestickCardOutcomeLabel').textContent = outcome.label;
    document.getElementById('historicalCandlestickCardOutcomeWindow').textContent = outcome.detail;
    document.getElementById('historicalCandlestickCardTrend').textContent =
            historicalCandlestickTrendSentence(signal);
    document.getElementById('historicalCandlestickCardNote').textContent =
            signal.outcomeSummary || i18n.t('sw.candles.closingPrices');
    document.getElementById('historicalCandlestickCardLink').href =
            historicalCandlestickDetailUrl(signal, null, true);
    const navigation = document.getElementById('historicalCandlestickCardClusterNavigation');
    navigation.hidden = activeHistoricalCandlestickSignals.length <= 1;
    document.getElementById('historicalCandlestickCardClusterPosition').textContent =
            i18n.t('sw.cluster.position', activeHistoricalCandlestickSignalIndex + 1, activeHistoricalCandlestickSignals.length);
    highlightHistoricalCandlestickSignal(signal);
  }

  function historicalCandlestickTrendSentence(signal) {
    const trend = signal.trendLabel
            || i18n.t(String(signal.tradeSignal).toUpperCase() === 'BUY' ? 'sw.candles.requiredDowntrend' : 'sw.candles.requiredUptrend');
    const candles = Number(signal.formationCandles);
    return Number.isInteger(candles) && candles > 0
            ? i18n.t('sw.candles.trendBeforeFormation', trend, candles)
            : i18n.t('sw.candles.trendBeforePattern', trend);
  }

  function historicalCandlestickCardOutcome(signal) {
    const lifecycleStatus = String(signal.status || signal.statusLabel || '').toUpperCase();
    const entry = optionalFiniteNumber(signal.tradeEntryPrice);
    const stop = optionalFiniteNumber(signal.stopLossPrice);
    const target = optionalFiniteNumber(signal.profitTargetPrice);
    const exit = optionalFiniteNumber(signal.tradeExitPrice ?? signal.evaluationClose);
    const targetReturn = historicalCandlestickDirectionalReturn(signal, target);
    const stopReturn = historicalCandlestickDirectionalReturn(signal, stop);
    const recordedReturn = optionalFiniteNumber(signal.tradeReturnPercent)
            ?? historicalCandlestickDirectionalReturn(signal, exit);
    const configuredTimeStop = optionalFiniteNumber(signal.timeStopCandles);
    const configuredRewardRisk = optionalFiniteNumber(signal.rewardRiskRatio);
    const timeStopCandles = configuredTimeStop ?? 8;
    const rewardRiskRatio = configuredRewardRisk == null
            ? null
            : configuredRewardRisk.toFixed(0);
    const entryLabel = entry == null ? i18n.t('sw.na') : formatProfilePrice(entry);
    const rewardRiskSuffix = rewardRiskRatio == null ? '' : ` - ${i18n.t('sw.rr', rewardRiskRatio)}`;

    if (lifecycleStatus === 'CONFIRMED') {
      return {
        label: i18n.t('sw.outcome.targetReturn'),
        value: targetReturn == null ? i18n.t('signalDetail.targetReached') : formatSignedPercent(targetReturn),
        valueClass: targetReturn == null ? 'positive' : candlestickReturnClass(targetReturn),
        detail: (target == null ? i18n.t('sw.outcome.soldAtTarget', entryLabel) : i18n.t('sw.outcome.soldAt', formatProfilePrice(target), entryLabel)) + rewardRiskSuffix
      };
    }
    if (lifecycleStatus === 'INVALIDATED') {
      const stopPriceLabel = stop == null ? i18n.t('sw.outcome.stopReached') : formatProfilePrice(stop);
      return {
        label: i18n.t('sw.outcome.stopLossReached'),
        value: stopReturn == null ? stopPriceLabel : `${stopPriceLabel} (${formatSignedPercent(stopReturn)})`,
        valueClass: 'negative',
        detail: i18n.t('sw.outcome.closedAtStop', entryLabel)
      };
    }
    if (lifecycleStatus === 'EXPIRED') {
      return {
        label: i18n.t('sw.outcome.timeStopReturn', timeStopCandles),
        value: recordedReturn == null ? i18n.t('sw.unavailableCap') : formatSignedPercent(recordedReturn),
        valueClass: recordedReturn == null ? '' : candlestickReturnClass(recordedReturn),
        detail: exit == null
                ? i18n.t(signal.evaluationPeriodLabel ? 'sw.outcome.closedAtTimeStopOn' : 'sw.outcome.closedAtTimeStop', signal.evaluationPeriodLabel)
                : i18n.t(signal.evaluationPeriodLabel ? 'sw.outcome.closedAtOn' : 'sw.outcome.closedAt', formatProfilePrice(exit), signal.evaluationPeriodLabel)
      };
    }
    if (lifecycleStatus === 'DETECTED') {
      return {
        label: i18n.t('sw.outcome.potentialTargetReturn'),
        value: targetReturn == null ? i18n.t('sw.outcome.targetPending') : formatSignedPercent(targetReturn),
        valueClass: targetReturn == null ? '' : candlestickReturnClass(targetReturn),
        detail: i18n.t('sw.outcome.plan', entryLabel, target == null ? i18n.t('sw.na') : formatProfilePrice(target), stop == null ? i18n.t('sw.na') : formatProfilePrice(stop))
                + `${rewardRiskSuffix} - ${i18n.t('sw.outcome.timeStopCandle', timeStopCandles)}`
      };
    }
    if (lifecycleStatus === 'REJECTED') {
      return {
        label: i18n.t('sw.outcome.rejected'),
        value: i18n.t('sw.outcome.noTrade'),
        valueClass: '',
        detail: i18n.t('sw.outcome.rejectedDetail')
      };
    }
    return {
      label: i18n.t('sw.outcome.potential'),
      value: i18n.t('sw.outcome.notOpened'),
      valueClass: '',
      detail: signal.setupScore == null ? i18n.t('sw.outcome.awaitingConfirmation')
              : i18n.t('sw.outcome.awaitingConfirmationScore', Number(signal.setupScore))
    };
  }

  function historicalCandlestickDirectionalReturn(signal, exitPrice) {
    const entry = optionalFiniteNumber(signal.tradeEntryPrice);
    const exit = optionalFiniteNumber(exitPrice);
    if (entry == null || exit == null || entry === 0) return null;
    const marketReturn = ((exit - entry) / entry) * 100;
    return String(signal.tradeSignal).toUpperCase() === 'SELL' ? -marketReturn : marketReturn;
  }

  function optionalFiniteNumber(value) {
    if (value === null || value === undefined || value === '') return null;
    const numeric = Number(value);
    return Number.isFinite(numeric) ? numeric : null;
  }

  function candlestickReturnClass(value) {
    return Number(value) > 0 ? 'positive' : (Number(value) < 0 ? 'negative' : '');
  }

  function moveHistoricalCandlestickCard(direction) {
    if (activeHistoricalCandlestickSignals.length <= 1) return;
    activeHistoricalCandlestickSignalIndex = (
            activeHistoricalCandlestickSignalIndex + direction + activeHistoricalCandlestickSignals.length
    ) % activeHistoricalCandlestickSignals.length;
    renderActiveHistoricalCandlestickCard();
    positionHistoricalCandlestickCard(historicalCandlestickSignalCoordinate(
            activeHistoricalCandlestickSignals[activeHistoricalCandlestickSignalIndex]));
  }

  function historicalCandlestickSignalCoordinate(signal) {
    const candle = candleStore.bars().find(item => Number(item.timestamp) === Number(signal?.signalTimestamp));
    if (!candle || !chartView.chart || !chartView.priceSeries) return null;
    const x = chartView.chart.timeScale().timeToCoordinate(candle.time);
    const buy = String(signal.tradeSignal).toUpperCase() === 'BUY';
    const y = chartView.priceSeries.priceToCoordinate(buy ? Number(candle.low) : Number(candle.high));
    return Number.isFinite(x) && Number.isFinite(y) ? {x, y} : null;
  }

  function ensureHistoricalCandlestickHighlightSeries() {
    if (!historicalCandlestickTrendSeries) {
      historicalCandlestickTrendSeries = chartView.addPriceOverlayLine({
        color: '#ffbd59',
        lineWidth: 3,
        crosshairMarkerVisible: false,
        lastValueVisible: false,
        priceLineVisible: false
      });
    }
    if (!historicalCandlestickFormationSeries) {
      historicalCandlestickFormationSeries = chartView.addPriceOverlayLine({
        color: '#b7f34a',
        lineWidth: 4,
        crosshairMarkerVisible: false,
        lastValueVisible: false,
        priceLineVisible: false
      });
    }
  }

  function highlightHistoricalCandlestickSignal(signal) {
    if (!chartView.chart || !candleStore.bars().length) return;
    ensureHistoricalCandlestickHighlightSeries();
    const signalIndex = candleStore.bars().findIndex(
            candle => Number(candle.timestamp) === Number(signal.signalTimestamp));
    if (signalIndex < 0) return;
    let trendStartIndex = candleStore.bars().findIndex(
            candle => Number(candle.timestamp) === Number(signal.trendStartTimestamp));
    let patternStartIndex = candleStore.bars().findIndex(
            candle => Number(candle.timestamp) === Number(signal.patternStartTimestamp));
    if (patternStartIndex < 0) {
      patternStartIndex = Math.max(0, signalIndex - Number(signal.formationCandles || 1) + 1);
    }
    if (trendStartIndex < 0) trendStartIndex = Math.max(0, patternStartIndex - 5);
    const trendCandles = candleStore.bars().slice(trendStartIndex, patternStartIndex + 1);
    const formationCandles = candleStore.bars().slice(patternStartIndex, signalIndex + 1);
    historicalCandlestickTrendSeries.setData(trendCandles.map(candle => ({
      time: candle.time,
      value: Number(candle.close)
    })));
    historicalCandlestickFormationSeries.applyOptions({
      color: String(signal.tradeSignal).toUpperCase() === 'BUY' ? '#64e8bd' : '#ff647c'
    });
    historicalCandlestickFormationSeries.setData(formationCandles.map(candle => ({
      time: candle.time,
      value: Number(candle.close)
    })));
    historicalCandlestickTrendSeries.setMarkers(trendCandles.length ? [{
      time: trendCandles[0].time,
      position: String(signal.tradeSignal).toUpperCase() === 'BUY' ? 'belowBar' : 'aboveBar',
      color: '#ffbd59',
      shape: 'circle',
      text: signal.trendLabel || i18n.t('sw.candles.requiredTrend')
    }] : []);
    historicalCandlestickFormationSeries.setMarkers(formationCandles.length ? [{
      time: formationCandles[formationCandles.length - 1].time,
      position: String(signal.tradeSignal).toUpperCase() === 'BUY' ? 'belowBar' : 'aboveBar',
      color: String(signal.tradeSignal).toUpperCase() === 'BUY' ? '#64e8bd' : '#ff647c',
      shape: String(signal.tradeSignal).toUpperCase() === 'BUY' ? 'arrowUp' : 'arrowDown',
      text: signal.patternLabel
    }] : []);
  }

  function positionHistoricalCandlestickCard(point) {
    const stage = document.getElementById('priceChartStage');
    const card = document.getElementById('historicalCandlestickHoverCard');
    const anchor = point && Number.isFinite(point.x) && Number.isFinite(point.y)
            ? point
            : {x: stage.clientWidth / 2, y: stage.clientHeight / 2};
    const gap = 14;
    const maxLeft = Math.max(8, stage.clientWidth - card.offsetWidth - 8);
    const maxTop = Math.max(8, stage.clientHeight - card.offsetHeight - 8);
    const preferredLeft = anchor.x + gap + card.offsetWidth > stage.clientWidth
            ? anchor.x - card.offsetWidth - gap
            : anchor.x + gap;
    const preferredTop = anchor.y + gap + card.offsetHeight > stage.clientHeight
            ? anchor.y - card.offsetHeight - gap
            : anchor.y + gap;
    card.style.left = `${Math.max(8, Math.min(maxLeft, preferredLeft))}px`;
    card.style.top = `${Math.max(8, Math.min(maxTop, preferredTop))}px`;
  }

  function scheduleHistoricalCandlestickCardHide() {
    clearTimeout(historicalCandlestickCardHideTimer);
    historicalCandlestickCardHideTimer = setTimeout(() => {
      if (!historicalCandlestickCardPinned && !historicalCandlestickCardHovered) {
        hideHistoricalCandlestickCard();
      }
    }, 120);
  }

  function hideHistoricalCandlestickCard() {
    clearTimeout(historicalCandlestickCardHideTimer);
    historicalCandlestickCardPinned = false;
    historicalCandlestickCardHovered = false;
    activeHistoricalCandlestickSignals = [];
    activeHistoricalCandlestickSignalIndex = 0;
    const card = document.getElementById('historicalCandlestickHoverCard');
    if (card) card.hidden = true;
    historicalCandlestickTrendSeries?.setData([]);
    historicalCandlestickTrendSeries?.setMarkers([]);
    historicalCandlestickFormationSeries?.setData([]);
    historicalCandlestickFormationSeries?.setMarkers([]);
  }

  function showHistoricalCandlestickIntervalPicker() {
    showHistoricalCandlestickLookbackPicker(selectedHistoricalCandlestickInterval || currentInterval);
  }

  function showHistoricalCandlestickLookbackPicker(interval, initialLookback = null) {
    if (!Object.hasOwn(HISTORICAL_CANDLESTICK_DEFAULT_LOOKBACKS, interval)) return;
    selectedHistoricalCandlestickInterval = interval;

    const resultsDialog = document.getElementById('historicalCandlestickResultsDialog');
    if (resultsDialog.open) resultsDialog.close();
    document.getElementById('historicalScanInterval').value = interval;
    document.getElementById('historicalCandlestickLookbackInterval').textContent = i18n.t(`sw.intervalName.${apiIntervalEnum(interval)}`);
    const input = document.getElementById('historicalCandlestickLookbackInput');
    input.value = String(initialLookback ?? HISTORICAL_CANDLESTICK_DEFAULT_LOOKBACKS[interval]);
    updateHistoricalCandlestickLookbackPreview();
    const lookbackDialog = document.getElementById('historicalCandlestickLookbackDialog');
    if (!lookbackDialog.open) lookbackDialog.showModal();
    input.focus();
    input.select();
  }

  function selectedHistoricalCandlestickLookback() {
    const input = document.getElementById('historicalCandlestickLookbackInput');
    const lookback = Number(input.value);
    return Number.isInteger(lookback)
            && lookback >= HISTORICAL_CANDLESTICK_LOOKBACK_MIN
            && lookback <= HISTORICAL_CANDLESTICK_LOOKBACK_MAX
            ? lookback
            : null;
  }

  function updateHistoricalCandlestickLookbackPreview() {
    const graphical = document.getElementById('historicalScanView').value === 'graphical';
    document.getElementById('historicalCandlestickLookbackInput').disabled = graphical;
    document.getElementById('historicalCandlestickLookbackInput').closest('label').hidden = graphical;
    document.getElementById('historicalScanPreview').hidden = graphical;
    document.getElementById('historicalScanChartNote').hidden = !graphical;
    const input = document.getElementById('historicalCandlestickLookbackInput');
    const error = document.getElementById('historicalCandlestickLookbackError');
    const preview = document.getElementById('historicalCandlestickLookbackDate');
    const lookback = selectedHistoricalCandlestickLookback();
    const valid = lookback !== null;
    input.setCustomValidity(valid ? '' : i18n.t('sw.lookbackInvalid'));
    error.textContent = input.value && !valid ? i18n.t('sw.lookbackInvalid') : '';
    preview.textContent = valid && selectedHistoricalCandlestickInterval
            ? formatHistoricalCandlestickLookbackDate(selectedHistoricalCandlestickInterval, lookback)
            : i18n.t('sw.lookbackPrompt');
  }

  function formatHistoricalCandlestickLookbackDate(interval, lookback) {
    const estimatedDate = new Date();
    estimatedDate.setHours(12, 0, 0, 0);
    if (interval === '1mo') {
      estimatedDate.setDate(1);
      estimatedDate.setMonth(estimatedDate.getMonth() - lookback);
      return i18n.t('sw.around', new Intl.DateTimeFormat(i18n.tag, {
        month: 'long',
        year: 'numeric'
      }).format(estimatedDate));
    }
    if (interval === '1wk') {
      estimatedDate.setDate(estimatedDate.getDate() - lookback * 7);
    } else {
      let sessionsRemaining = lookback;
      while (sessionsRemaining > 0) {
        estimatedDate.setDate(estimatedDate.getDate() - 1);
        const day = estimatedDate.getDay();
        if (day !== 0 && day !== 6) sessionsRemaining--;
      }
    }
    return i18n.t('sw.around', new Intl.DateTimeFormat(i18n.tag, {
      day: 'numeric',
      month: 'short',
      year: 'numeric'
    }).format(estimatedDate));
  }

  async function submitHistoricalCandlestickLookback(event) {
    event.preventDefault();
    updateHistoricalCandlestickLookbackPreview();
    const input = document.getElementById('historicalCandlestickLookbackInput');
    const lookback = selectedHistoricalCandlestickLookback();
    if (!selectedHistoricalCandlestickInterval || (lookback === null && document.getElementById('historicalScanView').value !== 'graphical')) {
      input.reportValidity();
      return;
    }
    if (document.getElementById('historicalScanView').value === 'graphical') {
      document.getElementById('historicalCandlestickLookbackDialog').close();
      await changeInterval(selectedHistoricalCandlestickInterval);
      await enableHistoricalCandlestickOverlay();
      return;
    }
    disableHistoricalCandlestickOverlay();
    await loadHistoricalCandlestickPatterns(selectedHistoricalCandlestickInterval, lookback);
  }

  async function loadHistoricalCandlestickPatterns(interval, lookbackCandles) {
    if (!Object.hasOwn(HISTORICAL_CANDLESTICK_DEFAULT_LOOKBACKS, interval)
            || !Number.isInteger(lookbackCandles)
            || lookbackCandles < HISTORICAL_CANDLESTICK_LOOKBACK_MIN
            || lookbackCandles > HISTORICAL_CANDLESTICK_LOOKBACK_MAX) {
      showHistoricalCandlestickLookbackPicker(
              interval,
              HISTORICAL_CANDLESTICK_DEFAULT_LOOKBACKS[interval]
      );
      return;
    }

    const lookbackDialog = document.getElementById('historicalCandlestickLookbackDialog');
    if (lookbackDialog.open) lookbackDialog.close();
    const resultsDialog = document.getElementById('historicalCandlestickResultsDialog');
    const status = document.getElementById('historicalCandlestickResultsStatus');
    const rows = document.getElementById('historicalCandlestickResultsRows');
    const empty = document.getElementById('historicalCandlestickResultsEmpty');
    rows.replaceChildren();
    empty.hidden = true;
    status.textContent = i18n.t('sw.results.calculating');
    if (!resultsDialog.open) resultsDialog.showModal();

    if (historicalCandlestickRequestController) {
      historicalCandlestickRequestController.abort();
    }
    historicalCandlestickRequestController = new AbortController();
    try {
      const response = await fetch(
              `/api/stocks/${encodedTicker}/candlestick-patterns/history?interval=${encodeURIComponent(interval)}`
              + `&lookbackCandles=${encodeURIComponent(lookbackCandles)}`,
              {
                cache: 'no-store',
                headers: {'Cache-Control': 'no-cache'},
                signal: historicalCandlestickRequestController.signal
              }
      );
      const history = await response.json().catch(() => ({}));
      if (!response.ok) throw new Error(history.error || i18n.t('sw.results.failed'));
      selectedHistoricalCandlestickInterval = interval;
      renderHistoricalCandlestickResults(history);
    } catch (error) {
      if (error.name === 'AbortError') return;
      status.textContent = error.message || i18n.t('sw.results.failed');
      console.warn('Historical candlestick scan failed', error);
    } finally {
      historicalCandlestickRequestController = null;
    }
  }

  function renderHistoricalCandlestickResults(history) {
    const rows = document.getElementById('historicalCandlestickResultsRows');
    const empty = document.getElementById('historicalCandlestickResultsEmpty');
    const signals = Array.isArray(history.signals) ? history.signals : [];
    rows.replaceChildren(...signals.map(signal => createHistoricalCandlestickRow(
            signal,
            Number(history.lookbackCandles)
    )));
    empty.hidden = signals.length > 0;
    document.getElementById('historicalCandlestickResultsTitle').textContent =
            history.interval ? i18n.t(`sw.results.title.${apiIntervalEnum(history.interval)}`) : i18n.t('sw.results.title');
    document.getElementById('historicalCandlestickResultsWindow').textContent =
            `${history.lookbackLabel || i18n.t('sw.results.recent')} · `
            + `${i18n.t('sw.results.timeStop')} · `
            + i18n.t('sw.rr', history.interval === '1wk' || history.interval === '1mo' ? 3 : 2);
    document.getElementById('historicalCandlestickResultsStatus').textContent =
            `${i18n.plural('sw.results.calculated', signals.length, signals.length)} · `
            + i18n.t('sw.results.noResults');
  }

  function createHistoricalCandlestickRow(signal, lookbackCandles) {
    const row = document.createElement('tr');
    row.className = 'historical-candlestick-result-row';
    const detailUrl = historicalCandlestickDetailUrl(signal, lookbackCandles);
    row.tabIndex = 0;
    row.setAttribute('role', 'link');
    row.addEventListener('click', event => {
      if (event.target instanceof Element && event.target.closest('a')) return;
      window.requestStockWatchNavigation(detailUrl);
    });
    row.addEventListener('keydown', event => {
      if (event.key !== 'Enter' && event.key !== ' ') return;
      event.preventDefault();
      window.requestStockWatchNavigation(detailUrl);
    });
    row.append(
            historyCell(i18n.t('sw.col.signalDate'), signal.signalPeriodLabel),
            historicalCandlestickTypeCell(signal),
            historicalCandlestickStatusCell(signal),
            historyCell(i18n.t('sw.col.confidence'), `${signal.setupScore}/100`, signal.setupStrengthLabel),
            historyCell(i18n.t('sw.col.formation'), signal.patternLabel, signal.formationLabel),
            historicalCandlestickImpactCell(signal),
            historicalCandlestickDetailCell(detailUrl)
    );
    return row;
  }

  function historicalCandlestickTypeCell(signal) {
    const cell = document.createElement('td');
    cell.dataset.label = i18n.t('sw.col.type');
    const badge = document.createElement('span');
    badge.className = `historical-candlestick-type ${String(signal.tradeSignal || '').toLowerCase()}`;
    badge.textContent = signal.typeLabel || tradeSignalDisplayLabel(signal.tradeSignal);
    cell.append(badge);
    return cell;
  }

  function historicalCandlestickStatusCell(signal) {
    const cell = document.createElement('td');
    cell.dataset.label = i18n.t('sw.col.status');
    const badge = document.createElement('span');
    badge.className = `historical-candlestick-status ${signal.statusClass || 'pending'}`;
    badge.textContent = signal.statusLabel || i18n.t('sw.awaitingOutcome');
    cell.append(badge);
    return cell;
  }

  function historicalCandlestickImpactCell(signal) {
    const cell = document.createElement('td');
    cell.dataset.label = i18n.t('sw.col.tradeReturn');
    const strong = document.createElement('strong');
    const value = Number(signal.directionalReturnPercent);
    strong.textContent = Number.isFinite(value)
            ? `${value >= 0 ? '+' : ''}${i18n.number(value, 2)}%`
            : i18n.t('sw.pending');
    strong.className = Number.isFinite(value) && value !== 0 ? (value > 0 ? 'positive' : 'negative') : '';
    const detail = document.createElement('span');
    detail.textContent = signal.impactLabel || i18n.t('sw.tradeReturnPending');
    const basis = document.createElement('small');
    basis.textContent = signal.tradeEntryPrice == null
            ? i18n.t('sw.tradeNotOpened')
            : i18n.t('sw.fromEntry', i18n.number(signal.tradeEntryPrice, 4));
    cell.append(strong, detail, basis);
    return cell;
  }

  function historicalCandlestickDetailCell(detailUrl) {
    const cell = document.createElement('td');
    cell.dataset.label = i18n.t('sw.col.details');
    const link = document.createElement('a');
    link.href = detailUrl;
    link.className = 'historical-candlestick-detail-link';
    link.textContent = i18n.t('sw.viewSignal');
    cell.append(link);
    return cell;
  }

  function historicalCandlestickDetailUrl(signal, lookbackCandles, fullHistory = false) {
    const baseUrl = `/stock/${encodedTicker}/candlestick-patterns/`
            + `${encodeURIComponent(signal.interval)}/${encodeURIComponent(signal.signalTimestamp)}/`
            + `${encodeURIComponent(signal.pattern)}`;
    return fullHistory
            ? `${baseUrl}?fullHistory=true`
            : `${baseUrl}?lookbackCandles=${encodeURIComponent(lookbackCandles)}`;
  }

  async function reopenHistoricalCandlestickResultsFromUrl() {
    const url = new URL(window.location.href);
    const requestedView = url.searchParams.get('historicalCandles');
    if (requestedView !== 'true' && requestedView !== 'graphical') return;
    const interval = url.searchParams.get('historicalInterval');
    if (!['1d', '1wk', '1mo'].includes(interval)) return;
    const requestedLookback = Number(url.searchParams.get('lookbackCandles'));
    const lookback = Number.isInteger(requestedLookback)
            && requestedLookback >= HISTORICAL_CANDLESTICK_LOOKBACK_MIN
            && requestedLookback <= HISTORICAL_CANDLESTICK_LOOKBACK_MAX
            ? requestedLookback
            : HISTORICAL_CANDLESTICK_DEFAULT_LOOKBACKS[interval];
    url.searchParams.delete('historicalCandles');
    url.searchParams.delete('historicalInterval');
    url.searchParams.delete('lookbackCandles');
    window.history.replaceState({}, '', `${url.pathname}${url.search}${url.hash}`);
    if (requestedView === 'graphical') {
      if (currentInterval !== interval) await changeInterval(interval);
      await enableHistoricalCandlestickOverlay();
      return;
    }
    await loadHistoricalCandlestickPatterns(interval, lookback);
  }
