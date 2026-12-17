package tv.puregrid.launcher.remote;

import org.java_websocket.client.WebSocketClient;
import org.java_websocket.drafts.Draft_6455;
import org.java_websocket.handshake.ServerHandshake;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * Starts the real embedded server on an ephemeral port and connects to it with a real WebSocket
 * client. This is the JVM part of "Stage 1": it proves the HTTP page and the command channel in
 * the APK work before the same build is tried on the TV itself.
 */
public class RemoteServerTest {
    private RemoteControlServer server;
    private static int port;
    private final Map<String, byte[]> files = new HashMap<>();
    private final RecordingSink sink = new RecordingSink();
    private final AtomicReference<RemotePairingManager.Pending> requested = new AtomicReference<>();
    private final CountDownLatch pairingLatch = new CountDownLatch(1);
    private RemotePairingManager testPairing;
    private RemoteDeviceStore testStore;
    private final long[] fakeNow = {1000};
    private final AtomicInteger resolvedCount = new AtomicInteger();
    private final AtomicInteger qrChangeCount = new AtomicInteger();

    @Before
    public void startServer() throws Exception {
        files.put("index.html", "<html>PureGrid</html>".getBytes(StandardCharsets.UTF_8));
        RemoteDeviceStore store = new RemoteDeviceStore(new RemoteDeviceStore.Storage() {
            private String saved;
            public String load() { return saved; }
            public void save(String json) { saved = json; }
        }, new SecureRandom());
        RemotePairingManager pairing = new RemotePairingManager(new SecureRandom(),
                () -> fakeNow[0], new RemoteFailureLimiter());
        pairing.newToken();
        testPairing = pairing;
        testStore = store;
        server = new RemoteControlServer(0, "Test TV", "test-tv.local", files::get, sink,
                new RemoteControlServer.Events() {
                    public void pairingRequested(RemotePairingManager.Pending pending) {
                        requested.set(pending);
                        pairingLatch.countDown();
                    }
                    public void pairingResolved(String pendingId, boolean approved) {
                        resolvedCount.incrementAndGet();
                    }
                    public void clientsChanged(int trusted) {}
                    public void qrChanged() {
                        qrChangeCount.incrementAndGet();
                    }
                    public void log(String line) {}
                }, store, pairing, () -> fakeNow[0]);
        server.start(0, true);
        port = server.getListeningPort();
        assertTrue(port > 0);
    }

    @After
    public void stopServer() {
        if (server != null) server.stopAll();
    }

    @Test
    public void servesThePageFromMemoryAndRefusesEscapingPaths() throws Exception {
        HttpURLConnection page = (HttpURLConnection) new URI("http://127.0.0.1:" + port + "/")
                .toURL().openConnection();
        assertEquals(200, page.getResponseCode());
        assertEquals("<html>PureGrid</html>", read(page.getInputStream()));
        assertTrue(page.getHeaderField("Content-Security-Policy").contains("default-src 'self'"));
        HttpURLConnection info = (HttpURLConnection) new URI("http://127.0.0.1:" + port + "/api/info")
                .toURL().openConnection();
        String infoBody = read(info.getInputStream());
        assertTrue(infoBody.contains("\"host\":\"test-tv.local\""));
        assertTrue(infoBody.contains("\"port\":" + port));
        info.disconnect();
        assertEquals("nosniff", page.getHeaderField("X-Content-Type-Options"));
        page.disconnect();

        HttpURLConnection traversal = (HttpURLConnection) new URI(
                "http://127.0.0.1:" + port + "/..%2f..%2fsecret").toURL().openConnection();
        int code = traversal.getResponseCode();
        assertTrue(code == 403 || code == 404);
        traversal.disconnect();
    }

