package tv.puregrid.launcher.remote;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pairing in one place: the one-time token inside the QR code, the requests waiting for the
 * owner's answer on the TV, and the limit on wrong tokens per phone.
 *
 * The QR code never carries anything that stays valid: it carries a token that lives five
 * minutes and admits one phone, and even then the owner must allow it on the TV. Only after that
 * does the phone receive its own long-lived secret (see {@link RemoteDeviceStore}).
 *
 * Pure logic: the TV screen asks for a token and answers requests; the tests drive the same
 * object with their own clock.
 */
final class RemotePairingManager {
    /** How long the QR code's token admits a phone. */
    static final long TOKEN_TTL_MS = 5 * 60_000L;
    /** How long a request waits for the owner before it is forgotten. */
    static final long PENDING_TTL_MS = 2 * 60_000L;
    /** Requests that may wait for the owner at once; a fourth is refused outright. */
    static final int MAX_PENDING = 3;
    /** How long the QR code is good: the TV screen asks for a new token this often. */
    static final long TOKEN_ROTATE_MS = 2 * 60_000L;

    enum Result {OK, BAD_TOKEN, TOO_MANY_PENDING, BLOCKED}

    /** What {@link #request} decided, and the request it opened when it decided OK. */
    static final class Request {
        final Result result;
        final Pending pending;

        Request(Result result, Pending pending) {
            this.result = result;
            this.pending = pending;
        }
    }

    /** One phone waiting for the owner's answer on the TV. */
    static final class Pending {
        final String id;
        final String name;
        final String ip;
        final long at;

        Pending(String id, String name, String ip, long at) {
            this.id = id;
            this.name = name;
            this.ip = ip;
            this.at = at;
        }
    }

    interface Clock {
        long now();
    }

    private final SecureRandom random;
    private final Clock clock;
    private final RemoteFailureLimiter limiter;
    private String token;
    private long tokenAt;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    RemotePairingManager(SecureRandom random, Clock clock, RemoteFailureLimiter limiter) {
        this.random = random;
        this.clock = clock;
        this.limiter = limiter;
    }

    /** A fresh one-time token for the QR code; the previous token stops working at once. */
    synchronized String newToken() {
        token = RemoteCrypto.randomHex(random, 16);
        tokenAt = clock.now();
        return token;
    }

    /** True when a phone may try to pair: a token exists and has not timed out. */
    private boolean tokenOpen(long nowMs) {
        return token != null && nowMs - tokenAt < TOKEN_TTL_MS;
    }

    /**
     * A phone presenting {@code token}. OK means a request now waits on the TV screen (it is in
     * the answer); the other results say why nothing is waiting. A wrong token counts against
     * the phone's address.
     */
    Request request(String token, String name, String ip) {
        long now = clock.now();
        // Check, spend and open the request as one operation: two phones scanning the same QR
        // code at the same instant cannot both get a pending request.
        synchronized (this) {
            if (!limiter.allowed(ip, now)) return new Request(Result.BLOCKED, null);
            if (!tokenOpen(now) || !RemoteCrypto.equalsConstant(this.token, token)) {
                limiter.strike(ip, now);
                return new Request(Result.BAD_TOKEN, null);
            }
            if (pending.size() >= MAX_PENDING) return new Request(Result.TOO_MANY_PENDING, null);
            Pending p;
            do {
                p = new Pending(RemoteCrypto.randomHex(random, 8),
                        RemoteDeviceStore.cleanName(name), ip, now);
            } while (pending.containsKey(p.id));
            pending.put(p.id, p);
            // One token = one first pairing, spent when the request is raised and not when the
            // owner taps Allow. The TV screen paints a fresh token immediately.
            this.token = null;   // not the method parameter of the same name
            this.tokenAt = 0;
            return new Request(Result.OK, p);
        }
    }

    /** The requests waiting for the owner, oldest first. Expired ones are left for
     *  {@link #takeExpired()} so their WebSocket can be closed and the TV prompt dismissed by
     *  the same code path that handles an explicit refusal. */
    List<Pending> pending() {
        List<Pending> out = new ArrayList<>(pending.values());
        out.sort((a, b) -> Long.compare(a.at, b.at));
        return out;
    }

    /** Takes the request {@code id} off the list once it was answered (either way); null when
     *  it no longer exists, so a prompt answered twice cannot pair a phone twice. */
    Pending take(String id) {
        return id == null ? null : pending.remove(id);
    }

    /** A snapshot of expired requests. Nothing is removed here: the server's single completion
     *  path removes each request exactly once, so heartbeat cannot race an approve/deny into a
     *  dead "already taken" branch. */
    List<Pending> takeExpired() {
        long now = clock.now();
        List<Pending> expired = new ArrayList<>();
        for (Pending p : pending.values()) {
            if (now - p.at > PENDING_TTL_MS) expired.add(p);
        }
        return expired;
    }

    /** The single removal operation used by approve, deny, timeout and disconnect. */
    synchronized Pending removePending(String id) {
        return id == null ? null : pending.remove(id);
    }

    /** Whether {@code id} is still an open request (a prompt answered after it timed out is not). */
    boolean isPending(String id) {
        return id != null && pending.containsKey(id);
    }

    /** The token the current QR code carries (never a phone's secret). */
    synchronized String token() {
        return token;
    }

}
