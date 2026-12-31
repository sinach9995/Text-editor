import test from 'node:test';
import assert from 'node:assert/strict';

import {
  isMarkdownName,
  isSafeHttpUrl,
  detectDirection,
  markdownToPlainText,
  renderMarkdownPreview,
  renderSourceHighlight,
  splitMarkdownSegments,
  serializeTableMarkdown,
  findAnchorIndex,
} from '../web/js/markdown.js';
import { EditorHistory, MAX_HISTORY_STEPS } from '../web/js/history.js';
import {
  TabStore,
  MAX_TABS,
  MAX_RECENT,
  findMatches,
} from '../web/js/state.js';

function createMockDom() {
  class MockNode {
    constructor(tagName) {
      this.tagName = tagName;
      this.children = [];
      this.attributes = {};
      this.dataset = {};
      this.style = {};
      this.className = '';
      this.listeners = {};
      this.checked = false;
      this.disabled = false;
      this._text = null;
    }
    setAttribute(k, v) {
      this.attributes[k] = String(v);
    }
    addEventListener(ev, fn) {
      this.listeners[ev] = fn;
    }
    appendChild(child) {
      this.children.push(child);
      return child;
    }
    append(...nodes) {
      for (const n of nodes) this.appendChild(n);
    }
    replaceChildren(...nodes) {
      this.children = [...nodes];
    }
    set textContent(v) {
      this._text = String(v);
      this.children = [];
    }
    get textContent() {
      if (this.tagName === '#text') return this._text || '';
      if (this._text !== null && this.children.length === 0) return this._text;
      return this.children.map((c) => c.textContent).join('');
    }
    findAll(pred, out = []) {
      if (pred(this)) out.push(this);
      for (const c of this.children) c.findAll?.(pred, out);
      return out;
    }
  }

  return {
    createElement(tag) {
      return new MockNode(tag.toLowerCase());
    },
    createTextNode(text) {
      const n = new MockNode('#text');
      n._text = String(text);
      return n;
    },
  };
}

test('isMarkdownName detects .md and .markdown case-insensitively', () => {
  assert.equal(isMarkdownName('notes.md'), true);
  assert.equal(isMarkdownName('SCRIPT.MARKDOWN'), true);
  assert.equal(isMarkdownName('readme.txt'), false);
});

test('isSafeHttpUrl allows only http/https and blocks javascript/file', () => {
  assert.equal(isSafeHttpUrl('https://github.com/sinach9995/Text-editor'), true);
  assert.equal(isSafeHttpUrl('http://127.0.0.1:4173'), true);
  assert.equal(isSafeHttpUrl('javascript:alert(1)'), false);
  assert.equal(isSafeHttpUrl('file:///C:/Windows/win.ini'), false);
  assert.equal(isSafeHttpUrl('data:text/html,hi'), false);
});

test('detectDirection detects Persian RTL, English LTR, and neutral short text', () => {
  assert.equal(detectDirection('این یک متن آزمایشی فارسی برای بررسی تشخیص جهت راست به چپ است.'), true);
  assert.equal(detectDirection('This is an English paragraph used to test left to right direction.'), false);
  assert.equal(detectDirection('short text'), null);
});

test('markdownToPlainText converts lists, task lists, code, and GFM tables cleanly', () => {
  const md = [
    '# Title',
    '',
    '- [x] Done task',
    '- [ ] Pending task',
    '  - Nested item',
    '',
    '| زمان | پرده | هدف |',
    '| :--- | :---: | ---: |',
    '| 0:00 | یک | قلاب مدرک |',
    '',
    '```js',
    'console.log("ok");',
    '```',
  ].join('\n');

  const plain = markdownToPlainText(md);
  assert.ok(plain.includes('Title'));
  assert.ok(plain.includes('[x] Done task'));
  assert.ok(plain.includes('[ ] Pending task'));
  assert.ok(plain.includes('  - Nested item'));
  assert.ok(plain.includes('زمان | پرده | هدف'));
  assert.ok(plain.includes('0:00 | یک | قلاب مدرک'));
  assert.ok(plain.includes('console.log("ok");'));
});

