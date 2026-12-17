package tv.puregrid.launcher.remote;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Counts failed attempts per key (a phone's address, a token) inside a sliding window and tells
 * when the key has had too many: the pairing token has 128 random bits, but a locked door should
 * not answer guesses all day either. Pure logic; the caller supplies the clock.
 */
final class RemoteFailureLimiter {
    /** Failures allowed inside the window. */
    static final int MAX_FAILURES = 6;
    /** How long one failure is remembered. */
    static final long WINDOW_MS = 10 * 60_000L;

    private final Map<String, Integer> strikes = new HashMap<>();
    private final Map<String, Long> windowStart = new HashMap<>();

    /** Records one failure for {@code key}. */
    synchronized void strike(String key, long nowMs) {
        expire(nowMs);
        Long since = windowStart.get(key);
        if (since == null) {
            windowStart.put(key, nowMs);
            strikes.put(key, 1);
            return;
        }
        Integer n = strikes.get(key);
        strikes.put(key, (n == null ? 0 : n) + 1);
    }

    /** True while {@code key} may try again (it has fewer than {@link #MAX_FAILURES} failures). */
    synchronized boolean allowed(String key, long nowMs) {
        expire(nowMs);
        Integer n = strikes.get(key);
        return n == null || n < MAX_FAILURES;
    }

    /** Drops failures older than the window; keys with none left are forgotten. */
    private void expire(long nowMs) {
        Iterator<Map.Entry<String, Long>> it = windowStart.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Long> e = it.next();
            if (nowMs - e.getValue() > WINDOW_MS) {
                strikes.remove(e.getKey());
                it.remove();
            }
        }
    }
}
