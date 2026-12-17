package tv.puregrid.launcher.remote;

import android.accessibilityservice.AccessibilityService;

import org.junit.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.*;

/**
 * DPAD routing for third-party apps: the phone's five directions must reach the focused app on
 * Android 13+ through the accessibility service — and must be honestly unavailable (never
 * double-sent, never claimed) everywhere the platform gives no route: without the service, and
 * below API 33.
 */
public class RemoteDpadPolicyTest {

    private static final RemoteCommand[] DPAD = {
            RemoteCommand.UP, RemoteCommand.DOWN, RemoteCommand.LEFT,
            RemoteCommand.RIGHT, RemoteCommand.OK};

    private static final int[] EXPECTED_ACTIONS = {
            AccessibilityService.GLOBAL_ACTION_DPAD_UP,
            AccessibilityService.GLOBAL_ACTION_DPAD_DOWN,
            AccessibilityService.GLOBAL_ACTION_DPAD_LEFT,
            AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT,
            AccessibilityService.GLOBAL_ACTION_DPAD_CENTER};

    @Test
    public void allFiveDirectionsMapToTheirGlobalActions() {
        Set<Integer> seen = new HashSet<>();
        for (int i = 0; i < DPAD.length; i++) {
            assertTrue(DPAD[i].name() + " must be a DPAD command", RemoteDpadPolicy.isDpad(DPAD[i]));
            assertEquals(DPAD[i].name(), EXPECTED_ACTIONS[i], RemoteDpadPolicy.globalAction(DPAD[i]));
            seen.add(RemoteDpadPolicy.globalAction(DPAD[i]));
        }
        assertEquals("the five global actions are distinct", DPAD.length, seen.size());
    }

    @Test
    public void nonDpadCommandsHaveNoGlobalAction() {
        RemoteCommand[] others = {RemoteCommand.BACK, RemoteCommand.HOME, RemoteCommand.MENU,
                RemoteCommand.SEARCH, RemoteCommand.VOLUME_UP, RemoteCommand.VOLUME_DOWN,
                RemoteCommand.MUTE};
        for (RemoteCommand command : others) {
            assertFalse(command.name(), RemoteDpadPolicy.isDpad(command));
            assertEquals(command.name(), -1, RemoteDpadPolicy.globalAction(command));
        }
        assertFalse(RemoteDpadPolicy.isDpad(null));
        assertEquals(-1, RemoteDpadPolicy.globalAction(null));
    }

    @Test
    public void launcherInFrontKeepsTheLauncherRouteSoNothingDoubleSends() {
        for (RemoteCommand command : DPAD) {
            // With a PureGrid screen in front the key stays on its dispatchKeyEvent path,
            // service or not, on any API level: exactly one route ever acts on a command.
            assertEquals(command.name(), RemoteDpadPolicy.Route.LAUNCHER,
                    RemoteDpadPolicy.route(command, true, true, 33));
            assertEquals(command.name(), RemoteDpadPolicy.Route.LAUNCHER,
                    RemoteDpadPolicy.route(command, true, false, 33));
            assertEquals(command.name(), RemoteDpadPolicy.Route.LAUNCHER,
                    RemoteDpadPolicy.route(command, true, false, 26));
        }
    }

    @Test
    public void thirdPartyAppOnAndroid13RoutesThroughTheService() {
        for (RemoteCommand command : DPAD) {
            assertEquals(command.name(), RemoteDpadPolicy.Route.ACCESSIBILITY,
                    RemoteDpadPolicy.route(command, false, true, 33));
            assertEquals(command.name(), RemoteDpadPolicy.Route.ACCESSIBILITY,
                    RemoteDpadPolicy.route(command, false, true, 34));
        }
    }

