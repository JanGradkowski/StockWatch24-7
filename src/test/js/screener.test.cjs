// The screener page script against a stubbed API: the picker and its data-age line, the presets and quick filter,
// starting a run, polling it, and the results with their sort state, chips and not-checked reasons.
const { test, afterEach } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const { JSDOM } = require('jsdom');
const { StockWatchI18n } = require('./i18n-stub.cjs');

const TEXT = fs.readFileSync('src/main/resources/static/js/custom-alert-text.js', 'utf8');
const PAGE = fs.readFileSync('src/main/resources/static/js/screener.js', 'utf8');
const TEMPLATE = fs.readFileSync('src/main/resources/templates/screener.html', 'utf8');
const EXAMPLES = JSON.parse(fs.readFileSync('src/main/resources/custom-alerts/examples.json', 'utf8'));
const SCREEN_ONLY = JSON.parse(fs.readFileSync('src/main/resources/screener/presets.json', 'utf8'));

const INDICATORS = [
  { type: 'RSI', shortName: 'RSI', inputs: [{ key: 'period', kind: 'INTEGER', defaultValue: 14 }], outputs: ['value'] },
  { type: 'SMA', shortName: 'SMA', inputs: [{ key: 'period', kind: 'INTEGER', defaultValue: 20 }], outputs: ['value'] },
  { type: 'EMA', shortName: 'EMA', inputs: [{ key: 'period', kind: 'INTEGER', defaultValue: 9 }], outputs: ['value'] }
];

const presets = () => [
  ...EXAMPLES.filter(example => example.screenable).map(example => ({ id: example.id, source: 'example', kinds: [], side: example.side, definition: example.definition })),
  ...SCREEN_ONLY.map(preset => ({ id: preset.id, source: 'screener', kinds: [], side: preset.side, definition: preset.definition }))
];

const CATALOG = {
  indexes: [{ id: 'sp500', name: 'S&P 500', members: 503, state: 'NOT_PREPARED' }],
  watchlists: [
    { id: 7, name: 'Tech', members: 60, usMembers: 56, newestDay: '2026-12-14', current: 38 },
    { id: 8, name: 'Europe', members: 3, usMembers: 0, newestDay: null, current: 0 }
  ],
  presets: presets(), kinds: ['VALUE', 'PATTERN', 'DIVERGENCE'],
  limits: { members: 600, listed: 100, pageSize: 50, computedPerDay: 30, runsPerDay: 200 },
  quota: { computedLeft: 28, runsLeft: 198, resetsAt: '2026-12-15T00:00:00Z' }, settings: 'FACTORY'
};

function doneRun(extra = {}) {
  const definition = CATALOG.presets[0].definition;
  const ids = definition.groups.flatMap(group => group.conditions.map(condition => condition.id));
  return {
    id: '11111111-2222-3333-4444-555555555555', status: 'DONE', computed: true, progress: { done: 56, total: 56 }, queueAhead: null, pollAfterMs: null,
    dataDay: '2026-12-14', settings: 'FACTORY', sort: 'change,desc', presetId: CATALOG.presets[0].id,
    universe: { kind: 'WATCHLIST', id: 7, name: 'Tech', members: 60 }, checked: 38, matched: 2, listed: 2, newerData: 0, preparing: 3,
    notChecked: { total: 22, byReason: { PREPARING: 3, STALE: 15, NOT_US: 4 } }, page: 0, pages: 1,
    rows: [
      { symbol: 'NVDA', name: 'NVIDIA Corp', close: 180.5, changePercent: 2.25, conditionsMet: ids.length, totalConditions: ids.length,
        conditions: ids.map(id => ({ id, passed: true })), followed: true, watchlistIds: [7] },
      { symbol: 'AMD', name: 'Advanced Micro Devices', close: 120, changePercent: -1.5, conditionsMet: ids.length, totalConditions: ids.length,
        conditions: ids.map(id => ({ id, passed: true })), followed: false, watchlistIds: [7] }
    ],
    error: null, expired: false, definition, ...extra
  };
}

// A failed assertion skips a test's own close(); this closes every page, so no polling timer keeps the run alive.
const opened = [];
afterEach(() => opened.splice(0).forEach(window => window.close()));

