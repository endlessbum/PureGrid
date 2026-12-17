package tv.puregrid.launcher;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

/**
 * Unified accessibility service for PureGrid remote control.
 *
 * Combines the former HomeKeyService and InputKeyService into a single service that
 * requests flagRequestFilterKeyEvents once. Handles:
 * - Alternative Home button (KEYCODE_ALL_APPS on Xiaomi remotes)
 * - Input button (KEYCODE_TV) to open the system input switcher
 * - Configurable Settings, Inputs, and VPN buttons via scancode/keycode arrays
 *
 * Both former services shared the same key filter, so this one service replaces them:
 * enabling it (see build-and-install) turns on Home, Input and the configurable keys at
 * once, and {@link tv.puregrid.launcher.remote.RemoteCommandController} uses it for the
 * phone remote's system-wide Home/Back GLOBAL_ACTIONs — and, on Android 13+, for the
 * {@code GLOBAL_ACTION_DPAD_*} directions and OK in third-party apps.
 *
 * Enable over adb:
 *   settings put secure enabled_accessibility_services tv.puregrid.launcher/.PureGridAccessibilityService
 *   settings put secure accessibility_enabled 1
 */
public class PureGridAccessibilityService extends AccessibilityService {

    /** How long the Home button must be held to count as "get me out of here" and open the system
     *  Home picker instead of the launcher. */
    private static final long HOME_HOLD_MS = 1200;

    /** Pure key decision, no Android calls: what the service should do with a key event. */
    static final int PASS = 0;           // not ours: the system handles the key
    static final int SETTINGS = 1;       // consumed; effect on a clean ACTION_UP
    static final int INPUTS = 2;
    static final int VPN = 3;
    static final int HOME = 4;           // short Home press while this launcher owns Home
    static final int HOME_PICKER = 5;    // held Home: the door out of a broken launcher
    static final int ALL_APPS_HOME = 6;  // KEYCODE_ALL_APPS treated as Home
    static final int TV_INPUT = 7;       // KEYCODE_TV for input switcher

    /** The button decision for one key event, before any side effect.
     *  The group tables are indexed {@code {settings, inputs, vpn}}; a group matches when
     *  the event's keycode or scancode is in its table (settings also matches KEYCODE_SETTINGS). */
    static int decide(int keyCode, int scanCode, int action, boolean canceled,
                      long downTime, long eventTime, boolean ownsHome,
                      int[][] scancodes, int[][] keycodes) {
        for (int code : keycodes[0]) if (keyCode == code) return SETTINGS;
        for (int code : scancodes[0]) if (scanCode == code) return SETTINGS;
        if (keyCode == KeyEvent.KEYCODE_SETTINGS) return SETTINGS;
        for (int code : keycodes[1]) if (keyCode == code) return INPUTS;
        for (int code : scancodes[1]) if (scanCode == code) return INPUTS;
        for (int code : keycodes[2]) if (keyCode == code) return VPN;
        for (int code : scancodes[2]) if (scanCode == code) return VPN;
        if (keyCode == KeyEvent.KEYCODE_HOME) {
            if (action != KeyEvent.ACTION_UP || canceled) return PASS;
            if (eventTime - downTime >= HOME_HOLD_MS) return HOME_PICKER;
            return ownsHome ? HOME : PASS;
        }
        if (keyCode == KeyEvent.KEYCODE_ALL_APPS) {
            if (action == KeyEvent.ACTION_UP && !canceled && !ownsHome) return PASS;
            return ALL_APPS_HOME;
        }
        if (keyCode == KeyEvent.KEYCODE_TV) {
            return TV_INPUT;
        }
        return PASS;
    }

    private int[] settingsScancodes = new int[0];
    private int[] settingsKeycodes = new int[0];
    private int[] inputsScancodes = new int[0];
    private int[] inputsKeycodes = new int[0];
    private int[] vpnScancodes = new int[0];
    private int[] vpnKeycodes = new int[0];

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        tv.puregrid.launcher.remote.RemoteCommandController.get().accessibilityConnected(this);
        try {
            settingsScancodes = getResources().getIntArray(R.array.settings_key_scancodes);
            settingsKeycodes = getResources().getIntArray(R.array.settings_key_keycodes);
        } catch (Throwable t) {
            android.util.Log.e("PureGridKeys", "settings key config unreadable", t);
        }
        try {
            inputsScancodes = getResources().getIntArray(R.array.inputs_key_scancodes);
            inputsKeycodes = getResources().getIntArray(R.array.inputs_key_keycodes);
        } catch (Throwable t) {
            android.util.Log.e("PureGridKeys", "inputs key config unreadable", t);
        }
        try {
            vpnScancodes = getResources().getIntArray(R.array.vpn_key_scancodes);
            vpnKeycodes = getResources().getIntArray(R.array.vpn_key_keycodes);
        } catch (Throwable t) {
            android.util.Log.e("PureGridKeys", "vpn key config unreadable", t);
        }
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        int scanCode = event.getScanCode();
        int action = event.getAction();
        boolean canceled = event.isCanceled();
        long downTime = event.getDownTime();
        long eventTime = event.getEventTime();
        boolean ownsHome = ownsHome();

        int what = decide(keyCode, scanCode, action, canceled, downTime, eventTime, ownsHome,
                new int[][]{settingsScancodes, inputsScancodes, vpnScancodes},
                new int[][]{settingsKeycodes, inputsKeycodes, vpnKeycodes});

        boolean up = action == KeyEvent.ACTION_UP && !canceled;

        switch (what) {
            case SETTINGS:
                if (up) startActivitySafe(new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return true;
            case INPUTS:
                if (up) {
                    Intent i = new Intent().setClassName(getPackageName(), "tv.puregrid.launcher.MainActivity")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                                    | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                            .putExtra("open_inputs", true);
                    startActivitySafe(i);
                }
                return true;
            case VPN:
                if (up) {
                    Intent i = new Intent("tv.puregrid.launcher.ACTION_TOGGLE_VPN").setPackage(getPackageName());
                    sendBroadcast(i);
                }
                return true;
            case HOME_PICKER:
                startActivitySafe(new Intent(Settings.ACTION_HOME_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return true;
            case HOME:
                Intent i = new Intent().setClassName(getPackageName(), "tv.puregrid.launcher.MainActivity")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                                | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        .putExtra("collapse_all", true);
                startActivitySafe(i);
                return true;
            case ALL_APPS_HOME:
                if (up) {
                    Intent home = new Intent(Intent.ACTION_MAIN)
                            .addCategory(Intent.CATEGORY_HOME)
                            .setPackage(getPackageName())
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                    startActivitySafe(home);
                }
                return true;
            case TV_INPUT:
                if (up) {
                    try {
                        startActivity(new Intent("com.android.tv.action.VIEW_INPUTS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    } catch (android.content.ActivityNotFoundException ignored) {
                    }
                }
                return true;
            default:
                return false;
        }
    }

    private boolean ownsHome() {
        try {
            android.content.pm.ResolveInfo ri = getPackageManager().resolveActivity(
                    new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                    android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
            return ri != null && ri.activityInfo != null
                    && getPackageName().equals(ri.activityInfo.packageName);
        } catch (Throwable t) {
            return false;
        }
    }

    private void startActivitySafe(Intent i) {
        try {
            startActivity(i);
        } catch (Exception e) {
            android.util.Log.w("PureGridKeys", "startActivity failed: " + i, e);
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        tv.puregrid.launcher.remote.RemoteCommandController.get().accessibilityDisconnected(this);
        super.onDestroy();
    }
}