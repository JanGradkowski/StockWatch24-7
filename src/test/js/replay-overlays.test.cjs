// Signal overlays in candle replay (docs/charting-multichart-replay-sharing-plan.md §8 rows 11-17): they load as of
// the day the replay rests on, never while it plays or for each candle stepped by hand, never as of a later day than
// the chart stands on, and Elliott waves only when asked.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

function page() {
  const nodes = new Map();
  const element = () => ({hidden: true, dataset: {}, textContent: '', classList: {add() {}, remove() {}}});
  const get = id => { if (!nodes.has(id)) nodes.set(id, element()); return nodes.get(id); };
  const timers = [];
  const refreshed = [];
  const context = {
    document: {getElementById: get}, console,
    i18n: {t: (key, ...args) => [key, ...args].join(':'), date: value => new Date(value).toISOString().slice(0, 10)},
    setTimeout: (callback, ms) => { timers.push({callback, ms}); return timers.length; },
    clearTimeout: id => { if (timers[id - 1]) timers[id - 1].callback = null; },
    replayAsOf: '2024-03-13', replayOverlayDay: null, replayElliottDay: null, replayRestingDay: null,
    replayPlaying: false, replayOverlayTimer: null, patternRangeSignature: 'x', currentInterval: '1d',
    historicalCandlestickOverlayEnabled: true, harmonicOverlaysEnabled: true,
    elliottOverlaysEnabled: true, elliottSubwavesEnabled: false,
    patternRangeLoader: {reset() { context.resets = (context.resets || 0) + 1; }},
    // As the real refreshes do: an overlay switched on while the replay rests loads as of the resting day.
    refreshHistoricalCandlestickOverlay: () => {
      if (!context.replayOverlayDay && context.replayRestingDay) context.replayOverlayDay = context.replayRestingDay;
      refreshed.push(['candles', context.replayOverlayDay]);
    },
    refreshHarmonicOverlays: () => refreshed.push(['harmonics', context.replayOverlayDay]),
    refreshHistoricalElliottOverlays: () => refreshed.push(['waves', context.replayElliottDay])
  };
  vm.createContext(context);
  const source = fs.readFileSync('src/main/resources/static/js/stock-workspace.js', 'utf8');
  for (const name of ['replayOverlaysAt', 'updateReplayAnalyseWaves', 'analyseReplayWaves', 'resetReplayOverlays',
    'setOverlayStatus', 'replayStatusText', 'retagOverlayStatuses', 'forgetOverlaysAfter']) {
    const declaration = source.match(new RegExp('^  (?:async )?function ' + name + '\\([\\s\\S]*?^  }', 'm'));
    assert.ok(declaration, name);
    vm.runInContext(declaration[0], context);
  }
  const fire = () => timers.splice(0).forEach(timer => timer.callback?.());
  return {context, refreshed, timers, fire, get};
}

test('overlays load once the replay rests on a day, not while playing or for each candle stepped by hand', () => {
  const {context, refreshed, fire, timers} = page();
  for (const day of ['2024-03-13', '2024-03-14', '2024-03-15']) {
    context.replayAsOf = day;
    context.replayOverlaysAt(day, 'playing');
  }
  assert.equal(timers.length, 0);
  // Two steps by hand in quick succession: only the second day loads, after the pause.
  context.replayOverlaysAt('2024-03-18', 'paused');
  context.replayOverlaysAt('2024-03-19', 'paused');
  assert.deepEqual(refreshed, []);
  fire();
  assert.deepEqual(refreshed, [['candles', '2024-03-19'], ['harmonics', '2024-03-19']]);
  assert.equal(context.patternRangeSignature, null);
  // Playing on keeps them (they read nothing after their day) and says they update when paused.
  context.replayOverlaysAt('2024-03-20', 'playing');
  assert.equal(context.replayOverlayDay, '2024-03-19');
  assert.equal(refreshed.length, 2);
});