function load({ routes = {}, url = 'https://stockwatch.test/screener', data = '' } = {}) {
  const html = TEMPLATE.replace(/<script[^>]*><\/script>/g, '').replace('data-screener', `data-screener ${data}`);
  const dom = new JSDOM(html, { runScripts: 'outside-only', url });
  const { window } = dom;
  opened.push(window);
  const requests = [];
  window.StockWatchI18n = StockWatchI18n;
  window.matchMedia = () => ({ matches: false, addEventListener() {} });
  window.fetch = async (path, options = {}) => {
    const key = `${options.method || 'GET'} ${String(path).replace(/\?.*$/, '')}`;
    requests.push({ key, path: String(path), body: options.body ? JSON.parse(options.body) : null });
    const route = routes[key] || {
      'GET /api/screens/catalog': () => ({ status: 200, body: CATALOG }),
      'GET /api/custom-alerts/catalog': () => ({ status: 200, body: { indicators: INDICATORS, examples: EXAMPLES } }),
      'GET /api/screens/runs': () => ({ status: 200, body: { runs: [] } })
    }[key];
    if (!route) return { ok: false, status: 404, redirected: false, url: String(path), json: async () => ({ error: 'Not found' }) };
    const { status, body } = route(options);
    return { ok: status < 400, status, redirected: false, url: String(path), json: async () => body };
  };
  window.eval(TEXT);
  window.eval(PAGE);
  return { dom, window, document: window.document, requests };
}

const settle = (window, ms = 0) => new Promise(resolve => window.setTimeout(resolve, ms));
async function ready(window) {
  for (let i = 0; i < 20; i++) {
    await settle(window);
    if (!window.document.querySelector('[data-sc-run]').disabled) return;
  }
}

test('the picker lists the watchlists with their size and says how current the chosen list is', async () => {
  const { dom, window, document } = load({ data: 'data-watchlist="7"' });
  await ready(window);
  const select = document.querySelector('[data-sc-universe]');
  assert.equal(select.value, 'watchlist:7');
  assert.deepEqual([...select.querySelectorAll('optgroup')[0].children].map(option => option.textContent), ['Tech · 60 stocks', 'Europe · 3 stocks']);
  const index = select.querySelector('option[value="index:sp500"]');
  assert.ok(index.disabled, 'indexes wait for their nightly data');
  const note = document.querySelector('[data-sc-universe-note]').textContent;
  assert.match(note, /38 of 56 stocks have data for the close of Dec 14\./);
  assert.match(note, /Keep this list current/);
  assert.match(note, /4 of 60 stocks are outside the US/);
  select.value = 'watchlist:8';
  select.dispatchEvent(new window.Event('change'));
  assert.match(document.querySelector('[data-sc-universe-note]').textContent, /no US stocks/);
  assert.ok(document.querySelector('[data-sc-run]').disabled, 'a list without US stocks cannot be screened');
  dom.window.close();
});

test('presets are the screenable examples plus the screen-only ones, each named and described', async () => {
  const { dom, window, document } = load();
  await ready(window);
  const cards = [...document.querySelectorAll('.sc-preset')];
  assert.equal(cards.length, CATALOG.presets.length);
  cards.forEach(card => {
    assert.ok(card.querySelector('.sc-preset-name').textContent.trim());
    assert.ok(card.querySelector('.sc-preset-text').textContent.trim());
    assert.doesNotMatch(card.textContent, /undefined|\{\d\}/);
  });
  assert.ok(cards[0].querySelector('input').checked, 'the first example is chosen');
  assert.equal(cards.filter(card => !card.hidden).length, 4, 'four cards, so Run screen stays near');
  const more = document.querySelector('.sc-presets-more');
  assert.equal(more.textContent, `Show all ${CATALOG.presets.length} examples`);
  more.click();
  assert.equal([...document.querySelectorAll('.sc-preset')].filter(card => !card.hidden).length, CATALOG.presets.length);
  assert.equal(document.querySelector('.sc-presets-more'), null);
  assert.equal(document.activeElement, document.querySelectorAll('.sc-preset input')[4], 'focus lands on the first card that was folded');
  assert.ok(document.querySelector('[data-sc-rule] .ca-chip'), 'the rule shows as chips');
  dom.window.close();
});

