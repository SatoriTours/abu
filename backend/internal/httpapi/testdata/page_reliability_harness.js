'use strict';
// Only the checked-in synthetic scripts supplied by TestGeneratedPageReliability run here.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const fixture = JSON.parse(fs.readFileSync(0, 'utf8'));

function boot(state) {
  const elements = new Map();
  for (const match of fixture.html.matchAll(/\bid="([^"]+)"/g)) {
    assert(!elements.has(match[1]));
    elements.set(match[1], { value: '', textContent: '', handlers: [],
      addEventListener(type, fn) {
        assert.equal(type, 'click');
        this.handlers.push(fn);
      }
    });
  }
  let handshake;
  const sandbox = {
    document: { readyState: 'complete', getElementById: id => elements.get(id) },
    addEventListener(type, fn) {
      assert.equal(type, 'message');
      assert.equal(handshake, undefined);
      handshake = fn;
    }
  };
  sandbox.window = sandbox;
  vm.runInNewContext(fixture.script, sandbox, { timeout: 500 });
  const messages = [];
  const port = { start() {}, postMessage: message => messages.push(JSON.parse(message)) };
  handshake({ data: 'abu-generated-v1', ports: [port] });
  assert.deepEqual(messages.shift(), ['read']);
  const host = next => port.onmessage({ data: JSON.stringify({ theme: 'dark', mode: 'online', ...next }) });
  host(state);
  return {
    messages, host, elements,
    click(id) {
      const { handlers } = elements.get(id);
      assert.equal(handlers.length, 1);
      handlers[0]();
    },
    display() { return elements.get('summary').textContent; }
  };
}

const { initial, conflict, confirmed, staged, stored, preview } = fixture;
const draft = boot({ mode: 'preview', revision: 0, document: {} });
draft.elements.get('entry').value = fixture.input;
draft.click('stage');
assert.equal(draft.display(), preview);
draft.click('abu-save');
assert.deepEqual(draft.messages, []);

const page = boot(initial);
page.click('stage');
assert.equal(page.elements.get('message').textContent, 'Invalid');
page.elements.get('entry').value = fixture.input;
page.click('stage');
assert.equal(page.display(), staged);
page.click('abu-save');
assert.equal(page.messages.length, 1);
const first = page.messages.pop();
assert.deepEqual(first, ['propose', initial.revision, fixture.firstDocument]);

// Native dismiss does not change the confirmed document or revision.
page.host(initial);
assert.equal(page.display(), staged);
page.click('abu-save');
assert.deepEqual(page.messages.pop(), first);
page.host({ ...initial, mode: 'pending', error: 'revision_conflict' });
page.click('abu-save');
assert.deepEqual(page.messages, []);
assert.equal(page.display(), staged);

// A working offline draft can look exactly like a successful write at a newer revision.
page.host({ ...confirmed, localDraft: true });
page.click('abu-save');
assert.deepEqual(page.messages, []);
page.host(conflict);
assert.equal(page.display(), staged);
page.click('abu-save');
const second = page.messages.pop();
assert.deepEqual(second, ['propose', conflict.revision, confirmed.document]);

page.host(confirmed);
page.click('abu-save');
assert.deepEqual(page.messages, []);
assert.equal(page.display(), stored);
const reopened = boot(confirmed);
assert.equal(reopened.display(), stored);
reopened.click('abu-save');
assert.deepEqual(reopened.messages, []);
console.log(JSON.stringify([first, second]));
