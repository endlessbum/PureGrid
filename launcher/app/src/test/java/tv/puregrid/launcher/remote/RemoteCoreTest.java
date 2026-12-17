package tv.puregrid.launcher.remote;

import org.junit.Test;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** The decisions the server makes without any Android or network calls. */
public class RemoteCoreTest {

    @Test
    public void commandsAreTheTwelveButtonsAndNothingElse() {
        assertEquals(RemoteCommand.UP, RemoteCommand.parse("UP"));
        assertEquals(RemoteCommand.MUTE, RemoteCommand.parse("MUTE"));
        assertNull(RemoteCommand.parse("UP; am start ..."));
        assertNull(RemoteCommand.parse(null));
        assertTrue(RemoteCommand.VOLUME_UP.launcherKey() == false);
        assertTrue(RemoteCommand.SEARCH.launcherKey());
        assertTrue(RemoteCommand.SEARCH.hasKeyCode() == false);
    }

    @Test
    public void tokensAreRandomAndSecretsAreHashedNotStored() {
        SecureRandom random = new SecureRandom();
        String a = RemoteCrypto.randomHex(random, 16);
        String b = RemoteCrypto.randomHex(random, 16);
        assertNotEquals(a, b);
        assertEquals(32, a.length());
        assertTrue(RemoteCrypto.isHex(a, 16, 32));
        assertFalse(RemoteCrypto.isHex("ABC", 16, 32));
        assertFalse(RemoteCrypto.equalsConstant(RemoteCrypto.hash("salt", "secret"),
                RemoteCrypto.hash("salt", "other")));
        assertTrue(RemoteCrypto.equalsConstant(RemoteCrypto.hash("salt", "secret"),
                RemoteCrypto.hash("salt", "secret")));
    }

    @Test
    public void replayedCommandsAreDroppedButNewOnesAreAccepted() {
        RemoteGuard guard = new RemoteGuard();
        assertTrue(guard.acceptSequence(1L));
        assertFalse(guard.acceptSequence(1L));     // replay
        assertFalse(guard.acceptSequence(0L));     // older
        assertTrue(guard.acceptSequence(2L));
        assertFalse(guard.acceptSequence(null));   // every command must carry a number
        assertTrue(guard.allowRate(0));
        assertTrue(guard.allowRate(0));
    }

    @Test
    public void repeatedFailuresLockAnAddressForAWhile() {
        RemoteFailureLimiter limiter = new RemoteFailureLimiter();
        for (int i = 0; i < RemoteFailureLimiter.MAX_FAILURES; i++) {
            assertTrue(limiter.allowed("192.168.1.7", 1000));
            limiter.strike("192.168.1.7", 1000);
        }
        assertFalse(limiter.allowed("192.168.1.7", 2000));
        assertTrue(limiter.allowed("192.168.1.8", 2000));
        // The window is over: the address may try again.
        assertTrue(limiter.allowed("192.168.1.7",
                1000 + RemoteFailureLimiter.WINDOW_MS + 1));
    }

    @Test
    public void devicesAreIssuedVerifiedAndRevoked() {
        final String[] saved = {null};
        RemoteDeviceStore store = new RemoteDeviceStore(new RemoteDeviceStore.Storage() {
            public String load() { return saved[0]; }
            public void save(String json) { saved[0] = json; }
        }, new SecureRandom());
        RemoteDeviceStore.Issued phone = store.issue("iPhone", 1000);
        assertTrue(store.verify(phone.device.id, phone.secret));
        assertFalse(store.verify(phone.device.id, phone.secret.toUpperCase()));
        assertEquals(1, store.list().size());
        // A new store is what the TV sees after it restarts; the secret still works.
        RemoteDeviceStore restarted = new RemoteDeviceStore(new RemoteDeviceStore.Storage() {
            public String load() { return saved[0]; }
            public void save(String json) { saved[0] = json; }
        }, new SecureRandom());
        assertTrue(restarted.verify(phone.device.id, phone.secret));
        assertTrue(restarted.revoke(phone.device.id));
        assertFalse(restarted.verify(phone.device.id, phone.secret));
        assertEquals(0, restarted.list().size());
    }

