const {test} = require('node:test');
const assert = require('node:assert/strict');
const Layout = require('../../main/resources/static/js/chart-layout.js');

// docs/charting-multichart-replay-sharing-plan.md §2.3: the layout model the multi-chart stock page builds on.

test('one stock page read covers chart 1, the layout and the other charts, within the 8-scope limit', () => {
  assert.deepEqual(Layout.scopesToRead(), ['stock', 'stock.multi', 'stock.slot2', 'stock.slot3', 'stock.slot4']);
  assert.ok(Layout.scopesToRead().length <= 8);
  assert.equal(Layout.slotScope(0), 'stock');
  assert.equal(Layout.slotScope(2), 'stock.slot3');
  for (const scope of Layout.scopesToRead()) assert.match(scope, /^[a-z0-9][a-z0-9:._-]{0,63}$/);
});

test('a missing or broken layout is one chart following the page', () => {
  for (const payload of [null, undefined, 'x', [], {kind: '3x3'}]) {
    const layout = Layout.normalizeLayout(payload, '1wk');
    assert.equal(layout.kind, '1');
    assert.deepEqual(layout.slots, [{symbolMode: 'page', symbol: null, interval: '1wk'}]);
    assert.deepEqual(layout.links, {crosshair: true, time: true, symbol: true, interval: false});
    assert.deepEqual(layout.weights, [1]);
    assert.equal(Layout.isMulti(layout), false);
  }
});

test('saved slots are checked: chart 1 follows the page, bad symbols and intervals fall back', () => {
  const layout = Layout.normalizeLayout({
    version: 1, kind: '2h',
    slots: [{symbolMode: 'fixed', symbol: 'MSFT', interval: '1mo'}, {symbolMode: 'fixed', symbol: ' msft ', interval: '5min'}],
    links: {symbol: false, crosshair: 'yes'}, weights: [2, 99]
  }, '1d');
  assert.deepEqual(layout.slots, [
    {symbolMode: 'page', symbol: null, interval: '1d'},
    {symbolMode: 'fixed', symbol: 'MSFT', interval: '1d'}
  ]);
  assert.deepEqual(layout.links, {crosshair: true, time: true, symbol: false, interval: false});
  assert.deepEqual(layout.weights, [2, 1]);
  assert.equal(Layout.normalizeLayout({kind: '2v', slots: [{}, {symbolMode: 'fixed', symbol: '<script>'}]}).slots[1].symbolMode, 'page');
  assert.equal(Layout.slotSymbol(layout.slots[1], 'AAPL'), 'MSFT');
  assert.equal(Layout.slotSymbol(layout.slots[0], 'AAPL'), 'AAPL');
});

test('D·W·M shows daily, weekly and monthly with the interval link off', () => {
  const layout = Layout.normalizeLayout({kind: 'dwm', links: {interval: true}}, '1wk');
  assert.deepEqual(layout.slots.map(slot => slot.interval), ['1d', '1wk', '1mo']);
  assert.equal(layout.links.interval, false);
  assert.equal(Layout.setLink(layout, 'interval', true).links.interval, false);
  assert.equal(Layout.dwmArrangement(1200), 'columns');
  assert.equal(Layout.dwmArrangement(1199), 'rows');
});

test('switching kinds keeps the charts that stay', () => {
  let layout = Layout.normalizeLayout({kind: '2h', links: {symbol: false},
    slots: [{interval: '1wk'}, {symbolMode: 'fixed', symbol: 'TSLA', interval: '1mo'}]}, '1wk');
  layout = Layout.setKind(layout, '2v');
  assert.equal(layout.kind, '2v');
  assert.deepEqual(layout.slots[1], {symbolMode: 'fixed', symbol: 'TSLA', interval: '1mo'});
  const dwm = Layout.setKind(layout, 'dwm');
  assert.deepEqual(dwm.slots.map(slot => slot.interval), ['1d', '1wk', '1mo']);
  assert.equal(dwm.slots[1].symbol, 'TSLA');
  assert.equal(dwm.slots[2].symbolMode, 'page');
  assert.equal(Layout.setKind(dwm, '1').slots.length, 1);
  assert.equal(Layout.setKind(layout, 'nope'), layout);
});

