package tv.puregrid.launcher.remote;

/**
 * The pure decision behind switching the TV's keyboard. Android's Settings.Secure calls stay in
 * {@link RemoteIme}; this class makes the policy testable: the remote keyboard is the default
 * only while the owner wants it and a trusted phone is connected, and the previous keyboard is
 * always restored when either condition stops holding.
 */
final class RemoteImePolicy {
    enum Action {MAKE_DEFAULT, RESTORE, NONE}

    /** Main-thread state from prefs, the system IME list and the phone connection. */
    static Action decide(boolean wanted, boolean knownToSystem, boolean mayWriteSettings,
                         boolean trustedPhoneConnected) {
        if (!mayWriteSettings) return Action.NONE;
        if (!wanted || !knownToSystem || !trustedPhoneConnected) return Action.RESTORE;
        return Action.MAKE_DEFAULT;
    }
}
