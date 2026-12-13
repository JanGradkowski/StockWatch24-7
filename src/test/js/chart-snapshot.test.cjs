const {test} = require('node:test');
const assert = require('node:assert/strict');
const Snapshot = require('../../main/resources/static/js/chart-snapshot.js');
const i18n = require('./i18n-stub.cjs').StockWatchI18n;

// A canvas whose 2D context records what is drawn; text is 7 px per character.
function fakeCanvas() {
  const calls = [];
  const context = {
    calls,
    scale: (x, y) => calls.push(['scale', x, y]),
    fillRect: (...args) => calls.push(['fillRect', ...args]),
    drawImage: (image, x, y) => calls.push(['drawImage', image, x, y]),
    fillText: (text, x, y) => calls.push(['fillText', text, x, y]),
    measureText: text => ({width: String(text).length * 7}),
    set fillStyle(value) { calls.push(['fillStyle', value]); },
    set font(value) { calls.push(['font', value]); }
  };
  return {width: 0, height: 0, getContext: () => context, context};
}

const fakeDocument = {created: [], createElement(tag) {
  assert.equal(tag, 'canvas');
  const canvas = fakeCanvas();
  this.created.push(canvas);
  return canvas;
}};

function composeWith(overrides = {}) {
  fakeDocument.created = [];
  const chartCanvas = {width: 2000, height: 1000};
  const canvas = Snapshot.compose({
    document: fakeDocument, chartCanvas, cssWidth: 1000, title: 'AAPL · Daily · 30 Nov 2026 · StockWatch 24/7',
    legends: [{top: 10, left: 4, lines: ['RSI 14  55.20']}], credit: i18n.t('sw.snapshot.credit'),
    background: '#ffffff', color: '#182230', mutedColor: '#5b6573', ...overrides
  });
  return {canvas, chartCanvas, texts: canvas.context.calls.filter(call => call[0] === 'fillText').map(call => call[1])};
}

test('the size cap keeps images inside 4,096 px per side and 16 million pixels', () => {
  assert.equal(Snapshot.fitScale(1600, 900), 1);
  assert.equal(Snapshot.fitScale(8192, 1000), 0.5);
  const scale = Snapshot.fitScale(4000, 4000);
  assert.ok(Math.floor(4000 * scale) * Math.floor(4000 * scale) <= 16000000);
  assert.ok(scale > 0.99, `only as much as needed (${scale})`);
  assert.equal(Snapshot.fitScale(0, 100), 1);
});

test('file names keep the symbol and replace characters a file name cannot hold', () => {
  const date = new Date('2026-11-30T12:00:00Z');
  assert.equal(Snapshot.fileName('^GSPC', '1d', date), '^GSPC-1d-2026-11-30.png');
  assert.equal(Snapshot.fileName('BRK.B', '1wk', date), 'BRK.B-1wk-2026-11-30.png');
  assert.equal(Snapshot.fileName('A/B C', '1mo', date), 'A_B_C-1mo-2026-11-30.png');
  assert.equal(Snapshot.fileName('', '1d', date), 'chart-1d-2026-11-30.png');
});

test('the image holds the title, the chart, legends and the market-data credit', () => {
  const {canvas, chartCanvas, texts} = composeWith();
  assert.equal(canvas.width, 2000);
  assert.equal(canvas.height, 1000 + (30 + 22) * 2);
  const draw = canvas.context.calls.find(call => call[0] === 'drawImage');
  assert.equal(draw[1], chartCanvas);
  assert.equal(draw[3], 60, 'the chart starts below the title line');
  assert.ok(texts[0].startsWith('AAPL · Daily'));
  assert.ok(texts.includes('RSI 14  55.20'));
  assert.equal(texts.at(-1), 'Market data: third-party providers · personal, non-commercial use · not investment advice');
  assert.deepEqual([chartCanvas.width, chartCanvas.height], [0, 0], 'the screenshot canvas is released');
});

test('a large chart is scaled down instead of producing an oversized image', () => {
  const {canvas} = composeWith({chartCanvas: {width: 6000, height: 3000}, cssWidth: 2000});
  assert.ok(canvas.width <= 4096 && canvas.height <= 4096);
  assert.ok(canvas.width * canvas.height <= 16000000);
  const firstDrawing = canvas.context.calls.find(call => !['font', 'fillStyle'].includes(call[0]));
  assert.equal(firstDrawing[0], 'scale', 'everything is drawn through the scale');
});

test('on a narrow image the credit wraps onto more lines instead of losing words', () => {
  const credit = i18n.t('sw.snapshot.credit');
  const wide = composeWith();
  const {canvas, texts} = composeWith({chartCanvas: {width: 1000, height: 1400}, cssWidth: 500});
  const creditLines = texts.slice(2);
  assert.equal(creditLines.length, 2);
  assert.equal(creditLines.join(' · '), credit, 'every part of the credit is kept');
  assert.ok(creditLines.every(line => line.length * 7 <= 480), 'each line fits the width');
  assert.ok(!creditLines.some(line => line.endsWith('…')));
  assert.equal(canvas.height, 1400 + (30 + 22 + 14) * 2, 'the footer grows by a line');
  const phone = composeWith({chartCanvas: {width: 700, height: 1400}, cssWidth: 350});
  assert.equal(phone.texts.slice(2).join(' · '), credit, 'a very narrow image uses three lines, still complete');
  assert.equal(wide.canvas.height, 1000 + (30 + 22) * 2, 'a wide image keeps one footer line');
});

