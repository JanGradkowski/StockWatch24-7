const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const { JSDOM } = require('jsdom');
const { StockWatchI18n, createI18n } = require('./i18n-stub.cjs');
const source = fs.readFileSync('src/main/resources/static/js/custom-alert-text.js', 'utf8');
const EXAMPLES = JSON.parse(fs.readFileSync('src/main/resources/custom-alerts/examples.json', 'utf8'));

const definitions = new Map([
  ['RSI', { type: 'RSI', shortName: 'RSI', inputs: [{ key: 'period', kind: 'INTEGER', defaultValue: 14 }, { key: 'upper', kind: 'DECIMAL', defaultValue: 70 },
    { key: 'lower', kind: 'DECIMAL', defaultValue: 30 }], outputs: ['value', 'ma'], zones: { upperInput: 'upper', lowerInput: 'lower' } }],
  ['MACD', { type: 'MACD', shortName: 'MACD', inputs: [{ key: 'fast', kind: 'INTEGER', defaultValue: 12 }, { key: 'slow', kind: 'INTEGER', defaultValue: 26 }],
    outputs: ['macd', 'signal', 'histogram'] }],
  ['EMA', { type: 'EMA', shortName: 'EMA', inputs: [{ key: 'period', kind: 'INTEGER', defaultValue: 9 }], outputs: ['value'] }]
]);

function load() {
  const dom = new JSDOM('<body></body>', { runScripts: 'outside-only', url: 'https://stockwatch.test/custom-alerts' });
  dom.window.StockWatchI18n = StockWatchI18n;
  dom.window.eval(source);
  // The examples arrive with the builder's catalog; these tests read the shared file the server sends.
  dom.window.StockWatchCustomAlerts.useExamples(EXAMPLES);
  return { dom, text: dom.window.StockWatchCustomAlerts };
}

test('indicator names show their length but not chart-only zone levels or the main line', () => {
  const { dom, text } = load();
  const rsi = parameters => ({ kind: 'INDICATOR', type: 'RSI', parameters, output: 'value' });
  assert.equal(text.operandLabel(rsi({}), definitions), 'RSI (14)');
  assert.equal(text.operandLabel(rsi({ period: 7, upper: 80 }), definitions), 'RSI (7)');
  assert.equal(text.operandLabel(rsi({ period: 14, upper: 70, lower: 30 }), definitions), 'RSI (14)', 'saved rules carry every default');
  assert.doesNotMatch(text.operandLabel({ ...rsi({}), output: 'ma' }, definitions), /^RSI \(14\)$/);
  assert.equal(text.operandLabel({ kind: 'INDICATOR', type: 'MACD', parameters: {}, output: 'macd' }, definitions), 'MACD (12)');
  assert.match(text.operandLabel({ kind: 'INDICATOR', type: 'MACD', parameters: {}, output: 'signal' }, definitions), /^MACD [a-z].* \(12\)$/, 'another line is named in words after the indicator');
  assert.equal(text.operandLabel({ kind: 'INDICATOR', type: 'EMA', parameters: { period: 200 }, output: 'value' }, definitions), 'EMA (200)');
  assert.match(text.operandLabel(rsi({ period: 14, upper: 70, lower: 30, maLength: 14 })), /^\S.* \(14\)$/, 'without the catalog only the length');
  dom.window.close();
});

test('dollar amounts are grouped so large totals stay readable', () => {
  const { dom, text } = load();
  assert.equal(text.money(250000), '$250,000');
  const sentence = text.describe({ id: 'c1', kind: 'INSIDER', negate: false, transaction: 'PURCHASE', days: 30, minCount: 2, minTotal: 250000, roles: [] }, definitions);
  assert.match(sentence, /\$250,000/);
  dom.window.close();
});

test('a drop from the top names the all-time high unless a number of candles was chosen', () => {
  const { dom, text } = load();
  const close = { kind: 'PRICE', field: 'CLOSE' };
  const down = extra => text.describe({ id: 'c1', kind: 'VALUE', subject: close, operator: 'DOWN_FROM_HIGH', percent: 20, ...extra }, definitions);
  assert.equal(down({}), 'Close price is at least 20% below its all-time high');
  assert.equal(down({ candles: 250 }), 'Close price is at least 20% below its 250-candle high');
  assert.equal(down({ window: { mode: 'EVERY', candles: 5 } }), 'Close price is at least 20% below its all-time high on each of the last 5 candles');
  assert.equal(text.describe({ id: 'c1', kind: 'VALUE', subject: close, operator: 'UP_FROM_LOW', percent: 50 }, definitions),
    'Close price is at least 50% above its all-time low');
  dom.window.close();
});