test('the quick filter writes the rule as the builder does, confirmed candlesticks by default', async () => {
  const { dom, window, document } = load();
  await ready(window);
  // The rule is built in the page's realm; JSON compares it by value.
  const quick = () => JSON.parse(JSON.stringify(window.StockWatchScreener.quickDefinition()));
  let condition = quick().groups[0].conditions[0];
  assert.deepEqual({ kind: condition.kind, family: condition.family, status: condition.status, window: condition.window },
    { kind: 'PATTERN', family: 'CANDLESTICK', status: 'CONFIRMED', window: { mode: 'ANY', candles: 3 } });
  const kind = document.querySelector('[data-sc-quick="kind"]');
  kind.value = 'AVERAGE';
  kind.dispatchEvent(new window.Event('change'));
  condition = quick().groups[0].conditions[0];
  assert.equal(condition.operator, 'ABOVE');
  assert.equal(condition.compare.parameters.period, 200);
  assert.ok(!document.querySelector('[data-sc-quick-for="average"]').hidden);
  assert.ok(document.querySelector('[data-sc-quick-for="pattern"]').hidden);
  kind.value = 'DIVERGENCE';
  kind.dispatchEvent(new window.Event('change'));
  assert.equal(quick().groups[0].conditions[0].kind, 'DIVERGENCE');
  dom.window.close();
});

test('alerts on other closes or with filings cannot be screened', async () => {
  const { dom, window } = load();
  await ready(window);
  const problem = window.StockWatchScreener.alertProblem;
  const rule = kind => ({ groups: [{ conditions: [{ kind }] }] });
  assert.match(problem({ intervals: ['WEEKLY'], definition: rule('VALUE') }), /weekly or monthly/);
  assert.match(problem({ intervals: ['DAILY'], definition: rule('INSIDER') }), /insider/);
  assert.equal(problem({ intervals: ['DAILY', 'WEEKLY'], definition: rule('PATTERN') }), null);
  dom.window.close();
});

test('a finished run lists its matches with the sort state, chips, followed tag and not-checked reasons', async () => {
  const run = doneRun();
  const { dom, window, document, requests } = load({ routes: { 'POST /api/screens/runs': () => ({ status: 200, body: run }) } });
  await ready(window);
  document.querySelector('[data-sc-run]').click();
  await settle(window, 5);
  const start = requests.find(request => request.key === 'POST /api/screens/runs');
  assert.deepEqual(start.body.universe, { kind: 'WATCHLIST', watchlistId: 7 });
  assert.equal(start.body.presetId, CATALOG.presets[0].id);
  assert.equal(start.body.interval, 'DAILY');
  assert.ok(!document.querySelector('[data-sc-results]').hidden);
  assert.match(document.querySelector('[data-sc-data-line]').textContent, /close of .*Dec 14, 2026.*\(US\) · 38 of 60 checked/);
  assert.match(document.querySelector('[data-sc-summary]').textContent, /2 of 38 checked stocks match, sorted by change, largest first/);
  assert.match(document.querySelector('[data-sc-notices]').textContent, /Preparing patterns for 3 stocks/);
  const rows = document.querySelectorAll('.sc-table tbody tr');
  assert.equal(rows.length, 2);
  assert.match(rows[0].textContent, /NVDA/);
  assert.match(rows[0].textContent, /Followed/);
  assert.match(rows[0].querySelector('.sc-change').textContent, /^\+2\.25?%$/);
  assert.ok(rows[1].querySelector('.sc-change').classList.contains('is-down'));
  assert.ok(rows[0].querySelector('.sc-why .ca-chip'));
  assert.equal(document.querySelector('th[aria-sort="descending"]').textContent, 'Change');
  assert.equal(document.querySelectorAll('th[aria-sort]').length, 2, 'conditions met sorts only rules that can match in part');
  assert.equal(document.querySelector('[data-sc-not-checked-summary]').textContent, 'Not checked (22)');
  assert.match(document.querySelector('[data-sc-not-checked-body]').textContent, /Preparing patterns: 3.*No data for this close yet: 15.*Outside the US: 4/);
  assert.ok(document.querySelector('[data-sc-pager]').hidden);
  assert.equal(window.location.search, `?run=${run.id}`);
  dom.window.close();
});

