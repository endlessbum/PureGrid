package tv.puregrid.launcher.remote;

/**
 * Pure decisions for a phone key: whether the TV really handled it, and whether a refused command
 * may take the system fallback. Shared by the real controller and its JVM tests.
 *
 * <p>A key is not "done" just because it was sent. The controller now checks what
 * {@code Activity.dispatchKeyEvent} returned; a timeout of the main thread is UNKNOWN and is
 * reported as unavailable, never claimed as a success — and never retried on a second route,
 * because the queued work may still act and a retry could act twice.
 */
final class RemoteDispatchPolicy {
    enum State {ACTED, REFUSED, UNKNOWN}

    private RemoteDispatchPolicy() { }

    /** null means the main thread did not answer in time: UNKNOWN, never a success. */
    static State of(Boolean answered) {
        if (answered == null) return State.UNKNOWN;
        return answered ? State.ACTED : State.REFUSED;
    }

    /** A tap counts as handled when either ACTION_DOWN or ACTION_UP was consumed; a repeat has only DOWN. */
    static boolean handled(boolean down, boolean up) {
        return down || up;
    }

    /** Only a refused command may fall back; UNKNOWN must not (the first route is still queued). */
    static boolean mayFallback(RemoteCommand command, State primary) {
        if (primary != State.REFUSED) return false;
        return command == RemoteCommand.BACK || command == RemoteCommand.HOME
                || RemoteDpadPolicy.isDpad(command);
    }

    /** The phone is told "unavailable" for UNKNOWN: honest, and no second execution. */
    static boolean result(State primary, boolean fallbackActed) {
        if (primary == State.ACTED) return true;
        if (primary == State.UNKNOWN) return false;
        return fallbackActed;
    }
}
