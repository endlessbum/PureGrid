/* DOM-level regression harness for assets/remote/app.js (jsdom). Not a phone browser. */
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const { JSDOM, VirtualConsole } = require('jsdom');

const ROOT = process.argv[2] || 'launcher/app/src/main/assets/remote';
const APP = fs.readFileSync(path.join(ROOT, 'app.js'), 'utf8');
const HTML = fs.readFileSync(path.join(ROOT, 'index.html'), 'utf8');
const ID = '0123456789abcdef';
const SECRET = '0123456789abcdef0123456789abcdef';

function makePage(url, creds, host, config, fetchDelay, beforeEval) {
  const virtualConsole = new VirtualConsole();
  virtualConsole.on('jsdomError', () => { /* navigation stubs are expected */ });
  const dom = new JSDOM(HTML, { url, runScripts: 'outside-only', virtualConsole });
  const w = dom.window;
  if (creds) w.localStorage.setItem('puregrid.remote.device', JSON.stringify(creds));
  if (config) w.PureGridRemoteConfig = config;
  w.fetch = () => new Promise(resolve => setTimeout(() => resolve({
    json: () => Promise.resolve({ host: host || '', name: 'Test TV', port: 8765 })
  }), fetchDelay || 0));
  w.navigator.vibrate = () => true;
  function Socket(address) {
    this.address = address;
    this.readyState = 0;
    this.sent = [];
    Socket.instances.push(this);
  }
  Socket.instances = [];
  Socket.prototype.send = function (text) { this.sent.push(JSON.parse(text)); };
  Socket.prototype.close = function () {
    this.readyState = 3;
    if (this.onclose) this.onclose();
  };
  Socket.prototype.open = function () { this.readyState = 1; if (this.onopen) this.onopen(); };
  Socket.prototype.emit = function (obj) {
    if (this.onmessage) this.onmessage({ data: JSON.stringify(obj) });
  };
  Socket.prototype.of = function (type) { return this.sent.filter(m => m.t === type); };
  w.WebSocket = Socket;
  if (beforeEval) beforeEval(w);
  w.eval(APP);
  return { dom, w, Socket, doc: w.document };
}

/* iOS private-mode stand-in: setItem throws even though reads keep working. */
function denyLocalStorage(w) {
  const proto = (w.Storage && w.Storage.prototype) || Object.getPrototypeOf(w.localStorage);
  const denied = function () { throw new Error('denied'); };
  try { proto.setItem = denied; }
  catch (e) {
    Object.defineProperty(proto, 'setItem', { value: denied, configurable: true, writable: true });
  }
}

/* Minimal IndexedDB standing in for the exact subset app.js uses (open/put/get/delete). */
class FakeRequest {
  constructor(exec) {
    this.onsuccess = null;
    this.onerror = null;
    this.result = undefined;
    this.error = null;
    setTimeout(() => {
      try { this.result = exec(); if (this.onsuccess) this.onsuccess(); }
      catch (e) { this.error = e; if (this.onerror) this.onerror(); }
    }, 0);
  }
}
class FakeIndexedDB {
  constructor() { this.data = { kv: {} }; }
  open(name, version) {
    const self = this;
    const db = {
      createObjectStore: store => { if (!self.data[store]) self.data[store] = {}; },
      transaction: store => ({
        objectStore: () => ({
          put: (value, key) => new FakeRequest(() => { self.data[store][key] = value; return key; }),
          get: key => new FakeRequest(() => self.data[store][key]),
          delete: key => new FakeRequest(() => { delete self.data[store][key]; return undefined; })
        })
      }),
      close: () => { /* nothing to release */ }
    };
    const request = {
      onupgradeneeded: null, onsuccess: null, onerror: null, onblocked: null,
      result: null, error: null
    };
    setTimeout(() => {
      if (request.onupgradeneeded) request.onupgradeneeded();
      request.result = db;
      if (request.onsuccess) request.onsuccess();
    }, 0);
    return request;
  }
}

const sleep = ms => new Promise(r => setTimeout(r, ms));
const results = [];
function report(name, fn) {
  return Promise.resolve().then(fn).then(() => results.push('PASS ' + name), e => {
    results.push('FAIL ' + name + ': ' + e.message);
    process.exitCode = 1;
  });
}

