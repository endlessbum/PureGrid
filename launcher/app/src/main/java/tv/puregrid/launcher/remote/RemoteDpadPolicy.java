package tv.puregrid.launcher.remote;

/**
 * Where a phone's DPAD direction (or OK) goes. Pure decision logic, so the tests can check the
 * promise:
 *
 * <ul>
 *   <li>While a PureGrid screen is in front, the key keeps going through that screen's own key
 *       path — exactly what the physical remote sends — and no accessibility service is needed.</li>
 *   <li>In a third-party app on Android 13+ (API 33), where the {@code GLOBAL_ACTION_DPAD_*}
 *       actions exist, the key goes through the enabled PureGrid accessibility service.</li>
 *   <li>Below API 33 there is no legitimate system-wide key route for a regular app (injecting
 *       events needs the signature-level {@code INJECT_EVENTS} permission or root), so the
 *       command is honestly reported as unavailable.</li>
 * </ul>
 *
 * The numeric values are {@code AccessibilityService.GLOBAL_ACTION_DPAD_UP/DOWN/LEFT/RIGHT/CENTER}
 * (16–20, added in API 33). They are spelled out here because this class must stay pure JVM so the
 * routing and the mapping can be unit-tested without Android; the controller compares them against
 * the {@code GLOBAL_ACTION_*} constants' values, which the tests pin down.
 */
final class RemoteDpadPolicy {
    enum Route {LAUNCHER, ACCESSIBILITY, UNAVAILABLE}

    /** {@code AccessibilityService.GLOBAL_ACTION_DPAD_UP}, API 33+. */
    static final int ACTION_UP = 16;
    /** {@code AccessibilityService.GLOBAL_ACTION_DPAD_DOWN}, API 33+. */
    static final int ACTION_DOWN = 17;
    /** {@code AccessibilityService.GLOBAL_ACTION_DPAD_LEFT}, API 33+. */
    static final int ACTION_LEFT = 18;
    /** {@code AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT}, API 33+. */
    static final int ACTION_RIGHT = 19;
    /** {@code AccessibilityService.GLOBAL_ACTION_DPAD_CENTER}, API 33+. */
    static final int ACTION_CENTER = 20;

    private RemoteDpadPolicy() {}

    /** True for the five navigation directions an accessibility service can perform system-wide. */
    static boolean isDpad(RemoteCommand command) {
        return globalAction(command) >= 0;
    }

    /** The {@code GLOBAL_ACTION_DPAD_*} value behind a command, or -1 when it has none. */
    static int globalAction(RemoteCommand command) {
        if (command == null) return -1;
        switch (command) {
            case UP: return ACTION_UP;
            case DOWN: return ACTION_DOWN;
            case LEFT: return ACTION_LEFT;
            case RIGHT: return ACTION_RIGHT;
            case OK: return ACTION_CENTER;
            default: return -1;
        }
    }

    /**
     * The route for one DPAD command. {@code launcherScreenResumed} mirrors the Back promise —
     * a resumed PureGrid screen always wins; {@code accessibilityServiceConnected} says the
     * unified PureGrid service is enabled; {@code sdkInt} is the device's API level.
     *
     * <p>The caller owns {@code launcherScreenResumed}: it must be true only while the launcher
     * route is still open for this command. Once {@code dispatchToLauncher} has refused the key
     * (no screen, no window focus, a queued detach), the caller passes false even if an
     * activity is still registered — re-asking with true would re-select LAUNCHER and strand the
     * accessibility fallback. The controller's DPAD fallback does exactly that.
     */
    static Route route(RemoteCommand command, boolean launcherScreenResumed,
                       boolean accessibilityServiceConnected, int sdkInt) {
        if (!isDpad(command)) return Route.UNAVAILABLE;
        if (launcherScreenResumed) return Route.LAUNCHER;
        if (accessibilityServiceConnected && sdkInt >= 33) return Route.ACCESSIBILITY;
        return Route.UNAVAILABLE;
    }

    /**
     * Whether {@code actionId} (an {@code AccessibilityAction.getId()} from
     * {@code getSystemActions()}) is the global action for {@code command}. The global-action
     * ints and the {@code AccessibilityAction} ids are the same numbering — each
     * {@code ACTION_DPAD_*} on a node is built with the matching {@code GLOBAL_ACTION_DPAD_*}
     * value — so this is a plain comparison. -1 (no global action) never matches.
     */
    static boolean supports(RemoteCommand command, int actionId) {
        int action = globalAction(command);
        return action >= 0 && action == actionId;
    }
}