test('a step back before the overlays\' day clears them at once', () => {
  const {context, refreshed, fire} = page();
  context.replayOverlaysAt('2024-03-19', 'paused');
  fire();
  refreshed.length = 0;
  context.replayElliottDay = '2024-03-19';
  context.replayOverlaysAt('2024-03-18', 'paused');
  assert.equal(context.replayOverlayDay, null);
  assert.equal(context.replayElliottDay, null);
  assert.deepEqual(refreshed, [['candles', null], ['harmonics', null], ['waves', null]]);
  // Stepping back again by hand starts no scan per step: only the day it rests on loads, after the pause.
  context.replayOverlaysAt('2024-03-15', 'paused');
  assert.equal(refreshed.length, 3);
  fire();
  assert.deepEqual(refreshed.slice(3), [['candles', '2024-03-15'], ['harmonics', '2024-03-15']]);
});

test('Elliott waves are counted only when asked, as of the day the replay rests on', () => {
  const {context, refreshed, fire, get} = page();
  context.replayOverlaysAt('2024-03-19', 'paused');
  fire();
  assert.ok(!refreshed.some(([family]) => family === 'waves'));
  assert.equal(get('replayAnalyseWaves').hidden, false);
  context.analyseReplayWaves();
  assert.equal(context.replayElliottDay, '2024-03-19');
  assert.deepEqual(refreshed.at(-1), ['waves', '2024-03-19']);
  assert.equal(get('replayAnalyseWaves').hidden, true);
  // While playing there is nothing to analyse at; with Elliott off the button never shows.
  context.replayOverlaysAt('2024-03-20', 'playing');
  assert.equal(get('replayAnalyseWaves').hidden, true);
  context.elliottOverlaysEnabled = false;
  context.replayOverlaysAt('2024-03-21', 'paused');
  assert.equal(get('replayAnalyseWaves').hidden, true);
});

test('status lines name the day the overlay stands on, and say it updates when paused while playing', () => {
  const {context, get} = page();
  const status = get('harmonicOverlayStatus');
  context.setOverlayStatus(status, 'Two formations', '2024-03-19');
  assert.equal(status.textContent, 'replay.asOf:2024-03-19 · Two formations');
  context.replayOverlaysAt('2024-03-20', 'playing');
  assert.equal(status.textContent, 'replay.asOf:2024-03-19 · replay.updatesWhenPaused · Two formations');
  // A line another writer changed since is left alone.
  context.replayOverlaysAt('2024-03-20', 'paused');
  status.textContent = 'Building the hierarchy…';
  context.replayOverlaysAt('2024-03-21', 'playing');
  assert.equal(status.textContent, 'Building the hierarchy…');
  // An overlay that is off leaves its line empty, day or not.
  context.setOverlayStatus(status, '', '2024-03-19');
  assert.equal(status.textContent, '');
  // The live chart shows no day.
  context.replayAsOf = null;
  context.setOverlayStatus(status, 'Two formations', null);
  assert.equal(status.textContent, 'Two formations');
});

test('entering and leaving replay forget every overlay day and empty the range cache', () => {
  const {context} = page();
  context.replayOverlayDay = '2024-03-19';
  context.replayElliottDay = '2024-03-19';
  context.resetReplayOverlays();
  assert.equal(context.replayOverlayDay, null);
  assert.equal(context.replayElliottDay, null);
  assert.equal(context.resets, 1);
});

test('a jump back forgets later overlays before the chart reloads, so none flash as of a later day', () => {
  const {context} = page();
  context.replayOverlayDay = '2024-03-19';
  context.replayElliottDay = '2024-03-15';
  context.forgetOverlaysAfter('2024-03-18');
  assert.equal(context.replayOverlayDay, null);
  assert.equal(context.replayElliottDay, '2024-03-15');
  const source = fs.readFileSync('src/main/resources/static/js/stock-workspace.js', 'utf8');
  for (const name of ['loadChartAsOf', 'replayDayChanged']) {
    const body = source.match(new RegExp('^  (?:async )?function ' + name + '\\([\\s\\S]*?^  }', 'm'))[0];
    assert.ok(body.indexOf('forgetOverlaysAfter(day)') < body.indexOf('replayAsOf = day'), name);
  }
});
