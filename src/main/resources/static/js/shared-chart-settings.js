// Settings → Shared charts (docs/charting-multichart-replay-sharing-plan.md §4.3, §5): the account's links without their
// tokens (a link is shown once, when it is made), how often each was opened, and turning one or all of them off.
(function (root) {
  'use strict';

  /** "active", "off" (turned off) or "expired", for a listed link at time `now` (ms). */
  function state(share, now = Date.now()) {
    if (share.revokedAt) return 'off';
    if (share.expiresAt && Date.parse(share.expiresAt) <= now) return 'expired';
    return 'active';
  }

  function start() {
    const doc = root.document;
    const list = doc.getElementById('sharedChartLinks');
    if (!list) return;
    const i18n = root.StockWatchI18n;
    const status = doc.getElementById('sharedChartLinksStatus');
    const revokeAll = doc.getElementById('revokeAllSharedCharts');
    const dialog = doc.getElementById('sharedChartRevokeDialog');
    const csrf = () => {
      const value = doc.querySelector('meta[name="_csrf"]')?.content;
      const header = doc.querySelector('meta[name="_csrf_header"]')?.content;
      return value && header ? {[header]: value} : {};
    };
    const day = iso => i18n.date(new Date(`${iso}T00:00:00Z`), {year: 'numeric', month: 'short', day: 'numeric', timeZone: 'UTC'});
    const moment = iso => i18n.date(new Date(iso), {year: 'numeric', month: 'short', day: 'numeric'});
    const el = (tag, className, text) => {
      const node = doc.createElement(tag);
      if (className) node.className = className;
      if (text !== undefined) node.textContent = text;
      return node;
    };

    /** Asks with the page's dialog; resolves to true when the owner confirms. */
    function confirmed(title, text, action) {
      doc.getElementById('sharedChartRevokeTitle').textContent = title;
      doc.getElementById('sharedChartRevokeText').textContent = text;
      doc.getElementById('sharedChartRevokeConfirm').textContent = action;
      dialog.returnValue = '';
      dialog.showModal();
      return new Promise(resolve => dialog.addEventListener('close', () => resolve(dialog.returnValue === 'confirm'), {once: true}));
    }

    function row(share) {
      const current = state(share);
      const item = el('article', `shared-link shared-link-${current}`);
      const text = el('div', 'shared-link-text');
      text.append(el('h3', 'shared-link-title', share.title || share.symbol));
      const facts = [share.symbol, i18n.t('share.settings.pricesUpTo', day(share.asOf)), i18n.t('share.settings.created', moment(share.createdAt))];
      text.append(el('p', 'shared-link-facts', facts.join(' · ')));
      const views = i18n.t('share.settings.views', share.viewCount || 0);
      const when = current === 'off' ? i18n.t('share.settings.turnedOff', moment(share.revokedAt))
        : current === 'expired' ? i18n.t('share.settings.expired', moment(share.expiresAt))
          : i18n.t('share.settings.expires', moment(share.expiresAt));
      const detail = el('p', 'shared-link-state');
      detail.append(el('span', `shared-link-badge shared-link-badge-${current}`, i18n.t(`share.settings.state.${current}`)), doc.createTextNode(` ${when} · ${views}`));
      text.append(detail);
      item.append(text);
      if (current === 'active') {
        const off = el('button', 'btn-secondary shared-link-turn-off', i18n.t('share.settings.turnOff'));
        off.type = 'button';
        off.setAttribute('aria-label', i18n.t('share.settings.turnOffNamed', share.title || share.symbol));
        off.addEventListener('click', async () => {
          if (!await confirmed(i18n.t('share.settings.turnOffTitle'), i18n.t('share.settings.turnOffText'), i18n.t('share.settings.turnOff'))) return;
          off.disabled = true;
          const response = await root.fetch(`/api/chart-shares/${encodeURIComponent(share.id)}`, {
            method: 'DELETE', credentials: 'same-origin', headers: csrf()
          }).catch(() => null);
          if (!response || (!response.ok && response.status !== 404)) {
            off.disabled = false;
            status.textContent = i18n.t('share.settings.failed');
            return;
          }
          status.textContent = i18n.t('share.settings.turnedOffOne');
          await load();
        });
        item.append(off);
      }
      return item;
    }

    async function load() {
      list.setAttribute('aria-busy', 'true');
      let shares = null;
      try {
        const response = await root.fetch('/api/chart-shares', {credentials: 'same-origin'});
        if (response.ok) shares = (await response.json()).shares;
      } catch (error) {
        shares = null;
      }
      list.setAttribute('aria-busy', 'false');
      if (!Array.isArray(shares)) {
        list.replaceChildren(el('p', 'settings-muted', i18n.t('share.settings.loadFailed')));
        revokeAll.disabled = true;
        return;
      }
      if (!shares.length) {
        list.replaceChildren(el('p', 'settings-muted shared-links-empty', i18n.t('share.settings.empty')));
        revokeAll.disabled = true;
        return;
      }
      list.replaceChildren(...shares.map(row));
      revokeAll.disabled = !shares.some(share => state(share) === 'active');
    }

    revokeAll.addEventListener('click', async () => {
      if (!await confirmed(i18n.t('share.settings.allTitle'), i18n.t('share.settings.allText'), i18n.t('share.settings.all'))) return;
      revokeAll.disabled = true;
      const response = await root.fetch('/api/chart-shares/revoke-all', {method: 'POST', credentials: 'same-origin', headers: csrf()})
        .catch(() => null);
      if (!response || !response.ok) {
        revokeAll.disabled = false;
        status.textContent = i18n.t('share.settings.failed');
        return;
      }
      const body = await response.json().catch(() => ({}));
      status.textContent = i18n.t('share.settings.turnedOffAll', body.revoked || 0);
      await load();
    });
    void load();
  }

  const api = {state};
  if (typeof module !== 'undefined' && module.exports) {
    module.exports = api;
  } else {
    root.StockWatchSharedChartSettings = api;
    if (root.document.readyState === 'loading') root.document.addEventListener('DOMContentLoaded', start);
    else start();
  }
})(typeof window === 'undefined' ? globalThis : window);
