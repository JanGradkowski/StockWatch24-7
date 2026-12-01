/* Browser check of the stock chart workbench: the rendered stock page with production JS/CSS and
 * deterministic API fixtures (no server or market data needed). Generate the fixtures first:
 *
 *   ./mvnw test -Ddesign.preview.capture=true \
 *     -Dtest='StockWatch247ApplicationTests#indexAliasIsSearchableAndNavigatesWithTheCanonicalSymbol,ChartIndicatorCatalogTest#capturesTheCatalogForTheBrowserCheckWhenAsked'
 *   npm run test:chart:browser
 *
 * Screenshots are written to target/stock-chart-browser for review. */
const { chromium } = require('playwright');
const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const { messages, messagesScript } = require('./i18n-fixture.cjs');

const repo = path.resolve(__dirname, '..');
const previews = path.join(repo, 'target/design-preview');
const output = path.join(repo, 'target/stock-chart-browser');
fs.mkdirSync(output, { recursive: true });
const HOST = 'http://chart.test';
const DAY = 86400;

function fixture(name) {
  const file = path.join(previews, name);
  assert.ok(fs.existsSync(file), `Missing ${name}; run the capture command at the top of this script first.`);
  return fs.readFileSync(file, 'utf8');
}

function stockTemplate() {
  const files = fs.readdirSync(previews).filter(file => file.startsWith('_stock_SPX-') && file.endsWith('.html'));
  files.sort((a, b) => fs.statSync(path.join(previews, b)).mtimeMs - fs.statSync(path.join(previews, a)).mtimeMs);
  assert.ok(files.length, 'Missing the rendered stock page; run the capture command at the top of this script first.');
  return fs.readFileSync(path.join(previews, files[0]), 'utf8');
}

/** Deterministic candles ending on Friday 9 October 2026: a trend, two cycles and varying volume. */
function candles(interval) {
  const result = [];
  const count = 1600;
  const step = interval === '1wk' ? 7 * DAY : interval === '1mo' ? 30 * DAY : DAY;
  let time = Date.UTC(2026, 9, 9) / 1000;
  while (result.length < count) {
    const weekday = new Date(time * 1000).getUTCDay();
    if (interval !== '1d' || (weekday !== 0 && weekday !== 6)) result.push(time);
    time -= step;
  }
  return result.reverse().map((timestamp, index) => {
    const close = 3000 + index * 2.2 + Math.sin(index / 9) * 60 + Math.sin(index / 41) * 140;
    const open = close - Math.cos(index / 3) * 18;
    return { timestamp, openPrice: open, highPrice: Math.max(open, close) + 14 + (index % 5) * 3,
      lowPrice: Math.min(open, close) - 12 - (index % 7) * 2, closePrice: close, volume: 2_000_000 + (index % 13) * 150_000 };
  });
}

/** Indicator values in the right range per placement; enough to exercise panes, legends and fills. */
function indicatorBatch(body, catalog, interval) {
  const bars = candles(interval).filter(bar => (!body.from || bar.timestamp >= body.from) && (!body.to || bar.timestamp <= body.to));
  return { interval, indicators: body.indicators.map(config => {
    const definition = catalog.indicators.find(item => item.type === config.type);
    if (!definition) return { id: config.id, type: config.type, error: 'Unknown indicator.' };
    const series = definition.outputs.filter(output => output.style !== 'MARKERS').map((output, outputIndex) => ({
      key: output.key, label: output.key, style: output.style,
      points: bars.map((bar, index) => {
        const window = bars.slice(Math.max(0, index - 9), index + 1);
        const average = window.reduce((sum, item) => sum + item.closePrice, 0) / window.length;
        const value = definition.placement === 'PRICE' ? average + (outputIndex - 1) * 40
          : definition.placement === 'VOLUME' ? bar.volume : 50 + 30 * Math.sin(index / 8 + outputIndex);
        return { timestamp: bar.timestamp, value };
      })
    }));
    return { id: config.id, type: config.type, label: definition.shortName, placement: definition.placement,
      parameters: config.parameters, series, references: definition.references, markers: [], shapes: [] };
  }) };
}

