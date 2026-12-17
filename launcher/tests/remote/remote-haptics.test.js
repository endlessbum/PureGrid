/*
 * Haptic feedback for the PureGrid web remote — DOM-level tests (node:test + jsdom).
 * jsdom cannot vibrate a real phone or paint CSS; these tests verify the wiring: one 8 ms
 * impulse per deliberate gesture, none on repeats or background events, a persistent setting,
 * and no JavaScript errors when the browser has no Vibration API.
 */
'use strict';
const { test, after } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

let JSDOM, VirtualConsole;
try {
  ({ JSDOM, VirtualConsole } = require('jsdom'));
} catch (e) {
  // The repository already keeps jsdom under tests/js/node_modules; no second install needed.
  ({ JSDOM, VirtualConsole } = require('../../../tests/js/node_modules/jsdom'));
}

const ROOT = path.resolve(__dirname, '../../app/src/main/assets/remote');
const APP = fs.readFileSync(path.join(ROOT, 'app.js'), 'utf8');
const HTML = fs.readFileSync(path.join(ROOT, 'index.html'), 'utf8');
const ID = '0123456789abcdef';
const SECRET = '0123456789abcdef0123456789abcdef';
const KEYS = ['UP', 'DOWN', 'LEFT', 'RIGHT', 'OK', 'BACK', 'HOME', 'MENU', 'SEARCH',
  'VOLUME_UP', 'VOLUME_DOWN', 'MUTE'];
const REPEAT_KEYS = ['UP', 'DOWN', 'LEFT', 'RIGHT', 'VOLUME_UP', 'VOLUME_DOWN'];
const HAPTICS_KEY = 'puregrid.remote.haptics';
const sleep = ms => new Promise(r => setTimeout(r, ms));
const openWindows = [];
after(() => { for (const w of openWindows) { try { w.close(); } catch (e) { /* already gone */ } } });

function makePage(opt) {
  const o = Object.assign({ scale: 20, store: {} }, opt || {});
  const errors = [];
  const virtualConsole = new VirtualConsole();
  virtualConsole.on('jsdomError', e => errors.push(String(e)));
  const dom = new JSDOM(HTML, {
    url: o.url || 'http://puregrid.local:8765/',
    runScripts: 'outside-only',
    virtualConsole
  });
  const w = dom.window;
  openWindows.push(w);

  const store = o.store;
  // A saved phone makes the page open a socket, so "online" tests have a real channel.
  if (!o.noCreds) store['puregrid.remote.device'] =
    JSON.stringify({ id: ID, secret: SECRET, name: 'Test phone' });
  if (o.denyStorage) {
    const denied = {
      getItem() { throw new Error('storage denied'); },
      setItem() { throw new Error('storage denied'); },
      removeItem() { throw new Error('storage denied'); }
    };
    Object.defineProperty(w, 'localStorage', { configurable: true, value: denied });
  } else {
    Object.defineProperty(w, 'localStorage', { configurable: true, value: {
      getItem(k) { return Object.prototype.hasOwnProperty.call(store, k) ? store[k] : null; },
      setItem(k, v) { store[k] = String(v); },
      removeItem(k) { delete store[k]; }
    }});
  }

  const vibrations = [];
  if (o.noVibrate) {
    try { delete w.navigator.vibrate; } catch (e) { /* absent already */ }
  } else {
    Object.defineProperty(w.navigator, 'vibrate', { configurable: true, value(ms) {
      vibrations.push(ms);
      if (o.vibrateThrows) throw new Error('vibration blocked');
      return o.vibrateFalse ? false : true;
    }});
  }

  const realSetTimeout = w.setTimeout.bind(w), realSetInterval = w.setInterval.bind(w);
  w.setTimeout = (fn, ms, ...rest) =>
    realSetTimeout(fn, Math.max(0, Math.round((ms || 0) / o.scale)), ...rest);
  w.setInterval = (fn, ms, ...rest) =>
    realSetInterval(fn, Math.max(1, Math.round((ms || 0) / o.scale)), ...rest);

  w.fetch = () => Promise.resolve({ json: () => Promise.resolve({ host: '', name: 'Test TV' }) });
  function Socket() { this.readyState = 0; this.sent = []; Socket.instances.push(this); }
  Socket.instances = [];
  Socket.prototype.send = function (text) { this.sent.push(JSON.parse(text)); };
  Socket.prototype.close = function () {
    const wasOpen = this.readyState === 1;
    this.readyState = 3;
    // A handshake timeout closing a socket that never opened must not schedule a reconnect:
    // a fake socket cannot finish a handshake, and that would loop forever in a test.
    if (wasOpen && this.onclose) this.onclose();
  };
  Socket.prototype.open = function () { this.readyState = 1; if (this.onopen) this.onopen(); };
  Socket.prototype.emit = function (obj) {
    if (this.onmessage) this.onmessage({ data: JSON.stringify(obj) });
  };
  Socket.prototype.of = function (type) { return this.sent.filter(m => m.t === type); };
  w.WebSocket = Socket;

  w.eval(APP);
  return { w, doc: w.document, Socket, vibrations, errors, store };
}