test('clicking a column heading re-sorts the same run without running it again', async () => {
  const run = doneRun();
  let sortBody = null;
  const { dom, window, document, requests } = load({ routes: {
    'POST /api/screens/runs': () => ({ status: 200, body: run }),
    [`POST /api/screens/runs/${run.id}/sort`]: options => {
      sortBody = JSON.parse(options.body);
      return { status: 200, body: doneRun({ sort: 'symbol,asc', rows: [...run.rows].reverse() }) };
    }
  } });
  await ready(window);
  document.querySelector('[data-sc-run]').click();
  await settle(window, 5);
  [...document.querySelectorAll('.sc-sort')].find(button => button.textContent === 'Stock').click();
  await settle(window, 5);
  assert.deepEqual(sortBody, { sort: 'symbol,asc' });
  assert.equal(requests.filter(request => request.key === 'POST /api/screens/runs').length, 1);
  assert.equal(document.querySelector('th[aria-sort="ascending"]').textContent, 'Stock');
  assert.match(document.querySelector('.sc-table tbody tr').textContent, /AMD/);
  dom.window.close();
});

test('a running screen shows its progress and polls until it is done', async () => {
  const run = doneRun();
  let polls = 0;
  const { dom, window, document } = load({ routes: {
    'POST /api/screens/runs': () => ({ status: 202, body: { ...doneRun(), status: 'RUNNING', progress: { done: 3, total: 10 }, pollAfterMs: 1, rows: [], checked: null, matched: null } }),
    [`GET /api/screens/runs/${run.id}`]: () => { polls++; return { status: 200, body: run }; }
  } });
  await ready(window);
  document.querySelector('[data-sc-run]').click();
  await settle(window, 2);
  // The first answer is shown before the poll lands.
  for (let i = 0; i < 20 && !polls; i++) await settle(window, 5);
  assert.ok(polls >= 1, 'the page asked again');
  await settle(window, 5);
  assert.ok(document.querySelector('[data-sc-progress]').hidden, 'the progress goes once the run is done');
  assert.equal(document.querySelectorAll('.sc-table tbody tr').length, 2);
  dom.window.close();
});

test('the progress line says how far the run is', async () => {
  const { dom, window, document } = load({ routes: {
    'POST /api/screens/runs': () => ({ status: 202, body: { ...doneRun(), status: 'RUNNING', progress: { done: 3, total: 10 }, pollAfterMs: 60000, rows: [] } })
  } });
  await ready(window);
  document.querySelector('[data-sc-run]').click();
  await settle(window, 5);
  assert.ok(!document.querySelector('[data-sc-progress]').hidden);
  assert.equal(document.querySelector('[data-sc-progress-text]').textContent, 'Checking 3 of 10 stocks…');
  assert.equal(document.querySelector('[data-sc-progress-bar]').value, 3);
  assert.ok(document.querySelector('[data-sc-run]').disabled, 'one screen at a time');
  dom.window.close();
});

test('a refusal keeps the rule and offers the running screen', async () => {
  const { dom, window, document } = load({ routes: {
    'POST /api/screens/runs': () => ({ status: 409, body: { error: 'One of your screens is already running.', activeRunId: 'abc' } })
  } });
  await ready(window);
  document.querySelector('[data-sc-run]').click();
  await settle(window, 5);
  const status = document.querySelector('[data-sc-status]');
  assert.match(status.textContent, /already running/);
  assert.ok([...status.querySelectorAll('button')].some(button => button.textContent === 'Open the running screen'));
  assert.ok(document.querySelector('.sc-preset input:checked'), 'the chosen rule stays');
  assert.ok(!document.querySelector('[data-sc-run]').disabled);
  dom.window.close();
});

test('an empty result says so on the data day and suggests what to try', async () => {
  const { dom, window, document } = load({ routes: {
    'POST /api/screens/runs': () => ({ status: 200, body: doneRun({ matched: 0, listed: 0, rows: [], preparing: 0, notChecked: { total: 0, byReason: {} } }) })
  } });
  await ready(window);
  document.querySelector('[data-sc-run]').click();
  await settle(window, 5);
  assert.match(document.querySelector('[data-sc-summary]').textContent, /No stocks match on the close of Dec 14\. Try a longer window/);
  assert.equal(document.querySelector('.sc-table'), null);
  assert.ok(document.querySelector('[data-sc-not-checked]').hidden);
  dom.window.close();
});

// ------------------------------------------------------------------ from a screen to an alert or a list (plan §8)

const ROOM = {
  listed: 100, matched: 314, alertsLeft: 3, maximumAlerts: 25,
  listedMatches: { stocks: 100, newForYou: 12, roomForYou: 240, newGlobally: 5, roomGlobally: 100, fits: true },
  watchlist: { id: 7, name: 'Tech', allowsCustomAlerts: true,
    alert: { stocks: 60, newForYou: 50, roomForYou: 40, newGlobally: 0, roomGlobally: 100, fits: false } }
};