test('renderMarkdownPreview builds GFM tables with alignment, neutralizes raw HTML & unsafe links', () => {
  const doc = createMockDom();
  const root = doc.createElement('article');
  const clicked = [];

  const md = [
    '| زمان | پرده |',
    '| :--- | ---: |',
    '| 00:35 | **شروع** |',
    '',
    '[Safe](https://example.com) and [Bad](javascript:alert(1))',
    '',
    '<script>alert("xss")</script>',
  ].join('\n');

  renderMarkdownPreview(md, root, {
    doc,
    onLinkClick: (url) => clicked.push(url),
  });

  const tables = root.findAll((n) => n.tagName === 'table');
  assert.equal(tables.length, 1);
  const headers = tables[0].findAll((n) => n.tagName === 'th');
  assert.equal(headers.length, 2);
  assert.equal(headers[0].textContent, 'زمان');
  assert.equal(headers[0].style.textAlign, 'left');
  assert.equal(headers[1].style.textAlign, 'right');

  const anchors = root.findAll((n) => n.tagName === 'a');
  assert.equal(anchors.length, 1);
  assert.equal(anchors[0].attributes.href, 'https://example.com');
  let prevented = false;
  anchors[0].listeners.click({ preventDefault() { prevented = true; } });
  assert.equal(prevented, true);
  assert.deepEqual(clicked, ['https://example.com']);

  const scripts = root.findAll((n) => n.tagName === 'script');
  assert.equal(scripts.length, 0);
  assert.ok(root.textContent.includes('<script>alert("xss")</script>'));
});

test('renderSourceHighlight preserves exact source text verbatim and marks active Find match', () => {
  const doc = createMockDom();
  const pre = doc.createElement('pre');
  const src = '# Heading\n\nSome **bold** and `code` with [link](https://example.com)\n- item\n';
  const idx = src.indexOf('bold');

  renderSourceHighlight(src, pre, {
    doc,
    markdown: true,
    activeMatch: { start: idx, end: idx + 4 },
    trailingSentinel: false,
  });

  assert.equal(pre.textContent, src);
  const active = pre.findAll((n) => n.dataset?.activeMatch === '1');
  assert.equal(active.length, 1);
  assert.equal(active[0].textContent, 'bold');
});

test('EditorHistory coalesces rapid typing, breaks on paste, and respects cap', () => {
  const h = new EditorHistory('a');
  h.record('ab', 100, true);
  h.record('abc', 300, true);
  assert.equal(h.undo(), 'a');
  assert.equal(h.redo(), 'abc');

  h.breakCoalescing();
  h.record('abcd', 350, true);
  assert.equal(h.undo(), 'abc');

  const big = new EditorHistory('');
  for (let i = 1; i <= MAX_HISTORY_STEPS + 20; i++) {
    big.breakCoalescing();
    big.record(`v${i}`, i * 2000, true);
  }
  assert.equal(big.undoStack.length, MAX_HISTORY_STEPS);
});

test('TabStore enforces caps, Windows path deduplication, preview defaults, and serialize/hydrate', () => {
  const store = new TabStore();
  const openMd = store.openFile({ path: 'D:\\Docs\\Script.MD', title: 'Script.MD', text: '| a | b |\n|---|---|\n| 1 | 2 |' });
  assert.equal(openMd.ok, true);
  assert.equal(openMd.tab.mdPreview, true);

  // Re-opening with different casing or slashes focuses existing tab instead of duplicating
  const reopen = store.openFile({ path: 'd:/docs/script.md', title: 'Script.MD', text: 'changed?' });
  assert.equal(reopen.switched, true);
  assert.equal(store.tabs.length, 1);

  const newMd = store.newDocument(true);
  assert.equal(newMd.ok, true);
  assert.equal(newMd.tab.mdPreview, false);
  // Repeating newDocument(true) while already on an untouched untitled.md reuses it
  assert.equal(store.newDocument(true).reused, true);
  store.updateText(newMd.tab.id, '# draft');

  for (let i = 2; i < MAX_TABS; i++) {
    const next = store.newDocument(false);
    assert.equal(next.ok, true);
    store.updateText(next.tab.id, `tab ${i}`);
  }
  assert.equal(store.newDocument(false).reason, 'tab_limit_reached');

  // Recent keeps up to MAX_RECENT and forgets cleanly
  for (let i = 0; i < MAX_RECENT + 5; i++) {
    store.recordRecent(`C:\\files\\f${i}.md`, `f${i}.md`);
  }
  assert.equal(store.recent.length, MAX_RECENT);
  store.forgetRecent(`C:\\files\\f${MAX_RECENT + 4}.md`);
  assert.equal(store.recent.length, MAX_RECENT - 1);

  const snap = store.serialize({ theme: 'light', lang: 'fa', fontSize: 20 });
  const restored = new TabStore();
  const prefs = restored.hydrate(snap);
  assert.equal(prefs.theme, 'light');
  assert.equal(restored.tabs.length, MAX_TABS);
  assert.equal(restored.tabs[0].mdPreview, true);
});

test('findMatches performs case-insensitive search without modifying text', () => {
  const hits = findMatches('Hermes Markdown markdown table', 'Markdown');
  assert.deepEqual(hits, [
    { start: 7, end: 15 },
    { start: 16, end: 24 },
  ]);
});