test('every starting point describes itself in words with existing translations', () => {
  const { dom, text } = load();
  assert.ok(text.templates.length >= 8);
  for (const template of text.templates) {
    const alert = text.fromTemplate(template.id);
    assert.ok(alert.name && alert.description, template.id);
    for (const group of alert.definition.groups) {
      for (const condition of group.conditions) {
        const sentence = text.describe(condition, definitions);
        assert.ok(sentence && !/undefined|NaN|\{\d\}/.test(sentence), `${template.id}: ${sentence}`);
      }
    }
    const summary = text.summary(alert, definitions);
    assert.ok(summary && !/undefined|NaN/.test(summary), `${template.id}: ${summary}`);
    const chips = text.chips(alert.definition, definitions);
    assert.ok(chips.querySelectorAll('.ca-chip').length >= 1, template.id);
  }
  dom.window.close();
});

test('the summary reads as one sentence: our own phrases are lowercased, indicator names keep their capitals', () => {
  const { dom, text } = load();
  const alert = text.fromTemplate('insider-cluster');
  const summary = text.summary(alert, definitions);
  assert.match(summary, /Triggers when insiders bought/);
  assert.match(summary, /and it is not true that insiders sold/);
  const oversold = text.summary(text.fromTemplate('oversold-bounce'), definitions);
  assert.match(oversold, /Triggers when RSI \(14\)/);
  assert.match(oversold, /and a bullish candlestick pattern confirmed in the last 5 candles/);
  dom.window.close();
});

test('a sequence reads as steps joined with "then", with its span, and its chips are joined by THEN', () => {
  const { dom, text } = load();
  const around = text.summary(text.fromTemplate('oversold-recovery'), definitions);
  assert.match(around, /Triggers when \(RSI \(14\) is below 30 for at least 5 candles in a row, then within 3 candles RSI \(14\) is above 30, all within 20 candles, completed in the last 3 candles\) and a bullish candlestick pattern confirmed in the last 3 candles\./);
  assert.doesNotMatch(around, /\)\)/, 'no parentheses inside parentheses');
  const after = text.summary(text.fromTemplate('oversold-recovery-then-candle'), definitions);
  assert.match(after, /then within 5 candles a bullish candlestick pattern confirmed, all within 25 candles\./);

  const chips = text.chips(text.fromTemplate('oversold-recovery-then-candle').definition, definitions, 6);
  assert.deepEqual([...chips.querySelectorAll('.ca-chip')].map(chip => chip.textContent), [
    'RSI (14) is below 30 · 5 in a row', 'RSI (14) is above 30 · within 3', 'A bullish candlestick pattern confirmed · within 5']);
  assert.deepEqual([...chips.querySelectorAll('.ca-joiner')].map(joiner => joiner.className), ['ca-joiner is-then', 'ca-joiner is-then']);

  const step = { id: 'c1', kind: 'VALUE', negate: true, subject: { kind: 'PRICE', field: 'CLOSE' }, operator: 'ABOVE',
    compare: { kind: 'VALUE', value: 100 }, window: { mode: 'EVERY', candles: 4 }, step: { candles: 3 } };
  assert.equal(text.describeStep(step, definitions), 'Not true: Close price is above 100 on each of at least 3 candles in a row',
    'its own window is not read, and the reversal holds candle by candle');
  assert.equal(text.defaultSpan({ conditions: [step, { ...step, step: { candles: 1, within: 40 } }] }), 44);
  const summary = text.summary({ interval: 'DAILY', definition: { version: 1, match: 'ALL', groups: [{ id: 'g1', match: 'THEN', span: 20,
    conditions: [step, { ...step, id: 'c2', negate: false, step: { candles: 1, within: 2 } }] }] } }, definitions);
  assert.match(summary, /Triggers when it is not true that close price is above 100 on each of at least 3 candles in a row, then within 2 candles close price is above 100, all within 20 candles\./);

  // A cross happens on one candle and a rise counts its own candles: neither takes "in a row".
  const cross = { ...step, negate: false, operator: 'CROSSES_ABOVE', step: { candles: 3 } };
  assert.equal(text.stepCandles(cross), 1);
  assert.equal(text.describeStep(cross, definitions), 'Close price crosses above 100');
  assert.equal(text.stepCandles({ ...cross, operator: 'RISING', candles: 2 }), 1);
  assert.equal(text.progressText({ done: 1, steps: 3, candlesLeft: 1 }), 'Step 1 of 3 done · step 2 due within 1 candle');
  dom.window.close();
});

