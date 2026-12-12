// Chart images: composes a chart canvas with a title line, legend text and the market-data credit, then saves it as
// a PNG or copies it to the clipboard. Nothing is uploaded; the image stays in the browser.
(function (root) {
  'use strict';

  // Very large images fail on phones (iOS caps a canvas at about 16 million pixels) and are slow to encode.
  const LIMITS = Object.freeze({maxSide: 4096, maxPixels: 16000000});
  const HEADER = 30;
  const FOOTER = 22;
  const CREDIT_FONT = '500 10.5px "Geist", sans-serif';
  const CREDIT_LINE = 14;
  const SEPARATOR = ' · ';

  // The factor (at most 1) that brings an image inside both limits.
  function fitScale(width, height, limits = LIMITS) {
    if (!(width > 0) || !(height > 0)) return 1;
    const side = limits.maxSide / Math.max(width, height);
    const area = Math.sqrt(limits.maxPixels / (width * height));
    return Math.min(1, side, area);
  }

  // "AAPL-1d-2026-11-30.png" or "^GSPC-1d-…"; characters a file name can't hold, and spaces, become "_".
  function fileName(symbol, interval, date = new Date()) {
    const safe = value => String(value || '').replace(/[<>:"/\\|?*\s\u0000-\u001f]/g, '_') || 'chart';
    return `${safe(symbol)}-${safe(interval)}-${date.toISOString().slice(0, 10)}.png`;
  }

  // Shortens a line with "…" so it fits the image width.
  function fitText(context, text, maxWidth) {
    const value = String(text || '');
    if (!(maxWidth > 0) || context.measureText(value).width <= maxWidth) return value;
    let low = 0;
    let high = value.length;
    while (low < high) {
      const middle = Math.ceil((low + high) / 2);
      if (context.measureText(value.slice(0, middle) + '…').width <= maxWidth) low = middle;
      else high = middle - 1;
    }
    return value.slice(0, low).trimEnd() + '…';
  }

  // Splits a " · "-separated line into as few lines as fit the width; a part that is too long alone is shortened.
  function wrapText(context, text, maxWidth) {
    const lines = [];
    String(text || '').split(SEPARATOR).forEach(part => {
      const last = lines.length ? lines[lines.length - 1] : null;
      if (last !== null && context.measureText(last + SEPARATOR + part).width <= maxWidth) {
        lines[lines.length - 1] = last + SEPARATOR + part;
      } else {
        lines.push(fitText(context, part, maxWidth));
      }
    });
    return lines;
  }

  /**
   * Draws the image. `chartCanvas` comes from Lightweight Charts' takeScreenshot(); `cssWidth` is the chart's width in
   * CSS pixels, which sets the device-pixel ratio for the text. Legends are page elements, so their text is written at
   * the place they sit over the chart: [{top, left, lines:[text]}] in CSS pixels.
   */
  function compose(options) {
    const {chartCanvas, cssWidth, title, legends = [], credit, background, color, mutedColor} = options;
    const doc = options.document || root.document;
    const ratio = chartCanvas.width / Math.max(1, cssWidth);
    const fullWidth = chartCanvas.width;
    const textWidth = fullWidth / ratio - 20;
    const canvas = doc.createElement('canvas');
    const context = canvas.getContext('2d');
    // The credit is a licensing statement, so it wraps onto more lines instead of being cut short on narrow images.
    context.font = CREDIT_FONT;
    const creditLines = credit ? wrapText(context, credit, textWidth) : [];
    const footer = creditLines.length ? FOOTER + (creditLines.length - 1) * CREDIT_LINE : 0;
    const fullHeight = chartCanvas.height + Math.round((HEADER + footer) * ratio);
    const scale = fitScale(fullWidth, fullHeight, options.limits || LIMITS);
    // Setting the size clears the context, including the font set for measuring.
    canvas.width = Math.max(1, Math.floor(fullWidth * scale));
    canvas.height = Math.max(1, Math.floor(fullHeight * scale));
    context.scale(scale, scale);
    context.fillStyle = background;
    context.fillRect(0, 0, fullWidth, fullHeight);
    context.drawImage(chartCanvas, 0, Math.round(HEADER * ratio));
    context.scale(ratio, ratio);
    context.fillStyle = color;
    context.font = '600 13px "Geist", sans-serif';
    context.fillText(fitText(context, title, textWidth), 10, 20);
    context.font = '500 11px "Geist", sans-serif';
    legends.forEach(legend => {
      (legend.lines || []).forEach((line, index) => {
        context.fillText(line, (legend.left || 0) + 2, HEADER + (legend.top || 0) + 13 + index * 18);
      });
    });
    if (creditLines.length) {
      context.fillStyle = mutedColor || color;
      context.font = CREDIT_FONT;
      const firstBaseline = fullHeight / ratio - 7 - (creditLines.length - 1) * CREDIT_LINE;
      creditLines.forEach((line, index) => context.fillText(line, 10, firstBaseline + index * CREDIT_LINE));
    }
    // The screenshot canvas is no longer needed; releasing its pixels now helps phones with little memory.
    chartCanvas.width = 0;
    chartCanvas.height = 0;
    return canvas;
  }

  /**
   * One image of several charts (a layout): each tile is a chart image composed without a credit, placed side by side
   * ('row') or stacked ('column') in the order given, or at the given places ({x, y} in image pixels, as the charts
   * sit on screen), with one credit line under them. The same size limits apply to the whole image, and the tiles are
   * released once drawn.
   */
  function composeLayout(options) {
    const {tiles, direction = 'row', ratio = 1, credit, background, color, mutedColor} = options;
    const doc = options.document || root.document;
    const gap = Math.round(8 * ratio);
    const row = direction === 'row';
    let offset = 0;
    const places = Array.isArray(options.places) && options.places.length === tiles.length ? options.places : tiles.map(tile => {
      const place = row ? {x: offset, y: 0} : {x: 0, y: offset};
      offset += (row ? tile.width : tile.height) + gap;
      return place;
    });
    const contentWidth = Math.max(0, ...tiles.map((tile, index) => places[index].x + tile.width));
    const contentHeight = Math.max(0, ...tiles.map((tile, index) => places[index].y + tile.height));
    const canvas = doc.createElement('canvas');
    const context = canvas.getContext('2d');
    context.font = CREDIT_FONT;
    const creditLines = credit ? wrapText(context, credit, contentWidth / ratio - 20) : [];
    const footer = creditLines.length ? FOOTER + (creditLines.length - 1) * CREDIT_LINE : 0;
    const fullWidth = Math.max(1, contentWidth);
    const fullHeight = contentHeight + Math.round(footer * ratio);
    const scale = fitScale(fullWidth, fullHeight, options.limits || LIMITS);
    canvas.width = Math.max(1, Math.floor(fullWidth * scale));
    canvas.height = Math.max(1, Math.floor(fullHeight * scale));
    context.scale(scale, scale);
    context.fillStyle = background;
    context.fillRect(0, 0, fullWidth, fullHeight);
    tiles.forEach((tile, index) => {
      context.drawImage(tile, places[index].x, places[index].y);
      tile.width = 0;
      tile.height = 0;
    });
    if (creditLines.length) {
      context.scale(ratio, ratio);
      context.fillStyle = mutedColor || color;
      context.font = CREDIT_FONT;
      const firstBaseline = fullHeight / ratio - 7 - (creditLines.length - 1) * CREDIT_LINE;
      creditLines.forEach((line, index) => context.fillText(line, 10, firstBaseline + index * CREDIT_LINE));
    }
    return canvas;
  }

  function download(canvas, name) {
    return new Promise(resolve => canvas.toBlob(blob => {
      if (!blob) {
        resolve(false);
        return;
      }
      const url = URL.createObjectURL(blob);
      const link = (root.document).createElement('a');
      link.href = url;
      link.download = name;
      root.document.body.append(link);
      link.click();
      link.remove();
      setTimeout(() => URL.revokeObjectURL(url), 2000);
      resolve(true);
    }, 'image/png'));
  }

  function canCopy(env = root) {
    const Item = env.ClipboardItem;
    if (!env.navigator?.clipboard?.write || typeof Item !== 'function') return false;
    return typeof Item.supports === 'function' ? Item.supports('image/png') : true;
  }

  // Must be called straight from the click handler: Safari keeps the user gesture only when the ClipboardItem is
  // built synchronously, so the PNG is handed over as a promise instead of being encoded first.
  function copy(canvas, env = root) {
    const blob = new Promise((resolve, reject) => canvas.toBlob(
      value => value ? resolve(value) : reject(new Error('The image could not be encoded.')), 'image/png'));
    return env.navigator.clipboard.write([new env.ClipboardItem({'image/png': blob})]);
  }

  const api = Object.freeze({LIMITS, fitScale, fileName, fitText, wrapText, compose, composeLayout, download, canCopy, copy});
  if (typeof module !== 'undefined' && module.exports) module.exports = api;
  else root.StockWatchChartSnapshot = api;
})(typeof window === 'undefined' ? globalThis : window);
