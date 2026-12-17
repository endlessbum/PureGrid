package tv.puregrid.launcher.remote;

import java.security.SecureRandom;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Moves an already trusted phone from one browser origin to another without scanning the QR code.
 *
 * localStorage belongs to an origin: a phone that first opened {@code http://192.168.1.5:8765}
 * has no saved secret at {@code http://puregrid-a1b2.local:8765}. A short-lived, single-use
 * migration token is issued on the *old* origin after the phone proves its saved secret, and
 * redeemed on the *new* origin, where the TV hands out a freshly rotated secret for the same
 * device id. The token is not a device credential: it cannot navigate, is good for one minute,
 * and is spent on first use.
 */
final class RemoteMigration {
    static final long TTL_MS = 60_000L;

    private static final class Ticket {
        final String deviceId;
        final long at;

        Ticket(String deviceId, long at) {
            this.deviceId = deviceId;
            this.at = at;
        }
    }

    private final SecureRandom random;
    private final java.util.function.LongSupplier clock;
    private final Map<String, Ticket> tickets = new ConcurrentHashMap<>();

    RemoteMigration(SecureRandom random, java.util.function.LongSupplier clock) {
        this.random = random;
        this.clock = clock;
    }

    /** A one-minute ticket tied to an already authenticated device. */
    String issue(String deviceId) {
        if (deviceId == null) return null;
        expire();
        String token;
        do {
            token = RemoteCrypto.randomHex(random, 24);
        } while (tickets.containsKey(token));
        tickets.put(token, new Ticket(deviceId, clock.getAsLong()));
        return token;
    }

    /** Spends the ticket; the device id is returned once, or null when it is unknown/expired. */
    String redeem(String token) {
        if (token == null) return null;
        expire();
        Ticket ticket = tickets.remove(token);
        return ticket == null ? null : ticket.deviceId;
    }

    /** How many tickets are still waiting; useful in tests and for a hard cap. */
    int pendingCount() {
        expire();
        return tickets.size();
    }

    private void expire() {
        long now = clock.getAsLong();
        Iterator<Map.Entry<String, Ticket>> it = tickets.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue().at > TTL_MS) it.remove();
        }
    }
}
