// A shared chart (docs/charting-multichart-replay-sharing-plan.md §2.5, §5, §7). The link's token travels in the address
// fragment, which browsers never send to a server. This script moves it into the tab's session storage and out of the
// address bar, so it survives the trip through the login form, and sends it only in the X-Share-Token header.
// A signed-out visitor never reaches the API: the page offers sign-in at once. Each chart of the link is read-only:
// its candles, indicator values and drawings come from the shared-chart API, cut at the day the link was made.
(function (root) {
  'use strict';

  const TOKEN_KEY = 'stockwatch.share.token';
  const TOKEN = /^[A-Za-z0-9_-]{43}$/;
  const STATES = ['sharedChartSignIn', 'sharedChartUnavailable', 'sharedChartError', 'sharedChartContent'];

  function sessionStore(env = root) {
    try {
      return env.sessionStorage;
    } catch (error) {
      return null;
    }
  }

  /**
   * The link's token: from the address fragment when there is one (kept in the tab's storage, then taken out of the
   * address and its history entry), else from storage, where it waited during sign-in. A fragment that is not a
   * token forgets the stored one, so an old chart never opens in place of a broken link.
   */
  function takeToken(env = root) {
    const store = sessionStore(env);
    const hash = (env.location.hash || '').replace(/^#/, '');
    if (hash) {
      env.history.replaceState(env.history.state, '', env.location.pathname + env.location.search);
      try {
        if (TOKEN.test(hash)) store?.setItem(TOKEN_KEY, hash);
        else store?.removeItem(TOKEN_KEY);
      } catch (error) {
        // Without storage the token still opens the chart now; sign-in would lose it.
      }
      if (TOKEN.test(hash)) return hash;
      return null;
    }
    let stored = null;
    try {
      stored = store?.getItem(TOKEN_KEY) || null;
    } catch (error) {
      stored = null;
    }
    return stored && TOKEN.test(stored) ? stored : null;
  }

  function forgetToken(env = root) {
    try {
      sessionStore(env)?.removeItem(TOKEN_KEY);
    } catch (error) {
      // Nothing stored.
    }
  }

  /** A response that means "not signed in": 401 from the API, or a redirect to the login form after a session ended. */
  function signedOut(response) {
    return response.status === 401 || response.redirected === true;
  }

  /** "2026-12-08" from seconds at the start of a UTC day, as the chart's time axis names days. */
  function utcDay(seconds) {
    return new Date(seconds * 1000).toISOString().slice(0, 10);
  }

  /** The layout payload the indicator manager reads, from one chart of the snapshot. */
  function layoutOf(slot) {
    const extras = {};
    ['chartType', 'scale', 'volume', 'priceOnly'].forEach(key => {
      if (slot[key] !== undefined) extras[key] = slot[key];
    });
    return {
      version: 1,
      indicators: Array.isArray(slot.indicators) ? slot.indicators : [],
      paneHeights: slot.paneHeights && typeof slot.paneHeights === 'object' ? slot.paneHeights : {},
      extras
    };
  }

  function start() {
    const doc = root.document;
    const page = doc.getElementById('sharedChartPage');
    if (!page) return;
    const i18n = root.StockWatchI18n;
    const $ = id => doc.getElementById(id);
    const signedIn = page.dataset.signedIn === 'true';
    const token = takeToken();
    const views = [];
    // Another link pasted into this tab changes only the fragment, which doesn't reload the page: start again with it.
    root.addEventListener('hashchange', () => { if (root.location.hash.length > 1) root.location.reload(); });

    const show = id => {
      STATES.forEach(state => { $(state).hidden = state !== id; });
      $('sharedChartHeader').hidden = id !== 'sharedChartContent';
    };
    const status = message => {
      const line = $('sharedChartStatus');
      line.textContent = message || '';
      clearTimeout(status.timer);
      if (message) status.timer = setTimeout(() => { line.textContent = ''; }, 8000);
    };
    const failed = message => {
      $('sharedChartErrorMessage').textContent = message;
      show('sharedChartError');
    };

    if (!token) {
      show('sharedChartUnavailable');
      return;
    }
    if (!signedIn) {
      show('sharedChartSignIn');
      return;
    }

    const csrf = () => {
      const value = doc.querySelector('meta[name="_csrf"]')?.content;
      const header = doc.querySelector('meta[name="_csrf_header"]')?.content;
      return value && header ? {[header]: value} : {};
    };
    const api = (path, options = {}) => root.fetch(path, {
      credentials: 'same-origin',
      ...options,
      headers: {'X-Share-Token': token, ...(options.headers || {})}
    });
    const dateLabel = iso => i18n.date(new Date(`${iso}T00:00:00Z`), {year: 'numeric', month: 'short', day: 'numeric', timeZone: 'UTC'});
    const intervalLabel = interval => i18n.t(`draw.interval.${interval}`);

    function renderHeader(view) {
      const slots = Array.isArray(view.slots) ? view.slots : [];
      const symbols = slots.map(slot => slot.symbol).filter(Boolean);
      const title = view.title || symbols.join(' · ') || i18n.t('share.view.untitled');
      $('sharedChartTitle').textContent = title;
      doc.title = i18n.t('share.view.documentTitle', title);
      const signature = $('sharedChartSignature');
      signature.hidden = !view.byline;
      signature.textContent = view.byline ? i18n.t('share.view.signature', view.byline) : '';
      const note = $('sharedChartNote');
      note.hidden = !view.note;
      note.textContent = view.note || '';
      $('sharedChartAsOf').textContent = view.asOf ? i18n.t('share.view.pricesUpTo', dateLabel(view.asOf)) : '';
      const open = $('sharedChartOpen');
      if (symbols.length) {
        open.href = `/stock/${encodeURIComponent(symbols[0])}`;
        open.textContent = i18n.t('share.view.open', symbols[0]);
      } else {
        open.hidden = true;
      }
    }

    function stageHeight(count) {
      const narrow = root.matchMedia?.('(max-width: 700px)').matches;
      if (narrow) return count > 1 ? 340 : 420;
      return count > 1 ? 440 : 580;
    }

    function slotMessage(section, message) {
      const note = doc.createElement('p');
      note.className = 'shared-chart-slot-message';
      note.textContent = message;
      section.append(note);
    }

    function applyExtras(chart, extras = {}) {
      if (typeof extras.volume === 'boolean' && extras.volume !== chart.volumeEnabled) chart.setVolumeEnabled(extras.volume, false);
      if (extras.scale && typeof extras.scale === 'object') chart.setSavedScale(extras.scale);
      if (extras.priceOnly && typeof extras.priceOnly === 'object') chart.setPriceOnlySettings(extras.priceOnly);
      if (typeof extras.chartType === 'string') chart.setChartType(root.StockWatchChartInstance.chartType(extras.chartType));
    }

    async function mountSlot(slot, index, count, asOf) {
      const section = doc.createElement('section');
      section.className = 'shared-chart-slot';
      section.setAttribute('role', 'group');
      section.setAttribute('aria-label', i18n.t('share.view.slotLabel', index + 1, slot.symbol, intervalLabel(slot.interval)));
      if (count > 1) {
        const head = doc.createElement('div');
        head.className = 'shared-chart-slot-head';
        head.textContent = `${slot.symbol} · ${intervalLabel(slot.interval)}`;
        section.append(head);
      }
      const stage = doc.createElement('div');
      stage.className = 'price-chart-stage shared-chart-stage';
      stage.style.height = `${stageHeight(count)}px`;
      const container = doc.createElement('div');
      container.className = 'price-chart-container';
      const priceOnlyContainer = doc.createElement('div');
      priceOnlyContainer.className = 'price-only-chart-container';
      priceOnlyContainer.hidden = true;
      const priceOnlyLegend = doc.createElement('div');
      priceOnlyLegend.className = 'price-only-legend';
      priceOnlyLegend.hidden = true;
      stage.append(container, priceOnlyContainer, priceOnlyLegend);
      section.append(stage);
      $('sharedChartSlots').append(section);

      const drawings = Array.isArray(slot.drawings) ? slot.drawings : [];
      const store = new root.StockWatchCandleStore();
      const chart = new root.StockWatchChartInstance({
        symbol: slot.symbol,
        interval: () => slot.interval,
        store,
        scope: `shared-chart-${index}`,
        ownsTypeDefaults: false,
        readOnly: true,
        drawingStore: {
          load: async () => drawings.map(drawing => ({...drawing})),
          persist: async () => ({status: 'saved'})
        },
        indicatorFetchers: {
          layout: async () => layoutOf(slot),
          indicators: () => api(`/api/shared-chart/indicators?slot=${index}`)
        },
        parts: {stage, container, priceOnlyContainer, priceOnlyLegend, body: section, toolbarHost: null},
        hooks: {
          layoutLoaded: extras => applyExtras(chart, extras),
          status
        }
      });
      chart.pricesUpTo = asOf;
      chart.mount();
      chart.setCurrency(slot.currency || 'USD');
      chart.createDrawingManager({});
      chart.createIndicatorManager();
      views.push(chart);

      let response;
      try {
        response = await api(`/api/shared-chart/candles?slot=${index}`);
      } catch (error) {
        slotMessage(section, i18n.t('share.view.pricesFailed'));
        return true;
      }
      if (signedOut(response)) return false;
      const body = await response.json().catch(() => ({}));
      if (!response.ok) {
        slotMessage(section, body.error || i18n.t('share.view.pricesFailed'));
        return true;
      }
      if (!Array.isArray(body.candles) || !body.candles.length) {
        slotMessage(section, i18n.t('share.view.noPrices'));
        return true;
      }
      store.replace(body.candles);
      chart.setPriceSeriesData();
      chart.indicatorManager?.refreshVolume();
      chart.indicatorManager?.dataChanged();
      const range = slot.visibleRange;
      try {
        if (range && Number.isFinite(range.from) && Number.isFinite(range.to)) {
          chart.chart.timeScale().setVisibleRange({from: utcDay(range.from), to: utcDay(range.to)});
        } else {
          chart.chart.timeScale().fitContent();
        }
      } catch (error) {
        chart.chart.timeScale().fitContent();
      }
      return true;
    }

    async function open() {
      show(null);
      status(i18n.t('share.view.loading'));
      let response;
      try {
        response = await api('/api/shared-chart');
      } catch (error) {
        status('');
        failed(i18n.t('share.view.failed'));
        return;
      }
      status('');
      if (signedOut(response)) {
        show('sharedChartSignIn');
        return;
      }
      if (response.status === 404) {
        forgetToken();
        show('sharedChartUnavailable');
        return;
      }
      const view = await response.json().catch(() => ({}));
      if (!response.ok) {
        failed(view.error || i18n.t('share.view.failed'));
        return;
      }
      renderHeader(view);
      show('sharedChartContent');
      const slots = Array.isArray(view.slots) ? view.slots : [];
      // Charts shared side by side (or as D·W·M, 1 + 2 or 2×2) stay side by side where the screen is wide enough.
      $('sharedChartSlots').dataset.kind = ['2h', '2v', 'dwm', '1+2', '2x2'].includes(view.kind) ? view.kind : '1';
      for (let index = 0; index < slots.length; index++) {
        const stillSignedIn = await mountSlot(slots[index], index, slots.length, view.asOf);
        if (!stillSignedIn) {
          show('sharedChartSignIn');
          return;
        }
      }
    }

    $('sharedChartRetry').addEventListener('click', () => {
      $('sharedChartSlots').replaceChildren();
      views.length = 0;
      void open();
    });
    $('sharedChartFit').addEventListener('click', () => views.forEach(view => view.chart?.timeScale().fitContent()));
    $('sharedChartDataWindow').addEventListener('click', event => {
      const on = event.currentTarget.getAttribute('aria-pressed') !== 'true';
      event.currentTarget.setAttribute('aria-pressed', String(on));
      views.forEach(view => view.indicatorManager?.toggleDataWindow(on));
    });
    $('sharedChartDownload').addEventListener('click', () => {
      views.forEach(view => {
        const canvas = view.imageCanvas();
        if (canvas) root.StockWatchChartSnapshot.download(canvas, view.imageName());
      });
    });
    $('sharedChartCopy').addEventListener('click', async event => {
      const button = event.currentTarget;
      button.disabled = true;
      let response;
      try {
        response = await api('/api/shared-chart/copy', {method: 'POST', headers: csrf()});
      } catch (error) {
        button.disabled = false;
        status(i18n.t('share.view.copyFailed'));
        return;
      }
      if (signedOut(response)) {
        show('sharedChartSignIn');
        return;
      }
      const body = await response.json().catch(() => ({}));
      if (!response.ok) {
        button.disabled = false;
        status(body.error || i18n.t('share.view.copyFailed'));
        return;
      }
      const templates = Array.isArray(body.templates) ? body.templates : [];
      status([
        i18n.t('share.view.copiedDrawings', body.drawings || 0),
        templates.length ? i18n.t('share.view.copiedTemplates', templates.join(', ')) : ''
      ].filter(Boolean).join(' '));
    });
    root.addEventListener('stockwatch:themechange', event => views.forEach(view => view.applyTheme(event.detail?.theme)));
    void open();
  }

  const api = {TOKEN_KEY, takeToken, forgetToken, signedOut, layoutOf, utcDay};
  if (typeof module !== 'undefined' && module.exports) {
    module.exports = api;
  } else {
    root.StockWatchSharedChart = api;
    if (root.document.readyState === 'loading') root.document.addEventListener('DOMContentLoaded', start);
    else start();
  }
})(typeof window === 'undefined' ? globalThis : window);
