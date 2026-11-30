'use strict';
// Runs the final served app.js (helper plus business code) in Node's vm with a fake host port,
// so this checks behaviour rather than the presence of strings.
const fs = require('fs');
const vm = require('vm');

const source = fs.readFileSync(process.argv[2], 'utf8');
const checks = [];
function check(name, condition) {
  if (!condition) throw new Error('check failed: ' + name);
  checks.push(name);
}

const elements = {};
const listeners = [];
const sandbox = {
  console: console,
  JSON: JSON,
  document: {
    getElementById: function (id) {
      if (!elements[id]) elements[id] = { id: id, textContent: '', dataset: {} };
      return elements[id];
    },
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

check('one message listener installed at load', listeners.length === 1);
check('bridge object exposed before the handshake', sandbox.Abu && typeof sandbox.Abu.onChange === 'function');
check('placeholder state is unavailable', sandbox.Abu.state.mode === 'unavailable');
check('placeholder cannot save', sandbox.Abu.canSave() === false && sandbox.Abu.save({ count: 1 }) === false);

const order = [];
const sent = [];
const port = {
  onmessage: null,
  started: false,
  start: function () { this.started = true; order.push('start'); },
  postMessage: function (data) { order.push('post'); sent.push(data); },
  close: function () {},
};
function attach(p) { listeners[0]({ data: 'abu-generated-v1', ports: [p] }); }
attach(port);
check('port started', port.started === true);
check('start precedes the first read', order[0] === 'start' && order[1] === 'post');
check('first message is a read', sent.length === 1 && sent[0] === '["read"]');

function hostMessage(state) { port.onmessage({ data: JSON.stringify(state) }); }

hostMessage({ revision: 0, document: {}, mode: 'preview', theme: 'light' });
check('preview rendered', elements.out.textContent === 'preview:0');
check('preview cannot save', sandbox.Abu.canSave() === false && sandbox.Abu.save({ count: 1 }) === false);
check('preview sent nothing', sent.length === 1);

hostMessage({ revision: 1, document: { count: 1 }, mode: 'online', theme: 'dark' });
check('online rendered', elements.out.textContent === 'online:1');
check('online can save', sandbox.Abu.canSave() === true);
check('save proposes the host revision and full document', sent[sent.length - 1] === '["propose",1,{"count":2}]');
check('save result observed by the page', elements.out.dataset.saved === 'true');
check('theme exposed', sandbox.Abu.state.theme === 'dark');

const beforeReadOnly = sent.length;
hostMessage({ revision: 1, document: { count: 1 }, mode: 'pending', theme: 'light' });
check('pending rendered', elements.out.textContent === 'pending:1');
check('pending cannot save', sandbox.Abu.canSave() === false && sandbox.Abu.save({ count: 4 }) === false);
hostMessage({ revision: 1, document: { count: 1 }, mode: 'offline', theme: 'light', snapshotTimeMillis: 1700000000000 });
check('offline rendered', elements.out.textContent === 'offline:1');
check('offline cannot save', sandbox.Abu.canSave() === false && sandbox.Abu.save({ count: 5 }) === false);
check('offline keeps the snapshot time', sandbox.Abu.state.snapshotTimeMillis === 1700000000000);
hostMessage({ revision: 1, document: { count: 1 }, mode: 'online', theme: 'light', error: 'read_unavailable' });
check('error rendered', elements.out.textContent === 'online:1:read_unavailable');
check('error blocks saving', sandbox.Abu.canSave() === false && sandbox.Abu.save({ count: 6 }) === false);
check('read-only states sent nothing', sent.length === beforeReadOnly);

check('refresh sends a read', sandbox.Abu.refresh() === true && sent[sent.length - 1] === '["read"]');
const afterRefresh = sent.length;
port.onmessage({ data: 'not json' });
check('malformed host message is ignored', sent.length === afterRefresh && elements.out.textContent === 'online:1:read_unavailable');

const second = { onmessage: null, started: false, start: function () { this.started = true; }, postMessage: function () {}, close: function () {} };
attach(second);
check('second port ignored', second.started === false);

hostMessage({ revision: 2, document: {}, mode: 'online', theme: 'light' });
const beforeInvalid = sent.length;
check('non-object replacement refused', sandbox.Abu.save(3) === false && sandbox.Abu.save(null) === false && sandbox.Abu.save([1]) === false);
check('refused replacement sent nothing', sent.length === beforeInvalid);

console.log(JSON.stringify({ ok: true, checks: checks.length }));
