'use strict';
// Runs the final served app.js with a fake host port and a fake document element, then invokes
// the business click listener. This proves the required save path is a click, not a form submit.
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
const listeners = [];
const sandbox = {
  console: console,
  JSON: JSON,
  document: {
    getElementById: element,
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
function click() {
  const handlers = elements.save.handlers.click || [];
  check('save button has a click listener', handlers.length === 1);
  handlers[0]({ type: 'click', preventDefault: function () {} });
}

hostMessage({ revision: 3, document: { count: 1 }, mode: 'preview', theme: 'light' });
click();
check('preview click sent nothing', sent.length === 1);

hostMessage({ revision: 3, document: { count: 1 }, mode: 'online', theme: 'light' });
check('rendered count', elements.count.textContent === '1');
click();
check('click proposed with the host revision and full document', sent.length === 2 && sent[1] === '["propose",3,{"count":2}]');

hostMessage({ revision: 3, document: { count: 1 }, mode: 'online', theme: 'light', error: 'proposal_unavailable' });
const afterError = sent.length;
click();
check('error state blocks another proposal', sent.length === afterError);
check('page still exposes the host error', sandbox.Abu.state.error === 'proposal_unavailable');

console.log(JSON.stringify({ ok: true, checks: checks.length }));
