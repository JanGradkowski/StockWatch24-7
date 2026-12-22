// Harmonic formations on the stock page's chart: loading, drawing, click targets and the formation card.
// Functions only: the page's state and start-up code are in ../stock-workspace.js, which loads last.

  function harmonicOverlayColors(direction) {
    return {
      line: HARMONIC_FORMATION_COLOR,
      marker: HARMONIC_FORMATION_COLOR
    };
  }

  function updateHarmonicOverlayToggle() {
    const button = document.getElementById('harmonicOverlayToggle');
    const supported = ['1d', '1wk', '1mo'].includes(currentInterval);
    button.disabled = !supported;
    button.classList.toggle('active', supported && harmonicOverlaysEnabled);
    button.setAttribute('aria-pressed', String(supported && harmonicOverlaysEnabled));
    button.textContent = !supported ? i18n.t('sw.toggle.harmonic') : harmonicOverlaysEnabled
            ? i18n.t('sw.toggle.harmonicOn')
            : i18n.t('sw.toggle.harmonicOff');
  }

  async function toggleHarmonicOverlays() {
    if (!['1d', '1wk', '1mo'].includes(currentInterval)) return;
    harmonicOverlaysEnabled = !harmonicOverlaysEnabled;
    updateHarmonicOverlayToggle();
    await refreshHarmonicOverlays(currentInterval);
  }

  async function refreshHarmonicOverlays(interval) {
    const requestId = ++harmonicRequestSequence;
    const status = document.getElementById('harmonicOverlayStatus');
    status.classList.remove('error', 'warning');
    if (!harmonicOverlaysEnabled || !['1d', '1wk', '1mo'].includes(interval)) {
      patternRangeLoader?.cancel('harmonics');
      clearHarmonicOverlays();
      status.textContent = '';
      return;
    }
    status.textContent = i18n.t('sw.harmonic.scanning');
    try {
      const history = await loadPatternRange('harmonics', interval);
      if (requestId !== harmonicRequestSequence || currentInterval !== interval || !harmonicOverlaysEnabled) return;
      clearHarmonicOverlays();
      const formations = Array.isArray(history.formations) ? history.formations : [];
      harmonicFormationGroups(formations).forEach(renderHarmonicFormationGroup);
      rebuildHarmonicHitTargets();
      if (formations.length === 0) {
        status.textContent = i18n.t('sw.harmonic.none');
        return;
      }
      const bullish = formations.filter(formation => formation.direction === 'BULLISH').length;
      const bearish = formations.length - bullish;
      const minimumQuality = Math.min(...formations.map(formation => Number(formation.qualityScore) || 0));
      const maximumQuality = Math.max(...formations.map(formation => Number(formation.qualityScore) || 0));
      status.textContent = i18n.plural('sw.harmonic.shown', formations.length, formations.length, bullish, bearish, minimumQuality, maximumQuality);
    } catch (error) {
      if (error.name === 'AbortError') return;
      if (requestId === harmonicRequestSequence && currentInterval === interval) {
        status.classList.add('error');
        status.textContent = i18n.t('sw.harmonic.unavailable');
      }
      if (error.name !== 'AbortError') console.warn('Harmonic formations overlay failed', error);
    }
  }

  // Formations that finish on the same pivot share one D marker and one hover target; otherwise the
  // targets stack and only the top one (often the standalone AB=CD) can ever be opened.
  function harmonicFormationGroups(formations) {
    const groups = new Map();
    formations.forEach(formation => {
      const points = Array.isArray(formation.points) ? formation.points : [];
      if (points.length !== 4 && points.length !== 5) return;
      const endpoint = points.at(-1);
      const key = `${formation.direction}:${Number(endpoint.timestamp)}:${Number(endpoint.price)}`;
      if (!groups.has(key)) groups.set(key, []);
      groups.get(key).push(formation);
    });
    return [...groups.values()].map(group => group.sort(compareHarmonicFormations));
  }

  // A named five-point formation is the more specific read of a shared D than the four-point AB=CD.
  function compareHarmonicFormations(first, second) {
    return second.points.length - first.points.length
            || (Number(second.qualityScore) || 0) - (Number(first.qualityScore) || 0)
            || String(first.pattern).localeCompare(String(second.pattern));
  }

  function renderHarmonicFormationGroup(group) {
    // Near-duplicates of one pattern (a pivot a candle apart) stay drawn but are listed once.
    const listed = group.filter((formation, index) =>
            group.findIndex(other => other.pattern === formation.pattern) === index);
    const overlays = group.map(formation =>
            renderHarmonicFormation(formation, formation === group[0] ? harmonicEndpointText(listed) : ''));
    const cardOverlays = overlays.filter(overlay => listed.includes(overlay.formation));
    overlays.forEach(overlay => { overlay.group = cardOverlays; });
  }

  function harmonicEndpointText(formations) {
    const [first] = formations;
    const label = first.points.at(-1).label;
    if (formations.length === 1) return `${label} · ${harmonicDisplayName(first)} · Q${first.qualityScore}`;
    const names = formations.map(formation =>
            `${harmonicPatternName(formation.pattern)} Q${formation.qualityScore}`).join(' + ');
    return `${label} · ${i18n.t(first.direction === 'BEARISH' ? 'sw.harmonic.bearish' : 'sw.harmonic.bullish', names)}`;
  }

  function renderHarmonicFormation(formation, endpointText) {
    const points = formation.points;
    const colors = harmonicOverlayColors(formation.direction);
    const series = chartView.addPriceOverlayLine({
      color: colors.line,
      lineWidth: 2,
      lineStyle: 2,
      crosshairMarkerVisible: false,
      lastValueVisible: false,
      priceLineVisible: false
    });
    series.setData(points.map(point => ({
      time: timestampToChartDate(Number(point.timestamp)),
      value: Number(point.price)
    })));
    series.setMarkers(points.map((point, index) => ({
      time: timestampToChartDate(Number(point.timestamp)),
      position: point.pivotType === 'HIGH' ? 'aboveBar' : 'belowBar',
      color: colors.marker,
      shape: index === points.length - 1 ? (formation.direction === 'BEARISH' ? 'arrowDown' : 'arrowUp') : 'circle',
      text: index === points.length - 1 ? endpointText : point.label
    })));
    harmonicFormationSeries.push(series);
    const overlay = { series, formation, group: [] };
    harmonicFormationOverlays.push(overlay);
    return overlay;
  }

  function clearHarmonicOverlays() {
    if (!chartView.chart) return;
    hideHarmonicFormationCard();
    harmonicFormationSeries.forEach(series => chartView.chart.removeSeries(series));
    harmonicFormationSeries = [];
    harmonicFormationOverlays = [];
    document.getElementById('harmonicFormationHitTargets')?.replaceChildren();
  }

  function rebuildHarmonicHitTargets() {
    const layer = document.getElementById('harmonicFormationHitTargets');
    if (!layer) return;
    layer.replaceChildren();
    harmonicFormationOverlays.forEach(overlay => {
      const endpoint = overlay.formation.points?.at(-1);
      if (!endpoint || overlay.group[0] !== overlay) return;
      const button = document.createElement('button');
      button.type = 'button';
      button.className = `elliott-wave-hit-target harmonic-formation-hit-target ${overlay.formation.direction === 'BEARISH' ? 'sell' : 'buy'}`;
      button.style.borderColor = HARMONIC_FORMATION_COLOR;
      button.style.color = HARMONIC_FORMATION_COLOR;
      button.setAttribute('aria-label', overlay.group.length > 1
              ? i18n.t('sw.harmonic.groupPointAria', endpoint.label,
                      overlay.group.map(item => harmonicDisplayName(item.formation)).join(', '))
              : i18n.t('sw.harmonic.pointAria', endpoint.label, harmonicDisplayName(overlay.formation)));
      button.title = i18n.t('sw.harmonic.openSummary');
      button._harmonicOverlay = overlay;
      button.addEventListener('mouseenter', () => showHarmonicFormationCard(overlay, false));
      button.addEventListener('mouseleave', scheduleHarmonicFormationCardHide);
      button.addEventListener('click', event => {
        event.stopPropagation();
        showHarmonicFormationCard(overlay, true);
      });
      layer.appendChild(button);
    });
    scheduleHarmonicHitTargetPositioning();
  }

  function scheduleHarmonicHitTargetPositioning() {
    if (harmonicHitTargetFrame !== null) return;
    harmonicHitTargetFrame = requestAnimationFrame(() => {
      harmonicHitTargetFrame = null;
      const buttons = document.querySelectorAll('.harmonic-formation-hit-target');
      if (!buttons.length || !chartView.chart) return;
      const {width: stageWidth, height: paneHeight} = hitTargetArea();
      buttons.forEach(button => {
        const overlay = button._harmonicOverlay;
        const endpoint = overlay?.formation?.points?.at(-1);
        const x = endpoint ? chartView.chart.timeScale().timeToCoordinate(timestampToChartDate(endpoint.timestamp)) : null;
        const y = endpoint ? overlay.series.priceToCoordinate(Number(endpoint.price)) : null;
        const visible = Number.isFinite(x) && Number.isFinite(y)
                && x >= 0 && x <= stageWidth && y >= 0 && y <= paneHeight;
        placeHitTarget(button, visible, x, y);
      });
    });
  }

  /**
   * Where hit targets over the price pane may show: its plot width and height, as the chart last drew them. Read from
   * the chart, not the page: these run on every frame of a pan, after the legends changed, and reading the page's
   * layout then made the browser lay the page out once more.
   */
  function hitTargetArea() {
    const width = chartView.chart.timeScale().width();
    return {
      width: Number.isFinite(width) && width > 0 ? width : document.getElementById('priceChartStage').clientWidth,
      height: chartView.pricePaneHeight()
    };
  }

  /** Shows or hides a hit target and moves it, touching only what changed. */
  function placeHitTarget(button, visible, x, y) {
    if (button.hidden === visible) button.hidden = !visible;
    if (!visible) return;
    const left = `${x}px`;
    const top = `${y}px`;
    if (button.style.left !== left) button.style.left = left;
    if (button.style.top !== top) button.style.top = top;
  }

  function showHarmonicFormationCard(overlay, pinned) {
    if (!overlay) return;
    hideElliottWaveCard();
    hideHistoricalCandlestickCard();
    clearTimeout(harmonicCardHideTimer);
    harmonicCardPinned = pinned;
    activeHarmonicOverlays = overlay.group?.length ? overlay.group : [overlay];
    activeHarmonicOverlayIndex = Math.max(0, activeHarmonicOverlays.indexOf(overlay));
    renderActiveHarmonicFormationCard();
    const card = document.getElementById('harmonicFormationHoverCard');
    card.hidden = false;
    positionHarmonicFormationCard(overlay);
  }

  function moveHarmonicFormationCard(direction) {
    if (activeHarmonicOverlays.length <= 1) return;
    activeHarmonicOverlayIndex = (activeHarmonicOverlayIndex + direction + activeHarmonicOverlays.length)
            % activeHarmonicOverlays.length;
    renderActiveHarmonicFormationCard();
    positionHarmonicFormationCard(activeHarmonicOverlays[activeHarmonicOverlayIndex]);
  }

  function renderActiveHarmonicFormationCard() {
    const candles = candleStore.bars();
    const overlay = activeHarmonicOverlays[activeHarmonicOverlayIndex];
    if (!overlay) return;
    harmonicFormationOverlays.forEach(item => item.series.applyOptions({
      lineWidth: item === overlay ? 4 : 2
    }));
    const formation = overlay.formation;
    const endpoint = formation.points.at(-1);
    document.getElementById('harmonicFormationCardTitle').textContent = harmonicDisplayName(formation);
    document.getElementById('harmonicFormationCardStage').textContent =
            i18n.t('sw.harmonic.cardStage', tradeSignalDisplayLabel(formation.tradeSignal), formatHistoricalElliottPeriod(formation.confirmationTimestamp), formation.qualityScore);
    const confirmationIndex = candles.findIndex(
            candle => Number(candle.timestamp) === Number(formation.confirmationTimestamp));
    const signalClose = confirmationIndex < 0 ? NaN : Number(candles[confirmationIndex].close);
    const forward = confirmationIndex < 0 ? [] : candles.slice(confirmationIndex + 1, confirmationIndex + 11);
    const available = Number.isFinite(signalClose) && signalClose > 0 && forward.length >= 10;
    const outcome = document.getElementById('harmonicFormationCardOutcome');
    const message = document.getElementById('harmonicFormationCardMessage');
    if (available) {
      const returns = forward.map(candle => {
        const raw = (Number(candle.close) - signalClose) / signalClose * 100;
        return formation.tradeSignal === 'SELL' ? -raw : raw;
      });
      outcome.hidden = false;
      message.hidden = true;
      document.getElementById('harmonicFormationCardOutcomeLabel').textContent =
              i18n.t(formation.tradeSignal === 'SELL' ? 'sw.lossAvoided' : 'sw.bestReturn');
      const best = Math.max(...returns);
      const value = document.getElementById('harmonicFormationCardOutcomeValue');
      value.textContent = formatSignedPercent(best);
      value.classList.toggle('positive', best >= 0);
      value.classList.toggle('negative', best < 0);
      document.getElementById('harmonicFormationCardWindowEnd').textContent =
              i18n.t('sw.atCandle10', formatSignedPercent(returns[9]));
    } else {
      outcome.hidden = true;
      message.hidden = false;
      const count = confirmationIndex < 0 ? 0 : candles.length - confirmationIndex - 1;
      message.textContent = confirmationIndex < 0
              ? i18n.t('sw.confirmationOutside')
              : i18n.plural('sw.waitingCandles', Math.max(0, 10 - count), Math.max(0, 10 - count));
    }
    document.getElementById('harmonicFormationCardNote').textContent =
            i18n.t('sw.harmonic.cardNote', endpoint.label, i18n.number(endpoint.price, 4));
    document.getElementById('harmonicFormationCardLink').href =
            `/stock/${encodedTicker}/harmonic-formations/${encodeURIComponent(currentInterval)}/${encodeURIComponent(formation.pattern)}/${encodeURIComponent(endpoint.timestamp)}`;
    document.getElementById('harmonicFormationCardNavigation').hidden = activeHarmonicOverlays.length <= 1;
    document.getElementById('harmonicFormationCardPosition').textContent =
            i18n.t('sw.harmonic.groupPosition', activeHarmonicOverlayIndex + 1, activeHarmonicOverlays.length);
  }

  function harmonicPatternName(pattern) {
    const key = `harmonicPattern.${String(pattern || '').toUpperCase()}`;
    if (i18n.has(key)) return i18n.t(key);
    return String(pattern || '').toLowerCase().replaceAll('_', ' ').replace(/\b\w/g, letter => letter.toUpperCase());
  }

  function harmonicDisplayName(formation) {
    return i18n.t(formation.direction === 'BEARISH' ? 'sw.harmonic.bearish' : 'sw.harmonic.bullish', harmonicPatternName(formation.pattern));
  }

  function positionHarmonicFormationCard(overlay) {
    const stage = document.getElementById('priceChartStage');
    const card = document.getElementById('harmonicFormationHoverCard');
    const endpoint = overlay.formation.points.at(-1);
    const anchor = {
      x: chartView.chart.timeScale().timeToCoordinate(timestampToChartDate(endpoint.timestamp)),
      y: overlay.series.priceToCoordinate(Number(endpoint.price))
    };
    const gap = 14;
    const x = Number.isFinite(anchor.x) ? anchor.x : stage.clientWidth / 2;
    const y = Number.isFinite(anchor.y) ? anchor.y : stage.clientHeight / 2;
    const left = x + gap + card.offsetWidth > stage.clientWidth ? x - card.offsetWidth - gap : x + gap;
    const top = y + gap + card.offsetHeight > stage.clientHeight ? y - card.offsetHeight - gap : y + gap;
    card.style.left = `${Math.max(8, Math.min(stage.clientWidth - card.offsetWidth - 8, left))}px`;
    card.style.top = `${Math.max(8, Math.min(stage.clientHeight - card.offsetHeight - 8, top))}px`;
  }

  function scheduleHarmonicFormationCardHide() {
    clearTimeout(harmonicCardHideTimer);
    harmonicCardHideTimer = setTimeout(() => {
      if (!harmonicCardPinned && !harmonicCardHovered) hideHarmonicFormationCard();
    }, 120);
  }

  function hideHarmonicFormationCard() {
    clearTimeout(harmonicCardHideTimer);
    harmonicCardPinned = false;
    harmonicCardHovered = false;
    activeHarmonicOverlays = [];
    harmonicFormationOverlays.forEach(item => item.series.applyOptions({ lineWidth: 2 }));
    const card = document.getElementById('harmonicFormationHoverCard');
    if (card) card.hidden = true;
  }
