package tv.puregrid.launcher.remote;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The phones the TV trusts. Each one is a row with an id, a name the owner saw on the pairing
 * prompt, and the hash of its own secret — the secret itself is told to the phone once, at
 * pairing, and is never kept here.
 *
 * The store is pure Java over a {@link Storage} that loads and saves one JSON string, so the
 * TV side is a few lines of SharedPreferences and the tests run the same code in memory.
 */
final class RemoteDeviceStore {
    interface Storage {
        /** The saved document, or null/empty when nothing was saved yet. */
        String load();
        void save(String json);
    }

    /** What the TV knows about one trusted phone. */
    static final class Device {
        final String id;
        String name;
        final long createdAt;
        long lastSeen;

        Device(String id, String name, long createdAt, long lastSeen) {
            this.id = id;
            this.name = name;
            this.createdAt = createdAt;
            this.lastSeen = lastSeen;
        }
    }

    /** A freshly paired phone: the device row plus the secret, which exists only this once. */
    static final class Issued {
        final Device device;
        final String secret;

        Issued(Device device, String secret) {
            this.device = device;
            this.secret = secret;
        }
    }

    /** Last-seen is written at most this often per device: a phone that stays connected must not
     *  rewrite the preferences on every message. */
    static final long SEEN_WRITE_INTERVAL_MS = 5 * 60_000L;
    static final int MAX_NAME_LENGTH = 40;
    /** Several browser origins (numeric IP and .local) may hold valid secrets for one phone.
     *  Keeping a small ring avoids pairing a second time when mDNS goes away. */
    static final int MAX_SECRETS_PER_DEVICE = 4;

    private final Storage storage;
    private final SecureRandom random;
    private String salt;
    private final Map<String, Device> devices = new HashMap<>();
    /** Device id -> newest-first list of SHA-256 hashes of the secrets this phone may use. */
    private final Map<String, List<String>> hashes = new HashMap<>();

    RemoteDeviceStore(Storage storage, SecureRandom random) {
        this.storage = storage;
        this.random = random;
        load();
    }

    /** Creates a trusted phone and hands out its secret; the secret is not kept. */
    synchronized Issued issue(String name, long nowMs) {
        String id;
        do {
            id = RemoteCrypto.randomHex(random, 16);
        } while (devices.containsKey(id));
        String secret = RemoteCrypto.randomHex(random, 32);
        Device device = new Device(id, cleanName(name), nowMs, nowMs);
        devices.put(id, device);
        List<String> list = new ArrayList<>();
        list.add(RemoteCrypto.hash(salt, secret));
        hashes.put(id, list);
        save();
        return new Issued(device, secret);
    }

    /** True when {@code secret} is the secret of the trusted phone {@code id}. */
    synchronized boolean verify(String id, String secret) {
        List<String> known = hashes.get(id);
        if (known == null || secret == null) return false;
        String candidate = RemoteCrypto.hash(salt, secret);
        for (String row : known) {
            if (RemoteCrypto.equalsConstant(row, candidate)) return true;
        }
        return false;
    }

    /** Gives an already trusted phone another valid secret when the saved remote moves to a new
     *  browser origin. Older secrets stay valid for a bounded time so the phone can return to an
     *  earlier address without pairing again. Null when the id is not trusted. */
    synchronized String rotateSecret(String id) {
        List<String> list = hashes.get(id);
        if (!devices.containsKey(id) || list == null) return null;
        String secret = RemoteCrypto.randomHex(random, 32);
        list.add(0, RemoteCrypto.hash(salt, secret));
        // Bound the ring: after four origin moves the oldest secret is retired. The IP and the
        // .local origins normally only need two of these at any time.
        while (list.size() > MAX_SECRETS_PER_DEVICE) list.remove(list.size() - 1);
        save();
        return secret;
    }

    /** True when the id belongs to a trusted phone. */
    synchronized boolean has(String id) {
        return devices.containsKey(id);
    }

    /** Forgets one phone; its secret stops working at once. True when there was such a phone. */
    synchronized boolean revoke(String id) {
        if (devices.remove(id) == null) return false;
        hashes.remove(id);
        save();
        return true;
    }

    /** Forgets every phone: the pairing QR code is the only way in again. */
    synchronized void revokeAll() {
        if (devices.isEmpty()) return;
        devices.clear();
        hashes.clear();
        save();
    }

    /** The trusted phones, oldest pairing first. */
    synchronized List<Device> list() {
        List<Device> out = new ArrayList<>(devices.values());
        Collections.sort(out, (a, b) -> Long.compare(a.createdAt, b.createdAt));
        return out;
    }

    synchronized int count() {
        return devices.size();
    }

    /** Notes that the phone is around; written to storage at most every few minutes. */
    synchronized void seen(String id, long nowMs) {
        Device d = devices.get(id);
        if (d == null || nowMs - d.lastSeen < SEEN_WRITE_INTERVAL_MS) return;
        d.lastSeen = nowMs;
        save();
    }

    /** A name the owner can read on the TV: trimmed, control characters dropped, bounded. */
    static String cleanName(String raw) {
        if (raw == null) return "";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < raw.length() && out.length() < MAX_NAME_LENGTH; i++) {
            char c = raw.charAt(i);
            if (c >= 0x20 && c != 0x7F) out.append(c);
        }
        return out.toString().trim();
    }

    private void load() {
        String json = storage.load();
        if (json == null || json.trim().isEmpty()) {
            salt = RemoteCrypto.randomHex(random, 16);
            return;
        }
        try {
            JSONObject root = new JSONObject(json);
            salt = root.optString("salt", "");
            if (!RemoteCrypto.isHex(salt, 16, 64)) salt = RemoteCrypto.randomHex(random, 16);
            JSONArray rows = root.optJSONArray("devices");
            if (rows == null) return;
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                String id = row.optString("id", null);
                if (!RemoteCrypto.isHex(id, 8, 64)) continue;
                List<String> list = new ArrayList<>();
                JSONArray old = row.optJSONArray("hashes");
                if (old != null) {
                    for (int j = 0; j < old.length(); j++) {
                        String h = old.optString(j, null);
                        if (RemoteCrypto.isHex(h, 16, 128)) list.add(h);
                    }
                } else {
                    // Documents written by earlier versions kept one "hash" string.
                    String single = row.optString("hash", null);
                    if (RemoteCrypto.isHex(single, 16, 128)) list.add(single);
                }
                if (list.isEmpty()) continue;
                devices.put(id, new Device(id, cleanName(row.optString("name", "")),
                        row.optLong("created", 0), row.optLong("seen", 0)));
                hashes.put(id, list);
            }
        } catch (JSONException e) {
            // A damaged document starts over: no phone is trusted until it pairs again.
            devices.clear();
            hashes.clear();
            salt = RemoteCrypto.randomHex(random, 16);
        }
    }

    private void save() {
        try {
            JSONObject root = new JSONObject();
            root.put("salt", salt);
            JSONArray rows = new JSONArray();
            for (Device d : list()) {
                JSONObject row = new JSONObject();
                row.put("id", d.id);
                row.put("name", d.name);
                JSONArray list = new JSONArray();
                for (String hash : hashes.get(d.id)) list.put(hash);
                row.put("hashes", list);
                row.put("created", d.createdAt);
                row.put("seen", d.lastSeen);
                rows.put(row);
            }
            root.put("devices", rows);
            storage.save(root.toString());
        } catch (JSONException ignored) {
            // JSONObject.put with plain values does not throw; nothing to recover from here.
        }
    }
}