test('long lines are shortened with an ellipsis to the image width', () => {
  const {texts} = composeWith({chartCanvas: {width: 300, height: 200}, cssWidth: 300, credit: 'x'.repeat(200)});
  const credit = texts.at(-1);
  assert.ok(credit.endsWith('…'));
  assert.ok(credit.length * 7 <= 280);
});

test('copying is offered only where the browser can put a PNG on the clipboard', () => {
  const clipboard = {write: () => Promise.resolve()};
  assert.equal(Snapshot.canCopy({navigator: {}}), false);
  assert.equal(Snapshot.canCopy({navigator: {clipboard}}), false, 'no ClipboardItem');
  assert.equal(Snapshot.canCopy({navigator: {clipboard}, ClipboardItem: Object.assign(function () {}, {supports: () => false})}), false);
  assert.equal(Snapshot.canCopy({navigator: {clipboard}, ClipboardItem: Object.assign(function () {}, {supports: type => type === 'image/png'})}), true);
  assert.equal(Snapshot.canCopy({navigator: {clipboard}, ClipboardItem: function () {}}), true, 'older browsers without supports()');
});

test('the clipboard item is built at once with the PNG as a promise, as Safari requires', async () => {
  const written = [];
  let encode;
  class Item { constructor(items) { this.items = items; } }
  const env = {ClipboardItem: Item, navigator: {clipboard: {write: items => { written.push(...items); return Promise.resolve(); }}}};
  const canvas = {toBlob: (callback, type) => { assert.equal(type, 'image/png'); encode = callback; }};
  const done = Snapshot.copy(canvas, env);
  assert.equal(written.length, 1, 'write runs before the PNG is encoded');
  const pending = written[0].items['image/png'];
  assert.ok(pending instanceof Promise);
  const blob = {type: 'image/png'};
  encode(blob);
  assert.equal(await pending, blob);
  await done;
});

test('a PNG that fails to encode rejects the clipboard promise', async () => {
  let item;
  const env = {ClipboardItem: class { constructor(items) { item = items; } },
    navigator: {clipboard: {write: () => Promise.resolve()}}};
  Snapshot.copy({toBlob: callback => callback(null)}, env);
  await assert.rejects(item['image/png']);
});

test('a layout image puts the charts side by side or stacked, adds the credit once, keeps the limits and releases the tiles', () => {
  const tile = (width, height) => ({width, height});
  fakeDocument.created = [];
  const tiles = [tile(1600, 900), tile(1600, 900)];
  const row = Snapshot.composeLayout({document: fakeDocument, tiles, direction: 'row', ratio: 2, credit: i18n.t('sw.snapshot.credit'),
    background: '#0d1117', color: '#e8edf3', mutedColor: '#9aa4b2'});
  const draws = row.context.calls.filter(call => call[0] === 'drawImage').map(call => [call[2], call[3]]);
  assert.deepEqual(draws, [[0, 0], [1616, 0]], 'side by side with an 8 px gap');
  assert.equal(row.width, 3216);
  assert.ok(row.height > 900, 'the credit sits under the charts');
  assert.ok(row.context.calls.some(call => call[0] === 'fillText'), 'one credit');
  assert.deepEqual(tiles.map(item => [item.width, item.height]), [[0, 0], [0, 0]], 'tiles released');

  const stacked = [tile(3000, 2000), tile(3000, 2000), tile(3000, 2000)];
  const column = Snapshot.composeLayout({document: fakeDocument, tiles: stacked, direction: 'column', ratio: 2, credit: '',
    background: '#fff', color: '#000'});
  const columnDraws = column.context.calls.filter(call => call[0] === 'drawImage').map(call => [call[2], call[3]]);
  assert.deepEqual(columnDraws, [[0, 0], [0, 2016], [0, 4032]]);
  assert.ok(column.height <= 4096 && column.width * column.height <= 16000000, `${column.width}×${column.height} inside the limits`);

  // A grid (1 + 2 or 2×2): each tile where its chart sits on screen.
  const grid = [tile(1200, 800), tile(600, 380), tile(600, 380)];
  const placed = Snapshot.composeLayout({document: fakeDocument, tiles: grid, places: [{x: 0, y: 0}, {x: 1212, y: 0}, {x: 1212, y: 420}],
    ratio: 1, credit: '', background: '#fff', color: '#000'});
  assert.deepEqual(placed.context.calls.filter(call => call[0] === 'drawImage').map(call => [call[2], call[3]]), [[0, 0], [1212, 0], [1212, 420]]);
  assert.equal(placed.width, 1812);
  assert.equal(placed.height, 800);
});
