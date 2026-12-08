// The candle replay markup of stock.html (the replay button, the replay bar and the Keep dialog) with the Thymeleaf
// attributes taken off, so the replay tests drive the page's real controls.
const fs = require('node:fs');

function between(html, start, end, includeEnd) {
  const from = html.indexOf(start);
  if (from < 0) throw new Error(`stock.html no longer has ${start}`);
  const to = html.indexOf(end, from + start.length);
  if (to < 0) throw new Error(`stock.html no longer has ${end} after ${start}`);
  return html.slice(from, includeEnd ? to + end.length : to);
}

function replayMarkup(path = 'src/main/resources/templates/stock.html') {
  const html = fs.readFileSync(path, 'utf8');
  const button = between(html, '<button th:if="${chartFeatures?.replay()}" id="candleReplayButton"', '</button>', true);
  const bar = between(html, '<div th:if="${chartFeatures?.replay()}" id="candleReplayBar"', '<div class="chart-range-presets"', false);
  const dialog = between(html, '<dialog th:if="${chartFeatures?.replay()}" id="candleReplayKeepDialog"', '</dialog>', true);
  const plain = markup => markup.replace(/\s+th:[a-z-]+="[^"]*"/g, '');
  return {button: plain(button), bar: plain(bar), dialog: plain(dialog)};
}

module.exports = {replayMarkup};
