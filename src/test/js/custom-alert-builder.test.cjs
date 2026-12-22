const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const { JSDOM } = require('jsdom');
const { StockWatchI18n } = require('./i18n-stub.cjs');

// The custom alert builder on a page with the controls of custom-alert-builder.html, against a stubbed server: how
// sequences ("in order" groups) are built, moved, switched and timed.
const CATALOG = {
  indicators: [{ type: 'RSI', shortName: 'RSI', category: 'MOMENTUM', inputs: [{ key: 'period', kind: 'INTEGER', defaultValue: 14 },
    { key: 'upper', kind: 'DECIMAL', defaultValue: 70 }, { key: 'lower', kind: 'DECIMAL', defaultValue: 30 }], outputs: ['value'],
    zones: { upperInput: 'upper', lowerInput: 'lower' } }],
  patterns: { CANDLESTICK: ['BULLISH_ENGULFING', 'HAMMER'], ELLIOTT_WAVE: ['WAVE_II_END', 'WAVE_III_END', 'WAVE_IV_END', 'WAVE_V_END', 'CORRECTION_END'], HARMONIC_FORMATION: ['GARTLEY'] },
  maxConditions: 12, maxGroups: 4, maxIndicators: 8, maxWindow: 60, maximumActive: 25, maxSteps: 4, maxSpan: 120,
  // The shared example catalog the server sends with it.
  examples: JSON.parse(fs.readFileSync('src/main/resources/custom-alerts/examples.json', 'utf8'))
};

const PAGE = `<body><main class="ca-builder-page" data-start-template="TEMPLATE"><form data-ca-builder>
  <input data-ca-name><input data-ca-description>
  <div data-ca-intervals><input type="checkbox" value="DAILY" checked><input type="checkbox" value="WEEKLY"><input type="checkbox" value="MONTHLY"></div>
  <div data-ca-groups></div><button type="button" data-ca-add-condition>+ Add condition</button><button type="button" data-ca-add-group>+ Add group</button>
  <input type="radio" name="triggerMode" value="BECOMES_TRUE" checked><input type="radio" name="triggerMode" value="ONCE">
  <input type="number" data-ca-quiet value="0"><input type="number" data-ca-outcome value="10">
  <div data-ca-targets></div><input type="checkbox" data-ca-notify-existing><input type="checkbox" checked data-ca-email>
  <div data-ca-start></div><p data-ca-summary></p><input data-ca-test-symbol><button type="button" data-ca-test>Test</button><div data-ca-test-interval hidden></div>
  <div data-ca-result></div><div data-ca-coverage></div><p data-ca-status></p><button type="submit" data-ca-save>Save</button>
</form></main></body>`;

const settle = () => new Promise(resolve => setTimeout(resolve, 40));