async function run(browser, { language, catalog }) {
  const polish = language === 'pl';
  const text = messages(polish ? 'messages_pl.properties' : 'messages.properties');
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 }, acceptDownloads: true });
  page.setDefaultTimeout(15000);
  const errors = [];
  const mutations = [];
  page.on('pageerror', error => { errors.push(error.message); console.error(`[${language}] page error:`, error.message); });
  let alertId = 0;
  await page.route('**/*', async route => {
    const request = route.request();
    const url = new URL(request.url());
    const json = (body, status = 200) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(body) });
    if (url.origin !== HOST) return route.abort();
    const pathname = url.pathname;
    if (pathname === '/stock/SPX') return route.fulfill({ contentType: 'text/html', body: stockTemplate() });
    if (pathname === '/i18n/messages.js') return route.fulfill({ contentType: 'application/javascript', body: messagesScript(text, language) });
    if (pathname.startsWith('/api/')) {
      if (request.method() !== 'GET') mutations.push({ method: request.method(), pathname, body: request.postData() });
      const symbol = '%5EGSPC';
      if (pathname === '/api/chart-indicators/catalog') return json(catalog);
      if (pathname === `/api/stocks/${symbol}/candles`) {
        // Pages of history, newest first, like the real endpoint: `before` is the oldest timestamp already loaded.
        const before = Number(url.searchParams.get('before') || Infinity);
        const limit = Number(url.searchParams.get('limit') || 1000);
        const older = candles(url.searchParams.get('interval') || '1d').filter(bar => bar.timestamp < before);
        const page = older.slice(-limit);
        return json({ candles: page, nextCursor: page.length ? page[0].timestamp : null, hasMore: older.length > page.length,
          source: 'CACHE', failureMessage: null });
      }
      if (pathname === `/api/stocks/${symbol}/meta`) return json({ instrumentType: 'INDEX', currency: 'USD' });
      if (pathname === `/api/stocks/${symbol}/live`) {
        const now = Math.floor(Date.now() / 1000);
        return json({ price: 5180.5, changePercent: 0.42, timestamp: now, quotedAt: now, marketOpen: true, source: 'Twelve Data' });
      }
      if (pathname === `/api/stocks/${symbol}/splits`) return json([]);
      if (pathname === `/api/stocks/${symbol}/chart-indicators`) {
        return json(indicatorBatch(JSON.parse(request.postData()), catalog, url.searchParams.get('interval') || '1d'));
      }
      if (pathname === `/api/stocks/${symbol}/technical-outlook/subscriptions`) {
        return json({ symbol: '^GSPC', intervals: { DAILY: false, WEEKLY: false, MONTHLY: false } });
      }
      if (pathname === `/api/stocks/${symbol}/elliott-waves/hierarchy`) return json({ available: false, waves: [] });
      if (pathname.startsWith(`/api/stocks/${symbol}/`) && pathname.endsWith('/range')) {
        return json({ signals: [], structures: [], candidates: [], formations: [], completedCandlesLoaded: 0 });
      }
      if (pathname === '/api/stocks/search/local') return json([{ symbol: 'SPY', name: 'SPDR S&P 500 ETF Trust' }]);
      if (pathname === `/api/alerts/${symbol}`) return json({ trackedStocks: 0, maxTrackedStocks: 300, rules: [] });
      if (pathname === `/api/alerts/${symbol}/elliott-cards`) return json([]);
      if (pathname === '/api/chart-state/drawings') return json({ drawings: [] });
      if (pathname.startsWith('/api/custom-alerts/for-stock/')) return json([]);
      if (pathname.startsWith('/api/chart-state/drawings/')) {
        return json({ id: decodeURIComponent(pathname.split('/').pop()), version: 1, payload: JSON.parse(request.postData() || '{}') });
      }
      if (pathname.startsWith('/api/chart-state/layouts/')) return request.method() === 'GET' ? route.fulfill({ status: 204 }) : json({});
      if (pathname.startsWith('/api/chart-state/templates')) return json({ templates: [] });
      if (pathname === '/api/chart-alerts' && request.method() === 'POST') {
        const body = JSON.parse(request.postData());
        return json({ ...body, id: ++alertId, active: true, triggerCount: 0 });
      }
      if (pathname === '/api/chart-alerts') return json({ alerts: [] });
      return json({});
    }
    const relative = pathname.replace(/-[a-f0-9]{32}(?=\.(js|css)$)/, '');
    const file = path.join(repo, 'src/main/resources/static', relative);
    if (file.startsWith(path.join(repo, 'src/main/resources/static')) && fs.existsSync(file) && fs.statSync(file).isFile()) {
      const contentType = file.endsWith('.js') ? 'application/javascript' : file.endsWith('.css') ? 'text/css'
        : file.endsWith('.svg') ? 'image/svg+xml' : 'application/octet-stream';
      return route.fulfill({ contentType, body: fs.readFileSync(file) });
    }
    return route.fulfill({ status: 404, body: '' });
  });

  const shot = name => page.screenshot({ path: path.join(output, `${language}-${name}.png`) });
  await page.goto(`${HOST}/stock/SPX`);
  await page.waitForFunction(() => !document.body.classList.contains('stock-is-loading'));
  await page.locator('.ind-legend[data-slot="price"]').waitFor();
  await page.locator('#priceChartPanel').scrollIntoViewIfNeeded();

  // The one chart: price and volume panes, the drawing rail, and the symbol row of the legend.
  assert.deepEqual(await page.evaluate(() => chartView.indicatorManager.slots), ['price', 'volume']);
  assert.ok(await page.locator('#drawingToolbarHost .draw-rail').isVisible());
  assert.match(await page.locator('.ind-legend-symbol').innerText(), /\^GSPC/);

  // A tool group opens beside the rail, whole and inside the window, and its back button returns to the rail.
  await page.locator('#drawingToolbarHost .draw-rail-more').nth(2).click();
  const flyout = page.locator('.draw-flyout');
  await flyout.waitFor();
  const placement = await page.evaluate(() => {
    const node = document.querySelector('.draw-flyout');
    const rail = document.querySelector('#drawingToolbarHost .draw-rail');
    const rect = node.getBoundingClientRect();
    return { inRail: rail.contains(node), railRight: Math.round(rail.getBoundingClientRect().right), left: Math.round(rect.left),
      right: Math.round(rect.right), top: Math.round(rect.top), bottom: Math.round(rect.bottom), width: innerWidth, height: innerHeight,
      railScrollsSideways: rail.scrollWidth > rail.clientWidth + 1 };
  });
  assert.ok(!placement.inRail && placement.left >= placement.railRight && placement.right <= placement.width
    && placement.top >= 0 && placement.bottom <= placement.height, `the tool group is whole and on screen: ${JSON.stringify(placement)}`);
  assert.ok(!placement.railScrollsSideways, 'the rail never scrolls sideways');
  assert.equal((await flyout.locator('.draw-flyout-back').innerText()).trim(), text['draw.rail.back']);
  await shot('tool-group');
  await flyout.locator('.draw-flyout-back').click();
  assert.equal(await page.locator('.draw-flyout').count(), 0);
  // The captured page was rendered in English; script-built text follows the served bundle.
  if (!polish) assert.equal((await page.locator('#openIndicatorBrowser').innerText()).trim(), 'Indicators');

  // Indicator list: every catalog entry, translated, searchable; RSI gets its own pane.
  await page.click('#openIndicatorBrowser');
  const browserDialog = page.locator('dialog.ind-browser');
  await browserDialog.waitFor();
  assert.equal((await browserDialog.locator('.draw-dialog-title').innerText()).trim(), text['ind.browser.title']);
  assert.ok((await browserDialog.innerText()).includes(text['ind.category.MOVING_AVERAGES']));
  assert.equal(await browserDialog.locator('.ind-browser-item').count(), catalog.indicators.length);
  const listText = await browserDialog.innerText();
  assert.doesNotMatch(listText, /\b(ind|sw|draw|alert)\.[A-Za-z_]+\.[A-Za-z_]/, 'an untranslated key is shown');
  await browserDialog.locator('input[type="search"]').fill(text['ind.RSI.name'].slice(0, 12));
  await browserDialog.locator('.ind-browser-item', { hasText: text['ind.RSI.name'] }).first().click();
  await page.waitForFunction(() => chartView.indicatorManager.slots.length === 3);
  await shot('rsi-pane');

  // Settings: a new length is applied and shown in the legend.
  await page.locator('.ind-legend-row[data-indicator^="rsi"] .ind-legend-name').click();
  const settings = page.locator('dialog.ind-settings');
  await settings.waitFor();
  await settings.locator('input[type="number"]').first().fill('21');
  await settings.locator('button[type="submit"]').click();
  await page.waitForFunction(() => /RSI 21/.test(document.querySelector('.ind-legend-row[data-indicator^="rsi"]')?.textContent || ''));

  // Every chart type, the price-only ones on their own chart.
  for (const type of await page.locator('[data-chart-type]').evaluateAll(nodes => nodes.map(node => node.dataset.chartType))) {
    await page.click('#chartTypeTrigger');
    await page.click(`[data-chart-type="${type}"]`);
    const priceOnly = await page.evaluate(name => StockWatchChartTypes.isPriceOnly(name), type);
    assert.equal(await page.locator('#priceOnlyChartContainer').isVisible(), priceOnly, type);
    if (priceOnly) await shot(`type-${type}`);
  }
  await page.click('#chartTypeTrigger');
  await page.click('[data-chart-type="candles"]');

  // Price scale and date range.
  await page.click('[data-chart-scale="log"]');
  assert.equal(await page.evaluate(() => chartView.chart.priceScale('right').options().mode), 1);
  await page.click('[data-chart-scale="log"]');
  assert.equal(await page.evaluate(() => chartView.chart.priceScale('right').options().mode), 0);
  // Percentage and indexed scales measure the candles from the first visible bar. Lines on the price scale use the
  // same base, so a price lands on the same pixel for both (a plain line series is measured from its own value).
  const emaId = await page.evaluate(() => chartView.indicatorManager.add('EMA').id);
  await page.waitForFunction(id => chartView.indicatorManager.visuals.get(id)?.outputs.get('value'), emaId);
  for (const mode of ['percent', 'indexed']) {
    await page.click(`[data-chart-scale="${mode}"]`);
    const apart = await page.evaluate(id => {
      const line = chartView.indicatorManager.visuals.get(id).outputs.get('value');
      return Math.max(...[5600, 6200, 6800].map(price => Math.abs(line.priceToCoordinate(price) - chartView.priceSeries.priceToCoordinate(price))));
    }, emaId);
    assert.ok(apart < 0.5, `${mode}: the EMA is measured from the candles' base (${apart}px apart)`);
    await page.click(`[data-chart-scale="${mode}"]`);
  }
  await page.evaluate(id => chartView.indicatorManager.remove(id), emaId);

  // A volume average lives in the volume pane. With volume off it is not drawn: on the candles' scale its share
  // counts would flatten them. Its legend row stays, and turning volume on draws it again without a new request.
  const volumeMaId = await page.evaluate(() => chartView.indicatorManager.add('VOLUME_MA').id);
  await page.waitForFunction(id => chartView.indicatorManager.visuals.get(id)?.outputs.get('value'), volumeMaId);
  const settled = () => page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
  // Pixels between two prices inside the candles' range: about zero when the candles are flattened.
  const priceSpan = () => page.evaluate(() => Math.abs(chartView.priceSeries.priceToCoordinate(5000) - chartView.priceSeries.priceToCoordinate(6000)));
  await settled();
  const spanWithVolume = await priceSpan();
  await page.click('#volumeChartToggle');
  await settled();
  assert.deepEqual(await page.evaluate(() => chartView.indicatorManager.slots.includes('volume')), false);
  assert.equal(await page.evaluate(id => chartView.indicatorManager.visuals.has(id), volumeMaId), false, 'not drawn while volume is off');
  const sequence = await page.evaluate(() => { chartView.indicatorManager.refresh(0); return chartView.indicatorManager.requestSequence; });
  await page.waitForFunction(before => chartView.indicatorManager.requestSequence > before && !chartView.indicatorManager.loading, sequence);
  await settled();
  assert.equal(await page.evaluate(id => chartView.indicatorManager.visuals.has(id), volumeMaId), false, 'not drawn after a recalculation either');
  const spanWithoutVolume = await priceSpan();
  assert.ok(spanWithoutVolume >= spanWithVolume * 0.9, `the candles keep their scale (${spanWithVolume}px, then ${spanWithoutVolume}px)`);
  const volumeMaRow = page.locator(`.ind-legend[data-slot="price"] .ind-legend-row[data-indicator="${volumeMaId}"]`);
  assert.equal((await volumeMaRow.locator('.ind-legend-note').innerText()).trim(), text['ind.status.volumeOff']);
  await shot('volume-off');
  const requestsBefore = await page.evaluate(() => chartView.indicatorManager.requestSequence);
  await page.click('#volumeChartToggle');
  assert.equal(await page.evaluate(id => chartView.indicatorManager.visuals.get(id)?.outputs.get('value')?.getPane().paneIndex(), volumeMaId), 1);
  assert.equal(await page.evaluate(() => chartView.indicatorManager.requestSequence), requestsBefore);
  assert.equal(await page.locator('.ind-legend-note').count(), 0);
  await page.evaluate(id => chartView.indicatorManager.remove(id), volumeMaId);

  // The preset handler is asynchronous (it may load older history first).
  await page.click('[data-chart-range="1Y"]');
  await page.waitForFunction(() => {
    const from = chartView.chart.timeScale().getVisibleRange()?.from;
    return from >= '2025-10-01' && from <= '2025-10-20';
  });

  // A trend line, saved to the account, and an alert on it.
  await page.click('#drawingToolbarHost [data-section="lines"]');
  const box = await page.locator('#priceChartContainer').boundingBox();
  await page.mouse.click(box.x + box.width * 0.3, box.y + box.height * 0.3);
  await page.mouse.click(box.x + box.width * 0.6, box.y + box.height * 0.2);
  await page.waitForFunction(() => chartView.drawingManager.drawings.length === 1);
  await page.waitForFunction(() => chartView.drawingManager.selection.size === 1);
  await page.locator(`.draw-selection-toolbar button[aria-label="${text['draw.action.alert']}"]`).click();
  const alertDialog = page.locator('dialog.chart-alert-dialog');
  await alertDialog.waitFor();
  await alertDialog.locator('button[type="submit"]').click();
  await alertDialog.waitFor({ state: 'detached' });
  await page.waitForTimeout(1500);
  assert.ok(mutations.some(item => item.method === 'PUT' && item.pathname.startsWith('/api/chart-state/drawings/')), 'drawing saved');
  const createdAlert = mutations.find(item => item.method === 'POST' && item.pathname === '/api/chart-alerts');
  assert.ok(createdAlert, 'alert created');
  assert.equal(JSON.parse(createdAlert.body).definition.geometry, 'LINE');

  // Image download from the camera menu, data window, full screen.
  await page.click('#chartImageButton');
  assert.ok(await page.locator('#chartImageDownload').isVisible(), 'the image menu opens');
  const [download] = await Promise.all([page.waitForEvent('download'), page.click('#chartImageDownload')]);
  assert.match(download.suggestedFilename(), /^\^GSPC-1d-\d{4}-\d{2}-\d{2}\.png$/);
  assert.equal(await page.locator('#chartImageMenu').getAttribute('open'), null, 'the menu closes after choosing');
  await page.click('#dataWindowToggle');
  assert.ok(await page.locator('.ind-data-window').isVisible());
  const dataWindowGap = await page.evaluate(() => {
    const axisLeft = chartView.chart.chartElement().getBoundingClientRect().right - chartView.chart.priceScale('right').width();
    return axisLeft - document.querySelector('.ind-data-window').getBoundingClientRect().right;
  });
  assert.ok(dataWindowGap >= 0, `the data window leaves the price scale visible (${dataWindowGap}px)`);
  await page.click('#chartFullscreenButton');
  await page.waitForTimeout(500);
  const fullscreen = await page.evaluate(() => document.fullscreenElement?.id || null);
  const status = await page.locator('#chartStatus').innerText();
  assert.ok(fullscreen === 'priceChartPanel' || status === text['sw.fullscreenUnavailable'], `full screen: ${fullscreen} / ${status}`);
  if (fullscreen) {
    const stageHeight = await page.evaluate(() => document.getElementById('priceChartStage').clientHeight);
    assert.ok(stageHeight > 700, `the stage fills the screen (${stageHeight}px)`);
    // Menus and tool groups open inside the full-screen element, the only part of the page shown.
    await page.locator('.ind-legend-row[data-indicator^="rsi"]').hover();
    await page.locator(`.ind-legend-row[data-indicator^="rsi"] button[aria-label="${text['ind.action.more']}"]`).click();
    assert.ok(await page.evaluate(() => document.fullscreenElement.contains(document.querySelector('.ind-menu'))), 'legend menu in full screen');
    // Escape would also leave full screen; the next click closes the menu.
    await page.locator('#drawingToolbarHost .draw-rail-more').first().click();
    assert.ok(await page.evaluate(() => document.fullscreenElement.contains(document.querySelector('.draw-flyout'))), 'tool group in full screen');
    await page.locator('.draw-flyout .draw-flyout-back').click();
    await shot('fullscreen');
    await page.evaluate(() => document.exitFullscreen());
  }

  // Compare with another symbol.
  await page.click('#compareSymbolButton');
  await page.fill('#compareSymbolInput', 'SPY');
  await page.locator('.compare-symbol-option').first().click();
  await page.waitForFunction(() => chartView.indicatorManager.indicators.some(config => config.type === 'COMPARE'));

  // Light theme: band fills stay translucent.
  await page.evaluate(() => {
    document.documentElement.dataset.theme = 'light';
    window.dispatchEvent(new CustomEvent('stockwatch:themechange', { detail: { theme: 'light' } }));
    chartView.indicatorManager.add('BOLLINGER');
  });
  await page.waitForFunction(() => [...chartView.indicatorManager.visuals.values()].some(visual => visual.series.some(series => series.options().fillColor)));
  const fillAlpha = await page.evaluate(() => {
    const fill = [...chartView.indicatorManager.visuals.values()].flatMap(visual => visual.series).map(series => series.options().fillColor).find(Boolean);
    return Number(fill.match(/,\s*([\d.]+)\)$/)[1]);
  });
  assert.ok(fillAlpha < 0.3, `fill alpha ${fillAlpha}`);
  await shot('light');

  // Performance budget from the plan: 30 indicators and 200 drawings pan without long frames.
  // The pointer stays wherever the last click left it; park it off the chart so the result does not depend on
  // where the layout happens to put the full-screen button (a pointer on the chart also drives the crosshair).
  await page.mouse.move(0, 0);
  const timing = await page.evaluate(async () => {
    const types = ['EMA', 'SMA', 'MACD', 'ATR', 'CCI', 'WMA', 'HMA', 'OBV', 'MFI', 'ADX_DMI', 'STOCHASTIC', 'VWAP', 'DONCHIAN', 'KELTNER',
      'AROON', 'TRIX', 'CMO', 'ROC', 'MOMENTUM', 'WILLIAMS_R', 'DEMA', 'TEMA', 'ALMA', 'KAMA', 'VWMA', 'SMMA', 'LSMA', 'ZLEMA'];
    const stageBefore = document.getElementById('priceChartStage').clientHeight;
    for (const type of types) if (chartView.indicatorManager.indicators.length < 30) chartView.indicatorManager.add(type);
    const bars = chartView.drawingManager.bars;
    chartView.drawingManager.change(() => {
      for (let index = 0; index < 199; index++) {
        const start = bars[(index * 4) % (bars.length - 20)];
        const end = bars[(index * 4) % (bars.length - 20) + 15];
        chartView.drawingManager.drawings.push({ id: `perf-${index}`, type: 'trendLine', points: [{ time: start.time, price: start.close },
          { time: end.time, price: end.close }], style: {} });
      }
    });
    // Measure once the indicators are drawn and the drawings are saved, as a user would pan.
    for (let wait = 0; wait < 300 && (Object.keys(chartView.drawingManager.store.pending || {}).length || chartView.indicatorManager.loading); wait++) {
      await new Promise(resolve => setTimeout(resolve, 100));
    }
    await new Promise(resolve => setTimeout(resolve, 500));
    const scale = chartView.chart.timeScale();
    const channel = new MessageChannel();
    // Main-thread work per pan step: the range change, every animation frame callback of the frame that follows (the
    // chart paints in one) and the browser's style, layout and paint after them, done before a message posted then
    // arrives. The frame interval also includes GPU work, so it is reported but not judged.
    const nativeFrame = window.requestAnimationFrame;
    let callbacks = 0;
    window.requestAnimationFrame = callback => nativeFrame.call(window, time => {
      const begin = performance.now();
      try { callback(time); } finally { callbacks += performance.now() - begin; }
    });
    const pan = async () => {
      const work = [];
      const frames = [];
      let last = performance.now();
      // Back and forth within the loaded candles: rendering cost, not loading older history.
      for (let step = 0; step < 90; step++) {
        const range = scale.getVisibleLogicalRange();
        const shift = step % 30 < 15 ? -4 : 4;
        callbacks = 0;
        const start = performance.now();
        scale.setVisibleLogicalRange({ from: range.from + shift, to: range.to + shift });
        const handler = performance.now() - start;
        let callbacksEnd = 0;
        const frameEnd = await new Promise(resolve => nativeFrame.call(window, () => {
          callbacksEnd = performance.now();
          channel.port1.onmessage = () => resolve(performance.now());
          channel.port2.postMessage(null);
        }));
        work.push(handler + callbacks + frameEnd - callbacksEnd);
        frames.push(frameEnd - last);
        last = frameEnd;
      }
      work.sort((a, b) => a - b);
      frames.sort((a, b) => a - b);
      return { median: work[45], p95: work[85], frame: frames[45] };
    };
    // Other programs on the machine only ever add time, so the best of three rounds is judged.
    const rounds = [];
    try {
      for (let round = 0; round < 3; round++) rounds.push(await pan());
    } finally {
      window.requestAnimationFrame = nativeFrame;
    }
    const best = rounds.reduce((a, b) => (b.median < a.median ? b : a));
    const panes = chartView.chart.panes().map(pane => pane.getHeight());
    return { indicators: chartView.indicatorManager.indicators.length, drawings: chartView.drawingManager.drawings.length,
      panes: chartView.indicatorManager.slots.length, ...best, medians: rounds.map(round => round.median), stageBefore,
      stageAfter: document.getElementById('priceChartStage').clientHeight, windowHeight: window.innerHeight,
      priceShare: panes[0] / panes.reduce((sum, height) => sum + height, 0) };
  });
  console.log(`[${language}] pan with ${timing.indicators} indicators, ${timing.drawings} drawings, ${timing.panes} panes:`
    + ` main-thread work median ${timing.median.toFixed(1)} ms, 95th percentile ${timing.p95.toFixed(1)} ms per step`
    + ` (rounds ${timing.medians.map(value => value.toFixed(1)).join(', ')} ms;`
    + ` median frame interval ${timing.frame.toFixed(1)} ms in headless Edge)`);
  assert.equal(timing.indicators, 30);
  // Panes share the chart's height, so 30 indicators leave it as tall as before and inside the window.
  assert.equal(timing.stageAfter, timing.stageBefore, 'the chart keeps its height');
  assert.ok(timing.stageAfter <= timing.windowHeight, `the chart fits the window (${timing.stageAfter}px)`);
  assert.ok(timing.priceShare >= 0.39, `the price pane keeps 40% (${timing.priceShare})`);
  // No dropped frames at 60 Hz: a pan step's main-thread work fits in one 16.7 ms frame.
  assert.ok(timing.median < 16.7, `median main-thread work ${timing.median} ms`);
  // The whole chart in view: it fits the window, as the assertions above require.
  await page.evaluate(() => window.scrollTo({ top: document.getElementById('priceChartStage').getBoundingClientRect().top + window.scrollY - 12,
    behavior: 'instant' }));
  await page.waitForTimeout(300);
  await shot('budget');

  // Phone width: no sideways scrolling.
  await page.setViewportSize({ width: 390, height: 844 });
  await page.waitForTimeout(600);
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1), 'no horizontal scroll at 390px');
  await shot('phone');

  assert.deepEqual(errors, [], 'page errors');
  await page.close();
  return timing;
}

(async () => {
  const catalog = JSON.parse(fixture('chart-indicator-catalog.json'));
  const browser = await chromium.launch({ channel: process.env.PW_BROWSER || (process.platform === 'win32' ? 'msedge' : 'chromium'), headless: true });
  try {
    for (const language of ['en', 'pl']) {
      await run(browser, { language, catalog });
      console.log(`[${language}] stock chart checks passed`);
    }
  } finally {
    await browser.close();
  }
})().catch(error => {
  console.error(error);
  process.exitCode = 1;
});
