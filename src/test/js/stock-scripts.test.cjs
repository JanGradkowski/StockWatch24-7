// The stock page's script is split over several files that share the page's global scope: the files in stock-workspace/
// load first, while the state they use does not exist yet, so nothing in them may run at load.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const { files } = require('./stock-scripts.cjs');

const read = file => fs.readFileSync(`src/main/resources/static/js/${file}`, 'utf8');

test('the page loads every part, and the file with the state last', () => {
  assert.deepEqual([...files].sort(), ['stock-workspace.js', ...fs.readdirSync('src/main/resources/static/js/stock-workspace').map(file => `stock-workspace/${file}`)].sort());
  assert.equal(files.at(-1), 'stock-workspace.js');
});

test('the parts load on their own, without the page state', () => {
  const context = vm.createContext({});
  for (const file of files.slice(0, -1)) vm.runInContext(read(file), context, { filename: file });
  assert.equal(typeof context.toggleElliottOverlays, 'function');
});

test('no name is declared twice', () => {
  const names = files.flatMap(file => [...read(file).matchAll(/^  (?:async )?(?:function|const|let|var) ([A-Za-z_$][\w$]*)/gm)].map(match => match[1]));
  assert.ok(names.length > 300);
  assert.deepEqual(names.filter((name, index) => names.indexOf(name) !== index), []);
});
