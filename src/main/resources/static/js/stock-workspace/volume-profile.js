// The anchored volume profile on the stock page's chart.
// Functions only: the page's state and start-up code are in ../stock-workspace.js, which loads last.

  async function toggleAnchoredVolumeProfile() {
    if (anchoredVolumeProfileEnabled) {
      disableAnchoredVolumeProfile();
      return;
    }
    if (candleStore.bars().length === 0) return;

    if (!StockWatchChartTypes.isOhlc(chartView.chartType)) setChartType('candles');
    anchoredVolumeProfileEnabled = true;
    document.getElementById('priceChartStage')
            .classList.add('anchor-selection-active');
    applyAnchoredVolumeProfileChartSpacing();
    updateAnchoredVolumeProfileToggle();
    const latest = candleStore.bars()[candleStore.bars().length - 1];
    showAnchoredVolumeProfileLoading(latest.timestamp);
    await requestAnchoredVolumeProfile(latest.timestamp);
  }

  function disableAnchoredVolumeProfile() {
    anchoredVolumeProfileEnabled = false;
    anchoredVolumeProfileRequestSequence++;
    anchoredVolumeProfile = null;
    anchoredVolumeProfileAnchorTimestamp = null;
    document.getElementById('priceChartStage')
            .classList.remove('anchor-selection-active');
    applyAnchoredVolumeProfileChartSpacing();
    document.getElementById('anchoredVolumeProfileSummary')
            .classList.remove('active');
    const status = document.getElementById('anchoredVolumeProfileStatus');
    status.textContent = '';
    status.classList.remove('error', 'locked');
    clearAnchoredVolumeProfileCanvas();
    updateAnchoredVolumeProfileToggle();
  }

  function updateAnchoredVolumeProfileToggle() {
    const button = document.getElementById('anchoredVolumeProfileToggle');
    const hasCandles = candleStore.bars().length > 0;
    button.disabled = !hasCandles;
    button.classList.toggle('active', anchoredVolumeProfileEnabled && hasCandles);
    button.setAttribute(
            'aria-pressed',
            String(anchoredVolumeProfileEnabled && hasCandles));
    button.textContent = anchoredVolumeProfileEnabled
            ? i18n.t('sw.toggle.profileOn')
            : i18n.t('sw.toggle.profile');
  }

  function handleAnchoredVolumeProfileChartClick(parameter) {
    if (!anchoredVolumeProfileEnabled || !parameter?.time) return;
    const timeKey = chartTimeKey(parameter.time);
    const selected = candleStore.bars().find(candle => candle.time === timeKey);
    if (!selected || !Number.isFinite(Number(selected.timestamp))) return;
    void requestAnchoredVolumeProfile(Number(selected.timestamp));
  }

  function chartTimeKey(time) {
    if (typeof time === 'string') return time;
    if (typeof time === 'number') {
      return new Date(time * 1000).toISOString().slice(0, 10);
    }
    if (time && Number.isInteger(time.year)
            && Number.isInteger(time.month)
            && Number.isInteger(time.day)) {
      return `${time.year}-${String(time.month).padStart(2, '0')}`
              + `-${String(time.day).padStart(2, '0')}`;
    }
    return '';
  }

  async function requestAnchoredVolumeProfile(anchorTimestamp) {
    if (!anchoredVolumeProfileEnabled
            || !Number.isFinite(Number(anchorTimestamp))) return;
    const requestedInterval = currentInterval;
    const requestedAnchor = Number(anchorTimestamp);
    const requestId = ++anchoredVolumeProfileRequestSequence;
    const status = document.getElementById('anchoredVolumeProfileStatus');
    status.classList.remove('error', 'locked');
    showAnchoredVolumeProfileLoading(requestedAnchor);

    try {
      const response = await fetch(
              `/api/stocks/${encodedTicker}/anchored-volume-profile`
              + `?interval=${encodeURIComponent(requestedInterval)}`
              + `&anchor=${encodeURIComponent(requestedAnchor)}`);
      const payload = await response.json().catch(() => ({}));
      if (!response.ok) {
        throw new Error(payload.error || i18n.t('sw.profile.requestFailed'));
      }
      if (requestId !== anchoredVolumeProfileRequestSequence
              || !anchoredVolumeProfileEnabled
              || currentInterval !== requestedInterval) return;

      anchoredVolumeProfile = payload;
      anchoredVolumeProfileAnchorTimestamp = requestedAnchor;
      updateAnchoredVolumeProfileSummary(payload);
      scheduleAnchoredVolumeProfileRender();
    } catch (error) {
      if (requestId !== anchoredVolumeProfileRequestSequence) return;
      anchoredVolumeProfile = null;
      anchoredVolumeProfileAnchorTimestamp = null;
      clearAnchoredVolumeProfileCanvas();
      document.getElementById('anchoredVolumeProfileSummary')
              .classList.add('active');
      status.classList.add('error');
      status.textContent = error.message || i18n.t('sw.profile.unavailable');
      console.warn('Anchored volume profile failed', error);
    }
  }

  function showAnchoredVolumeProfileLoading(anchorTimestamp) {
    document.getElementById('anchoredVolumeProfileSummary')
            .classList.add('active');
    document.getElementById('anchoredVolumeProfileRange').textContent =
            i18n.t('sw.profile.loading', formatProfileDate(anchorTimestamp));
    document.getElementById('anchoredVolumeProfilePoc').textContent = '—';
    document.getElementById('anchoredVolumeProfileVah').textContent = '—';
    document.getElementById('anchoredVolumeProfileVal').textContent = '—';
    const status = document.getElementById('anchoredVolumeProfileStatus');
    status.classList.remove('error', 'locked');
    status.textContent = i18n.t('sw.profile.loadingData');
  }

  function updateAnchoredVolumeProfileSummary(profile) {
    const anchor = formatProfileDate(profile.anchorTimestamp);
    const end = formatProfileDate(profile.endTimestamp);
    const range = anchor === end ? i18n.t('sw.profile.anchored', anchor) : `${anchor} → ${end}`;
    const source = formatProfileCalculationInterval(profile.calculationInterval);
    const candleCount = i18n.plural('results.candles', profile.candlesIncluded, profile.candlesIncluded);
    document.getElementById('anchoredVolumeProfileSummary')
            .classList.add('active');
    document.getElementById('anchoredVolumeProfileRange').textContent =
            `${range} · ${candleCount} · ${source}`;
    document.getElementById('anchoredVolumeProfilePoc').textContent =
            formatProfilePrice(profile.pointOfControl);
    document.getElementById('anchoredVolumeProfileVah').textContent =
            formatProfilePrice(profile.valueAreaHigh);
    document.getElementById('anchoredVolumeProfileVal').textContent =
            formatProfilePrice(profile.valueAreaLow);

    const status = document.getElementById('anchoredVolumeProfileStatus');
    status.classList.toggle('locked', Boolean(profile.liveRefreshLocked));
    if (profile.liveRefreshLocked) {
      status.textContent = profile.liveRefreshAvailableAt
              ? i18n.t('sw.profile.pausedUntil', formatProfileDateTime(profile.liveRefreshAvailableAt))
              : i18n.t('sw.profile.paused');
      return;
    }
    const updated = profile.liveDataRefreshedAt
            ? i18n.t('sw.profile.updated', formatProfileDateTime(profile.liveDataRefreshedAt))
            : i18n.t('sw.profile.cached');
    status.textContent = `${updated} · ${i18n.plural('sw.profile.refreshesRemaining', profile.liveRefreshesRemaining, profile.liveRefreshesRemaining)}`;
  }

  function formatProfileCalculationInterval(interval) {
    if (interval === '15min') return i18n.t('sw.profile.source.15min');
    if (interval === '1d+15min') return i18n.t('sw.profile.source.mixed');
    if (interval === '1wk') return i18n.t('sw.profile.source.weekly');
    if (interval === '1mo') return i18n.t('sw.profile.source.monthly');
    return i18n.t('sw.profile.source.daily');
  }

  function formatProfileDate(timestamp) {
    if (!timestamp) return i18n.t('sw.profile.latest');
    const date = new Date(Number(timestamp) * 1000);
    return new Intl.DateTimeFormat(i18n.tag, {
      month: 'short',
      day: 'numeric',
      year: 'numeric',
      timeZone: 'UTC'
    }).format(date);
  }

  function formatProfileDateTime(timestamp) {
    const date = new Date(timestamp);
    if (Number.isNaN(date.getTime())) return '';
    return new Intl.DateTimeFormat(i18n.tag, {
      dateStyle: 'medium',
      timeStyle: 'short'
    }).format(date);
  }

  function formatProfilePrice(price) {
    const numeric = Number(price);
    return Number.isFinite(numeric)
            ? `${i18n.number(numeric, 2)} ${chartView.currency}`
            : i18n.t('sw.na');
  }

  function scheduleAnchoredVolumeProfileRender() {
    if (anchoredVolumeProfileRenderFrame !== null) {
      cancelAnimationFrame(anchoredVolumeProfileRenderFrame);
    }
    anchoredVolumeProfileRenderFrame = requestAnimationFrame(() => {
      anchoredVolumeProfileRenderFrame = null;
      renderAnchoredVolumeProfile();
    });
  }

  function applyAnchoredVolumeProfileChartSpacing() {
    requestAnimationFrame(() => {
      if (!chartView.chart) return;
      chartView.chart.timeScale().applyOptions({
        rightOffset: anchoredVolumeProfileEnabled
                ? ANCHORED_PROFILE_RIGHT_OFFSET_BARS
                : 0
      });
      if (anchoredVolumeProfileEnabled) {
        chartView.chart.timeScale().scrollToRealTime();
      }
      scheduleAnchoredVolumeProfileRender();
    });
  }

  function renderAnchoredVolumeProfile() {
    const candles = candleStore.bars();
    const canvas = document.getElementById('anchoredVolumeProfileCanvas');
    const container = document.getElementById('priceChartContainer');
    if (!anchoredVolumeProfileEnabled
            || !anchoredVolumeProfile
            || !chartView.chart
            || !chartView.priceSeries
            || !canvas
            || !container) {
      clearAnchoredVolumeProfileCanvas();
      return;
    }

    const width = container.clientWidth;
    const fullHeight = container.clientHeight;
    const height = Math.min(fullHeight, chartView.pricePaneHeight());
    if (width <= 0 || height <= 0) return;
    const pixelRatio = window.devicePixelRatio || 1;
    canvas.width = Math.round(width * pixelRatio);
    canvas.height = Math.round(fullHeight * pixelRatio);

    const context = canvas.getContext('2d');
    context.setTransform(pixelRatio, 0, 0, pixelRatio, 0, 0);
    context.clearRect(0, 0, width, height);

    const profile = anchoredVolumeProfile;
    const lightTheme = document.documentElement.dataset.theme === 'light';
    let priceScaleWidth = 72;
    try {
      const measuredPriceScaleWidth = chartView.chart.priceScale('right').width();
      if (Number.isFinite(measuredPriceScaleWidth)) {
        priceScaleWidth = measuredPriceScaleWidth;
      }
    } catch (ignored) {
      // Lightweight Charts exposes this in normal operation; keep a safe fallback.
    }
    const profileRight = Math.max(100, width - priceScaleWidth - 10);
    const preferredWidth = Math.max(150, Math.min(250, width * 0.19));
    const latestCoordinate = chartView.chart.timeScale().timeToCoordinate(
            candles[candles.length - 1]?.time);
    const candleSafeLeft = Number.isFinite(latestCoordinate)
            ? latestCoordinate + 20
            : profileRight - preferredWidth;
    const profileLeft = Math.max(
            20,
            profileRight - preferredWidth,
            candleSafeLeft);
    const maximumWidth = profileRight - profileLeft;
    if (maximumWidth < 24) {
      drawAnchoredProfileAnchor(context, height);
      return;
    }

    const profileBackground = context.createLinearGradient(
            profileLeft - 16, 0, profileRight, 0);
    profileBackground.addColorStop(
            0,
            lightTheme ? 'rgba(255, 255, 255, 0)' : 'rgba(10, 14, 11, 0)');
    profileBackground.addColorStop(
            1,
            lightTheme ? 'rgba(255, 255, 255, 0.58)' : 'rgba(10, 14, 11, 0.34)');
    context.fillStyle = profileBackground;
    context.fillRect(profileLeft - 16, 0, profileRight - profileLeft + 16, height);

    (profile.bins || []).forEach(bin => {
      const topCoordinate = chartView.priceSeries.priceToCoordinate(Number(bin.priceHigh));
      const bottomCoordinate = chartView.priceSeries.priceToCoordinate(Number(bin.priceLow));
      if (!Number.isFinite(topCoordinate) || !Number.isFinite(bottomCoordinate)) return;

      const top = Math.min(topCoordinate, bottomCoordinate);
      const barHeight = Math.max(1, Math.abs(bottomCoordinate - topCoordinate) - 0.5);
      const totalWidth = Math.max(
              0,
              Math.min(maximumWidth, Number(bin.relativeVolume || 0) * maximumWidth));
      if (totalWidth <= 0) return;
      const barLeft = profileRight - totalWidth;
      context.fillStyle = bin.pointOfControl
              ? (lightTheme ? 'rgba(167, 101, 8, 0.82)' : 'rgba(255, 189, 89, 0.9)')
              : (bin.inValueArea
                      ? (lightTheme ? 'rgba(8, 121, 93, 0.5)' : 'rgba(100, 232, 189, 0.62)')
                      : (lightTheme ? 'rgba(73, 91, 80, 0.24)' : 'rgba(132, 151, 139, 0.3)'));
      context.fillRect(barLeft, top, totalWidth, barHeight);

      if (bin.pointOfControl) {
        context.fillStyle = lightTheme
                ? 'rgba(167, 101, 8, 0.84)'
                : 'rgba(255, 220, 155, 0.95)';
        context.fillRect(profileLeft, top, profileRight - profileLeft, Math.max(1.5, barHeight));
      }
    });

    drawAnchoredProfileLevel(
            context,
            profileLeft,
            profileRight,
            profile.pointOfControl,
            lightTheme ? '#a76508' : '#ffbd59',
            false);
    drawAnchoredProfileLevel(
            context,
            profileLeft,
            profileRight,
            profile.valueAreaHigh,
            lightTheme ? '#5c861b' : '#b7f34a',
            true);
    drawAnchoredProfileLevel(
            context,
            profileLeft,
            profileRight,
            profile.valueAreaLow,
            lightTheme ? '#5c861b' : '#b7f34a',
            true);

    drawAnchoredProfileAnchor(context, height, lightTheme);
  }

  function drawAnchoredProfileLevel(
          context,
          profileLeft,
          profileRight,
          price,
          color,
          dashed) {
    const coordinate = chartView.priceSeries.priceToCoordinate(Number(price));
    if (!Number.isFinite(coordinate)) return;
    context.save();
    context.setLineDash(dashed ? [4, 4] : []);
    context.strokeStyle = color;
    context.globalAlpha = dashed ? 0.55 : 0.9;
    context.lineWidth = dashed ? 1 : 1.2;
    context.beginPath();
    context.moveTo(profileLeft, coordinate);
    context.lineTo(profileRight, coordinate);
    context.stroke();
    context.restore();
  }

  function drawAnchoredProfileAnchor(
          context,
          height,
          lightTheme = document.documentElement.dataset.theme === 'light') {
    const anchorCoordinate = chartView.chart.timeScale().timeToCoordinate(
            timestampToChartDate(anchoredVolumeProfile.anchorTimestamp));
    if (!Number.isFinite(anchorCoordinate) || anchorCoordinate < 0) return;
    context.save();
    context.setLineDash([4, 5]);
    context.strokeStyle = lightTheme
            ? 'rgba(92, 134, 27, 0.52)'
            : 'rgba(183, 243, 74, 0.48)';
    context.lineWidth = 1;
    context.beginPath();
    context.moveTo(anchorCoordinate, 24);
    context.lineTo(anchorCoordinate, height - 24);
    context.stroke();
    context.setLineDash([]);
    context.font = '600 12px "Geist", sans-serif';
    const labelWidth = context.measureText('ANCHOR').width + 12;
    const labelLeft = Math.max(4, Math.min(
            anchorCoordinate + 6,
            document.getElementById('priceChartContainer').clientWidth - labelWidth - 6));
    context.fillStyle = lightTheme
            ? 'rgba(255, 255, 255, 0.94)'
            : 'rgba(18, 24, 20, 0.9)';
    context.fillRect(labelLeft, 9, labelWidth, 19);
    context.strokeStyle = lightTheme
            ? 'rgba(92, 134, 27, 0.34)'
            : 'rgba(183, 243, 74, 0.35)';
    context.strokeRect(labelLeft + 0.5, 9.5, labelWidth - 1, 18);
    context.fillStyle = lightTheme
            ? 'rgba(70, 107, 13, 0.95)'
            : 'rgba(207, 239, 156, 0.9)';
    context.fillText('ANCHOR', labelLeft + 6, 22);
    context.restore();
  }

  function clearAnchoredVolumeProfileCanvas() {
    const canvas = document.getElementById('anchoredVolumeProfileCanvas');
    if (!canvas) return;
    const context = canvas.getContext('2d');
    context.clearRect(0, 0, canvas.width, canvas.height);
  }