    @Test
    public void missingServiceLeavesDpadUnavailableOnAndroid13() {
        // No enabled PureGrid accessibility service: the phone is told "unavailable" rather
        // than the key being silently dropped or claimed as delivered.
        for (RemoteCommand command : DPAD) {
            assertEquals(command.name(), RemoteDpadPolicy.Route.UNAVAILABLE,
                    RemoteDpadPolicy.route(command, false, false, 33));
        }
    }

    @Test
    public void belowAndroid13StaysUnavailableEvenWithTheService() {
        // GLOBAL_ACTION_DPAD_* exist only from API 33; on Android 8–12 there is no legitimate
        // system-wide key route for a regular app, so the limitation is reported honestly.
        for (RemoteCommand command : DPAD) {
            assertEquals(command.name(), RemoteDpadPolicy.Route.UNAVAILABLE,
                    RemoteDpadPolicy.route(command, false, true, 32));
            assertEquals(command.name(), RemoteDpadPolicy.Route.UNAVAILABLE,
                    RemoteDpadPolicy.route(command, false, true, 26));
        }
    }

    @Test
    public void nonDpadCommandsAreNeverRoutedByThisPolicy() {
        assertEquals(RemoteDpadPolicy.Route.UNAVAILABLE,
                RemoteDpadPolicy.route(RemoteCommand.BACK, false, true, 33));
        assertEquals(RemoteDpadPolicy.Route.UNAVAILABLE,
                RemoteDpadPolicy.route(RemoteCommand.HOME, false, true, 33));
        assertEquals(RemoteDpadPolicy.Route.UNAVAILABLE,
                RemoteDpadPolicy.route(null, false, true, 33));
    }

    @Test
    public void refusedLauncherKeyFallsBackInsteadOfReChoosingLauncher() {
        // Regression: an activity can still be registered when dispatchToLauncher refuses the
        // key (it lacks window focus, or its detach is still queued on the main loop). The
        // fallback in RemoteCommandController.launcherKey has already consumed that refusal
        // (acted == false), so goDpad must ask the policy with launcherScreenResumed=false:
        // with a service on API 33+ the route is ACCESSIBILITY, never LAUNCHER again —
        // otherwise the fallback silently never fires. With launcherScreenResumed=true the
        // same policy still answers LAUNCHER, proving the fallback's false is what decides.
        for (RemoteCommand command : DPAD) {
            assertEquals(command.name(), RemoteDpadPolicy.Route.LAUNCHER,
                    RemoteDpadPolicy.route(command, true, true, 33));
            assertEquals(command.name(), RemoteDpadPolicy.Route.ACCESSIBILITY,
                    RemoteDpadPolicy.route(command, false, true, 33));
            assertEquals(command.name() + " without the service stays unavailable",
                    RemoteDpadPolicy.Route.UNAVAILABLE,
                    RemoteDpadPolicy.route(command, false, false, 33));
            assertEquals(command.name() + " below API 33 stays unavailable",
                    RemoteDpadPolicy.Route.UNAVAILABLE,
                    RemoteDpadPolicy.route(command, false, true, 32));
        }
    }

    @Test
    public void systemActionIdsMatchOnlyTheirOwnGlobalAction() {
        // The controller checks getSystemActions() ids against this: each of the five actions
        // must match its own global-action id and none of the other four.
        for (int i = 0; i < DPAD.length; i++) {
            for (int j = 0; j < EXPECTED_ACTIONS.length; j++) {
                assertEquals(DPAD[i].name() + " vs action " + EXPECTED_ACTIONS[j],
                        i == j, RemoteDpadPolicy.supports(DPAD[i], EXPECTED_ACTIONS[j]));
            }
        }
        assertFalse(RemoteDpadPolicy.supports(RemoteCommand.UP, -1));
        assertFalse(RemoteDpadPolicy.supports(RemoteCommand.BACK, RemoteDpadPolicy.ACTION_UP));
        assertFalse(RemoteDpadPolicy.supports(null, RemoteDpadPolicy.ACTION_UP));
    }
}