    @Test
    public void pairingTokenExpiresAndAdmitsOnlyOneRequestEach() {
        final long[] now = {1000};
        RemotePairingManager pairing = new RemotePairingManager(new SecureRandom(),
                () -> now[0], new RemoteFailureLimiter());
        String token = pairing.newToken();
        assertEquals(0, pairing.pending().size());
        assertEquals(RemotePairingManager.Result.BAD_TOKEN, pairing.request("wrong", "Phone", "1.2.3.4").result);
        assertEquals(RemotePairingManager.Result.OK, pairing.request(token, "Phone", "1.2.3.4").result);
        assertEquals(1, pairing.pending().size());
        String id = pairing.pending().get(0).id;
        assertNotNull(pairing.take(id));
        assertNull(pairing.take(id));                       // an answer cannot be used twice
        now[0] += RemotePairingManager.TOKEN_TTL_MS + 1;
        assertEquals(RemotePairingManager.Result.BAD_TOKEN, pairing.request(token, "Phone", "1.2.3.4").result);
    }

    @Test
    public void onlyThreePhonesMayWaitForTheOwner() {
        RemotePairingManager pairing = new RemotePairingManager(new SecureRandom(),
                () -> 1000L, new RemoteFailureLimiter());
        // Each phone scans its own QR code: a token is spent on the first request.
        for (int i = 0; i < RemotePairingManager.MAX_PENDING; i++) {
            assertEquals(RemotePairingManager.Result.OK,
                    pairing.request(pairing.newToken(), "Phone " + i, "1.2.3." + i).result);
        }
        assertEquals(RemotePairingManager.Result.TOO_MANY_PENDING,
                pairing.request(pairing.newToken(), "Fourth", "1.2.3.9").result);
    }

    @Test
    public void assetPathsCannotEscapeTheRemoteFolder() {
        assertTrue(RemoteControlServer.safePath("index.html"));
        assertTrue(RemoteControlServer.safePath("img/icon.png"));
        assertFalse(RemoteControlServer.safePath("../secret"));
        assertFalse(RemoteControlServer.safePath("a/../../b"));
        assertFalse(RemoteControlServer.safePath("/index.html"));
        assertFalse(RemoteControlServer.safePath(".hidden"));
    }

    @Test
    public void mdnsAnswerCarriesTheTvAddressAndName() {
        byte[] query = queryFor("puregrid-a1b2.local");
        byte[] answer = RemoteMdnsResponder.answerFor(query, query.length,
                "puregrid-a1b2.local", Arrays.asList("192.168.1.50"));
        assertNotNull(answer);
        assertEquals(0x8400, read16(answer, 2));
        assertEquals(1, read16(answer, 6));      // one A record
        assertEquals(53, answer.length);          // header + question + one A record
        assertEquals(0xC00C, read16(answer, 37)); // the name points back to the question
        assertEquals(192, answer[49] & 0xFF);
        assertEquals(168, answer[50] & 0xFF);
        assertEquals(1, answer[51] & 0xFF);
        assertEquals(50, answer[52] & 0xFF);
        byte[] other = queryFor("other.local");
        assertNull(RemoteMdnsResponder.answerFor(other, other.length,
                "puregrid-a1b2.local", Arrays.asList("192.168.1.50")));
        assertNull(RemoteMdnsResponder.answerFor(query, query.length,
                "puregrid-a1b2.local", new ArrayList<>()));
    }

    private static byte[] queryFor(String name) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(0); out.write(0);          // id
        out.write(0); out.write(0);          // flags: a question
        out.write(0); out.write(1);          // one question
        out.write(0); out.write(0);
        out.write(0); out.write(0);
        out.write(0); out.write(0);
        for (String label : name.split("\\.")) {
            out.write(label.length());
            out.write(label.getBytes(java.nio.charset.StandardCharsets.UTF_8), 0, label.length());
        }
        out.write(0);
        out.write(0); out.write(1);          // A
        out.write(0); out.write(1);          // IN
        return out.toByteArray();
    }

    private static int read16(byte[] b, int at) {
        return ((b[at] & 0xFF) << 8) | (b[at + 1] & 0xFF);
    }
}
