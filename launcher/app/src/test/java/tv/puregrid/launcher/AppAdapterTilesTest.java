package tv.puregrid.launcher;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The rule behind the "nothing changed, do not rebind the grid" shortcut in AppAdapter: a rebuild
 * that produces the same tiles in the same order must be recognised as such, so returning from an
 * app does not rebind the whole grid. A miss here means a needless rebind (slow) or, worse, a
 * grid that keeps stale tiles (wrong), so the cases are pinned.
 */
public class AppAdapterTilesTest {

    private static List<String> list(String... items) {
        return new ArrayList<>(Arrays.asList(items));
    }

    @Test
    public void identicalListsAreTheSameTiles() {
        assertTrue(AppAdapter.sameTiles(list("a", "b", "c"), list("a", "b", "c")));
        assertTrue(AppAdapter.sameTiles(Collections.emptyList(), Collections.emptyList()));
    }

    @Test
    public void aDifferentOrderIsNotTheSameTiles() {
        // The dock editor re-orders the dock: the same tiles in another order is a change.
        assertFalse(AppAdapter.sameTiles(list("a", "b", "c"), list("c", "b", "a")));
    }

    @Test
    public void aDifferentSetIsNotTheSameTiles() {
        assertFalse(AppAdapter.sameTiles(list("a", "b"), list("a", "b", "c")));
        assertFalse(AppAdapter.sameTiles(list("a", "b", "c"), list("a", "b")));
        assertFalse(AppAdapter.sameTiles(list("a", "b"), list("a", "x")));
    }

    @Test
    public void anEmptyGridAndAFullOneAreNotTheSame() {
        assertFalse(AppAdapter.sameTiles(Collections.emptyList(), list("a")));
        assertFalse(AppAdapter.sameTiles(list("a"), Collections.emptyList()));
    }

    @Test
    public void aMissingListIsNeverTheSame() {
        assertFalse(AppAdapter.sameTiles(null, list("a")));
        assertFalse(AppAdapter.sameTiles(list("a"), null));
        assertFalse(AppAdapter.sameTiles(null, null));
    }
}