function online(p) {
  const ws = p.Socket.instances[p.Socket.instances.length - 1];
  if (ws) { ws.open(); ws.emit({ t: 'ready', id: ID, name: 'Test TV' }); }
  return ws;
}
function textSession(p, extra) {
  const ws = p.Socket.instances[0];
  ws.emit(Object.assign({ t: 'text', state: 'started', sessionId: 's1', hint: '',
    password: false, multiline: false, numeric: false, action: 1, maxLength: 0,
    value: 'abc' }, extra || {}));
}
function tap(p, key, type) {
  p.doc.querySelector('[data-key="' + key + '"]').dispatchEvent(
    new p.w.Event(type || 'pointerdown', { bubbles: true, cancelable: true }));
}
function click(p, id) {
  p.doc.getElementById(id).dispatchEvent(new p.w.MouseEvent('click', { bubbles: true, cancelable: true }));
}

test('one 8 ms impulse for each of the twelve buttons, none on release', () => {
  const p = makePage();
  online(p);
  for (const key of KEYS) tap(p, key);
  assert.equal(p.vibrations.length, 12, 'one impulse per button');
  assert.ok(p.vibrations.every(ms => ms === 8), 'the pulse stays 8 ms');
  for (const key of KEYS) tap(p, key, 'pointerup');
  tap(p, 'LEFT', 'pointercancel');
  assert.equal(p.vibrations.length, 12, 'releasing or cancelling never vibrates');
  assert.deepEqual(p.errors, [], 'no JavaScript errors');
});

test('a tap vibrates even with no TV connection and no socket at all', () => {
  const p = makePage({ noCreds: true });       // no credentials: the page never connects
  assert.equal(p.Socket.instances.length, 0);
  tap(p, 'OK');
  assert.deepEqual(p.vibrations, [8]);
});

test('a held button vibrates exactly once over two seconds of remote time', async () => {
  for (const key of REPEAT_KEYS) {
    const p = makePage({ scale: 40 });
    const ws = online(p);
    tap(p, key);
    await sleep(2100 / 40);                   // scaled: two seconds of hold, ~52 ms of test time
    assert.equal(p.vibrations.length, 1, key + ' must buzz once while held');
    assert.ok(ws.of('key').length > 2, key + ' must still repeat commands');
    tap(p, key, 'pointerup');
    assert.equal(p.vibrations.length, 1, key + ' must not buzz on release');
  }
});

test('fast switching between held buttons never doubles or leaves a buzz', async () => {
  const p = makePage({ scale: 40 });
  online(p);
  tap(p, 'RIGHT');
  await sleep(2100 / 40);
  assert.equal(p.vibrations.length, 1);
  tap(p, 'LEFT');                             // pointerdown elsewhere ends the old hold
  await sleep(2100 / 40);
  assert.equal(p.vibrations.length, 2, 'only the new deliberate press buzzes');
  tap(p, 'LEFT', 'pointerup');
  assert.equal(p.vibrations.length, 2);
});

