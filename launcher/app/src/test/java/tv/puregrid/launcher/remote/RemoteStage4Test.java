package tv.puregrid.launcher.remote;

import org.junit.Test;

import java.security.SecureRandom;
import java.util.Arrays;

import static org.junit.Assert.*;

/** Pure regressions for the fourth-stage audit. */
public class RemoteStage4Test {

    @Test
    public void deletingEmojiNeverSplitsASurrogatePair() {
        assertEquals("abc", RemoteTextPolicy.removeBeforeEnd("abc😀", 2));
        assertEquals("abc", RemoteTextPolicy.removeBeforeEnd("abc😀", 1));
        assertEquals("", RemoteTextPolicy.removeBeforeEnd("😀", 2));
        assertEquals("a", RemoteTextPolicy.removeBeforeEnd("a😀b", 2));
        assertEquals("", RemoteTextPolicy.removeBeforeEnd("abc", 10));
    }

    @Test
    public void onlyOrdinaryWifiAndEthernetInterfacesAreAdvertised() {
        assertTrue(RemoteNetwork.allowedInterfaceName("wlan0"));
        assertTrue(RemoteNetwork.allowedInterfaceName("eth0"));
        assertFalse(RemoteNetwork.allowedInterfaceName("tun_incy"));
        assertFalse(RemoteNetwork.allowedInterfaceName("tailscale0"));
        assertFalse(RemoteNetwork.allowedInterfaceName("vpn0"));
        assertFalse(RemoteNetwork.allowedInterfaceName("veth123"));
        assertFalse(RemoteNetwork.allowedInterfaceName("lo"));
        assertTrue(RemoteNetwork.isRoutableLocalIPv4("192.168.31.57"));
        assertTrue(RemoteNetwork.isRoutableLocalIPv4("10.0.0.4"));
        assertTrue(RemoteNetwork.isRoutableLocalIPv4("172.16.2.3"));
        assertFalse(RemoteNetwork.isRoutableLocalIPv4("169.254.83.107"));
        assertFalse(RemoteNetwork.isRoutableLocalIPv4("198.18.0.1"));
        assertFalse(RemoteNetwork.isRoutableLocalIPv4("127.0.0.1"));
        assertFalse(RemoteNetwork.isRoutableLocalIPv4("224.0.0.251"));
        assertFalse(RemoteNetwork.isRoutableLocalIPv4("8.8.8.8"));
    }

    @Test
    public void aDeviceKeepsSeveralOriginSecretsUntilRevoked() {
        final String[] saved = {null};
        RemoteDeviceStore.Storage storage = new RemoteDeviceStore.Storage() {
            public String load() { return saved[0]; }
            public void save(String json) { saved[0] = json; }
        };
        RemoteDeviceStore store = new RemoteDeviceStore(storage, new SecureRandom());
        RemoteDeviceStore.Issued issued = store.issue("Phone", 1000);
        String ipSecret = issued.secret;
        String nameSecret = store.rotateSecret(issued.device.id);
        assertNotNull(nameSecret);
        assertTrue(store.verify(issued.device.id, ipSecret));
        assertTrue(store.verify(issued.device.id, nameSecret));
        assertEquals(1, store.list().size());

        // Up to four origins (IP, name, IP again, name again) stay usable at once.
        String newest = nameSecret;
        for (int i = 0; i < 6; i++) newest = store.rotateSecret(issued.device.id);
        assertFalse("the ring is capped, so the first two secrets are eventually dropped",
                store.verify(issued.device.id, ipSecret));
        assertFalse(store.verify(issued.device.id, nameSecret));
        assertTrue(store.verify(issued.device.id, newest));
        assertEquals(1, store.list().size());
        assertTrue(store.revoke(issued.device.id));
        assertFalse(store.verify(issued.device.id, ipSecret));
        assertFalse(store.verify(issued.device.id, nameSecret));
        assertEquals(0, store.list().size());
    }

    @Test
    public void oldSingleHashDocumentsStillLoad() {
        final String[] saved = {"{\"salt\":\"0011223344556677\",\"devices\":["
                + "{\"id\":\"aabbccddeeff0011\",\"name\":\"Phone\",\"hash\":\""
                + RemoteCrypto.hash("0011223344556677", "0123456789abcdef0123456789abcdef")
                + "\",\"created\":1,\"seen\":1}]}"};
        RemoteDeviceStore store = new RemoteDeviceStore(new RemoteDeviceStore.Storage() {
            public String load() { return saved[0]; }
            public void save(String json) { saved[0] = json; }
        }, new SecureRandom());
        assertTrue(store.verify("aabbccddeeff0011", "0123456789abcdef0123456789abcdef"));
        assertEquals(1, store.list().size());
    }

    @Test
    public void expiredSnapshotIsNotDestructive() {
        final long[] now = {1000};
        RemotePairingManager manager = new RemotePairingManager(new SecureRandom(), () -> now[0],
                new RemoteFailureLimiter());
        String token = manager.newToken();
        assertEquals(RemotePairingManager.Result.OK, manager.request(token, "Phone", "10.0.0.2").result);
        String id = manager.pending().get(0).id;
        now[0] += RemotePairingManager.PENDING_TTL_MS + 1;
        assertEquals(1, manager.takeExpired().size());
        assertEquals(1, manager.takeExpired().size());
        assertEquals(id, manager.removePending(id).id);
        assertNull(manager.removePending(id));
        assertTrue(manager.takeExpired().isEmpty());
    }
}
