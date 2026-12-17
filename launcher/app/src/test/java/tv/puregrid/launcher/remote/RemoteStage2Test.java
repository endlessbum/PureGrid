package tv.puregrid.launcher.remote;

import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.Arrays;

import static org.junit.Assert.*;

/** Tests for each of the second-stage fixes that need no socket. */
public class RemoteStage2Test {

    @Test
    public void pairingTokenIsSpentOnFirstRequestNotOnApproval() {
        final long[] now = {1000};
        RemotePairingManager manager = new RemotePairingManager(new SecureRandom(),
                () -> now[0], new RemoteFailureLimiter());
        String token = manager.newToken();
        assertEquals(RemotePairingManager.Result.OK,
                manager.request(token, "Phone", "192.168.1.10").result);
        assertNull("the QR token must be gone as soon as it is used", manager.token());
        assertEquals(RemotePairingManager.Result.BAD_TOKEN,
                manager.request(token, "Other phone", "192.168.1.11").result);
    }

    @Test
    public void rotatingSecretKeepsTheDeviceAndInvalidatesTheOldSecret() {
        final String[] saved = {null};
        RemoteDeviceStore.Storage storage = new RemoteDeviceStore.Storage() {
            public String load() { return saved[0]; }
            public void save(String json) { saved[0] = json; }
        };
        RemoteDeviceStore store = new RemoteDeviceStore(storage, new SecureRandom());
        RemoteDeviceStore.Issued old = store.issue("Phone", 1000);
        String fresh = store.rotateSecret(old.device.id);
        assertNotNull(fresh);
        assertNotEquals(old.secret, fresh);
        // Origin migration keeps the old secret valid so the phone can return to the IP origin.
        assertTrue(store.verify(old.device.id, old.secret));
        assertTrue(store.verify(old.device.id, fresh));
        assertEquals(1, store.list().size());
        assertEquals("Phone", store.list().get(0).name);
        assertNull(store.rotateSecret("not-a-device"));
        assertTrue("revoke must invalidate every origin secret", store.revoke(old.device.id));
        assertFalse(store.verify(old.device.id, old.secret));
        assertFalse(store.verify(old.device.id, fresh));
    }

    @Test
    public void migrationTicketIsSingleUseAndExpires() {
        final long[] now = {1000};
        RemoteMigration migration = new RemoteMigration(new SecureRandom(), () -> now[0]);
        String token = migration.issue("device-1");
        assertNotNull(token);
        assertEquals("device-1", migration.redeem(token));
        assertNull(migration.redeem(token));
        String expired = migration.issue("device-2");
        now[0] += RemoteMigration.TTL_MS + 1;
        assertNull(migration.redeem(expired));
    }

    @Test
    public void backInsideLauncherNeedsNoAccessibilityService() {
        assertEquals(RemoteBackPolicy.Route.LAUNCHER,
                RemoteBackPolicy.route(true, false));
        assertEquals(RemoteBackPolicy.Route.ACCESSIBILITY,
                RemoteBackPolicy.route(false, true));
        assertEquals(RemoteBackPolicy.Route.UNAVAILABLE,
                RemoteBackPolicy.route(false, false));
    }

    @Test
    public void keyboardIsRestoredWhenTheFeatureOrThePhoneGoesAway() {
        assertEquals(RemoteImePolicy.Action.MAKE_DEFAULT,
                RemoteImePolicy.decide(true, true, true, true));
        assertEquals(RemoteImePolicy.Action.RESTORE,
                RemoteImePolicy.decide(false, true, true, true));
        assertEquals(RemoteImePolicy.Action.RESTORE,
                RemoteImePolicy.decide(true, true, true, false));
        assertEquals(RemoteImePolicy.Action.RESTORE,
                RemoteImePolicy.decide(true, false, true, true));
        assertEquals(RemoteImePolicy.Action.NONE,
                RemoteImePolicy.decide(true, true, false, true));
    }

    @Test
    public void textStateCarriesSessionIdButNeverPasswordValue() throws Exception {
        RemoteTextState normal = new RemoteTextState("Search", false, false, false,
                RemoteTextState.ACTION_SEARCH, 0, "hello", "session-1");
        JSONObject normalJson = normal.toJson();
        assertEquals("session-1", normalJson.getString("sessionId"));
        assertEquals("hello", normalJson.getString("value"));
        assertEquals("started", normalJson.getString("state"));

        RemoteTextState password = new RemoteTextState("Password", true, false, false,
                RemoteTextState.ACTION_DONE, 0, "secret-text", "session-2");
        JSONObject passwordJson = password.toJson();
        assertEquals("session-2", passwordJson.getString("sessionId"));
        assertFalse("a password field's content must never leave the TV",
                passwordJson.has("value"));
    }

    @Test
    public void multilineAndNumericFlagsSurviveTheWire() throws Exception {
        RemoteTextState multiline = new RemoteTextState("Note", false, true, false,
                RemoteTextState.ACTION_NONE, 0, "", "s3");
        assertTrue(multiline.toJson().getBoolean("multiline"));
        assertFalse(multiline.toJson().getBoolean("numeric"));
        RemoteTextState numeric = new RemoteTextState("Code", false, false, true,
                RemoteTextState.ACTION_SEARCH, 0, "", "s4");
        assertTrue(numeric.toJson().getBoolean("numeric"));
        assertEquals(RemoteTextState.ACTION_SEARCH, numeric.toJson().getInt("action"));
    }

    @Test
    public void manifestDeclaresTheAndroid14ForegroundService() throws Exception {
        String manifest = new String(Files.readAllBytes(
                new File("src/main/AndroidManifest.xml").toPath()), StandardCharsets.UTF_8);
        assertTrue(manifest.contains("android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE"));
        assertTrue(manifest.contains("android.permission.FOREGROUND_SERVICE"));
        assertTrue(manifest.contains("android.permission.POST_NOTIFICATIONS"));
        assertTrue(manifest.contains("android:foregroundServiceType=\"connectedDevice\""));
        assertTrue(manifest.contains("android.permission.CHANGE_WIFI_MULTICAST_STATE"));
    }

    @Test
    public void stableNameIsDerivedFromTheStoredHostId() {
        assertEquals("puregrid-a1b2", RemoteNetwork.localHostName("A1B2"));
        assertEquals("http://puregrid-a1b2.local:8765/",
                RemoteNetwork.url("puregrid-a1b2.local", 8765));
        assertEquals("http://192.168.1.5:8765/", RemoteNetwork.url("192.168.1.5", 8765));
    }
}