    @Test
    public void authenticatesSendsCommandsDropsReplaysAndCarriesText() throws Exception {
        // Pairing issues the first device; the paired secret is what an authed phone presents.
        Client client = new Client();
        try {
            client.connectBlocking(5, TimeUnit.SECONDS);
            assertTrue(client.isOpen());
            String token = server.newPairingToken();
            client.send("{\"t\":\"pair\",\"token\":\"" + token + "\",\"name\":\"Test phone\"}");
            assertTrue(pairingLatch.await(5, TimeUnit.SECONDS));
            RemotePairingManager.Pending pending = requested.get();
            assertNotNull(pending);
            assertTrue(server.approvePairing(pending.id));
            String paired = await(client, m -> m.contains("\"t\":\"paired\""));
            assertNotNull(paired);
            String id = value(paired, "id");
            String secret = value(paired, "secret");
            assertNotNull(id);
            assertNotNull(secret);

            client.messages.clear();
            client.send("{\"t\":\"key\",\"k\":\"DOWN\",\"s\":1}");
            assertEquals(RemoteCommand.DOWN, awaitCommand());
            client.send("{\"t\":\"key\",\"k\":\"DOWN\",\"s\":1}");   // replay of the same command
            Thread.sleep(250);
            assertEquals(1, sink.keys.get());

            client.send("{\"t\":\"text\",\"op\":\"compose\",\"v\":\"privet\",\"s\":2}");
            long until = System.currentTimeMillis() + 3000;
            while (!"compose:privet".equals(sink.text.get()) && System.currentTimeMillis() < until) {
                Thread.sleep(20);
            }
            assertEquals("compose:privet", sink.text.get());

            server.publishTextState(new RemoteTextState("Search", false, false, false, 1, 0, "hi"));
            String text = await(client, m -> m.contains("\"t\":\"text\"") && m.contains("\"hint\":\"Search\""));
            assertNotNull(text);
            assertTrue(text.contains("\"value\":\"hi\""));
        } finally {
            client.closeBlocking();
        }
    }

    @Test
    public void aWrongSecretIsDeniedWithoutTouchingTheSink() throws Exception {
        Client client = new Client();
        try {
            client.connectBlocking(5, TimeUnit.SECONDS);
            client.send("{\"t\":\"auth\",\"id\":\"0000000000000000\",\"secret\":\"00000000000000000000000000000000\"}");
            String denied = await(client, m -> m.contains("\"t\":\"denied\""));
            assertNotNull(denied);
            assertEquals("unknown_device", value(denied, "code"));
            assertEquals(0, sink.keys.get());
        } finally {
            client.closeBlocking();
        }
    }

    @Test
    public void migrationIssuesOneTicketAndRotatesTheSecretOnRedemption() throws Exception {
        Client oldOrigin = new Client();
        try {
            oldOrigin.connectBlocking(5, TimeUnit.SECONDS);
            String token = server.newPairingToken();
            oldOrigin.send("{\"t\":\"pair\",\"token\":\"" + token + "\",\"name\":\"Phone\"}");
            assertTrue(pairingLatch.await(5, TimeUnit.SECONDS));
            assertTrue(server.approvePairing(requested.get().id));
            String paired = await(oldOrigin, m -> m.contains("\"t\":\"paired\""));
            assertNotNull(paired);
            String oldSecret = value(paired, "secret");
            String deviceId = value(paired, "id");

            oldOrigin.send("{\"t\":\"migrate\"}");
            String issued = await(oldOrigin, m -> m.contains("\"t\":\"migration_token\""));
            assertNotNull(issued);
            assertTrue(issued.contains("test-tv.local"));
            String ticket = value(issued, "token");

            Client newOrigin = new Client();
            try {
                newOrigin.connectBlocking(5, TimeUnit.SECONDS);
                newOrigin.send("{\"t\":\"redeem\",\"token\":\"" + ticket + "\"}");
                String redeemed = await(newOrigin, m -> m.contains("\"t\":\"redeemed\""));
                assertNotNull(redeemed);
                assertEquals(deviceId, value(redeemed, "id"));
                assertNotEquals(oldSecret, value(redeemed, "secret"));
                // The ticket is single-use.
                newOrigin.send("{\"t\":\"redeem\",\"token\":\"" + ticket + "\"}");
                assertEquals(0, sink.keys.get());
                assertNotNull(await(newOrigin, m -> m.contains("\"t\":\"denied\"")));
            } finally {
                newOrigin.closeBlocking();
            }
            // The IP-origin secret stays valid: the phone can go back without scanning a QR.
            Client returning = new Client();
            try {
                returning.connectBlocking(5, TimeUnit.SECONDS);
                returning.send("{\"t\":\"auth\",\"id\":\"" + deviceId
                        + "\",\"secret\":\"" + oldSecret + "\"}");
                assertNotNull(await(returning, m -> m.contains("\"t\":\"ready\"")));
            } finally {
                returning.closeBlocking();
            }
        } finally {
            oldOrigin.closeBlocking();
        }
    }

