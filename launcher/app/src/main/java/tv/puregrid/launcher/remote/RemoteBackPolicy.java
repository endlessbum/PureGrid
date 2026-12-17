package tv.puregrid.launcher.remote;

/**
 * Where a phone's Back button goes. Pure decision logic, so the tests can check the promise:
 * inside PureGrid Back works without an accessibility service; outside it, the only legitimate
 * system-wide route on stock Android is an accessibility global action. Anything else is
 * reported as unavailable rather than advertised as working.
 */
final class RemoteBackPolicy {
    enum Route {LAUNCHER, ACCESSIBILITY, UNAVAILABLE}

    private RemoteBackPolicy() {}

    static Route route(boolean launcherScreenResumed, boolean accessibilityServiceConnected) {
        if (launcherScreenResumed) return Route.LAUNCHER;
        if (accessibilityServiceConnected) return Route.ACCESSIBILITY;
        return Route.UNAVAILABLE;
    }
}