test('Backspace vibrates once for every supported deletion path', () => {
  const cases = [
    ['button', p => click(p, 'backspace')],
    ['hardware keydown', p => p.doc.getElementById('textInput').dispatchEvent(
      new p.w.KeyboardEvent('keydown', { key: 'Backspace', bubbles: true, cancelable: true }))],
    ['virtual keyboard beforeinput', p => {
      const ev = new p.w.Event('beforeinput', { bubbles: true, cancelable: true });
      Object.defineProperty(ev, 'inputType', { value: 'deleteContentBackward' });
      p.doc.getElementById('textInput').dispatchEvent(ev);
    }],
    ['selection', p => {
      const el = p.doc.getElementById('textInput');
      el.value = 'abcdef'; el.selectionStart = 1; el.selectionEnd = 4;
      click(p, 'backspace');
    }],
    ['emoji', p => {
      const el = p.doc.getElementById('textInput');
      el.value = 'a😀'; el.selectionStart = el.selectionEnd = 2;
      click(p, 'backspace');
    }],
    ['remote fallback', p => {
      p.doc.getElementById('textInput').value = '';
      click(p, 'backspace');
    }]
  ];
  for (const [name, act] of cases) {
    const p = makePage();
    online(p);
    textSession(p);
    const before = p.vibrations.length;
    act(p);
    assert.equal(p.vibrations.length - before, 1, name + ' must buzz exactly once');
    assert.deepEqual(p.errors, [], name + ' produced JavaScript errors');
  }
});

test('ordinary typing does not vibrate', () => {
  const p = makePage();
  online(p);
  textSession(p, { value: '' });
  const el = p.doc.getElementById('textInput');
  el.value = 'привет';
  el.dispatchEvent(new p.w.Event('input', { bubbles: true }));
  assert.deepEqual(p.vibrations, []);
});

test('text panel buttons buzz once; an automatic TV message never does', () => {
  const p = makePage();
  online(p);
  textSession(p);
  assert.deepEqual(p.vibrations, [], 'the panel appearing is not a tap');
  click(p, 'beginInput');
  assert.equal(p.vibrations.length, 1);
  p.doc.getElementById('textForm').dispatchEvent(
    new p.w.Event('submit', { bubbles: true, cancelable: true }));
  assert.equal(p.vibrations.length, 2);
  click(p, 'closeText');
  assert.equal(p.vibrations.length, 3);
  p.Socket.instances[0].emit({ t: 'text', state: 'ended', sessionId: 's1' });
  assert.equal(p.vibrations.length, 3, 'the ended message must not buzz');
  assert.deepEqual(p.errors, []);
});

test('sending text buzzes even when the socket is down', () => {
  const p = makePage();
  online(p);
  textSession(p);
  p.Socket.instances[0].close();               // offline from here on
  p.doc.getElementById('textForm').dispatchEvent(
    new p.w.Event('submit', { bubbles: true, cancelable: true }));
  assert.equal(p.vibrations.length, 1);
});

test('toggle persists across reloads and never buzzes itself', () => {
  const store = {};
  const first = makePage({ store });
  assert.equal(first.doc.getElementById('hapticsToggle').getAttribute('aria-pressed'), 'true',
    'vibration is on by default');
  click(first, 'hapticsToggle');
  assert.equal(first.doc.getElementById('hapticsToggle').getAttribute('aria-pressed'), 'false');
  assert.deepEqual(first.vibrations, [], 'changing the setting must not buzz');
  tap(first, 'OK');
  assert.deepEqual(first.vibrations, []);

  const second = makePage({ store });
  assert.equal(second.doc.getElementById('hapticsToggle').getAttribute('aria-pressed'), 'false',
    'the off choice survives a reload');
  tap(second, 'OK');
  assert.deepEqual(second.vibrations, []);
  click(second, 'hapticsToggle');
  tap(second, 'OK');
  assert.deepEqual(second.vibrations, [8], 'turning it back on applies immediately');

  const third = makePage({ store });
  assert.equal(third.doc.getElementById('hapticsToggle').getAttribute('aria-pressed'), 'true');
  tap(third, 'OK');
  assert.deepEqual(third.vibrations, [8]);
  const ws = online(third);                   // reconnect must not reset the choice
  ws.close();
  online(third);
  tap(third, 'OK');
  assert.deepEqual(third.vibrations, [8, 8]);
});

test('missing, invalid and blocked storage values never break the remote', () => {
  for (const value of [undefined, 'nonsense', '0']) {
    const store = {};
    if (value !== undefined) store[HAPTICS_KEY] = value;
    const p = makePage({ store });
    online(p);
    tap(p, 'OK');
    assert.equal(p.vibrations.length, value === '0' ? 0 : 1, 'value ' + value);
    assert.deepEqual(p.errors, []);
  }
  const denied = makePage({ denyStorage: true,
    url: 'http://puregrid.local:8765/?pair=TOKEN' });
  online(denied);
  tap(denied, 'OK');
  assert.deepEqual(denied.vibrations, [8], 'blocked storage keeps haptics on');
  click(denied, 'hapticsToggle');
  tap(denied, 'OK');
  assert.deepEqual(denied.vibrations, [8], 'the in-memory choice still applies');
  assert.equal(denied.Socket.instances[0].of('key').length, 2, 'WebSocket control still works');
});