    @Test
    public void textSessionEventsCarryIdsAndUpdatesAreNotStarts() throws Exception {
        Client client = new Client();
        try {
            client.connectBlocking(5, TimeUnit.SECONDS);
            String token = server.newPairingToken();
            client.send("{\"t\":\"pair\",\"token\":\"" + token + "\",\"name\":\"Phone\"}");
            assertTrue(pairingLatch.await(5, TimeUnit.SECONDS));
            server.approvePairing(requested.get().id);
            assertNotNull(await(client, m -> m.contains("\"t\":\"paired\"")));

            server.publishTextState(new RemoteTextState("First", false, false, false, 1, 0, "", "s1"));
            String started = await(client, m -> m.contains("\"sessionId\":\"s1\""));
            assertNotNull(started);
            assertTrue(started.contains("\"state\":\"started\""));

            client.messages.clear();
            server.publishTextState(new RemoteTextState("First", false, false, false, 1, 0, "abc", "s1"), true);
            String updated = await(client, m -> m.contains("\"state\":\"updated\""));
            assertNotNull(updated);
            assertTrue(updated.contains("\"sessionId\":\"s1\""));

            client.messages.clear();
            server.publishTextState(null);
            String ended = await(client, m -> m.contains("\"state\":\"ended\""));
            assertNotNull(ended);
            assertTrue(ended.contains("\"sessionId\":\"s1\""));
        } finally {
            client.closeBlocking();
        }
    }

    @Test
    public void aFreshConnectionForTheSamePhoneClosesTheOldOne() throws Exception {
        Client first = new Client();
        Client second = new Client();
        try {
            first.connectBlocking(5, TimeUnit.SECONDS);
            String token = server.newPairingToken();
            first.send("{\"t\":\"pair\",\"token\":\"" + token + "\",\"name\":\"Phone\"}");
            assertTrue(pairingLatch.await(5, TimeUnit.SECONDS));
            server.approvePairing(requested.get().id);
            String paired = await(first, m -> m.contains("\"t\":\"paired\""));
            String id = value(paired, "id");
            String secret = value(paired, "secret");

            second.connectBlocking(5, TimeUnit.SECONDS);
            second.send("{\"t\":\"auth\",\"id\":\"" + id + "\",\"secret\":\"" + secret + "\"}");
            assertNotNull(await(second, m -> m.contains("\"t\":\"ready\"")));
            long until = System.currentTimeMillis() + 3000;
            while (!first.closed.get() && System.currentTimeMillis() < until) Thread.sleep(20);
            assertTrue("the stale socket with the same device id must be closed", first.closed.get());
        } finally {
            first.closeBlocking();
            second.closeBlocking();
        }
    }

    @Test
    public void denialRotatesTheQrTokenImmediately() throws Exception {
        Client client = new Client();
        try {
            client.connectBlocking(5, TimeUnit.SECONDS);
            String oldToken = testPairing.token();
            client.send("{\"t\":\"pair\",\"token\":\"" + oldToken + "\",\"name\":\"Phone\"}");
            assertTrue(pairingLatch.await(5, TimeUnit.SECONDS));
            String pendingId = requested.get().id;
            server.denyPairing(pendingId, "denied");
            assertNotNull(await(client, m -> m.contains("\"t\":\"pair_denied\"")));
            String newToken = testPairing.token();
            assertNotNull("a refusal must paint a fresh QR at once", newToken);
            assertNotEquals(oldToken, newToken);
        } finally {
            client.closeBlocking();
        }
    }

    @Test
    public void approvingAfterThePhoneLeftDoesNotIssueASecret() throws Exception {
        Client client = new Client();
        try {
            client.connectBlocking(5, TimeUnit.SECONDS);
            client.send("{\"t\":\"pair\",\"token\":\"" + testPairing.token()
                    + "\",\"name\":\"Phone\"}");
            assertTrue(pairingLatch.await(5, TimeUnit.SECONDS));
            String pendingId = requested.get().id;
            client.closeBlocking();
            long until = System.currentTimeMillis() + 3000;
            while (!server.pendingPairings().isEmpty() && System.currentTimeMillis() < until) {
                Thread.sleep(20);
            }
            assertFalse("no secret may be issued to a phone that already left",
                    server.approvePairing(pendingId));
        } finally {
            client.closeBlocking();
        }
    }