(async function () {
  await report('paired activates the remote synchronously, without auth or reload', async () => {
    const p = makePage('http://puregrid-a1b2.local:8765/?pair=TOKEN', null,
      'puregrid-a1b2.local', { pendingTtlMs: 200, probeStable: () => true });
    await sleep(20);
    const ws = p.Socket.instances[0];
    ws.open();
    assert.strictEqual(ws.of('pair')[0].token, 'TOKEN');
    ws.emit({ t: 'pair_wait' });
    ws.emit({ t: 'paired', id: ID, secret: SECRET, name: 'Test TV' });
    assert.strictEqual(p.doc.getElementById('statusText').textContent, 'Connected');
    assert.strictEqual(p.doc.getElementById('remotePanel').classList.contains('hidden'), false);
    assert.strictEqual(p.doc.getElementById('pairPanel').classList.contains('hidden'), true,
      'the pairing screen must disappear as soon as paired arrives');
    const stored = JSON.parse(p.w.localStorage.getItem('puregrid.remote.device'));
    assert.strictEqual(stored.id, ID, 'a working localStorage must keep the identity');
    assert.strictEqual(stored.secret, SECRET);
    p.doc.querySelector('[data-key="OK"]').dispatchEvent(
      new p.w.Event('pointerdown', { bubbles: true }));
    assert.strictEqual(ws.of('key').length, 1);
    assert.strictEqual(ws.of('auth').length, 0);
  });

  await report('pair_wait replaces the 10s handshake timer with the pending TTL', async () => {
    const p = makePage('http://puregrid-a1b2.local:8765/?pair=T', null,
      'puregrid-a1b2.local', { pendingTtlMs: 200 });
    await sleep(20);
    const ws = p.Socket.instances[0];
    ws.open();
    ws.emit({ t: 'pair_wait' });
    await sleep(700);
    assert.strictEqual(ws.readyState, 1, 'waiting for confirmation must not be treated as a timeout');
    await sleep(1800);
    assert.strictEqual(ws.readyState, 3, 'the pending TTL must eventually close the socket');
  });

  await report('field switch ends the old session; drafts stay apart', async () => {
    const p = makePage('http://puregrid-a1b2.local:8765/', { id: ID, secret: SECRET },
      'puregrid-a1b2.local', { probeStable: () => true });
    await sleep(20);
    const ws = p.Socket.instances[0];
    ws.open();
    ws.emit({ t: 'ready', id: ID, name: 'Test TV' });
    ws.emit({ t: 'text', state: 'started', sessionId: 's1', hint: 'First', value: '' });
    const input = p.doc.getElementById('textInput');
    input.value = 'draft-one';
    input.dispatchEvent(new p.w.Event('input', { bubbles: true }));
    await sleep(90);
    assert.ok(ws.of('text').some(m => m.op === 'compose' && m.v === 'draft-one'));
    ws.emit({ t: 'text', state: 'started', sessionId: 's2', hint: 'Second' });
    assert.strictEqual(input.value, '');
    input.value = 'draft-two';
    input.dispatchEvent(new p.w.Event('input', { bubbles: true }));
    ws.emit({ t: 'text', state: 'ended', sessionId: 's1' });
    assert.strictEqual(p.doc.getElementById('textPanel').classList.contains('hidden'), false);
    assert.strictEqual(input.value, 'draft-two');
  });

  await report('reconnect restores a draft only after the same session id returns', async () => {
    const p = makePage('http://puregrid-a1b2.local:8765/', { id: ID, secret: SECRET },
      'puregrid-a1b2.local', { probeStable: () => true });
    await sleep(20);
    const first = p.Socket.instances[0];
    first.open();
    first.emit({ t: 'ready', id: ID, name: 'Test TV' });
    first.emit({ t: 'text', state: 'started', sessionId: 's7', hint: 'Search', value: '' });
    const input = p.doc.getElementById('textInput');
    input.value = 'kept text';
    input.dispatchEvent(new p.w.Event('input', { bubbles: true }));
    await sleep(90);
    first.close();
    await sleep(1200);
    const second = p.Socket.instances[1];
    second.open();
    second.emit({ t: 'ready', id: ID, name: 'Test TV' });
    assert.strictEqual(second.of('text').some(m => m.op === 'compose'), false,
      'ready alone must not restore a draft');
    second.emit({ t: 'text', state: 'started', sessionId: 's7', hint: 'Search' });
    assert.ok(second.of('text').some(m => m.op === 'compose' && m.v === 'kept text'));
    second.emit({ t: 'text', state: 'started', sessionId: 's8', hint: 'Other field' });
    assert.strictEqual(p.doc.getElementById('textInput').value, '');
  });

  await report('password fields never inherit values, drafts or limits', async () => {
    const p = makePage('http://puregrid-a1b2.local:8765/', { id: ID, secret: SECRET },
      'puregrid-a1b2.local', { probeStable: () => true });
    await sleep(20);
    const ws = p.Socket.instances[0];
    ws.open();
    ws.emit({ t: 'ready', id: ID, name: 'Test TV' });
    ws.emit({ t: 'text', state: 'started', sessionId: 'p1', hint: 'Code', numeric: true,
      maxLength: 4, value: '' });
    const input = p.doc.getElementById('textInput');
    assert.strictEqual(input.type, 'number');
    assert.strictEqual(input.getAttribute('maxlength'), '4');
    input.value = '12345678';
    input.dispatchEvent(new p.w.Event('input', { bubbles: true }));
    assert.strictEqual(input.value, '1234', 'maxLength is enforced on the phone');
    ws.emit({ t: 'text', state: 'started', sessionId: 'p2', hint: 'Password', password: true,
      value: 'leaked-secret' });
    assert.strictEqual(input.value, '', 'password switch clears the value');
    assert.strictEqual(input.type, 'password');
    assert.strictEqual(input.hasAttribute('maxlength'), false);
    assert.strictEqual(input.hasAttribute('inputmode'), false);
    input.value = 'mypassword';
    input.dispatchEvent(new p.w.Event('input', { bubbles: true }));
    assert.strictEqual(ws.of('text').some(m => m.op === 'compose' && m.v === 'mypassword'), false,
      'no password draft may be sent or stored');
    ws.emit({ t: 'text', state: 'started', sessionId: 'p3', hint: 'Plain', value: '' });
    assert.strictEqual(input.type, 'text');
    assert.strictEqual(input.value, '');
  });

  await report('backspace and emoji sync ignore stale TV echoes', async () => {
    const p = makePage('http://puregrid-a1b2.local:8765/', { id: ID, secret: SECRET },
      'puregrid-a1b2.local', { probeStable: () => true });
    await sleep(20);
    const ws = p.Socket.instances[0];
    ws.open();
    ws.emit({ t: 'ready', id: ID, name: 'Test TV' });
    ws.emit({ t: 'text', state: 'started', sessionId: 'e1', hint: 'Text', value: '' });
    const input = p.doc.getElementById('textInput');
    input.value = 'abc😀';
    input.dispatchEvent(new p.w.Event('input', { bubbles: true }));
    await sleep(90);
    assert.ok(ws.of('text').some(m => m.op === 'compose' && m.v === 'abc😀'));
    input.value = 'abc';
    input.dispatchEvent(new p.w.Event('input', { bubbles: true }));
    await sleep(90);
    assert.ok(ws.of('text').some(m => m.op === 'compose' && m.v === 'abc'));
    ws.emit({ t: 'text', state: 'updated', sessionId: 'e1', value: 'abc😀' });
    assert.strictEqual(input.value, 'abc', 'a stale echo must not resurrect the deleted emoji');
    input.value = '😀';
    input.dispatchEvent(new p.w.Event('focus'));
    input.value = '';
    input.dispatchEvent(new p.w.Event('input', { bubbles: true }));
    const key = new p.w.Event('keydown', { bubbles: true, cancelable: true });
    Object.defineProperty(key, 'key', { value: 'Backspace' });
    input.dispatchEvent(key);
    assert.ok(ws.of('text').some(m => m.op === 'delete' && m.n === 2),
      'deleting an emoji sends two UTF-16 units to the TV');
  });

  await report('multiline Enter inserts a newline and does not fire the search action', async () => {
    const p = makePage('http://puregrid-a1b2.local:8765/', { id: ID, secret: SECRET },
      'puregrid-a1b2.local', { probeStable: () => true });
    await sleep(20);
    const ws = p.Socket.instances[0];
    ws.open();
    ws.emit({ t: 'ready', id: ID, name: 'Test TV' });
    ws.emit({ t: 'text', state: 'started', sessionId: 'm1', hint: 'Note', multiline: true, action: 1 });
    const area = p.doc.getElementById('textArea');
    area.value = 'first';
    area.selectionStart = area.selectionEnd = 5;
    const ev = new p.w.Event('keydown', { bubbles: true, cancelable: true });
    Object.defineProperty(ev, 'key', { value: 'Enter' });
    area.dispatchEvent(ev);
    assert.ok(area.value.endsWith('\n'));
    assert.strictEqual(ws.of('text').some(m => m.op === 'commit'), false);
    p.doc.getElementById('textForm').dispatchEvent(
      new p.w.Event('submit', { bubbles: true, cancelable: true }));
    assert.ok(ws.of('text').some(m => m.op === 'commit' && m.v.includes('\n')));
    assert.strictEqual(p.doc.getElementById('sendText').textContent, 'Search');
  });

  await report('held MUTE and BACK send one frame; DOWN repeats', async () => {
    const p = makePage('http://puregrid-a1b2.local:8765/', { id: ID, secret: SECRET },
      'puregrid-a1b2.local', { probeStable: () => true });
    await sleep(20);
    const ws = p.Socket.instances[0];
    ws.open();
    ws.emit({ t: 'ready', id: ID, name: 'Test TV' });
    for (const key of ['MUTE', 'BACK']) {
      const btn = p.doc.querySelector('[data-key="' + key + '"]');
      btn.dispatchEvent(new p.w.Event('pointerdown', { bubbles: true }));
      await sleep(550);
      btn.dispatchEvent(new p.w.Event('pointerup', { bubbles: true }));
      assert.strictEqual(ws.of('key').filter(m => m.k === key).length, 1);
    }
    const down = p.doc.querySelector('[data-key="DOWN"]');
    down.dispatchEvent(new p.w.Event('pointerdown', { bubbles: true }));
    await sleep(550);
    down.dispatchEvent(new p.w.Event('pointerup', { bubbles: true }));
    assert.ok(ws.of('key').filter(m => m.k === 'DOWN').length > 1);
  });

  await report('migration probes the stable address before redirecting', async () => {
    const unreachable = makePage('http://192.168.1.5:8765/', { id: ID, secret: SECRET },
      'puregrid-a1b2.local', { probeStable: () => false });
    await sleep(20);
    const ws = unreachable.Socket.instances[0];
    ws.open();
    ws.emit({ t: 'ready', id: ID, name: 'Test TV' });
    await sleep(60);
    assert.strictEqual(ws.of('migrate').length, 0, 'no redirect to an unreachable name');
    assert.ok(unreachable.doc.getElementById('notice').textContent.length > 0);
    ws.send(JSON.stringify({ t: 'key', k: 'OK' }));
    assert.ok(unreachable.doc.getElementById('remotePanel').classList.contains('hidden') === false);

    const reachable = makePage('http://192.168.1.5:8765/', { id: ID, secret: SECRET },
      'puregrid-a1b2.local', { probeStable: () => true }, 250);
    await sleep(20);
    const ws2 = reachable.Socket.instances[0];
    ws2.open();
    ws2.emit({ t: 'ready', id: ID, name: 'Test TV' });   // ready before /api/info
    await sleep(400);
    assert.strictEqual(ws2.of('migrate').length, 1,
      'info arriving after ready must still re-check migration');
  });

  await report('a silent handshake still closes', async () => {
    const p = makePage('http://puregrid-a1b2.local:8765/', { id: ID, secret: SECRET },
      'puregrid-a1b2.local', { probeStable: () => true });
    await sleep(20);
    const ws = p.Socket.instances[0];
    ws.open();
    await sleep(10300);
    assert.strictEqual(ws.readyState, 3);
  });

  await report('virtual backspace edits the phone field and syncs each deletion', async () => {
    const p = makePage('http://puregrid-a1b2.local:8765/', { id: ID, secret: SECRET },
      'puregrid-a1b2.local', { probeStable: () => true });
    await sleep(20);
    const ws = p.Socket.instances[0];
    ws.open();
    ws.emit({ t: 'ready', id: ID, name: 'Test TV' });
    ws.emit({ t: 'text', state: 'started', sessionId: 'b1', hint: 'Text', value: 'hello' });
    const input = p.doc.getElementById('textInput');
    const button = p.doc.getElementById('backspace');
    for (const expected of ['hell', 'hel', 'he', 'h', '']) {
      button.dispatchEvent(new p.w.Event('click', { bubbles: true }));
      assert.strictEqual(input.value, expected);
      assert.ok(ws.of('text').some(m => m.op === 'compose' && m.v === expected),
        'each button press must sync the new value to the TV');
    }
  });

  await report('emoji deletion is code-point safe and deletion units reset', async () => {
    const p = makePage('http://puregrid-a1b2.local:8765/', { id: ID, secret: SECRET },
      'puregrid-a1b2.local', { probeStable: () => true });
    await sleep(20);
    const ws = p.Socket.instances[0];
    ws.open();
    ws.emit({ t: 'ready', id: ID, name: 'Test TV' });
    ws.emit({ t: 'text', state: 'started', sessionId: 'b2', hint: 'Text', value: 'a😀b😀' });
    const input = p.doc.getElementById('textInput');
    const button = p.doc.getElementById('backspace');
    for (const expected of ['a😀b', 'a😀', 'a', '']) {
      button.dispatchEvent(new p.w.Event('click', { bubbles: true }));
      assert.strictEqual(input.value, expected);
      assert.strictEqual(input.value.includes('\uD83D') && !input.value.includes('\uDE00'), false,
        'no lone surrogate may remain');
    }
    // A new session starts with one UTF-16 unit, not the two used by the emoji above.
    ws.emit({ t: 'text', state: 'started', sessionId: 'b3', hint: 'Other', value: '' });
    input.value = 'x';
    input.dispatchEvent(new p.w.Event('input', { bubbles: true }));
    input.value = '';
    input.dispatchEvent(new p.w.Event('input', { bubbles: true }));
    const key = new p.w.Event('keydown', { bubbles: true, cancelable: true });
    Object.defineProperty(key, 'key', { value: 'Backspace' });
    input.dispatchEvent(key);
    assert.ok(ws.of('text').some(m => m.op === 'delete' && m.n === 1),
      'deletion units must reset in a new session');
  });

  await report('migrated phone keeps its IP-origin authorization and stops re-migrating', async () => {
    const p = makePage('http://192.168.1.5:8765/', { id: ID, secret: SECRET },
      'puregrid-a1b2.local', { probeStable: () => true });
    p.w.localStorage.setItem('puregrid.remote.preferred', 'puregrid-a1b2.local');
    await sleep(20);
    const ws = p.Socket.instances[0];
    ws.open();
    assert.strictEqual(ws.of('auth').length, 1, 'the saved IP-origin secret still signs in');
    ws.emit({ t: 'ready', id: ID, name: 'Test TV' });
    await sleep(60);
    assert.strictEqual(ws.of('migrate').length, 0,
      'an already migrated phone must not rotate secrets on every load');
  });

  await report('paired shows the remote even when localStorage setItem throws (iOS private mode)', async () => {
    const p = makePage('http://puregrid-a1b2.local:8765/?pair=TOKEN', null,
      'puregrid-a1b2.local', { pendingTtlMs: 200, probeStable: () => true });
    denyLocalStorage(p.w);
    await sleep(20);
    const ws = p.Socket.instances[0];
    ws.open();
    ws.emit({ t: 'pair_wait' });
    ws.emit({ t: 'paired', id: ID, secret: SECRET, name: 'Test TV' });
    assert.strictEqual(p.doc.getElementById('statusText').textContent, 'Connected',
      'a failed save must not leave the phone waiting for confirmation');
    assert.strictEqual(p.doc.getElementById('pairPanel').classList.contains('hidden'), true,
      'the pairing screen must disappear as soon as paired arrives');
    assert.strictEqual(p.doc.getElementById('remotePanel').classList.contains('hidden'), false);
    p.doc.querySelector('[data-key="OK"]').dispatchEvent(
      new p.w.Event('pointerdown', { bubbles: true }));
    assert.strictEqual(ws.of('key').length, 1, 'the remote must work immediately');
    assert.strictEqual(ws.of('auth').length, 0, 'no second auth after pairing');
    await sleep(30);
    assert.ok(p.doc.getElementById('notice').textContent.includes('QR'),
      'the browser must honestly say a new QR may be needed next time');
    ws.close();
    await sleep(1200);
    const second = p.Socket.instances[1];
    second.open();
    assert.strictEqual(second.of('auth').length, 1,
      'reconnection must use the credentials kept in memory');
    assert.strictEqual(second.of('auth')[0].id, ID);
    assert.strictEqual(second.of('auth')[0].secret, SECRET);
  });

  await report('paired persists the identity to IndexedDB when localStorage is blocked', async () => {
    const fake = new FakeIndexedDB();
    const p = makePage('http://puregrid-a1b2.local:8765/?pair=TOKEN', null,
      'puregrid-a1b2.local', { pendingTtlMs: 200, probeStable: () => true },
      0, w => { w.indexedDB = fake; denyLocalStorage(w); });
    await sleep(20);
    const ws = p.Socket.instances[0];
    ws.open();
    ws.emit({ t: 'pair_wait' });
    ws.emit({ t: 'paired', id: ID, secret: SECRET, name: 'Test TV' });
    assert.strictEqual(p.doc.getElementById('statusText').textContent, 'Connected');
    await sleep(50);
    assert.strictEqual(fake.data.kv.device.id, ID,
      'the fallback store must receive the identity');
    assert.strictEqual(fake.data.kv.device.secret, SECRET);
    assert.strictEqual(fake.data.kv.device.name, 'Test TV');
    assert.strictEqual(p.doc.getElementById('notice').classList.contains('hidden'), true,
      'a successful IndexedDB save needs no warning');
  });

  await report('paired completes even when neither store is available', async () => {
    const p = makePage('http://puregrid-a1b2.local:8765/?pair=TOKEN', null,
      'puregrid-a1b2.local', { pendingTtlMs: 200, probeStable: () => true });
    denyLocalStorage(p.w);
    await sleep(20);
    const ws = p.Socket.instances[0];
    ws.open();
    ws.emit({ t: 'pair_wait' });
    ws.emit({ t: 'paired', id: ID, secret: SECRET, name: 'Test TV' });
    await sleep(30);
    assert.strictEqual(p.doc.getElementById('statusText').textContent, 'Connected');
    assert.strictEqual(p.doc.getElementById('remotePanel').classList.contains('hidden'), false);
    assert.ok(p.doc.getElementById('notice').textContent.includes('QR'),
      'the page must not promise a persistence it cannot provide');
    assert.ok(!p.doc.getElementById('notice').textContent.includes(SECRET),
      'no secret may leak into the warning');
    assert.strictEqual(ws.readyState, 1, 'the connection must stay open');
  });

  await report('diagnostics record the handshake milestones without secrets', async () => {
    const fake = new FakeIndexedDB();
    const p = makePage('http://puregrid-a1b2.local:8765/?pair=TOKEN', null,
      'puregrid-a1b2.local', { pendingTtlMs: 200, probeStable: () => true, debug: true },
      0, w => { w.indexedDB = fake; denyLocalStorage(w); });
    await sleep(20);
    const ws = p.Socket.instances[0];
    ws.open();
    ws.emit({ t: 'pair_wait' });
    ws.emit({ t: 'paired', id: ID, secret: SECRET, name: 'Test TV' });
    await sleep(50);
    const events = p.w.PureGridRemoteDiag.events;
    for (const expected of ['ws_open', 'pair_wait', 'paired', 'credentials_validated',
      'ls_write_fail', 'idb_write_ok', 'on_connected', 'remote_shown']) {
      assert.ok(events.includes(expected), 'missing diagnostic event: ' + expected);
    }
    assert.strictEqual(JSON.stringify(events).includes(SECRET), false,
      'diagnostics must never contain the secret');
    assert.strictEqual(JSON.stringify(events).includes('TOKEN'), false,
      'diagnostics must never contain the QR token');
    assert.strictEqual(p.doc.getElementById('diagLog').textContent.includes(SECRET), false);
  });

  await report('a fresh page restores credentials from IndexedDB and reconnects without QR', async () => {
    const fake = new FakeIndexedDB();
    fake.data.kv.device = { id: ID, secret: SECRET, name: 'Test TV' };
    const p = makePage('http://puregrid-a1b2.local:8765/', null, 'puregrid-a1b2.local',
      { probeStable: () => true }, 0, w => { w.indexedDB = fake; });
    await sleep(60);
    const ws = p.Socket.instances[0];
    assert.ok(ws, 'a stored identity in IndexedDB must start the connection');
    ws.open();
    assert.strictEqual(ws.of('auth').length, 1, 'the fallback store signs the phone in');
    assert.strictEqual(ws.of('pair').length, 0, 'no QR is needed for a stored identity');
    ws.emit({ t: 'ready', id: ID, name: 'Test TV' });
    assert.strictEqual(p.doc.getElementById('remotePanel').classList.contains('hidden'), false);
    assert.strictEqual(p.doc.getElementById('pairPanel').classList.contains('hidden'), true);
  });

  await report('a fresh page with saved localStorage credentials reconnects without QR', async () => {
    const p = makePage('http://puregrid-a1b2.local:8765/', { id: ID, secret: SECRET },
      'puregrid-a1b2.local', { probeStable: () => true });
    await sleep(20);
    const ws = p.Socket.instances[0];
    ws.open();
    assert.strictEqual(ws.of('auth').length, 1);
    assert.strictEqual(ws.of('pair').length, 0);
    ws.emit({ t: 'ready', id: ID, name: 'Test TV' });
    assert.strictEqual(p.doc.getElementById('statusText').textContent, 'Connected');
  });

  const ALL_KEYS = ['UP', 'DOWN', 'LEFT', 'RIGHT', 'OK', 'BACK', 'HOME', 'MENU', 'SEARCH',
    'VOLUME_UP', 'VOLUME_DOWN', 'MUTE'];
  const REPEAT_KEYS = ['UP', 'DOWN', 'LEFT', 'RIGHT', 'VOLUME_UP', 'VOLUME_DOWN'];

  async function onlinePage() {
    const p = makePage('http://puregrid-a1b2.local:8765/', { id: ID, secret: SECRET },
      'puregrid-a1b2.local', { probeStable: () => true });
    await sleep(20);
    const ws = p.Socket.instances[0];
    ws.open();
    ws.emit({ t: 'ready', id: ID, name: 'Test TV' });
    return { p, ws };
  }
  function tap(doc, w, key, type) {
    doc.querySelector('[data-key="' + key + '"]').dispatchEvent(
      new w.Event(type || 'pointerdown', { bubbles: true }));
  }

  await report('all twelve buttons send their own command with a unique growing sequence', async () => {
    const { p, ws } = await onlinePage();
    for (const key of ALL_KEYS) {
      tap(p.doc, p.w, key);
      const keys = ws.of('key');
      const last = keys[keys.length - 1];
      assert.strictEqual(last.t, 'key');
      assert.strictEqual(last.k, key, key + ' must send its own name');
      assert.strictEqual(last.r, false, 'the first press is never a repeat: ' + key);
      assert.ok(Number.isInteger(last.s), key + ' must carry a sequence number');
      tap(p.doc, p.w, key, 'pointerup');
    }
    const sent = ws.sent.filter(m => m.t === 'key' || m.t === 'keyup');
    const seqs = sent.map(m => m.s);
    assert.deepStrictEqual(seqs, seqs.slice().sort((a, b) => a - b), 'sequences must grow');
    assert.strictEqual(new Set(seqs).size, seqs.length, 'no sequence number may be reused');
    for (const key of ALL_KEYS) {
      assert.ok(sent.some(m => m.t === 'key' && m.k === key), key + ' never reached the wire');
    }
  });

  await report('a repeat starts after the delay, carries r=true and ends with a keyup', async () => {
    const { p, ws } = await onlinePage();
    tap(p.doc, p.w, 'LEFT');
    assert.strictEqual(ws.of('key').length, 1, 'the first press goes out immediately');
    await sleep(200);
    assert.strictEqual(ws.of('key').length, 1, 'no repeat before the delay');
    await sleep(350);
    const repeated = ws.of('key');
    assert.ok(repeated.length > 1, 'repeats must start after the delay');
    assert.ok(repeated.slice(1).every(m => m.r === true), 'only repeats carry r=true');
    tap(p.doc, p.w, 'LEFT', 'pointerup');
    const up = ws.of('keyup');
    assert.strictEqual(up.length, 1, 'a held key needs exactly one release');
    assert.strictEqual(up[0].k, 'LEFT');
    const sentAtRelease = ws.of('key').length;
    await sleep(250);
    assert.strictEqual(ws.of('key').length, sentAtRelease, 'no commands after release');
  });

  await report('pointercancel stops a repeat just like pointerup', async () => {
    const { p, ws } = await onlinePage();
    tap(p.doc, p.w, 'RIGHT');
    await sleep(550);
    const before = ws.of('key').length;
    assert.ok(before > 1);
    tap(p.doc, p.w, 'RIGHT', 'pointercancel');
    await sleep(250);
    assert.strictEqual(ws.of('key').length, before, 'pointercancel must stop the interval');
    assert.strictEqual(ws.of('keyup').length, 1);
  });

  await report('a hidden page releases the held key instead of repeating in the background', async () => {
    const { p, ws } = await onlinePage();
    tap(p.doc, p.w, 'DOWN');
    await sleep(550);
    const before = ws.of('key').length;
    assert.ok(before > 1);
    Object.defineProperty(p.doc, 'hidden', { configurable: true, get: () => true });
    p.doc.dispatchEvent(new p.w.Event('visibilitychange'));
    await sleep(250);
    assert.strictEqual(ws.of('key').length, before, 'no repeat after the tab went away');
    assert.strictEqual(ws.of('keyup').length, 1);
  });

  await report('switching buttons quickly drops the old hold and never leaves two repeats', async () => {
    const { p, ws } = await onlinePage();
    tap(p.doc, p.w, 'DOWN');
    await sleep(550);
    assert.ok(ws.of('key').filter(m => m.k === 'DOWN').length > 1);
    tap(p.doc, p.w, 'LEFT');                 // no pointerup for DOWN
    const before = ws.of('key').length;
    await sleep(250);
    const after = ws.of('key').slice(before);
    assert.ok(after.every(m => m.k === 'LEFT'), 'the old key must not repeat any more');
    assert.strictEqual(after.length, 0, 'no repeat before the new key has had its own delay');
    const ups = ws.of('keyup');
    assert.ok(ups.some(m => m.k === 'DOWN'), 'the abandoned key still gets a release');
    tap(p.doc, p.w, 'LEFT', 'pointerup');   // leave no live interval behind
  });

  await report('a lost socket stops repeats and queues no commands after the close', async () => {
    const { p, ws } = await onlinePage();
    tap(p.doc, p.w, 'UP');
    await sleep(550);
    const before = ws.of('key').length;
    ws.close();
    await sleep(250);
    assert.strictEqual(ws.of('key').length, before, 'a dead socket must not keep repeating');
  });

  await report('one-shot buttons never repeat and never send a keyup', async () => {
    for (const key of ['OK', 'BACK', 'HOME', 'MENU', 'SEARCH', 'MUTE']) {
      const { p, ws } = await onlinePage();
      tap(p.doc, p.w, key);
      await sleep(480);
      tap(p.doc, p.w, key, 'pointerup');
      assert.strictEqual(ws.of('key').length, 1, key + ' must fire exactly once');
      assert.strictEqual(ws.of('keyup').length, 0, key + ' is not a held key');
    }
  });

  console.log(results.join('\n'));
})();