test('a candlestick condition names its status; rules from before the status read as they worked then', () => {
  const { dom, text } = load();
  const pattern = extra => text.describe({ id: 'c1', kind: 'PATTERN', family: 'CANDLESTICK', direction: 'BULLISH', patterns: [],
    window: { mode: 'ANY', candles: 3 }, ...extra });
  assert.equal(pattern({ status: 'CONFIRMED' }), 'A bullish candlestick pattern confirmed in the last 3 candles');
  assert.equal(pattern({ status: 'DETECTED' }), 'A bullish candlestick pattern detected in the last 3 candles');
  assert.equal(pattern({}), 'A bullish candlestick pattern detected in the last 3 candles');
  assert.equal(pattern({ confirmedOnly: true }), 'A bullish candlestick pattern detected in the last 3 candles (confirmed only)');
  dom.window.close();
});

test('an alert on several intervals names them all, and a state names only the intervals it holds on', () => {
  const { dom, text } = load();
  assert.equal(text.intervalsLabel(['DAILY']), 'Daily');
  assert.equal(text.intervalsLabel(['DAILY', 'WEEKLY']), 'Daily and weekly');
  assert.equal(text.intervalsLabel(['DAILY', 'WEEKLY', 'MONTHLY']), 'Daily, weekly and monthly');
  const alert = { ...text.fromTemplate('oversold-bounce'), intervals: ['DAILY', 'WEEKLY'] };
  assert.match(text.summary(alert, definitions), /^Checked after every daily and weekly candle\./);
  assert.equal(text.stateLabel('MATCHING', ['WEEKLY'], ['DAILY', 'WEEKLY']), 'Matches now · Weekly');
  assert.equal(text.stateLabel('MATCHING', ['DAILY', 'WEEKLY'], ['DAILY', 'WEEKLY']), 'Matches now', 'true on every interval');
  assert.equal(text.stateLabel('MATCHING', ['DAILY'], ['DAILY']), 'Matches now');
  dom.window.close();
});

test('a trade plan side is suggested only when every directional condition points the same way', () => {
  const { dom, text } = load();
  const pattern = (family, direction, patterns = [], negate = false) => ({ id: 'p', kind: 'PATTERN', family, direction, patterns, negate });
  const rule = (...conditions) => ({ version: 1, match: 'ALL', groups: [{ id: 'g1', match: 'ALL', conditions }] });
  const rsi = { id: 'r', kind: 'VALUE', subject: { kind: 'INDICATOR', type: 'RSI', parameters: {}, output: 'value' }, operator: 'BELOW' };
  assert.equal(text.suggestedSide(rule(pattern('CANDLESTICK', 'BULLISH'), rsi)), 'LONG');
  assert.equal(text.suggestedSide(rule(pattern('HARMONIC_FORMATION', 'BEARISH'))), 'SHORT');
  assert.equal(text.suggestedSide(rule({ id: 'o', kind: 'OUTLOOK', direction: 'SELL', strength: 'MODERATE' })), 'SHORT');
  assert.equal(text.suggestedSide(rule(rsi)), null, 'indicators never imply a side');
  assert.equal(text.suggestedSide(rule(pattern('CANDLESTICK', 'ANY'))), null, 'either direction gives no suggestion');
  assert.equal(text.suggestedSide(rule(pattern('CANDLESTICK', 'BULLISH'), pattern('HARMONIC_FORMATION', 'BEARISH'))), null, 'a conflict gives none');
  assert.equal(text.suggestedSide(rule(pattern('CANDLESTICK', 'BEARISH', [], true), pattern('CANDLESTICK', 'BULLISH'))), 'LONG',
    'a negated condition does not count');
  dom.window.close();
});

