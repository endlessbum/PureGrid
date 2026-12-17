package tv.puregrid.launcher.remote;

import android.view.KeyEvent;

/**
 * One button of the web remote, as the phone names it on the wire ({@code "k": "UP"}).
 *
 * The split that matters for dispatch: a launcher key is delivered to the launcher's own window
 * through its normal key path (exactly what the physical remote's key does), a system key works
 * from wherever the TV is — volume is the system mixer's, Home and Back have system-wide paths.
 * Package-visible: only the remote module uses it.
 */
enum RemoteCommand {
    UP(KeyEvent.KEYCODE_DPAD_UP),
    DOWN(KeyEvent.KEYCODE_DPAD_DOWN),
    LEFT(KeyEvent.KEYCODE_DPAD_LEFT),
    RIGHT(KeyEvent.KEYCODE_DPAD_RIGHT),
    OK(KeyEvent.KEYCODE_DPAD_CENTER),
    BACK(KeyEvent.KEYCODE_BACK),
    HOME(KeyEvent.KEYCODE_HOME),
    MENU(KeyEvent.KEYCODE_MENU),
    SEARCH(-1),
    VOLUME_UP(KeyEvent.KEYCODE_VOLUME_UP),
    VOLUME_DOWN(KeyEvent.KEYCODE_VOLUME_DOWN),
    MUTE(-1);

    /** The Android keycode behind the button, or -1 for the ones with no key of their own. */
    final int keyCode;

    RemoteCommand(int keyCode) {
        this.keyCode = keyCode;
    }

    /** The wire name for a command, or null when the string is not one of ours. */
    static RemoteCommand parse(String name) {
        if (name == null) return null;
        for (RemoteCommand c : values()) {
            if (c.name().equals(name)) return c;
        }
        return null;
    }

    /** True while the launcher's own window must receive it (navigation, OK, the Menu key). */
    boolean launcherKey() {
        return this != BACK && this != HOME && this != VOLUME_UP && this != VOLUME_DOWN && this != MUTE;
    }

    /** Only directions and volume may repeat while held: MUTE, Back, Home, Menu and Search
     *  are one-shot actions and must never fire dozens of times under a finger. */
    boolean canRepeat() {
        return this == UP || this == DOWN || this == LEFT || this == RIGHT
                || this == VOLUME_UP || this == VOLUME_DOWN;
    }

    /** True when a key code exists that the launcher's key path understands. */
    boolean hasKeyCode() {
        return keyCode >= 0;
    }
}
