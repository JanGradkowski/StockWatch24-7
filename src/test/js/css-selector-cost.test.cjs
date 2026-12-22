// Selector shapes that look harmless but make Chrome's style recalculation expensive on every page that loads the sheet.
// Chrome files each rule under a class, id, attribute or tag of its last compound and only tries it on elements that
// carry one; a rule whose last compound has none of these (an :is(...) list, ::selection under a theme ancestor) is
// tried on every element at every recalculation. Inside :has(), a :not() or an argument compound without a class, id,
// attribute or tag makes every insertion anywhere count as a possible :has() change.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const CSS_DIR = 'src/main/resources/static/css';
const sheets = fs.readdirSync(CSS_DIR, { recursive: true }).filter(file => file.endsWith('.css'))
  .map(file => ({ file, text: fs.readFileSync(path.join(CSS_DIR, file), 'utf8') }));

// Blanks comments and quoted strings (keeping their length, so offsets and line numbers stay right).
function blank(text) {
  return text.replace(/\/\*[\s\S]*?\*\/|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'/g, match => match.replace(/[^\n]/g, ' '));
}

// Every style rule's selectors, with their line numbers; @keyframes bodies are skipped.
function selectors({ file, text }) {
  const source = blank(text);
  const out = [];
  let start = 0;
  let skipDepth = -1;
  let depth = 0;
  for (let i = 0; i < source.length; i++) {
    const c = source[i];
    if (c === '{') {
      const prelude = source.slice(start, i).trim();
      if (skipDepth < 0 && /^@(-webkit-)?keyframes\b/.test(prelude)) skipDepth = depth;
      else if (skipDepth < 0 && prelude && !prelude.startsWith('@')) {
        const line = source.slice(0, i).split('\n').length - prelude.split('\n').length + 1;
        for (const selector of splitTopLevel(prelude, ',')) out.push({ file, line, selector: selector.trim().replace(/\s+/g, ' ') });
      }
      depth++;
      start = i + 1;
    } else if (c === '}') {
      depth--;
      if (depth === skipDepth) skipDepth = -1;
      start = i + 1;
    } else if (c === ';') start = i + 1;
  }
  return out;
}

function splitTopLevel(text, separator) {
  const parts = [];
  let depth = 0;
  let from = 0;
  for (let i = 0; i < text.length; i++) {
    const c = text[i];
    if (c === '(' || c === '[') depth++;
    else if (c === ')' || c === ']') depth--;
    else if (c === separator && depth === 0) { parts.push(text.slice(from, i)); from = i + 1; }
  }
  parts.push(text.slice(from));
  return parts;
}

// The last compound of a selector (after its last top-level combinator).
function lastCompound(selector) {
  let depth = 0;
  let cut = 0;
  for (let i = 0; i < selector.length; i++) {
    const c = selector[i];
    if (c === '(' || c === '[') depth++;
    else if (c === ')' || c === ']') depth--;
    else if (depth === 0 && /[\s>+~]/.test(c)) cut = i + 1;
  }
  return selector.slice(cut);
}

const withoutArguments = compound => {
  let out = '';
  let depth = 0;
  for (const c of compound) {
    if (c === '(') depth++;
    if (depth === 0) out += c;
    if (c === ')') depth--;
  }
  return out;
};
// A class, id, attribute or tag outside any pseudo-class argument.
const hasFeature = compound => /[.#[]/.test(withoutArguments(compound)) || /^[a-zA-Z]/.test(compound);

// The arguments of every `:name(...)` in a selector.
function pseudoArguments(selector, name) {
  const out = [];
  const pattern = new RegExp(`:${name}\\(`, 'g');
  let match;
  while ((match = pattern.exec(selector))) {
    let depth = 1;
    let i = match.index + match[0].length;
    for (; i < selector.length && depth; i++) {
      if (selector[i] === '(') depth++;
      else if (selector[i] === ')') depth--;
    }
    out.push(selector.slice(match.index + match[0].length, i - 1));
  }
  return out;
}

const all = sheets.flatMap(selectors);
const describe = list => list.map(item => `${item.file}:${item.line}  ${item.selector}`).join('\n');

test('the stylesheets are read: thousands of selectors across every sheet', () => {
  assert.ok(sheets.length >= 10);
  assert.ok(all.length > 5000, `only ${all.length} selectors found`);
});

test('no rule ends in an :is() or :where() list that Chrome would try on every element', () => {
  const offenders = all.filter(({ selector }) => {
    const compound = lastCompound(selector);
    if (hasFeature(compound)) return false;
    return ['is', 'where'].some(name => pseudoArguments(compound, name).some(args => splitTopLevel(args, ',').length > 1));
  });
  assert.equal(offenders.length, 0, `Write these as plain selector lists (X .a, X .b), keeping specificity:\n${describe(offenders)}`);
});

test('::selection rules have no ancestor part, so they are not matched up every element\'s ancestors', () => {
  const offenders = all.filter(({ selector }) => /::selection/.test(selector) && lastCompound(selector) !== selector);
  assert.equal(offenders.length, 0, `Vary ::selection through custom properties instead:\n${describe(offenders)}`);
});

test(':has() arguments hold no :not() and no compound without a class, id, attribute or tag', () => {
  const offenders = all.filter(({ selector }) => pseudoArguments(selector, 'has').some(args => {
    if (/:not\(/.test(args)) return true;
    return splitTopLevel(args, ',').some(argument => {
      const compounds = splitTopLevel(argument.trim().replace(/^[>+~]\s*/, ''), ' ')
        .flatMap(part => part.split(/[>+~]/)).map(part => part.trim()).filter(Boolean);
      return compounds.some(compound => !hasFeature(compound) && !/^:(is|where)\(/.test(compound));
    });
  }));
  assert.equal(offenders.length, 0, `Every insertion would recheck these :has() rules:\n${describe(offenders)}`);
});

test('a :has() compound is never followed by a last compound without a class, id, attribute or tag', () => {
  const offenders = all.filter(({ selector }) => {
    const compound = lastCompound(selector);
    const before = selector.slice(0, selector.length - compound.length);
    return /:has\(/.test(before) && !hasFeature(compound.replace(/::?[a-z-]+$/, '')) && !/^::/.test(compound);
  });
  assert.equal(offenders.length, 0, `A :has() change would restyle the whole subtree:\n${describe(offenders)}`);
});
