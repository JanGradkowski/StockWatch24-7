const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const { JSDOM } = require('jsdom');
const { StockWatchI18n, createI18n } = require('./i18n-stub.cjs');
const source = fs.readFileSync('src/main/resources/static/js/assistant.js', 'utf8');
const STORE = 'stockwatch.assistant.v1';
const settle = () => new Promise(resolve => setTimeout(resolve, 0));

const PANEL = `<div data-assistant data-account="7"><button data-assistant-toggle></button>
  <section class="sw-assistant-panel" hidden><button data-assistant-new></button><button data-assistant-close></button>
    <div data-assistant-notice hidden><button data-assistant-notice-ok></button></div>
    <div data-assistant-log><p data-assistant-empty></p></div>
    <div data-assistant-suggestions><div data-assistant-chips></div></div>
    <form data-assistant-form><textarea data-assistant-input></textarea><span data-assistant-counter></span>
      <button type="submit" data-assistant-send></button></form></section></div>`;

/** Opens the panel; each question takes the next of `replies` ({ status, body }), and `messages` is a saved conversation. */
function setup(t, replies = [], messages = []) {
  const dom = new JSDOM(PANEL, { url: 'http://localhost/custom-alerts/new', runScripts: 'outside-only' });
  t.after(() => dom.window.close());
  const { window } = dom;
  window.StockWatchI18n = StockWatchI18n;
  window.sessionStorage.setItem(STORE, JSON.stringify({ account: '7', open: true, noticeSeen: true, messages }));
  const asked = [];
  window.fetch = async (url, options) => {
    asked.push(JSON.parse(options.body).messages.map(message => message.text));
    const { status, body, failure } = replies.shift();
    if (failure) return failure;
    return { ok: status === 200, status, redirected: false, url, json: async () => body };
  };
  window.eval(source);
  const all = selector => [...window.document.querySelectorAll(selector)];
  return { asked, all, window,
    ask: async text => { window.StockWatchAssistant.ask(text); await settle(); },
    texts: () => all('.sw-assistant-message .sw-assistant-text').map(node => node.textContent),
    retry: () => all('.is-error button')[0],
    saved: () => JSON.parse(window.sessionStorage.getItem(STORE)).messages };
}

test('an overloaded model is explained in the panel, and Try again asks the same question', async t => {
  const ui = setup(t, [{ status: 429, body: { code: 'MODEL_BUSY' } },
    { status: 200, body: { reply: 'Use **RSI**.', draft: null, link: null } }]);
  await ui.ask('How do I follow RSI?');
  assert.deepEqual(ui.texts(), ['How do I follow RSI?', StockWatchI18n.t('assistant.error.MODEL_BUSY')]);
  ui.retry().click();
  await settle();
  assert.deepEqual(ui.asked, [['How do I follow RSI?'], ['How do I follow RSI?']]);
  assert.deepEqual(ui.texts(), ['How do I follow RSI?', 'Use RSI.']);
  assert.equal(ui.all('.is-error').length, 0);
});

test('a used-up day is explained without a retry that cannot work', async t => {
  const ui = setup(t, [{ status: 429, body: { code: 'SITE_DAY' } }]);
  await ui.ask('Hi');
  assert.equal(ui.texts().at(-1), StockWatchI18n.t('assistant.error.SITE_DAY'));
  assert.equal(ui.retry(), undefined);
});

test('a question whose answer was lost by leaving the page says so and can be asked again', async t => {
  const ui = setup(t, [{ status: 200, body: { reply: 'Here it is.' } }], [{ role: 'user', text: 'Where are my alerts?' }]);
  assert.deepEqual(ui.texts(), ['Where are my alerts?', StockWatchI18n.t('assistant.error.interrupted')]);
  assert.equal(ui.asked.length, 0, 'nothing is asked without a click');
  ui.retry().click();
  await settle();
  assert.deepEqual(ui.asked, [['Where are my alerts?']]);
  assert.deepEqual(ui.saved().map(message => message.text), ['Where are my alerts?', 'Here it is.']);
});

test('a request cancelled by leaving the page is not blamed on the connection', async t => {
  for (const [leave, key] of [[true, 'interrupted'], [false, 'network']]) {
    let cancel;
    const ui = setup(t, [{ failure: new Promise((_, reject) => { cancel = reject; }) }]);
    await ui.ask('Hi');
    if (leave) ui.window.dispatchEvent(new ui.window.Event('beforeunload'));
    cancel(new TypeError('Failed to fetch'));
    await settle();
    assert.equal(ui.saved().at(-1).text, StockWatchI18n.t(`assistant.error.${key}`));
    assert.ok(ui.retry());
  }
});

test('an answered conversation is restored as it was', t => {
  const ui = setup(t, [], [{ role: 'user', text: 'Hi' }, { role: 'model', text: 'Hello' }]);
  assert.deepEqual(ui.texts(), ['Hi', 'Hello']);
});

test('every reason the server gives for not answering has a text in both languages', () => {
  const service = fs.readFileSync('src/main/java/org/example/stockwatch247/assistant/AssistantService.java', 'utf8');
  const codes = service.match(/enum Refusal \{([^}]+)\}/)[1].split(',').map(code => code.trim());
  assert.ok(codes.includes('MODEL_BUSY'));
  for (const i18n of [createI18n(), createI18n('src/main/resources/messages_pl.properties')]) {
    for (const code of [...codes, 'network', 'generic', 'interrupted']) assert.ok(i18n.has(`assistant.error.${code}`), code);
  }
});
