package tv.puregrid.launcher.remote;

import android.accessibilityservice.AccessibilityService;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.os.Build;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.EditorInfo;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Where a phone's command becomes an action on the TV: the {@link RemoteControlServer.Sink} the
 * embedded server calls, and the bridge between the focused text field and the phones.
 *
 * Launcher keys are not a second navigation system. While a launcher screen is in front, the
 * command is handed to that screen as the same key the physical remote sends — through
 * {@link Activity#dispatchKeyEvent}, so the existing focus, launch and back logic does the work
 * and the phone cannot do anything the remote in the sofa cannot. Volume is the system mixer's,
 * and Home/Back for when another app is in front go through the unified PureGrid accessibility
 * service the owner may have enabled; without one, the launcher is simply brought forward and
 * Back is reported unavailable. On Android 13+ the same service also performs the DPAD
 * directions and OK in third-party apps ({@code GLOBAL_ACTION_DPAD_*}); below API 33 there is no
 * legitimate system-wide key route, so those commands are reported unavailable there.
 *
 * The server calls the Sink on its connection threads; everything that touches the UI runs on
 * the main thread, and the Sink waits briefly for the answer so the phone can be told whether
 * the command had any effect.
 */
public final class RemoteCommandController implements RemoteControlServer.Sink {
    private static final RemoteCommandController INSTANCE = new RemoteCommandController();
    /** How long a connection thread waits for the main thread's answer. */
    private static final long MAIN_THREAD_WAIT_MS = 400;

    private final Handler main = new Handler(Looper.getMainLooper());
    /** Launcher screens in front, innermost last; only the last one gets the keys. */
    private final ArrayDeque<WeakReference<Activity>> screens = new ArrayDeque<>();
    private WeakReference<AccessibilityService> accessibility = new WeakReference<>(null);
    private volatile WeakReference<Context> appContext = new WeakReference<>(null);
    private volatile WeakReference<RemoteTextChannel.Target> textTarget = new WeakReference<>(null);

    private RemoteCommandController() {}

    public static RemoteCommandController get() {
        return INSTANCE;
    }

    /** The service tells where system calls (volume, the Home intent) are made from. */
    public void init(Context app) {
        appContext = new WeakReference<>(app.getApplicationContext());
    }

    /** A launcher screen came to the front and may receive the remote's keys. */
    public void attach(Activity activity) {
        main.post(() -> {
            for (WeakReference<Activity> ref : screens) {
                if (ref.get() == activity) return;
            }
            screens.addLast(new WeakReference<>(activity));
        });
    }

    /** The screen left the front: its keys stop here. */
    public void detach(Activity activity) {
        main.post(() -> screens.removeIf(ref -> ref.get() == activity));
    }

    /** An enabled PureGrid accessibility service is running: it can act in any app's place. */
    public void accessibilityConnected(AccessibilityService service) {
        accessibility = new WeakReference<>(service);
    }

    public void accessibilityDisconnected(AccessibilityService service) {
        if (accessibility.get() == service) accessibility = new WeakReference<>(null);
    }

    // ---- Sink: called from the server's connection threads --------------------------------------

    @Override
    public boolean launcherKey(RemoteCommand command, boolean repeat) {
        // Back and Home belong to the launcher only while it is in front; otherwise they are
        // system keys and take the system path below. The result is what the Activity really
        // did — the phone must not be told "done" just because an event was sent.
        RemoteDispatchPolicy.State primary =
                RemoteDispatchPolicy.of(onMain(() -> dispatchToLauncher(command, repeat)));
        if (primary == RemoteDispatchPolicy.State.ACTED) return true;
        // UNKNOWN (the main thread did not answer) is reported as unavailable and never retried:
        // the queued work may still act, and a second route could act twice.
        if (!RemoteDispatchPolicy.mayFallback(command, primary)) return false;
        // The launcher refused it: Back, Home and, on Android 13+, the DPAD directions fall
        // through to the system path. Exactly one route ever acts on a command.
        RemoteDispatchPolicy.State system =
                RemoteDispatchPolicy.of(onMain(() -> systemOnMain(command)));
        return system == RemoteDispatchPolicy.State.ACTED;
    }

    @Override
    public boolean systemKey(RemoteCommand command) {
        // A timeout is UNKNOWN, not a success: the phone is told the button was unavailable.
        return RemoteDispatchPolicy.of(onMain(() -> systemOnMain(command)))
                == RemoteDispatchPolicy.State.ACTED;
    }

    @Override
    public boolean text(String operation, String value, int count) {
        Boolean acted = onMain(() -> {
            RemoteTextChannel.Target target = textTarget.get();
            if (target == null) return false;
            switch (operation) {
                case "compose":
                    target.compose(value);
                    break;
                case "commit":
                    target.commit(value);
                    break;
                case "delete":
                    target.delete(count);
                    break;
                case "cancel":
                    target.cancel();
                    break;
                default:
                    return false;
            }
            return true;
        });
        return acted != null && acted;
    }

    /** Runs {@code work} on the main thread and waits briefly; null when the main thread did not answer. */
    private Boolean onMain(Callable<Boolean> work) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                return work.call();
            } catch (Exception e) {
                return false;
            }
        }
        FutureTask<Boolean> task = new FutureTask<>(() -> {
            try {
                return work.call();
            } catch (RuntimeException e) {
                return false;
            }
        });
        if (!main.post(task)) return false;
        try {
            return task.get(MAIN_THREAD_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            // Not answered in time: the work is still queued and will run; report "acted".
            return null;
        }
    }

    /** The launcher screen a phone key belongs to, or null when none is alive. Main thread. */
    private Activity frontScreen() {
        Activity screen = null;
        for (WeakReference<Activity> ref : screens) {
            Activity a = ref.get();
            if (a != null) screen = a;
        }
        return screen != null && !screen.isFinishing() && !screen.isDestroyed() ? screen : null;
    }

    /**
     * Hands the key to the launcher screen in front, as the physical remote's key would arrive.
     * Returns what the Activity actually did — not merely that an event was sent.
     */
    private boolean dispatchToLauncher(RemoteCommand command, boolean repeat) {
        Activity screen = frontScreen();
        if (screen == null) return false;
        if (command == RemoteCommand.SEARCH) {
            if (!screen.hasWindowFocus()) return false;
            try {
                screen.startActivity(new Intent(screen, tv.puregrid.launcher.SearchActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        }
        // Back and Home belong to the resumed launcher screen even if a dialog or a popup took
        // the window focus: the owner is looking at PureGrid and no accessibility service is
        // needed. Other navigation keys keep the focus check so they never steer a covered UI.
        boolean homePath = command == RemoteCommand.BACK || command == RemoteCommand.HOME;
        if (!command.hasKeyCode() || (!screen.hasWindowFocus() && !homePath)) return false;
        int code = command.keyCode;
        long now = SystemClock.uptimeMillis();
        try {
            if (repeat) {
                // A held button: the key stays down and repeats, exactly like a held remote key.
                KeyEvent down = new KeyEvent(now - 500L, now, KeyEvent.ACTION_DOWN, code, 1, 0,
                        KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_VIRTUAL_HARD_KEY);
                return screen.dispatchKeyEvent(down);
            }
            boolean down = screen.dispatchKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code,
                    0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_VIRTUAL_HARD_KEY));
            boolean up = screen.dispatchKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, code,
                    0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_VIRTUAL_HARD_KEY));
            return RemoteDispatchPolicy.handled(down, up);
        } catch (RuntimeException e) {
            return false;   // a dying Activity must not be reported as "done"
        }
    }

    /**
     * The end of a held button. The phone sends ACTION_UP explicitly when a finger leaves the
     * key (or the page goes away); without it a view could stay in a key-down state forever.
     */
    public void launcherKeyUp(RemoteCommand command) {
        onMain(() -> {
            Activity screen = frontScreen();
            if (screen == null || !command.hasKeyCode() || !screen.hasWindowFocus()) return false;
            try {
                long now = SystemClock.uptimeMillis();
                return screen.dispatchKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP,
                        command.keyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
                        KeyEvent.FLAG_VIRTUAL_HARD_KEY));
            } catch (RuntimeException e) {
                return false;
            }
        });
    }

    /** Volume, and Home/Back for whatever app is in front. Main thread. */
    private boolean systemOnMain(RemoteCommand command) {
        Context app = appContext.get();
        switch (command) {
            case VOLUME_UP:
            case VOLUME_DOWN:
            case MUTE: {
                if (app == null) return false;
                AudioManager audio = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
                if (audio == null) return false;
                try {
                    if (command == RemoteCommand.MUTE) {
                        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                                AudioManager.ADJUST_TOGGLE_MUTE, 0);
                    } else {
                        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                                command == RemoteCommand.VOLUME_UP
                                        ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER, 0);
                    }
                    return true;
                } catch (RuntimeException e) {
                    return false;
                }
            }
            case HOME:
                return goHome(app);
            case BACK:
                return goBack();
            case UP:
            case DOWN:
            case LEFT:
            case RIGHT:
            case OK:
                return goDpad(command);
            default:
                return false;
        }
    }

    /**
     * A DPAD direction or OK for whatever app is in front, via the enabled accessibility
     * service. Only Android 13+ (API 33) has the global DPAD actions; below that the command
     * is reported unavailable rather than claimed. Main thread.
     */
    private boolean goDpad(RemoteCommand command) {
        // Explicit gate (not only the policy's): getSystemActions() is API 30+ and the DPAD
        // global actions are API 33+, so nothing below 33 may reach the calls under it.
        if (Build.VERSION.SDK_INT < 33) return false;
        // goDpad runs only after dispatchToLauncher refused the key, so the launcher route is
        // already settled for this command: pass false here. Re-reading hasResumedScreen()
        // would be wrong twice over — the registration lags detach by one main-loop turn, and a
        // still-registered screen may simply lack window focus — either way the policy would
        // pick LAUNCHER again and this fallback would silently never fire. The refusal we
        // already acted on (acted == false, in launcherKey) is the decision; the policy only
        // decides ACCESSIBILITY vs UNAVAILABLE from here. Back's goBack keeps its own re-read:
        // it must be able to serve a screen that resumed between the attempts.
        RemoteDpadPolicy.Route route = RemoteDpadPolicy.route(command, false,
                accessibility.get() != null, Build.VERSION.SDK_INT);
        if (route != RemoteDpadPolicy.Route.ACCESSIBILITY) return false;
        AccessibilityService service = accessibility.get();
        if (service == null) return false;   // disconnected between the check and here
        int action = globalActionId(command);
        // Availability first, where the platform can tell us: getSystemActions() (API 30+)
        // lists the actions this service may perform; the DPAD entries exist only on API 33+,
        // which the route already guarantees. A firmware that omits them gets an honest
        // "unavailable", not a silently dropped key. Exceptions (a dying binder) degrade the
        // same way rather than breaking the caller's thread.
        try {
            boolean listed = false;
            for (AccessibilityNodeInfo.AccessibilityAction nodeAction : service.getSystemActions()) {
                if (RemoteDpadPolicy.supports(command, nodeAction.getId())) {
                    listed = true;
                    break;
                }
            }
            if (!listed) return false;
        } catch (RuntimeException e) {
            return false;
        }
        try {
            return service.performGlobalAction(action);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The {@code GLOBAL_ACTION_DPAD_*} constant behind a command; -1 when it has none. */
    private static int globalActionId(RemoteCommand command) {
        switch (command) {
            case UP: return AccessibilityService.GLOBAL_ACTION_DPAD_UP;
            case DOWN: return AccessibilityService.GLOBAL_ACTION_DPAD_DOWN;
            case LEFT: return AccessibilityService.GLOBAL_ACTION_DPAD_LEFT;
            case RIGHT: return AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT;
            case OK: return AccessibilityService.GLOBAL_ACTION_DPAD_CENTER;
            default: return -1;
        }
    }

    private boolean goHome(Context app) {
        AccessibilityService service = accessibility.get();
        if (service != null && service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)) {
            return true;
        }
        // No accessibility service: ask the system to show Home, which this launcher is. From the
        // background Android may refuse the start; that refusal is visible in logcat only.
        try {
            Intent home = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .setPackage(app.getPackageName())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            app.startActivity(home);
            return true;
        } catch (RuntimeException e) {
            Log.w("PureGridRemote", "Home from the phone failed", e);
            return false;
        }
    }

    private boolean goBack() {
        RemoteBackPolicy.Route route = RemoteBackPolicy.route(hasResumedScreen(),
                accessibility.get() != null);
        if (route == RemoteBackPolicy.Route.LAUNCHER) {
            // Defensive: launcherKey normally takes this path already. Uses the same key dispatch
            // as the physical remote, with no accessibility service involved.
            Boolean acted = onMain(() -> dispatchToLauncher(RemoteCommand.BACK, false));
            return acted == null || acted;
        }
        if (route == RemoteBackPolicy.Route.ACCESSIBILITY) {
            AccessibilityService service = accessibility.get();
            return service != null && service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
        }
        return false;   // reported to the phone as unavailable; never claimed as supported
    }

    /** True while one of this app's screens is resumed (main thread or a benign stale read). */
    private boolean hasResumedScreen() {
        for (WeakReference<Activity> ref : screens) {
            if (ref.get() != null) return true;
        }
        return false;
    }

    // ---- text fields -----------------------------------------------------------------------------

    /** The field with the focus now wants the phones' text (main thread). */
    void setTextTarget(RemoteTextChannel.Target target) {
        textTarget = new WeakReference<>(target);
    }

    /** The field whose text the phones are editing right now (main thread). */
    public RemoteTextChannel.Target currentTextTarget() {
        return textTarget.get();
    }

    /** True while {@code target} is still the focused field; stale fields cannot publish updates. */
    public boolean isTextTarget(RemoteTextChannel.Target target) {
        return target != null && textTarget.get() == target;
    }

    /** Clears the target when {@code target} is still the one; true when it was. */
    boolean clearTextTarget(RemoteTextChannel.Target target) {
        if (textTarget.get() != target) return false;
        textTarget = new WeakReference<>(null);
        return true;
    }

    /** Maps the IME's own action numbers to the ones the phone understands. */
    static int phoneAction(EditorInfo info) {
        int action = info.imeOptions & EditorInfo.IME_MASK_ACTION;
        switch (action) {
            case EditorInfo.IME_ACTION_SEARCH:
                return RemoteTextState.ACTION_SEARCH;
            case EditorInfo.IME_ACTION_GO:
                return RemoteTextState.ACTION_GO;
            case EditorInfo.IME_ACTION_DONE:
                return RemoteTextState.ACTION_DONE;
            case EditorInfo.IME_ACTION_NEXT:
                return RemoteTextState.ACTION_NEXT;
            case EditorInfo.IME_ACTION_SEND:
                return RemoteTextState.ACTION_SEND;
            default:
                return RemoteTextState.ACTION_NONE;
        }
    }
}
