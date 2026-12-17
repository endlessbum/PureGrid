package tv.puregrid.launcher.remote;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * The decision a phone key gets after the TV tried to act on it. A sent key is not an acted key:
 * the controller reports what Activity.dispatchKeyEvent returned, and a main-thread timeout is
 * UNKNOWN — never a success and never a second route that could act twice.
 */
public class RemoteDispatchPolicyTest {

    @Test
    public void allTwelveCommandsHaveOneRouteEach() {
        for (RemoteCommand command : RemoteCommand.values()) {
            boolean systemRoute = !command.launcherKey();
            assertFalse(command.name() + " has two routes",
                    command.launcherKey() && systemRoute);
        }
        for (RemoteCommand command : new RemoteCommand[]{RemoteCommand.VOLUME_UP,
                RemoteCommand.VOLUME_DOWN, RemoteCommand.MUTE}) {
            assertFalse(command.name(), command.launcherKey());
        }
        for (RemoteCommand command : new RemoteCommand[]{RemoteCommand.UP, RemoteCommand.DOWN,
                RemoteCommand.LEFT, RemoteCommand.RIGHT, RemoteCommand.OK,
                RemoteCommand.MENU, RemoteCommand.SEARCH}) {
            assertTrue(command.name(), command.launcherKey());
        }
    }

    @Test
    public void onlySixButtonsMayRepeat() {
        for (RemoteCommand command : new RemoteCommand[]{RemoteCommand.UP, RemoteCommand.DOWN,
                RemoteCommand.LEFT, RemoteCommand.RIGHT, RemoteCommand.VOLUME_UP,
                RemoteCommand.VOLUME_DOWN}) {
            assertTrue(command.name(), command.canRepeat());
        }
        for (RemoteCommand command : new RemoteCommand[]{RemoteCommand.OK, RemoteCommand.BACK,
                RemoteCommand.HOME, RemoteCommand.MENU, RemoteCommand.SEARCH, RemoteCommand.MUTE}) {
            assertFalse(command.name(), command.canRepeat());
        }
    }

    @Test
    public void aTapIsHandledWhenEitherHalfWasConsumed() {
        assertFalse(RemoteDispatchPolicy.handled(false, false));
        assertTrue(RemoteDispatchPolicy.handled(true, false));
        assertTrue(RemoteDispatchPolicy.handled(false, true));  // OK is consumed on ACTION_UP
        assertTrue(RemoteDispatchPolicy.handled(true, true));
    }

    @Test
    public void aTimeoutIsUnknownAndNeverASuccess() {
        assertEquals(RemoteDispatchPolicy.State.ACTED, RemoteDispatchPolicy.of(true));
        assertEquals(RemoteDispatchPolicy.State.REFUSED, RemoteDispatchPolicy.of(false));
        assertEquals(RemoteDispatchPolicy.State.UNKNOWN, RemoteDispatchPolicy.of(null));
        assertFalse(RemoteDispatchPolicy.result(RemoteDispatchPolicy.State.UNKNOWN, true));
        assertFalse(RemoteDispatchPolicy.result(RemoteDispatchPolicy.State.REFUSED, false));
        assertTrue(RemoteDispatchPolicy.result(RemoteDispatchPolicy.State.REFUSED, true));
        assertTrue(RemoteDispatchPolicy.result(RemoteDispatchPolicy.State.ACTED, false));
    }

    @Test
    public void onlyARefusedCommandMayFallBack() {
        for (RemoteCommand command : new RemoteCommand[]{RemoteCommand.BACK, RemoteCommand.HOME,
                RemoteCommand.UP, RemoteCommand.DOWN, RemoteCommand.LEFT, RemoteCommand.RIGHT,
                RemoteCommand.OK}) {
            assertTrue(command.name(), RemoteDispatchPolicy.mayFallback(command,
                    RemoteDispatchPolicy.State.REFUSED));
            assertFalse(command.name() + " acted", RemoteDispatchPolicy.mayFallback(command,
                    RemoteDispatchPolicy.State.ACTED));
            assertFalse(command.name() + " unknown", RemoteDispatchPolicy.mayFallback(command,
                    RemoteDispatchPolicy.State.UNKNOWN));
        }
        for (RemoteCommand command : new RemoteCommand[]{RemoteCommand.MENU, RemoteCommand.SEARCH,
                RemoteCommand.VOLUME_UP, RemoteCommand.VOLUME_DOWN, RemoteCommand.MUTE}) {
            assertFalse(command.name(), RemoteDispatchPolicy.mayFallback(command,
                    RemoteDispatchPolicy.State.REFUSED));
        }
    }

    @Test
    public void aFallbackNeverRunsWhenTheFirstRouteAlreadyActed() {
        // Exactly one route per command: acting twice was the reason for the policy split.
        for (RemoteCommand command : RemoteCommand.values()) {
            RemoteDispatchPolicy.State primary = RemoteDispatchPolicy.State.ACTED;
            assertTrue(command.name(), RemoteDispatchPolicy.result(primary, false));
            assertFalse(command.name(), RemoteDispatchPolicy.mayFallback(command, primary));
        }
    }
}