    @Test
    public void redeemClosesEarlierSocketAndReplaysTheTextState() throws Exception {
        Client first = new Client();
        try {
            first.connectBlocking(5, TimeUnit.SECONDS);
            first.send("{\"t\":\"pair\",\"token\":\"" + testPairing.token()
                    + "\",\"name\":\"Phone\"}");
            assertTrue(pairingLatch.await(5, TimeUnit.SECONDS));
            server.approvePairing(requested.get().id);
            String paired = await(first, m -> m.contains("\"t\":\"paired\""));
            String id = value(paired, "id");
            server.publishTextState(new RemoteTextState("Search", false, false, false, 1, 0,
                    "draft", "session-x"));

            first.send("{\"t\":\"migrate\"}");
            String ticketMessage = await(first, m -> m.contains("\"t\":\"migration_token\""));
            String ticket = value(ticketMessage, "token");
            Client second = new Client();
            try {
                second.connectBlocking(5, TimeUnit.SECONDS);
                second.send("{\"t\":\"redeem\",\"token\":\"" + ticket + "\"}");
                assertNotNull(await(second, m -> m.contains("\"t\":\"redeemed\"")));
                String replay = await(second, m -> m.contains("\"sessionId\":\"session-x\""));
                assertNotNull("the new origin must learn the active field immediately", replay);
                long until = System.currentTimeMillis() + 3000;
                while (!first.closed.get() && System.currentTimeMillis() < until) Thread.sleep(20);
                assertTrue("the old socket for the same device must be closed", first.closed.get());
            } finally {
                second.closeBlocking();
            }
        } finally {
            first.closeBlocking();
        }
    }

    @Test
    public void heldMuteAndBackAreNotRepeatedByTheServer() throws Exception {
        Client client = new Client();
        try {
            client.connectBlocking(5, TimeUnit.SECONDS);
            client.send("{\"t\":\"pair\",\"token\":\"" + testPairing.token()
                    + "\",\"name\":\"Phone\"}");
            assertTrue(pairingLatch.await(5, TimeUnit.SECONDS));
            server.approvePairing(requested.get().id);
            assertNotNull(await(client, m -> m.contains("\"t\":\"paired\"")));
            client.send("{\"t\":\"key\",\"k\":\"MUTE\",\"r\":true,\"s\":1}");
            assertEquals(RemoteCommand.MUTE, awaitCommand());
            assertEquals(1, sink.keys.get());
            client.send("{\"t\":\"key\",\"k\":\"BACK\",\"r\":true,\"s\":2}");
            long until = System.currentTimeMillis() + 3000;
            while (sink.lastKey.get() != RemoteCommand.BACK && System.currentTimeMillis() < until) {
                Thread.sleep(20);
            }
            assertEquals(RemoteCommand.BACK, sink.lastKey.get());
            assertEquals(2, sink.keys.get());
            // Repeats are still allowed for directions.
            client.send("{\"t\":\"key\",\"k\":\"DOWN\",\"r\":true,\"s\":3}");
            long downUntil = System.currentTimeMillis() + 3000;
            while (sink.lastKey.get() != RemoteCommand.DOWN && System.currentTimeMillis() < downUntil) {
                Thread.sleep(20);
            }
            assertEquals(RemoteCommand.DOWN, sink.lastKey.get());
        } finally {
            client.closeBlocking();
        }
    }

