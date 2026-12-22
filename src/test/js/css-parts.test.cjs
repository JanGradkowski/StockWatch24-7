// css/style holds one stylesheet in parts: the order in which a page loads them decides which rule wins.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const TEMPLATES = 'src/main/resources/templates';
const read = file => fs.readFileSync(path.join(TEMPLATES, file), 'utf8');

test('pages load every part of the shared stylesheet, in the order of the file names', () => {
  const listed = [...read('fragments/styles.html').matchAll(/@\{\/css\/style\/([^}]+)\}/g)].map(match => match[1]);
  assert.deepEqual(listed, fs.readdirSync('src/main/resources/static/css/style').sort());
});

test('every page takes the shared stylesheet from the fragment, between tokens.css and design.css', () => {
  const pages = fs.readdirSync(TEMPLATES, { recursive: true }).filter(file => file.endsWith('.html') && read(file).includes('/css/tokens.css'));
  assert.ok(pages.length > 30);
  for (const page of pages) {
    const source = read(page);
    const shared = source.indexOf('~{fragments/styles :: shared}');
    assert.ok(source.indexOf('/css/tokens.css') < shared, page);
    if (source.includes('/css/design.css')) assert.ok(shared < source.indexOf('/css/design.css'), page);
  }
});