test('a browser without Vibration API keeps every control working', () => {
  const p = makePage({ noVibrate: true });
  const ws = online(p);
  tap(p, 'RIGHT');
  assert.deepEqual(p.vibrations, []);
  assert.equal(ws.of('key').length, 1, 'the button still sends its command');
  click(p, 'hapticsToggle');
  assert.equal(p.doc.getElementById('hapticsToggle').getAttribute('aria-pressed'), 'false');
  textSession(p);
  click(p, 'backspace');
  assert.deepEqual(p.errors, [], 'no Vibration API means no exceptions');
});

test('vibrate returning false or throwing cannot break a press', () => {
  for (const variant of [{ vibrateFalse: true }, { vibrateThrows: true }]) {
    const p = makePage(variant);
    const ws = online(p);
    tap(p, 'OK');
    assert.equal(p.vibrations.length, 1, 'the attempt is still made');
    assert.equal(ws.of('key').length, 1, 'the button still works');
    assert.deepEqual(p.errors, [], 'no uncaught error from the Vibration API');
  }
});

test('Backspace buzzes once with an empty field, no connection and no session', () => {
  for (const [name, opts] of [
    ['empty field and lost connection', { session: true, empty: true, disconnect: true }],
    ['no active text session', { session: false }]
  ]) {
    const p = makePage();
    online(p);
    if (opts.session) textSession(p);
    if (opts.empty) p.doc.getElementById('textInput').value = '';
    if (opts.disconnect) p.Socket.instances[p.Socket.instances.length - 1].close();
    click(p, 'backspace');
    assert.deepEqual(p.vibrations, [8], name + ' must give exactly one impulse');
    assert.deepEqual(p.errors, [], name + ' produced JavaScript errors');
  }
});

test('deleting in a textarea gives one impulse', () => {
  const p = makePage();
  online(p);
  textSession(p, { multiline: true, value: 'first\nsecond' });
  click(p, 'backspace');
  assert.deepEqual(p.vibrations, [8]);
  const area = p.doc.getElementById('textArea');
  area.dispatchEvent(new p.w.KeyboardEvent('keydown', { key: 'Backspace', bubbles: true, cancelable: true }));
  assert.equal(p.vibrations.length, 2, 'a textarea keypress is a separate gesture');
});

test('keydown plus beforeinput is one deletion, not two impulses', () => {
  const p = makePage();
  online(p);
  textSession(p);
  const el = p.doc.getElementById('textInput');
  el.dispatchEvent(new p.w.KeyboardEvent('keydown', { key: 'Backspace', bubbles: true, cancelable: true }));
  const ev = new p.w.Event('beforeinput', { bubbles: true, cancelable: true });
  Object.defineProperty(ev, 'inputType', { value: 'deleteContentBackward' });
  el.dispatchEvent(ev);
  assert.equal(p.vibrations.length, 1, 'the two events describe one press');
});

test('Forget this phone gives one impulse', () => {
  const p = makePage();
  online(p);
  click(p, 'forget');
  assert.deepEqual(p.vibrations, [8]);
  assert.deepEqual(p.errors, []);
});

test('with vibration off none of the edge scenarios buzzes', () => {
  const store = {};
  store[HAPTICS_KEY] = '0';
  const scenarios = [
    p => { online(p); textSession(p); p.doc.getElementById('textInput').value = ''; click(p, 'backspace'); },
    p => { online(p); click(p, 'backspace'); },
    p => { online(p); textSession(p, { multiline: true }); click(p, 'backspace'); },
    p => { online(p); textSession(p); const el = p.doc.getElementById('textInput');
           el.dispatchEvent(new p.w.KeyboardEvent('keydown', { key: 'Backspace', bubbles: true, cancelable: true }));
           const ev = new p.w.Event('beforeinput', { bubbles: true, cancelable: true });
           Object.defineProperty(ev, 'inputType', { value: 'deleteContentBackward' });
           el.dispatchEvent(ev); },
    p => { online(p); click(p, 'forget'); },
    p => { online(p); tap(p, 'LEFT'); tap(p, 'OK', 'pointerup'); }
  ];
  for (const act of scenarios) {
    const p = makePage({ store });
    act(p);
    assert.deepEqual(p.vibrations, [], 'disabled means zero calls in every scenario');
    assert.deepEqual(p.errors, []);
  }
});