    @Test
    public void heartbeatExpiryCompletesTheWholePairingOnce() throws Exception {
        Client client = new Client();
        try {
            client.connectBlocking(5, TimeUnit.SECONDS);
            String consumed = testPairing.token();
            client.send("{\"t\":\"pair\",\"token\":\"" + consumed + "\",\"name\":\"Phone\"}");
            assertTrue(pairingLatch.await(5, TimeUnit.SECONDS));
            assertNotNull("a fresh QR must appear as soon as the first code is scanned",
                    testPairing.token());
            assertTrue(qrChangeCount.get() > 0);
            String pendingId = requested.get().id;
            fakeNow[0] += RemotePairingManager.PENDING_TTL_MS + 1;
            server.heartbeat();
            String denied = await(client, m -> m.contains("\"t\":\"pair_denied\""));
            assertNotNull(denied);
            assertTrue(denied.contains("\"reason\":\"timeout\""));
            long until = System.currentTimeMillis() + 3000;
            while (!client.closed.get() && System.currentTimeMillis() < until) Thread.sleep(20);
            assertTrue("the client slot must be released", client.closed.get());
            assertTrue(server.pendingPairings().isEmpty());
            assertEquals(1, resolvedCount.get());
            assertNotEquals(consumed, testPairing.token());
            assertNull("an already completed request cannot be approved twice",
                    server.pendingPairings().stream().filter(p -> p.id.equals(pendingId)).findFirst()
                            .orElse(null));
        } finally {
            client.closeBlocking();
        }
    }

    @Test
    public void approveAndTimeoutRaceCompletesExactlyOnce() throws Exception {
        Client client = new Client();
        try {
            client.connectBlocking(5, TimeUnit.SECONDS);
            client.send("{\"t\":\"pair\",\"token\":\"" + testPairing.token()
                    + "\",\"name\":\"Phone\"}");
            assertTrue(pairingLatch.await(5, TimeUnit.SECONDS));
            String id = requested.get().id;
            fakeNow[0] += RemotePairingManager.PENDING_TTL_MS + 1;
            Thread approve = new Thread(() -> server.approvePairing(id));
            Thread timeout = new Thread(() -> server.heartbeat());
            approve.start(); timeout.start(); approve.join(3000); timeout.join(3000);
            assertTrue(server.pendingPairings().isEmpty());
            assertEquals("approve and timeout must not both resolve the request",
                    1, resolvedCount.get());
        } finally {
            client.closeBlocking();
        }
    }

    @Test
    public void secondPhoneMayWaitWhileTheFirstIsBeingApproved() throws Exception {
        Client first = new Client();
        Client second = new Client();
        try {
            first.connectBlocking(5, TimeUnit.SECONDS);
            second.connectBlocking(5, TimeUnit.SECONDS);
            first.send("{\"t\":\"pair\",\"token\":\"" + testPairing.token()
                    + "\",\"name\":\"First\"}");
            assertTrue(pairingLatch.await(5, TimeUnit.SECONDS));
            String firstId = requested.get().id;
            second.send("{\"t\":\"pair\",\"token\":\"" + testPairing.token()
                    + "\",\"name\":\"Second\"}");
            long until = System.currentTimeMillis() + 3000;
            while (server.pendingPairings().size() < 2 && System.currentTimeMillis() < until) {
                Thread.sleep(20);
            }
            assertEquals(2, server.pendingPairings().size());
            assertTrue(server.approvePairing(firstId));
            assertEquals(1, server.pendingPairings().size());
            assertEquals("Second", server.pendingPairings().get(0).name);
        } finally {
            first.closeBlocking();
            second.closeBlocking();
        }
    }