test('splitMarkdownSegments separates tables and preserves source verbatim including CRLF', () => {
  const md = [
    '# Header',
    '',
    'Intro text before table.',
    '',
    '| Time | Station | Note |',
    '| :--- | :---: | ---: |',
    '| 0:00 | **Tap** | pipe \\| here |',
    '| 0:07 | Vat | Done |',
    '',
    '## After Table',
    '',
    '| زمان | پرده |',
    '| --- | --- |',
    '| 1:00 | شروع |',
  ].join('\r\n');

  const segs = splitMarkdownSegments(md);
  assert.equal(segs.map((s) => s.raw).join(''), md);

  const tables = segs.filter((s) => s.type === 'table');
  assert.equal(tables.length, 2);
  assert.deepEqual(tables[0].headers, ['Time', 'Station', 'Note']);
  assert.deepEqual(tables[0].aligns, ['left', 'center', 'right']);
  assert.deepEqual(tables[0].rows[0], ['0:00', '**Tap**', 'pipe | here']);
  assert.equal(tables[0].rowOffsets.length, 3);
  assert.equal(tables[1].headers[0], 'زمان');

  // Round-trip serialization preserves headers, rows, alignment, and escaped pipes
  const rebuilt = serializeTableMarkdown(tables[0]);
  const reparsed = splitMarkdownSegments(rebuilt);
  assert.equal(reparsed.length, 1);
  assert.equal(reparsed[0].type, 'table');
  assert.deepEqual(reparsed[0].rows[0], ['0:00', '**Tap**', 'pipe | here']);
  assert.ok(rebuilt.includes('pipe \\| here'));
  assert.ok(rebuilt.includes(':--- | :---: | ---:'));
});

test('renderMarkdownPreview stamps monotonic source offsets on blocks and table rows', () => {
  const doc = createMockDom();
  const root = doc.createElement('article');
  const md = [
    '# Section 1',
    '',
    'Paragraph one.',
    '',
    '| Col A | Col B |',
    '| --- | --- |',
    '| R1A | R1B |',
    '| R2A | R2B |',
    '',
    '# Section 2',
  ].join('\n');

  renderMarkdownPreview(md, root, { doc });
  const stamped = root.findAll((n) => n.dataset?.sourceOffset !== undefined && n.tagName !== 'div');
  const offsets = stamped.map((n) => Number(n.dataset.sourceOffset));
  assert.ok(offsets.length >= 6);
  for (let i = 1; i < offsets.length; i++) {
    assert.ok(offsets[i] >= offsets[i - 1], `Expected monotonic offsets, got ${offsets}`);
  }
  const sec2Offset = md.indexOf('# Section 2');
  assert.equal(findAnchorIndex(offsets, sec2Offset), offsets.length - 1);
  const r2Offset = md.indexOf('| R2A |');
  const r2Idx = findAnchorIndex(offsets, r2Offset);
  assert.equal(offsets[r2Idx], r2Offset);
});

test('TabStore hydrate avoids ID collisions after lower-ID tabs were closed', () => {
  const restored = new TabStore();
  restored.hydrate({
    activeTabId: 'tab-2',
    home: false,
    tabs: [
      { id: 'tab-2', title: 'two.txt', text: '2', dirty: false },
      { id: 'tab-5', title: 'five.txt', text: '5', dirty: false },
    ],
  });
  const created = restored.newDocument(false);
  assert.equal(created.ok, true);
  assert.equal(created.tab.id, 'tab-6');
  assert.equal(new Set(restored.tabs.map((t) => t.id)).size, restored.tabs.length);
});

test('TabStore clears dirty on undo back to savedText and preserves unknown hydrated dirty state', () => {
  const store = new TabStore();
  const opened = store.openFile({ path: 'C:\\a.txt', title: 'a.txt', text: 'hello' });
  store.updateText(opened.tab.id, 'hello!', { now: 100, allowCoalescing: false });
  assert.equal(opened.tab.dirty, true);
  store.undo(opened.tab.id);
  assert.equal(opened.tab.text, 'hello');
  assert.equal(opened.tab.dirty, false);

  const blank = store.newDocument(false);
  store.updateText(blank.tab.id, 'x', { now: 200, allowCoalescing: false });
  assert.equal(blank.tab.dirty, true);
  store.undo(blank.tab.id);
  assert.equal(blank.tab.dirty, false);

  const hydrated = new TabStore();
  hydrated.hydrate({
    activeTabId: 'tab-1',
    tabs: [{ id: 'tab-1', path: 'C:\\b.txt', title: 'b.txt', text: 'unsaved', dirty: true }],
  });
  hydrated.updateText('tab-1', 'unsaved!', { now: 300, allowCoalescing: false });
  hydrated.undo('tab-1');
  assert.equal(hydrated.activeTab.dirty, true);
});

test('findMatches preserves exact UTF-16 offsets after dotted capital I', () => {
  const text = 'İstanbul Notes — Markdown & markdown';
  const hits = findMatches(text, 'markdown');
  assert.equal(hits.length, 2);
  assert.equal(text.slice(hits[0].start, hits[0].end), 'Markdown');
  assert.equal(text.slice(hits[1].start, hits[1].end), 'markdown');
});

