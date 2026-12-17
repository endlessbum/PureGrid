package tv.puregrid.launcher.remote;

import java.util.HashMap;
import java.util.Map;

/**
 * The per-connection and per-address limits that keep a phone from replaying old commands or
 * flooding the TV. Pure decision logic, no Android calls, so the tests drive what the server runs.
 *
 * Sequence numbers: every command a page sends carries a number that grows with every message of
 * that WebSocket connection, and the server accepts only strictly growing ones. A command captured
 * on the network and sent again carries the number it had, so the replay is dropped. A new
 * connection starts a new guard, so a page reload or a reconnect is never mistaken for a replay.
 */
final class RemoteGuard {
    /** Messages a connection may send in one burst, before the steady rate below applies. */
    static final int BURST = 150;
    /** Messages per second a connection may keep sending after the burst. A held button repeats
     *  at 10 a second; even a very fast typist stays far below this. */
    static final int PER_SECOND = 60;

    private long lastSeq = -1;
    private int tokens = BURST;
    private long lastRefill;

    /** True when {@code seq} is a fresh sequence number for this connection. */
    synchronized boolean acceptSequence(Long seq) {
        if (seq == null || seq <= lastSeq) return false;
        lastSeq = seq;
        return true;
    }

    /** Token bucket: true while the connection stays inside the message rate. */
    synchronized boolean allowRate(long nowMs) {
        if (lastRefill == 0) lastRefill = nowMs;
        tokens = Math.min(BURST, tokens + (int) ((nowMs - lastRefill) * PER_SECOND / 1000));
        lastRefill = nowMs;
        if (tokens <= 0) return false;
        tokens--;
        return true;
    }
}