test('an Elliott stage suggests the move the detector expects after it, not the cycle direction', () => {
  const { dom, text } = load();
  const elliott = (direction, patterns) => ({ version: 1, match: 'ALL', groups: [{ id: 'g1', match: 'ALL', conditions: [
    { id: 'e', kind: 'PATTERN', family: 'ELLIOTT_WAVE', direction, patterns }] }] });
  assert.equal(text.suggestedSide(elliott('BULLISH', ['WAVE_II_END'])), 'LONG');
  assert.equal(text.suggestedSide(elliott('BULLISH', ['WAVE_IV_END', 'CORRECTION_END'])), 'LONG');
  assert.equal(text.suggestedSide(elliott('BULLISH', ['WAVE_III_END'])), 'SHORT', 'a pullback follows a bullish Wave III');
  assert.equal(text.suggestedSide(elliott('BULLISH', ['WAVE_V_END'])), 'SHORT');
  assert.equal(text.suggestedSide(elliott('BEARISH', ['WAVE_V_END'])), 'LONG');
  assert.equal(text.suggestedSide(elliott('BEARISH', ['WAVE_II_END'])), 'SHORT');
  assert.equal(text.suggestedSide(elliott('BULLISH', ['WAVE_II_END', 'WAVE_III_END'])), null, 'stages expecting different moves');
  assert.equal(text.suggestedSide(elliott('BULLISH', [])), null, 'every stage');
  dom.window.close();
});

test('a trade plan reads as a sentence after the rule and as a chip', () => {
  const { dom, text } = load();
  const plan = text.defaultPlan('LONG');
  assert.deepEqual(JSON.parse(JSON.stringify(plan)), { version: 1, side: 'LONG', stop: { kind: 'ATR', multiple: 2 }, target: { kind: 'TIME' } });
  assert.equal(text.planLabel(plan), 'Buy · 2× ATR · no target');
  assert.equal(text.planSentence(plan, 10),
    'Each trigger is followed as a paper trade that buys at the next open, with a stop 2 × ATR below the entry and no target: it closes after 10 candles.');
  const short = { version: 1, side: 'SHORT', stop: { kind: 'STRUCTURE', candles: 10 }, target: { kind: 'REWARD_RISK', multiple: 2.5 } };
  assert.equal(text.planLabel(short), 'Sell short · 10-candle high · 2.5 R target');
  assert.match(text.planSentence(short, 10), /sells short .* above the highest high of the last 10 candles and a target 2\.5 R below the entry/);
  const summary = text.summary({ intervals: ['DAILY'], triggerMode: 'BECOMES_TRUE', outcomeCandles: 5, exitPlan: plan,
    definition: { version: 1, match: 'ALL', groups: [{ id: 'g1', match: 'ALL', conditions: [{ id: 'c1', kind: 'PATTERN',
      family: 'CANDLESTICK', direction: 'BULLISH', patterns: [], window: { mode: 'LATEST' } }] }] } }, definitions);
  assert.match(summary, /closes after 5 candles\.$/);
  // Directional templates start with a plan on their side; the others without.
  assert.equal(text.fromTemplate('oversold-bounce').exitPlan.side, 'LONG');
  assert.equal(text.fromTemplate('golden-cross').exitPlan, null);
  dom.window.close();
});

/** A divergence condition as the builder makes it, with {@code extra} on top. */
const divergence = extra => ({ id: 'c1', kind: 'DIVERGENCE', negate: false, indicator: { kind: 'INDICATOR', type: 'RSI', parameters: {}, output: 'value' },
  direction: 'BULLISH', kinds: ['REGULAR'], minCandles: 5, maxCandles: 60, swing: 5, zone: true, confirm: 'TURN', confirmWithin: 10,
  window: { mode: 'LATEST' }, ...extra });