async function builder(template) {
  const dom = new JSDOM(PAGE.replace('TEMPLATE', template), { runScripts: 'outside-only', url: 'https://stockwatch.test/custom-alerts/new' });
  const window = dom.window;
  window.HTMLDialogElement.prototype.showModal = function () { this.open = true; };
  window.HTMLDialogElement.prototype.close = function () { this.open = false; this.dispatchEvent(new window.Event('close')); };
  window.CSS = { escape: value => String(value).replace(/["\\]/g, '\\$&') };
  window.Element.prototype.scrollIntoView = () => {};
  window.fetch = async url => {
    const value = url.includes('/catalog') ? CATALOG : url.includes('/preview')
      ? { available: false, unavailableReason: 'Choose a stock to test the rule on.', coverage: null, conditions: [], groups: [] } : [];
    return { ok: true, status: 200, json: async () => JSON.parse(JSON.stringify(value)) };
  };
  window.StockWatchI18n = StockWatchI18n;
  for (const file of ['watchlist-picker', 'custom-alert-text', 'custom-alert-builder']) {
    window.eval(fs.readFileSync(`src/main/resources/static/js/${file}.js`, 'utf8'));
  }
  await settle();
  const doc = window.document;
  const groups = () => [...doc.querySelectorAll('[data-ca-groups] > .ca-group')];
  const cards = group => [...group.querySelectorAll('.ca-condition')];
  const sentences = () => groups().map(group => cards(group).map(card => card.querySelector('.ca-condition-sentence').textContent));
  const button = (root, label) => [...root.querySelectorAll('button')].find(item => item.textContent === label || item.getAttribute('aria-label') === label);
  const field = (card, label) => [...card.querySelectorAll('.ca-field')].find(item => item.querySelector('.ca-field-label')?.textContent.startsWith(label));
  const type = (input, value) => { input.value = String(value); input.dispatchEvent(new window.Event('input')); };
  return { dom, window, doc, groups, cards, sentences, button, field, type, summary: () => doc.querySelector('[data-ca-summary]').textContent };
}

test('↑ under a sequence makes the condition its last step, and ↓ on that step takes it out again', async () => {
  const page = await builder('oversold-recovery');
  assert.deepEqual(page.sentences(), [['RSI (14) is below 30 for at least 5 candles in a row', 'RSI (14) is above 30'],
    ['A bullish candlestick pattern confirmed in the last 3 candles']]);
  page.button(page.cards(page.groups()[1])[0], 'Move up').click();
  await page.window.Promise.resolve();
  assert.deepEqual(page.sentences(), [['RSI (14) is below 30 for at least 5 candles in a row', 'RSI (14) is above 30',
    'A bullish candlestick pattern confirmed']], 'one group: the candle is step 3, after both RSI steps');
  assert.match(page.summary(), /then within 3 candles RSI \(14\) is above 30, then within 5 candles a bullish candlestick pattern confirmed/);
  assert.equal(page.doc.activeElement.getAttribute('aria-label'), 'Actions for this condition (Candlestick pattern)',
    'the keyboard stays on the moved condition, on its menu');

  const steps = page.cards(page.groups()[0]);
  assert.equal(page.button(steps[2], 'Move down').disabled, false, 'the last step can leave the sequence');
  page.button(steps[2], 'Move down').click();
  assert.deepEqual(page.sentences(), [['RSI (14) is below 30 for at least 5 candles in a row', 'RSI (14) is above 30'],
    ['A bullish candlestick pattern confirmed in the last 3 candles']], 'back in a group of its own, with a window again');
  page.dom.window.close();
});

test('"Then…" refuses to change what an "any" group means, and keeps the meaning of an "all" group', async () => {
  const page = await builder('oversold-bounce');
  page.button(page.groups()[0].querySelector('.ca-group-header'), 'Any of these').click();
  const before = page.summary();
  page.button(page.cards(page.groups()[0])[0], 'Start a sequence').click();
  assert.equal(page.summary(), before, 'the rule is unchanged');
  assert.match(page.groups()[0].querySelector('.ca-sequence-note').textContent, /Only in an “All of these” group/);

  page.button(page.groups()[0].querySelector('.ca-group-header'), 'All of these').click();
  page.button(page.cards(page.groups()[0])[0], 'Start a sequence').click();
  assert.equal(page.groups()[1].querySelector('.ca-sequence-note').textContent,
    'Steps are timed by the sequence, so their own time windows were removed.', 'RSI had "at least once in the last 5 candles"');
  const picker = page.doc.querySelector('dialog.ca-picker[open]');
  assert.equal(picker.querySelector('h2').textContent, 'Add a step');
  picker.querySelector('.ca-picker-rsi').click();
  assert.equal(page.groups().length, 2);
  assert.equal(page.groups()[1].querySelector('.ca-sequence-note').textContent,
    'Steps are timed by the sequence, so their own time windows were removed.', 'the note stays once step 2 is added');
  assert.match(page.summary(), /^Checked after every daily candle\. Triggers when a bullish candlestick pattern confirmed in the last 5 candles and \(RSI/,
    'the two groups are joined with "and", as the conditions were');
  page.dom.window.close();
});

test('a sequence switched to "all" and back keeps its timing', async () => {
  const page = await builder('oversold-recovery');
  const header = () => page.groups()[0].querySelector('.ca-group-header');
  page.button(header(), 'All of these').click();
  assert.match(page.sentences()[0][0], /on each of the last 5 candles/);
  page.button(header(), 'In order').click();
  assert.equal(page.doc.activeElement.textContent, 'In order', 'the keyboard stays on the switch');
  const sequence = page.groups()[0];
  assert.equal(sequence.querySelector('.ca-step-connector input').value, '3');
  assert.equal(page.field(sequence, 'All steps within').querySelector('input').value, '20');
  assert.equal(page.button(sequence.querySelector('.ca-sequence-completed'), 'Last few candles').getAttribute('aria-pressed'), 'true');
  assert.equal(sequence.querySelector('.ca-sequence-completed input').value, '3');
  page.dom.window.close();
});

test('steps that need more than the longest span say so, and the span stays within it', async () => {
  const page = await builder('oversold-recovery-then-candle');
  const sequence = page.groups()[0];
  page.type(page.field(page.cards(sequence)[0], 'For at least').querySelector('input'), 60);
  page.type(page.field(page.cards(sequence)[1], 'For at least').querySelector('input'), 60);
  assert.equal(page.field(sequence, 'All steps within').querySelector('input').value, '120');
  assert.equal(sequence.querySelector('.ca-span-warning').textContent,
    'Together the steps need 121 candles, more than the 120 a sequence may span. Shorten a step.');
  page.type(page.field(page.cards(sequence)[1], 'For at least').querySelector('input'), 10);
  assert.equal(sequence.querySelector('.ca-span-warning').textContent, '');
  page.dom.window.close();
});

test('a crossing step has no "in a row", a cleared number shows the value in use, and a full sequence says so', async () => {
  const page = await builder('oversold-recovery-then-candle');
  const second = () => page.cards(page.groups()[0])[1];
  const operator = [...second().querySelectorAll('select')].find(select => [...select.options].some(option => option.value === 'CROSSES_ABOVE'));
  operator.value = 'CROSSES_ABOVE';
  operator.dispatchEvent(new page.window.Event('change'));
  assert.equal(page.field(second(), 'For at least'), undefined);

  const within = page.groups()[0].querySelector('.ca-step-connector input');
  assert.equal(within.value, '3');
  page.type(within, '');
  within.dispatchEvent(new page.window.Event('change'));
  assert.equal(within.value, '3', 'a cleared box keeps the value it had, not a default');
  assert.match(page.summary(), /then within 3 candles RSI/);
  page.type(within, 1);
  assert.equal(within.nextElementSibling.textContent, 'candle', 'the unit follows the number');

  page.button(page.cards(page.groups()[0])[0], 'Duplicate condition').click();
  assert.equal(page.cards(page.groups()[0]).length, 4);
  page.doc.querySelector('[data-ca-add-condition]').click();
  page.doc.querySelector('dialog.ca-picker[open] .ca-picker-outlook').click();
  assert.equal(page.groups().length, 2, 'after a sequence, "+ Add condition" starts a plain group');
  page.button(page.cards(page.groups()[1])[0], 'Move up').click();
  assert.match(page.groups()[0].querySelector('.ca-sequence-note').textContent, /can't be steps/);
  page.dom.window.close();
});

test('a rise that loses its "on each of the last N candles" in a sequence says so', async () => {
  const page = await builder('');
  const pick = key => {
    page.doc.querySelector('[data-ca-add-condition]').click();
    page.doc.querySelector(`dialog.ca-picker[open] .ca-picker-${key}`).click();
  };
  pick('rsi');
  const select = (card, value) => [...card.querySelectorAll('select')].find(item => [...item.options].some(option => option.value === value));
  const operator = select(page.cards(page.groups()[0])[0], 'RISING');
  operator.value = 'RISING';
  operator.dispatchEvent(new page.window.Event('change'));
  const when = select(page.cards(page.groups()[0])[0], 'EVERY');
  when.value = 'EVERY';
  when.dispatchEvent(new page.window.Event('change'));
  pick('rsi');
  page.button(page.groups()[0].querySelector('.ca-group-header'), 'In order').click();
  assert.equal(page.groups()[0].querySelector('.ca-sequence-note').textContent,
    'Steps are timed by the sequence, so their own time windows were removed.');
  assert.equal(page.field(page.cards(page.groups()[0])[0], 'For at least'), undefined, 'a rise counts its own candles');
  page.dom.window.close();
});

test('a step number is read out as "Step n", and a full sequence takes no fifth step', async () => {
  const page = await builder('oversold-recovery');
  const badge = page.cards(page.groups()[0])[1].querySelector('.ca-step-badge');
  assert.equal(badge.querySelector('[aria-hidden="true"]').textContent, '2');
  assert.equal(badge.querySelector('.visually-hidden').textContent, 'Step 2');
  const first = page.cards(page.groups()[0])[0];
  page.button(first, 'Duplicate condition').click();
  page.button(page.cards(page.groups()[0])[0], 'Duplicate condition').click();
  assert.equal(page.cards(page.groups()[0]).length, 4);
  page.button(page.cards(page.groups()[1])[0], 'Move up').click();
  assert.equal(page.groups()[0].querySelector('.ca-sequence-note').textContent, 'A sequence has at most 4 steps.');
  assert.equal(page.cards(page.groups()[1]).length, 1, 'the candle stays where it was');
  page.dom.window.close();
});

test('several intervals can be ticked, one always stays, and the preview tests the one chosen', async () => {
  const page = await builder('oversold-bounce');
  const bodies = [];
  const fetch = page.window.fetch;
  page.window.fetch = async (url, options) => {
    if (url.includes('/preview')) bodies.push(JSON.parse(options.body));
    return fetch(url, options);
  };
  const box = value => page.doc.querySelector(`[data-ca-intervals] input[value="${value}"]`);
  const toggle = page.doc.querySelector('[data-ca-test-interval]');
  assert.equal(toggle.hidden, true, 'one interval: nothing to choose');

  box('WEEKLY').checked = true;
  box('WEEKLY').dispatchEvent(new page.window.Event('change'));
  assert.equal(toggle.hidden, false);
  assert.deepEqual([...toggle.querySelectorAll('button')].map(item => [item.textContent, item.getAttribute('aria-pressed')]),
    [['Daily', 'true'], ['Weekly', 'false']]);
  assert.match(page.summary(), /^Checked after every daily and weekly candle\./);

  [...toggle.querySelectorAll('button')][1].click();
  await settle();
  assert.deepEqual({ interval: bodies.at(-1).interval, intervals: bodies.at(-1).intervals }, { interval: 'WEEKLY', intervals: ['DAILY', 'WEEKLY'] });

  box('DAILY').checked = false;
  box('DAILY').dispatchEvent(new page.window.Event('change'));
  box('WEEKLY').checked = false;
  box('WEEKLY').dispatchEvent(new page.window.Event('change'));
  assert.equal(box('WEEKLY').checked, true, 'the last ticked interval cannot be cleared');
  assert.equal(toggle.hidden, true);
  page.dom.window.close();
});

/** The builder with step 4's plan area, recording what the preview is sent. */
async function planBuilder(template) {
  const dom = new JSDOM(PAGE.replace('TEMPLATE', template).replace('<div data-ca-targets>',
    '<p data-ca-outcome-hint></p><div data-ca-plan></div><div data-ca-targets>'), { runScripts: 'outside-only', url: 'https://stockwatch.test/custom-alerts/new' });
  const window = dom.window;
  window.HTMLDialogElement.prototype.showModal = function () { this.open = true; };
  window.Element.prototype.scrollIntoView = () => {};
  const sent = [];
  window.fetch = async (url, options) => {
    if (url.includes('/preview')) sent.push(JSON.parse(options.body));
    const value = url.includes('/catalog') ? CATALOG : url.includes('/preview')
      ? { available: false, unavailableReason: 'Choose a stock to test the rule on.', coverage: null, conditions: [], groups: [] } : [];
    return { ok: true, status: 200, json: async () => JSON.parse(JSON.stringify(value)) };
  };
  window.StockWatchI18n = StockWatchI18n;
  for (const file of ['watchlist-picker', 'custom-alert-text', 'custom-alert-builder']) {
    window.eval(fs.readFileSync(`src/main/resources/static/js/${file}.js`, 'utf8'));
  }
  await settle();
  const doc = window.document;
  const plan = () => doc.querySelector('[data-ca-plan]');
  const side = () => plan().querySelector('input[name="ca-plan-side"]:checked')?.value;
  const choose = value => {
    const input = plan().querySelector(`input[name="ca-plan-side"][value="${value}"]`);
    input.checked = true;
    input.dispatchEvent(new window.Event('change'));
  };
  const warnings = () => [...plan().querySelectorAll('.ca-plan-warnings li')].map(item => item.textContent);
  const summary = () => doc.querySelector('[data-ca-summary]').textContent;
  return { dom, window, doc, plan, side, choose, warnings, summary, sent };
}

/**
 * The builder editing saved alert 7 (no trade plan unless {@code saved} says otherwise), with step 4 folding like on the
 * page, opened with {@code query}.
 */
async function editBuilder(query, saved = {}) {
  const plan = `<section data-ca-step="plan" data-ca-collapsible><div data-ca-step-summary hidden><p data-ca-step-summary-text></p>
    <button type="button" data-ca-step-edit>Edit</button></div><div data-ca-step-body><p data-ca-outcome-hint></p><div data-ca-plan></div></div></section>`;
  const dom = new JSDOM(PAGE.replace(' data-start-template="TEMPLATE"', ' data-alert-id="7"').replace('<div data-ca-targets>', `${plan}<div data-ca-targets>`),
    { runScripts: 'outside-only', url: `https://stockwatch.test/custom-alerts/7/edit${query}` });
  const window = dom.window;
  window.HTMLDialogElement.prototype.showModal = function () { this.open = true; };
  window.Element.prototype.scrollIntoView = () => {};
  const alert = { id: 7, name: 'Breakout', description: '', intervals: ['DAILY'], triggerMode: 'BECOMES_TRUE', quietCandles: 0,
    outcomeCandles: 10, emailEnabled: true, exitPlan: null, targets: [],
    definition: { version: 1, match: 'ALL', groups: [{ id: 'g1', match: 'ALL', conditions: [{ id: 'c1', kind: 'VALUE',
      subject: { kind: 'PRICE', field: 'CLOSE' }, operator: 'ABOVE', compare: { kind: 'VALUE', value: 105 } }] }] }, ...saved };
  window.fetch = async url => {
    const value = url.includes('/catalog') ? CATALOG : url.includes('/preview')
      ? { available: false, unavailableReason: 'Choose a stock to test the rule on.', coverage: null, conditions: [], groups: [] }
      : url === '/api/custom-alerts/7' ? alert : [];
    return { ok: true, status: 200, json: async () => JSON.parse(JSON.stringify(value)) };
  };
  window.StockWatchI18n = StockWatchI18n;
  for (const file of ['watchlist-picker', 'custom-alert-text', 'custom-alert-builder']) {
    window.eval(fs.readFileSync(`src/main/resources/static/js/${file}.js`, 'utf8'));
  }
  await settle();
  return { dom, window, doc: window.document, section: () => window.document.querySelector('[data-ca-step="plan"]') };
}

test('a plan saved on an alert with triggers says it applies to those triggers too', async () => {
  const past = () => page.doc.querySelector('.ca-plan-past')?.textContent;
  let page = await editBuilder('', { triggers: 19 });
  assert.equal(past(), undefined, 'no plan, nothing to apply');
  const choose = value => {
    const input = page.doc.querySelector(`input[name="ca-plan-side"][value="${value}"]`);
    input.checked = true;
    input.dispatchEvent(new page.window.Event('change'));
  };
  choose('LONG');
  assert.equal(past(), "Saving also applies this plan to the alert's 19 past triggers, worked out after the fact.");
  choose('NONE');
  assert.equal(past(), undefined);
  page.dom.window.close();

  page = await editBuilder('', { triggers: 1, exitPlan: { version: 1, side: 'LONG', stop: { kind: 'ATR', multiple: 2 }, target: { kind: 'TIME' } } });
  assert.equal(past(), "Saving also applies this plan to the alert's 1 past trigger, worked out after the fact.");
  page.dom.window.close();

  page = await editBuilder('', { triggers: 0 });
  choose('LONG');
  assert.equal(past(), undefined, 'an alert without triggers has nothing to apply it to');
  page.dom.window.close();
});

test('"Add a trade plan" from a trigger page opens the folded plan step of a saved alert', async () => {
  const plain = await editBuilder('');
  assert.ok(plain.section().classList.contains('is-folded'), 'a saved alert starts with the plan step folded');
  plain.dom.window.close();

  const page = await editBuilder('?step=plan');
  assert.equal(page.section().classList.contains('is-folded'), false);
  assert.equal(page.section().querySelector('[data-ca-step-body]').hidden, false);
  assert.equal(page.doc.activeElement?.getAttribute('name'), 'ca-plan-side');
  assert.equal(page.doc.activeElement?.value, 'NONE', 'nothing is chosen for the user');
  page.dom.window.close();
});

test('a directional template starts with a buy plan, and "not trade it" removes it', async () => {
  const page = await planBuilder('oversold-bounce');
  assert.equal(page.side(), 'LONG');
  assert.equal(page.plan().querySelector('select').value, 'ATR');
  assert.equal(page.plan().querySelector('.ca-plan-row input[type="number"]').value, '2');
  assert.equal(page.plan().querySelector('input[name="ca-plan-target"]:checked').value, 'TIME');
  assert.match(page.summary(), /followed as a paper trade that buys at the next open, with a stop 2 × ATR below the entry/);
  assert.match(page.doc.querySelector('[data-ca-outcome-hint]').textContent, /trade plan closes/);

  page.choose('NONE');
  assert.equal(page.side(), 'NONE');
  assert.equal(page.plan().querySelector('select'), null, 'no stop or target without a side');
  assert.doesNotMatch(page.summary(), /paper trade/);
  await new Promise(resolve => setTimeout(resolve, 700));
  assert.equal(page.sent.at(-1).exitPlan, null, 'the preview is told there is no plan');
  page.dom.window.close();
});

test('the side the conditions point to is offered, and a plan against them is flagged', async () => {
  const page = await planBuilder('elliott-wave-three');
  page.choose('SHORT');
  assert.match(page.plan().querySelector('.ca-plan-suggestion').textContent, /^Buy matches the direction your conditions look for\./);
  assert.ok(page.warnings().includes('Your conditions look for a rise, but the plan sells short.'));
  assert.ok(page.warnings().includes('Chat channels set to buys only do not receive this alert.'));
  [...page.plan().querySelectorAll('.ca-plan-suggestion button')].find(button => button.textContent === 'Use Buy').click();
  assert.equal(page.side(), 'LONG');
  assert.equal(page.plan().querySelector('.ca-plan-suggestion'), null);
  assert.equal(page.warnings().length, 0);
  page.dom.window.close();
});

test('the stop and target can be changed, and stops past the interval limit are warned about', async () => {
  const page = await planBuilder('oversold-bounce');
  const amount = () => page.plan().querySelector('.ca-plan-row input[type="number"]');
  amount().value = '3.5';
  amount().dispatchEvent(new page.window.Event('input'));
  assert.ok(page.warnings().some(warning => /3\.5× ATR is at or past the daily limit of 3 ATR/.test(warning)));

  const kind = page.plan().querySelector('select');
  kind.value = 'PERCENT';
  kind.dispatchEvent(new page.window.Event('change'));
  assert.equal(amount().value, '5', 'a new kind starts from its usual value');
  assert.match(page.summary(), /a stop 5% below the entry/);

  const rr = page.plan().querySelector('input[name="ca-plan-target"][value="REWARD_RISK"]');
  rr.checked = true;
  rr.dispatchEvent(new page.window.Event('change'));
  assert.match(page.summary(), /a target 2 R above the entry, or nearer where a confirmed resistance is/);
  await new Promise(resolve => setTimeout(resolve, 700));
  assert.deepEqual(page.sent.at(-1).exitPlan, { version: 1, side: 'LONG', stop: { kind: 'PERCENT', percent: 5 },
    target: { kind: 'REWARD_RISK', multiple: 2 } });
  page.dom.window.close();
});

/** Adds a condition from the picker. */
const pickCondition = (page, key) => {
  page.doc.querySelector('[data-ca-add-condition]').click();
  page.doc.querySelector(`dialog.ca-picker[open] .ca-picker-${key}`).click();
};
const choose = (page, select, value) => {
  select.value = value;
  select.dispatchEvent(new page.window.Event('change'));
};
const tick = (page, box, checked) => {
  box.checked = checked;
  box.dispatchEvent(new page.window.Event('change'));
};

test('RSI divergence starts with the agreed defaults and reads as a sentence', async () => {
  const page = await builder('');
  pickCondition(page, 'divergence');
  const card = page.cards(page.groups()[0])[0];
  assert.equal(card.querySelector('.ca-kind').textContent, 'RSI divergence');
  assert.deepEqual(page.sentences(), [['Bullish RSI (14) divergence (regular; lows 5–60 candles apart; first low at or below RSI 30; '
    + 'confirmed by the turn within 10 candles)']]);
  assert.equal(page.field(card, 'RSI length').querySelector('input').value, '14');
  assert.equal(page.field(card, 'Direction').querySelector('select').value, 'BULLISH');
  const tiles = [...card.querySelectorAll('.ca-divergence-kind')];
  assert.deepEqual(tiles.map(tile => [tile.querySelector('strong').textContent, tile.querySelector('input').checked]),
    [['Regular', true], ['Hidden', false], ['Exaggerated', false]]);
  assert.equal(tiles[0].querySelector('input').getAttribute('aria-describedby'), tiles[0].querySelector('small').id, 'the words describe the box');
  assert.equal(tiles[0].querySelectorAll('svg circle').length, 4, 'two lows on price and two on RSI');
  assert.deepEqual([...page.field(card, 'Distance between the lows').querySelectorAll('input')].map(input => input.value), ['5', '60']);
  assert.equal(page.field(card, 'Starting zone').querySelector('input[type="checkbox"]').checked, true);
  assert.equal(page.field(card, 'Starting zone').querySelector('input[type="number"]').value, '30');
  const confirmation = page.field(card, 'Confirmation');
  assert.equal(confirmation.querySelector('select').value, 'TURN');
  assert.equal(confirmation.querySelector('input').value, '10');
  assert.deepEqual([...page.field(card, 'When').querySelector('select').options].map(option => option.value), ['LATEST', 'ANY'],
    'a divergence happens on one candle, so "on each of the last N" is not offered');
  assert.equal(card.querySelector('.ca-more-settings').open, false);
  assert.match(page.summary(), /Triggers when bullish RSI \(14\) divergence \(regular; /);
  page.dom.window.close();
});

test('the last kind stays ticked; with only hidden the zone is skipped and a trend check can be added to the group', async () => {
  const page = await builder('');
  pickCondition(page, 'divergence');
  const card = () => page.cards(page.groups()[0])[0];
  const box = kind => card().querySelector(`[data-kind="${kind}"] input`);
  tick(page, box('REGULAR'), false);
  assert.equal(box('REGULAR').checked, true, 'a divergence is always of some kind');
  tick(page, box('HIDDEN'), true);
  assert.equal(page.doc.activeElement, box('HIDDEN'), 'the keyboard stays on the tile after the card is redrawn');
  assert.match(page.field(card(), 'Starting zone').textContent, /Hidden divergences skip this check\./);
  tick(page, box('REGULAR'), false);
  assert.match(page.sentences()[0][0], /^Bullish RSI \(14\) divergence \(hidden; lows 5–60 candles apart; confirmed by the turn/);
  const zone = page.field(card(), 'Starting zone');
  assert.equal(zone.querySelector('input'), null, 'nothing to set for hidden divergences');
  assert.match(zone.textContent, /happen in trends/);
  page.button(zone, 'Add a trend check: close above SMA (200)').click();
  assert.deepEqual(page.sentences()[0].length, 2);
  assert.match(page.sentences()[0][1], /^Close price is above Simple Moving Average \(200\)$/, 'SMA (200) with the full catalog');
  assert.equal(page.button(page.field(card(), 'Starting zone'), 'Add a trend check: close above SMA (200)'), undefined, 'offered once');
  assert.match(page.field(card(), 'Starting zone').textContent, /already checks the trend/);
  page.dom.window.close();
});

test('the direction turns the lows into highs; distances in the wrong order are flagged; "Don\'t wait" has no candles to wait', async () => {
  const page = await builder('');
  pickCondition(page, 'divergence');
  const card = () => page.cards(page.groups()[0])[0];
  const priceDots = () => [...card().querySelectorAll('[data-kind="REGULAR"] svg circle')].slice(0, 2).map(dot => Number(dot.getAttribute('cy')));
  const [firstLow, secondLow] = priceDots();
  assert.ok(secondLow > firstLow, 'bullish regular: a lower low on price');
  choose(page, page.field(card(), 'Direction').querySelector('select'), 'BEARISH');
  assert.equal(page.doc.activeElement, page.field(card(), 'Direction').querySelector('select'));
  const [firstHigh, secondHigh] = priceDots();
  assert.ok(secondHigh < firstHigh, 'bearish regular: a higher high on price');
  assert.match(card().querySelector('[data-kind="REGULAR"] small').textContent, /^Price makes a higher high, RSI a lower high\./);
  const level = page.field(card(), 'Starting zone').querySelector('input[type="number"]');
  assert.deepEqual([level.getAttribute('aria-label'), level.value], ['Overbought level', '70']);
  assert.match(page.sentences()[0][0], /^Bearish RSI \(14\) divergence \(regular; highs 5–60 candles apart; first high at or above RSI 70; /);

  const [from, to] = page.field(card(), 'Distance between the highs').querySelectorAll('input');
  page.type(from, 70);
  const problem = card().querySelector('.ca-field-problem');
  assert.deepEqual([problem.hidden, problem.textContent, to.getAttribute('aria-invalid')], [false, 'The first number must be below the second.', 'true']);
  page.type(from, 10);
  assert.equal(problem.hidden, true);

  choose(page, page.field(card(), 'Confirmation').querySelector('select'), 'NONE');
  assert.equal(page.field(card(), 'Confirmation').querySelector('input'), null);
  assert.match(page.field(card(), 'Confirmation').textContent, /Triggers as soon as the candle of the second low or high closes/);
  assert.match(page.sentences()[0][0], /; without confirmation\)$/);

  page.type(page.field(card(), 'RSI length').querySelector('input'), 9);
  assert.match(page.sentences()[0][0], /^Bearish RSI \(9\) divergence/);
  page.type(page.field(card(), 'RSI length').querySelector('input'), 14);
  assert.match(page.summary(), /bearish RSI \(14\) divergence/);
  page.dom.window.close();
});

test('a divergence can be a step of a sequence, but not a reversed one', async () => {
  const page = await builder('');
  pickCondition(page, 'rsi');
  pickCondition(page, 'divergence');
  page.button(page.groups()[0].querySelector('.ca-group-header'), 'In order').click();
  const step = page.cards(page.groups()[0])[1];
  assert.match(page.sentences()[0][1], /^Bullish RSI \(14\) divergence \(regular;/);
  assert.equal(page.field(step, 'When'), undefined, 'a step has no window of its own');
  assert.match(step.textContent, /As a step, it counts on the candle that confirms it\./);
  assert.equal(page.button(step, 'Reverse condition'), undefined);
  assert.match(page.summary(), /then within 5 candles bullish RSI \(14\) divergence/);
  page.dom.window.close();
});

test('the live reading names both lows and the turn, or when the last divergence was', async () => {
  const page = await builder('');
  const day = (month, date) => Date.UTC(2026, month - 1, date, 12) / 1000;
  let facts = { bullish: true, type: 'REGULAR', first: { at: day(3, 3), price: 50, rsi: 27.4 }, second: { at: day(4, 2), price: 48.1, rsi: 34.9 },
    at: day(4, 7), confirm: 'TURN', confirmedAt: day(4, 7), level: 49.2, candlesAgo: 2 };
  const fetch = page.window.fetch;
  page.window.fetch = async (url, options) => {
    if (!url.includes('/preview')) return fetch(url, options);
    const ids = JSON.parse(options.body).definition.groups.flatMap(group => group.conditions.map(condition => condition.id));
    const value = { available: true, applicable: true, matched: Boolean(facts.first), symbol: 'AAPL', matchedConditions: 1, totalConditions: 1,
      latestCandle: day(4, 9), latestClose: 52, history: [], replayedCandles: 500, coverage: null, groups: [],
      conditions: ids.map(id => ({ id, kind: 'DIVERGENCE', passed: Boolean(facts.first), applicable: true, facts })) };
    return { ok: true, status: 200, json: async () => JSON.parse(JSON.stringify(value)) };
  };
  pickCondition(page, 'divergence');
  const reading = () => page.cards(page.groups()[0])[0].querySelector('.ca-readout');
  const wait = () => new Promise(resolve => setTimeout(resolve, 700));
  await wait();
  assert.deepEqual([reading().querySelector('strong').textContent, reading().querySelector('span').textContent],
    ['Met', 'lows Mar 3\u00a0→\u00a0Apr 2, turn on Apr 7, 2 candles ago']);

  const card = page.cards(page.groups()[0])[0];
  choose(page, page.field(card, 'Direction').querySelector('select'), 'ANY');
  facts = { ...facts, bullish: false, first: { ...facts.first }, second: { ...facts.second }, confirm: 'BREAKOUT', candlesAgo: 0 };
  await wait();
  assert.equal(reading().querySelector('span').textContent, 'bearish, highs Mar 3\u00a0→\u00a0Apr 2, breakout on Apr 7', 'either direction: which one it was');

  facts = { lastCandlesAgo: 34 };
  page.type(page.field(page.cards(page.groups()[0])[0], 'RSI length').querySelector('input'), 9);
  await wait();
  assert.deepEqual([reading().querySelector('strong').textContent, reading().querySelector('span').textContent], ['Not met', 'last one 34 candles ago']);
  facts = {};
  page.type(page.field(page.cards(page.groups()[0])[0], 'RSI length').querySelector('input'), 10);
  await wait();
  assert.equal(reading().querySelector('span').textContent, 'none in the history checked');
  facts = { searchedCandles: 1000 };
  page.type(page.field(page.cards(page.groups()[0])[0], 'RSI length').querySelector('input'), 11);
  await wait();
  assert.equal(reading().querySelector('span').textContent, 'none in the last 1000 candles', 'how much history was searched');
  page.dom.window.close();
});

// ------------------------------------------------------------------ started from a screen (market screener plan §8)

const SCREEN_RULE = { version: 1, match: 'ALL', groups: [{ id: 'g1', match: 'ALL', conditions: [{ id: 'c1', kind: 'VALUE',
  subject: { kind: 'PRICE', field: 'CLOSE' }, operator: 'ABOVE', compare: { kind: 'VALUE', value: 105 } }] }] };
const RUN_ID = '6f0c2b8e-1d2a-4c3b-9e8f-0a1b2c3d4e5f';

async function screenBuilder({ search = '?from=screen', draft = null, alertId = null, draftAccount = 5, blank = false } = {}) {
  const top = '<span id="accountThemeSync" data-account="5" hidden></span><div data-ca-draft hidden><p data-ca-draft-text></p><button type="button" data-ca-draft-restore>Restore</button>'
    + '<button type="button" data-ca-draft-discard>Discard</button></div>'
    + '<div data-ca-screen-note hidden><p>The rule comes from your screen.</p><a href="/screener" data-ca-screen-back>Back to the screen</a></div>';
  const start = alertId ? ` data-alert-id="${alertId}"` : blank ? '' : ' data-start-watchlist="7"';
  const dom = new JSDOM(PAGE.replace(' data-start-template="TEMPLATE"', start).replace('<form', `${top}<form`),
    { runScripts: 'outside-only', url: `https://stockwatch.test/custom-alerts/${alertId ? `${alertId}/edit` : 'new'}${search}` });
  const window = dom.window;
  window.HTMLDialogElement.prototype.showModal = function () { this.open = true; };
  window.Element.prototype.scrollIntoView = () => {};
  if (draft) window.sessionStorage.setItem('stockwatch.screen.draft', JSON.stringify(draft));
  // A rule left by a tab that closed without saving: a blank builder would offer it.
  window.localStorage.setItem(`stockwatch.customAlertDraft.${draftAccount}`, JSON.stringify({ savedAt: Date.now(),
    alert: { name: 'Left behind', definition: SCREEN_RULE }, testSymbol: '' }));
  const announced = [];
  window.document.addEventListener('stockwatch:assistant-draft-applied', () => announced.push('assistant'));
  const saved = { id: 9, name: 'Saved alert', description: '', intervals: ['DAILY'], triggerMode: 'BECOMES_TRUE', quietCandles: 0,
    outcomeCandles: 10, emailEnabled: true, exitPlan: null, targets: [], definition: SCREEN_RULE };
  window.fetch = async url => {
    const value = url.includes('/catalog') ? CATALOG : url.includes('/preview')
      ? { available: false, unavailableReason: 'Choose a stock to test the rule on.', coverage: null, conditions: [], groups: [] }
      : url === '/api/watchlists' ? [{ id: 7, name: 'Tech', allowedTypes: null }]
      : url.startsWith('/api/watchlists/7/members') ? { items: [{ symbol: 'AAPL' }] }
      : url === '/api/custom-alerts/9' ? saved : [];
    return { ok: true, status: 200, json: async () => JSON.parse(JSON.stringify(value)) };
  };
  window.StockWatchI18n = StockWatchI18n;
  for (const file of ['watchlist-picker', 'custom-alert-text', 'custom-alert-builder']) {
    window.eval(fs.readFileSync(`src/main/resources/static/js/${file}.js`, 'utf8'));
  }
  await settle();
  const doc = window.document;
  return { dom, window, doc, announced, note: () => doc.querySelector('[data-ca-screen-note]'), banner: () => doc.querySelector('[data-ca-draft]') };
}

test('a screen\'s rule fills a new alert once, with its note and the way back, and no older draft is offered over it', async () => {
  const draft = { name: 'Oversold bounce', description: 'From a screen of Tech on the close of Dec 14.', definition: SCREEN_RULE,
    intervals: ['DAILY'], triggerMode: 'BECOMES_TRUE', runId: RUN_ID };
  const page = await screenBuilder({ draft });
  assert.equal(page.doc.querySelector('[data-ca-name]').value, 'Oversold bounce');
  assert.equal(page.doc.querySelector('[data-ca-description]').value, 'From a screen of Tech on the close of Dec 14.');
  assert.equal(page.doc.querySelectorAll('[data-ca-groups] .ca-condition').length, 1);
  assert.equal(page.note().hidden, false);
  assert.equal(page.note().querySelector('[data-ca-screen-back]').getAttribute('href'), `/screener?run=${RUN_ID}`);
  assert.equal(page.banner().hidden, true, 'the screen\'s rule wins over a draft left in another tab');
  assert.deepEqual(page.announced, [], 'the assistant\'s note is for the assistant\'s rules');
  assert.equal(page.window.sessionStorage.getItem('stockwatch.screen.draft'), null, 'read once');
  page.dom.window.close();

  // A bad run id keeps the plain link; an alert being edited ignores the draft; without from=screen nothing is read.
  const odd = await screenBuilder({ draft: { ...draft, runId: '../x' } });
  assert.equal(odd.note().querySelector('[data-ca-screen-back]').getAttribute('href'), '/screener');
  odd.dom.window.close();
  const edit = await screenBuilder({ draft, alertId: 9 });
  assert.equal(edit.doc.querySelector('[data-ca-name]').value, 'Saved alert');
  assert.equal(edit.note().hidden, true);
  edit.dom.window.close();
  const plain = await screenBuilder({ search: '', draft });
  assert.equal(plain.doc.querySelector('[data-ca-name]').value, '');
  assert.equal(plain.note().hidden, true);
  assert.ok(plain.window.sessionStorage.getItem('stockwatch.screen.draft'), 'left for a builder opened from the screen');
  plain.dom.window.close();
});

// ------------------------------------------------------------------ a screen's rule only (market screener plan, PR F)

const ALL_TIME_TOP = { version: 1, match: 'ALL', groups: [{ id: 'g1', match: 'ALL', conditions: [{ id: 'c1', kind: 'VALUE',
  subject: { kind: 'PRICE', field: 'CLOSE' }, operator: 'DOWN_FROM_HIGH', percent: 20, window: { mode: 'LATEST' } }] }] };

async function ruleOnlyBuilder({ search = '?for=screen&from=screen', draft = null, forScreen = true } = {}) {
  const footer = '<p data-ca-footer-summary></p>' + (forScreen ? '<button type="button" data-ca-screen-run>Screen with this rule</button>' : '');
  const find = forScreen ? '' : '<p><a href="/screener?from=builder" target="_blank" rel="noopener" data-ca-find-stocks>Find stocks that match now</a></p>';
  const top = '<span id="accountThemeSync" data-account="5" hidden></span><div data-ca-draft hidden><p data-ca-draft-text></p><button type="button" data-ca-draft-restore>Restore</button>'
    + '<button type="button" data-ca-draft-discard>Discard</button></div>'
    + '<div data-ca-screen-note hidden><p>The rule comes from your screen.</p><a href="/screener" data-ca-screen-back>Back to the screen</a></div>';
  const page = PAGE.replace(' data-start-template="TEMPLATE"', forScreen ? ' data-for-screen="on"' : '')
    .replace('<form', `${top}<form`).replace('</form>', `${footer}</form>${find}`);
  const dom = new JSDOM(page, { runScripts: 'outside-only', url: `https://stockwatch.test/custom-alerts/new${search}` });
  const window = dom.window;
  window.HTMLDialogElement.prototype.showModal = function () { this.open = true; };
  window.HTMLDialogElement.prototype.close = function () { this.open = false; this.dispatchEvent(new window.Event('close')); };
  window.CSS = { escape: value => String(value).replace(/["\\]/g, '\\$&') };
  window.Element.prototype.scrollIntoView = () => {};
  if (draft) window.sessionStorage.setItem('stockwatch.screen.draft', JSON.stringify(draft));
  window.localStorage.setItem('stockwatch.customAlertDraft.5', JSON.stringify({ savedAt: Date.now(),
    alert: { name: 'Left behind', definition: SCREEN_RULE }, testSymbol: '' }));
  const requests = [];
  window.fetch = async (url, options = {}) => {
    requests.push(`${options.method || 'GET'} ${url}`);
    const value = url.includes('/catalog') ? CATALOG : url.includes('/preview')
      ? { available: false, unavailableReason: 'Choose a stock to test the rule on.', coverage: null, conditions: [], groups: [] } : [];
    return { ok: true, status: 200, json: async () => JSON.parse(JSON.stringify(value)) };
  };
  const visited = [];
  window.StockWatchAlertBuilder = { navigate: url => visited.push(url) };
  window.StockWatchI18n = StockWatchI18n;
  for (const file of ['watchlist-picker', 'custom-alert-text', 'custom-alert-builder']) {
    window.eval(fs.readFileSync(`src/main/resources/static/js/${file}.js`, 'utf8'));
  }
  await settle();
  const doc = window.document;
  const handed = () => JSON.parse(window.localStorage.getItem('stockwatch.screener.rule') || 'null');
  return { dom, window, doc, requests, visited, handed, status: () => doc.querySelector('[data-ca-status]').textContent };
}

test('for a screen, the builder edits the rule only and hands it back to the screener instead of saving an alert', async () => {
  const page = await ruleOnlyBuilder({ draft: { name: 'Oversold bounce', definition: SCREEN_RULE } });
  assert.equal(page.doc.querySelectorAll('[data-ca-groups] .ca-condition').length, 1, 'the screen\'s rule is filled in');
  assert.equal(page.doc.querySelector('[data-ca-screen-note]').hidden, true, 'the alert note about own settings is not for screens');
  assert.equal(page.doc.querySelector('[data-ca-draft]').hidden, true, 'no unsaved alert is offered over it');
  assert.equal(page.doc.querySelector('[data-ca-footer-summary]').textContent, '1 condition · Daily closes, default settings');
  assert.equal(page.doc.querySelector('[data-ca-summary]').textContent, 'A stock matches when, on its latest daily close, close price is above 105.',
    'read as a screen reads it, without a checking clock or a firing mode');

  // The picker leaves out what a screen can't read, and the outlook where screens don't have it.
  page.doc.querySelector('[data-ca-add-condition]').click();
  const picker = page.doc.querySelector('dialog.ca-picker[open]');
  assert.equal(picker.querySelector('.ca-picker-insider'), null);
  assert.equal(picker.querySelector('.ca-picker-congress'), null);
  assert.equal(picker.querySelector('.ca-picker-outlook'), null);
  assert.ok(picker.querySelector('.ca-picker-rsi'));
  picker.close();

  page.doc.querySelector('[data-ca-builder]').dispatchEvent(new page.window.Event('submit', { cancelable: true }));
  await settle();
  assert.deepEqual(page.visited, ['/screener?from=builder'], 'Enter screens too');
  assert.ok(!page.requests.includes('POST /api/custom-alerts'), 'nothing is saved as an alert');
  const rule = page.handed();
  assert.equal(rule.name, 'Oversold bounce');
  assert.deepEqual(rule.definition.groups[0].conditions.map(condition => condition.operator), ['ABOVE']);
  assert.ok(Date.now() - rule.savedAt < 5_000);
  assert.equal(page.window.localStorage.getItem('stockwatch.customAlertDraft.5') !== null, true, 'the other tab\'s alert draft is left alone');
  page.dom.window.close();

  // With outlooks prepared the outlook is offered; an all-time top can't be screened and says so.
  const top = await ruleOnlyBuilder({ search: '?for=screen&from=screen&outlook=1', draft: { name: 'From the top', definition: ALL_TIME_TOP } });
  top.doc.querySelector('[data-ca-add-condition]').click();
  assert.ok(top.doc.querySelector('dialog.ca-picker[open] .ca-picker-outlook'));
  top.doc.querySelector('dialog.ca-picker[open]').close();
  top.doc.querySelector('[data-ca-screen-run]').click();
  assert.deepEqual(top.visited, []);
  assert.match(top.status(), /Screens can't use all-time highs and lows/);
  assert.equal(top.handed(), null);
  top.dom.window.close();

  // Started empty: the rule needs a condition first.
  const empty = await ruleOnlyBuilder({ search: '?for=screen' });
  empty.doc.querySelector('[data-ca-screen-run]').click();
  assert.deepEqual(empty.visited, []);
  assert.equal(empty.status(), 'Add at least one condition to screen with.');
  assert.equal(empty.doc.querySelector('[data-ca-footer-summary]').textContent, 'Add a condition to start');
  empty.dom.window.close();
});

test('"Find stocks that match now" leaves an alert\'s rule for the screener tab it opens, unless a screen can\'t read it', async () => {
  const page = await ruleOnlyBuilder({ search: '?from=screen', forScreen: false, draft: { name: 'Oversold bounce', definition: SCREEN_RULE } });
  const find = page.doc.querySelector('[data-ca-find-stocks]');
  const click = () => {
    const event = new page.window.MouseEvent('click', { bubbles: true, cancelable: true });
    find.dispatchEvent(event);
    return event.defaultPrevented;
  };
  assert.equal(click(), false, 'the link opens its new tab');
  assert.equal(page.handed().name, 'Oversold bounce');
  assert.deepEqual(page.visited, [], 'this tab stays on the alert');
  page.dom.window.close();

  const top = await ruleOnlyBuilder({ search: '?from=screen', forScreen: false, draft: { name: 'From the top', definition: ALL_TIME_TOP } });
  const blocked = new top.window.MouseEvent('click', { bubbles: true, cancelable: true });
  top.doc.querySelector('[data-ca-find-stocks]').dispatchEvent(blocked);
  assert.equal(blocked.defaultPrevented, true);
  assert.match(top.status(), /Screens can't use all-time highs and lows/);
  top.dom.window.close();
});

const offered = control => [...control.options].map(option => option.value);

test('a condition can read weekly candles in a daily alert: the rule, the chip and the choices follow', async () => {
  const page = await builder('');
  pickCondition(page, 'rsi');
  const card = () => page.cards(page.groups()[0])[0];
  const candles = () => page.field(card(), 'Candles').querySelector('select');
  assert.deepEqual(offered(candles()), ['own', '1wk', '1mo']);
  assert.equal(candles().options[0].textContent, "Daily (the alert's own)");
  assert.match(page.summary(), /Triggers when RSI \(14\) is below 30\./, 'nothing said about candles while every condition reads the same');
  choose(page, candles(), '1wk');
  assert.equal(page.doc.activeElement, candles(), 'the keyboard stays on the choice');
  assert.deepEqual(page.sentences(), [['On weekly candles, RSI (14) is below 30']]);
  pickCondition(page, 'breakout');
  assert.match(page.summary(), /Triggers when on weekly candles, RSI \(14\) is below 30 and on daily candles, close price .*\./, 'every part names its candles');
  assert.equal(page.button(card(), 'Start a sequence'), undefined, 'a sequence counts the alert\'s own candles');

  // The alert catches up: weekly is no longer longer than its own candles, and the condition says so.
  const interval = page.doc.querySelector('[data-ca-intervals] input[value="WEEKLY"]');
  interval.checked = true;
  interval.dispatchEvent(new page.window.Event('change'));
  assert.match(page.field(card(), 'Candles').textContent, /needs monthly ones or the alert's own/);
  choose(page, candles(), 'own');
  assert.deepEqual(offered(candles()), ['own', '1mo']);
  assert.equal(candles().options[0].textContent, "The alert's own candles");
  assert.equal(page.field(card(), 'Candles').querySelector('.ca-field-problem'), null);
  page.dom.window.close();
});

test('an Elliott condition can watch a wave under way: wave II\'s end becomes wave III, with a window of its own', async () => {
  const page = await builder('');
  pickCondition(page, 'elliott');
  const card = () => page.cards(page.groups()[0])[0];
  const watch = () => page.field(card(), 'Watch for').querySelector('select');
  assert.deepEqual(offered(watch()), ['ENDED', 'UNDER_WAY']);
  assert.ok(page.button(card(), 'Start a sequence'));
  choose(page, watch(), 'UNDER_WAY');
  assert.deepEqual(page.sentences(), [['A bullish Elliott Wave under way, started in the last 26 candles (Wave III)']]);
  assert.deepEqual([...card().querySelectorAll('.ca-pattern-list label')].map(label => label.textContent), ['Wave III', 'Wave IV', 'Wave V', 'Correction']);
  assert.equal(page.button(card(), 'Start a sequence'), undefined, 'a wave lasts many candles, so it is no step');
  page.type(page.field(card(), 'Started').querySelector('input'), 40);
  choose(page, watch(), 'ENDED');
  assert.match(page.sentences()[0][0], /^A bullish Elliott Wave signal detected in the last 5 candles/);
  choose(page, watch(), 'UNDER_WAY');
  assert.equal(page.field(card(), 'Started').querySelector('input').value, '40', 'each reading keeps its own window');
  page.dom.window.close();
});

test('the weekly wave 3 and daily wave 5 example fills both conditions, and a screen refuses it', async () => {
  const page = await builder('weekly-wave-three-daily-wave-five');
  assert.deepEqual(page.sentences(), [['On weekly candles, a bullish Elliott Wave under way, started in the last 26 candles (Wave III)',
    'A bullish Elliott Wave signal detected in the last 5 candles (End of wave V)']]);
  page.dom.window.close();
  const example = CATALOG.examples.find(item => item.id === 'weekly-wave-three-daily-wave-five');
  const screen = await ruleOnlyBuilder({ search: '?from=screen', forScreen: false, draft: { name: 'Two intervals', definition: example.definition } });
  screen.doc.querySelector('[data-ca-find-stocks]').dispatchEvent(new screen.window.MouseEvent('click', { bubbles: true, cancelable: true }));
  assert.match(screen.status(), /conditions on weekly or monthly candles/);
  screen.dom.window.close();
});

test('a blank builder offers the unsaved rule of the account signed in, and nobody else\'s', async () => {
  const own = await screenBuilder({ search: '', blank: true });
  assert.equal(own.banner().hidden, false);
  assert.match(own.banner().textContent, /Left behind/);
  own.dom.window.close();

  const other = await screenBuilder({ search: '', blank: true, draftAccount: 6 });
  assert.equal(other.banner().hidden, true);
  other.dom.window.close();
});