    @Test
    public void ipToNameToIpKeepsOneDeviceAndBothSecrets() throws Exception {
        Client ip = new Client();
        try {
            ip.connectBlocking(5, TimeUnit.SECONDS);
            ip.send("{\"t\":\"pair\",\"token\":\"" + testPairing.token()
                    + "\",\"name\":\"Phone\"}");
            assertTrue(pairingLatch.await(5, TimeUnit.SECONDS));
            server.approvePairing(requested.get().id);
            String paired = await(ip, m -> m.contains("\"t\":\"paired\""));
            String id = value(paired, "id");
            String ipSecret = value(paired, "secret");

            ip.send("{\"t\":\"migrate\"}");
            String ticketMessage = await(ip, m -> m.contains("\"t\":\"migration_token\""));
            String ticket = value(ticketMessage, "token");
            Client nameOrigin = new Client();
            String nameSecret;
            try {
                nameOrigin.connectBlocking(5, TimeUnit.SECONDS);
                nameOrigin.send("{\"t\":\"redeem\",\"token\":\"" + ticket + "\"}");
                String redeemed = await(nameOrigin, m -> m.contains("\"t\":\"redeemed\""));
                nameSecret = value(redeemed, "secret");
                assertEquals(id, value(redeemed, "id"));
            } finally {
                nameOrigin.closeBlocking();
            }
            assertTrue("migration must not invalidate the IP-origin secret",
                    testStore.verify(id, ipSecret));
            assertTrue(testStore.verify(id, nameSecret));
            assertEquals(1, testStore.list().size());

            // Back to the numeric IP: a different browser origin still signs in with its own key.
            Client backToIp = new Client();
            try {
                backToIp.connectBlocking(5, TimeUnit.SECONDS);
                backToIp.send("{\"t\":\"auth\",\"id\":\"" + id + "\",\"secret\":\"" + ipSecret + "\"}");
                assertNotNull(await(backToIp, m -> m.contains("\"t\":\"ready\"")));
                backToIp.send("{\"t\":\"migrate\"}");
                String secondTicket = value(await(backToIp,
                        m -> m.contains("\"t\":\"migration_token\"")), "token");
                Client nameAgain = new Client();
                try {
                    nameAgain.connectBlocking(5, TimeUnit.SECONDS);
                    nameAgain.send("{\"t\":\"redeem\",\"token\":\"" + secondTicket + "\"}");
                    String again = await(nameAgain, m -> m.contains("\"t\":\"redeemed\""));
                    assertEquals(id, value(again, "id"));
                    assertEquals("no second device row may appear for the same phone",
                            1, testStore.list().size());
                    assertTrue(testStore.verify(id, ipSecret));
                } finally {
                    nameAgain.closeBlocking();
                }
            } finally {
                backToIp.closeBlocking();
            }
        } finally {
            ip.closeBlocking();
        }
    }

    private RemoteCommand awaitCommand() throws InterruptedException {
        long until = System.currentTimeMillis() + 3000;
        while (sink.lastKey.get() == null && System.currentTimeMillis() < until) Thread.sleep(20);
        return sink.lastKey.get();
    }

    /** Pulls a string field out of one of the server's JSON messages without a JSON library. */
    private static String value(String json, String key) {
        String needle = "\"" + key + "\":";
        int at = json.indexOf(needle);
        if (at < 0) return null;
        at += needle.length();
        if (json.charAt(at) != '"') return null;
        int end = json.indexOf('"', at + 1);
        return end < 0 ? null : json.substring(at + 1, end);
    }