async function finished(routes = {}, run = doneRun({ matched: 314, listed: 100 })) {
  const page = load({ routes: { 'POST /api/screens/runs': () => ({ status: 200, body: run }), ...routes } });
  const { window, document } = page;
  window.HTMLDialogElement.prototype.showModal = function () { this.open = true; };
  window.HTMLDialogElement.prototype.close = function () { this.open = false; this.dispatchEvent(new window.Event('close')); };
  page.visited = [];
  await ready(window);
  window.StockWatchScreener.navigate = url => page.visited.push(url);
  document.querySelector('[data-sc-run]').click();
  await settle(window, 5);
  page.action = label => [...document.querySelectorAll('.sc-action')].find(button => button.textContent === label);
  page.dialog = () => document.querySelector('dialog.sc-dialog');
  return { ...page, run };
}

test('a screen leads to an alert on its listed matches through a new list, with the room each choice needs', async () => {
  let created = null;
  const page = await finished({
    'GET /api/screens/runs/11111111-2222-3333-4444-555555555555/alert-room': () => ({ status: 200, body: ROOM }),
    'POST /api/screens/runs/11111111-2222-3333-4444-555555555555/watchlist': options => {
      created = JSON.parse(options.body);
      return { status: 201, body: { id: 31, name: created.name, stocks: 100 } };
    }
  });
  const { window, document } = page;
  assert.ok(!document.querySelector('[data-sc-actions]').hidden);
  page.action('Create alert…').click();
  await settle(window, 5);
  const dialog = page.dialog();
  assert.ok(dialog.open);
  const choices = [...dialog.querySelectorAll('.sc-choice')];
  assert.equal(choices[0].querySelector('.sc-choice-title').textContent, 'The 100 listed stocks (of 314 matches)');
  assert.match(choices[0].textContent, /12 of them are new to your monitoring/);
  assert.ok(choices[0].querySelector('input').checked, 'the first choice that fits is chosen');
  assert.equal(choices[1].querySelector('.sc-choice-title').textContent, 'The whole list “Tech” (60 stocks)');
  assert.ok(choices[1].querySelector('input').disabled, 'a choice that does not fit cannot be picked');
  assert.equal(choices[1].querySelector('.sc-choice-problem').textContent, 'Needs room for 50 more stocks; your account has room for 40.');
  const name = dialog.querySelector('.sc-dialog-field input');
  assert.ok(!name.closest('label').hidden, 'the new list is named here');
  assert.match(name.value, /^Oversold bounce, /);
  [...dialog.querySelectorAll('button')].find(button => button.textContent === 'Continue in the builder').click();
  await settle(window, 5);
  assert.equal(created.name, name.value);
  assert.deepEqual(page.visited, ['/custom-alerts/new?from=screen&watchlistId=31']);
  const draft = JSON.parse(window.sessionStorage.getItem('stockwatch.screen.draft'));
  assert.equal(draft.name, 'Oversold bounce');
  assert.equal(draft.runId, page.run.id);
  assert.deepEqual(draft.intervals, ['DAILY']);
  assert.deepEqual(draft.definition, page.run.definition);
});