test('ordinary typing and caret movement stay silent', () => {
  const p = makePage();
  online(p);
  textSession(p, { value: '' });
  const el = p.doc.getElementById('textInput');
  for (const text of ['привет', 'hello 😀', 'mixed 123']) {
    el.value = text;
    el.dispatchEvent(new p.w.Event('input', { bubbles: true }));
  }
  el.dispatchEvent(new p.w.KeyboardEvent('keydown', { key: 'ArrowLeft', bubbles: true, cancelable: true }));
  assert.deepEqual(p.vibrations, []);
});

test('the haptics toggle stays in the header at every width and in landscape', () => {
  const p = makePage();
  const toggle = p.doc.getElementById('hapticsToggle');
  assert.ok(p.doc.querySelector('header').contains(toggle),
    'the toggle must live in the header: the footer is hidden in landscape');
  const css = fs.readFileSync(path.join(ROOT, 'style.css'), 'utf8');
  assert.ok(css.includes('minmax(0,1fr) auto auto'), 'the header must be able to shrink to 320 px');
  assert.ok(css.includes('@media (max-width: 360px)'), 'a narrow-phone rule is required');
  assert.ok(css.includes('footer { display: none; }'), 'landscape still hides the footer');
  assert.ok(css.includes('.haptic-toggle { display: inline-flex;'), 'the toggle survives landscape');
  assert.ok(css.includes(':focus-visible'), 'keyboard focus stays visible');
  assert.ok(css.includes('prefers-reduced-motion'), 'reduced-motion users keep the colour change');
});

function keyEvent(p, type, key) {
  return new p.w.KeyboardEvent(type, { key, bubbles: true, cancelable: true });
}
function deleteInputEvent(p) {
  const ev = new p.w.Event('beforeinput', { bubbles: true, cancelable: true });
  Object.defineProperty(ev, 'inputType', { value: 'deleteContentBackward' });
  return ev;
}

test('one hardware press with keydown + beforeinput + keyup buzzes exactly once', () => {
  const p = makePage();
  online(p);
  textSession(p);
  const el = p.doc.getElementById('textInput');
  el.dispatchEvent(keyEvent(p, 'keydown', 'Backspace'));
  el.dispatchEvent(deleteInputEvent(p));
  el.dispatchEvent(keyEvent(p, 'keyup', 'Backspace'));
  assert.equal(p.vibrations.length, 1, 'two browser events describe one finger press');
});

test('two fast separate hardware deletions buzz twice', () => {
  const p = makePage();
  online(p);
  textSession(p);
  const el = p.doc.getElementById('textInput');
  for (let i = 0; i < 2; i++) {
    el.dispatchEvent(keyEvent(p, 'keydown', 'Backspace'));
    el.dispatchEvent(keyEvent(p, 'keyup', 'Backspace'));
  }
  assert.equal(p.vibrations.length, 2, 'the 120 ms window would have swallowed the second press');
});

test('two sequential beforeinput events without keydown buzz twice', () => {
  const p = makePage();
  online(p);
  textSession(p);
  const el = p.doc.getElementById('textInput');
  el.dispatchEvent(deleteInputEvent(p));
  el.dispatchEvent(deleteInputEvent(p));
  assert.equal(p.vibrations.length, 2, 'virtual keyboards send beforeinput on every press');
});

test('switching between virtual and hardware keyboards loses no deletion', () => {
  const p = makePage();
  online(p);
  textSession(p);
  const el = p.doc.getElementById('textInput');
  el.dispatchEvent(deleteInputEvent(p));                         // virtual
  el.dispatchEvent(keyEvent(p, 'keydown', 'Backspace'));         // hardware, same gesture pairing
  el.dispatchEvent(deleteInputEvent(p));
  el.dispatchEvent(keyEvent(p, 'keyup', 'Backspace'));
  el.dispatchEvent(deleteInputEvent(p));                         // virtual again
  assert.equal(p.vibrations.length, 3, 'each independent deletion gets one impulse');
  assert.deepEqual(p.errors, []);
});
