package tv.puregrid.launcher.remote;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Back is honest about where it can work: inside PureGrid no accessibility service is needed,
 * outside it only an enabled service can provide the global action, and with neither there is no
 * route at all (the phone gets "unavailable", never a fake success).
 */
public class RemoteBackPolicyTest {

    @Test
    public void insideLauncherAlwaysUsesTheLauncherRoute() {
        assertEquals(RemoteBackPolicy.Route.LAUNCHER,
                RemoteBackPolicy.route(true, false));
        assertEquals(RemoteBackPolicy.Route.LAUNCHER,
                RemoteBackPolicy.route(true, true));
    }

    @Test
    public void outsideLauncherNeedsTheAccessibilityService() {
        assertEquals(RemoteBackPolicy.Route.ACCESSIBILITY,
                RemoteBackPolicy.route(false, true));
        assertEquals(RemoteBackPolicy.Route.UNAVAILABLE,
                RemoteBackPolicy.route(false, false));
    }

    @Test
    public void noRouteIsEverReportedAsTheLauncherRoute() {
        // One route per command: a refused launcher Back must be able to reach the fallback
        // without the policy re-choosing LAUNCHER for a screen that lost window focus.
        for (boolean service : new boolean[]{false, true}) {
            assertEquals(RemoteBackPolicy.Route.UNAVAILABLE,
                    RemoteBackPolicy.route(false, false));
        }
        assertNotEquals(RemoteBackPolicy.Route.LAUNCHER,
                RemoteBackPolicy.route(false, true));
    }
}
