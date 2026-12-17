package tv.puregrid.launcher;

import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class GridNavigationTest {
    @Test public void hebrewDockStartsOnTheRightAndStopsAtTheLeft() {
        assertTrue(GridNavigation.atHorizontalEdge(0, 11, 4, true, false));
        assertFalse(GridNavigation.atHorizontalEdge(0, 11, 4, true, true));
        assertTrue(GridNavigation.atHorizontalEdge(3, 11, 4, true, true));
        assertFalse(GridNavigation.atHorizontalEdge(3, 11, 4, true, false));
    }

    @Test public void incompleteHebrewLastRowDoesNotWrapIntoEmptySpace() {
        assertTrue(GridNavigation.atHorizontalEdge(8, 11, 4, true, false));
        assertTrue(GridNavigation.atHorizontalEdge(10, 11, 4, true, true));
        assertFalse(GridNavigation.atHorizontalEdge(9, 11, 4, true, true));
        assertFalse(GridNavigation.atHorizontalEdge(9, 11, 4, true, false));
    }

    @Test public void originalLeftToRightBoundariesArePreserved() {
        assertTrue(GridNavigation.atHorizontalEdge(0, 11, 4, false, true));
        assertTrue(GridNavigation.atHorizontalEdge(3, 11, 4, false, false));
        assertTrue(GridNavigation.atHorizontalEdge(10, 11, 4, false, false));
        assertFalse(GridNavigation.atHorizontalEdge(1, 11, 4, false, true));
        assertFalse(GridNavigation.atHorizontalEdge(1, 11, 4, false, false));
    }

    @Test public void singleColumnHasBothHorizontalEdges() {
        assertTrue(GridNavigation.atHorizontalEdge(1, 3, 1, true, true));
        assertTrue(GridNavigation.atHorizontalEdge(1, 3, 1, true, false));
        assertTrue(GridNavigation.atHorizontalEdge(1, 3, 1, false, true));
        assertTrue(GridNavigation.atHorizontalEdge(1, 3, 1, false, false));
    }

    /** The step along the reading direction: -1 towards the start, +1 away from it. */
    @Test public void theStepFollowsTheReadingDirection() {
        assertEquals(-1, GridNavigation.step(true, false));    // left in a left-to-right layout
        assertEquals(1, GridNavigation.step(false, false));    // right in a left-to-right layout
        assertEquals(1, GridNavigation.step(true, true));      // left in a right-to-left layout
        assertEquals(-1, GridNavigation.step(false, true));    // right in a right-to-left layout
    }

    /** The tile one step over: the launcher moves the focus itself, so the step must be exact. */
    @Test public void theHorizontalStepMovesOneTile() {
        assertEquals(0, GridNavigation.horizontalStep(1, false, true));
        assertEquals(2, GridNavigation.horizontalStep(1, false, false));
        // Right to left is mirrored: "left" is away from the start of the row.
        assertEquals(2, GridNavigation.horizontalStep(1, true, true));
        assertEquals(0, GridNavigation.horizontalStep(1, true, false));
    }
}