test('a new symbol opens that stock page unless the symbol link is off and it is not chart 1', () => {
  const linked = Layout.normalizeLayout({kind: '2h'});
  assert.deepEqual(Layout.changeSymbol(linked, 1, 'msft'), {layout: linked, navigate: 'MSFT'});
  assert.equal(Layout.changeSymbol(linked, 0, 'NVDA').navigate, 'NVDA');
  assert.equal(Layout.changeSymbol(linked, 1, '../x').navigate, null);

  const unlinked = Layout.setLink(linked, 'symbol', false);
  const changed = Layout.changeSymbol(unlinked, 1, 'msft');
  assert.equal(changed.navigate, null);
  assert.deepEqual(changed.layout.slots[1], {symbolMode: 'fixed', symbol: 'MSFT', interval: '1d'});
  assert.equal(Layout.changeSymbol(unlinked, 0, 'MSFT').navigate, 'MSFT');
  // Turning the link back on brings every chart back to the page symbol.
  assert.equal(Layout.setLink(changed.layout, 'symbol', true).slots[1].symbolMode, 'page');
});

test('the interval link moves every chart together', () => {
  let layout = Layout.normalizeLayout({kind: '2h', slots: [{interval: '1d'}, {interval: '1mo'}]}, '1d');
  assert.deepEqual(Layout.changeInterval(layout, 1, '1wk').slots.map(slot => slot.interval), ['1d', '1wk']);
  layout = Layout.setLink(layout, 'interval', true);
  assert.deepEqual(layout.slots.map(slot => slot.interval), ['1d', '1d']);
  assert.deepEqual(Layout.changeInterval(layout, 1, '1mo').slots.map(slot => slot.interval), ['1mo', '1mo']);
  assert.equal(Layout.changeInterval(layout, 1, '4h'), layout);
});

test('removing a chart never removes chart 1 and falls back to one chart', () => {
  const two = Layout.normalizeLayout({kind: '2h'});
  assert.equal(Layout.removeSlot(two, 0), two);
  assert.equal(Layout.removeSlot(two, 1).kind, '1');
  const dwm = Layout.normalizeLayout({kind: 'dwm'});
  const left = Layout.removeSlot(dwm, 1);
  assert.equal(left.kind, '2h');
  assert.deepEqual(left.slots.map(slot => slot.interval), ['1d', '1mo']);
});

test('the 2x2 grid holds four charts and 1 + 2 three; removing one picks the layout that fits what is left', () => {
  const grid = Layout.normalizeLayout({kind: '2x2'});
  assert.equal(grid.slots.length, 4);
  assert.deepEqual(grid.weights, [1, 1, 1, 1]);
  assert.equal(Layout.slotScope(3), 'stock.slot4');
  // From D·W·M the three charts stay and a fourth follows the page.
  const fromDwm = Layout.setKind(Layout.normalizeLayout({kind: 'dwm'}), '2x2');
  assert.deepEqual(fromDwm.slots.map(slot => slot.interval), ['1d', '1wk', '1mo', '1d']);
  assert.equal(Layout.setKind(fromDwm, '1+2').slots.length, 3);
  // New charts add the intervals not on screen yet, or follow chart 1 while the interval link is on.
  assert.deepEqual(Layout.setKind(Layout.normalizeLayout(null, '1wk'), '2x2').slots.map(slot => slot.interval), ['1wk', '1d', '1mo', '1d']);
  assert.deepEqual(Layout.setKind(Layout.normalizeLayout(null), '1+2').slots.map(slot => slot.interval), ['1d', '1wk', '1mo']);
  const linked = Layout.normalizeLayout({kind: '1', links: {interval: true}}, '1mo');
  assert.deepEqual(Layout.setKind(linked, '2h').slots.map(slot => slot.interval), ['1mo', '1mo']);
  const three = Layout.removeSlot(grid, 3);
  assert.equal(three.kind, '1+2');
  assert.equal(three.slots.length, 3);
  assert.equal(Layout.removeSlot(three, 1).kind, '2h');
  assert.equal(Layout.removeSlot(Layout.normalizeLayout({kind: '2v'}), 1).kind, '1');
  // Phones show one at a time and tablets chart 1 with the picked chart, as for D·W·M.
  assert.deepEqual(Layout.renderedSlots(grid, 390, 3), [3]);
  assert.deepEqual(Layout.renderedSlots(grid, 800, 3), [0, 3]);
  assert.deepEqual(Layout.renderedSlots(grid, 1440, 0), [0, 1, 2, 3]);
});

