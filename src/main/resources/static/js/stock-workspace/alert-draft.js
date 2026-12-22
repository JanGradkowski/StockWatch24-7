// The stock page's alert switches: the unsaved draft, saving it and the leave-page prompt.
// Functions only: the page's state and start-up code are in ../stock-workspace.js, which loads last.

  async function loadAlertState() {
    const status = document.getElementById('alertStatus');
    try {
      const response = await fetch(`/api/alerts/${encodedTicker}`);
      if (!response.ok) throw new Error("Alert state request failed");
      const state = await response.json();
      hydrateAlertDraft(state);

    } catch (err) {
      alertStateLoaded = false;
      updateAlertDraftUi();
      updateTechnicalFollowAllButton();
      status.innerText = i18n.t('sw.alertsUnavailable');
      console.warn("Alert state failed", err);
    }
  }

  function outlookFollowInputs() {
    return Array.from(document.querySelectorAll('[data-outlook-follow-interval]'));
  }

  function setOutlookFollowInputsDisabled(disabled) {
    outlookFollowInputs().forEach(input => {
      input.disabled = disabled;
    });
  }

  function hydrateOutlookFollowState(state) {
    outlookFollowInputs().forEach(input => {
      input.checked = Boolean(state.intervals?.[input.dataset.outlookFollowInterval]);
      input.dataset.persisted = String(input.checked);
      if (!input.dataset.listenerBound) {
        input.addEventListener('change', updateAlertDraftUi);
        input.dataset.listenerBound = 'true';
      }
    });
    outlookFollowStateLoaded = true;
    updateAlertDraftUi();
  }

  async function loadOutlookFollowState() {
    const status = document.getElementById('outlookFollowStatus');
    try {
      const response = await fetch(`/api/stocks/${encodedTicker}/technical-outlook/subscriptions`);
      if (!response.ok) throw new Error('Outlook follow state request failed');
      const state = await response.json();
      hydrateOutlookFollowState(state);
      setOutlookFollowInputsDisabled(technicalFollowAllBusy);
      status.textContent = i18n.t('sw.outlookAlertsReady');
    } catch (error) {
      outlookFollowStateLoaded = false;
      status.textContent = i18n.t('sw.outlookAlertsUnavailable');
      outlookFollowInputs().forEach(input => input.disabled = true);
      updateTechnicalFollowAllButton();
      console.warn('Outlook follow state failed', error);
    }
  }

  function alertInputs() {
    return Array.from(document.querySelectorAll('[data-alert-interval][data-alert-signal]'));
  }

  function alertControlKey(input) {
    return `${input.dataset.alertFamily || 'CANDLESTICK'}|${input.dataset.alertInterval}|${input.dataset.alertSignal}`;
  }

  function alertStateValue(state, input) {
    const family = input.dataset.alertFamily || 'CANDLESTICK';
    const interval = input.dataset.alertInterval;
    const signal = input.dataset.alertSignal;
    const legacyChecked = family === 'CANDLESTICK' ? state.intervals?.[interval]?.[signal] : false;
    return Boolean(state.families?.[family]?.[interval]?.[signal] ?? legacyChecked);
  }

  function hydrateAlertDraft(state) {
    persistedAlertState.clear();
    alertInputs().forEach(input => {
      const checked = alertStateValue(state, input);
      input.checked = checked;
      persistedAlertState.set(alertControlKey(input), checked);
      if (!input.dataset.listenerBound) {
        input.addEventListener('change', updateAlertDraftUi);
        input.dataset.listenerBound = 'true';
      }
    });
    trackedAlertSummary = i18n.t('sw.trackedStocks', state.trackedStocks, state.maxTrackedStocks);
    document.getElementById('alertStatus').innerText = trackedAlertSummary;
    alertStateLoaded = true;
    updateAlertDraftUi();
    updateTechnicalFollowAllButton();
  }

  function changedAlertInputs() {
    if (!alertStateLoaded) return [];
    return alertInputs().filter(input =>
            persistedAlertState.get(alertControlKey(input)) !== input.checked);
  }

  function changedOutlookInputs() {
    if (!outlookFollowStateLoaded) return [];
    return outlookFollowInputs().filter(input => (input.dataset.persisted === 'true') !== input.checked);
  }

  function hasUnappliedAlertChanges() {
    return changedAlertInputs().length + changedOutlookInputs().length > 0;
  }

  // The overview's "You follow" chips: what is saved for this stock (not the unapplied draft), one chip per
  // family with the intervals followed in either direction.
  function renderFollowSummary(changedCount) {
    const list = document.querySelector('[data-follow-summary]');
    if (!list) return;
    const FOLLOW_SUMMARY_FAMILIES = ['CANDLESTICK', 'ELLIOTT_WAVE', 'HARMONIC_FORMATION'];
    const FOLLOW_SUMMARY_INTERVALS = ['DAILY', 'WEEKLY', 'MONTHLY'];
    const note = document.querySelector('[data-follow-summary-note]');
    if (!alertStateLoaded) {
      list.replaceChildren(followSummaryChip(i18n.t('sw.alertsUnavailable'), null, false));
      note.hidden = true;
      return;
    }
    const savedIntervals = family => FOLLOW_SUMMARY_INTERVALS.filter(interval => alertInputs().some(input =>
            (input.dataset.alertFamily || 'CANDLESTICK') === family && input.dataset.alertInterval === interval
            && persistedAlertState.get(alertControlKey(input))));
    const rows = FOLLOW_SUMMARY_FAMILIES.map(family => [family, savedIntervals(family)]);
    if (outlookFollowStateLoaded) {
      rows.push(['OUTLOOK', FOLLOW_SUMMARY_INTERVALS.filter(interval => outlookFollowInputs().some(input =>
              input.dataset.outlookFollowInterval === interval && input.dataset.persisted === 'true'))]);
    }
    list.replaceChildren(...rows.map(([family, intervals]) => {
      const name = i18n.t(`stockOverview.family.${family}`);
      const shortText = intervals.length
              ? intervals.map(interval => i18n.t(`stockOverview.short.${interval}`)).join(' ')
              : i18n.t('stockOverview.off');
      const spokenText = intervals.length
              ? intervals.map(interval => i18n.t(`interval.${interval}`)).join(', ')
              : i18n.t('stockOverview.notFollowed');
      return followSummaryChip(`${name} · ${shortText}`, i18n.t('stockOverview.followAria', name, spokenText),
              intervals.length > 0);
    }));
    note.textContent = i18n.t('stockOverview.unapplied');
    note.hidden = changedCount === 0;
  }

  function followSummaryChip(text, spokenText, followed) {
    const chip = document.createElement('li');
    chip.className = `stock-follow-chip${followed ? ' is-followed' : ''}`;
    if (!spokenText) {
      chip.textContent = text;
      return chip;
    }
    const visible = document.createElement('span');
    visible.setAttribute('aria-hidden', 'true');
    visible.textContent = text;
    const spoken = document.createElement('span');
    spoken.className = 'visually-hidden';
    spoken.textContent = spokenText;
    chip.append(visible, spoken);
    return chip;
  }

  function updateAlertDraftUi() {
    const changedCount = changedAlertInputs().length + changedOutlookInputs().length;
    renderFollowSummary(changedCount);
    const applyButton = document.getElementById('applyAlertChangesBtn');
    const draftStatus = document.getElementById('alertDraftStatus');
    const alertPanel = document.querySelector('.alert-panel');
    if (outlookFollowStateLoaded) document.getElementById('outlookFollowStatus').textContent = changedOutlookInputs().length
            ? i18n.t('sw.outlookChanged') : i18n.t('sw.outlookAlertsReady');

    applyButton.disabled = !alertStateLoaded || alertSaveInProgress
            || technicalFollowAllBusy || changedCount === 0;
    alertPanel.classList.toggle('has-unapplied-changes', changedCount > 0);
    setAlertBeforeUnloadGuard(!pageExitAllowed && changedCount > 0);
    if (alertSaveInProgress) {
      applyButton.textContent = i18n.t('sw.applying');
      draftStatus.textContent = i18n.t('sw.savingChanges');
      updateTechnicalFollowAllButton();
      return;
    }
    applyButton.textContent = i18n.t('watchlistPicker.apply');
    draftStatus.textContent = changedCount === 0
            ? i18n.t('sw.noUnapplied')
            : i18n.plural('sw.unappliedChanges', changedCount, changedCount);
    updateTechnicalFollowAllButton();
  }

  function setAlertInputsDisabled(disabled) {
    alertInputs().forEach(input => {
      input.disabled = disabled;
    });
  }

  function alertChangePayload(input) {
    return {
      interval: input.dataset.alertInterval,
      signal: input.dataset.alertSignal,
      patternFamily: input.dataset.alertFamily || 'CANDLESTICK',
      active: input.checked
    };
  }

  function persistAlertDraft() {
    if (alertSavePromise) return alertSavePromise;
    alertSavePromise = performAlertDraftSave().finally(() => {
      alertSavePromise = null;
    });
    return alertSavePromise;
  }

  async function performAlertDraftSave() {
    const changedInputs = changedAlertInputs();
    const outlookInputs = changedOutlookInputs();
    if (changedInputs.length === 0 && outlookInputs.length === 0) return true;

    const status = document.getElementById('alertStatus');
    alertSaveInProgress = true;
    setAlertInputsDisabled(true);
    setOutlookFollowInputsDisabled(true);
    status.innerText = i18n.t('sw.applyingAlertChanges');
    updateAlertDraftUi();

    try {
      const selection = [...changedInputs, ...outlookInputs].some(input => input.checked)
              ? await window.StockWatchLists.choose(decodeURIComponent(encodedTicker), { signalTypes: [...new Set([
                  ...changedInputs.filter(input => input.checked).map(input => input.dataset?.alertFamily || 'CANDLESTICK'),
                  ...outlookInputs.filter(input => input.checked).map(() => 'OUTLOOK')])] }) : {};
      if (selection === null) { status.textContent = i18n.t('sw.changesNotApplied'); return false; }
      const response = await fetch(`/api/alerts/${encodedTicker}`, {
        method: 'PUT',
        headers: secureJsonHeaders(),
        body: JSON.stringify({ changes: changedInputs.map(alertChangePayload),
          outlookChanges: outlookInputs.map(input => ({ interval: input.dataset.outlookFollowInterval, active: input.checked })),
          ...selection })
      });

      const payload = await response.json().catch(() => ({}));
      if (!response.ok) {
        status.innerText = payload.error || i18n.t('sw.applyFailed');
        return false;
      }

      hydrateAlertDraft(payload);
      if (payload.outlookState) hydrateOutlookFollowState(payload.outlookState);
      status.innerText = `${trackedAlertSummary} · ${i18n.t('sw.changesApplied')}`;
      return true;
    } catch (err) {
      status.innerText = i18n.t('sw.applyFailed');
      console.warn("Alert batch update failed", err);
      return false;
    } finally {
      alertSaveInProgress = false;
      setAlertInputsDisabled(technicalFollowAllBusy || !alertStateLoaded);
      setOutlookFollowInputsDisabled(technicalFollowAllBusy || !outlookFollowStateLoaded);
      updateAlertDraftUi();
    }
  }

  function hasAnyTechnicalFollow() {
    const patternFollowed = alertInputs().some(input => input.checked);
    const outlookFollowed = outlookFollowInputs().some(input => input.checked);
    return patternFollowed || outlookFollowed;
  }

  function updateTechnicalFollowAllButton() {
    const button = document.getElementById('toggleAllTechnicalMonitoringBtn');
    if (!button) return;
    const stateReady = alertStateLoaded && outlookFollowStateLoaded;
    const anyFollowed = stateReady && hasAnyTechnicalFollow();
    button.disabled = !stateReady || alertSaveInProgress
            || technicalFollowAllBusy;
    button.setAttribute('aria-pressed', String(anyFollowed));
    button.classList.toggle('following', anyFollowed);
    button.textContent = technicalFollowAllBusy
            ? i18n.t(anyFollowed ? 'sw.unfollowingAll' : 'sw.followingAll')
            : i18n.t(!stateReady ? 'sw.loadingFollowState' : (anyFollowed ? 'sw.unfollowAll' : 'sw.followAll'));
  }

  function toggleAllTechnicalMonitoring() {
    if (alertSaveInProgress || !alertStateLoaded || !outlookFollowStateLoaded) return;
    const followEverything = !hasAnyTechnicalFollow();
    [...alertInputs(), ...outlookFollowInputs()].forEach(input => { input.checked = followEverything; });
    updateAlertDraftUi();
  }

  function closeUnsavedAlertDialog() {
    const dialog = document.getElementById('unsavedAlertDialog');
    if (dialog.open) dialog.close();
    document.getElementById('unsavedAlertDialogStatus').textContent = '';
  }

  function requestGuardedNavigation(action) {
    if (!hasUnappliedAlertChanges()) {
      pageExitAllowed = true;
      setAlertBeforeUnloadGuard(false);
      action();
      return;
    }
    pendingNavigationAction = action;
    const dialog = document.getElementById('unsavedAlertDialog');
    document.getElementById('unsavedAlertDialogStatus').textContent = '';
    if (!dialog.open) dialog.showModal();
  }

  function continuePendingNavigation() {
    const action = pendingNavigationAction;
    pendingNavigationAction = null;
    closeUnsavedAlertDialog();
    if (!action) return;
    pageExitAllowed = true;
    setAlertBeforeUnloadGuard(false);
    action();
  }

  function keepEditingAlertDraft() {
    pendingNavigationAction = null;
    closeUnsavedAlertDialog();
  }

  async function saveAlertDraftAndLeave() {
    const saveButton = document.getElementById('saveAlertChangesBeforeLeaveBtn');
    const dialogStatus = document.getElementById('unsavedAlertDialogStatus');
    saveButton.disabled = true;
    saveButton.textContent = i18n.t('sw.saving');
    dialogStatus.textContent = i18n.t('sw.applyingYourChanges');
    const saved = await persistAlertDraft();
    saveButton.disabled = false;
    saveButton.textContent = i18n.t('sw.saveAndLeave');
    if (saved) {
      continuePendingNavigation();
      return;
    }
    dialogStatus.textContent = i18n.t('sw.saveFailedDraft');
  }


  function handleUnsavedAlertBeforeUnload(event) {
    if (pageExitAllowed || !hasUnappliedAlertChanges()) return;
    event.preventDefault();
    event.returnValue = '';
  }

  function setAlertBeforeUnloadGuard(enabled) {
    if (enabled === alertBeforeUnloadRegistered) return;
    if (enabled) {
      window.addEventListener('beforeunload', handleUnsavedAlertBeforeUnload);
    } else {
      window.removeEventListener('beforeunload', handleUnsavedAlertBeforeUnload);
    }
    alertBeforeUnloadRegistered = enabled;
  }

  function bindUnsavedAlertGuards() {
    document.getElementById('applyAlertChangesBtn').addEventListener('click', persistAlertDraft);
    document.getElementById('toggleAllTechnicalMonitoringBtn')
            .addEventListener('click', toggleAllTechnicalMonitoring);
    document.getElementById('keepEditingAlertsBtn').addEventListener('click', keepEditingAlertDraft);
    document.getElementById('discardAlertChangesBtn').addEventListener('click', continuePendingNavigation);
    document.getElementById('saveAlertChangesBeforeLeaveBtn').addEventListener('click', saveAlertDraftAndLeave);
    document.getElementById('unsavedAlertDialog').addEventListener('cancel', event => {
      event.preventDefault();
      keepEditingAlertDraft();
    });

    document.addEventListener('click', event => {
      if (pageExitAllowed || !hasUnappliedAlertChanges() || event.defaultPrevented
              || event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) {
        return;
      }
      const anchor = event.target instanceof Element ? event.target.closest('a[href]') : null;
      if (!anchor || anchor.target === '_blank' || anchor.hasAttribute('download')) return;
      const rawHref = anchor.getAttribute('href');
      if (!rawHref || rawHref.startsWith('#')) return;
      event.preventDefault();
      event.stopImmediatePropagation();
      requestGuardedNavigation(() => {
        if (anchor.hasAttribute('data-history-back')
                && typeof window.requestStockWatchHistoryBack === 'function') {
          window.requestStockWatchHistoryBack(anchor.href);
          return;
        }
        window.location.assign(anchor.href);
      });
    }, true);

    // Let local form handlers (including the watchlist picker) prevent submission
    // before deciding whether this form will actually navigate away from the page.
    document.addEventListener('submit', event => {
      if (pageExitAllowed || !hasUnappliedAlertChanges() || event.defaultPrevented) return;
      const form = event.target;
      const submitter = event.submitter;
      event.preventDefault();
      event.stopImmediatePropagation();
      requestGuardedNavigation(() => {
        if (submitter) {
          form.requestSubmit(submitter);
        } else {
          HTMLFormElement.prototype.submit.call(form);
        }
      });
    });

  }
