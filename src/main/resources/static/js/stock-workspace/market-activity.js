// Congressional and insider trades on the stock page: following them and their history dialogs.
// Functions only: the page's state and start-up code are in ../stock-workspace.js, which loads last.

  async function configureCongressionalActivity(instrumentType) {
    const panel = document.getElementById('congressionalActivityPanel');
    congressionalActivityEligible = instrumentType === 'EQUITY';
    panel.hidden = !congressionalActivityEligible;
    if (!congressionalActivityEligible) return;
    await loadCongressionalActivityState();
  }

  // The header names the company and its exchange; metadata without a real name repeats the symbol, so skip it.
  function showInstrumentIdentity(meta) {
    const name = String(meta.name || '').trim();
    const companyName = document.getElementById('companyNameDisplay');
    companyName.textContent = name && name.toUpperCase() !== String(meta.symbol || '').toUpperCase() ? name : '';
    const exchange = String(meta.exchange || '').trim();
    const exchangeDisplay = document.getElementById('exchangeDisplay');
    // Providers name the same market differently (NASDAQ, NasdaqGS, NasdaqGM); show one name for it.
    exchangeDisplay.textContent = /^nasdaq/i.test(exchange || '') ? 'NASDAQ' : (/^nyse/i.test(exchange || '') ? 'NYSE' : exchange);
    exchangeDisplay.hidden = !exchange;
  }

  function updateTickerAlertsEligibility(instrumentType) {
    const isEligible = instrumentType === 'EQUITY';
    const notice = document.getElementById('tickerAlertsEligibilityNotice');
    notice.hidden = isEligible;
    document.getElementById('tickerAlertsWorkspaceTab').dataset.instrumentEligible = String(isEligible);
  }

  async function loadCongressionalActivityState() {
    const status = document.getElementById('congressionalActivityStatus');
    setCongressionalControlsDisabled(true);
    try {
      const response = await fetch(`/api/congressional-activity/${encodedTicker}/state`);
      const state = await response.json().catch(() => ({}));
      if (!response.ok) throw new Error(state.error || i18n.t('sw.congressUnavailable'));
      applyCongressionalActivityState(state);
    } catch (error) {
      status.textContent = error.message || i18n.t('sw.congressUnavailable');
      console.warn('Congressional activity state failed', error);
    } finally {
      setCongressionalControlsDisabled(false);
    }
  }

  function applyCongressionalActivityState(state) {
    congressionalFollowing = Boolean(state.following);
    const followButton = document.getElementById('followCongressionalActivityBtn');
    followButton.setAttribute('aria-pressed', String(congressionalFollowing));
    followButton.classList.toggle('following', congressionalFollowing);
    followButton.textContent = i18n.t(congressionalFollowing ? 'sw.congressStopFollowing' : 'sw.congressFollow');
    const status = document.getElementById('congressionalActivityStatus');
    status.textContent = state.baselinePending
            ? i18n.t('sw.preparingActivityAlerts')
            : i18n.t('sw.congressFollowedCount', state.followedStocks, state.maximumFollowedStocks);
    if (state.relevanceNotice) {
      document.getElementById('congressionalRelevanceNotice').textContent = state.relevanceNotice;
    }
    if (state.alertBaselineNotice) {
      document.getElementById('congressionalBaselineNotice').textContent = state.alertBaselineNotice;
    }
  }

  function setCongressionalControlsDisabled(disabled) {
    congressionalActivityBusy = disabled;
    document.getElementById('followCongressionalActivityBtn').disabled = disabled;
    document.getElementById('showCongressionalHistoryBtn').disabled = disabled;
  }

  async function configureInsiderActivity(instrumentType) {
    const panel = document.getElementById('insiderActivityPanel');
    insiderActivityEligible = instrumentType === 'EQUITY';
    panel.hidden = !insiderActivityEligible;
    if (!insiderActivityEligible) return;
    await loadInsiderActivityState();
  }

  async function loadInsiderActivityState() {
    const status = document.getElementById('insiderActivityStatus');
    setInsiderControlsDisabled(true);
    try {
      const response = await fetch(`/api/insider-activity/${encodedTicker}/state`);
      const state = await response.json().catch(() => ({}));
      if (!response.ok) throw new Error(state.error || i18n.t('sw.insiderUnavailable'));
      applyInsiderActivityState(state);
    } catch (error) {
      status.textContent = error.message || i18n.t('sw.insiderUnavailable');
      console.warn('Insider activity state failed', error);
    } finally {
      setInsiderControlsDisabled(false);
    }
  }

  function applyInsiderActivityState(state) {
    insiderFollowing = Boolean(state.following);
    const followButton = document.getElementById('followInsiderActivityBtn');
    followButton.setAttribute('aria-pressed', String(insiderFollowing));
    followButton.classList.toggle('following', insiderFollowing);
    followButton.textContent = i18n.t(insiderFollowing ? 'sw.insiderStopFollowing' : 'sw.insiderFollow');
    document.getElementById('insiderActivityStatus').textContent = state.baselinePending
            ? i18n.t('sw.preparingActivityAlerts')
            : (state.followedStocks == null ? document.getElementById('insiderActivityStatus').textContent
                : i18n.t('sw.insiderFollowedCount', state.followedStocks, state.maximumFollowedStocks));
  }

  async function toggleCongressionalActivityFollow() {
    if (!congressionalActivityEligible || congressionalActivityBusy) return;
    const desiredState = !congressionalFollowing;
    const status = document.getElementById('congressionalActivityStatus');
    setCongressionalControlsDisabled(true);
    status.textContent = i18n.t(desiredState ? 'sw.congressEnabling' : 'sw.congressStopping');
    try {
      const selection = desiredState ? await window.StockWatchLists.choose(decodeURIComponent(encodedTicker), { signalTypes: ['CONGRESS'] }) : {};
      if (selection === null) { status.textContent = i18n.t('sw.followCancelled'); return; }
      const response = await fetch(`/api/congressional-activity/${encodedTicker}/subscription`, {
        method: 'PUT',
        headers: secureJsonHeaders(),
        body: JSON.stringify({ active: desiredState, ...selection })
      });
      const state = await response.json().catch(() => ({}));
      if (!response.ok) throw new Error(state.error || i18n.t('sw.followChangeFailed'));
      applyCongressionalActivityState(state);
    } catch (error) {
      status.textContent = error.message || i18n.t('sw.followChangeFailed');
      console.warn('Congressional activity follow update failed', error);
    } finally {
      setCongressionalControlsDisabled(false);
    }
  }

  async function toggleInsiderActivityFollow() {
    if (!insiderActivityEligible || insiderActivityBusy) return;
    const desiredState = !insiderFollowing;
    const status = document.getElementById('insiderActivityStatus');
    setInsiderControlsDisabled(true);
    status.textContent = i18n.t(desiredState ? 'sw.insiderEnabling' : 'sw.insiderStopping');
    try {
      const selection = desiredState ? await window.StockWatchLists.choose(decodeURIComponent(encodedTicker), { signalTypes: ['INSIDER'] }) : {};
      if (selection === null) { status.textContent = i18n.t('sw.followCancelled'); return; }
      const response = await fetch(`/api/insider-activity/${encodedTicker}/subscription`, {
        method: 'PUT',
        headers: secureJsonHeaders(),
        body: JSON.stringify({ active: desiredState, ...selection })
      });
      const state = await response.json().catch(() => ({}));
      if (!response.ok) throw new Error(state.error || i18n.t('sw.followChangeFailed'));
      applyInsiderActivityState(state);
    } catch (error) {
      status.textContent = error.message || i18n.t('sw.followChangeFailed');
      console.warn('Insider activity follow update failed', error);
    } finally {
      setInsiderControlsDisabled(false);
    }
  }

  function setInsiderControlsDisabled(disabled) {
    insiderActivityBusy = disabled;
    document.getElementById('followInsiderActivityBtn').disabled = disabled;
    document.getElementById('showInsiderHistoryBtn').disabled = disabled;
  }

  async function showInsiderHistory() {
    if (!insiderActivityEligible || insiderActivityBusy) return;
    const dialog = document.getElementById('insiderHistoryDialog');
    const status = document.getElementById('insiderHistoryStatus');
    const rows = document.getElementById('insiderHistoryRows');
    const empty = document.getElementById('insiderHistoryEmpty');
    rows.replaceChildren();
    empty.hidden = true;
    status.textContent = i18n.t('sw.insider.loading');
    if (!dialog.open) dialog.showModal();
    setInsiderControlsDisabled(true);
    let hasCachedTrades = false;
    try {
      const cacheResponse = await fetch(`/api/insider-activity/${encodedTicker}/history`);
      const cachedHistory = await cacheResponse.json().catch(() => ({}));
      if (!cacheResponse.ok) {
        throw new Error(cachedHistory.error || i18n.t('sw.insider.loadFailed'));
      }
      renderInsiderHistory(cachedHistory);
      applyInsiderActivityState(cachedHistory);
      hasCachedTrades = Array.isArray(cachedHistory.trades) && cachedHistory.trades.length > 0;
      status.textContent = hasCachedTrades
              ? i18n.t('sw.insider.checkingNew')
              : i18n.t('sw.insider.checkingLatest');

      const refreshResponse = await fetch(
              `/api/insider-activity/${encodedTicker}/history/refresh`,
              {
                method: 'POST',
                headers: secureJsonHeaders()
              });
      const refreshedHistory = await refreshResponse.json().catch(() => ({}));
      // A reply without a trades list is a failed refresh too: never render it over the stored filings.
      if (!refreshResponse.ok || !Array.isArray(refreshedHistory.trades)) {
        throw new Error(refreshedHistory.error || i18n.t('sw.insider.newRowsFailed'));
      }
      renderInsiderHistory(refreshedHistory);
      applyInsiderActivityState(refreshedHistory);
    } catch (error) {
      // Stored filings stay on screen when only the refresh failed; say so instead of reporting a failed load.
      status.textContent = document.querySelector('#insiderHistoryRows tr') ? i18n.t('sw.insider.cache.STALE') : i18n.t('sw.insider.historyFailed');
      status.dataset.state = 'unavailable';
      if (!hasCachedTrades) {
        empty.hidden = false;
        empty.textContent = i18n.t('sw.insider.noHistory');
      }
      console.warn('Insider activity history failed', error);
    } finally {
      setInsiderControlsDisabled(false);
    }
  }

  function renderInsiderHistory(history) {
    const trades = Array.isArray(history.trades) ? history.trades : [];
    document.getElementById('insiderHistoryStatus').removeAttribute('data-state');
    const empty = document.getElementById('insiderHistoryEmpty');
    empty.textContent = i18n.t('sw.insider.noneInWindow');
    document.getElementById('insiderHistoryRows')
            .replaceChildren(...trades.map(createInsiderHistoryRow));
    empty.hidden = trades.length > 0;
    const cacheLabel = ['CACHE', 'REFRESHED', 'STALE'].includes(history.refreshStatus)
            ? i18n.t(`sw.insider.cache.${history.refreshStatus}`)
            : i18n.t('sw.insider.loaded');
    const cachedDate = history.cachedAt ? ` · ${i18n.t('sw.profile.updated', formatDateTime(history.cachedAt))}` : '';
    document.getElementById('insiderHistoryStatus').textContent = cacheLabel + cachedDate;
    document.getElementById('insiderHistoryWindow').textContent = i18n.t('sw.insider.window',
            formatCongressionalDate(history.windowStart), formatCongressionalDate(history.windowEnd));
    document.getElementById('insiderHistoryDisclaimer').textContent =
            `${history.returnMethodology || ''} ${history.alertBaselineNotice || ''}`.trim();
  }

  function createInsiderHistoryRow(trade) {
    const row = document.createElement('tr');
    const detailUrl = activityHistoryDetailUrl(trade, 'insider');
    row.append(
            historyCell(i18n.t('sw.col.insider'), trade.insiderName, trade.ownerRole || i18n.t('sw.insider.roleMissing')),
            historyActivityCell(trade),
            historyCell(
                    i18n.t('sw.col.sharesPrice'),
                    formatInsiderShares(trade.shares),
                    trade.transactionPrice == null
                            ? i18n.t('sw.insider.priceMissing')
                            : i18n.t('sw.insider.atPrice', formatInsiderMoney(trade.transactionPrice))),
            historyCell(i18n.t('sw.col.tradeValue'), formatInsiderMoney(trade.transactionValue)),
            // The "filing date shown" caveat is a footnote under the table (Effective date*), not repeated in every row.
            historyCell(i18n.t('sw.col.effectiveDate'), formatCongressionalDate(trade.transactionDate)),
            historyCell(i18n.t('sw.col.filed'), formatCongressionalDate(trade.filingDate)),
            insiderReturnCell(trade),
            historySourceCell(trade, detailUrl)
    );
    makeActivityHistoryRowInteractive(row, detailUrl, trade.insiderName);
    return row;
  }

  function insiderReturnCell(trade) {
    const cell = document.createElement('td');
    cell.dataset.label = i18n.t('sw.col.directionalReturn');
    if (trade.returnPercent == null) {
      const unavailable = document.createElement('span');
      unavailable.className = 'insider-return unavailable';
      unavailable.textContent = i18n.t('sw.insider.awaitingPrices');
      cell.append(unavailable);
      return cell;
    }
    const value = Number(trade.returnPercent);
    const label = document.createElement('strong');
    label.className = `insider-return ${value > 0 ? 'positive' : (value < 0 ? 'negative' : '')}`;
    label.textContent = `${value >= 0 ? '+' : ''}${i18n.number(value, 2)}%`;
    cell.append(label);
    if (trade.returnAsOf) {
      const asOf = document.createElement('span');
      asOf.textContent = i18n.t('sw.insider.returnWindow', formatCongressionalDate(trade.transactionDate), formatCongressionalDate(trade.returnAsOf));
      cell.append(asOf);
    }
    return cell;
  }

  function formatInsiderShares(value) {
    if (value == null) return i18n.t('sw.insider.sharesMissing');
    return i18n.plural('sw.insider.shares', Number(value), new Intl.NumberFormat(i18n.tag, {maximumFractionDigits: 2}).format(Number(value)));
  }

  function formatInsiderMoney(value) {
    if (value == null) return i18n.t('sw.unavailableCap');
    return new Intl.NumberFormat(i18n.tag, {
      style: 'currency',
      currency: chartView.currency || 'USD',
      maximumFractionDigits: 2
    }).format(Number(value));
  }

  async function showCongressionalHistory() {
    if (!congressionalActivityEligible || congressionalActivityBusy) return;
    const dialog = document.getElementById('congressionalHistoryDialog');
    const status = document.getElementById('congressionalHistoryStatus');
    const rows = document.getElementById('congressionalHistoryRows');
    const empty = document.getElementById('congressionalHistoryEmpty');
    rows.replaceChildren();
    empty.hidden = true;
    status.textContent = i18n.t('sw.congress.loading');
    if (!dialog.open) dialog.showModal();
    setCongressionalControlsDisabled(true);
    try {
      const response = await fetch(`/api/congressional-activity/${encodedTicker}/history`);
      const history = await response.json().catch(() => ({}));
      if (!response.ok) throw new Error(history.error || i18n.t('sw.congress.historyFailed'));
      renderCongressionalHistory(history);
      applyCongressionalActivityState(history);
    } catch (error) {
      status.textContent = i18n.t('sw.congress.historyFailed');
      console.warn('Congressional activity history failed', error);
    } finally {
      setCongressionalControlsDisabled(false);
    }
  }

  function renderCongressionalHistory(history) {
    const rows = document.getElementById('congressionalHistoryRows');
    const empty = document.getElementById('congressionalHistoryEmpty');
    const trades = Array.isArray(history.trades) ? history.trades : [];
    rows.replaceChildren(...trades.map(createCongressionalHistoryRow));
    empty.hidden = trades.length > 0;

    const cacheLabel = ['CACHE', 'REFRESHED', 'REFRESHING', 'COOLDOWN', 'STALE'].includes(history.cacheStatus)
            ? i18n.t(`sw.congress.cache.${history.cacheStatus}`)
            : i18n.t('sw.congress.loaded');
    const cachedDate = history.cachedAt ? ` · ${i18n.t('sw.profile.updated', formatDateTime(history.cachedAt))}` : '';
    document.getElementById('congressionalHistoryStatus').textContent = cacheLabel + cachedDate;
    document.getElementById('congressionalHistoryWindow').textContent =
            history.relevanceNotice || i18n.plural('sw.congress.window', history.historyDays || 365, history.historyDays || 365);
    if (history.attribution?.disclaimer) {
      document.getElementById('congressionalHistoryDisclaimer').textContent =
              `${history.attribution.disclaimer} ${history.alertBaselineNotice || ''}`.trim();
    }
  }

  function createCongressionalHistoryRow(trade) {
    const row = document.createElement('tr');
    const detailUrl = activityHistoryDetailUrl(trade, 'congressional');
    row.append(
            historyCell(i18n.t('sw.col.member'), trade.memberName, trade.chamber),
            historyActivityCell(trade),
            historyCell(i18n.t('sw.col.reportedValue'), trade.amountRange),
            historyCell(i18n.t('sw.col.transactionDate'), formatCongressionalDate(trade.transactionDate)),
            historyCell(i18n.t('sw.col.disclosureDate'), formatCongressionalDate(trade.disclosureDate)),
            historySourceCell(trade, detailUrl)
    );
    makeActivityHistoryRowInteractive(row, detailUrl, trade.memberName);
    return row;
  }

  function activityHistoryDetailUrl(trade, source) {
    if (trade?.notificationId != null) {
      return `/activity-signals/${source}/${encodeURIComponent(trade.notificationId)}`;
    }
    if (trade?.id != null) {
      return `/activity-signals/${source}/trades/${encodeURIComponent(trade.id)}`;
    }
    return null;
  }

  function makeActivityHistoryRowInteractive(row, detailUrl, actorName) {
    if (!detailUrl) return;
    row.classList.add('activity-history-row-link');
    // Mouse users can click anywhere in the row; keyboard and screen-reader users get the row's own "View signal" link,
    // so the row is not a second link wrapped around the real ones.
    const navigate = () => window.requestStockWatchNavigation(detailUrl);
    row.addEventListener('click', event => {
      if (event.target.closest('a, button')) return;
      navigate();
    });
  }

  function historyCell(label, primary, secondary) {
    const cell = document.createElement('td');
    cell.dataset.label = label;
    const strong = document.createElement('strong');
    strong.textContent = primary || i18n.t('sw.unavailableCap');
    cell.append(strong);
    if (secondary) {
      const detail = document.createElement('span');
      detail.textContent = secondary;
      cell.append(detail);
    }
    return cell;
  }

  function historyActivityCell(trade) {
    const cell = document.createElement('td');
    cell.dataset.label = i18n.t('sw.col.activity');
    const badge = document.createElement('span');
    badge.className = `congressional-history-type ${trade.transactionType === 'PURCHASE' ? 'purchase' : 'sale'}`;
    badge.textContent = trade.transactionTypeLabel || trade.transactionType || i18n.t('sw.col.activity');
    cell.append(badge);
    return cell;
  }

  function historySourceCell(trade, detailUrl) {
    const cell = document.createElement('td');
    cell.dataset.label = i18n.t('sw.col.filing');
    if (detailUrl) {
      const signalLink = document.createElement('a');
      signalLink.href = detailUrl;
      signalLink.className = 'history-signal-detail-link';
      signalLink.textContent = i18n.t('sw.viewSignal');
      cell.append(signalLink);
    }
    const sourceUrl = trade?.sourceUrl;
    if (typeof sourceUrl === 'string' && /^https?:\/\//i.test(sourceUrl)) {
      const link = document.createElement('a');
      link.href = sourceUrl;
      link.target = '_blank';
      link.rel = 'noopener noreferrer';
      link.textContent = i18n.t('sw.officialFiling');
      cell.append(link);
    } else if (!detailUrl) {
      cell.textContent = i18n.t('sw.unavailableCap');
    }
    return cell;
  }

  function formatCongressionalDate(value) {
    if (!value) return i18n.t('sw.unavailableCap');
    const date = new Date(`${value}T00:00:00Z`);
    if (Number.isNaN(date.getTime())) return value;
    return new Intl.DateTimeFormat(i18n.tag, {
      day: '2-digit',
      month: 'short',
      year: 'numeric',
      timeZone: 'UTC'
    }).format(date);
  }

  function formatDateTime(value) {
    const date = new Date(value);
    if (Number.isNaN(date.getTime())) return value;
    return new Intl.DateTimeFormat(i18n.tag, {
      day: '2-digit',
      month: 'short',
      year: 'numeric',
      hour: '2-digit',
      minute: '2-digit'
    }).format(date);
  }
