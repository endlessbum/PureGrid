package tv.puregrid.launcher.remote;

import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.util.Log;

/**
 * The remote keyboard's place in the system: whether the owner turned it on, whether Android
 * knows it, and the switching that makes it usable.
 *
 * Other apps' text fields can only be reached by an input method, so {@link RemoteImeService}
 * has to be the active keyboard while a phone types into one. Android only lets the *default*
 * input method see the focused field, so while a trusted phone is connected the remote keyboard
 * is made the default, and the keyboard the owner had before is put back when the phone leaves.
 * That switch is a system setting: it works because the install script already granted this
 * launcher WRITE_SECURE_SETTINGS. Without that grant nothing is forced — the screen tells the
 * owner how to enable the keyboard in the TV's own settings instead.
 */
public final class RemoteIme {
    /** The keyboard the owner had before a phone connection switched to the remote keyboard. */
    private static final String PREF_PREVIOUS = "remote_ime_previous";

    private RemoteIme() {}

    /** Android's id for the remote keyboard, as the system settings spell it. */
    static String id(Context ctx) {
        return new ComponentName(ctx.getPackageName(), RemoteImeService.class.getName())
                .flattenToShortString();
    }

    /** Whether the system's list of enabled input methods has the remote keyboard. */
    static boolean knownToSystem(Context ctx) {
        return listContains(Settings.Secure.getString(ctx.getContentResolver(),
                Settings.Secure.ENABLED_INPUT_METHODS), id(ctx));
    }

    /** True when this launcher may change the system's settings (granted by the install script). */
    static boolean mayWriteSettings(Context ctx) {
        return ctx.checkPermission("android.permission.WRITE_SECURE_SETTINGS",
                android.os.Process.myPid(), android.os.Process.myUid())
                == PackageManager.PERMISSION_GRANTED;
    }

    /** Adds or removes the remote keyboard in the system's enabled list; false when refused. */
    static boolean setKnownToSystem(Context ctx, boolean enabled) {
        if (!mayWriteSettings(ctx)) return false;
        try {
            String current = Settings.Secure.getString(ctx.getContentResolver(),
                    Settings.Secure.ENABLED_INPUT_METHODS);
            String mine = id(ctx);
            boolean has = listContains(current, mine);
            if (has == enabled) return true;
            String next;
            if (enabled) {
                next = current == null || current.trim().isEmpty() ? mine : current + ":" + mine;
            } else {
                StringBuilder out = new StringBuilder();
                for (String part : current.split(":")) {
                    if (!part.equals(mine) && !part.isEmpty()) {
                        if (out.length() > 0) out.append(':');
                        out.append(part);
                    }
                }
                next = out.toString();
            }
            // Removing the last keyboard would leave the TV with no way to type at all.
            if (next.isEmpty()) return false;
            return Settings.Secure.putString(ctx.getContentResolver(),
                    Settings.Secure.ENABLED_INPUT_METHODS, next);
        } catch (RuntimeException e) {
            Log.w("PureGridRemote", "cannot change enabled input methods", e);
            return false;
        }
    }

    /** Whether the remote keyboard is the default input method right now. */
    static boolean isDefault(Context ctx) {
        return id(ctx).equals(Settings.Secure.getString(ctx.getContentResolver(),
                Settings.Secure.DEFAULT_INPUT_METHOD));
    }

    /** Makes the remote keyboard the default, remembering the keyboard it replaces. */
    static boolean makeDefault(Context ctx) {
        if (!knownToSystem(ctx) || !mayWriteSettings(ctx)) return false;
        SharedPreferences prefs = ctx.getSharedPreferences(RemotePrefs.PREFS, Context.MODE_PRIVATE);
        String current = Settings.Secure.getString(ctx.getContentResolver(),
                Settings.Secure.DEFAULT_INPUT_METHOD);
        try {
            if (!id(ctx).equals(current)) {
                if (current != null && !current.isEmpty()) {
                    prefs.edit().putString(PREF_PREVIOUS, current).apply();
                }
                return Settings.Secure.putString(ctx.getContentResolver(),
                        Settings.Secure.DEFAULT_INPUT_METHOD, id(ctx));
            }
            // Already ours after a process restart: there may be no saved predecessor, but we
            // must still have somewhere to go back to when the last phone leaves.
            if (prefs.getString(PREF_PREVIOUS, null) == null) {
                prefs.edit().putString(PREF_PREVIOUS, firstOtherKeyboard(ctx)).apply();
            }
            return true;
        } catch (RuntimeException e) {
            Log.w("PureGridRemote", "cannot switch the default input method", e);
            return false;
        }
    }

    /** Puts the owner's own keyboard back, unless the owner picked another one meanwhile. */
    public static void restoreDefault(Context ctx) {
        if (!isDefault(ctx) || !mayWriteSettings(ctx)) return;
        SharedPreferences prefs = ctx.getSharedPreferences(RemotePrefs.PREFS, Context.MODE_PRIVATE);
        String previous = prefs.getString(PREF_PREVIOUS, null);
        if (previous == null || previous.equals(id(ctx))) {
            previous = firstOtherKeyboard(ctx);
        }
        if (previous == null) return;
        try {
            Settings.Secure.putString(ctx.getContentResolver(),
                    Settings.Secure.DEFAULT_INPUT_METHOD, previous);
            prefs.edit().remove(PREF_PREVIOUS).apply();
        } catch (RuntimeException e) {
            Log.w("PureGridRemote", "cannot restore the default input method", e);
        }
    }

    /** Called when the screen returns from system settings or the phone count changes. */
    static void sync(Context ctx, boolean trustedPhoneConnected) {
        boolean may = mayWriteSettings(ctx);
        RemoteImePolicy.Action action = RemoteImePolicy.decide(
                RemotePrefs.imeWanted(ctx), knownToSystem(ctx), may, trustedPhoneConnected);
        if (action == RemoteImePolicy.Action.MAKE_DEFAULT) makeDefault(ctx);
        else if (action == RemoteImePolicy.Action.RESTORE) restoreDefault(ctx);
    }

    /** The owner's choice from the settings screen, also used on turning the feature off. */
    static void setWanted(Context ctx, boolean wanted) {
        ctx.getSharedPreferences(RemotePrefs.PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(RemotePrefs.KEY_IME, wanted).apply();
        if (!wanted) restoreDefault(ctx);
    }

    /** A reasonable fallback when the previous keyboard was never recorded. */
    private static String firstOtherKeyboard(Context ctx) {
        String list = Settings.Secure.getString(ctx.getContentResolver(),
                Settings.Secure.ENABLED_INPUT_METHODS);
        if (list == null) return null;
        for (String part : list.split(":")) {
            if (!part.isEmpty() && !part.equals(id(ctx))) return part;
        }
        return null;
    }

    private static boolean listContains(String list, String id) {
        if (list == null || id == null) return false;
        for (String part : list.split(":")) {
            if (part.equals(id)) return true;
        }
        return false;
    }
}