test('each layout has one arrangement on screen and a share of the chart height for chart 1', () => {
  assert.equal(Layout.arrangement('2h', 1, 390), '1');
  assert.equal(Layout.arrangement('dwm', 2, 800), '2h');
  assert.equal(Layout.arrangement('2x2', 2, 800), '2h');
  assert.equal(Layout.arrangement('2v', 2, 800), '2v');
  assert.equal(Layout.arrangement('dwm', 3, 1200), 'dwm-columns');
  assert.equal(Layout.arrangement('dwm', 3, 1199), 'dwm-rows');
  // 1 + 2: chart 1 large on the left and two stacked beside it, or below it in a row when the area is narrower.
  assert.equal(Layout.arrangement('1+2', 3, 1200), 'one-two-columns');
  assert.equal(Layout.arrangement('1+2', 3, 1100), 'one-two-rows');
  assert.equal(Layout.arrangement('2x2', 4, 1100), '2x2');
  assert.deepEqual(['1', '2h', '2v', 'dwm-columns', 'dwm-rows', 'one-two-columns', 'one-two-rows', '2x2'].map(Layout.heightShare),
    [1, 1, 0.5, 1, 1 / 3, 1, 0.5, 0.5]);
});

test('a layout draws at most 40 indicators and an inactive chart at most 12, hiding the rest without deleting', () => {
  assert.deepEqual(Layout.renderLimits([50]), [{count: 50, render: 50, inactiveHidden: 0, overCapHidden: 0}]);
  assert.deepEqual(Layout.renderLimits([10, 20], 0), [
    {count: 10, render: 10, inactiveHidden: 0, overCapHidden: 0},
    {count: 20, render: 12, inactiveHidden: 8, overCapHidden: 0}
  ]);
  // The active chart is served first, so after a switch it gets its full set.
  assert.deepEqual(Layout.renderLimits([10, 20], 1).map(entry => entry.render), [10, 20]);
  // Loaded over the cap (for example after switching to D·W·M): the active chart first, then the others in order.
  const over = Layout.renderLimits([35, 12, 12], 0);
  assert.deepEqual(over.map(entry => entry.render), [35, 5, 0]);
  assert.deepEqual(over.map(entry => entry.overCapHidden), [0, 7, 12]);
  assert.equal(over.reduce((sum, entry) => sum + entry.render, 0), 40);
});

test('adding indicators is refused when the layout would go over 40', () => {
  assert.equal(Layout.canAddIndicators([20, 19]), true);
  assert.equal(Layout.canAddIndicators([20, 20]), false);
  assert.equal(Layout.canAddIndicators([20, 10], 11), false);
  assert.equal(Layout.canAddIndicators([60]), true);
});

test('phones render one chart at a time, tablets two, wider screens all', () => {
  const dwm = Layout.normalizeLayout({kind: 'dwm'});
  assert.equal(Layout.viewport(699), 'phone');
  assert.equal(Layout.viewport(700), 'tablet');
  assert.equal(Layout.viewport(1024), 'desktop');
  assert.deepEqual(Layout.kindsFor(390), ['1', '2h']);
  assert.deepEqual(Layout.kindsFor(1280), ['1', '2h', '2v', 'dwm', '1+2', '2x2']);
  assert.deepEqual(Layout.renderedSlots(dwm, 390, 2), [2]);
  assert.deepEqual(Layout.renderedSlots(dwm, 390, 7), [0]);
  assert.deepEqual(Layout.renderedSlots(dwm, 800, 0), [0, 1]);
  assert.deepEqual(Layout.renderedSlots(dwm, 800, 2), [0, 2]);
  assert.deepEqual(Layout.renderedSlots(dwm, 1440, 2), [0, 1, 2]);
  assert.deepEqual(Layout.renderedSlots(Layout.normalizeLayout(null), 390, 1), [0]);
});

test('slot labels come from a translated template', () => {
  assert.equal(Layout.slotLabel(1, 'MSFT', 'weekly', 'Chart {0}: {1}, {2}'), 'Chart 2: MSFT, weekly');
  assert.equal(Layout.slotLabel(0, 'AAPL', 'dzienny', 'Wykres {0}: {1}, {2}'), 'Wykres 1: AAPL, dzienny');
});

test('a saved layout keeps its links when the page opens on another interval or with a fixed stock saved', () => {
  const saved = {kind: '2h', links: {symbol: false, interval: true, crosshair: true, time: true},
    slots: [{symbolMode: 'page', interval: '1wk'}, {symbolMode: 'fixed', symbol: 'MSFT', interval: '1wk'}]};
  const linked = Layout.normalizeLayout(saved, '1d');
  assert.deepEqual(linked.slots.map(slot => slot.interval), ['1d', '1d']);
  assert.equal(linked.slots[1].symbol, 'MSFT');
  const symbolLinked = Layout.normalizeLayout({...saved, links: {...saved.links, symbol: true, interval: false}}, '1d');
  assert.deepEqual(symbolLinked.slots.map(slot => [slot.symbolMode, slot.interval]), [['page', '1d'], ['page', '1wk']]);
});
