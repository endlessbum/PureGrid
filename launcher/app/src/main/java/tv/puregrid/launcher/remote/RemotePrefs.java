package tv.puregrid.launcher.remote;

/** The remote's keys in the launcher's settings file ({@code launcher_settings}). */
final class RemotePrefs {
    static final String PREFS = "launcher_settings";
    /** The owner turned the phone remote on: the server starts with the launcher. */
    static final String KEY_ENABLED = "remote_enabled";
    /** The owner allows typing into other apps' fields through the remote keyboard. */
    static final String KEY_IME = "remote_ime";
    /** Four hex digits that tell this TV apart on the local network (the mDNS name). */
    static final String KEY_HOST_ID = "remote_host_id";

    private RemotePrefs() {}

    static boolean enabled(android.content.Context ctx) {
        return ctx.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, false);
    }

    static boolean imeWanted(android.content.Context ctx) {
        return ctx.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
                .getBoolean(KEY_IME, false);
    }
}
