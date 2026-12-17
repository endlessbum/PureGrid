package tv.puregrid.launcher.remote;

import org.junit.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** Pure regression tests for stage 3 fixes. Socket-level cases are in RemoteServerTest. */
public class RemoteStage3Test {

    @Test
    public void expiredPendingIsReturnedAtomicallyForTheNormalDenialPath() {
        final long[] now = {1000};
        RemoteFailureLimiter limiter = new RemoteFailureLimiter();
        RemotePairingManager manager = new RemotePairingManager(new SecureRandom(), () -> now[0], limiter);
        String token = manager.newToken();
        assertEquals(RemotePairingManager.Result.OK,
                manager.request(token, "Phone", "10.0.0.2").result);
        String id = manager.pending().get(0).id;
        assertEquals(1, manager.pending().size());
        assertTrue(manager.takeExpired().isEmpty());
        now[0] += RemotePairingManager.PENDING_TTL_MS + 1;
        // pending() and takeExpired() are only snapshots: the request stays until the server's
        // single completion path removes it.
        assertEquals(1, manager.pending().size());
        List<RemotePairingManager.Pending> expired = manager.takeExpired();
        assertEquals(1, expired.size());
        assertEquals(id, expired.get(0).id);
        assertEquals(1, manager.takeExpired().size());
        assertNotNull(manager.removePending(id));
        assertNull(manager.removePending(id));
        assertTrue(manager.takeExpired().isEmpty());
        assertEquals(0, manager.pending().size());
    }

    @Test
    public void sameQrTokenConsumedByOnlyOneOfTwoSimultaneousPhones() throws Exception {
        RemotePairingManager manager = new RemotePairingManager(new SecureRandom(),
                System::currentTimeMillis, new RemoteFailureLimiter());
        String token = manager.newToken();
        final AtomicInteger ok = new AtomicInteger();
        final AtomicInteger bad = new AtomicInteger();
        final CountDownLatch latch = new CountDownLatch(2);
        Runnable phone = () -> {
            RemotePairingManager.Result r = manager.request(token, "Phone", "10.0.0.2").result;
            if (r == RemotePairingManager.Result.OK) ok.incrementAndGet();
            if (r == RemotePairingManager.Result.BAD_TOKEN) bad.incrementAndGet();
            latch.countDown();
        };
        new Thread(phone).start();
        new Thread(phone).start();
        assertTrue(latch.await(3, TimeUnit.SECONDS));
        assertEquals(1, ok.get());
        assertEquals(1, bad.get());
        assertEquals(1, manager.pending().size());
    }

    @Test
    public void port8765MustBeExclusiveSoSavedShortcutsKeepWorking() throws Exception {
        try (ServerSocket occupied = new ServerSocket(8765)) {
            assertTrue(occupied.isBound());
            try {
                RemoteControlServer.start("TV", "tv.local", path -> null,
                        new NoOpSink(), new NoOpEvents(), newStore(), newManager());
                fail("a busy port must be an error, not a silent jump to 8766");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("8765"));
            }
        }
    }

    @Test
    public void mdnsAnswersAreClearedWhenThereIsNoAddressAnyMore() {
        RemoteMdnsResponder responder = new RemoteMdnsResponder("puregrid-a1b2.local",
                Arrays.asList("192.168.31.20"));
        byte[] query = query("puregrid-a1b2.local");
        assertNotNull(RemoteMdnsResponder.answerFor(query, query.length,
                "puregrid-a1b2.local", responder.addressesSnapshot()));
        responder.updateAddresses(Collections.emptyList());
        assertEquals(0, responder.addressesSnapshot().size());
        assertNull(RemoteMdnsResponder.answerFor(query, query.length,
                "puregrid-a1b2.local", responder.addressesSnapshot()));
    }

    @Test
    public void imeRestartKeepsTheSameFieldSession() {
        assertTrue(RemoteImeSessionPolicy.keepSession(true, "pkg:1:name:hint", "pkg:1:name:hint"));
        assertFalse(RemoteImeSessionPolicy.keepSession(false, "pkg:1:name:hint", "pkg:1:name:hint"));
        assertFalse(RemoteImeSessionPolicy.keepSession(true, "pkg:1:name:hint", "pkg:2:name:hint"));
        assertFalse(RemoteImeSessionPolicy.keepSession(true, null, "pkg:1:name:hint"));
    }

    @Test
    public void visiblePasswordIsTreatedAsSensitive() {
        assertTrue(RemoteImeSessionPolicy.isPassword(
                android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD));
        assertTrue(RemoteImeSessionPolicy.isPassword(
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD));
        assertTrue(RemoteImeSessionPolicy.isPassword(
                android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD));
        assertFalse(RemoteImeSessionPolicy.isPassword(
                android.text.InputType.TYPE_TEXT_VARIATION_NORMAL));
    }

    @Test
    public void heldMuteAndBackNeverRepeat() {
        assertTrue(RemoteCommand.UP.canRepeat());
        assertTrue(RemoteCommand.DOWN.canRepeat());
        assertTrue(RemoteCommand.VOLUME_UP.canRepeat());
        assertTrue(RemoteCommand.VOLUME_DOWN.canRepeat());
        assertFalse(RemoteCommand.MUTE.canRepeat());
        assertFalse(RemoteCommand.BACK.canRepeat());
        assertFalse(RemoteCommand.HOME.canRepeat());
        assertFalse(RemoteCommand.MENU.canRepeat());
        assertFalse(RemoteCommand.SEARCH.canRepeat());
    }

    @Test
    public void backStaysHonestAboutThirdPartyApps() {
        assertEquals(RemoteBackPolicy.Route.LAUNCHER, RemoteBackPolicy.route(true, false));
        assertEquals(RemoteBackPolicy.Route.ACCESSIBILITY, RemoteBackPolicy.route(false, true));
        assertEquals(RemoteBackPolicy.Route.UNAVAILABLE, RemoteBackPolicy.route(false, false));
    }

    private static byte[] query(String name) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(new byte[]{0,0,0,0,0,1,0,0,0,0,0,0}, 0, 12);
        for (String label : name.split("\\.")) {
            out.write(label.length());
            byte[] b = label.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            out.write(b, 0, b.length);
        }
        out.write(0);
        out.write(0); out.write(1);
        out.write(0); out.write(1);
        return out.toByteArray();
    }

    private static RemoteDeviceStore newStore() {
        return new RemoteDeviceStore(new RemoteDeviceStore.Storage() {
            private String value;
            public String load() { return value; }
            public void save(String json) { value = json; }
        }, new SecureRandom());
    }

    private static RemotePairingManager newManager() {
        return new RemotePairingManager(new SecureRandom(), System::currentTimeMillis,
                new RemoteFailureLimiter());
    }

    private static final class NoOpSink implements RemoteControlServer.Sink {
        public boolean launcherKey(RemoteCommand command, boolean repeat) { return true; }
        public boolean systemKey(RemoteCommand command) { return true; }
        public boolean text(String operation, String value, int count) { return true; }
    }

    private static final class NoOpEvents implements RemoteControlServer.Events {
        public void pairingRequested(RemotePairingManager.Pending pending) {}
        public void pairingResolved(String pendingId, boolean approved) {}
        public void clientsChanged(int trusted) {}
        public void qrChanged() {}
        public void log(String line) {}
    }
}
