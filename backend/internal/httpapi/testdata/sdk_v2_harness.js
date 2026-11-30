'use strict';
// Runs the served v2 app.js: inputs, an add-row click and one bound save button. window.confirm,
// alert and prompt are unavailable; calling any of them throws and fails the run. Native approval
// is not simulated here, so the test only observes what the page proposes.
const fs = require('fs');
const vm = require('vm');

const source = fs.readFileSync(process.argv[2], 'utf8');
const checks = [];
function check(name, condition) {
  if (!condition) throw new Error('check failed: ' + name);
  checks.push(name);
}

const elements = {};
function element(id) {
  if (!elements[id]) {
    elements[id] = {
      id: id,
      value: '',
      textContent: '',
      dataset: {},
      handlers: {},
      addEventListener: function (type, fn) {
        (this.handlers[type] = this.handlers[type] || []).push(fn);
      },
    };
  }
  return elements[id];
}
let dialogs = 0;
function unavailableDialog() {
  dialogs++;
  throw new Error('web dialog is not available');
}
const listeners = [];
const sandbox = {
  console: console,
  JSON: JSON,
  confirm: unavailableDialog,
  alert: unavailableDialog,
  prompt: unavailableDialog,
  document: {
    getElementById: element,
    querySelector: function (selector) { return element(selector.replace('#', '')); },
    body: { textContent: '' },
    addEventListener: function () {},
  },
};
sandbox.window = sandbox;
sandbox.addEventListener = function (type, fn) {
  if (type === 'message') listeners.push(fn);
};
vm.createContext(sandbox);
vm.runInContext(source, sandbox);
check('message listener installed at load', listeners.length === 1);
check('helper exposes bindSave', typeof sandbox.Abu.bindSave === 'function');

const sent = [];
const port = {
  onmessage: null,
  start: function () {},
  postMessage: function (data) { sent.push(data); },
  close: function () {},
};
listeners[0]({ data: 'abu-generated-v1', ports: [port] });
check('one read after handshake', sent.length === 1 && sent[0] === '["read"]');
function hostMessage(state) { port.onmessage({ data: JSON.stringify(state) }); }
function click(id) {
  const handlers = elements[id].handlers.click || [];
  check(id + ' has a click listener', handlers.length >= 1);
  handlers[0]({ type: 'click', preventDefault: function () {} });
}

hostMessage({ revision: 0, document: { rows: [] }, mode: 'online', theme: 'light' });
element('title').value = 'Reading A';
element('pages').value = '10';
click('add');
check('added row rendered', elements.list.textContent === 'Reading A:10');
check('total rendered', elements.total.textContent === '10');
click('save');
check('one propose with the host revision and built document',
  sent.length === 2 && sent[1] === '["propose",0,{"rows":[{"title":"Reading A","pages":10}]}]');

// Binding the same button again must not add a second save listener.
check('rebinding reports success', sandbox.Abu.bindSave(elements.save, function () { return { rows: [] }; }) === true);
check('rebinding did not add a listener', elements.save.handlers.click.length === 1);
click('save');
check('one propose per click after rebinding', sent.length === 3);

hostMessage({ revision: 0, document: { rows: [] }, mode: 'preview', theme: 'light' });
click('add');
click('save');
check('preview saved nothing', sent.length === 3);

hostMessage({ revision: 0, document: { rows: [] }, mode: 'offline', theme: 'light' });
click('save');
check('offline saved nothing', sent.length === 3);

hostMessage({ revision: 0, document: { rows: [] }, mode: 'online', theme: 'light', error: 'proposal_unavailable' });
click('save');
check('error state saved nothing', sent.length === 3);

hostMessage({ revision: 0, document: { rows: [] }, mode: 'online', theme: 'light' });
element('title').value = '';
element('pages').value = '';
click('add');
check('invalid input shows an in-page message', elements.message.textContent === '请输入书名和页数');
click('save');
check('empty builder sent nothing', sent.length === 3);
check('no web dialog was called', dialogs === 0);

console.log(JSON.stringify({ ok: true, checks: checks.length }));