test('the whole list is offered only where it allows custom alerts, and no choice shows past the alert limit', async () => {
  const notAllowed = { ...ROOM, watchlist: { ...ROOM.watchlist, allowsCustomAlerts: false, alert: { ...ROOM.watchlist.alert, fits: true, newForYou: 0 } } };
  let room = notAllowed;
  const page = await finished({ 'GET /api/screens/runs/11111111-2222-3333-4444-555555555555/alert-room': () => ({ status: 200, body: room }) });
  const { window, document } = page;
  page.action('Create alert…').click();
  await settle(window, 5);
  let whole = page.dialog().querySelectorAll('.sc-choice')[1];
  assert.ok(whole.querySelector('input').disabled);
  assert.match(whole.textContent, /doesn't allow custom alerts/);
  page.dialog().close();
  assert.equal(document.activeElement, page.action('Create alert…'), 'focus goes back to the button');

  room = { ...ROOM, watchlist: { ...ROOM.watchlist, alert: { ...ROOM.watchlist.alert, fits: true, newForYou: 0 } } };
  page.action('Create alert…').click();
  await settle(window, 5);
  whole = page.dialog().querySelectorAll('.sc-choice')[1];
  assert.match(whole.textContent, /You already follow all of them/);
  whole.querySelector('input').click();
  assert.ok(page.dialog().querySelector('.sc-dialog-field').hidden, 'no new list to name');
  [...page.dialog().querySelectorAll('button')].find(button => button.textContent === 'Continue in the builder').click();
  await settle(window, 5);
  assert.deepEqual(page.visited, ['/custom-alerts/new?from=screen&watchlistId=7']);

  room = { ...ROOM, alertsLeft: 0 };
  page.dialog()?.close();
  page.action('Create alert…').click();
  await settle(window, 5);
  assert.match(page.dialog().textContent, /You have 25 active custom alerts/);
  assert.equal(page.dialog().querySelectorAll('.sc-choice').length, 0);
  assert.ok([...page.dialog().querySelectorAll('button')].find(button => button.textContent === 'Continue in the builder').disabled);
});

test('"Make a list" saves the listed matches as a watchlist and links to it; a row starts an alert for its stock', async () => {
  let catalogReads = 0;
  const page = await finished({
    'POST /api/screens/runs/11111111-2222-3333-4444-555555555555/watchlist': () => ({ status: 201, body: { id: 31, name: 'Oversold bounce, Dec 14', stocks: 100 } }),
    'GET /api/screens/catalog': () => {
      catalogReads++;
      return { status: 200, body: catalogReads < 2 ? CATALOG : { ...CATALOG, watchlists: [...CATALOG.watchlists, { id: 31, name: 'Oversold bounce, Dec 14', members: 100, usMembers: 100, newestDay: '2026-12-14', current: 100 }] } };
    }
  });
  const { window, document } = page;
  page.action('Make a list…').click();
  const dialog = page.dialog();
  assert.match(dialog.textContent, /The new watchlist gets the 100 listed stocks \(of 314 matches\)\./);
  [...dialog.querySelectorAll('button')].find(button => button.textContent === 'Create list').click();
  await settle(window, 10);
  assert.ok(!page.dialog(), 'the dialog closes');
  const status = document.querySelector('[data-sc-status]');
  assert.match(status.textContent, /Created “Oversold bounce, Dec 14” with 100 stocks\./);
  assert.equal(status.querySelector('a').getAttribute('href'), '/watchlists/31');
  await settle(window, 10);
  assert.ok(document.querySelector('[data-sc-universe] option[value="watchlist:31"]'), 'the new list can be screened next');
  assert.equal(document.querySelector('[data-sc-universe]').value, 'watchlist:7', 'the chosen list stays chosen');

  const menu = document.querySelector('.sc-table tbody tr .sc-col-actions');
  [...menu.querySelectorAll('button')].find(button => button.textContent === 'Create alert for NVDA').click();
  await settle(window, 5);
  assert.deepEqual(page.visited, ['/custom-alerts/new?from=screen&symbol=NVDA']);
  assert.equal(JSON.parse(window.sessionStorage.getItem('stockwatch.screen.draft')).name, 'Oversold bounce');
});

test('the Recent menu lists the screens of the last 7 days and opens one', async () => {
  const run = doneRun();
  const recent = { id: run.id, status: 'DONE', createdAt: '2026-12-15T09:30:00Z', universe: { kind: 'WATCHLIST', id: 7, name: 'Tech', members: 0 },
    dataDay: '2026-12-14', presetId: CATALOG.presets[0].id, sort: 'change,desc', matched: 2, checked: 38, definition: run.definition };
  const { window, document, requests } = load({ routes: {
    'GET /api/screens/runs': () => ({ status: 200, body: { runs: [recent] } }),
    [`GET /api/screens/runs/${run.id}`]: () => ({ status: 200, body: run })
  } });
  await ready(window);
  await settle(window);
  const menu = document.querySelector('.sc-recent');
  assert.ok(menu, 'the menu shows once there is a recent screen');
  const item = menu.querySelector('.sc-recent-item');
  assert.match(item.textContent, /^Tech · /);
  assert.match(item.textContent, /2 matches/);
  item.click();
  for (let i = 0; i < 5; i++) await settle(window);
  assert.ok(requests.some(request => request.key === `GET /api/screens/runs/${run.id}`), 'choosing it reads that run');
  assert.equal(document.querySelector('[data-sc-results]').hidden, false);
  assert.equal(document.querySelectorAll('.sc-table tbody tr').length, 2);
});
