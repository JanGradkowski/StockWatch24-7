// The market screener page (docs/market-screener-plan.md §6): pick one of your watchlists and a rule (an example, a
// quick filter or the rule of one of your custom alerts), run it on the server, and read the stocks that match on the
// latest daily close. Runs happen in the background; the page polls the run and changes only status text meanwhile.
(() => {
  'use strict';
  const i18n = window.StockWatchI18n;
  const text = window.StockWatchCustomAlerts;
  const root = document.querySelector('[data-screener]');
  if (!root || !i18n || !text) return;

  const el = text.element;
  const $ = selector => root.querySelector(selector);
  const nodes = {
    universe: $('[data-sc-universe]'), universeNote: $('[data-sc-universe-note]'),
    tabs: [...root.querySelectorAll('[data-sc-tab]')], panels: [...root.querySelectorAll('[data-sc-panel]')],
    presets: $('[data-sc-presets]'), quick: Object.fromEntries([...root.querySelectorAll('[data-sc-quick]')].map(node => [node.dataset.scQuick, node])),
    alert: $('[data-sc-alert]'), alertNote: $('[data-sc-alert-note]'), rule: $('[data-sc-rule]'), builderLink: $('[data-sc-builder-link]'),
    run: $('[data-sc-run]'), runHint: $('[data-sc-run-hint]'), quota: $('[data-sc-quota]'), status: $('[data-sc-status]'), announcer: $('[data-sc-announce]'),
    setupBody: $('[data-sc-setup-body]'), folded: $('[data-sc-folded]'), foldedText: $('[data-sc-folded-text]'), unfold: $('[data-sc-unfold]'),
    results: $('[data-sc-results]'), heading: $('#sc-results-heading'), dataLine: $('[data-sc-data-line]'),
    progress: $('[data-sc-progress]'), progressBar: $('[data-sc-progress-bar]'), progressText: $('[data-sc-progress-text]'), cancel: $('[data-sc-cancel]'),
    notices: $('[data-sc-notices]'), summary: $('[data-sc-summary]'), actions: $('[data-sc-actions]'), table: $('[data-sc-table]'), pager: $('[data-sc-pager]'),
    notChecked: $('[data-sc-not-checked]'), notCheckedSummary: $('[data-sc-not-checked-summary]'), notCheckedBody: $('[data-sc-not-checked-body]'),
    recentSlot: $('[data-sc-recent-slot]'), saved: $('[data-sc-saved]'), savedNote: $('[data-sc-saved-note]')
  };

  const state = {
    catalog: null, definitions: null, alerts: null, tab: 'presets', presetId: null, alertId: null,
    run: null, page: 0, poll: null, statusAt: 0, pendingStatus: null, statusTimer: null, notCheckedPage: -1,
    // The alert a run screened by, by run id: a new alert or list made from it starts with that name.
    names: {},
    // Saved screens (PR D): null until loaded; the chosen one; runs saved from this page, by run id.
    saved: null, savedMax: 25, savedId: null, savedFromRun: {},
    // PR F: a rule handed over by the builder, shown first in the "Your rule" tab; the alert the page opened with.
    builderRule: null, pickAlert: null, alertsLoading: null, alertNotice: null
  };
  /** Where the builder leaves a rule for this page (custom-alert-builder.js), read once. */
  const BUILDER_RULE_KEY = 'stockwatch.screener.rule';
  /** The value of the "Your rule" option that holds the builder's rule. */
  const BUILDER = 'builder';
  const phone = window.matchMedia('(max-width: 639px)');

  // ------------------------------------------------------------------ requests

  function headers() {
    const result = { 'Content-Type': 'application/json' };
    const token = document.querySelector('meta[name="_csrf"]')?.content || document.getElementById('accountThemeSync')?.dataset.csrfToken;
    const name = document.querySelector('meta[name="_csrf_header"]')?.content || 'X-CSRF-TOKEN';
    if (token) result[name] = token;
    return result;
  }

  /** JSON from the API; a refusal throws an Error that keeps the status and the body (retryAt, activeRunId, …). */
  async function api(url, options = {}) {
    const response = await fetch(url, { credentials: 'same-origin', ...options, headers: { ...headers(), ...options.headers } });
    if (response.redirected && response.url.includes('/login')) throw Object.assign(new Error(i18n.t('common.sessionExpired')), { status: 401 });
    const body = await response.json().catch(() => ({}));
    if (!response.ok) throw Object.assign(new Error(body.error || i18n.t('screener.error.generic')), { status: response.status, body });
    return { status: response.status, body };
  }

  // ------------------------------------------------------------------ formatting

  const day = value => value ? i18n.date(new Date(`${value}T12:00:00Z`), { weekday: 'short', day: 'numeric', month: 'short', year: 'numeric', timeZone: 'UTC' }) : '';
  const shortDay = value => value ? i18n.date(new Date(`${value}T12:00:00Z`), { day: 'numeric', month: 'short', timeZone: 'UTC' }) : '';
  const time = value => i18n.date(new Date(value), { hour: '2-digit', minute: '2-digit' });
  const price = value => value == null ? '—' : i18n.number(value, value >= 1000 ? 0 : 2);
  /** "+1.26%", "−0.03%": two decimals, a real minus sign. */
  const signedChange = value => `${value > 0 ? '+' : value < 0 ? '−' : ''}${i18n.number(Math.abs(value), 2)}%`;

  /** Only one message every 3 s reaches screen readers; the last one waiting wins. The visible text is elsewhere. */
  function announce(message, now = false) {
    const elapsed = Date.now() - state.statusAt;
    clearTimeout(state.statusTimer);
    if (now || elapsed >= 3000) {
      nodes.announcer.textContent = message;
      state.statusAt = Date.now();
      return;
    }
    state.pendingStatus = message;
    state.statusTimer = setTimeout(() => announce(state.pendingStatus, true), 3000 - elapsed);
  }

  // ------------------------------------------------------------------ universe

  /** The picked universe: one of the person's watchlists, or an index with a prepared day (PR C2). */
  function selectedUniverse() {
    const value = nodes.universe.value || '';
    const [kind, id] = value.split(':');
    if (kind === 'watchlist') return state.catalog?.watchlists.find(list => String(list.id) === id) || null;
    if (kind === 'index') return state.catalog?.indexes.find(index => index.id === id && index.readyDay) || null;
    return null;
  }

  /** Indexes carry their preparation state; watchlists don't. */
  const isIndex = universe => Boolean(universe && universe.state);
  const universeRequest = universe => isIndex(universe) ? { kind: 'INDEX', id: universe.id } : { kind: 'WATCHLIST', watchlistId: universe.id };
  const universeValue = screen => screen.indexId ? `index:${screen.indexId}` : `watchlist:${screen.watchlistId}`;

  function indexState(index) {
    if (index.state === 'READY') return i18n.t('screener.universe.state.READY', shortDay(index.readyDay));
    if (index.state === 'UPDATING') return i18n.t('screener.universe.state.UPDATING', shortDay(index.readyDay));
    return i18n.t(`screener.universe.state.${index.state}`);
  }

  function renderUniverses() {
    const { watchlists, indexes } = state.catalog;
    const select = nodes.universe;
    select.replaceChildren();
    const runnableIndexes = indexes.filter(index => index.readyDay);
    if (!watchlists.length && !runnableIndexes.length) select.append(new Option(i18n.t('screener.universe.noLists'), ''));
    const yours = el('optgroup');
    yours.label = i18n.t('screener.universe.yourLists');
    watchlists.forEach(list => yours.append(new Option(i18n.plural('screener.universe.option', list.members, list.name, i18n.number(list.members)), `watchlist:${list.id}`)));
    if (watchlists.length) select.append(yours);
    const indexGroup = el('optgroup');
    indexGroup.label = i18n.t('screener.universe.indexes');
    indexes.forEach(index => {
      const option = new Option(i18n.t('screener.universe.indexOption', index.name, i18n.number(index.members), indexState(index)), `index:${index.id}`);
      option.disabled = !index.readyDay;
      indexGroup.append(option);
    });
    select.append(indexGroup);
    const wanted = root.dataset.watchlist ? `watchlist:${root.dataset.watchlist}` : null;
    if (wanted && watchlists.some(list => `watchlist:${list.id}` === wanted)) select.value = wanted;
    else if (watchlists.length) select.value = `watchlist:${watchlists[0].id}`;
    else if (runnableIndexes.length) select.value = `index:${runnableIndexes[0].id}`;
    select.disabled = !watchlists.length && !runnableIndexes.length;
    renderUniverseNote();
  }

  /** The data-age line (§2.11): how many members have the newest close, and the stocks outside the US. */
  function renderUniverseNote() {
    const list = selectedUniverse();
    const note = nodes.universeNote;
    note.replaceChildren();
    if (isIndex(list)) {
      renderIndexNote(list, note);
      return;
    }
    if (!state.catalog?.watchlists.length) {
      note.append(i18n.t('screener.universe.noListsHelp'), ' ');
      note.append(link(i18n.t('screener.universe.createList'), '/watchlists'));
      return;
    }
    if (!list) return;
    if (!list.members) {
      note.textContent = i18n.t('screener.universe.empty');
    } else if (!list.usMembers) {
      note.textContent = i18n.t('screener.universe.noUs');
    } else if (!list.newestDay) {
      note.textContent = i18n.t('screener.universe.noData');
    } else {
      note.append(i18n.plural('screener.universe.current', list.usMembers, i18n.number(list.current), i18n.number(list.usMembers), shortDay(list.newestDay)));
      if (list.current < list.usMembers) {
        note.append(' ', i18n.t('screener.universe.keptCurrent'), ' ');
        note.append(link(i18n.t('screener.universe.keepCurrent'), `/watchlists/${list.id}`));
      }
    }
    // Decision 8: on a server that refreshes screened lists, screening this one adds it for a week, within the night's caps.
    if (state.catalog.screenedListsRefreshed && list.usMembers) note.append(el('span', 'sc-note-line', i18n.t('screener.universe.screenedNightly')));
    const outside = list.members - list.usMembers;
    if (outside > 0 && list.usMembers) note.append(el('span', 'sc-note-line', i18n.plural('screener.universe.outsideUs', outside, i18n.number(outside), i18n.number(list.members))));
    if (list.members > state.catalog.limits.members) note.append(el('span', 'sc-note-line', i18n.t('screener.universe.tooBig', i18n.number(state.catalog.limits.members))));
  }

  /** Plan §6.4: how current a prepared index is, and what waits while a newer day is prepared. */
  function renderIndexNote(index, note) {
    note.append(i18n.t('screener.universe.indexCurrent', i18n.number(index.current), i18n.number(index.members), shortDay(index.readyDay)));
    if (index.preparingDay) note.append(el('span', 'sc-note-line', i18n.t('screener.universe.indexUpdating', shortDay(index.preparingDay), shortDay(index.readyDay))));
  }

  function link(label, href) {
    const a = el('a', null, label);
    a.href = href;
    return a;
  }

  // ------------------------------------------------------------------ filter tabs

  function selectTab(tab, focus = false) {
    state.tab = tab;
    nodes.tabs.forEach(button => {
      const on = button.dataset.scTab === tab;
      button.setAttribute('aria-selected', String(on));
      button.tabIndex = on ? 0 : -1;
      if (on && focus) button.focus();
    });
    nodes.panels.forEach(panel => { panel.hidden = panel.dataset.scPanel !== tab; });
    if (tab === 'alert') loadAlerts();
    if (tab === 'saved') {
      if (state.saved) renderSaved();
      else loadSaved();
    }
    renderRule();
  }

  nodes.tabs.forEach((button, index) => {
    button.addEventListener('click', () => selectTab(button.dataset.scTab));
    button.addEventListener('keydown', event => {
      const step = event.key === 'ArrowRight' ? 1 : event.key === 'ArrowLeft' ? -1 : 0;
      if (event.key === 'Home' || event.key === 'End') {
        event.preventDefault();
        selectTab(nodes.tabs[event.key === 'Home' ? 0 : nodes.tabs.length - 1].dataset.scTab, true);
      } else if (step) {
        event.preventDefault();
        selectTab(nodes.tabs[(index + step + nodes.tabs.length) % nodes.tabs.length].dataset.scTab, true);
      }
    });
  });

  const presetName = preset => i18n.t(preset.source === 'example' ? `ca.template.${preset.id}.name` : `screener.preset.${preset.id}.name`);
  const presetText = preset => i18n.t(preset.source === 'example' ? `ca.template.${preset.id}.text` : `screener.preset.${preset.id}.text`);

  /** The badge on a preset card: the pattern family it reads, else RSI divergence, else indicators and price. */
  function kindBadge(definition) {
    const conditions = (definition?.groups || []).flatMap(group => group.conditions || []);
    const pattern = conditions.find(condition => condition.kind === 'PATTERN');
    if (pattern) return i18n.t(`ca.kind.${pattern.family}`);
    if (conditions.some(condition => condition.kind === 'DIVERGENCE')) return i18n.t('ca.kind.DIVERGENCE');
    if (conditions.some(condition => condition.kind === 'OUTLOOK')) return i18n.t('ca.kind.OUTLOOK');
    return i18n.t('ca.kind.INDICATOR');
  }

  /** Four example cards, then "Show all": ten cards would push Run screen five screens down on a phone. */
  const PRESETS_SHOWN = 4;

  function renderPresets() {
    const box = nodes.presets;
    box.replaceChildren();
    nodes.presetsMore?.remove();
    const all = state.catalog.presets;
    all.forEach((preset, index) => {
      const card = el('label', 'sc-preset');
      const radio = el('input');
      radio.type = 'radio';
      radio.name = 'sc-preset';
      radio.value = preset.id;
      radio.className = 'sc-preset-radio';
      radio.checked = state.presetId ? state.presetId === preset.id : index === 0;
      if (radio.checked) state.presetId = preset.id;
      radio.addEventListener('change', () => { state.presetId = preset.id; renderRule(); });
      const body = el('span', 'sc-preset-body');
      const top = el('span', 'sc-preset-top');
      top.append(el('strong', 'sc-preset-name', presetName(preset)), el('span', 'sc-badge', kindBadge(preset.definition)));
      body.append(top, el('span', 'sc-preset-text', presetText(preset)));
      card.append(radio, body);
      // The chosen card stays in view even when it is one of the folded ones.
      card.hidden = !state.presetsExpanded && index >= PRESETS_SHOWN && !radio.checked;
      box.append(card);
    });
    if (!state.presetsExpanded && all.length > PRESETS_SHOWN) {
      const more = el('button', 'btn-secondary sc-presets-more', i18n.t('ca.templates.showAll', all.length));
      more.type = 'button';
      more.addEventListener('click', () => {
        const firstFolded = [...box.children].findIndex(card => card.hidden);
        state.presetsExpanded = true;
        renderPresets();
        box.children[Math.max(firstFolded, 0)]?.querySelector('input')?.focus();
      });
      box.after(more);
      nodes.presetsMore = more;
    }
  }

  /** The quick filter's rule: the same JSON the alert builder writes, so the chips and the server read it alike. */
  function quickDefinition() {
    const kind = nodes.quick.kind.value;
    const candles = Number(nodes.quick.candles.value) || 1;
    const window = candles > 1 ? { mode: 'ANY', candles } : { mode: 'LATEST' };
    const direction = nodes.quick.direction.value;
    let condition;
    if (kind === 'AVERAGE') {
      condition = { id: 'c1', negate: false, kind: 'VALUE', subject: { kind: 'PRICE', field: 'CLOSE' }, operator: nodes.quick.side.value,
        compare: { kind: 'INDICATOR', type: 'SMA', parameters: { period: Number(nodes.quick.average.value) }, output: 'value' }, window: { mode: 'LATEST' } };
    } else if (kind === 'OUTLOOK') {
      const [outlookDirection, strength] = nodes.quick.outlook.value.split('.');
      condition = { id: 'c1', negate: false, kind: 'OUTLOOK', direction: outlookDirection, strength };
    } else if (kind === 'DIVERGENCE') {
      condition = { id: 'c1', negate: false, kind: 'DIVERGENCE', indicator: { kind: 'INDICATOR', type: 'RSI', parameters: { period: 14 }, output: 'value' },
        direction, kinds: ['REGULAR'], minCandles: 5, maxCandles: 60, swing: 5, zone: true, confirm: 'TURN', confirmWithin: 10, window };
    } else {
      condition = { id: 'c1', negate: false, kind: 'PATTERN', family: kind, direction, patterns: [], window };
      if (kind === 'CANDLESTICK') condition.status = 'CONFIRMED';
      if (kind === 'HARMONIC_FORMATION') condition.stillValid = true;
    }
    return { version: 1, match: 'ALL', groups: [{ id: 'g1', match: 'ALL', conditions: [condition] }] };
  }

  Object.values(nodes.quick).forEach(select => select.addEventListener('change', () => {
    const kind = nodes.quick.kind.value;
    const fields = kind === 'AVERAGE' ? 'average' : kind === 'OUTLOOK' ? 'outlook' : 'pattern';
    root.querySelectorAll('[data-sc-quick-for]').forEach(field => { field.hidden = field.dataset.scQuickFor !== fields; });
    renderRule();
  }));

  /** The outlook row waits for prepared outlooks (plan N14), as outlook presets and conditions do. */
  function renderQuickKinds() {
    const option = nodes.quick.kind.querySelector('[data-sc-quick-outlook]');
    if (!option) return;
    const on = state.catalog.kinds.includes('OUTLOOK');
    option.hidden = !on;
    option.disabled = !on;
  }

  /** A rule a screen cannot read: insider or Congress trades, or an alert that checks other closes than daily ones. */
  function alertProblem(alert) {
    if (!(alert.intervals || []).includes('DAILY')) return i18n.t('screener.alert.notDaily');
    return ruleProblem(alert.definition);
  }

  /** What in a rule a screen cannot read, or null. */
  function ruleProblem(definition) {
    const conditions = (definition?.groups || []).flatMap(group => group.conditions || []);
    if (conditions.some(condition => condition.kind === 'INSIDER' || condition.kind === 'CONGRESS')) return i18n.t('screener.alert.activity');
    if (conditions.some(condition => condition.kind === 'OUTLOOK') && !state.catalog.kinds.includes('OUTLOOK')) return i18n.t('screener.alert.outlook');
    return null;
  }

  /** The account's alerts for the "Your rule" tab, asked for once (again after a failure). */
  function loadAlerts() {
    if (!state.alertsLoading) state.alertsLoading = fetchAlerts();
    return state.alertsLoading;
  }

  async function fetchAlerts() {
    state.alerts = [];
    try {
      const { body } = await api('/api/custom-alerts');
      state.alerts = body;
    } catch (error) {
      state.alerts = null;
      state.alertsLoading = null;
      nodes.alertNote.textContent = error.message;
      return;
    }
    renderAlertOptions();
  }

  function renderAlertOptions() {
    const select = nodes.alert;
    select.replaceChildren();
    if (!state.alerts.length && !state.builderRule) {
      select.append(new Option(i18n.t('screener.alert.none'), ''));
      select.disabled = true;
      renderRule();
      return;
    }
    select.append(new Option(i18n.t(state.alerts.length ? 'screener.alert.pick' : 'screener.alert.pickRule'), ''));
    if (state.builderRule) {
      const problem = ruleProblem(state.builderRule.definition);
      const name = i18n.t('screener.alert.builderOption', state.builderRule.name);
      const option = new Option(problem ? i18n.t('screener.alert.optionUnusable', name, problem) : name, BUILDER);
      option.disabled = Boolean(problem);
      select.append(option);
    }
    state.alerts.forEach(alert => {
      const problem = alertProblem(alert);
      const option = new Option(problem ? i18n.t('screener.alert.optionUnusable', alert.name, problem) : alert.name, String(alert.id));
      option.disabled = Boolean(problem);
      select.append(option);
    });
    select.disabled = false;
    // The rule the page opened with: the builder's, or the alert its page linked here (if a screen can read it).
    const wanted = state.pickAlert;
    state.pickAlert = null;
    const option = wanted ? [...select.options].find(item => item.value === wanted) : null;
    if (option && !option.disabled) {
      select.value = wanted;
      state.alertId = wanted;
    }
    // An alert a screen can't read stays unpicked, with its reason under the select until something is picked.
    state.alertNotice = option?.disabled ? option.textContent : null;
    renderRule();
  }

  nodes.alert.addEventListener('change', () => { state.alertId = nodes.alert.value || null; state.alertNotice = null; renderRule(); });

  function currentDefinition() {
    if (state.tab === 'presets') return state.catalog?.presets.find(preset => preset.id === state.presetId)?.definition || null;
    if (state.tab === 'quick') return quickDefinition();
    if (state.tab === 'saved') {
      const screen = savedScreen();
      return screen && runnable(screen) ? screen.definition : null;
    }
    if (state.alertId === BUILDER) return state.builderRule?.definition || null;
    return state.alerts?.find(alert => String(alert.id) === state.alertId)?.definition || null;
  }

  function currentRuleName() {
    if (state.tab === 'presets') {
      const preset = state.catalog?.presets.find(item => item.id === state.presetId);
      return preset ? presetName(preset) : '';
    }
    if (state.tab === 'quick') return i18n.t('screener.tab.quick');
    if (state.tab === 'saved') return savedScreen()?.name || '';
    if (state.alertId === BUILDER) return state.builderRule?.name || '';
    return state.alerts?.find(alert => String(alert.id) === state.alertId)?.name || '';
  }

  function renderRule() {
    const definition = currentDefinition();
    nodes.rule.replaceChildren();
    if (definition && state.definitions) {
      const edit = el('button', 'sc-rule-edit', i18n.t('screener.rule.edit'));
      edit.type = 'button';
      edit.addEventListener('click', () => editRule(definition));
      nodes.rule.append(el('span', 'sc-rule-label', i18n.t('screener.rule')), text.chips(definition, state.definitions, 4), edit);
    }
    if (state.tab === 'alert' && state.alertId === BUILDER) {
      nodes.alertNote.textContent = '';
    } else if (state.tab === 'alert' && state.alertId) {
      const alert = state.alerts?.find(item => String(item.id) === state.alertId);
      nodes.alertNote.textContent = alert ? i18n.t('screener.alert.settingsNote') : '';
    } else if (state.tab === 'alert' && state.alerts?.length) {
      nodes.alertNote.textContent = state.alertNotice || '';
    }
    updateRunButton();
  }

  // ------------------------------------------------------------------ the rule builder (PR F)

  /** The builder's rule-only mode, with the outlook offered where this server prepares it. */
  function builderUrl(withRule) {
    const query = new URLSearchParams({ for: 'screen' });
    if (withRule) query.set('from', 'screen');
    if (state.catalog?.kinds.includes('OUTLOOK')) query.set('outlook', '1');
    return `/custom-alerts/new?${query}`;
  }

  /** "Edit rule": the builder edits this rule only and hands it back to the "Your rule" tab. */
  function editRule(definition) {
    try {
      sessionStorage.setItem('stockwatch.screen.draft', JSON.stringify({ name: currentRuleName(), definition }));
    } catch { /* without session storage the builder starts empty */ }
    window.StockWatchScreener.navigate(builderUrl(true));
  }

  /** A rule the builder left for this page ("Screen with this rule" or "Find stocks that match now"), read once. */
  function ruleFromBuilder() {
    if (root.dataset.fromBuilder !== 'on') return null;
    try {
      const rule = JSON.parse(localStorage.getItem(BUILDER_RULE_KEY) || 'null');
      localStorage.removeItem(BUILDER_RULE_KEY);
      // Older than ten minutes: left by another visit, not this one.
      if (!rule?.definition?.groups || !(Date.now() - Number(rule.savedAt) < 600_000)) return null;
      return { name: String(rule.name || '').slice(0, 80), definition: rule.definition };
    } catch {
      return null;
    }
  }

  // ------------------------------------------------------------------ quota and run button

  function renderQuota() {
    const quota = state.catalog?.quota;
    if (!quota) { nodes.quota.textContent = ''; return; }
    if (quota.runsLeft <= 0 || quota.computedLeft <= 0) {
      const limits = state.catalog.limits;
      nodes.quota.textContent = i18n.t('screener.quota.used', i18n.number(quota.runsLeft <= 0 ? limits.runsPerDay : limits.computedPerDay), time(quota.resetsAt));
      nodes.quota.classList.add('is-out');
    } else {
      nodes.quota.textContent = i18n.plural('screener.quota.left', quota.computedLeft, i18n.number(quota.computedLeft));
      nodes.quota.classList.remove('is-out');
    }
  }

  function updateRunButton() {
    const list = selectedUniverse();
    const definition = currentDefinition();
    const active = state.run && !finished(state.run);
    nodes.run.disabled = !state.catalog || !list || !(isIndex(list) || list.usMembers) || !definition || active || state.starting;
    // Said before the click: tonight's refresh moves members past the ready day, so only stored pattern results of
    // that day can answer (plan §1.7). Run stays on for them.
    const waits = isIndex(list) && Boolean(list.preparingDay) && (usesPatterns(definition) || usesOutlook(definition));
    nodes.runHint.hidden = !waits;
    nodes.runHint.textContent = waits ? i18n.t('screener.run.patternsWait', shortDay(list.readyDay)) : '';
  }

  const usesKind = (definition, kind) => (definition?.groups || []).some(group => (group.conditions || []).some(condition => condition.kind === kind));
  const usesPatterns = definition => usesKind(definition, 'PATTERN');
  const usesOutlook = definition => usesKind(definition, 'OUTLOOK');

  const finished = run => run.status !== 'QUEUED' && run.status !== 'RUNNING';

  nodes.universe.addEventListener('change', () => {
    renderUniverseNote();
    updateRunButton();
  });

  // ------------------------------------------------------------------ running

  nodes.run.addEventListener('click', start);

  async function start() {
    const list = selectedUniverse();
    const definition = currentDefinition();
    if (!list || !definition) return;
    state.starting = true;
    updateRunButton();
    nodes.status.replaceChildren();
    announce(i18n.t('screener.status.starting'), true);
    // A saved screen runs in its own sort, and is linked to the run while its own list is the one screened.
    const saved = state.tab === 'saved' ? savedScreen() : null;
    try {
      const { body } = await api('/api/screens/runs', { method: 'POST', body: JSON.stringify({
        universe: universeRequest(list), interval: 'DAILY', sort: saved?.sort || state.run?.sort || null, definition,
        presetId: state.tab === 'presets' ? state.presetId : saved?.presetId || null,
        savedScreenId: saved && universeValue(saved) === nodes.universe.value ? saved.id : null
      }) });
      state.page = 0;
      if (state.tab === 'alert' || saved) state.names[body.id] = currentRuleName();
      if (saved) loadSaved();
      showRun(body, true);
      refreshCatalogQuota();
      refreshRecent();
    } catch (error) {
      showStartError(error);
    } finally {
      state.starting = false;
      updateRunButton();
    }
  }

  function showStartError(error) {
    const body = error.body || {};
    nodes.status.replaceChildren();
    const message = el('span', 'sc-error', error.message);
    nodes.status.append(message);
    state.statusAt = Date.now();
    if (error.status === 409 && body.activeRunId) {
      const open = el('button', 'ca-link-button', i18n.t('screener.error.openActive'));
      open.type = 'button';
      open.addEventListener('click', () => openRun(body.activeRunId));
      nodes.status.append(' ', open);
    } else if (error.status === 429 && body.retryAt) {
      nodes.status.append(' ', i18n.t('screener.error.retryAt', time(body.retryAt)));
    }
  }

  async function openRun(id, page = 0) {
    try {
      const { body } = await api(`/api/screens/runs/${encodeURIComponent(id)}?page=${page}`);
      state.page = page;
      showRun(body, false);
    } catch (error) {
      showProblem(error.message);
    }
  }

  /** A problem the reader should see: in the status line, which screen readers also hear. */
  function showProblem(message) {
    nodes.status.replaceChildren(el('span', 'sc-error', message));
  }

  function schedulePoll(run) {
    clearTimeout(state.poll);
    if (finished(run)) return;
    state.poll = setTimeout(async () => {
      try {
        const { body } = await api(`/api/screens/runs/${encodeURIComponent(run.id)}?page=${state.page}`);
        showRun(body, false);
      } catch (error) {
        showProblem(error.message);
        state.poll = setTimeout(() => schedulePoll(run), 5000);
      }
    }, run.pollAfterMs || 2000);
  }

  nodes.cancel.addEventListener('click', async () => {
    if (!state.run) return;
    nodes.cancel.disabled = true;
    try {
      const { body } = await api(`/api/screens/runs/${encodeURIComponent(state.run.id)}/cancel`, { method: 'POST' });
      showRun(body, false);
      announce(i18n.t('screener.status.cancelled'), true);
    } catch (error) {
      showProblem(error.message);
    } finally {
      nodes.cancel.disabled = false;
    }
  });

  /** One run on the page: progress while it works, then the data line, notices, rows and what was not checked. */
  function showRun(run, started) {
    const wasRunning = state.run && state.run.id === run.id && !finished(state.run);
    const focusWasOnRun = document.activeElement === nodes.run;
    state.run = run;
    nodes.status.replaceChildren();
    if (history.replaceState) history.replaceState(null, '', `/screener?run=${run.id}`);
    nodes.results.hidden = false;
    updateRunButton();
    renderProgress(run);
    if (!finished(run)) {
      nodes.dataLine.textContent = '';
      nodes.notices.replaceChildren();
      nodes.summary.textContent = '';
      nodes.table.replaceChildren();
      nodes.actions.hidden = true;
      nodes.pager.hidden = true;
      nodes.notChecked.hidden = true;
      schedulePoll(run);
      if (started) foldSetup(run);
      return;
    }
    clearTimeout(state.poll);
    renderFinished(run);
    foldSetup(run);
    if (started || wasRunning) {
      announce(summaryText(run) || run.error || '', true);
      if (focusWasOnRun || document.activeElement === nodes.cancel || document.activeElement === document.body) nodes.heading.focus();
    }
  }

  function renderProgress(run) {
    const running = !finished(run);
    nodes.progress.hidden = !running;
    if (!running) return;
    const { done, total } = run.progress || { done: 0, total: 0 };
    nodes.progressBar.max = Math.max(1, total);
    nodes.progressBar.value = Math.min(done, total);
    let message;
    if (run.status === 'QUEUED' && run.queueAhead > 0) message = i18n.plural('screener.status.waiting', run.queueAhead, i18n.number(run.queueAhead));
    else if (total > 0) message = i18n.t('screener.status.checking', i18n.number(done), i18n.number(total));
    else message = i18n.t('screener.status.starting');
    nodes.progressText.textContent = message;
    announce(message);
  }

  function summaryText(run) {
    if (run.status !== 'DONE' || run.expired) return '';
    if (!run.checked) return i18n.t(run.preparing > 0 ? 'screener.results.noneCheckedYet' : 'screener.results.noneChecked', shortDay(run.dataDay));
    if (!run.matched) return i18n.t('screener.results.none', shortDay(run.dataDay));
    if (run.matched > run.listed) {
      return i18n.t('screener.results.capped', i18n.number(run.matched), i18n.number(run.listed), sortLabel(run.sort), i18n.number(run.matched - run.listed));
    }
    return i18n.plural('screener.results.matched', run.matched, i18n.number(run.matched), i18n.number(run.checked), sortLabel(run.sort));
  }

  const sortLabel = sort => i18n.t(`screener.sort.${String(sort || 'change,desc').replace(',', '.')}`);

  function renderFinished(run) {
    nodes.notices.replaceChildren();
    nodes.table.replaceChildren();
    nodes.actions.replaceChildren();
    nodes.actions.hidden = true;
    nodes.pager.hidden = true;
    nodes.notChecked.hidden = true;
    if (run.status === 'FAILED' || run.status === 'CANCELLED') {
      nodes.dataLine.textContent = '';
      const box = el('div', 'sc-notice is-problem');
      box.append(el('p', null, run.status === 'CANCELLED' ? i18n.t('screener.status.cancelled') : (run.error || i18n.t('screener.error.generic'))));
      const again = el('button', 'btn-secondary', i18n.t('screener.tryAgain'));
      again.type = 'button';
      again.addEventListener('click', () => { unfoldSetup(); start(); });
      box.append(again);
      nodes.notices.append(box);
      nodes.summary.textContent = '';
      return;
    }
    if (run.expired) {
      nodes.dataLine.textContent = '';
      nodes.summary.textContent = '';
      nodes.notices.append(notice(i18n.t('screener.results.expired')));
      return;
    }
    nodes.dataLine.textContent = i18n.t('screener.data.line', day(run.dataDay), i18n.number(run.checked), i18n.number(run.universe?.members ?? 0))
      + (run.outlooks > 0 ? ` · ${i18n.t('screener.data.outlook')}` : '');
    if (run.preparing > 0) nodes.notices.append(notice(i18n.plural('screener.data.preparing', run.preparing, i18n.number(run.preparing)), 'is-info'));
    if (run.newerData > 0) nodes.notices.append(notice(i18n.plural('screener.data.newer', run.newerData, i18n.number(run.newerData), shortDay(run.dataDay))));
    nodes.summary.textContent = summaryText(run);
    if (!run.checked && run.universe?.kind === 'WATCHLIST') {
      nodes.summary.append(' ');
      nodes.summary.append(link(i18n.t('screener.universe.keepCurrent'), `/watchlists/${run.universe.id}`));
    } else if (!run.matched && run.checked) {
      nodes.summary.append(' ', i18n.t('screener.results.noneHint'));
    }
    renderActions(run);
    if (run.rows?.length) nodes.table.append(table(run));
    renderPager(run);
    renderNotChecked(run);
  }

  function notice(message, tone = '') {
    return el('p', `sc-notice${tone ? ` ${tone}` : ''}`, message);
  }

  // ------------------------------------------------------------------ results table

  const SORTS = [['symbol', 'asc'], ['change', 'desc'], ['outlook', 'desc'], ['signal', 'desc'], ['conditions', 'desc']];

  /**
   * Plan §6.6, PR G: a rule dates its signals when a condition can hold on an earlier candle than the latest close (a
   * pattern, a divergence, "at least once in the last", a sequence); a rule of latest values matches only on the close.
   */
  const datesSignals = definition => (definition?.groups || []).some(group => group.match === 'THEN'
    || (group.conditions || []).some(condition => condition.kind === 'PATTERN' || condition.kind === 'DIVERGENCE' || condition.window?.mode === 'ANY'));

  /** PR G: the last 30 closes as the watchlist draws them; decorative, since the close and the change say the numbers. */
  function sparkline(spark) {
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('viewBox', '0 0 100 32');
    svg.setAttribute('preserveAspectRatio', 'none');
    svg.setAttribute('aria-hidden', 'true');
    svg.setAttribute('focusable', 'false');
    svg.setAttribute('class', `sc-spark ${spark.rising ? 'is-up' : 'is-down'}`);
    const path = document.createElementNS('http://www.w3.org/2000/svg', 'path');
    path.setAttribute('d', spark.path);
    svg.append(path);
    return svg;
  }

  /** The day of the newest signal (daily candles are stamped at midnight UTC), then how many closes came after it. */
  function signalCell(row) {
    const cell = el('td', 'sc-col-signal');
    cell.dataset.label = i18n.t('screener.col.signal');
    if (row.latestSignalAt == null) {
      cell.classList.add('is-empty');
      cell.textContent = '—';
      return cell;
    }
    cell.append(el('span', 'sc-signal-day', i18n.date(Number(row.latestSignalAt) * 1000, { day: 'numeric', month: 'short', timeZone: 'UTC' })));
    if (row.signalAge != null) {
      cell.append(el('span', 'sc-signal-age', row.signalAge === 0 ? i18n.t('screener.signal.latest')
        : i18n.plural('screener.signal.age', row.signalAge, i18n.number(row.signalAge))));
    }
    return cell;
  }

  /** Outlook classifications arrive in English ("Strong buy outlook"); the label is the page language's. */
  function outlookLabel(classification) {
    const base = String(classification).replace(/ outlook$/i, '');
    const key = `outlookClass.${base.toLowerCase().replace(/\s+(\w)/g, (match, letter) => letter.toUpperCase())}`;
    const label = i18n.t(key);
    return label === key ? base : label;
  }

  /** The label, then the score as the stock page shows it (points on a scale of ±100): it orders stocks of one label. */
  function outlookCell(row) {
    const cell = el('td', row.outlook ? 'sc-col-outlook' : 'sc-col-outlook is-empty');
    cell.dataset.label = i18n.t('screener.col.outlook');
    if (!row.outlook) {
      cell.textContent = '—';
      return cell;
    }
    cell.append(outlookLabel(row.outlook.classification));
    const points = Math.round(Number(row.outlook.score) * 100);
    if (row.outlook.score != null && Number.isFinite(points)) {
      const signed = points === 0 ? '0' : `${points > 0 ? '+' : '−'}${Math.abs(points)}`;
      const score = el('span', 'sc-outlook-score', signed);
      score.setAttribute('aria-hidden', 'true');
      cell.append(' ', score, el('span', 'visually-hidden', i18n.t('screener.outlookScore', signed)));
    }
    return cell;
  }

  function table(run) {
    const [sortKey, sortDirection] = String(run.sort || 'change,desc').split(',');
    // Sorting by conditions met only means something when a stock can match on some of them.
    const anyMatch = run.definition?.match === 'ANY' || (run.definition?.groups || []).some(group => group.match === 'ANY');
    const outlooks = run.outlooks > 0;
    const signals = datesSignals(run.definition);
    const tableNode = el('table', ['sc-table', outlooks && 'has-outlook', signals && 'has-signal'].filter(Boolean).join(' '));
    const caption = el('caption', 'visually-hidden', summaryText(run));
    const head = el('thead');
    const headRow = el('tr');
    const column = (label, key, className) => {
      const th = el('th', className);
      th.scope = 'col';
      if (!key) { th.append(label ? el('span', null, label) : el('span', 'visually-hidden', i18n.t('screener.col.actions'))); return th; }
      const own = key === sortKey;
      th.setAttribute('aria-sort', own ? (sortDirection === 'asc' ? 'ascending' : 'descending') : 'none');
      const button = el('button', 'sc-sort', label);
      button.type = 'button';
      if (own) button.append(text.icon(sortDirection === 'asc' ? 'up' : 'down', 'ca-icon sc-sort-icon'));
      const next = own ? `${key},${sortDirection === 'asc' ? 'desc' : 'asc'}` : `${key},${SORTS.find(item => item[0] === key)[1]}`;
      button.addEventListener('click', () => resort(next));
      th.append(button);
      return th;
    };
    // Plan §6.6, N14: the column shows once a listed stock has a prepared outlook.
    headRow.append(column(i18n.t('screener.col.stock'), 'symbol', 'sc-col-stock'), column(i18n.t('screener.col.close'), null, 'sc-col-num sc-col-close'),
      column(i18n.t('screener.col.change'), 'change', 'sc-col-num'));
    if (outlooks) headRow.append(column(i18n.t('screener.col.outlook'), 'outlook', 'sc-col-outlook'));
    if (signals) headRow.append(column(i18n.t('screener.col.signal'), 'signal', 'sc-col-signal'));
    headRow.append(column(i18n.t('screener.col.why'), anyMatch ? 'conditions' : null, 'sc-col-why'), column('', null, 'sc-col-actions'));
    head.append(headRow);
    const body = el('tbody');
    const definition = run.definition;
    run.rows.forEach(row => body.append(resultRow(row, definition, outlooks, signals)));
    tableNode.append(caption, head, body);
    return tableNode;
  }

  function resultRow(row, definition, outlooks, signals) {
    const tr = el('tr');
    const stock = el('td', 'sc-col-stock');
    const symbolLine = el('span', 'sc-symbol-line');
    symbolLine.append(link(row.symbol, `/stock/${encodeURIComponent(row.symbol)}`));
    if (row.followed) symbolLine.append(el('span', 'sc-tag', i18n.t('screener.followed')));
    // Plan §2.5: some candles it read came from the fallback source (Yahoo Finance); it was checked all the same.
    if (row.fallback) {
      const tag = el('span', 'sc-tag', i18n.t('screener.fallback'));
      tag.title = i18n.t('screener.fallback.title');
      symbolLine.append(tag);
    }
    stock.append(symbolLine, el('span', 'sc-name', row.name || ''));
    const close = el('td', 'sc-col-num sc-col-close');
    if (row.sparkline?.path) close.append(sparkline(row.sparkline));
    close.append(el('span', 'sc-close-value', price(row.close)));
    const change = el('td', `sc-col-num sc-change${row.changePercent > 0 ? ' is-up' : row.changePercent < 0 ? ' is-down' : ''}`,
      row.changePercent == null ? '—' : signedChange(row.changePercent));
    const why = el('td', 'sc-col-why');
    why.append(whyChips(row, definition));
    const actions = el('td', 'sc-col-actions');
    actions.append(text.menu(i18n.t('screener.rowActions', row.symbol), [
      { label: i18n.t('screener.action.open', row.symbol), icon: 'arrow', run: () => { window.location.href = `/stock/${encodeURIComponent(row.symbol)}`; } },
      window.StockWatchLists && { label: i18n.t('screener.action.addToList'), icon: 'plus', run: () => window.StockWatchLists.choose(row.symbol, { mode: 'add' }) },
      // The builder puts the stock on each of its lists that allow custom alerts, or asks for a list.
      { label: i18n.t('screener.action.alert', row.symbol), icon: 'mail', run: () => openBuilder(state.run, `symbol=${encodeURIComponent(row.symbol)}`) }
    ]));
    tr.append(stock, close, change);
    if (outlooks) tr.append(outlookCell(row));
    if (signals) tr.append(signalCell(row));
    tr.append(why, actions);
    return tr;
  }

  // ------------------------------------------------------------------ from a screen to an alert or a list (plan §8)

  const clip = (value, length) => value.length > length ? `${value.slice(0, length - 1)}…` : value;

  /** The name a new alert starts with: the example's, the alert's the screen used, or its first condition's. */
  function draftName(run) {
    const preset = run.presetId && state.catalog?.presets.find(item => item.id === run.presetId);
    if (preset) return presetName(preset);
    if (state.names[run.id]) return state.names[run.id];
    const first = run.definition?.groups?.[0]?.conditions?.[0];
    return (first && state.definitions ? text.describe(first, state.definitions) : '') || i18n.t('screener.draft.name', run.universe?.name || '');
  }

  /** "Oversold bounce, 14 Dec": the name a list made from a screen starts with. */
  const listName = run => clip(i18n.t('screener.list.defaultName', draftName(run), shortDay(run.dataDay)), 100);

  /** "the 16 listed stocks", or "the 100 listed stocks (of 314 matches)" when the screen listed only the first 100. */
  function listedLabel(run) {
    const listed = i18n.plural('screener.actions.listed', run.listed, i18n.number(run.listed));
    return run.matched > run.listed ? i18n.t('screener.actions.listedOf', listed, i18n.number(run.matched)) : listed;
  }

  /** The builder, started with the screen's rule from this tab's session storage; the stocks come from {@code query}. */
  function openBuilder(run, query) {
    const draft = {
      name: clip(draftName(run), 80), description: clip(i18n.t('screener.draft.description', run.universe?.name || '', shortDay(run.dataDay)), 500),
      definition: run.definition, intervals: ['DAILY'], triggerMode: 'BECOMES_TRUE', runId: run.id
    };
    try {
      sessionStorage.setItem('stockwatch.screen.draft', JSON.stringify(draft));
    } catch { /* without session storage the builder starts empty, with the stocks chosen */ }
    window.StockWatchScreener.navigate(`/custom-alerts/new?from=screen&${query}`);
  }

  function renderActions(run) {
    if (!run.definition) return;
    const button = (label, open) => {
      const node = el('button', 'btn-secondary sc-action', label);
      node.type = 'button';
      node.addEventListener('click', () => open(node));
      return node;
    };
    const buttons = [];
    if (run.listed > 0) {
      buttons.push(button(i18n.t('screener.actions.alert'), opener => alertDialog(run, opener)),
        button(i18n.t('screener.actions.list'), opener => listDialog(run, opener)));
    }
    // A screen with no matches today can still be worth keeping; one that ran from a saved screen already is.
    if (run.universe?.id != null && !run.savedScreenId && !state.savedFromRun[run.id]) {
      buttons.push(button(i18n.t('screener.actions.save'), opener => saveDialog(run, opener)));
    }
    if (!buttons.length) return;
    nodes.actions.append(...buttons);
    nodes.actions.hidden = false;
  }

  /** A modal dialog with Cancel and one confirm button; focus goes back to {@code opener} when it closes. */
  function dialog(title, confirmLabel, opener) {
    const box = el('dialog', 'ca-dialog ca-confirm sc-dialog');
    const heading = el('h2', null, title);
    heading.id = `sc-dialog-${Date.now()}`;
    box.setAttribute('aria-labelledby', heading.id);
    const body = el('div', 'sc-dialog-body');
    const problem = el('p', 'ca-dialog-status');
    problem.setAttribute('role', 'status');
    const actions = el('div', 'ca-dialog-actions');
    const cancel = el('button', 'btn-secondary ca-btn-ghost', i18n.t('common.cancel'));
    cancel.type = 'button';
    cancel.addEventListener('click', () => box.close());
    const confirm = el('button', 'btn-accent', confirmLabel);
    confirm.type = 'button';
    actions.append(cancel, confirm);
    box.append(heading, body, problem, actions);
    box.addEventListener('close', () => {
      box.remove();
      if (opener?.isConnected) opener.focus();
    });
    document.body.append(box);
    box.showModal?.();
    return { box, body, problem, confirm, cancel };
  }

  /** A dialog's name field (a new list's, a saved screen's); Enter in it presses the dialog's confirm button. */
  function nameField(value, labelText, confirm) {
    const label = el('label', 'ca-field sc-dialog-field');
    const input = el('input');
    input.type = 'text';
    input.maxLength = 100;
    input.required = true;
    input.value = value;
    input.addEventListener('keydown', event => {
      if (event.key === 'Enter' && !event.isComposing && !confirm.disabled) {
        event.preventDefault();
        confirm.click();
      }
    });
    label.append(el('span', 'ca-field-label', labelText), input);
    return { label, input };
  }

  /** Why an alert on these stocks would not fit, in numbers; null when it fits. */
  function roomProblem(option) {
    if (option.newForYou > option.roomForYou) {
      return i18n.plural('screener.alert.noRoom', option.newForYou, i18n.number(option.newForYou), i18n.number(option.roomForYou));
    }
    return option.fits ? null : i18n.t('screener.alert.noRoomGlobal');
  }

  function choice(name, value, title, hint, problem) {
    const label = el('label', `sc-choice${problem ? ' is-disabled' : ''}`);
    const input = el('input');
    input.type = 'radio';
    input.name = name;
    input.value = value;
    input.disabled = Boolean(problem);
    const body = el('span', 'sc-choice-body');
    body.append(el('span', 'sc-choice-title', title));
    if (hint) body.append(el('span', 'sc-choice-hint', hint));
    if (problem) body.append(el('span', 'sc-choice-problem', problem));
    label.append(input, body);
    return label;
  }

  /** "Create alert": on the listed matches (through a new list) or on the whole list screened, where each fits. */
  async function alertDialog(run, opener) {
    const view = dialog(i18n.t('screener.alert.title'), i18n.t('screener.alert.continue'), opener);
    view.confirm.disabled = true;
    view.body.append(el('p', 'ca-dialog-text', i18n.t('screener.loading')));
    let room;
    try {
      ({ body: room } = await api(`/api/screens/runs/${encodeURIComponent(run.id)}/alert-room`));
    } catch (error) {
      view.body.replaceChildren();
      view.problem.textContent = error.message;
      return;
    }
    view.body.replaceChildren();
    if (!room.alertsLeft) {
      view.body.append(el('p', 'ca-dialog-text', i18n.t('screener.alert.noAlertsLeft', i18n.number(room.maximumAlerts))));
      return;
    }
    const fresh = option => option.newForYou > 0 ? i18n.plural('screener.alert.newForYou', option.newForYou, i18n.number(option.newForYou)) : i18n.t('screener.alert.allFollowed');
    const group = el('div', 'sc-choices');
    group.setAttribute('role', 'radiogroup');
    group.setAttribute('aria-label', i18n.t('screener.alert.choose'));
    group.append(choice('sc-alert-target', 'listed', i18n.t('screener.alert.listed', listedLabel(run)),
      `${i18n.t('screener.alert.listedHint')} ${fresh(room.listedMatches)}`, roomProblem(room.listedMatches)));
    const whole = room.watchlist;
    if (whole) {
      const problem = !whole.allowsCustomAlerts ? i18n.t('screener.alert.notAllowed') : roomProblem(whole.alert);
      group.append(choice('sc-alert-target', 'whole', i18n.plural('screener.alert.whole', whole.alert.stocks, whole.name, i18n.number(whole.alert.stocks)),
        `${i18n.t('screener.alert.wholeHint')} ${fresh(whole.alert)}`, problem));
    }
    const name = nameField(listName(run), i18n.t('screener.list.nameLabel'), view.confirm);
    view.body.append(group, name.label);
    const chosen = () => group.querySelector('input:checked')?.value || null;
    const update = () => {
      name.label.hidden = chosen() !== 'listed';
      view.confirm.disabled = !chosen();
    };
    group.querySelector('input:not(:disabled)')?.click();
    group.addEventListener('change', update);
    update();
    view.confirm.addEventListener('click', async () => {
      view.confirm.disabled = true;
      view.problem.textContent = '';
      try {
        if (chosen() === 'whole') {
          openBuilder(run, `watchlistId=${whole.id}`);
          return;
        }
        const { body } = await api(`/api/screens/runs/${encodeURIComponent(run.id)}/watchlist`, { method: 'POST', body: JSON.stringify({ name: name.input.value }) });
        openBuilder(run, `watchlistId=${body.id}`);
      } catch (error) {
        view.problem.textContent = error.message;
        view.confirm.disabled = false;
      }
    });
  }

  /** "Make a list": a new watchlist of the listed matches, then a link to it. */
  function listDialog(run, opener) {
    const view = dialog(i18n.t('screener.list.title'), i18n.t('screener.list.create'), opener);
    view.body.append(el('p', 'ca-dialog-text', i18n.t('screener.list.text', listedLabel(run))));
    const name = nameField(listName(run), i18n.t('screener.list.nameLabel'), view.confirm);
    view.body.append(name.label);
    name.input.focus();
    name.input.select();
    view.confirm.addEventListener('click', async () => {
      view.confirm.disabled = true;
      view.problem.textContent = '';
      try {
        const { body } = await api(`/api/screens/runs/${encodeURIComponent(run.id)}/watchlist`, { method: 'POST', body: JSON.stringify({ name: name.input.value }) });
        view.box.close();
        const done = el('span', 'sc-done', i18n.plural('screener.list.created', body.stocks, body.name, i18n.number(body.stocks)));
        nodes.status.replaceChildren(done, ' ', link(i18n.t('screener.list.open'), `/watchlists/${body.id}`));
        refreshCatalogQuota({ lists: true });
      } catch (error) {
        view.problem.textContent = error.message;
        view.confirm.disabled = false;
      }
    });
  }

  // ------------------------------------------------------------------ saved screens (plan §7, PR D)

  const savedScreen = () => state.saved?.find(screen => screen.id === state.savedId) || null;
  /** A screen whose list was deleted, or whose index isn't prepared here, can be renamed or deleted, not run. */
  const runnable = screen => screen.indexId
    ? Boolean(state.catalog?.indexes.find(index => index.id === screen.indexId)?.readyDay)
    : screen.watchlistId != null && screen.watchlistName != null;
  const shortTime = value => i18n.date(new Date(value), { day: 'numeric', month: 'short' });

  async function loadSaved() {
    try {
      const { body } = await api('/api/screens/saved');
      state.saved = body.screens;
      state.savedMax = body.max;
    } catch (error) {
      if (!state.saved) nodes.savedNote.textContent = error.message;
      return;
    }
    if (state.savedId != null && !savedScreen()) state.savedId = null;
    renderSaved();
  }

  /** The /screener/saved/{id} link: the Saved tab with that screen chosen, not run. */
  async function openSaved(id) {
    state.savedId = id;
    await loadSaved();
    selectTab('saved');
    // A screen whose list was deleted is there, disabled, with the reason on its card.
    if (state.saved && !state.saved.some(screen => screen.id === id)) showProblem(i18n.t('screener.saved.notFound'));
  }

  function renderSaved() {
    const box = nodes.saved;
    box.replaceChildren();
    if (!state.saved) {
      nodes.savedNote.textContent = i18n.t('screener.loading');
      return;
    }
    if (!state.saved.length) {
      nodes.savedNote.textContent = i18n.t('screener.saved.empty');
      renderRule();
      return;
    }
    nodes.savedNote.textContent = i18n.t('screener.saved.count', i18n.number(state.saved.length), i18n.number(state.savedMax));
    if (savedScreen() && !runnable(savedScreen())) state.savedId = null;
    if (state.savedId == null) state.savedId = state.saved.find(runnable)?.id ?? null;
    state.saved.forEach(screen => box.append(savedCard(screen)));
    if (state.tab === 'saved') applySaved();
    renderRule();
  }

  function savedCard(screen) {
    const card = el('div', `sc-preset sc-saved-card${runnable(screen) ? '' : ' is-disabled'}`);
    card.dataset.savedId = String(screen.id);
    const pick = el('label', 'sc-saved-pick');
    const radio = el('input');
    radio.type = 'radio';
    radio.name = 'sc-saved';
    radio.value = String(screen.id);
    radio.className = 'sc-preset-radio';
    radio.checked = screen.id === state.savedId;
    radio.disabled = !runnable(screen);
    radio.addEventListener('change', () => {
      state.savedId = screen.id;
      applySaved();
      renderRule();
    });
    const body = el('span', 'sc-preset-body');
    const top = el('span', 'sc-preset-top');
    top.append(el('strong', 'sc-preset-name', screen.name));
    if (screen.pinned) top.append(el('span', 'sc-badge', i18n.t('screener.saved.pinned')));
    const conditions = (screen.definition?.groups || []).reduce((sum, group) => sum + (group.conditions?.length || 0), 0);
    const facts = runnable(screen)
      ? [screen.indexName || screen.watchlistName, i18n.plural('ca.footer.conditions', conditions, i18n.number(conditions)),
        screen.lastRunAt ? i18n.t('screener.saved.lastRun', shortTime(screen.lastRunAt)) : null]
      : [screen.indexId ? i18n.t('screener.saved.indexOff', screen.indexName || '') : i18n.t('screener.saved.listDeleted')];
    body.append(top, el('span', 'sc-preset-text', facts.filter(Boolean).join(' · ')));
    pick.append(radio, body);
    const menu = text.menu(i18n.t('screener.saved.actions', screen.name), [
      { label: i18n.t(screen.pinned ? 'screener.saved.unpin' : 'screener.saved.pin'), icon: 'pin', run: () => pinSaved(screen) },
      { label: i18n.t('screener.saved.rename'), icon: 'edit', run: () => renameSaved(screen, menu.querySelector('summary')) },
      'divider',
      { label: i18n.t('screener.saved.delete'), icon: 'trash', danger: true, run: () => deleteSaved(screen, menu.querySelector('summary')) }
    ], 'sc-saved-menu');
    card.append(pick, menu);
    return card;
  }

  /** A saved screen brings its list: the picker moves to it. */
  function applySaved() {
    const screen = savedScreen();
    if (!screen || !runnable(screen)) return;
    const value = universeValue(screen);
    if (nodes.universe.value !== value && [...nodes.universe.options].some(option => option.value === value)) {
      nodes.universe.value = value;
      renderUniverseNote();
    }
  }

  /** After a change re-renders the cards, focus returns to the same screen's menu button, or to the tab. */
  function focusSaved(id) {
    const target = nodes.saved.querySelector(`[data-saved-id="${id}"] summary`) || nodes.tabs.find(tab => tab.dataset.scTab === 'saved');
    target?.focus();
  }

  async function pinSaved(screen) {
    try {
      await api(`/api/screens/saved/${screen.id}/pinned`, { method: 'PUT', body: JSON.stringify({ pinned: !screen.pinned }) });
      await loadSaved();
      announce(i18n.t(screen.pinned ? 'screener.saved.unpinned' : 'screener.saved.pinnedDone', screen.name), true);
      focusSaved(screen.id);
    } catch (error) {
      showProblem(error.message);
    }
  }

  function renameSaved(screen, opener) {
    const view = dialog(i18n.t('screener.saved.renameTitle'), i18n.t('screener.saved.renameConfirm'), opener);
    const name = nameField(screen.name, i18n.t('screener.saved.nameLabel'), view.confirm);
    view.body.append(name.label);
    name.input.focus();
    name.input.select();
    view.confirm.addEventListener('click', async () => {
      view.confirm.disabled = true;
      view.problem.textContent = '';
      try {
        const { body } = await api(`/api/screens/saved/${screen.id}`, { method: 'PUT', body: JSON.stringify({ name: name.input.value }) });
        view.box.close();
        await loadSaved();
        announce(i18n.t('screener.saved.renamed', body.name), true);
        focusSaved(screen.id);
      } catch (error) {
        view.problem.textContent = error.message;
        view.confirm.disabled = false;
      }
    });
  }

  function deleteSaved(screen, opener) {
    const view = dialog(i18n.t('screener.saved.deleteTitle', screen.name), i18n.t('screener.saved.deleteConfirm'), opener);
    view.confirm.className = 'ca-btn-danger';
    view.body.append(el('p', 'ca-dialog-text', i18n.t('screener.saved.deleteText')));
    view.confirm.addEventListener('click', async () => {
      view.confirm.disabled = true;
      view.problem.textContent = '';
      try {
        await api(`/api/screens/saved/${screen.id}`, { method: 'DELETE' });
        view.box.close();
        if (state.savedId === screen.id) state.savedId = null;
        await loadSaved();
        announce(i18n.t('screener.saved.deleted', screen.name), true);
        focusSaved(state.savedId);
      } catch (error) {
        view.problem.textContent = error.message;
        view.confirm.disabled = false;
      }
    });
  }

  /** "Save screen": the list, the rule and the sort, under a name; it runs again from the Saved tab. */
  function saveDialog(run, opener) {
    const view = dialog(i18n.t('screener.save.title'), i18n.t('screener.save.confirm'), opener);
    if (state.saved && state.saved.length >= state.savedMax) {
      view.body.append(el('p', 'ca-dialog-text', i18n.t('screener.save.full', i18n.number(state.savedMax))));
      view.confirm.hidden = true;
      view.cancel.textContent = i18n.t('common.close');
      view.cancel.focus();
      return;
    }
    view.body.append(el('p', 'ca-dialog-text', i18n.t('screener.save.text')));
    const name = nameField(clip(draftName(run), 100), i18n.t('screener.saved.nameLabel'), view.confirm);
    view.body.append(name.label, el('p', 'sc-note', i18n.t('screener.save.alertHint')));
    name.input.focus();
    name.input.select();
    view.confirm.addEventListener('click', async () => {
      view.confirm.disabled = true;
      view.problem.textContent = '';
      try {
        const { body } = await api('/api/screens/saved', { method: 'POST', body: JSON.stringify({
          name: name.input.value, universe: run.universe.kind === 'INDEX' ? { kind: 'INDEX', id: run.universe.id } : { kind: 'WATCHLIST', watchlistId: run.universe.id },
          definition: run.definition,
          presetId: run.presetId || null, sort: run.sort || null
        }) });
        state.savedFromRun[run.id] = body.id;
        view.box.close();
        opener.remove();
        await loadSaved();
        const show = el('button', 'ca-text-button sc-show-saved', i18n.t('screener.save.show'));
        show.type = 'button';
        show.addEventListener('click', () => {
          state.savedId = body.id;
          unfoldSetup();
          selectTab('saved', true);
        });
        nodes.status.replaceChildren(el('span', 'sc-done', i18n.t('screener.save.done', body.name)), ' ', show);
        show.focus();
      } catch (error) {
        view.problem.textContent = error.message;
        view.confirm.disabled = false;
      }
    });
  }

  /**
   * Why a stock matched: the passed conditions as chips, at most two, then "+N". A chip says what this stock measured
   * ("10.4% above SMA (200): 608.6", "Bullish engulfing · Dec 4"), so rows of one rule don't all repeat it; the rule's
   * wording stays in the chip's tooltip. "2 of 3 conditions met" shows only when some were not met.
   */
  function whyChips(row, definition) {
    const facts = new Map((row.conditions || []).filter(condition => condition.passed).map(condition => [condition.id, condition.facts]));
    const conditions = (definition?.groups || []).flatMap(group => group.conditions || []).filter(condition => facts.has(condition.id));
    const box = el('div', 'ca-rule-chips sc-why');
    conditions.slice(0, 2).forEach(condition => {
      const rule = text.describe(condition, state.definitions);
      const readout = measured(condition, facts.get(condition.id));
      const chip = text.chip(condition, readout || rule);
      if (readout) chip.querySelector('.ca-chip-text').title = `${rule}\n${readout}`;
      box.append(chip);
    });
    if (conditions.length > 2) {
      const more = el('span', 'ca-more', i18n.t('ca.moreConditions', conditions.length - 2));
      more.title = conditions.slice(2).map(condition => text.describe(condition, state.definitions)).join('\n');
      box.append(more);
    }
    if (row.totalConditions > 1 && row.conditionsMet < row.totalConditions) {
      box.append(el('span', 'sc-met', i18n.t('ca.preview.conditionsMet', row.conditionsMet, row.totalConditions)));
    }
    return box;
  }

  /** The day of a candle (epoch seconds) as "Dec 4", and as the run's ISO day to compare with. */
  const candleDay = seconds => i18n.date(new Date(seconds * 1000), { day: 'numeric', month: 'short', timeZone: 'UTC' });
  const isoDay = seconds => new Date(seconds * 1000).toISOString().slice(0, 10);
  const finiteNumber = value => value != null && Number.isFinite(Number(value));

  /**
   * What a passed condition measured on this stock, or null to show the rule: a value against what it was compared
   * with, how far from a top or bottom, a change, a pattern and its day, or a divergence's two indicator readings. A
   * negated condition keeps the rule ("NOT RSI 27.40" would read wrong).
   */
  function measured(condition, facts) {
    if (!facts || condition.negate || facts.unavailable) return null;
    const definitions = state.definitions;
    let readout = null;
    if (condition.kind === 'VALUE' && finiteNumber(facts.value)) {
      const subject = text.operandLabel(condition.subject, definitions);
      const op = condition.operator;
      if ((op === 'DOWN_FROM_HIGH' || op === 'UP_FROM_LOW') && finiteNumber(facts.change) && finiteNumber(facts.extreme)) {
        readout = `${subject} ${i18n.t(op === 'DOWN_FROM_HIGH' ? 'ca.evidence.belowHigh' : 'ca.evidence.aboveLow',
          text.number(Math.abs(Number(facts.change))), text.number(facts.extreme))}`;
      } else if ((op === 'CHANGE_ABOVE' || op === 'CHANGE_BELOW') && finiteNumber(facts.change)) {
        readout = `${subject} ${text.signed(facts.change)}`;
      } else if (condition.subject?.kind === 'PRICE' && condition.compare && condition.compare.kind !== 'VALUE'
          && finiteNumber(facts.compare) && Number(facts.compare) !== 0) {
        // The price is in the Close column already: say how far it is from the line ("10.4% above SMA (200): 608.6").
        const distance = (Number(facts.value) - Number(facts.compare)) / Math.abs(Number(facts.compare)) * 100;
        readout = i18n.t(distance >= 0 ? 'screener.why.aboveLine' : 'screener.why.belowLine', i18n.number(Math.abs(distance), 1),
          text.operandLabel(condition.compare, definitions), text.number(facts.compare));
      } else {
        readout = `${subject} ${text.number(facts.value)}`;
        // A constant needs no repeating ("RSI (14) 27.40", not "… · 30"); a line it was compared with does.
        if (finiteNumber(facts.compare) && condition.compare && condition.compare.kind !== 'VALUE') {
          readout += ` · ${text.operandLabel(condition.compare, definitions)} ${text.number(facts.compare)}`;
        }
      }
      if (facts.at && state.run?.dataDay && isoDay(facts.at) !== state.run.dataDay) readout += ` · ${i18n.t('ca.evidence.on', candleDay(facts.at))}`;
    } else if (condition.kind === 'PATTERN' && facts.pattern && facts.type) {
      const at = facts.confirmedAt || facts.detectedAt;
      readout = [text.patternName(condition.family, facts.type), at ? candleDay(at) : null].filter(Boolean).join(' · ');
    } else if (condition.kind === 'DIVERGENCE' && finiteNumber(facts.first?.rsi) && finiteNumber(facts.second?.rsi)) {
      const indicator = condition.indicator || { kind: 'INDICATOR', type: 'RSI', parameters: {}, output: 'value' };
      const reading = value => text.number(Math.round(Number(value) * 10) / 10);
      readout = `${text.operandLabel(indicator, definitions)} ${reading(facts.first.rsi)} → ${reading(facts.second.rsi)}`;
    }
    return readout;
  }

  async function resort(sort) {
    if (!state.run) return;
    nodes.table.setAttribute('aria-busy', 'true');
    try {
      const { body } = await api(`/api/screens/runs/${encodeURIComponent(state.run.id)}/sort`, { method: 'POST', body: JSON.stringify({ sort }) });
      state.page = 0;
      if (state.names[state.run.id]) state.names[body.id] = state.names[state.run.id];
      showRun(body, false);
      announce(summaryText(body), true);
      nodes.table.querySelector('th[aria-sort]:not([aria-sort="none"]) button')?.focus();
    } catch (error) {
      showProblem(error.message);
    } finally {
      nodes.table.removeAttribute('aria-busy');
    }
  }

  function renderPager(run) {
    nodes.pager.replaceChildren();
    nodes.pager.hidden = run.pages < 2;
    if (run.pages < 2) return;
    for (let page = 0; page < run.pages; page++) {
      const button = el('button', 'sc-page-button', i18n.number(page + 1));
      button.type = 'button';
      button.setAttribute('aria-label', i18n.t('screener.page', page + 1, run.pages));
      if (page === run.page) button.setAttribute('aria-current', 'page');
      button.addEventListener('click', async () => {
        await openRun(run.id, page);
        nodes.heading.focus();
      });
      nodes.pager.append(button);
    }
  }

  // ------------------------------------------------------------------ not checked

  const REASONS = ['PREPARING', 'NOT_PREPARED', 'NEEDS_HISTORY', 'STALE', 'MISSING', 'NEWER_DATA', 'SOURCE', 'WEEKLY_OUTDATED', 'MONTHLY_OUTDATED', 'UNAVAILABLE', 'NOT_US', 'LISTING_UNVERIFIED'];

  function renderNotChecked(run) {
    const total = run.notChecked?.total || 0;
    nodes.notChecked.hidden = total === 0;
    nodes.notChecked.open = false;
    state.notCheckedPage = -1;
    nodes.notCheckedBody.replaceChildren();
    if (!total) return;
    nodes.notCheckedSummary.textContent = i18n.t('screener.notChecked.summary', i18n.number(total));
    const reasons = el('ul', 'sc-reasons');
    REASONS.filter(reason => run.notChecked.byReason?.[reason]).forEach(reason => {
      reasons.append(el('li', null, i18n.t('screener.notChecked.reasonCount', i18n.t(`screener.notChecked.${reason}`), i18n.number(run.notChecked.byReason[reason]))));
    });
    nodes.notCheckedBody.append(reasons);
  }

  nodes.notChecked.addEventListener('toggle', () => {
    if (nodes.notChecked.open && state.notCheckedPage < 0) loadNotChecked(0);
  });

  async function loadNotChecked(page) {
    if (!state.run) return;
    const more = nodes.notCheckedBody.querySelector('.sc-more');
    if (more) more.disabled = true;
    try {
      const { body } = await api(`/api/screens/runs/${encodeURIComponent(state.run.id)}/not-checked?page=${page}`);
      state.notCheckedPage = page;
      more?.remove();
      let list = nodes.notCheckedBody.querySelector('.sc-not-checked-list');
      if (!list) {
        list = el('ul', 'sc-not-checked-list');
        nodes.notCheckedBody.append(list);
      }
      // One reason for every stock: the line above the list says it, so the rows don't repeat it.
      const reasons = Object.values(state.run.notChecked?.byReason || {}).filter(Boolean).length;
      body.rows.forEach(row => {
        const item = el('li');
        item.append(el('strong', null, row.symbol));
        if (reasons !== 1) item.append(el('span', null, i18n.t(`screener.notChecked.${row.reason}`)));
        if (row.lastData) item.append(el('span', 'sc-muted', i18n.t('screener.notChecked.lastData', shortDay(String(row.lastData).slice(0, 10)))));
        list.append(item);
      });
      if (body.page + 1 < body.pages) {
        const next = el('button', 'btn-secondary sc-more', i18n.t('screener.notChecked.more'));
        next.type = 'button';
        next.addEventListener('click', () => loadNotChecked(body.page + 1));
        nodes.notCheckedBody.append(next);
      }
    } catch (error) {
      if (more) more.disabled = false;
      showProblem(error.message);
    }
  }

  // ------------------------------------------------------------------ phone: fold the setup after a run

  function foldSetup(run) {
    if (!phone.matches) return;
    const universe = run.universe?.name || selectedUniverse()?.name || '';
    nodes.foldedText.textContent = [universe, currentRuleName()].filter(Boolean).join(' · ');
    nodes.folded.hidden = false;
    nodes.setupBody.hidden = true;
  }

  function unfoldSetup() {
    nodes.folded.hidden = true;
    nodes.setupBody.hidden = false;
  }

  nodes.unfold.addEventListener('click', () => {
    unfoldSetup();
    nodes.universe.focus();
  });
  phone.addEventListener?.('change', event => { if (!event.matches) unfoldSetup(); });

  // ------------------------------------------------------------------ recent screens

  let recentMenu = null;

  async function refreshRecent() {
    let runs;
    try {
      runs = (await api('/api/screens/runs')).body.runs || [];
    } catch {
      return;
    }
    recentMenu?.remove();
    recentMenu = null;
    if (!runs.length) return;
    const details = el('details', 'sc-recent');
    const summary = el('summary', 'btn-secondary sc-recent-button');
    summary.append(el('span', null, i18n.t('screener.recent')), text.icon('chevron', 'ca-icon'));
    const panel = el('div', 'sc-recent-panel');
    const list = el('ul', 'sc-recent-list');
    runs.forEach(run => {
      const item = el('li');
      const button = el('button', 'sc-recent-item');
      button.type = 'button';
      const preset = state.catalog?.presets.find(entry => entry.id === run.presetId);
      button.append(el('strong', null, [run.universe?.name, run.savedName || (preset ? presetName(preset) : i18n.t('screener.recentCustom'))].filter(Boolean).join(' · ')),
        el('span', 'sc-muted', [run.dataDay ? shortDay(run.dataDay) : null, run.matched != null ? i18n.plural('screener.recentMatched', run.matched, i18n.number(run.matched)) : null,
          time(run.createdAt)].filter(Boolean).join(' · ')));
      button.addEventListener('click', () => {
        details.open = false;
        openRun(run.id);
      });
      item.append(button);
      list.append(item);
    });
    panel.append(list);
    details.append(summary, panel);
    details.addEventListener('keydown', event => {
      if (event.key === 'Escape' && details.open) {
        details.open = false;
        summary.focus();
      }
    });
    nodes.recentSlot.append(details);
    recentMenu = details;
  }

  document.addEventListener('click', event => {
    if (recentMenu?.open && !recentMenu.contains(event.target)) recentMenu.open = false;
  });

  /** The quota line, and with {@code lists} the list picker too (a list was just made); the chosen list stays chosen. */
  async function refreshCatalogQuota({ lists = false } = {}) {
    try {
      const { body } = await api('/api/screens/catalog');
      state.catalog.quota = body.quota;
      if (lists) {
        const chosen = nodes.universe.value;
        state.catalog.watchlists = body.watchlists;
        renderUniverses();
        if ([...nodes.universe.options].some(option => option.value === chosen)) nodes.universe.value = chosen;
        renderUniverseNote();
      }
      renderQuota();
    } catch { /* the quota line keeps its last value */ }
  }

  // ------------------------------------------------------------------ start

  async function init() {
    try {
      const [screens, alertsCatalog] = await Promise.all([api('/api/screens/catalog'), text.catalog()]);
      state.catalog = screens.body;
      state.definitions = alertsCatalog.byType;
    } catch (error) {
      nodes.universe.replaceChildren(new Option(i18n.t('screener.error.load'), ''));
      showProblem(error.message || i18n.t('screener.error.load'));
      return;
    }
    renderUniverses();
    renderQuickKinds();
    renderPresets();
    renderQuota();
    if (nodes.builderLink) nodes.builderLink.href = builderUrl(false);
    state.builderRule = ruleFromBuilder();
    state.pickAlert = state.builderRule ? BUILDER : root.dataset.alert || null;
    if (root.dataset.fromBuilder || root.dataset.alert) {
      // Read once: a reload or a shared link doesn't bring the rule back.
      const url = new URL(window.location.href);
      url.searchParams.delete('from');
      url.searchParams.delete('alert');
      window.history.replaceState(null, '', url.pathname + url.search);
    }
    if (root.dataset.saved) {
      openSaved(Number(root.dataset.saved));
    } else if (state.pickAlert) {
      selectTab('alert');
      loadSaved();
    } else {
      selectTab('presets');
      loadSaved();
    }
    refreshRecent();
    if (root.dataset.run) openRun(root.dataset.run);
  }

  init();

  // navigate is how the page leaves for the builder; tests replace it, as a test page cannot follow a link.
  window.StockWatchScreener = { quickDefinition, alertProblem, kindBadge, navigate: url => window.location.assign(url) };
})();
