package tv.puregrid.launcher.remote;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.HashSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoWSD;
import fi.iki.elonen.NanoHTTPD.Response.Status;
import fi.iki.elonen.NanoWSD.WebSocketFrame.CloseCode;
import fi.iki.elonen.NanoWSD.WebSocketFrame.OpCode;

/**
 * The remote server inside the launcher: one port that serves the remote page over HTTP and
 * carries the phone's commands over WebSocket. Everything the phone needs comes from here — no
 * other server, no cloud, no domain (docs/phone-remote.md).
 *
 * Threading: the HTTP/WebSocket library calls {@link #serveHttp} and the {@link Client} callbacks
 * on its own connection threads; nothing here touches the UI. The {@link Sink} is where the
 * commands leave this class, and the TV-side implementation is responsible for the main thread.
 * {@link Events} are called from connection threads too, and the TV side posts them forward.
 *
 * The wire format is JSON text frames. Phone to TV: {@code auth}, {@code pair}, {@code key},
 * {@code text}, {@code ping}. TV to phone: {@code ready}, {@code pair_wait}, {@code paired},
 * {@code pair_denied}, {@code text}, {@code pong}, {@code denied}, {@code error}.
 */
final class RemoteControlServer extends NanoWSD {
    /** One fixed port: a saved home-screen shortcut points at it. No silent port hopping. */
    static final int PREFERRED_PORT = 8765;
    /** Longest message accepted from a phone; the remote's messages are a few hundred bytes. */
    static final int MAX_MESSAGE_CHARS = 16 * 1024;
    /** Longest text sent to a text field at once. */
    static final int MAX_TEXT_CHARS = 4096;
    /** A connection must introduce itself (auth or pair) within this time. */
    static final long INTRODUCE_TIMEOUT_MS = 8_000L;
    /** Heartbeat interval and how long a silent connection is kept. */
    static final long HEARTBEAT_MS = 10_000L;
    static final long SILENT_LIMIT_MS = 45_000L;
    /** A phone and at most a few more: no TV should accept an unbounded number of sockets. */
    static final int MAX_CLIENTS = 12;

    /** Where the commands go. Each call returns whether it acted on the TV. */
    interface Sink {
        /** A launcher key: navigation, OK, Menu, Search — or Back/Home while the launcher is in front. */
        boolean launcherKey(RemoteCommand command, boolean repeat);

        /** A key that works while another app is in front: volume, and Home/Back when the TV allows. */
        boolean systemKey(RemoteCommand command);

        /** A held button was released: the launcher sends the matching ACTION_UP. */
        default void launcherKeyUp(RemoteCommand command) { }

        /** Text for the focused field: {@code compose}, {@code commit}, {@code delete} (with a count), {@code cancel}. */
        boolean text(String operation, String value, int count);
    }

    /** The remote page's files, kept inside the APK. */
    interface Assets {
        /** The file's bytes, or null when there is no such file. */
        byte[] load(String path);
    }

    /** What the TV screen wants to know about; called from connection threads. */
    interface Events {
        /** A phone scanned the QR code and waits for the owner's answer. */
        void pairingRequested(RemotePairingManager.Pending pending);

        /** The request was answered, refused, or the phone stopped waiting. */
        void pairingResolved(String pendingId, boolean approved);

        /** The number of trusted phones connected right now changed. */
        void clientsChanged(int trusted);

        /** The QR's one-time token changed: repaint it on the TV immediately. */
        void qrChanged();

        /** One diagnostic line, {@code adb logcat -s PureGridRemote}. */
        void log(String line);
    }

