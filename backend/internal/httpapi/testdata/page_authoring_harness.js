'use strict';
// Runs the final served bytes of a // abu-page v1 application with fake DOM and host port. The
// platform wrapper must start exactly once at DOM ready, follow every state, and expose the one
// platform save button. window.confirm/alert/prompt are unavailable and fail the run if called.
const fs = require('fs');
const vm = require('vm');

const source = fs.readFileSync(process.argv[2], 'utf8');
const checks = [];
function check(name, condition) {
  if (!condition) throw new Error('check failed: ' + name);
  checks.push(name);
}

function boot(readyState) {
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
  const domReady = [];
  const listeners = [];
  const sandbox = {
    console: console,
    JSON: JSON,
    confirm: unavailableDialog,
    alert: unavailableDialog,
    prompt: unavailableDialog,
    document: {
      readyState: readyState,
      getElementById: element,
      querySelector: function (selector) { return element(selector.replace('#', '')); },
      addEventListener: function (type, fn) { if (type === 'DOMContentLoaded') domReady.push(fn); },
      body: { textContent: '' },
    },
  };
  sandbox.window = sandbox;
  sandbox.addEventListener = function (type, fn) {
    if (type === 'message') listeners.push(fn);
  };
  vm.createContext(sandbox);
  vm.runInContext(source, sandbox);
  check('one host listener installed at load', listeners.length === 1);
  const sent = [];
  const port = {
    onmessage: null,
    start: function () {},
    postMessage: function (data) { sent.push(data); },
    close: function () {},
  };
  listeners[0]({ data: 'abu-generated-v1', ports: [port] });
  check('one read after handshake', sent.length === 1 && sent[0] === '["read"]');
  return { sandbox: sandbox, elements: elements, element: element, sent: sent, port: port, domReady: domReady, dialogs: function () { return dialogs; } };
}
function host(page, state) { page.port.onmessage({ data: JSON.stringify(state) }); }
function click(page, id) {
  const handlers = (page.elements[id].handlers || {}).click || [];
  check(id + ' has a click listener', handlers.length === 1);
  handlers[0]({ type: 'click' });
}

// A page loaded in the document head: the host sends state before DOM ready, nothing renders
// before start, then init and the first render run exactly once.
const early = boot('loading');
host(early, { revision: 0, document: { rows: [] }, mode: 'online', theme: 'light' });
check('no render before DOM ready', (early.sandbox.__initCalls || 0) === 0);
check('one DOMContentLoaded listener', early.domReady.length === 1);
early.domReady[0]();
check('init ran once at DOM ready', early.sandbox.__initCalls === 1);
check('first state rendered at start', early.elements.mode.textContent === 'online/light');
host(early, { revision: 0, document: { rows: [] }, mode: 'online', theme: 'dark' });
check('repeated state re-rendered', early.elements.mode.textContent === 'online/dark');
check('state change did not re-run init', early.sandbox.__initCalls === 1);

early.element('title').value = 'Reading A';
early.element('pages').value = '10';
click(early, 'add');
check('ordinary action rendered a row', early.elements.list.textContent === 'Reading A:10');
check('total rendered', early.elements.total.textContent === '10');
click(early, 'abu-save');
check('platform save proposed once', early.sent.length === 2 && early.sent[1] === '["propose",0,{"rows":[{"title":"Reading A","pages":10}]}]');

host(early, { revision: 0, document: { rows: [{ title: 'Old', pages: 5 }] }, mode: 'online', theme: 'light' });
check('reopened data rendered', early.elements.list.textContent === 'Old:5');
check('reopen did not re-run init', early.sandbox.__initCalls === 1);
const afterReopen = early.sent.length;
click(early, 'abu-save');
check('reopened save proposed once', early.sent.length === afterReopen + 1);

host(early, { revision: 0, document: { rows: [] }, mode: 'preview', theme: 'light' });
early.element('title').value = 'Preview';
early.element('pages').value = '1';
click(early, 'add');
const afterPreviewAdd = early.sent.length;
click(early, 'abu-save');
check('preview saved nothing', early.sent.length === afterPreviewAdd);

host(early, { revision: 0, document: { rows: [] }, mode: 'offline', theme: 'light' });
click(early, 'abu-save');
check('offline saved nothing', early.sent.length === afterPreviewAdd);

host(early, { revision: 0, document: { rows: [] }, mode: 'online', theme: 'light', error: 'proposal_unavailable' });
click(early, 'abu-save');
check('error state saved nothing', early.sent.length === afterPreviewAdd);
check('no web dialog was called', early.dialogs() === 0);

// A page whose script runs after the DOM is already parsed must start immediately.
const late = boot('complete');
check('late page started without an event', late.sandbox.__initCalls === 1);
host(late, { revision: 2, document: { rows: [{ title: 'Stored', pages: 7 }] }, mode: 'online', theme: 'dark' });
check('late page rendered stored data', late.elements.list.textContent === 'Stored:7');
check('late page total', late.elements.total.textContent === '7');
late.element('title').value = '';
late.element('pages').value = '';
click(late, 'add');
check('invalid input is an in-page error', late.elements.message.textContent === '请输入书名和页数');
const lateBefore = late.sent.length;
host(late, { revision: 2, document: { rows: [] }, mode: 'online', theme: 'dark' });
click(late, 'abu-save');
check('empty builder sent nothing', late.sent.length === lateBefore);
check('late page called no dialog', late.dialogs() === 0);

console.log(JSON.stringify({ ok: true, checks: checks.length }));