test('a divergence reads as one sentence: kinds, distance, starting zone and confirmation in brackets, as the server says them', () => {
  const { dom, text } = load();
  assert.equal(text.describe(divergence({}), definitions),
    'Bullish RSI (14) divergence (regular; lows 5–60 candles apart; first low at or below RSI 30; confirmed by the turn within 10 candles)');
  assert.equal(text.describe(divergence({ indicator: { kind: 'INDICATOR', type: 'RSI', parameters: { period: 9, lower: 25, upper: 75 }, output: 'value' },
    direction: 'ANY', kinds: ['REGULAR', 'HIDDEN'], minCandles: 3, maxCandles: 120, swing: 4, confirm: 'NONE', window: { mode: 'ANY', candles: 5 } }), definitions),
  'RSI (9) divergence, bullish or bearish, in the last 5 candles (regular, hidden; lows or highs 3–120 candles apart; swings of 4 candles on each side; '
    + 'first low at or below RSI 25, first high at or above RSI 75; without confirmation)');
  assert.equal(text.describe(divergence({ direction: 'BEARISH', kinds: ['HIDDEN'], confirm: 'BREAKOUT', confirmWithin: 1 }), definitions),
    'Bearish RSI (14) divergence (hidden; highs 5–60 candles apart; confirmed by a breakout within 1 candle)', 'hidden divergences skip the zone');
  assert.equal(text.describe(divergence({ direction: 'BEARISH', zone: false, window: { mode: 'ANY', candles: 3 } }), definitions),
    'Bearish RSI (14) divergence in the last 3 candles (regular; highs 5–60 candles apart; confirmed by the turn within 10 candles)');
  assert.equal(text.describe({ id: 'c1', kind: 'DIVERGENCE', negate: true }, definitions),
    'Not true: Bullish RSI (14) divergence (regular; lows 5–60 candles apart; first low at or below RSI 30; confirmed by the turn within 10 candles)',
    'a rule written by hand with only the kind reads with the server\'s defaults');
  assert.equal(text.conditionIcon(divergence({})), 'divergence');
  dom.window.close();
});

