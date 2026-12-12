// "Share link…" in the stock chart's camera menu (docs/charting-multichart-replay-sharing-plan.md §4.3, §5). The link
// shows the chart as its owner saved it, read-only, to signed-in users, with prices up to yesterday's close. The server
// builds it from the saved layout and the drawings named here, so both are saved first; if that fails the dialog stops.
// Only US-listed stocks and ETFs can be shared for now, and nothing can be shared during candle replay.
(function (root) {
  'use strict';

  const MAX_DRAWINGS = 200;

  /** The ids of the drawings shown on the chart now (hidden ones and other intervals' stay private), at most 200. */
  function drawingIds(manager) {
    if (!manager || !Array.isArray(manager.drawings)) return [];
    return manager.drawings.filter(drawing => manager.visible(drawing)).map(drawing => drawing.id).slice(0, MAX_DRAWINGS);
  }

  const rangeOf = range => (range && Number.isFinite(range.from) && Number.isFinite(range.to) ? {from: range.from, to: range.to} : null);

  /**
   * The POST /api/chart-shares body: one chart, or a layout of two or three ({kind, links, slots:[{scope, symbol,
   * interval, visibleRange, drawingIds}]}); empty optional text is left out.
   */
  function requestBody(options) {
    const text = value => (typeof value === 'string' && value.trim() ? value.trim() : null);
    const layout = options.layout;
    const slots = layout
      ? layout.slots.map(slot => ({scope: slot.scope, symbol: slot.symbol, interval: slot.interval,
        visibleRange: rangeOf(slot.visibleRange), drawingIds: slot.drawingIds || []}))
      : [{scope: 'stock', symbol: options.symbol, interval: options.interval, visibleRange: rangeOf(options.visibleRange),
        drawingIds: options.drawingIds || []}];
    return {
      expiresInDays: Number(options.expiresInDays) || 30,
      title: text(options.title),
      note: text(options.note),
      byline: text(options.byline),
      kind: layout ? layout.kind : '1',
      links: layout ? {...layout.links} : {},
      slots
    };
  }

  function attach(options) {
    const doc = root.document;
    const i18n = root.StockWatchI18n;
    const item = doc.getElementById('chartShareLink');
    const note = doc.getElementById('chartShareLinkNote');
    const dialog = doc.getElementById('chartShareDialog');
    if (!item || !dialog) return null;
    const $ = id => doc.getElementById(id);
    const form = $('chartShareForm');
    const error = $('chartShareError');
    const create = $('chartShareCreate');
    let eligible = null;
    let checking = null;

    const csrf = () => {
      const value = doc.querySelector('meta[name="_csrf"]')?.content;
      const header = doc.querySelector('meta[name="_csrf_header"]')?.content;
      return value && header ? {[header]: value} : {};
    };

    function setAvailability() {
      const replaying = options.inReplay();
      const blocked = replaying || eligible === false;
      item.disabled = blocked;
      item.setAttribute('aria-disabled', String(blocked));
      note.hidden = !blocked;
      note.textContent = replaying ? i18n.t('replay.notAvailable') : eligible === false ? i18n.t('share.usOnly') : '';
    }

    // Asked once per page when the menu first opens: the symbol's listing can be stored only after the page loaded.
    function checkEligibility() {
      if (eligible !== null || checking) return checking;
      checking = root.fetch(`/api/chart-shares/eligibility?symbol=${encodeURIComponent(options.symbol)}`, {credentials: 'same-origin'})
        .then(response => (response.ok ? response.json() : null))
        .then(body => { eligible = body ? body.eligible === true : null; })
        .catch(() => { eligible = null; })
        .finally(() => { checking = null; setAvailability(); });
      return checking;
    }

    options.menu?.addEventListener('toggle', () => {
      if (!options.menu.open) return;
      setAvailability();
      void checkEligibility();
    });

    // The charts being shared: every chart of a layout of two or three, else the page's chart.
    function charts() {
      const layout = options.layout?.();
      return layout ? layout.slots.map(slot => slot.chart).filter(Boolean) : [options.chart];
    }

    function counts() {
      const drawings = charts().reduce((sum, chart) => sum + drawingIds(chart.drawingManager).length, 0);
      $('chartShareDrawingsLabel').textContent = i18n.t('share.dialog.drawings', Math.min(drawings, MAX_DRAWINGS));
      $('chartShareDrawings').disabled = drawings === 0;
      const indicators = charts().reduce((sum, chart) => sum + (chart.indicatorManager?.indicators?.length || 0), 0);
      $('chartShareIndicators').textContent = i18n.t('share.dialog.indicators', indicators);
    }

    function openDialog() {
      if (item.disabled) return;
      options.menu?.removeAttribute('open');
      $('chartShareSetup').hidden = false;
      $('chartShareResult').hidden = true;
      $('chartShareUrl').value = '';
      $('chartShareCopied').textContent = '';
      error.textContent = '';
      create.disabled = false;
      counts();
      dialog.showModal();
      $('chartShareTitle').focus();
    }

    function close() {
      // The link is shown once: closing forgets it.
      $('chartShareUrl').value = '';
      dialog.close();
    }

    async function submit(event) {
      event.preventDefault();
      if (create.disabled) return;
      create.disabled = true;
      error.textContent = '';
      const chart = options.chart;
      const manager = chart.drawingManager;
      const include = $('chartShareDrawings').checked;
      const layout = options.layout?.() || null;
      // The server reads the saved layouts and drawings, so what is on screen must be saved first.
      const saves = await Promise.all(charts().map(async item => {
        const layoutSaved = item.indicatorManager ? await item.indicatorManager.saveLayout() : true;
        const drawingsSaved = !include || !item.drawingManager ? {status: 'saved'} : await item.drawingManager.persist();
        // "conflict": another device changed a drawing and the server's copy won; it is still stored, so it can be shared.
        return layoutSaved && (!drawingsSaved || ['saved', 'conflict'].includes(drawingsSaved.status));
      }));
      if (saves.includes(false)) {
        error.textContent = i18n.t('share.dialog.saveFailed');
        create.disabled = false;
        return;
      }
      // At most 200 drawings in all, taken chart by chart.
      let room = MAX_DRAWINGS;
      const picked = item => {
        const ids = include && item ? drawingIds(item.drawingManager).slice(0, room) : [];
        room -= ids.length;
        return ids;
      };
      const body = requestBody({
        expiresInDays: $('chartShareExpiry').value,
        title: $('chartShareTitle').value,
        note: $('chartShareNote').value,
        byline: $('chartShareByline').value,
        symbol: options.symbol,
        interval: options.interval(),
        visibleRange: chart.indicatorManager?.visibleTimes?.() || null,
        drawingIds: layout ? [] : picked(chart),
        layout: layout && {kind: layout.kind, links: layout.links, slots: layout.slots.map(slot => ({
          scope: slot.scope, symbol: slot.symbol, interval: slot.interval,
          visibleRange: slot.chart?.indicatorManager?.visibleTimes?.() || null, drawingIds: picked(slot.chart)
        }))}
      });
      let response;
      try {
        response = await root.fetch('/api/chart-shares', {
          method: 'POST',
          credentials: 'same-origin',
          headers: {'Content-Type': 'application/json', ...csrf()},
          body: JSON.stringify(body)
        });
      } catch (failure) {
        error.textContent = i18n.t('share.dialog.failed');
        create.disabled = false;
        return;
      }
      const answer = await response.json().catch(() => ({}));
      if (response.status !== 201 || !answer.url) {
        error.textContent = answer.error || i18n.t('share.dialog.failed');
        create.disabled = false;
        return;
      }
      $('chartShareSetup').hidden = true;
      $('chartShareResult').hidden = false;
      const url = $('chartShareUrl');
      url.value = new URL(answer.url, root.location.origin).href;
      $('chartShareExpiresAt').textContent = i18n.t('share.dialog.expiresAt',
        i18n.date(new Date(answer.expiresAt), {year: 'numeric', month: 'short', day: 'numeric'}));
      url.focus();
      url.select();
    }

    async function copyLink() {
      const url = $('chartShareUrl');
      const done = $('chartShareCopied');
      try {
        await root.navigator.clipboard.writeText(url.value);
        done.textContent = i18n.t('share.dialog.linkCopied');
      } catch (failure) {
        url.focus();
        url.select();
        done.textContent = i18n.t('share.dialog.copyManually');
      }
    }

    item.addEventListener('click', openDialog);
    form.addEventListener('submit', submit);
    $('chartShareCancel').addEventListener('click', close);
    $('chartShareDone').addEventListener('click', close);
    $('chartShareCopyLink').addEventListener('click', copyLink);
    dialog.addEventListener('close', () => { $('chartShareUrl').value = ''; });
    setAvailability();
    return {setAvailability};
  }

  const api = {attach, requestBody, drawingIds, MAX_DRAWINGS};
  if (typeof module !== 'undefined' && module.exports) module.exports = api;
  else root.StockWatchShareDialog = api;
})(typeof window === 'undefined' ? globalThis : window);
