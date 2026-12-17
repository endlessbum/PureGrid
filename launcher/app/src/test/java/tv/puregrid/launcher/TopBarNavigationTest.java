package tv.puregrid.launcher;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * The focus walk along the top bar. The bar moves the focus itself (the platform's focus search
 * does not answer the phone remote's synthetic key reliably), so the rule is pinned here.
 */
public class TopBarNavigationTest {

    @Test public void movesToTheNeighbourButton() {
        boolean[] bar = {true, true, true};
        assertEquals(1, TopBarNavigation.nextIndex(bar, 0, 1));
        assertEquals(2, TopBarNavigation.nextIndex(bar, 1, 1));
        assertEquals(1, TopBarNavigation.nextIndex(bar, 2, -1));
        assertEquals(0, TopBarNavigation.nextIndex(bar, 1, -1));
    }

    @Test public void skipsButtonsThatCannotTakeTheFocus() {
        // A hidden button and one without a click listener are both stepped over.
        boolean[] bar = {true, false, true, false, true};
        assertEquals(2, TopBarNavigation.nextIndex(bar, 0, 1));
        assertEquals(4, TopBarNavigation.nextIndex(bar, 2, 1));
        assertEquals(2, TopBarNavigation.nextIndex(bar, 4, -1));
    }

    @Test public void theEndOfTheBarHasNoNeighbour() {
        boolean[] bar = {true, true};
        assertEquals(-1, TopBarNavigation.nextIndex(bar, 1, 1));
        assertEquals(-1, TopBarNavigation.nextIndex(bar, 0, -1));
    }

    @Test public void anEmptyBarHasNoNeighbour() {
        assertEquals(-1, TopBarNavigation.nextIndex(new boolean[0], 0, 1));
    }

    @Test public void nonsenseInputIsNoNeighbour() {
        assertEquals(-1, TopBarNavigation.nextIndex(null, 0, 1));
        assertEquals(-1, TopBarNavigation.nextIndex(new boolean[]{true}, 3, 1));
        assertEquals(-1, TopBarNavigation.nextIndex(new boolean[]{true}, -1, 1));
        assertEquals(-1, TopBarNavigation.nextIndex(new boolean[]{true}, 0, 0));
    }
}
