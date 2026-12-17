package tv.puregrid.launcher;

/**
 * The focus move along the top bar: which button comes next in the direction a key names. Pure
 * logic, so the JVM tests can pin it.
 *
 * <p>The bar walks the focus along itself instead of leaving it to the platform's focus search:
 * that search does not answer a synthetic key (the one the phone remote injects) reliably, and
 * the bar's buttons would then not move at all.
 */
final class TopBarNavigation {
    private TopBarNavigation() { }

    /**
     * The index of the next button that can take the focus, starting at {@code from} and walking
     * in the direction {@code step} (-1 towards the start of the bar, +1 away from it). -1 when
     * the bar ends without one — the focus then stays where it is.
     */
    static int nextIndex(boolean[] focusable, int from, int step) {
        if (focusable == null || from < 0 || from >= focusable.length) return -1;
        if (step == 0) return -1;
        for (int i = from + step; i >= 0 && i < focusable.length; i += step) {
            if (focusable[i]) return i;
        }
        return -1;
    }
}
