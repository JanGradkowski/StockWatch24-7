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
        conditions: ids.map(id => ({ id, passed: true })), followed: true, watchlistIds: [7], latestSignalAt: 1797206400, signalAge: 0,
        sparkline: { path: 'M0.0 30.0 L50.0 16.0 L100.0 2.0', rising: true } },
      { symbol: 'AMD', name: 'Advanced Micro Devices', close: 120, changePercent: -1.5, conditionsMet: ids.length, totalConditions: ids.length,
        conditions: ids.map(id => ({ id, passed: true })), followed: false, watchlistIds: [7], latestSignalAt: 1796947200, signalAge: 3 }
    ],
    error: null, expired: false, definition, ...extra
  };
}

// A failed assertion skips a test's own close(); this closes every page, so no polling timer keeps the run alive.
const opened = [];
afterEach(() => opened.splice(0).forEach(window => window.close()));

function load({ routes = {}, url = 'https://stockwatch.test/screener', data = '', local = {} } = {}) {
  const html = TEMPLATE.replace(/<script[^>]*><\/script>/g, '').replace('data-screener', `data-screener ${data}`);
  const dom = new JSDOM(html, { runScripts: 'outside-only', url });
  const { window } = dom;
  opened.push(window);
  Object.entries(local).forEach(([key, value]) => window.localStorage.setItem(key, value));
  const requests = [];
  window.StockWatchI18n = StockWatchI18n;
  window.matchMedia = () => ({ matches: false, addEventListener() {} });
  window.fetch = async (path, options = {}) => {
    const key = `${options.method || 'GET'} ${String(path).replace(/\?.*$/, '')}`;
    requests.push({ key, path: String(path), body: options.body ? JSON.parse(options.body) : null });
    const route = routes[key] || {
      'GET /api/screens/catalog': () => ({ status: 200, body: CATALOG }),
      'GET /api/custom-alerts/catalog': () => ({ status: 200, body: { indicators: INDICATORS, examples: EXAMPLES } }),
      'GET /api/screens/runs': () => ({ status: 200, body: { runs: [] } }),
      'GET /api/screens/saved': () => ({ status: 200, body: { screens: [], max: 25 } })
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
  assert.doesNotMatch(note, /refreshed nightly/, 'only a server that refreshes screened lists says so');
  select.value = 'watchlist:8';
  select.dispatchEvent(new window.Event('change'));
  assert.match(document.querySelector('[data-sc-universe-note]').textContent, /no US stocks/);
  assert.ok(document.querySelector('[data-sc-run]').disabled, 'a list without US stocks cannot be screened');
  dom.window.close();
});

test('a server that refreshes screened lists says so under a list with US stocks', async () => {
  const { dom, window, document } = load({ routes: {
    'GET /api/screens/catalog': () => ({ status: 200, body: { ...CATALOG, screenedListsRefreshed: true } })
  } });
  await ready(window);
  assert.match(document.querySelector('[data-sc-universe-note]').textContent, /Once you screen this list, its stocks are refreshed nightly for a week, as capacity allows\./);
  const select = document.querySelector('[data-sc-universe]');
  select.value = 'watchlist:8';
  select.dispatchEvent(new window.Event('change'));
  assert.doesNotMatch(document.querySelector('[data-sc-universe-note]').textContent, /refreshed nightly/, 'not under a list with nothing to refresh');
  dom.window.close();
});

// PR C2: index screens over the nightly prepared days.
const INDEXES = [
  { id: 'sp500', name: 'S&P 500', members: 503, state: 'NOT_PREPARED', readyDay: null, preparingDay: null, current: 0 },
  { id: 'nasdaq100', name: 'Nasdaq-100', members: 101, state: 'PREPARING', readyDay: null, preparingDay: '2026-12-15', current: 0 },
  { id: 'dow', name: 'Dow Jones', members: 30, state: 'UPDATING', readyDay: '2026-12-14', preparingDay: '2026-12-15', current: 28 }
];

test('a prepared index can be picked, run and saved; one updating tonight says what waits', async () => {
  const catalog = { ...CATALOG, watchlists: [], indexes: INDEXES };
  const run = doneRun({ universe: { kind: 'INDEX', id: 'dow', name: 'Dow Jones', members: 30 } });
  const { window, document, requests } = load({ routes: {
    'GET /api/screens/catalog': () => ({ status: 200, body: catalog }),
    'POST /api/screens/runs': () => ({ status: 200, body: run })
  } });
  await ready(window);
  const select = document.querySelector('[data-sc-universe]');
  assert.equal(select.value, 'index:dow', 'without watchlists the prepared index is chosen');
  assert.ok(!select.disabled);
  assert.equal(select.querySelector('option[value=""]'), null, 'no "no watchlists" placeholder when an index can run');
  assert.equal(select.querySelector('option[value="index:dow"]').textContent, 'Dow Jones · 30 stocks · close of Dec 14, updating tonight');
  assert.ok(select.querySelector('option[value="index:nasdaq100"]').disabled, 'an index with no prepared day yet waits');
  assert.match(select.querySelector('option[value="index:nasdaq100"]').textContent, /preparing tonight's data/);
  assert.ok(select.querySelector('option[value="index:sp500"]').disabled);
  const note = document.querySelector('[data-sc-universe-note]').textContent;
  assert.match(note, /Close of Dec 14, prepared overnight for 28 of 30 stocks\./);
  assert.match(note, /The close of Dec 15 is being prepared\. Until it's ready, screens use Dec 14 and pattern screens wait\./);
  const hint = document.querySelector('[data-sc-run-hint]');
  assert.ok(!hint.hidden, 'the default example has pattern conditions');
  assert.equal(hint.textContent, "Pattern and outlook rules on this index wait for tonight's data. Results already worked out for Dec 14 still open.");
  document.querySelector('[data-sc-tab="quick"]').click();
  const kind = document.querySelector('[data-sc-quick="kind"]');
  kind.value = 'AVERAGE';
  kind.dispatchEvent(new window.Event('change'));
  assert.ok(hint.hidden, 'a value rule reads the ready day');
  document.querySelector('[data-sc-run]').click();
  await settle(window, 5);
  const start = requests.find(request => request.key === 'POST /api/screens/runs');
  assert.deepEqual(start.body.universe, { kind: 'INDEX', id: 'dow' });
  assert.ok([...document.querySelectorAll('.sc-action')].some(button => button.textContent === 'Save screen…'), 'an index screen can be saved');
});

test('a saved index screen picks its index, and waits on a server that does not prepare it', async () => {
  const catalog = { ...CATALOG, indexes: INDEXES };
  const screens = [
    { ...SAVED_INDEX, id: 51, name: 'Dow momentum', indexId: 'dow', indexName: 'Dow Jones' },
    { ...SAVED_INDEX, id: 52, name: 'Big caps', indexId: 'sp500', indexName: 'S&P 500' }
  ];
  const { window, document, requests } = load({ routes: {
    'GET /api/screens/catalog': () => ({ status: 200, body: catalog }),
    'GET /api/screens/saved': () => ({ status: 200, body: { screens, max: 25 } }),
    'POST /api/screens/runs': () => ({ status: 200, body: doneRun({ savedScreenId: 51 }) })
  } });
  await ready(window);
  document.querySelector('[data-sc-tab="saved"]').click();
  await settle(window);
  const cards = [...document.querySelectorAll('.sc-saved-card')];
  assert.match(cards[0].textContent, /Dow Jones · \d+ conditions?/);
  assert.equal(document.querySelector('[data-sc-universe]').value, 'index:dow');
  assert.ok(cards[1].querySelector('input').disabled);
  assert.match(cards[1].textContent, /S&P 500 isn't prepared on this server/);
  document.querySelector('[data-sc-run]').click();
  await settle(window, 5);
  const start = requests.find(request => request.key === 'POST /api/screens/runs');
  assert.deepEqual(start.body.universe, { kind: 'INDEX', id: 'dow' });
  assert.equal(start.body.savedScreenId, 51);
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

test('with prepared outlooks the quick filter offers the outlook and results add an Outlook column', async () => {
  const outlookOption = document => document.querySelector('[data-sc-quick="kind"] option[value="OUTLOOK"]');
  const without = load();
  await ready(without.window);
  assert.ok(outlookOption(without.document).hidden && outlookOption(without.document).disabled, 'no outlook row before outlooks are prepared');
  without.dom.window.close();

  const rows = doneRun().rows;
  const run = doneRun({ outlooks: 1, rows: [{ ...rows[0], outlook: { classification: 'Strong buy outlook', score: 0.8 } }, { ...rows[1], outlook: null }] });
  let sortBody = null;
  const { dom, window, document } = load({ routes: {
    'GET /api/screens/catalog': () => ({ status: 200, body: { ...CATALOG, kinds: [...CATALOG.kinds, 'OUTLOOK'] } }),
    'POST /api/screens/runs': () => ({ status: 200, body: run }),
    [`POST /api/screens/runs/${run.id}/sort`]: options => { sortBody = JSON.parse(options.body); return { status: 200, body: { ...run, sort: sortBody.sort } }; }
  } });
  await ready(window);
  assert.ok(!outlookOption(document).hidden && !outlookOption(document).disabled);
  const kind = document.querySelector('[data-sc-quick="kind"]');
  kind.value = 'OUTLOOK';
  kind.dispatchEvent(new window.Event('change'));
  assert.ok(!document.querySelector('[data-sc-quick-for="outlook"]').hidden);
  assert.ok(document.querySelector('[data-sc-quick-for="pattern"]').hidden);
  const quick = () => JSON.parse(JSON.stringify(window.StockWatchScreener.quickDefinition())).groups[0].conditions[0];
  assert.deepEqual(quick(), { id: 'c1', negate: false, kind: 'OUTLOOK', direction: 'BUY', strength: 'STRONG' });
  const level = document.querySelector('[data-sc-quick="outlook"]');
  level.value = 'SELL.MODERATE';
  level.dispatchEvent(new window.Event('change'));
  assert.deepEqual([quick().direction, quick().strength], ['SELL', 'MODERATE']);

  document.querySelector('[data-sc-run]').click();
  await settle(window, 5);
  assert.match(document.querySelector('[data-sc-data-line]').textContent, / · Outlook: default settings$/);
  assert.deepEqual([...document.querySelectorAll('.sc-table thead th')].map(th => th.textContent), ['Stock', 'Close', 'Change', 'Outlook', 'Signal', 'Why it matched', 'Actions']);
  const cells = [...document.querySelectorAll('.sc-table tbody td.sc-col-outlook')];
  assert.deepEqual(cells.map(cell => cell.textContent), ['Strong buy +80+80 on a scale of ±100', '—'], 'a screen reader hears the scale once');
  assert.equal(cells[0].querySelector('.sc-outlook-score').getAttribute('aria-hidden'), 'true');
  assert.equal(cells[0].dataset.label, 'Outlook', 'on a phone the cell names itself');
  assert.ok(cells[1].classList.contains('is-empty'));
  [...document.querySelectorAll('.sc-sort')].find(button => button.textContent === 'Outlook').click();
  await settle(window, 5);
  assert.deepEqual(sortBody, { sort: 'outlook,desc' }, 'strongest buy first');

  // A run without outlooks keeps the four columns.
  const plain = load({ routes: { 'POST /api/screens/runs': () => ({ status: 200, body: doneRun() }) } });
  await ready(plain.window);
  plain.document.querySelector('[data-sc-run]').click();
  await settle(plain.window, 5);
  assert.equal(plain.document.querySelector('.sc-col-outlook'), null);
  assert.doesNotMatch(plain.document.querySelector('[data-sc-data-line]').textContent, /Outlook/);
  plain.dom.window.close();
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

test('a finished run lists its matches with the sort state, chips, followed and fallback tags and not-checked reasons', async () => {
  const run = doneRun();
  // Some candles behind this match came from the fallback source: checked all the same, and tagged.
  run.rows[1].fallback = true;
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
  assert.deepEqual([...rows[1].querySelectorAll('.sc-tag')].map(tag => [tag.textContent, tag.title]),
    [['Fallback data', 'Some candles behind this result come from the backup data source.']]);
  assert.doesNotMatch(rows[0].textContent, /Fallback/);
  assert.match(rows[0].querySelector('.sc-change').textContent, /^\+2\.25?%$/);
  assert.ok(rows[1].querySelector('.sc-change').classList.contains('is-down'));
  assert.ok(rows[0].querySelector('.sc-why .ca-chip'));
  assert.equal(document.querySelector('th[aria-sort="descending"]').textContent, 'Change');
  assert.deepEqual([...document.querySelectorAll('th[aria-sort]')].map(th => th.textContent), ['Stock', 'Change', 'Signal'],
    'conditions met sorts only rules that can match in part; a rule with a pattern dates its signals');
  assert.equal(rows[0].querySelector('.sc-col-signal').textContent, 'Dec 14latest close');
  assert.equal(rows[1].querySelector('.sc-col-signal').textContent, 'Dec 113 candles ago');
  const spark = rows[0].querySelector('.sc-col-close svg.sc-spark.is-up');
  assert.equal(spark.getAttribute('aria-hidden'), 'true', 'the close and change say the numbers');
  assert.equal(spark.querySelector('path').getAttribute('d'), 'M0.0 30.0 L50.0 16.0 L100.0 2.0');
  assert.equal(rows[0].querySelector('.sc-close-value').textContent, '180.50');
  assert.equal(rows[1].querySelector('.sc-spark'), null, 'a set computed before sparklines has none');
  assert.equal(document.querySelector('[data-sc-not-checked-summary]').textContent, 'Not checked (22)');
  assert.match(document.querySelector('[data-sc-not-checked-body]').textContent, /Preparing patterns: 3.*No data for this close yet: 15.*Outside the US: 4/);
  assert.ok(document.querySelector('[data-sc-pager]').hidden);
  assert.equal(window.location.search, `?run=${run.id}`);
  dom.window.close();
});

test('"Why it matched" shows what each stock measured, with the rule in the tooltip', async () => {
  const day = iso => Date.parse(`${iso}T21:00:00Z`) / 1000;
  const base = doneRun();
  const engulfing = { pattern: 'BULLISH_ENGULFING', type: 'BULLISH_ENGULFING', detectedAt: day('2026-12-11'), confirmedAt: day('2026-12-14') };
  const run = doneRun({ rows: [
    // Read on the run's day: the value alone (a constant 30 is not repeated); the pattern by name and day.
    { ...base.rows[0], conditions: [{ id: 'c1', passed: true, facts: { value: 27.44, at: day('2026-12-14') } }, { id: 'c2', passed: true, facts: engulfing }] },
    // Read earlier in the window: the day is named. No facts (an older result set): the rule, as before.
    { ...base.rows[1], conditionsMet: 1, totalConditions: 2,
      conditions: [{ id: 'c1', passed: true, facts: { value: 29.1, at: day('2026-12-11') } }, { id: 'c2', passed: false }] }
  ] });
  const { dom, window, document } = load({ routes: { 'POST /api/screens/runs': () => ({ status: 200, body: run }) } });
  await ready(window);
  document.querySelector('[data-sc-run]').click();
  await settle(window, 5);
  const [first, second] = document.querySelectorAll('.sc-table tbody tr');
  const chips = row => [...row.querySelectorAll('.sc-why .ca-chip-text')];
  assert.deepEqual(chips(first).map(chip => chip.textContent), ['RSI (14) 27.44', 'Bullish engulfing · Dec 14']);
  assert.match(chips(first)[0].title, /^RSI \(14\) .*30[\s\S]*\nRSI \(14\) 27\.44$/, 'the tooltip keeps the rule, then the reading');
  assert.ok(!first.querySelector('.sc-met'), 'every condition met needs no "2 of 2"');
  assert.deepEqual(chips(second).map(chip => chip.textContent), ['RSI (14) 29.1 · on Dec 11']);
  assert.equal(second.querySelector('.sc-met').textContent, '1 of 2 conditions met');
  dom.window.close();
});

test('a price against a line says how far apart they are, since the Close column has the price', async () => {
  const definition = { version: 1, match: 'ALL', groups: [{ id: 'g1', match: 'ALL', conditions: [{ id: 'c1', negate: false, kind: 'VALUE',
    subject: { kind: 'PRICE', field: 'CLOSE' }, operator: 'ABOVE',
    compare: { kind: 'INDICATOR', type: 'SMA', parameters: { period: 200 }, output: 'value' }, window: { mode: 'LATEST' } }] }] };
  const base = doneRun();
  const at = Date.parse('2026-12-14T21:00:00Z') / 1000;
  const run = doneRun({ definition, presetId: null, rows: [
    { ...base.rows[0], conditionsMet: 1, totalConditions: 1, conditions: [{ id: 'c1', passed: true, facts: { value: 671.65, compare: 608.6, at } }] },
    // Under the line: the same words, below.
    { ...base.rows[1], conditionsMet: 1, totalConditions: 1, conditions: [{ id: 'c1', passed: true, facts: { value: 90, compare: 100, at } }] }
  ] });
  run.definition.groups[0].conditions = [definition.groups[0].conditions[0]];
  const { dom, window, document } = load({ routes: { 'POST /api/screens/runs': () => ({ status: 200, body: run }) } });
  await ready(window);
  document.querySelector('[data-sc-run]').click();
  await settle(window, 5);
  const [first, second] = document.querySelectorAll('.sc-table tbody tr');
  assert.equal(first.querySelector('.sc-why .ca-chip-text').textContent, '10.4% above SMA (200): 608.6');
  assert.equal(second.querySelector('.sc-why .ca-chip-text').textContent, '10.0% below SMA (200): 100');
  dom.window.close();
});

test('rules of latest values have no Signal column; the Signal heading sorts the newest signals first', async () => {
  const latest = { version: 1, match: 'ALL', groups: [{ id: 'g1', match: 'ALL', conditions: [
    { id: 'c1', kind: 'VALUE', subject: { kind: 'PRICE', field: 'CLOSE' }, operator: 'ABOVE', compare: { kind: 'VALUE', value: 100 }, window: { mode: 'LATEST' } }] }] };
  const plain = load({ routes: { 'POST /api/screens/runs': () => ({ status: 200, body: doneRun({ definition: latest, presetId: null }) }) } });
  await ready(plain.window);
  plain.document.querySelector('[data-sc-run]').click();
  await settle(plain.window, 5);
  assert.ok(plain.document.querySelector('.sc-table'));
  assert.equal(plain.document.querySelector('.sc-col-signal'), null, 'every match of a latest-value rule is on the latest close');

  const run = doneRun();
  let sortBody = null;
  const { window, document } = load({ routes: {
    'POST /api/screens/runs': () => ({ status: 200, body: run }),
    [`POST /api/screens/runs/${run.id}/sort`]: options => { sortBody = JSON.parse(options.body); return { status: 200, body: { ...run, sort: sortBody.sort } }; }
  } });
  await ready(window);
  document.querySelector('[data-sc-run]').click();
  await settle(window, 5);
  [...document.querySelectorAll('.sc-sort')].find(button => button.textContent === 'Signal').click();
  await settle(window, 5);
  assert.deepEqual(sortBody, { sort: 'signal,desc' });
  assert.equal(document.querySelector('th[aria-sort="descending"]').textContent, 'Signal');
  assert.match(document.querySelector('[data-sc-summary]').textContent, /sorted by newest signal first/);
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

test('the not-checked list names each stock\'s reason, unless one reason covers them all', async () => {
  const open = async notChecked => {
    const run = doneRun({ notChecked });
    const page = load({ routes: {
      'POST /api/screens/runs': () => ({ status: 200, body: run }),
      [`GET /api/screens/runs/${run.id}/not-checked`]: () => ({ status: 200, body: { page: 0, pages: 1, rows: [
        { symbol: 'ITW', reason: 'WEEKLY_OUTDATED', lastData: '2026-08-24' },
        { symbol: 'KKR', reason: notChecked.byReason.STALE ? 'STALE' : 'WEEKLY_OUTDATED', lastData: null }
      ] } })
    } });
    await ready(page.window);
    page.document.querySelector('[data-sc-run]').click();
    await settle(page.window, 5);
    const details = page.document.querySelector('[data-sc-not-checked]');
    details.open = true;
    details.dispatchEvent(new page.window.Event('toggle'));
    await settle(page.window, 5);
    return page;
  };

  const weekly = await open({ total: 2, byReason: { WEEKLY_OUTDATED: 2 } });
  assert.match(weekly.document.querySelector('[data-sc-not-checked-body]').textContent, /^Weekly candles out of date: 2/);
  const rows = [...weekly.document.querySelectorAll('.sc-not-checked-list li')].map(item => item.textContent);
  assert.equal(rows.length, 2);
  assert.match(rows[0], /^ITWlast data .*24$/, 'the reason is said once, above the list; the date is the newest weekly candle');
  assert.equal(rows[1], 'KKR');
  weekly.dom.window.close();

  const mixed = await open({ total: 2, byReason: { STALE: 1, WEEKLY_OUTDATED: 1 } });
  const mixedRows = [...mixed.document.querySelectorAll('.sc-not-checked-list li')].map(item => item.textContent);
  assert.match(mixedRows[0], /^ITWWeekly candles out of datelast data /);
  assert.equal(mixedRows[1], 'KKRNo data for this close yet');
  mixed.dom.window.close();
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

// ------------------------------------------------------------------ saved screens (plan §7, PR D)

const SAVED = [
  { id: 41, name: 'Tech pullbacks', universeKind: 'WATCHLIST', watchlistId: 7, watchlistName: 'Tech', definition: CATALOG.presets[1].definition,
    presetId: CATALOG.presets[1].id, sort: 'symbol,asc', pinned: true, createdAt: '2026-12-10T10:00:00Z', updatedAt: '2026-12-10T10:00:00Z',
    lastRunAt: '2026-12-14T09:00:00Z' },
  { id: 42, name: 'Old list screen', universeKind: 'WATCHLIST', watchlistId: null, watchlistName: null, definition: CATALOG.presets[0].definition,
    presetId: null, sort: 'change,desc', pinned: false, createdAt: '2026-12-01T10:00:00Z', updatedAt: '2026-12-01T10:00:00Z', lastRunAt: null }
];
const copies = () => SAVED.map(screen => ({ ...screen }));
const SAVED_INDEX = { universeKind: 'INDEX', watchlistId: null, watchlistName: null, definition: CATALOG.presets[0].definition, presetId: null,
  sort: 'change,desc', pinned: false, createdAt: '2026-12-10T10:00:00Z', updatedAt: '2026-12-10T10:00:00Z', lastRunAt: null };

function stubDialogs(window) {
  window.HTMLDialogElement.prototype.showModal = function () { this.open = true; };
  window.HTMLDialogElement.prototype.close = function () { this.open = false; this.dispatchEvent(new window.Event('close')); };
}

const menuItem = (card, label) => [...card.querySelectorAll('.sc-saved-menu button')].find(button => button.textContent === label);

test('"Save screen" keeps the list, rule and sort under a name, then shows it in the Saved tab', async () => {
  let screens = [];
  const page = await finished({
    'GET /api/screens/saved': () => ({ status: 200, body: { screens, max: 25 } }),
    'POST /api/screens/saved': options => {
      const created = { ...SAVED[0], id: 43, name: JSON.parse(options.body).name, pinned: false, lastRunAt: null };
      screens = [created];
      return { status: 201, body: created };
    }
  }, doneRun());
  const { window, document, requests } = page;
  page.action('Save screen…').click();
  const dialog = page.dialog();
  assert.match(dialog.textContent, /Save this screen/);
  assert.match(dialog.textContent, /does not notify you/);
  const input = dialog.querySelector('input');
  assert.equal(input.value, 'Oversold bounce', 'the example names it');
  input.value = 'My bounce';
  input.dispatchEvent(new window.KeyboardEvent('keydown', { key: 'Enter' }));
  await settle(window, 5);
  const post = requests.find(request => request.key === 'POST /api/screens/saved');
  assert.deepEqual(post.body, { name: 'My bounce', universe: { kind: 'WATCHLIST', watchlistId: 7 }, definition: page.run.definition,
    presetId: page.run.presetId, sort: 'change,desc' });
  assert.equal(page.dialog(), null);
  assert.equal(page.action('Save screen…'), undefined, 'a saved run is not offered again');
  assert.ok(page.action('Create alert…'));
  assert.match(document.querySelector('[data-sc-status]').textContent, /Saved “My bounce”\./);
  const show = [...document.querySelectorAll('[data-sc-status] button')].find(button => button.textContent === 'Show it');
  assert.equal(document.activeElement, show);
  show.click();
  await settle(window);
  assert.equal(document.querySelector('[data-sc-tab="saved"]').getAttribute('aria-selected'), 'true');
  assert.ok(!document.querySelector('[data-sc-panel="saved"]').hidden);
  const card = document.querySelector('.sc-saved-card');
  assert.match(card.textContent, /My bounce/);
  assert.ok(card.querySelector('input').checked);
});

test('"Save screen" says when the account keeps the most saved screens it can', async () => {
  const many = Array.from({ length: 25 }, (_, index) => ({ ...SAVED[0], id: 100 + index, name: `Screen ${index}`, pinned: false }));
  const page = await finished({ 'GET /api/screens/saved': () => ({ status: 200, body: { screens: many, max: 25 } }) }, doneRun());
  page.action('Save screen…').click();
  const dialog = page.dialog();
  assert.match(dialog.textContent, /You have 25 saved screens, the most you can keep/);
  assert.equal(dialog.querySelector('input'), null);
  assert.ok(dialog.querySelector('.btn-accent').hidden);
  assert.equal(dialog.querySelector('.ca-btn-ghost').textContent, 'Close');
});

test('the Saved tab picks a screen with its list and rule, runs it in its own sort, and says when its list is gone', async () => {
  const run = doneRun({ savedScreenId: 41, sort: 'symbol,asc' });
  const { window, document, requests } = load({ routes: {
    'GET /api/screens/saved': () => ({ status: 200, body: { screens: copies(), max: 25 } }),
    'POST /api/screens/runs': () => ({ status: 200, body: run })
  } });
  await ready(window);
  const picker = document.querySelector('[data-sc-universe]');
  picker.value = 'watchlist:8';
  picker.dispatchEvent(new window.Event('change'));
  document.querySelector('[data-sc-tab="saved"]').click();
  await settle(window);
  const cards = [...document.querySelectorAll('.sc-saved-card')];
  assert.equal(cards.length, 2);
  assert.match(cards[0].textContent, /Tech pullbacks/);
  assert.match(cards[0].textContent, /Pinned/);
  assert.match(cards[0].textContent, /Tech · \d+ conditions? · last run Dec 14/);
  assert.ok(cards[0].querySelector('input').checked, 'the first screen that can run is chosen');
  assert.equal(picker.value, 'watchlist:7', 'its list is picked');
  assert.match(document.querySelector('[data-sc-saved-note]').textContent, /2 of 25 saved screens/);
  assert.ok(cards[1].querySelector('input').disabled);
  assert.match(cards[1].textContent, /Its list was deleted/);
  assert.match(document.querySelector('[data-sc-rule]').textContent, /Rule/);
  document.querySelector('[data-sc-run]').click();
  await settle(window, 5);
  const start = requests.find(request => request.key === 'POST /api/screens/runs');
  assert.equal(start.body.savedScreenId, 41);
  assert.equal(start.body.sort, 'symbol,asc');
  assert.equal(start.body.presetId, SAVED[0].presetId);
  assert.deepEqual(start.body.definition, SAVED[0].definition);
  assert.deepEqual(start.body.universe, { kind: 'WATCHLIST', watchlistId: 7 });
  assert.ok(![...document.querySelectorAll('.sc-action')].some(button => button.textContent === 'Save screen…'), 'a saved screen\'s run is saved already');
  assert.ok(requests.filter(request => request.key === 'GET /api/screens/saved').length >= 2, 'its last run is read again');
});

test('a saved screen is unpinned, renamed and deleted from its menu; a link opens the Saved tab on it', async () => {
  let screens = copies();
  const { window, document, requests } = load({ data: 'data-saved="42"', routes: {
    'GET /api/screens/saved': () => ({ status: 200, body: { screens: screens.map(screen => ({ ...screen })), max: 25 } }),
    'PUT /api/screens/saved/41/pinned': options => { screens[0].pinned = JSON.parse(options.body).pinned; return { status: 200, body: screens[0] }; },
    'PUT /api/screens/saved/41': options => { screens[0].name = JSON.parse(options.body).name; return { status: 200, body: screens[0] }; },
    'DELETE /api/screens/saved/42': () => { screens = screens.filter(screen => screen.id !== 42); return { status: 204, body: null }; }
  } });
  stubDialogs(window);
  await ready(window);
  assert.equal(document.querySelector('[data-sc-tab="saved"]').getAttribute('aria-selected'), 'true');
  assert.equal(document.querySelector('[data-sc-status]').textContent, '', 'a screen without its list is still found');
  const card = id => document.querySelector(`.sc-saved-card[data-saved-id="${id}"]`);

  menuItem(card(41), 'Unpin').click();
  await settle(window, 5);
  assert.deepEqual(requests.find(request => request.key === 'PUT /api/screens/saved/41/pinned').body, { pinned: false });
  assert.doesNotMatch(card(41).textContent, /Pinned/);
  assert.match(document.querySelector('[data-sc-announce]').textContent, /Unpinned “Tech pullbacks”/);
  assert.equal(document.activeElement, card(41).querySelector('summary'));
  assert.ok(menuItem(card(41), 'Pin to the top'));

  menuItem(card(41), 'Rename…').click();
  let dialog = document.querySelector('dialog.sc-dialog');
  assert.equal(dialog.querySelector('input').value, 'Tech pullbacks');
  dialog.querySelector('input').value = 'Chip pullbacks';
  dialog.querySelector('.btn-accent').click();
  await settle(window, 5);
  assert.deepEqual(requests.find(request => request.key === 'PUT /api/screens/saved/41').body, { name: 'Chip pullbacks' });
  assert.match(card(41).textContent, /Chip pullbacks/);

  menuItem(card(42), 'Delete…').click();
  dialog = document.querySelector('dialog.sc-dialog');
  assert.match(dialog.textContent, /Delete “Old list screen”\?/);
  const remove = dialog.querySelector('.ca-btn-danger');
  assert.equal(remove.textContent, 'Delete screen');
  remove.click();
  await settle(window, 5);
  assert.ok(requests.some(request => request.key === 'DELETE /api/screens/saved/42'));
  assert.equal(card(42), null);
  assert.match(document.querySelector('[data-sc-saved-note]').textContent, /1 of 25 saved screens/);
});

test('a link to a saved screen that is gone says so', async () => {
  const { window, document } = load({ data: 'data-saved="99"', routes: {
    'GET /api/screens/saved': () => ({ status: 200, body: { screens: copies(), max: 25 } })
  } });
  await ready(window);
  await settle(window);
  assert.match(document.querySelector('[data-sc-status]').textContent, /That saved screen was not found/);
  assert.equal(document.querySelector('[data-sc-tab="saved"]').getAttribute('aria-selected'), 'true');
});

// PR F: rules between the screener and the builder's rule-only mode, and an alert page's link.
const BUILT = { version: 1, match: 'ALL', groups: [{ id: 'g1', match: 'ALL', conditions: [{ id: 'c1', kind: 'VALUE',
  subject: { kind: 'PRICE', field: 'CLOSE' }, operator: 'ABOVE', compare: { kind: 'VALUE', value: 105 } }] }] };
const FILINGS = { version: 1, match: 'ALL', groups: [{ id: 'g1', match: 'ALL', conditions: [{ id: 'c1', kind: 'INSIDER',
  transaction: 'PURCHASE', days: 30, minCount: 1, roles: [] }] }] };
const ALERTS = [{ id: 5, name: 'RSI dip', intervals: ['DAILY'], definition: BUILT }, { id: 6, name: 'Insider buys', intervals: ['DAILY'], definition: FILINGS }];

test('a rule the builder hands back opens in the "Your rule" tab once, runs as it is, and leaves the address clean', async () => {
  const handed = JSON.stringify({ savedAt: Date.now(), name: 'Close above 105', definition: BUILT });
  const { window, document, requests } = load({ url: 'https://stockwatch.test/screener?from=builder', data: 'data-from-builder="on"',
    local: { 'stockwatch.screener.rule': handed },
    routes: { 'GET /api/custom-alerts': () => ({ status: 200, body: [] }), 'POST /api/screens/runs': () => ({ status: 200, body: doneRun() }) } });
  await ready(window);
  assert.equal(document.querySelector('[data-sc-tab="alert"]').getAttribute('aria-selected'), 'true');
  const select = document.querySelector('[data-sc-alert]');
  assert.equal(select.value, 'builder');
  assert.deepEqual([...select.options].map(option => option.textContent), ['Choose a rule', 'Close above 105 (from the builder)']);
  assert.match(document.querySelector('[data-sc-rule]').textContent, /Rule:.*Edit rule/);
  assert.equal(window.localStorage.getItem('stockwatch.screener.rule'), null, 'read once');
  assert.equal(window.location.search, '', 'a reload does not bring it back');
  document.querySelector('[data-sc-run]').click();
  await settle(window, 5);
  const run = requests.find(request => request.key === 'POST /api/screens/runs');
  assert.deepEqual(run.body.definition, BUILT);
});

test('a rule left by an earlier visit is ignored; an alert page opens its own alert, or says why a screen can\'t use it', async () => {
  const stale = JSON.stringify({ savedAt: Date.now() - 11 * 60_000, name: 'Old', definition: BUILT });
  const old = load({ url: 'https://stockwatch.test/screener?from=builder', data: 'data-from-builder="on"', local: { 'stockwatch.screener.rule': stale } });
  await ready(old.window);
  assert.equal(old.document.querySelector('[data-sc-tab="presets"]').getAttribute('aria-selected'), 'true');
  assert.equal(old.window.localStorage.getItem('stockwatch.screener.rule'), null);

  const routes = { 'GET /api/custom-alerts': () => ({ status: 200, body: ALERTS }) };
  const mine = load({ url: 'https://stockwatch.test/screener?alert=5', data: 'data-alert="5"', routes });
  await ready(mine.window);
  assert.equal(mine.document.querySelector('[data-sc-alert]').value, '5');
  assert.match(mine.document.querySelector('[data-sc-rule]').textContent, /Rule:/);
  assert.match(mine.document.querySelector('[data-sc-alert-note]').textContent, /default detection settings/);

  const filings = load({ url: 'https://stockwatch.test/screener?alert=6', data: 'data-alert="6"', routes });
  await settle(filings.window, 20);
  assert.equal(filings.document.querySelector('[data-sc-alert]').value, '');
  assert.match(filings.document.querySelector('[data-sc-alert-note]').textContent, /Insider buys \(can't be screened: /);
  assert.ok(filings.document.querySelector('[data-sc-run]').disabled);
});

test('"Edit rule" opens the builder on the chosen rule for this screen only, with the outlook where it is prepared', async () => {
  const page = load();
  await ready(page.window);
  const visited = [];
  page.window.StockWatchScreener.navigate = url => visited.push(url);
  assert.equal(page.document.querySelector('[data-sc-builder-link]').getAttribute('href'), '/custom-alerts/new?for=screen');
  page.document.querySelector('.sc-rule-edit').click();
  assert.deepEqual(visited, ['/custom-alerts/new?for=screen&from=screen']);
  const draft = JSON.parse(page.window.sessionStorage.getItem('stockwatch.screen.draft'));
  assert.deepEqual(draft.definition, CATALOG.presets[0].definition);
  assert.ok(draft.name, 'the preset\'s name goes with it');

  const outlook = load({ routes: { 'GET /api/screens/catalog': () => ({ status: 200, body: { ...CATALOG, kinds: [...CATALOG.kinds, 'OUTLOOK'] } }) } });
  await ready(outlook.window);
  assert.equal(outlook.document.querySelector('[data-sc-builder-link]').getAttribute('href'), '/custom-alerts/new?for=screen&outlook=1');
});
