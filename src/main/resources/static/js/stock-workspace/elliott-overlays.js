// Elliott waves on the stock page's chart: loading, drawing, click targets and the wave card.
// Functions only: the page's state and start-up code are in ../stock-workspace.js, which loads last.

  async function refreshHistoricalElliottOverlays(interval) {
    const requestId = ++elliottRequestSequence;
    const status = document.getElementById('elliottOverlayStatus');
    status.classList.remove('error', 'warning');
    const nativeEnabled = elliottOverlaysEnabled && ['1d', '1wk', '1mo'].includes(interval);
    const subwavesEnabled = elliottSubwavesEnabled && ['1d', '1wk'].includes(interval);
    if (!nativeEnabled && !subwavesEnabled) {
      patternRangeLoader?.cancel('waves');
      patternRangeLoader?.cancel('candidates');
      clearElliottOverlays();
      status.textContent = '';
      return;
    }
    if (!subwavesEnabled) clearElliottSubwaveOverlays();
    if (!nativeEnabled) {
      patternRangeLoader?.cancel('waves');
      patternRangeLoader?.cancel('candidates');
      clearIndependentElliottOverlays();
    }

    status.textContent = nativeEnabled && subwavesEnabled
            ? i18n.t('sw.elliott.analysingBoth')
            : i18n.t(nativeEnabled ? 'sw.elliott.analysingNative' : 'sw.elliott.buildingSubwaves');
    try {
      const cardInterval = interval === '1d' ? 'DAILY' : (interval === '1wk' ? 'WEEKLY' : 'MONTHLY');
      const hierarchyPromise = subwavesEnabled
              ? elliottHierarchyOverlay?.showInterval(interval) || Promise.resolve(0)
              : Promise.resolve(0);
      const [history, cardResponse, subwaveCount, candidateHistory] = await Promise.all([
        nativeEnabled
                ? loadPatternRange('waves', interval)
                : Promise.resolve({structures: []}),
        nativeEnabled
                ? fetch(`/api/alerts/${encodedTicker}/elliott-cards?interval=${encodeURIComponent(cardInterval)}`)
                        .catch(() => null)
                : Promise.resolve(null),
        hierarchyPromise,
        nativeEnabled
                ? loadPatternRange('candidates', interval)
                : Promise.resolve({candidates: []})
      ]);
      const cards = cardResponse?.ok ? await cardResponse.json() : [];
      const candidates = candidateHistory.candidates || [];
      if (requestId !== elliottRequestSequence || currentInterval !== interval) return;
      clearIndependentElliottOverlays();

      elliottSignalCards = new Map((Array.isArray(cards) ? cards : []).map(card => [
        elliottSignalCardKey(card.cycleKey, card.stage),
        card
      ]));

      const uniqueStructures = Array.from(new Map((history.structures || []).map(structure => [
        structure.structureId || elliottStructureFallbackId(structure),
        structure
      ])).values());
      // On a narrow chart only the newest structure labels its pivots; older ones keep their dots and lines, whose
      // labels piled up at the left edge.
      quietElliottStructures = new Set();
      if (document.getElementById('priceChartContainer').clientWidth < 900 && uniqueStructures.length > 1) {
        const end = structure => Math.max(...structure.points.map(point => Number(point.timestamp) || 0));
        const newest = uniqueStructures.reduce((latest, structure) => (end(structure) > end(latest) ? structure : latest));
        uniqueStructures.forEach(structure => { if (structure !== newest) quietElliottStructures.add(structure); });
      }
      uniqueStructures.forEach(structure => renderHistoricalElliottStructure(structure));
      const standalone = (Array.isArray(candidates) ? candidates : []).filter(candidate =>
              candidate.structureLabel !== 'Motive 1-2-3-4-5' && candidate.points?.length >= 4);
      const bestCandidate = bestOnScreenElliottCandidate(standalone);
      if (bestCandidate) renderStandaloneElliottCandidate(bestCandidate);
      const candidateNotice = bestCandidate
              ? ` ${i18n.t('sw.elliott.bestCandidate', structureName(bestCandidate.structureLabel), bestCandidate.qualityScore)}` : '';
      setElliottConfirmationMarkers(uniqueStructures);
      rebuildElliottHitTargets();

      if (uniqueStructures.length === 0) {
        if (bestCandidate) { status.textContent = candidateNotice.trim(); return; }
        if (Number(subwaveCount) > 0) {
          status.textContent = `${i18n.plural(`sw.elliott.subwavesShown.${interval === '1d' ? 'DAILY' : 'WEEKLY'}`, Number(subwaveCount), subwaveCount)}${nativeEnabled ? i18n.t('sw.elliott.noIndependentSuffix') : ''}.`;
          return;
        }
        if (!nativeEnabled) {
          status.textContent = i18n.t('sw.elliott.noSubwaves');
          return;
        }
        status.textContent = i18n.t('sw.elliott.noStructure');
        return;
      }

      const warnedStructureCount = uniqueStructures
              .filter(structure => elliottQualityWarnings(structure).length > 0).length;
      const qualityScores = uniqueStructures
              .map(structure => Number(structure.qualityScore))
              .filter(Number.isFinite);
      const qualityMin = qualityScores.length ? Math.min(...qualityScores) : null;
      const qualityMax = qualityScores.length ? Math.max(...qualityScores) : null;
      const qualityNotice = qualityMin === null
              ? ''
              : (qualityMin === qualityMax
                      ? ` ${i18n.t('sw.elliott.quality', qualityMin)}`
                      : ` ${i18n.t('sw.elliott.qualityRange', qualityMin, qualityMax)}`);
      const warningNotice = warnedStructureCount > 0
              ? ` ${i18n.plural('sw.elliott.warnings', warnedStructureCount, warnedStructureCount)}`
              : '';
      if (warnedStructureCount > 0) status.classList.add('warning');
      const subwaveNotice = subwavesEnabled && Number(subwaveCount) > 0
              ? ` ${i18n.plural(`sw.elliott.subwavesPlus.${interval === '1d' ? 'DAILY' : 'WEEKLY'}`, Number(subwaveCount), subwaveCount)}`
              : '';
      // Lead with the short summary; the status chip shows the rest when expanded.
      status.textContent = `${i18n.plural('sw.elliott.structuresOnChart', uniqueStructures.length, uniqueStructures.length, candleStore.bars().length)}${subwaveNotice}${qualityNotice}${warningNotice}`;
      status.textContent += candidateNotice;
    } catch (error) {
      if (error.name === 'AbortError') return;
      if (requestId === elliottRequestSequence && currentInterval === interval) {
        status.classList.add('error');
        status.textContent = i18n.t('sw.elliott.unavailable');
      }
      console.warn('Elliott Wave overlay failed', error);
    }
  }

  function normaliseCandlePage(payload) {
    if (Array.isArray(payload)) {
      return {
        candles: payload,
        nextCursor: payload.length ? payload[0].timestamp : null,
        hasMore: payload.length > 0,
        source: 'CACHE',
        failureMessage: null
      };
    }
    return {
      candles: Array.isArray(payload?.candles) ? payload.candles : [],
      nextCursor: payload?.nextCursor ?? null,
      hasMore: Boolean(payload?.hasMore),
      source: payload?.source || 'CACHE',
      failureMessage: payload?.failureMessage || null
    };
  }

  function elliottStructureFallbackId(structure) {
    const points = structure.points || [];
    const first = points[0] || {};
    const last = points[points.length - 1] || {};
    return `${structure.direction || ''}:${first.timestamp || ''}:${last.label || ''}:${last.timestamp || ''}`;
  }

  function clearElliottOverlays() {
    clearElliottSubwaveOverlays();
    clearIndependentElliottOverlays();
  }

  function clearElliottSubwaveOverlays() {
    elliottHierarchyOverlay?.clear();
  }

  function clearIndependentElliottOverlays() {
    hideElliottWaveCard();
    elliottSignalCards = new Map();
    clearHistoricalElliottSeries();
    if (elliottConfirmationSeries) {
      elliottConfirmationSeries.setData([]);
      elliottConfirmationSeries.setMarkers([]);
    }
  }

  function updateElliottOverlayToggle() {
    const button = document.getElementById('elliottOverlayToggle');
    const supported = ['1d', '1wk', '1mo'].includes(currentInterval);
    button.disabled = !supported;
    button.classList.toggle('active', supported && elliottOverlaysEnabled);
    button.setAttribute('aria-pressed', String(supported && elliottOverlaysEnabled));
    button.textContent = supported
            ? i18n.t(elliottOverlaysEnabled ? 'sw.toggle.elliottOn' : 'sw.toggle.elliottOff')
            : i18n.t('sw.toggle.elliott');
    updateElliottSubwaveToggle();
  }

  function updateElliottSubwaveToggle() {
    const button = document.getElementById('elliottSubwaveToggle');
    const supported = ['1d', '1wk'].includes(currentInterval);
    button.disabled = !supported;
    button.classList.toggle('active', supported && elliottSubwavesEnabled);
    button.setAttribute('aria-pressed', String(supported && elliottSubwavesEnabled));
    button.textContent = supported
            ? i18n.t(elliottSubwavesEnabled ? 'sw.toggle.subwavesOn' : 'sw.toggle.subwavesOff')
            : i18n.t('sw.toggle.subwaves');
  }

  async function toggleElliottOverlays() {
    if (!['1d', '1wk', '1mo'].includes(currentInterval)) return;
    elliottOverlaysEnabled = !elliottOverlaysEnabled;
    updateElliottOverlayToggle();
    await refreshHistoricalElliottOverlays(currentInterval);
  }

  async function toggleElliottSubwaves() {
    if (!['1d', '1wk'].includes(currentInterval)) return;
    elliottSubwavesEnabled = !elliottSubwavesEnabled;
    updateElliottSubwaveToggle();
    await refreshHistoricalElliottOverlays(currentInterval);
  }

  // Only the endpoint has to be on screen: it carries the signal and its click target.
  function bestOnScreenElliottCandidate(candidates) {
    const onScreen = visiblePatternRange(0);
    if (!onScreen) return null;
    return candidates
            .filter(candidate => {
              const endpoint = Number(candidate.points[candidate.points.length - 1]?.timestamp);
              return endpoint >= onScreen.from && endpoint <= onScreen.to;
            })
            .reduce((best, candidate) => !best
                    || Number(candidate.qualityScore) > Number(best.qualityScore)
                    || Number(candidate.qualityScore) === Number(best.qualityScore)
                    && Number(candidate.confirmationTimestamp) > Number(best.confirmationTimestamp)
                    ? candidate : best, null);
  }

  function renderStandaloneElliottCandidate(candidate) {
    const groupId = `candidate:${candidate.candidateKey || elliottStructureFallbackId(candidate)}`;
    const structure = { ...candidate, candidate: true };
    const points = candidate.points;
    const series = chartView.addPriceOverlayLine({
      color: ELLIOTT_CANDIDATE_COLOR, lineWidth: 1, lineStyle: 2,
      crosshairMarkerVisible: false, lastValueVisible: false, priceLineVisible: false
    });
    series.setData(points.map(point => ({ time: timestampToChartDate(point.timestamp), value: point.price })));
    series.setMarkers(points
            .filter(point => point.label)
            .map(point => ({
              time: timestampToChartDate(point.timestamp),
              position: point.pivotType === 'HIGH' ? 'aboveBar' : 'belowBar',
              color: ELLIOTT_CANDIDATE_COLOR,
              shape: 'circle',
              text: point.label
            })));
    historicalElliottSeries.push(series);
    historicalElliottGroups.set(groupId, { structure, segments: [{
      structure,
      groupId,
      stage: 'CANDIDATE',
      points,
      color: ELLIOTT_CANDIDATE_COLOR,
      series,
      lineWidth: 1,
      activeLineWidth: 3
    }] });
  }

  // Hoisted (var): the structures whose pivots are drawn without text on a narrow chart.
  var quietElliottStructures = new Set();

  function renderHistoricalElliottStructure(structure) {
    const groupId = structure.structureId || elliottStructureFallbackId(structure);
    historicalElliottGroups.set(groupId, { structure, segments: [] });
    const motivePoints = structure.points.slice(0, 6);
    renderHistoricalElliottSegment(
            structure,
            motivePoints,
            ELLIOTT_MOTIVE_COLOR,
            point => !isCorrectiveElliottPoint(point),
            'WAVE_V_END',
            groupId
    );
    if (structure.points.length > 6) {
      renderHistoricalElliottSegment(
              structure,
              structure.points.slice(5),
              ELLIOTT_CORRECTIVE_COLOR,
              isCorrectiveElliottPoint,
              'CORRECTION_END',
              groupId
      );
    }
  }

  function renderHistoricalElliottSegment(structure, points, color, includeMarker, stage, groupId) {
    if (points.length < 2) return;
    const series = chartView.addPriceOverlayLine({
      color,
      lineWidth: 2,
      crosshairMarkerVisible: false,
      lastValueVisible: false,
      priceLineVisible: false
    });
    series.setData(points.map(point => ({
      time: timestampToChartDate(point.timestamp),
      value: point.price
    })));
    series.setMarkers(points
            // An older structure on a narrow chart draws its line only: its rings piled up at the left edge.
            .filter(point => point.label && includeMarker(point) && !quietElliottStructures.has(structure))
            .map(point => ({
              time: timestampToChartDate(point.timestamp),
              position: point.pivotType === 'HIGH' ? 'aboveBar' : 'belowBar',
              color: elliottPointWarningLabel(structure, point) ? '#ffbd59' : color,
              shape: 'circle',
              text: quietElliottStructures.has(structure) ? '' : elliottPointMarkerText(structure, point)
            })));
    historicalElliottSeries.push(series);
    historicalElliottGroups.get(groupId)?.segments.push({
      structure,
      groupId,
      stage,
      points,
      color,
      series,
      lineWidth: 2,
      activeLineWidth: 4
    });
  }

  function isCorrectiveElliottPoint(point) {
    return ['A', 'B', 'C'].includes(String(point.label || '').toUpperCase());
  }

  function formatWaveTwoRetracement(retracement) {
    const percentage = Number(retracement) * 100;
    return Number.isFinite(percentage) ? `${i18n.number(percentage, 1)}%` : '';
  }

  function elliottQualityWarnings(structure) {
    if (Array.isArray(structure.qualityWarnings) && structure.qualityWarnings.length > 0) {
      return structure.qualityWarnings;
    }
    return structure.deepWaveTwo
            ? [i18n.t('sw.elliott.deepWaveTwo', formatWaveTwoRetracement(structure.waveTwoRetracement))]
            : [];
  }

  function elliottPointWarningLabel(structure, point) {
    const label = point.label.toUpperCase();
    if (label === 'II' && (structure.waveTwoRetracement < 0.236 || structure.waveTwoRetracement > 0.786)) {
      return i18n.t(structure.waveTwoRetracement > 0.786 ? 'signalDetail.wave.deep' : 'signalDetail.wave.shallow');
    }
    if (label === 'IV' && (structure.waveFourRetracement < 0.146 || structure.waveFourRetracement > 0.618)) {
      return i18n.t(structure.waveFourRetracement > 0.618 ? 'signalDetail.wave.deep' : 'signalDetail.wave.shallow');
    }
    if (label === 'V' && structure.impulseVariant === 'TRUNCATED_FIFTH') return i18n.t('signalDetail.wave.truncated');
    if (label === 'C' && structure.correctionVariant === 'EXPANDED_FLAT') return i18n.t('signalDetail.wave.expandedFlat');
    if (label === 'C' && structure.correctionVariant === 'RUNNING_FLAT') return i18n.t('signalDetail.wave.runningFlat');
    return '';
  }

  function elliottPointMarkerText(structure, point) {
    const warningLabel = elliottPointWarningLabel(structure, point);
    return warningLabel ? `${point.label} · ${warningLabel}` : point.label;
  }

  function setElliottConfirmationMarkers(structures) {
    const confirmationsByTime = new Map();
    structures
            .filter(structure => structure.confirmationTimestamp)
            .forEach(structure => {
              const time = timestampToChartDate(structure.confirmationTimestamp);
              const candle = candleStore.bars().find(item => item.time === time);
              if (!candle) return;
              const buyConfirmation = structure.correctionComplete
                      ? structure.direction === 'BULLISH'
                      : structure.direction === 'BEARISH';
              const endpointLabel = structure.correctionComplete
                      ? (currentInterval === '1wk' ? 'c' : 'C')
                      : (currentInterval === '1wk' ? 'v' : 'V');
              confirmationsByTime.set(time, {
                time,
                value: candle.close,
                marker: {
                  time,
                  position: buyConfirmation ? 'belowBar' : 'aboveBar',
                  color: structure.correctionComplete
                          ? ELLIOTT_CORRECTIVE_COLOR
                          : ELLIOTT_MOTIVE_COLOR,
                  shape: buyConfirmation ? 'arrowUp' : 'arrowDown',
                  text: document.getElementById('priceChartContainer').clientWidth < 900 ? '' : i18n.t('signalDetail.endpointConfirmed', endpointLabel)
                }
              });
            });
    const confirmations = Array.from(confirmationsByTime.values())
            .sort((left, right) => left.time.localeCompare(right.time));
    elliottConfirmationSeries.setData(confirmations.map(item => ({ time: item.time, value: item.value })));
    elliottConfirmationSeries.setMarkers(confirmations.map(item => item.marker));
  }

  function elliottSignalCardKey(cycleKey, stage) {
    return `${cycleKey || ''}:${stage || ''}`;
  }

  function trackedElliottCard(segment) {
    return elliottSignalCards.get(elliottSignalCardKey(
            segment.structure.cycleKey,
            segment.stage
    )) || null;
  }

  function rebuildElliottHitTargets() {
    const targetLayer = document.getElementById('elliottWaveHitTargets');
    if (!targetLayer) return;
    targetLayer.replaceChildren();
    historicalElliottGroups.forEach(group => group.segments.forEach(segment => {
      const candidate = Boolean(segment.structure.candidate);
      const card = candidate ? null : trackedElliottCard(segment);
      elliottInteractivePoints(segment).forEach(point => {
        const button = document.createElement('button');
        const pointLabel = String(point.label || i18n.t('sw.origin')).toUpperCase();
        button.type = 'button';
        button.className = candidate ? 'elliott-wave-hit-target candidate' : 'elliott-wave-hit-target';
        button.setAttribute('aria-label', candidate
                ? i18n.t('sw.elliott.candidatePointAria', pointLabel, structureName(segment.structure.structureLabel))
                : i18n.t('sw.elliott.pointAria', pointLabel, i18n.has(`sw.direction.${segment.structure.direction}`) ? i18n.t(`sw.direction.${segment.structure.direction}`) : (segment.structure.direction || ''),
                        elliottStageLabel(segment.stage), card?.status ? formatElliottStatus(card.status) : i18n.t('sw.elliott.historicalSignal')));
        button.title = candidate ? i18n.t('sw.elliott.openCandidateSummary') : i18n.t('sw.elliott.openStageDetails', elliottStageLabel(segment.stage));
        button._elliottSegment = segment;
        button._elliottPoint = point;
        button.addEventListener('click', event => {
          event.stopPropagation();
          showElliottWaveCard(segment, elliottPointCoordinate(segment, point), true);
        });
        targetLayer.appendChild(button);
      });
    }));
    scheduleElliottHitTargetPositioning();
  }

  function elliottInteractivePoints(segment) {
    if (segment.stage !== 'CORRECTION_END') return segment.points;
    return segment.points.filter(point => isCorrectiveElliottPoint(point));
  }

  function scheduleElliottHitTargetPositioning() {
    if (elliottHitTargetFrame !== null) return;
    elliottHitTargetFrame = requestAnimationFrame(() => {
      elliottHitTargetFrame = null;
      positionElliottHitTargets();
    });
  }

  function positionElliottHitTargets() {
    const buttons = document.querySelectorAll('.elliott-wave-hit-target');
    if (!buttons.length || !chartView.chart) return;
    const {width: stageWidth, height: paneHeight} = hitTargetArea();
    buttons.forEach(button => {
      const segment = button._elliottSegment;
      const point = button._elliottPoint;
      const x = point
              ? chartView.chart.timeScale().timeToCoordinate(timestampToChartDate(point.timestamp))
              : null;
      const y = point ? segment.series.priceToCoordinate(Number(point.price)) : null;
      const visible = Number.isFinite(x) && Number.isFinite(y)
              && x >= 0 && x <= stageWidth && y >= 0 && y <= paneHeight;
      placeHitTarget(button, visible, x, y);
    });
  }

  function handleElliottWaveChartClick(param) {
    if (anchoredVolumeProfileEnabled || !param?.point || !elliottOverlaysEnabled) return;
    const leg = nearestElliottLeg(param.point);
    if (leg) {
      showElliottWaveCard(leg.segment, param.point, true);
    } else {
      hideElliottWaveCard();
    }
  }

  function nearestElliottLeg(point) {
    let nearest = null;
    let nearestDistance = 18;
    historicalElliottGroups.forEach(group => group.segments.forEach(segment => {
      for (let index = 1; index < segment.points.length; index++) {
        const startPoint = segment.points[index - 1];
        const endPoint = segment.points[index];
        const start = elliottPointCoordinate(segment, startPoint);
        const end = elliottPointCoordinate(segment, endPoint);
        if (!start || !end || !endPoint.label) continue;
        const distance = pointToLineSegmentDistance(point, start, end);
        if (distance < nearestDistance) {
          nearestDistance = distance;
          nearest = { segment, start: startPoint, end: endPoint, label: endPoint.label };
        }
      }
    }));
    return nearest;
  }

  function nearestElliottSegment(point) {
    let nearest = null;
    let nearestDistance = 18;
    historicalElliottGroups.forEach(group => group.segments.forEach(segment => {
      for (let index = 1; index < segment.points.length; index++) {
        const start = elliottPointCoordinate(segment, segment.points[index - 1]);
        const end = elliottPointCoordinate(segment, segment.points[index]);
        if (!start || !end) continue;
        const distance = pointToLineSegmentDistance(point, start, end);
        if (distance < nearestDistance) {
          nearestDistance = distance;
          nearest = segment;
        }
      }
    }));
    return nearest;
  }

  function elliottPointCoordinate(segment, point) {
    const x = chartView.chart.timeScale().timeToCoordinate(timestampToChartDate(point.timestamp));
    const y = segment.series.priceToCoordinate(Number(point.price));
    return Number.isFinite(x) && Number.isFinite(y) ? { x, y } : null;
  }

  function pointToLineSegmentDistance(point, start, end) {
    const dx = end.x - start.x;
    const dy = end.y - start.y;
    if (dx === 0 && dy === 0) return Math.hypot(point.x - start.x, point.y - start.y);
    const progress = Math.max(0, Math.min(1,
            ((point.x - start.x) * dx + (point.y - start.y) * dy) / (dx * dx + dy * dy)));
    return Math.hypot(point.x - (start.x + progress * dx), point.y - (start.y + progress * dy));
  }

  function showElliottWaveCard(segment, point, pinned) {
    hideHarmonicFormationCard();
    hideHistoricalCandlestickCard();
    clearTimeout(elliottCardHideTimer);
    elliottCardPinned = pinned;
    setActiveElliottSegment(segment);
    renderElliottWaveCard(segment);
    const card = document.getElementById('elliottWaveHoverCard');
    card.hidden = false;
    positionElliottWaveCard(segment, point);
  }

  function showElliottHierarchyWaveCard(wave, point) {
    hideHarmonicFormationCard();
    hideHistoricalCandlestickCard();
    clearTimeout(elliottCardHideTimer);
    elliottCardPinned = true;
    setActiveElliottSegment(null);
    activeElliottSegment = { hierarchyWave: wave };

    const direction = i18n.t(Number(wave.endPrice) >= Number(wave.startPrice) ? 'sw.hierarchy.bullish' : 'sw.hierarchy.bearish');
    const childCount = Array.isArray(wave.subwaves) ? wave.subwaves.length : 0;
    document.getElementById('elliottWaveCardEyebrow').textContent =
            `${hierarchyWord('interval', wave.timeframe)} · ${hierarchyWord('sw.hierarchy.nature', wave.nature)}`;
    document.getElementById('elliottWaveCardTitle').textContent = i18n.t('sw.hierarchy.wave', wave.degreeLabel);
    document.getElementById('elliottWaveCardStage').textContent =
            `${direction} · ${formatHierarchyWavePeriod(wave.startTime)} → ${formatHierarchyWavePeriod(wave.endTime)}`;

    const status = document.getElementById('elliottWaveCardStatus');
    status.className = 'elliott-wave-card-status confirmed';
    status.textContent = i18n.t('sw.hierarchy.validated');
    document.getElementById('elliottWaveCardOutcome').hidden = true;
    const message = document.getElementById('elliottWaveCardMessage');
    message.hidden = false;
    message.textContent = `${i18n.number(wave.startPrice, 2)} → ${i18n.number(wave.endPrice, 2)}`
            + (childCount > 0 ? ` · ${i18n.plural('sw.hierarchy.lowerSubwaves', childCount, childCount)}` : '');
    document.getElementById('elliottWaveCardNote').textContent = i18n.t('sw.hierarchy.note');
    document.getElementById('elliottWaveCardLink').hidden = true;

    const card = document.getElementById('elliottWaveHoverCard');
    card.hidden = false;
    positionElliottWaveCardAt(point);
  }

  // Upper-case label for a hierarchy constant (MONTHLY, MOTIVE), translated where a message exists.
  function hierarchyWord(prefix, value) {
    const key = `${prefix}.${String(value || '').toUpperCase()}`;
    return (i18n.has(key) ? i18n.t(key) : String(value || '')).toUpperCase();
  }

  function formatHierarchyWavePeriod(timestamp) {
    if (!timestamp) return i18n.t('sw.unavailable');
    return new Date(Number(timestamp) * 1000).toLocaleDateString(i18n.tag, {
      year: 'numeric', month: 'short', day: 'numeric', timeZone: 'UTC'
    });
  }

  function renderElliottWaveCard(segment) {
    const structure = segment.structure;
    const candidate = Boolean(structure.candidate);
    const tracked = candidate ? null : trackedElliottCard(segment);
    const cardData = candidate ? candidateElliottCard(segment) : (tracked || historicalElliottCard(segment));
    document.getElementById('elliottWaveCardEyebrow').textContent =
            i18n.t(candidate ? 'sw.elliott.eyebrowCandidate' : 'sw.elliott.eyebrow');
    document.getElementById('elliottWaveCardTitle').textContent =
            candidate ? structureName(structure.structureLabel) : i18n.t(structure.direction === 'BEARISH' ? 'sw.elliott.structureBearish' : 'sw.elliott.structureBullish');
    document.getElementById('elliottWaveCardStage').textContent =
            i18n.t('sw.elliott.cardStage', cardData.stageLabel, tradeSignalDisplayLabel(cardData.tradeSignal), cardData.signalPeriodLabel);

    const status = document.getElementById('elliottWaveCardStatus');
    status.className = `elliott-wave-card-status ${cardData.statusClass}`;
    status.textContent = candidate
            ? i18n.t('sw.elliott.candidateScore', structure.qualityScore)
            : formatElliottStatus(cardData.status);

    const outcome = document.getElementById('elliottWaveCardOutcome');
    const message = document.getElementById('elliottWaveCardMessage');
    const note = document.getElementById('elliottWaveCardNote');
    const link = document.getElementById('elliottWaveCardLink');
    link.hidden = !cardData.detailUrl;
    if (cardData.detailUrl) {
      link.href = cardData.detailUrl;
      link.textContent = candidate
              ? i18n.t('sw.elliott.openCandidate')
              : i18n.t(tracked ? 'sw.elliott.openSignal' : 'sw.elliott.openHistorical');
    }
    note.textContent = `${cardData.outcomeNote
            || i18n.t('sw.elliott.historicalResults')} ${i18n.t('sw.elliott.measuredFrom', cardData.signalPeriodLabel)}`;
    if (cardData.outcomeAvailable) {
      outcome.hidden = false;
      message.hidden = true;
      document.getElementById('elliottWaveCardOutcomeLabel').textContent = cardData.outcomeLabel;
      const outcomeValue = document.getElementById('elliottWaveCardOutcomeValue');
      outcomeValue.textContent = formatSignedPercent(cardData.bestDirectionalReturnPercent);
      outcomeValue.classList.toggle('positive', Number(cardData.bestDirectionalReturnPercent) >= 0);
      outcomeValue.classList.toggle('negative', Number(cardData.bestDirectionalReturnPercent) < 0);
      document.getElementById('elliottWaveCardWindowEnd').textContent = i18n.t('sw.atCandle10', formatSignedPercent(cardData.windowEndDirectionalReturnPercent));
    } else {
      outcome.hidden = true;
      message.hidden = false;
      message.textContent = cardData.unavailableReason
              || i18n.t('sw.elliott.tenCandlesRequired');
    }
  }

  function historicalElliottCard(segment) {
    const structure = segment.structure;
    const tradeSignal = historicalElliottTradeSignal(structure.direction, segment.stage);
    const signalTimestamp = historicalElliottConfirmationTimestamp(segment);
    const endpoint = segment.points[segment.points.length - 1];
    const historicalDetailUrl = endpoint?.timestamp
            ? `/stock/${encodedTicker}/elliott-waves/${encodeURIComponent(currentInterval)}/${encodeURIComponent(segment.stage)}/${encodeURIComponent(endpoint.timestamp)}`
              + `?cycleKey=${encodeURIComponent(structure.cycleKey || '')}`
            : null;
    return {
      ...elliottForwardOutcome(signalTimestamp, tradeSignal,
              i18n.t('sw.elliott.noConfirmationStage')),
      stageLabel: elliottStageLabel(segment.stage),
      tradeSignal,
      status: signalTimestamp === null ? 'DETECTED' : 'CONFIRMED',
      statusClass: signalTimestamp === null ? 'detected' : 'confirmed',
      signalTimestamp,
      signalPeriodLabel: signalTimestamp === null
              ? formatHistoricalElliottPeriod(endpoint?.timestamp)
              : formatHistoricalElliottPeriod(signalTimestamp),
      outcomeNote: i18n.t('sw.elliott.firstTenResults'),
      detailUrl: historicalDetailUrl
    };
  }

  function candidateElliottCard(segment) {
    const candidate = segment.structure;
    const endpoint = segment.points[segment.points.length - 1];
    // The detector confirms a candidate by a reversal away from its final pivot.
    const tradeSignal = endpoint?.pivotType === 'LOW' ? 'BUY' : 'SELL';
    const signalTimestamp = Number(candidate.confirmationTimestamp) > 0
            ? Number(candidate.confirmationTimestamp) : null;
    const detailUrl = endpoint?.timestamp && candidate.candidateKey
            ? `/stock/${encodedTicker}/elliott-waves/${encodeURIComponent(currentInterval)}/candidate/${encodeURIComponent(endpoint.timestamp)}`
              + `?key=${encodeURIComponent(candidate.candidateKey)}`
            : null;
    return {
      ...elliottForwardOutcome(signalTimestamp, tradeSignal,
              i18n.t('sw.elliott.noConfirmationCandidate')),
      stageLabel: i18n.t(candidate.direction === 'RISING' ? 'sw.elliott.risingPattern' : 'sw.elliott.fallingPattern'),
      tradeSignal,
      status: 'CANDIDATE',
      statusClass: 'candidate',
      signalTimestamp,
      signalPeriodLabel: formatHistoricalElliottPeriod(signalTimestamp ?? endpoint?.timestamp),
      outcomeNote: i18n.t('sw.elliott.shapeOnlyNote'),
      detailUrl
    };
  }

  function elliottForwardOutcome(signalTimestamp, tradeSignal, missingConfirmationReason) {
    const candles = candleStore.bars();
    const signalIndex = signalTimestamp === null
            ? -1
            : candles.findIndex(candle => Number(candle.timestamp) === Number(signalTimestamp));
    const forwardCandles = signalIndex < 0
            ? []
            : candles.slice(signalIndex + 1, signalIndex + 11);
    const signalClose = signalIndex < 0 ? NaN : Number(candles[signalIndex].close);
    const outcomeAvailable = Number.isFinite(signalClose)
            && signalClose > 0
            && forwardCandles.length >= 10;
    let bestDirectionalReturnPercent = null;
    let windowEndDirectionalReturnPercent = null;
    if (outcomeAvailable) {
      const returns = forwardCandles.map(candle => {
        const rawReturn = (Number(candle.close) - signalClose) / signalClose * 100;
        return tradeSignal === 'SELL' ? -rawReturn : rawReturn;
      });
      bestDirectionalReturnPercent = Math.max(...returns);
      windowEndDirectionalReturnPercent = returns[9];
    }

    const availableForwardCandles = signalIndex < 0
            ? 0
            : Math.min(10, candles.length - signalIndex - 1);
    const unavailableReason = signalTimestamp === null
            ? missingConfirmationReason
            : (signalIndex < 0
                    ? i18n.t('sw.elliott.confirmationOutside')
                    : i18n.plural('sw.waitingCandles', 10 - availableForwardCandles, 10 - availableForwardCandles));
    return {
      outcomeAvailable,
      bestDirectionalReturnPercent,
      windowEndDirectionalReturnPercent,
      outcomeLabel: i18n.t(tradeSignal === 'SELL' ? 'sw.lossAvoided' : 'sw.bestReturn'),
      unavailableReason
    };
  }

  function historicalElliottTradeSignal(direction, stage) {
    const bullishStructure = direction === 'BULLISH';
    if (stage === 'CORRECTION_END') return bullishStructure ? 'BUY' : 'SELL';
    return bullishStructure ? 'SELL' : 'BUY';
  }

  function historicalElliottConfirmationTimestamp(segment) {
    const candles = candleStore.bars();
    const structure = segment.structure;
    const structureStage = structure.correctionComplete ? 'CORRECTION_END' : 'WAVE_V_END';
    if (structureStage === segment.stage && structure.confirmationTimestamp) {
      return Number(structure.confirmationTimestamp);
    }

    const endpoint = segment.points[segment.points.length - 1];
    const endpointIndex = candles.findIndex(
            candle => Number(candle.timestamp) === Number(endpoint?.timestamp));
    if (endpointIndex < 0) return null;
    const bullishRebound = historicalElliottTradeSignal(structure.direction, segment.stage) === 'BUY';
    const lastCandidateIndex = Math.min(candles.length - 1, endpointIndex + 3);
    for (let index = endpointIndex + 1; index <= lastCandidateIndex; index++) {
      const current = candles[index];
      const previous = candles[index - 1];
      const confirmed = bullishRebound
              ? Number(current.close) > Number(previous.high)
              : Number(current.close) < Number(previous.low);
      if (confirmed) return Number(current.timestamp);
    }
    return null;
  }

  function formatHistoricalElliottPeriod(timestamp) {
    if (!timestamp) return i18n.t('sw.unavailable');
    const date = new Date(Number(timestamp) * 1000);
    if (currentInterval === '1mo') {
      return date.toLocaleDateString(i18n.tag, { month: 'long', year: 'numeric', timeZone: 'UTC' });
    }
    if (currentInterval === '1d') {
      return date.toLocaleDateString(i18n.tag, {
        year: 'numeric', month: 'short', day: 'numeric', timeZone: 'UTC'
      });
    }
    return i18n.t('sw.weekOf', date.toLocaleDateString(i18n.tag, {
      year: 'numeric',
      month: 'short',
      day: 'numeric',
      timeZone: 'UTC'
    }));
  }

  function elliottStageLabel(stage) {
    return i18n.t(stage === 'CORRECTION_END' ? 'sw.stage.CORRECTION_END' : 'sw.stage.WAVE_V_END');
  }

  function formatElliottStatus(status) {
    const key = `sw.elliottStatus.${String(status || 'DETECTED').toUpperCase()}`;
    if (i18n.has(key)) return i18n.t(key);
    const value = String(status || 'DETECTED').toLowerCase();
    return value.charAt(0).toUpperCase() + value.slice(1);
  }

  function formatSignedPercent(value) {
    const numeric = Number(value);
    if (!Number.isFinite(numeric)) return '—';
    return `${numeric > 0 ? '+' : ''}${i18n.number(numeric, 2)}%`;
  }

  function positionElliottWaveCard(segment, point) {
    const stage = document.getElementById('priceChartStage');
    const endpoint = segment.points[segment.points.length - 1];
    const anchor = point || elliottPointCoordinate(segment, endpoint) || {
      x: stage.clientWidth / 2,
      y: stage.clientHeight / 2
    };
    positionElliottWaveCardAt(anchor);
  }

  function positionElliottWaveCardAt(anchor) {
    const stage = document.getElementById('priceChartStage');
    const card = document.getElementById('elliottWaveHoverCard');
    const resolvedAnchor = anchor || { x: stage.clientWidth / 2, y: stage.clientHeight / 2 };
    const gap = 14;
    const maxLeft = Math.max(8, stage.clientWidth - card.offsetWidth - 8);
    const maxTop = Math.max(8, stage.clientHeight - card.offsetHeight - 8);
    const preferredLeft = resolvedAnchor.x + gap + card.offsetWidth > stage.clientWidth
            ? resolvedAnchor.x - card.offsetWidth - gap
            : resolvedAnchor.x + gap;
    const preferredTop = resolvedAnchor.y + gap + card.offsetHeight > stage.clientHeight
            ? resolvedAnchor.y - card.offsetHeight - gap
            : resolvedAnchor.y + gap;
    card.style.left = `${Math.max(8, Math.min(maxLeft, preferredLeft))}px`;
    card.style.top = `${Math.max(8, Math.min(maxTop, preferredTop))}px`;
  }

  function setActiveElliottSegment(segment) {
    if (activeElliottSegment?.groupId === segment?.groupId) {
      activeElliottSegment = segment;
      return;
    }
    historicalElliottGroups.forEach(group => group.segments.forEach(item => {
      item.series.applyOptions({
        lineWidth: item.groupId === segment?.groupId ? item.activeLineWidth : item.lineWidth
      });
    }));
    activeElliottSegment = segment;
  }

  function scheduleElliottCardHide() {
    clearTimeout(elliottCardHideTimer);
    elliottCardHideTimer = setTimeout(() => {
      if (!elliottCardPinned && !elliottCardHovered) hideElliottWaveCard();
    }, 120);
  }

  function hideElliottWaveCard() {
    clearTimeout(elliottCardHideTimer);
    elliottCardPinned = false;
    elliottCardHovered = false;
    historicalElliottGroups.forEach(group => group.segments.forEach(item => {
      item.series.applyOptions({ lineWidth: item.lineWidth });
    }));
    activeElliottSegment = null;
    const card = document.getElementById('elliottWaveHoverCard');
    if (card) card.hidden = true;
  }

  function clearHistoricalElliottSeries() {
    if (!chartView.chart) return;
    historicalElliottSeries.forEach(series => chartView.chart.removeSeries(series));
    historicalElliottSeries = [];
    historicalElliottGroups = new Map();
    const targetLayer = document.getElementById('elliottWaveHitTargets');
    if (targetLayer) targetLayer.replaceChildren();
  }

  function timestampToChartDate(timestamp) {
    const date = new Date(timestamp * 1000);
    const year = date.getUTCFullYear();
    const month = String(date.getUTCMonth() + 1).padStart(2, '0');
    const day = String(date.getUTCDate()).padStart(2, '0');
    return `${year}-${month}-${day}`;
  }
