/*
 * PureGrid web remote. One WebSocket to the TV inside the APK: no CDN, no account, no cloud.
 * The phone's identity is a random id+secret kept in memory for the running session and saved
 * best effort for the origin: localStorage first, IndexedDB as the fallback. Opening the saved
 * home-screen shortcut later sends them again, so the QR code is needed only once. A failed save
 * never stands between the confirmed pairing and the working remote: iOS Safari private mode can
 * throw on setItem, so the credentials stay in memory and the session keeps working.
 *
 * A browser binds localStorage to an origin, so a phone that first opened the numeric IP cannot
 * use its saved secret at the stable .local name. When that happens the phone asks the TV for a
 * minute-long single-use migration ticket and redeems it on the new origin for a rotated secret.
 */
(function () {
  'use strict';

  // Test/config hook: jsdom drives short TTLs and an explicit reachability probe result.
  var cfg = window.PureGridRemoteConfig || {};
  var PENDING_TTL_MS = cfg.pendingTtlMs || 120000;
  // Test-build diagnostics: event names only, never secrets or tokens.
  var diagOn = !!cfg.debug || /(?:^|[?&])debug=1/.test(location.search);
  var diagEvents = [];
  window.PureGridRemoteDiag = { events: diagEvents };

  var ru = /^ru\b/i.test(navigator.language || '');
  var T = ru ? {
    connecting: 'Подключение…', online: 'Подключено', offline: 'Нет соединения',
    reconnecting: 'Восстановление…', pairing: 'Сопряжение…', confirm: 'Подтвердите на телевизоре',
    needPair: 'Отсканируйте QR-код на телевизоре',
    pairTitle: 'Подключение к телевизору',
    pairHelp: 'Отсканируйте QR-код в настройках PureGrid на телевизоре: «Настройки → Управление с телефона». Если ключ уже показан, подтвердите подключение на экране телевизора.',
    pairWait: 'Телефон найден. Разрешите подключение на экране телевизора.',
    badToken: 'Этот QR-код больше не действует. Отсканируйте новый код на телевизоре.',
    noScreen: 'Откройте на телевизоре «Настройки → Управление с телефона» и отсканируйте QR-код.',
    busy: 'Слишком много телефонов ждут подтверждения. Повторите чуть позже.',
    denied: 'Подключение отклонено на телевизоре.',
    timeout: 'Никто не подтвердил подключение на телевизоре.',
    revoked: 'Телевизор отозвал доступ. Отсканируйте новый QR-код.',
    unavailable: 'Эта кнопка недоступна, пока на телевизоре открыто другое приложение.',
    noField: 'Сейчас ни одно текстовое поле не ожидает ввода.',
    typeHere: 'Печатайте здесь…', startTyping: 'Начать ввод', enter: 'Enter',
    search: 'Найти', done: 'Готово', go: 'Перейти', next: 'Далее', send: 'Отправить',
    close: 'Закрыть', newline: 'Новая строка',
    textNote: 'Клавиатура телефона открывается по нажатию на поле или кнопку «Начать ввод».',
    onlineHint: 'Управление по локальной сети · интернет не нужен',
    lost: 'Соединение потеряно. Черновик сохранён, восстанавливаем…',
    forgot: 'Телефон забыт. Отсканируйте QR-код на телевизоре.',
    saveProblem: 'Браузер не разрешил сохранить ключ. Разрешите хранение данных для этого сайта.',
    sessionOnly: 'Телефон подключён, но браузер не сохранил ключ: для следующего подключения может понадобиться новый QR-код.',
    unreachable: 'Постоянное имя телевизора недоступно с этого телефона. Используйте числовой адрес.',
    multiplePhones: 'Подключено несколько телефонов. Команды выполняются в порядке поступления.',
    migration: 'Переносим сохранённый телефон на постоянный адрес телевизора…',
    migrationBad: 'Код переноса не подошёл или устарел. Отсканируйте QR-код на телевизоре.',
    haptics: 'Вибрация', hapticsOn: 'Включена', hapticsOff: 'Выключена',
    hapticsUnsupported: 'Вибрация не поддерживается этим браузером'
  } : {
    connecting: 'Connecting…', online: 'Connected', offline: 'Disconnected',
    reconnecting: 'Reconnecting…', pairing: 'Pairing…', confirm: 'Confirm on TV',
    needPair: 'Scan the QR code on your TV',
    pairTitle: 'Connecting to your TV',
    pairHelp: 'Scan the QR code in the PureGrid settings on your TV: Settings → Phone remote. If the request appears on the TV, allow it there.',
    pairWait: 'Your phone was found. Allow the connection on the TV screen.',
    badToken: 'That QR code is no longer valid. Scan the new one on the TV.',
    noScreen: 'Open Settings → Phone remote on the TV, then scan the QR code.',
    busy: 'Too many phones are waiting for confirmation. Try again shortly.',
    denied: 'The connection was denied on the TV.',
    timeout: 'Nobody confirmed the connection on the TV.',
    revoked: 'The TV revoked this phone. Scan a new QR code.',
    unavailable: 'That button is unavailable while another app is in front of the TV.',
    noField: 'No text field is waiting for input right now.',
    typeHere: 'Type here…', startTyping: 'Start typing', enter: 'Enter',
    search: 'Search', done: 'Done', go: 'Go', next: 'Next', send: 'Send',
    close: 'Close', newline: 'New line',
    textNote: 'Your keyboard opens by tapping the field or “Start typing”.',
    onlineHint: 'Local network only · no internet needed',
    lost: 'Connection lost. Draft kept, reconnecting…',
    forgot: 'This phone was forgotten. Scan the QR code on the TV.',
    saveProblem: 'The browser would not save the key. Allow local storage for this site.',
    sessionOnly: 'Connected, but the browser could not save the key: a new QR code may be needed next time.',
    unreachable: 'The stable TV name is not reachable from this phone. Use the numeric address instead.',
    multiplePhones: 'More than one phone is connected. Buttons are applied in arrival order.',
    migration: 'Moving the saved phone to the TV’s stable address…',
    migrationBad: 'The migration code expired or was already used. Scan the QR code on the TV.',
    haptics: 'Vibration', hapticsOn: 'On', hapticsOff: 'Off',
    hapticsUnsupported: 'Vibration is not supported by this browser'
  };

  var $ = function (id) { return document.getElementById(id); };
  var STORE = 'puregrid.remote.device';
  var PREFERRED = 'puregrid.remote.preferred';
  var MIGRATION_TRIED = 'puregrid.remote.migrated';
  var IDB_NAME = 'puregrid-remote';
  var IDB_STORE = 'kv';
  var IDB_KEY = 'device';
  var IDB_TIMEOUT_MS = 4000;
  var params = new URL(location.href).searchParams;
  var pairToken = params.get('pair');
  var migrationToken = params.get('migrate');
  /* Live credentials: memory is the source of truth for this session; persistent stores are only
     for the next visit (see the storage section below). */
  var creds = readCreds();
  var advertisedHost = '';
  var advertisedPort = 0;
  var socket = null;
  var connecting = false;
  var seq = 0;
  var backoff = 1000;
  var reconnectTimer = null;
  var handshakeTimer = null;
  var pendingTimer = null;
  var migrating = false;
  var sessionPendingConfirm = false;
  var staleEchoes = [];
  var lastDeletedUnits = 1;
  /**
   * Set by a keydown Backspace and consumed by the matching beforeinput (or cleared on keyup).
   * Unlike a time window this cannot swallow a second, genuinely separate deletion.
   */
  var backspaceFromKeydown = false;
  var phonesNoticeShown = false;
  var stopAuto = false;
  var online = false;
  /* Text sessions: one id per field focus. A draft belongs to exactly one session. */
  var sessionId = '';
  var fieldMeta = null;
  var drafts = {};
  var composeTimer = null;
  var lastComposed = null;
  var noticeTimer = null;
  var holdDelay = null;
  var holdRepeat = null;
  var holdKey = '';

  /* ---- credentials persistence ---------------------------------------------------------------------------
     Memory is always the live source; persistent stores only serve the next visit. localStorage is
     the primary store, IndexedDB the fallback. A write counts as done only when it can be read
     back: iOS Safari private mode could throw on setItem or silently drop written values. Every
     failure path below keeps the current connection and the WebSocket reconnection unchanged. */

  function validId(id) { return /^[0-9a-f]{16,64}$/.test(String(id || '')); }
  function validSecret(secret) { return /^[0-9a-f]{16,128}$/.test(String(secret || '')); }

  function readCreds() {
    try {
      var value = JSON.parse(localStorage.getItem(STORE) || 'null');
      return value && validId(value.id) && validSecret(value.secret) ? value : null;
    } catch (e) { return null; }
  }

  /** localStorage write; it counts only when the value reads back intact. */
  function lsWriteCreds(credentials) {
    try {
      localStorage.setItem(STORE, JSON.stringify(credentials));
      var back = JSON.parse(localStorage.getItem(STORE) || 'null');
      if (back && back.id === credentials.id && back.secret === credentials.secret) {
        diag('ls_write_ok');
        return true;
      }
      diag('ls_write_fail');
      return false;
    } catch (e) { diag('ls_write_fail'); return false; }
  }

  /* IndexedDB may be absent, blocked or slow in Safari; every outcome is a plain boolean, never a
     thrown error, and each request is bounded by a timer so nothing hangs silently. */
  function idbOpen() {
    return new Promise(function (resolve, reject) {
      var api = window.indexedDB;
      if (!api || !api.open) { reject(new Error('no indexeddb')); return; }
      var settled = false;
      var guard = setTimeout(function () {
        if (settled) return;
        settled = true;
        reject(new Error('timeout'));
      }, IDB_TIMEOUT_MS);
      var request;
      try { request = api.open(IDB_NAME, 1); }
      catch (e) { settled = true; clearTimeout(guard); reject(e); return; }
      request.onupgradeneeded = function () {
        try { request.result.createObjectStore(IDB_STORE); } catch (e) { /* store exists */ }
      };
      request.onsuccess = function () {
        if (settled) { try { request.result.close(); } catch (e) { /* too late */ } return; }
        settled = true;
        clearTimeout(guard);
        resolve(request.result);
      };
      request.onerror = function () {
        if (settled) return;
        settled = true;
        clearTimeout(guard);
        reject(request.error || new Error('open failed'));
      };
      request.onblocked = function () {
        if (settled) return;
        settled = true;
        clearTimeout(guard);
        reject(new Error('blocked'));
      };
    });
  }

  function idbRun(mode, withStore) {
    return idbOpen().then(function (db) {
      return new Promise(function (resolve, reject) {
        var done = false;
        var guard = setTimeout(function () {
          if (done) return;
          done = true;
          try { db.close(); } catch (e) { /* already closed */ }
          reject(new Error('timeout'));
        }, IDB_TIMEOUT_MS);
        var request;
        try { request = withStore(db.transaction(IDB_STORE, mode).objectStore(IDB_STORE)); }
        catch (e) {
          done = true;
          clearTimeout(guard);
          try { db.close(); } catch (e2) { /* already closed */ }
          reject(e);
          return;
        }
        request.onsuccess = function () {
          if (done) return;
          done = true;
          clearTimeout(guard);
          try { db.close(); } catch (e) { /* already closed */ }
          resolve(request.result);
        };
        request.onerror = function () {
          if (done) return;
          done = true;
          clearTimeout(guard);
          try { db.close(); } catch (e) { /* already closed */ }
          reject(request.error || new Error('request failed'));
        };
      });
    });
  }

  function idbWriteCreds(credentials) {
    return idbRun('readwrite', function (store) { return store.put(credentials, IDB_KEY); })
      .then(function () { diag('idb_write_ok'); return true; },
            function () { diag('idb_write_fail'); return false; });
  }

  function idbReadCreds() {
    return idbRun('readonly', function (store) { return store.get(IDB_KEY); })
      .then(function (value) {
        return value && validId(value.id) && validSecret(value.secret) ? value : null;
      }, function () { return null; });
  }

  function idbClearCreds() {
    return idbRun('readwrite', function (store) { return store['delete'](IDB_KEY); })
      .then(function () { /* cleared, or nothing to clear */ },
            function () { /* best effort */ });
  }

  /** Best-effort persistence: reports the outcome, never throws, never blocks the connection. */
  function persistCreds(credentials, onDone) {
    if (lsWriteCreds(credentials)) { if (onDone) onDone(true); return; }
    idbWriteCreds(credentials).then(function (ok) { if (onDone) onDone(ok); },
                                    function () { if (onDone) onDone(false); });
  }

  function clearStoredCreds() {
    try { localStorage.removeItem(STORE); } catch (e) { /* nothing to remove */ }
    idbClearCreds();
  }

  /** Saved credentials for this visit: localStorage first, IndexedDB as the fallback. */
  function loadStoredCreds(onLoaded) {
    var local = readCreds();
    if (local) { onLoaded(local); return; }
    idbReadCreds().then(function (value) { onLoaded(value || null); },
                        function () { onLoaded(null); });
  }

  function forget() {
    clearStoredCreds();
    try {
      localStorage.removeItem(PREFERRED);
      sessionStorage.removeItem(MIGRATION_TRIED);
    } catch (e) { /* nothing to remove */ }
    creds = null;
    pairToken = null;
    migrationToken = null;
    stopAuto = true;
    resetTextSession();
    drafts = {};
    staleEchoes = [];
    if (socket) socket.close();
    online = false;
    showRemote(false);
    showPair(true, T.forgot);
    status('offline', T.needPair);
  }

  function status(kind, text) {
    $('dot').className = 'dot ' + (kind === 'online' ? 'online' : kind === 'offline' ? 'offline' : '');
    $('statusText').textContent = text || T[kind] || '';
  }

  function notice(text) {
    $('notice').textContent = text;
    $('notice').classList.remove('hidden');
    clearTimeout(noticeTimer);
    noticeTimer = setTimeout(function () { $('notice').classList.add('hidden'); }, 5000);
  }

  /* Test-build diagnostics. Event names only — never secrets, tokens or field contents. Turned on
     by window.PureGridRemoteConfig.debug or ?debug=1; the events land in the console, in an
     on-page overlay and in window.PureGridRemoteDiag.events (read by the jsdom suite). */
  var diagLog = null;
  function diag(event) {
    if (!diagOn) return;
    diagEvents.push(event);
    try { if (window.console && console.info) console.info('[puregrid]', event); }
    catch (e) { /* console may be missing */ }
    try {
      if (!diagLog) {
        diagLog = document.createElement('pre');
        diagLog.id = 'diagLog';
        diagLog.setAttribute('aria-hidden', 'true');
        document.body.appendChild(diagLog);
      }
      var line = document.createElement('div');
      line.textContent = event;
      diagLog.appendChild(line);
      while (diagLog.childNodes.length > 40) diagLog.removeChild(diagLog.firstChild);
    } catch (e) { /* body may not be parsed yet */ }
  }

  function showRemote(show) {
    if (show) diag('remote_shown');
    $('remotePanel').classList.toggle('hidden', !show || !!sessionId);
    if (!show) $('textPanel').classList.add('hidden');
  }

  function showPair(show, help) {
    $('pairPanel').classList.toggle('hidden', !show);
    if (show) {
      $('pairTitle').textContent = pairToken ? T.pairTitle : T.needPair;
      $('pairHelp').textContent = help || (pairToken ? T.pairHelp : T.noScreen);
    }
  }

  function phoneName() {
    var ua = navigator.userAgent;
    if (/iPhone|iPad|iPod/.test(ua)) return 'iPhone · Safari';
    if (/Android/.test(ua)) return 'Android · ' + (/Firefox/.test(ua) ? 'Firefox' : 'Chrome');
    return /Macintosh/.test(ua) ? 'Mac · Safari' : 'Browser';
  }

  function send(message) {
    if (!socket || socket.readyState !== 1) return false;
    try {
      socket.send(JSON.stringify(message));
      return true;
    } catch (e) { return false; }
  }

  /* ---- tactile feedback ------------------------------------------------------------------------
     One local reaction for one deliberate tap. It never depends on the WebSocket: the phone is
     acknowledging the finger, not the TV. The API is best-effort — some browsers have no vibrate,
     some throw, and no browser can promise the same strength on every device. */
  var HAPTICS_KEY = 'puregrid.remote.haptics';
  var HAPTIC_MS = 8;
  var hapticsOn = readHaptics();

  function readHaptics() {
    try {
      // Only an explicit "0" turns it off: a missing or corrupted value keeps the old behaviour.
      return localStorage.getItem(HAPTICS_KEY) !== '0';
    } catch (e) { return true; }   // storage blocked: on for this session
  }

  function writeHaptics(on) {
    try { localStorage.setItem(HAPTICS_KEY, on ? '1' : '0'); }
    catch (e) { /* private mode: keep the choice in memory only */ }
  }

  function hapticSupported() {
    return !!(navigator.vibrate && typeof navigator.vibrate === 'function');
  }

  function triggerHaptic() {
    if (!hapticsOn) return;
    try {
      if (hapticSupported()) navigator.vibrate(HAPTIC_MS);
    } catch (e) { /* a browser may refuse; the controls still work */ }
  }

  function renderHaptics() {
    var button = $('hapticsToggle');
    if (!button) return;
    var text = T.haptics + ': ' + (hapticsOn ? T.hapticsOn : T.hapticsOff);
    button.textContent = text;
    button.setAttribute('aria-pressed', hapticsOn ? 'true' : 'false');
    button.setAttribute('aria-label', text);
    if (!hapticSupported()) button.title = T.hapticsUnsupported;
  }

  function clearHandshakeTimer() {
    clearTimeout(handshakeTimer);
    handshakeTimer = null;
  }

  function clearPendingTimer() {
    clearTimeout(pendingTimer);
    pendingTimer = null;
  }

  function connect() {
    if (stopAuto || socket || connecting) return;
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
    connecting = true;
    status(backoff > 1000 ? 'reconnecting' : 'connecting');
    var url = new URL(location.href);
    url.protocol = url.protocol === 'https:' ? 'wss:' : 'ws:';
    url.search = '';
    url.hash = '';
    var ws;
    try { ws = new WebSocket(url.toString()); } catch (e) { connecting = false; schedule(); return; }
    socket = ws;
    seq = 0;

    function introduce() {
      clearHandshakeTimer();
      // A handshake that never completes must not keep the phone stuck on "Connecting…".
      handshakeTimer = setTimeout(function () {
        if (!online && socket === ws) ws.close();
      }, 10000);
      if (migrationToken) {
        status('connecting', T.migration);
        send({ t: 'redeem', token: migrationToken });
      } else if (pairToken) {
        status('pairing');
        send({ t: 'pair', token: pairToken, name: phoneName() });
      } else if (creds) {
        send({ t: 'auth', id: creds.id, secret: creds.secret });
      } else {
        stopAuto = true;
        ws.close();
      }
    }

    ws.onopen = function () {
      if (socket !== ws) return;
      diag('ws_open');
      connecting = false;
      backoff = 1000;
      introduce();
    };

    ws.onmessage = function (event) {
      if (socket !== ws) return;
      var m;
      try { m = JSON.parse(event.data); } catch (e) { return; }
      switch (m.t) {
        case 'ready':
          onConnected(m.name, m.id);
          maybeMigrate();
          break;
        case 'pair_wait':
          // Waiting for the owner is not a handshake failure: drop the 10-second timer and use
          // the server's pending-request TTL instead.
          diag('pair_wait');
          clearHandshakeTimer();
          clearPendingTimer();
          pendingTimer = setTimeout(function () {
            if (!online) {
              notice(T.timeout);
              status('offline');
              if (socket === ws) socket.close();
            }
          }, PENDING_TTL_MS + 2000);
          status('confirm');
          showPair(true, T.pairWait);
          break;
        case 'paired':
          /* The phone is trusted from this moment on. Persistence is secondary to it: whether the
             key could be saved or not, the remote must open now, without a reload or a second auth.
             Nothing above may read the credentials back from storage before showing the remote. */
          diag('paired');
          if (!validId(m.id) || !validSecret(m.secret)) {
            diag('credentials_invalid');
            notice(T.badToken);
            break;
          }
          diag('credentials_validated');
          creds = { id: m.id, secret: m.secret, name: m.name || '' };
          pairToken = null;
          clearHandshakeTimer();
          clearPendingTimer();
          onConnected(m.name, m.id);
          try { history.replaceState(null, '', location.pathname); } catch (e) { /* older browser */ }
          // Keep the identity for the next visit; a storage failure must not interrupt control.
          persistCreds(creds, function (saved) { if (!saved) notice(T.sessionOnly); });
          // If the QR was the numeric fallback, move the saved identity to the stable origin.
          maybeMigrate();
          break;
        case 'migration_token':
          try {
            sessionStorage.setItem(MIGRATION_TRIED, String(Date.now()));
            location.assign(m.target + '?migrate=' + encodeURIComponent(m.token));
          } catch (e) { notice(T.migration); }
          break;
        case 'redeemed':
          diag('redeemed');
          if (!validId(m.id) || !validSecret(m.secret)) {
            diag('credentials_invalid');
            notice(T.migrationBad);
            break;
          }
          diag('credentials_validated');
          creds = { id: m.id, secret: m.secret, name: m.name || '' };
          migrationToken = null;
          try { localStorage.setItem(PREFERRED, advertisedHost); } catch (e) { /* private mode */ }
          clearHandshakeTimer();
          clearPendingTimer();
          onConnected(m.name, m.id);
          try { history.replaceState(null, '', location.pathname); } catch (e) { /* older browser */ }
          // A failed save must not break the migrated connection either.
          persistCreds(creds, function (saved) { if (!saved) notice(T.sessionOnly); });
          try { sessionStorage.removeItem(MIGRATION_TRIED); } catch (e) { /* nothing to clear */ }
          break;
        case 'pair_denied':
          var reason = m.reason || 'denied';
          notice(reason === 'token' ? T.badToken : reason === 'no_screen' ? T.noScreen
            : reason === 'busy' ? T.busy : reason === 'timeout' ? T.timeout : T.denied);
          pairToken = null;
          clearPendingTimer();
          status('offline');
          showPair(true, T.noScreen);
          stopAuto = true;
          ws.close();
          break;
        case 'denied':
          clearHandshakeTimer();
          clearPendingTimer();
          if (m.code === 'not_introduced') { ws.close(); break; }
          stopAuto = true;
          creds = null;
          clearStoredCreds();
          notice(m.code === 'bad_migration' ? T.migrationBad : T.revoked);
          status('offline');
          showPair(true, T.noScreen);
          ws.close();
          break;
        case 'text':
          onText(m);
          break;
        case 'pong':
          break;
        case 'phones':
          if (m.count > 1 && !phonesNoticeShown) {
            phonesNoticeShown = true;
            notice(T.multiplePhones);
          }
          break;
        case 'error':
          if (m.code === 'unavailable') notice(T.unavailable);
          else if (m.code === 'no_text_field') notice(T.noField);
          break;
        default:
          break;
      }
    };

    ws.onclose = function () {
      if (socket !== ws) return;
      stopHold();          // the TV ends any held key when the socket closes; drop local timers
      socket = null;
      connecting = false;
      online = false;
      clearHandshakeTimer();
      clearPendingTimer();
      if (sessionId) notice(T.lost);
      status('offline');
      if (!stopAuto) schedule();
    };

    ws.onerror = function () { try { ws.close(); } catch (e) { /* close handler runs */ } };
  }

  function onConnected(name, id) {
    diag('on_connected');
    online = true;
    stopAuto = false;
    connecting = false;
    clearHandshakeTimer();
    $('tvName').textContent = name || $('tvName').textContent;
    $('footerText').textContent = T.onlineHint;
    status('online');
    showPair(false);
    showRemote(true);
    if (sessionId) $('textPanel').classList.remove('hidden');
    // The server replays its current field state on auth/redeem. Only a state carrying the SAME
    // session id may restore a draft; a different field must not inherit it.
    sessionPendingConfirm = !!sessionId;
  }

  /** Checks the stable address from the phone before ever redirecting the page there. */
  function probeStable(target) {
    if (cfg.probeStable) return Promise.resolve(!!cfg.probeStable(target));
    if (!target) return Promise.resolve(false);
    return new Promise(function (resolve) {
      var url;
      try { url = new URL(target); } catch (e) { resolve(false); return; }
      url.protocol = url.protocol === 'https:' ? 'wss:' : 'ws:';
      url.search = '';
      url.hash = '';
      var probe;
      try { probe = new WebSocket(url.toString()); } catch (e) { resolve(false); return; }
      var done = false;
      function finish(ok) {
        if (done) return;
        done = true;
        try { probe.close(); } catch (e) { /* already closed */ }
        resolve(ok);
      }
      probe.onopen = function () { finish(true); };
      probe.onerror = function () { finish(false); };
      setTimeout(function () { finish(false); }, 2500);
    });
  }

  function maybeMigrate() {
    if (migrating || !creds || !online || !advertisedHost
        || location.hostname === advertisedHost) return;
    // Once moved, the old IP origin keeps a valid secret and needs no further redirect.
    try {
      if (localStorage.getItem(PREFERRED) === advertisedHost) return;
    } catch (e) { /* no storage: fall through to the probe */ }
    var target = 'http://' + advertisedHost + (advertisedPort ? ':' + advertisedPort : '') + '/';
    migrating = true;
    probeStable(target).then(function (reachable) {
      migrating = false;
      if (!reachable) { notice(T.unreachable); return; }   // numeric address stays fully usable
      if (!online || !creds || location.hostname === advertisedHost) return;
      send({ t: 'migrate' });
    });
  }

  function schedule() {
    if (reconnectTimer || stopAuto) return;
    reconnectTimer = setTimeout(function () {
      reconnectTimer = null;
      backoff = Math.min(15000, Math.round(backoff * 1.7));
      connect();
    }, backoff);
  }

  function press(key, repeat) {
    // One impulse for the deliberate press, even with no TV connection. Repeats are generated by
    // a timer, not by a new gesture, so they must never vibrate.
    if (!repeat) triggerHaptic();
    if (!online) return;
    send({ t: 'key', k: key, r: !!repeat, s: ++seq });
  }

  // Held direction buttons repeat at the pace of a physical remote's key repeat.
  function startHold(key, button) {
    stopHold();
    press(key, false);
    holdKey = key;
    button.classList.add('pressed');
    holdDelay = setTimeout(function () {
      holdRepeat = setInterval(function () { press(key, true); }, 95);
    }, 420);
  }

  function stopHold() {
    clearTimeout(holdDelay);
    clearInterval(holdRepeat);
    holdDelay = null;
    holdRepeat = null;
    // A held key has had ACTION_DOWN (and possibly repeats) but no ACTION_UP. Tell the TV the
    // finger left before anything else happens; the server ignores this for a plain tap. If the
    // socket is already gone, send() drops it and the TV finishes the key when it sees the close.
    if (holdKey) {
      send({ t: 'keyup', k: holdKey, s: ++seq });
      holdKey = '';
    }
    var pressed = document.querySelectorAll('.pressed');
    for (var i = 0; i < pressed.length; i++) pressed[i].classList.remove('pressed');
  }

  Array.prototype.forEach.call(document.querySelectorAll('[data-key]'), function (button) {
    var key = button.getAttribute('data-key');
    button.addEventListener('pointerdown', function (event) {
      event.preventDefault();
      if (button.getAttribute('data-repeat') === 'true') startHold(key, button);
      else { stopHold(); press(key, false); }   // a tap must end a hold on another key
    });
    button.addEventListener('pointerup', stopHold);
    button.addEventListener('pointercancel', stopHold);
    button.addEventListener('contextmenu', function (event) { event.preventDefault(); });
  });
  document.addEventListener('pointerup', stopHold);
  document.addEventListener('pointercancel', stopHold);

  // ---- text sessions ----------------------------------------------------------------------------

  function fieldElement() {
    return fieldMeta && fieldMeta.multiline ? $('textArea') : $('textInput');
  }

  function fieldValue() {
    var el = fieldElement();
    return el ? el.value : '';
  }

  function setFieldValue(value) {
    var el = fieldElement();
    if (el) el.value = value;
  }

  function resetTextSession() {
    sessionId = '';
    fieldMeta = null;
    composeTimer = null;
    lastComposed = null;
    lastDeletedUnits = 1;
    $('textPanel').classList.add('hidden');
    showRemote(true);
  }

  function onText(m) {
    if (m.state === 'ended') {
      if (m.sessionId && m.sessionId !== sessionId) return;  // an old field ending must not close the new one
      if (sessionId) delete drafts[sessionId];
      resetTextSession();
      return;
    }

    // A stale TV echo must never bring back a character the phone just deleted.
    if (m.state === 'updated' && m.value !== undefined && staleEchoes.indexOf(m.value) >= 0) {
      staleEchoes = staleEchoes.filter(function (v) { return v !== m.value; });
      return;
    }
    var sameSession = !!m.sessionId && m.sessionId === sessionId;
    if (sameSession && sessionPendingConfirm) {
      sessionPendingConfirm = false;
      if (!fieldMeta.password) {
        var draft = fieldValue();
        if (draft) {
          lastComposed = draft;
          send({ t: 'text', op: 'compose', v: draft, s: ++seq });
        }
      }
    }
    var fresh = !m.sessionId || !sameSession;
    if (fresh) {
      // Previous field's draft stays with its own session; it is never copied to a new field.
      if (sessionId && fieldMeta && !fieldMeta.password) drafts[sessionId] = fieldValue();
      sessionId = m.sessionId || '';
      fieldMeta = {
        password: !!m.password,
        multiline: !!m.multiline,
        numeric: !!m.numeric,
        action: m.action || 0,
        hint: m.hint || '',
        maxLength: m.maxLength || 0
      };
      lastComposed = null;
      lastDeletedUnits = 1;
      clearTimeout(composeTimer);
    }
    showPair(false);
    showRemote(false);
    $('textPanel').classList.remove('hidden');
    $('textInput').classList.toggle('hidden', !!fieldMeta.multiline);
    $('textArea').classList.toggle('hidden', !fieldMeta.multiline);
    $('fieldHint').textContent = fieldMeta.hint;
    $('textNote').textContent = T.textNote;
    var el = fieldElement();
    if (fresh) {
      // Reset every attribute from the previous field, including password/number/multiline and
      // the old limit: none of them may leak into the next field.
      [$('textInput'), $('textArea')].forEach(function (other) {
        other.removeAttribute('maxlength');
        other.removeAttribute('inputmode');
        other.setAttribute('autocomplete', 'off');
        other.value = '';
      });
      $('textInput').type = 'text';
      staleEchoes = [];
    }
    if (fieldMeta.multiline) {
      el.rows = 4;
    } else {
      el.type = fieldMeta.password ? 'password' : fieldMeta.numeric ? 'number' : 'text';
      if (fieldMeta.numeric) el.setAttribute('inputmode', 'numeric');
    }
    if (m.maxLength > 0) el.setAttribute('maxlength', String(m.maxLength));
    el.placeholder = fieldMeta.hint || T.typeHere;
    var label = m.action === 1 ? T.search : m.action === 2 ? T.go : m.action === 3 ? T.done
      : m.action === 4 ? T.next : m.action === 5 ? T.send : T.enter;
    $('sendText').textContent = label;

    if (fresh) {
      // Password fields never receive a value from the TV or from another field's draft.
      if (m.maxLength > 0 && !fieldMeta.password && m.value !== undefined) {
        setFieldValue(m.value.substring(0, m.maxLength));
      } else {
        setFieldValue(fieldMeta.password ? ''
          : m.value !== undefined ? m.value : (drafts[sessionId] || ''));
      }
      try { el.focus(); } catch (e) { /* iOS: the button below opens the keyboard */ }
    } else if (!fieldMeta.password && m.state === 'updated' && m.value !== undefined
               && m.value !== fieldValue()) {
      if (m.maxLength > 0) setFieldValue(m.value.substring(0, m.maxLength));
      else setFieldValue(m.value);
    }
    $('beginInput').classList.toggle('hidden', document.activeElement === el);
  }

  function flushCompose() {
    clearTimeout(composeTimer);
    if (!online || !sessionId || !fieldMeta || fieldMeta.password) return;
    var value = fieldValue();
    if (fieldMeta.maxLength > 0) value = value.substring(0, fieldMeta.maxLength);
    if (value === lastComposed) return;
    if (lastComposed !== null) {
      staleEchoes.push(lastComposed);
      if (staleEchoes.length > 4) staleEchoes.shift();
    }
    lastComposed = value;
    send({ t: 'text', op: 'compose', v: value, s: ++seq });
  }

  /** Deletes the selection, or the last Unicode code point before the caret, on the phone. */
  function deleteOnPhone() {
    var el = fieldElement();
    if (!el) return false;
    var start = el.value.length, end = el.value.length;
    try {
      if (typeof el.selectionStart === 'number') start = el.selectionStart;
      if (typeof el.selectionEnd === 'number') end = el.selectionEnd;
    } catch (e) { /* number inputs do not expose selection ranges */ }
    if (end > start) {
      el.value = el.value.substring(0, start) + el.value.substring(end);
      el.selectionStart = el.selectionEnd = start;
    } else {
      var points = Array.from(el.value);
      if (!points.length) return false;
      points.pop();
      el.value = points.join('');
      el.selectionStart = el.selectionEnd = el.value.length;
    }
    return true;
  }

  function deleteBeforeCaret(fallbackUnits) {
    // A deliberate Backspace press is acknowledged locally before anything else: an empty field,
    // a lost connection or no text session must not change the tactile response.
    triggerHaptic();
    // The phone mirrors the field: a local deletion is sent through the normal compose sync.
    if (deleteOnPhone()) {
      // An explicit backspace is a deliberate action: sync at once, not on the typing debounce.
      if (!fieldMeta.password) drafts[sessionId] = fieldValue();
      clearTimeout(composeTimer);
      flushCompose();
    } else {
      // Nothing left to delete locally: ask the TV (the remote keyboard) to delete instead.
      if (!online || !sessionId) return;
      var n = fallbackUnits || 1;
      if (lastComposed !== null) staleEchoes.push(lastComposed);
      send({ t: 'text', op: 'delete', n: n, s: ++seq });
      lastDeletedUnits = 1;   // consumed: the next backspace starts as a single UTF-16 unit
    }
  }

  function onDraftChanged() {
    if (!sessionId) return;
    var value = fieldValue();
    if (!fieldMeta.password) drafts[sessionId] = value;
    if (fieldMeta.maxLength > 0 && value.length > fieldMeta.maxLength) {
      value = value.substring(0, fieldMeta.maxLength);
      setFieldValue(value);
      drafts[sessionId] = value;
    }
    clearTimeout(composeTimer);
    composeTimer = setTimeout(flushCompose, 60);
  }

  ['textInput', 'textArea'].forEach(function (id) {
    var el = $(id);
    var previousLength = 0;
    el.addEventListener('focus', function () { previousLength = el.value.length; });
    el.addEventListener('input', function () {
      if (el.value.length < previousLength) lastDeletedUnits = previousLength - el.value.length;
      previousLength = el.value.length;
      onDraftChanged();
    });
    el.addEventListener('focus', function () { $('beginInput').classList.add('hidden'); });
    el.addEventListener('blur', function () {
      $('beginInput').classList.remove('hidden');
      backspaceFromKeydown = false;   // a lost focus must not leave a stale dedup flag
    });
    el.addEventListener('keyup', function (event) {
      if (event.key === 'Backspace') backspaceFromKeydown = false;
    });
    el.addEventListener('keydown', function (event) {
      if (event.key === 'Backspace') {
        event.preventDefault();
        backspaceFromKeydown = true;
        deleteBeforeCaret(lastDeletedUnits);
      }
      if (fieldMeta && fieldMeta.multiline && event.key === 'Enter' && !event.shiftKey) {
        // In a multiline field Enter belongs to the text (newline); the button sends the form.
        event.preventDefault();
        var start = el.selectionStart, end = el.selectionEnd;
        el.value = el.value.substring(0, start) + '\n' + el.value.substring(end);
        el.selectionStart = el.selectionEnd = start + 1;
        onDraftChanged();
      }
    });
    // Some virtual keyboards never send keydown for Backspace. Handle the deletion intent here;
    // a browser that already delivered keydown calls preventDefault there and fires no beforeinput.
    el.addEventListener('beforeinput', function (event) {
      if (event.inputType !== 'deleteContentBackward') return;
      // The keydown already performed this deletion (and prevented the native one). Consume that
      // flag only here: the next keydown sets it again, so two fast presses give two impulses.
      if (backspaceFromKeydown) { backspaceFromKeydown = false; return; }
      event.preventDefault();
      deleteBeforeCaret(lastDeletedUnits);
    });
  });

  $('beginInput').addEventListener('click', function () {
    triggerHaptic();
    var el = fieldElement();
    if (!el) return;
    el.focus();
    try { el.click(); } catch (e) { /* iOS: focus plus a direct tap is the supported route */ }
    $('beginInput').classList.add('hidden');
  });
  $('textForm').addEventListener('submit', function (event) {
    event.preventDefault();
    if (!sessionId) return;
    triggerHaptic();               // the tap is real even when the socket is down
    if (!online) return;
    clearTimeout(composeTimer);
    var value = fieldValue();
    if (fieldMeta && fieldMeta.maxLength > 0) value = value.substring(0, fieldMeta.maxLength);
    send({ t: 'text', op: 'commit', v: value, s: ++seq });
    delete drafts[sessionId];
    lastComposed = null;
    setFieldValue('');
  });
  $('backspace').addEventListener('click', function () {
    deleteBeforeCaret(lastDeletedUnits);
  });
  $('closeText').addEventListener('click', function () {
    triggerHaptic();
    send({ t: 'text', op: 'cancel', s: ++seq });
    if (sessionId) delete drafts[sessionId];
    resetTextSession();
  });
  $('forget').addEventListener('click', function () {
    triggerHaptic();
    forget();
  });

  // The setting itself is deliberate but does not buzz: changing it must never add a second impulse.
  $('hapticsToggle').addEventListener('click', function () {
    hapticsOn = !hapticsOn;
    writeHaptics(hapticsOn);
    renderHaptics();
  });
  renderHaptics();

  document.addEventListener('visibilitychange', function () {
    // The tab can be hidden while a finger is down: no pointerup will ever arrive, so the
    // repeat interval would otherwise keep sending commands forever in the background.
    if (document.hidden) { stopHold(); backspaceFromKeydown = false; }
    if (!document.hidden && !socket && !stopAuto && (pairToken || creds || migrationToken)) connect();
  });
  window.addEventListener('pagehide', stopHold);
  window.addEventListener('blur', stopHold);
  window.addEventListener('online', function () {
    if (!socket && !stopAuto && (pairToken || creds || migrationToken)) { backoff = 1000; connect(); }
  });

  // /api/info advertises the stable name. Read it without blocking the first connection.
  if (window.fetch) {
    fetch('/api/info').then(function (r) { return r.json(); }).then(function (info) {
      advertisedHost = info.host || '';
      advertisedPort = info.port || 0;
      if (info.name) $('tvName').textContent = info.name;
      // /api/info may arrive before or after 'ready': re-evaluate in both orders.
      maybeMigrate();
    }).catch(function () { /* the WebSocket still works when info is unavailable */ });
  }

  // The triedMigration flag is written by the migration flow and consumed on the next origin.
  // It is deliberately not used to suppress the first migration from a fresh numeric-IP page.

  if (migrationToken) {
    showPair(true, T.migration);
    status('connecting', T.migration);
    connect();
  } else if (pairToken) {
    showPair(true);
    status('pairing');
    connect();
  } else if (creds) {
    showPair(false);
    connect();
  } else {
    showPair(true);
    status('offline', T.needPair);
    // localStorage may hold nothing while IndexedDB still has this phone's identity (iOS private
    // mode can land here as well): restore from the fallback store without a reload or a new QR.
    loadStoredCreds(function (stored) {
      if (!stored || creds || pairToken || migrationToken || socket || connecting || stopAuto) return;
      creds = stored;
      showPair(false);
      connect();
    });
  }
})();