    private final String tvName;
    /** The stable local-network name, used in /api/info and when moving the saved phone over. */
    private final String hostName;
    private final RemoteMigration migration;
    /** Injected in tests so a two-minute TTL expires without waiting two minutes. */
    private final LongSupplier clock;
    private final Assets assets;
    private final Sink sink;
    private final Events events;
    private final RemoteDeviceStore devices;
    private final RemotePairingManager pairing;
    private final RemoteFailureLimiter limiter = new RemoteFailureLimiter();
    private final ScheduledThreadPoolExecutor timer;
    /** Dedicated writer pool: sends never wait on the heartbeat and a slow reader never blocks
     *  broadcasts, pairing timeouts or pings for every other client. */
    private final ExecutorService writer = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "puregrid-remote-writer");
        t.setDaemon(true);
        return t;
    });
    private final Set<Client> clients = new CopyOnWriteArraySet<>();
    private final Map<String, byte[]> fileCache = new ConcurrentHashMap<>();
    private volatile RemoteTextState textState;
    private volatile boolean stopped;
    /** Serialises approve / deny / disconnect so the same pending request cannot be used twice. */
    private final Object pairingLock = new Object();

    /** Package-visible so the JVM tests can start one on an ephemeral port. */
    RemoteControlServer(int port, String tvName, String hostName, Assets assets, Sink sink,
                        Events events, RemoteDeviceStore devices, RemotePairingManager pairing) {
        this(port, tvName, hostName, assets, sink, events, devices, pairing, System::currentTimeMillis);
    }

    RemoteControlServer(int port, String tvName, String hostName, Assets assets, Sink sink,
                        Events events, RemoteDeviceStore devices, RemotePairingManager pairing,
                        LongSupplier clock) {
        super(port);
        this.tvName = tvName;
        this.hostName = hostName;
        this.migration = new RemoteMigration(new java.security.SecureRandom(), System::currentTimeMillis);
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.assets = assets;
        this.sink = sink;
        this.events = events;
        this.devices = devices;
        this.pairing = pairing;
        AtomicInteger n = new AtomicInteger();
        timer = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "puregrid-remote-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * Starts the server on the preferred port, or the next free one after it. The port it took
     * is {@link #getListeningPort()}; the QR code and the address on the TV screen follow it.
     */
    static RemoteControlServer start(String tvName, String hostName, Assets assets, Sink sink,
                                     Events events, RemoteDeviceStore devices,
                                     RemotePairingManager pairing) throws IOException {
        RemoteControlServer server = new RemoteControlServer(PREFERRED_PORT, tvName, hostName,
                assets, sink, events, devices, pairing);
        try {
            server.start(0, true);
            server.timer.scheduleWithFixedDelay(server::heartbeat, HEARTBEAT_MS, HEARTBEAT_MS,
                    TimeUnit.MILLISECONDS);
            return server;
        } catch (IOException e) {
            server.timer.shutdownNow();
            throw new IOException("port " + PREFERRED_PORT + " is unavailable: " + e.getMessage(), e);
        }
    }

    /** Stops the server and closes every phone connection. */
    void stopAll() {
        if (stopped) return;
        stopped = true;
        // Queue the closes behind any frames still waiting to go out, then let the worker drain
        // them before it dies: shutdownNow() first would drop both the frames and the closes.
        for (Client c : new ArrayList<>(clients)) c.closeQuietly();
        timer.shutdown();
        writer.shutdown();
        try {
            timer.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS);
            writer.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            timer.shutdownNow();
            writer.shutdownNow();
        }
        stop();
    }

    /** The phones waiting for the owner's answer, oldest first. */
    List<RemotePairingManager.Pending> pendingPairings() {
        return pairing.pending();
    }

    /** A new one-time token for the QR code; the screen calls this when the code is refreshed. */
    String newPairingToken() {
        return pairing.newToken();
    }

    /**
     * The owner allowed the phone. Its long-lived secret is sent on the phone's connection, and
     * the token in the QR code is replaced so the same code cannot admit a second phone.
     */
    boolean approvePairing(String pendingId) {
        synchronized (pairingLock) {
            return completePairingLocked(pendingId, "", true);
        }
    }

    /** The owner refused the phone, or the request timed out / the phone left. */
    void denyPairing(String pendingId, String reason) {
        synchronized (pairingLock) {
            completePairingLocked(pendingId, reason, false);
        }
    }

    /**
     * The only way a pairing request ends. Takes the pending row once, decides from the current
     * socket state, notifies or closes the phone, rotates the QR token and tells the TV UI.
     * Called with {@link #pairingLock} held, so approve / timeout / disconnect cannot interleave.
     */
    private boolean completePairingLocked(String pendingId, String reason, boolean approved) {
        RemotePairingManager.Pending pending = pairing.removePending(pendingId);
        if (pending == null) return false;   // already completed by another path
        Client client = waitingFor(pendingId);
        boolean hasClient = client != null && !client.closing && client.isOpen()
                && pendingId.equals(client.pendingId);
        boolean issued = false;
        if (approved && hasClient) {
            RemoteDeviceStore.Issued secret = devices.issue(pending.name, clock.getAsLong());
            JSONObject m = new JSONObject();
            try {
                m.put("t", "paired");
                m.put("name", tvName);
                m.put("host", hostName);
                m.put("id", secret.device.id);
                m.put("secret", secret.secret);
            } catch (JSONException ignored) {
            }
            client.sendQuietly(m.toString());
            adoptDevice(client, secret.device.id);
            client.pendingId = null;
            events.log("paired " + secret.device.id + " (" + secret.device.name + ") from " + pending.ip);
            issued = true;
        } else if (client != null && !"disconnect".equals(reason)) {
            // Timeout and refusal both reach the phone as pair_denied with the real reason.
            client.sendQuietly(json("t", "pair_denied", "reason",
                    approved ? "gone" : reason));
            client.closeQuietly();
        }
        // Any ending of a request kills the QR code, including an approval racing a disconnect.
        pairing.newToken();
        events.pairingResolved(pendingId, issued);
        events.qrChanged();
        int trusted = trustedCount();
        events.clientsChanged(trusted);
        broadcastPhoneCount(trusted);
        return issued;
    }

    /** One phone, one live control channel: used by auth and by origin migration alike. */
    private void adoptDevice(Client client, String deviceId) {
        client.deviceId = deviceId;
        for (Client other : clients) {
            if (other != client && deviceId.equals(other.deviceId)) other.closeQuietly();
        }
        devices.seen(deviceId, System.currentTimeMillis());
    }

    /** Ends every connection of a revoked phone; its secret stops working from here on. */
    void kick(String deviceId) {
        for (Client c : clients) {
            if (deviceId.equals(c.deviceId)) c.closeQuietly();
        }
    }

    /** Tells every connected phone which text field has the focus (null: none has). */
    void publishTextState(RemoteTextState state) {
        publishTextState(state, false);
    }

    /** A change inside the same field: the phone learns the new hint/text without re-entering
     *  the text mode. */
    void publishTextState(RemoteTextState state, boolean updated) {
        RemoteTextState previous = textState;
        textState = state;
        String message;
        if (state == null) {
            message = json("t", "text", "state", "ended",
                    "sessionId", previous == null ? "" : previous.sessionId);
        } else {
            JSONObject o = state.toJson();
            try {
                o.put("t", "text");
                if (updated) o.put("state", "updated");
            } catch (JSONException ignored) {
            }
            message = o.toString();
        }
        for (Client c : clients) {
            if (c.deviceId != null) c.sendQuietly(message);
        }
    }

    /** How many trusted phones are connected right now. */
    int trustedCount() {
        return trustedIds().size();
    }

    /** Tells the phones how many devices are in control at once (an informational policy hint). */
    void broadcastPhoneCount(int count) {
        String message = json("t", "phones", "count", count);
        for (Client c : clients) {
            if (c.deviceId != null) c.sendQuietly(message);
        }
    }

    /** The ids of the trusted phones connected right now. */
    Set<String> trustedIds() {
        Set<String> out = new HashSet<>();
        for (Client c : clients) {
            if (c.deviceId != null) out.add(c.deviceId);
        }
        return out;
    }


    private Client waitingFor(String pendingId) {
        for (Client c : clients) {
            if (pendingId.equals(c.pendingId)) return c;
        }
        return null;
    }

    void heartbeat() {
        // Socket liveness uses real time: a test clock jump for pairing TTL must not look like a
        // phone going silent. Pairing expiry is decided by the pairing manager's own clock.
        long now = System.currentTimeMillis();
        for (Client c : new ArrayList<>(clients)) {
            try {
                if (now - c.lastSeen > SILENT_LIMIT_MS) {
                    c.closeQuietly();
                } else if (c.isOpen()) {
                    c.ping("hb".getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException | RuntimeException e) {
                c.closeQuietly();
            }
        }
        // The snapshot leaves each request in the queue; the completion path removes it once.
        synchronized (pairingLock) {
            for (RemotePairingManager.Pending p : pairing.takeExpired()) {
                completePairingLocked(p.id, "timeout", false);
            }
        }
    }

    private static String json(Object... pairs) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i + 1 < pairs.length; i += 2) o.put(String.valueOf(pairs[i]), pairs[i + 1]);
        } catch (JSONException ignored) {
        }
        return o.toString();
    }

    // ---- HTTP: the remote page ------------------------------------------------------------------

    @Override
    protected Response serveHttp(IHTTPSession session) {
        String uri = session.getUri();
        Method method = session.getMethod();
        Response r = "/api/info".equals(uri) && method != Method.POST
                ? info()
                : serveFile(uri, method);
        // Safari (notably iOS) may keep serving an older app.js after a launcher update even with
        // no-cache when there are no validators. These pages are tiny and local-only: never store
        // them, so a freshly opened remote always loads the assets from the current APK.
        r.addHeader("Cache-Control", "no-store, no-cache, must-revalidate");
        r.addHeader("Pragma", "no-cache");
        r.addHeader("Expires", "0");
        r.addHeader("X-Content-Type-Options", "nosniff");
        r.addHeader("X-Frame-Options", "DENY");
        r.addHeader("Referrer-Policy", "no-referrer");
        r.addHeader("Content-Security-Policy",
                "default-src 'self'; img-src 'self' data:; style-src 'self'; connect-src 'self' ws: wss:;"
                        + " base-uri 'none'; form-action 'none'; frame-ancestors 'none'");
        return r;
    }

    /** What a browser needs to recognise a PureGrid TV at this address. Nothing secret here. */
    private Response info() {
        return NanoHTTPD.newFixedLengthResponse(Status.OK, "application/json",
                json("app", "puregrid-remote", "version", 1, "name", tvName,
                        "host", hostName, "port", getListeningPort()));
    }

    private Response serveFile(String uri, Method method) {
        if (method != Method.GET && method != Method.HEAD) {
            return NanoHTTPD.newFixedLengthResponse(Status.METHOD_NOT_ALLOWED, MIME_PLAINTEXT, "");
        }
        String path = uri == null || uri.equals("/") || uri.isEmpty() ? "index.html" : uri.substring(1);
        int query = path.indexOf('?');
        if (query >= 0) path = path.substring(0, query);
        if (!safePath(path)) return NanoHTTPD.newFixedLengthResponse(Status.FORBIDDEN, MIME_PLAINTEXT, "");
        byte[] data;
        try {
            data = fileCache.computeIfAbsent(path, assets::load);
        } catch (RuntimeException e) {
            return NanoHTTPD.newFixedLengthResponse(Status.INTERNAL_ERROR, MIME_PLAINTEXT, "");
        }
        if (data == null) {
            fileCache.remove(path);
            return NanoHTTPD.newFixedLengthResponse(Status.NOT_FOUND, MIME_PLAINTEXT, "Not found");
        }
        Response r = NanoHTTPD.newFixedLengthResponse(Status.OK,
                NanoHTTPD.getMimeTypeForFile(path), new ByteArrayInputStream(data), data.length);
        if (method == Method.HEAD) r.setData(null);
        return r;
    }

    /**
     * Only plain names inside the remote's folder: no parent folder, no dot files, no separators
     * other than {@code /}, so a request can never read outside the page's own files.
     */
    static boolean safePath(String path) {
        if (path == null || path.isEmpty() || path.length() > 120 || path.startsWith("/")) return false;
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '-' || c == '_' || c == '/';
            if (!ok) return false;
        }
        for (String part : path.split("/")) {
            if (part.isEmpty() || part.startsWith(".")) return false;
        }
        return true;
    }

    // ---- WebSocket: the phone -------------------------------------------------------------------

    @Override
    protected NanoWSD.WebSocket openWebSocket(IHTTPSession handshake) {
        return new Client(handshake);
    }

    /** One phone connection: untrusted until it signs in with its secret or pairs. */
    private final class Client extends NanoWSD.WebSocket {
        /** The trusted phone behind this connection; null until it signed in or paired. */
        volatile String deviceId;
        /** The pairing request this connection waits for, if any. */
        volatile String pendingId;
        /** Set as soon as this side starts closing, before the socket actually goes away. */
        volatile boolean closing;
        volatile long lastSeen = System.currentTimeMillis();
        private final String ip;
        private final RemoteGuard guard = new RemoteGuard();
        /** Repeatable keys with a DOWN already sent and no UP yet; released on keyup or disconnect. */
        private final Set<RemoteCommand> heldKeys = new java.util.concurrent.CopyOnWriteArraySet<>();
        private java.util.concurrent.ScheduledFuture<?> introduceTimeout;

        Client(IHTTPSession handshake) {
            super(handshake);
            String address = handshake.getRemoteIpAddress();
            ip = address == null ? "?" : address;
        }

        @Override
        protected void onOpen() {
            if (clients.size() >= MAX_CLIENTS) {
                events.log("too many connections, refused " + ip);
                closeQuietly();
                return;
            }
            clients.add(this);
            introduceTimeout = timer.schedule(() -> {
                if (deviceId == null && pendingId == null) {
                    sendQuietly(json("t", "denied", "code", "not_introduced"));
                    closeQuietly();
                }
            }, INTRODUCE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            events.log("connection from " + ip);
        }

        @Override
        protected void onClose(NanoWSD.WebSocketFrame.CloseCode code, String reason, boolean remote) {
            closing = true;
            if (introduceTimeout != null) introduceTimeout.cancel(false);
            if (!clients.remove(this)) return;
            synchronized (pairingLock) {
                if (pendingId != null) completePairingLocked(pendingId, "disconnect", false);
            }
            // A page can disappear mid-hold (tab switch, lost network). Finish every key so the
            // TV cannot leave a view in a key-down state after the phone is gone.
            for (RemoteCommand command : heldKeys) sink.launcherKeyUp(command);
            heldKeys.clear();
            events.log("connection closed (" + deviceId + " from " + ip + ")");
            if (deviceId != null) {
                int trusted = trustedCount();
                events.clientsChanged(trusted);
                broadcastPhoneCount(trusted);
            }
        }

        @Override
        protected void onMessage(NanoWSD.WebSocketFrame frame) {
            if (frame.getOpCode() != OpCode.Text) {
                sendQuietly(json("t", "error", "code", "text_only"));
                closeQuietly();
                return;
            }
            String text = frame.getTextPayload();
            if (text == null || text.length() > MAX_MESSAGE_CHARS) {
                closeQuietly();
                return;
            }
            try {
                handle(text);
            } catch (JSONException | RuntimeException e) {
                // A message the server cannot read ends the connection, never the server.
                events.log("bad message from " + ip + ": " + e);
                closeQuietly();
            }
        }

        private void handle(String text) throws JSONException {
            long now = System.currentTimeMillis();
            lastSeen = now;
            JSONObject m = new JSONObject(text);
            String type = m.optString("t", "");
            boolean introducing = "auth".equals(type) || "pair".equals(type)
                    || "redeem".equals(type);
            // Before the phone is trusted, only introductions, the migration redemption and a
            // ping get through.
            if (deviceId == null && !introducing && !"ping".equals(type)) return;
            if (!guard.allowRate(now)) return;
            switch (type) {
                case "ping":
                    sendQuietly(json("t", "pong"));
                    break;
                case "auth":
                    authenticate(m);
                    break;
                case "pair":
                    pair(m);
                    break;
                case "migrate":
                    migrate();
                    break;
                case "redeem":
                    redeem(m);
                    break;
                case "key":
                    key(m);
                    break;
                case "keyup":
                    keyUp(m);
                    break;
                case "text":
                    text(m);
                    break;
                default:
                    break;
            }
        }

        private void authenticate(JSONObject m) throws JSONException {
            if (deviceId != null) return;
            String id = m.optString("id", null);
            String secret = m.optString("secret", null);
            boolean shape = RemoteCrypto.isHex(id, 16, 64) && RemoteCrypto.isHex(secret, 16, 128);
            if (shape && devices.verify(id, secret)) {
                adoptDevice(this, id);
                sendQuietly(json("t", "ready", "name", tvName, "id", id, "host", hostName));
                RemoteTextState state = textState;
                if (state != null) sendQuietly(withType(state.toJson()));
                events.log("phone " + id + " connected from " + ip);
                events.clientsChanged(trustedCount());
                return;
            }
            // A wrong secret counts against the address: a phone (or anything else) that keeps
            // guessing is closed and locked out for a while.
            limiter.strike(ip, System.currentTimeMillis());
            sendQuietly(json("t", "denied", "code", limiter.allowed(ip, System.currentTimeMillis())
                    ? "unknown_device" : "blocked"));
            closeQuietly();
        }

        private void pair(JSONObject m) throws JSONException {
            if (deviceId != null || pendingId != null) return;
            RemotePairingManager.Request request = pairing.request(m.optString("token", null),
                    m.optString("name", ""), ip);
            RemotePairingManager.Result result = request.result;
            switch (result) {
                case OK:
                    RemotePairingManager.Pending mine = request.pending;
                    pendingId = mine.id;
                    // Every waiting phone keeps its own request; each scan carries a fresh token.
                    synchronized (pairingLock) { pairing.newToken(); }
                    events.qrChanged();
                    sendQuietly(json("t", "pair_wait"));
                    events.pairingRequested(mine);
                    break;
                case BAD_TOKEN:
                    sendQuietly(json("t", "pair_denied", "reason", "token"));
                    break;
                case BLOCKED:
                    sendQuietly(json("t", "pair_denied", "reason", "blocked"));
                    break;
                default:
                    sendQuietly(json("t", "pair_denied", "reason", "busy"));
                    break;
            }
            if (result != RemotePairingManager.Result.OK) closeQuietly();
        }

        /** An authenticated phone on an IP origin asks to move its saved identity to the name. */
        private void migrate() {
            if (deviceId == null) return;
            String token = migration.issue(deviceId);
            String target = "http://" + hostName + ":" + getListeningPort() + "/";
            events.log("origin migration issued for " + deviceId);
            sendQuietly(json("t", "migration_token", "token", token, "target", target));
        }

        /** A phone on the stable-name origin spends the ticket and gets a fresh secret. */
        private void redeem(JSONObject m) {
            String id = migration.redeem(m.optString("token", null));
            if (id == null || !devices.has(id)) {
                sendQuietly(json("t", "denied", "code", "bad_migration"));
                closeQuietly();
                return;
            }
            String secret = devices.rotateSecret(id);
            adoptDevice(this, id);
            sendQuietly(json("t", "redeemed", "id", id, "secret", secret, "name", tvName));
            RemoteTextState state = textState;
            if (state != null) sendQuietly(withType(state.toJson()));
            int trusted = trustedCount();
            events.clientsChanged(trusted);
            broadcastPhoneCount(trusted);
        }

        private void key(JSONObject m) throws JSONException {
            RemoteCommand command = RemoteCommand.parse(m.optString("k", null));
            if (command == null) {
                sendQuietly(json("t", "error", "code", "bad_command"));
                return;
            }
            Long seq = number(m, "s");
            if (!guard.acceptSequence(seq)) return;
            boolean repeat = m.optBoolean("r", false) && command.canRepeat();
            if (repeat) heldKeys.add(command);
            boolean acted = command.launcherKey()
                    ? sink.launcherKey(command, repeat)
                    : sink.systemKey(command);
            if (!acted) sendQuietly(json("t", "error", "code", "unavailable", "k", command.name()));
        }

        /** The finger left a held button: finish the key before any other command is dispatched. */
        private void keyUp(JSONObject m) throws JSONException {
            RemoteCommand command = RemoteCommand.parse(m.optString("k", null));
            if (command == null || !command.canRepeat()) return;
            Long seq = number(m, "s");
            if (!guard.acceptSequence(seq)) return;
            if (!heldKeys.remove(command)) return;   // no DOWN to finish
            sink.launcherKeyUp(command);
        }

        private void text(JSONObject m) throws JSONException {
            String op = m.optString("op", null);
            if (op == null) return;
            Long seq = number(m, "s");
            if (!guard.acceptSequence(seq)) return;
            String value = m.optString("v", "");
            if (value.length() > MAX_TEXT_CHARS) value = value.substring(0, MAX_TEXT_CHARS);
            int count = 1;
            if (m.has("n") && m.get("n") instanceof Number) {
                count = Math.max(1, Math.min(64, ((Number) m.get("n")).intValue()));
            }
            boolean acted;
            switch (op) {
                case "compose":
                    acted = sink.text("compose", value, 0);
                    break;
                case "commit":
                    acted = sink.text("commit", value, 0);
                    break;
                case "delete":
                    acted = sink.text("delete", "", count);
                    break;
                case "cancel":
                    acted = sink.text("cancel", "", 0);
                    break;
                default:
                    return;
            }
            if (!acted) sendQuietly(json("t", "error", "code", "no_text_field"));
        }

        @Override
        protected void onPong(NanoWSD.WebSocketFrame pong) {
            lastSeen = System.currentTimeMillis();
        }

        @Override
        protected void onException(IOException exception) {
            closeQuietly();
        }

        void sendQuietly(String message) {
            // A socket write straight from the UI thread (approvePairing, publishTextState) throws
            // NetworkOnMainThreadException on Android and the frame is silently lost. Every write
            // goes through the server's own worker instead; the single thread keeps frame order.
            try {
                writer.execute(() -> writeQuietly(message));
            } catch (java.util.concurrent.RejectedExecutionException e) {
                // The server was stopped before the queued frame could be written.
            }
        }

        private void writeQuietly(String message) {
            try {
                if (isOpen()) send(message);
            } catch (IOException | RuntimeException e) {
                closeQuietly();
            }
        }

        /**
         * Closes the connection and forgets it; safe from any thread and safe to repeat.
         * The close is queued on the same single worker as the writes, behind any frame the
         * caller just sent: a send-then-close pair (every {@code denied}/{@code pair_denied}
         * reply) must reach the phone before the socket goes. Closing inline raced the queued
         * write, whose {@code isOpen()} check then dropped the frame the phone was waiting for.
         */
        void closeQuietly() {
            closing = true;
            try {
                timer.execute(this::closeNow);
            } catch (java.util.concurrent.RejectedExecutionException stopped) {
                // The server is stopping and its worker is gone: close inline instead.
                closeNow();
            }
        }

        /** The actual socket close; runs on the send worker, after every queued frame. */
        private void closeNow() {
            try {
                close(CloseCode.NormalClosure, "", false);
            } catch (IOException | RuntimeException ignored) {
                // Already gone: onClose has cleaned up, or will.
            }
        }
    }

    private static String withType(JSONObject o) {
        try {
            return new JSONObject(o.toString()).put("t", "text").toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    private static Long number(JSONObject m, String key) throws JSONException {
        Object v = m.opt(key);
        return v instanceof Number ? ((Number) v).longValue() : null;
    }
}