test('a divergence in the summary, as a step and as a chip', () => {
  const { dom, text } = load();
  const alert = { intervals: ['DAILY'], triggerMode: 'BECOMES_TRUE', definition: { version: 1, match: 'ALL', groups: [{ id: 'g1', match: 'ALL',
    conditions: [divergence({ window: { mode: 'ANY', candles: 5 } })] }] } };
  assert.match(text.summary(alert, definitions), /^Checked after every daily candle\. Triggers when bullish RSI \(14\) divergence in the last 5 candles \(regular; /);
  assert.equal(text.describeStep(divergence({ window: { mode: 'ANY', candles: 5 } }), definitions),
    'Bullish RSI (14) divergence (regular; lows 5–60 candles apart; first low at or below RSI 30; confirmed by the turn within 10 candles)',
    'a step counts on one candle, so its window is not named');
  assert.equal(text.stepCandles(divergence({ step: { candles: 3 } })), 1);
  const chip = text.chips(alert.definition, definitions).querySelector('.ca-chip');
  assert.equal(chip.querySelector('.ca-chip-text').title, 'Bullish RSI (14) divergence (regular) · within last 5 candles');
  assert.ok(chip.classList.contains('ca-chip-divergence'));
  dom.window.close();
});

test('a bullish divergence suggests buying, a bearish one selling, either direction neither', () => {
  const { dom, text } = load();
  assert.equal(text.expectedMove(divergence({})), 'LONG');
  assert.equal(text.expectedMove(divergence({ kinds: ['HIDDEN'] })), 'LONG', 'a hidden bullish divergence continues an uptrend');
  assert.equal(text.expectedMove(divergence({ direction: 'BEARISH' })), 'SHORT');
  assert.equal(text.expectedMove(divergence({ direction: 'ANY' })), 'MIXED');
  assert.equal(text.expectedMove(divergence({ negate: true })), null);
  assert.equal(text.fromTemplate('rsi-divergence').exitPlan.side, 'LONG', 'the template starts with a buy plan');
  dom.window.close();
});

test('a divergence reads in Polish with the glossary terms', () => {
  const dom = new JSDOM('<body></body>', { runScripts: 'outside-only', url: 'https://stockwatch.test/custom-alerts' });
  dom.window.StockWatchI18n = createI18n('src/main/resources/messages_pl.properties');
  dom.window.eval(source);
  const text = dom.window.StockWatchCustomAlerts;
  assert.equal(text.describe(divergence({ kinds: ['REGULAR', 'EXAGGERATED'] }), definitions),
    'Dywergencja wzrostowa RSI (14) (klasyczna, przesadzona; dołki w odstępie 5–60 świec; pierwszy dołek przy RSI 30 lub niżej; potwierdzona zwrotem w ciągu 10 świec)');
  assert.equal(text.describe(divergence({ direction: 'ANY', confirm: 'NONE', window: { mode: 'ANY', candles: 5 } }), definitions),
    'Dywergencja RSI (14), wzrostowa lub spadkowa, w ostatnich 5 świecach (klasyczna; dołki lub szczyty w odstępie 5–60 świec; '
    + 'pierwszy dołek przy RSI 30 lub niżej, pierwszy szczyt przy RSI 70 lub wyżej; bez potwierdzenia)');
  dom.window.close();
});

test('a condition on longer candles names them in its sentence and on its chip', () => {
  const { dom, text } = load();
  const rsi = { kind: 'VALUE', timeframe: '1mo', subject: { kind: 'INDICATOR', type: 'RSI', parameters: {}, output: 'value' }, operator: 'ABOVE',
    compare: { kind: 'VALUE', value: 50 } };
  assert.equal(text.describe(rsi, definitions), 'On monthly candles, RSI (14) is above 50');
  assert.equal(text.describe({ ...rsi, negate: true }, definitions), 'Not true: On monthly candles, RSI (14) is above 50');
  const example = text.fromTemplate('weekly-wave-three-daily-wave-five');
  const [weekly, daily] = [...text.chips(example.definition, definitions).querySelectorAll('.ca-chip')].map(chip => chip.textContent);
  assert.equal(weekly, 'Weekly A bullish Elliott Wave under way (Wave III) started within last 26 candles');
  assert.equal(daily, 'A bullish Elliott Wave signal (End of wave V) within last 5 candles');
  assert.match(text.summary(example, definitions), /Triggers when on weekly candles, a bullish Elliott Wave under way, started in the last 26 candles \(Wave III\) and on daily candles, a bullish Elliott Wave signal detected/);
  assert.match(text.summary({ ...example, intervals: ['DAILY', 'WEEKLY'] }, definitions), /and on the alert's own candles, a bullish/);
  dom.window.close();
});

test('a wave under way suggests its own direction, the end of one the move after it', () => {
  const { dom, text } = load();
  const wave = (stage, status) => ({ kind: 'PATTERN', family: 'ELLIOTT_WAVE', direction: 'BULLISH', patterns: [stage], ...(status ? { status } : {}) });
  assert.equal(text.expectedMove(wave('WAVE_III_END', 'UNDER_WAY')), 'LONG');
  assert.equal(text.expectedMove(wave('WAVE_III_END')), 'SHORT');
  assert.equal(text.expectedMove(wave('WAVE_IV_END', 'UNDER_WAY')), 'SHORT');
  assert.equal(text.expectedMove(wave('CORRECTION_END', 'UNDER_WAY')), 'SHORT');
  assert.deepEqual(['WAVE_III_END', 'WAVE_IV_END', 'WAVE_V_END', 'CORRECTION_END'].map(type => [text.waveRises(type, true), text.waveRises(type, false)]),
    [[true, false], [false, true], [true, false], [false, true]]);
  assert.equal(text.fromTemplate('weekly-wave-three-daily-wave-five').exitPlan, null, 'a weekly rise with a daily top points both ways');
  dom.window.close();
});

test('the examples come from the server catalog, with their trade plan sides', async () => {
  const dom = new JSDOM('<body></body>', { runScripts: 'outside-only', url: 'https://stockwatch.test/custom-alerts' });
  dom.window.StockWatchI18n = StockWatchI18n;
  dom.window.fetch = async () => ({ ok: true, json: async () => ({ indicators: [], patterns: {}, examples: EXAMPLES }) });
  dom.window.eval(source);
  const text = dom.window.StockWatchCustomAlerts;
  assert.equal(text.templates.length, 0, 'nothing before the catalog has loaded');
  assert.equal(text.fromTemplate('oversold-bounce'), null);
  await text.catalog();
  assert.deepEqual(Array.from(text.templates, template => template.id), EXAMPLES.map(example => example.id));
  assert.equal(text.fromTemplate('breakout-volume').exitPlan.side, 'LONG');
  assert.equal(text.fromTemplate('insider-cluster').exitPlan, null);
  dom.window.close();
});