    private static String await(Client client, java.util.function.Predicate<String> wanted)
            throws InterruptedException {
        long until = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < until) {
            for (String message : client.messages) {
                if (wanted.test(message)) return message;
            }
            Thread.sleep(20);
        }
        return null;
    }

    private static String read(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static final class RecordingSink implements RemoteControlServer.Sink {
        final AtomicInteger keys = new AtomicInteger();
        final AtomicReference<RemoteCommand> lastKey = new AtomicReference<>();
        final AtomicReference<String> text = new AtomicReference<>();
        final AtomicReference<String> route = new AtomicReference<>();
        final AtomicReference<Boolean> repeat = new AtomicReference<>(false);
        final AtomicInteger ups = new AtomicInteger();
        final AtomicReference<RemoteCommand> lastUp = new AtomicReference<>();

        public boolean launcherKey(RemoteCommand command, boolean repeat) {
            keys.incrementAndGet();
            lastKey.set(command);
            route.set("launcher");
            this.repeat.set(repeat);
            return true;
        }

        public boolean systemKey(RemoteCommand command) {
            keys.incrementAndGet();
            lastKey.set(command);
            route.set("system");
            repeat.set(false);
            return true;
        }

        public boolean text(String operation, String value, int count) {
            text.set(operation + ":" + value);
            return true;
        }

        @Override
        public void launcherKeyUp(RemoteCommand command) {
            ups.incrementAndGet();
            lastUp.set(command);
        }
    }

    /** Pairs a phone through the real socket so the audit tests start from a trusted channel. */
    private Client trustedClient() throws Exception {
        Client client = new Client();
        client.connectBlocking(5, TimeUnit.SECONDS);
        assertTrue(client.isOpen());
        client.send("{\"t\":\"pair\",\"token\":\"" + server.newPairingToken()
                + "\",\"name\":\"Audit phone\"}");
        assertTrue(pairingLatch.await(5, TimeUnit.SECONDS));
        assertNotNull(requested.get());
        assertTrue(server.approvePairing(requested.get().id));
        assertNotNull(await(client, m -> m.contains("\"t\":\"paired\"")));
        return client;
    }

    private boolean awaitKey(RemoteCommand command) throws InterruptedException {
        long until = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < until) {
            if (command == sink.lastKey.get()) return true;
            Thread.sleep(10);
        }
        return false;
    }

    @Test
    public void allTwelveCommandsTakeOneRouteWithTheRightRepeatFlag() throws Exception {
        Client client = trustedClient();
        try {
            int seq = 1;
            for (RemoteCommand command : RemoteCommand.values()) {
                sink.lastKey.set(null);
                client.send("{\"t\":\"key\",\"k\":\"" + command.name()
                        + "\",\"s\":" + seq++ + ",\"r\":true}");
                assertTrue(command.name() + " never reached the sink", awaitKey(command));
                assertEquals(command.name(), command.launcherKey() ? "launcher" : "system",
                        sink.route.get());
                // Only launcher keys carry the repeat flag; volume repeats are discrete
                // system-key messages, one volume step each.
                assertEquals(command.name() + " repeat flag",
                        command.launcherKey() && command.canRepeat(), sink.repeat.get());
            }
            assertEquals("all twelve commands were sent", 12, sink.keys.get());
        } finally {
            client.closeBlocking();
        }
    }

    @Test
    public void badCommandsMissingAndReplayedSequencesAreRefused() throws Exception {
        Client client = trustedClient();
        try {
            client.send("{\"t\":\"key\",\"k\":\"NOT_A_BUTTON\",\"s\":1}");
            assertNotNull(await(client, m -> m.contains("bad_command")));
            assertEquals(0, sink.keys.get());
            client.send("{\"t\":\"key\",\"k\":\"UP\"}");                 // no sequence number
            client.send("{\"t\":\"key\",\"k\":\"UP\",\"s\":2}");
            assertTrue(awaitKey(RemoteCommand.UP));
            client.send("{\"t\":\"key\",\"k\":\"UP\",\"s\":2}");         // replay
            client.send("{\"t\":\"key\",\"k\":\"UP\",\"s\":1}");         // older
            Thread.sleep(200);
            assertEquals("only one command may act", 1, sink.keys.get());
        } finally {
            client.closeBlocking();
        }
    }

    @Test
    public void aHeldKeyGetsOneUpOnReleaseAndAnotherWhenThePhoneDisappears() throws Exception {
        Client client = trustedClient();
        client.send("{\"t\":\"key\",\"k\":\"LEFT\",\"s\":1,\"r\":true}");
        assertTrue(awaitKey(RemoteCommand.LEFT));
        client.send("{\"t\":\"keyup\",\"k\":\"LEFT\",\"s\":2}");
        long until = System.currentTimeMillis() + 3000;
        while (sink.ups.get() < 1 && System.currentTimeMillis() < until) Thread.sleep(10);
        assertEquals(1, sink.ups.get());
        assertEquals(RemoteCommand.LEFT, sink.lastUp.get());
        client.send("{\"t\":\"keyup\",\"k\":\"LEFT\",\"s\":3}");         // a second up is ignored
        Thread.sleep(150);
        assertEquals(1, sink.ups.get());

        sink.lastKey.set(null);
        client.send("{\"t\":\"key\",\"k\":\"DOWN\",\"s\":4,\"r\":true}");
        assertTrue(awaitKey(RemoteCommand.DOWN));
        client.closeBlocking();                                          // tab closed mid-hold
        until = System.currentTimeMillis() + 3000;
        while (sink.ups.get() < 2 && System.currentTimeMillis() < until) Thread.sleep(10);
        assertEquals("a vanished phone must not leave a key down", 2, sink.ups.get());
        assertEquals(RemoteCommand.DOWN, sink.lastUp.get());
    }

    private static final class Client extends WebSocketClient {
        final ConcurrentLinkedQueue<String> messages = new ConcurrentLinkedQueue<>();
        final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();

        Client() throws Exception {
            super(new URI("ws://127.0.0.1:" + port + "/"), new Draft_6455());
        }

        public void onOpen(ServerHandshake handshake) {}
        public void onMessage(String message) { messages.add(message); }
        public void onClose(int code, String reason, boolean remote) { closed.set(true); }
        public void onError(Exception exception) {}
    }
}
