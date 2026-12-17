package tv.puregrid.launcher;

/** Physical left/right boundaries for a grid whose first column follows its reading direction. */
final class GridNavigation {
    private GridNavigation() { }

    static boolean atHorizontalEdge(int position, int count, int columns, boolean rtl, boolean left) {
        boolean towardStart = left != rtl;
        if (towardStart) return position % columns == 0;
        return position % columns == columns - 1 || position == count - 1;
    }

    /**
     * One step along the reading direction: -1 towards the start (the first entry), +1 away from
     * it. "Left" is towards the start in a left-to-right layout and away from it in a
     * right-to-left one — the same rule for the grid and for the top bar.
     */
    static int step(boolean left, boolean rtl) {
        return (left != rtl) ? -1 : 1;
    }

    /** The tile one step along the reading direction from {@code position}. */
    static int horizontalStep(int position, boolean rtl, boolean left) {
        return position + step(left, rtl);
    }
}
