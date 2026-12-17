package tv.puregrid.launcher;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Plain JVM tests for the snow physics: the parts that decide whether a flake stays on screen,
 * whether the depth really reads as distance, and whether the snow knocked off a focused tile
 * falls instead of drifting. None of it is visible in a screenshot, so the invariants are pinned
 * here.
 */
public class SnowTest {

    private static final float FRAME = 1f / 30f;
    private static final int W = 960, H = 540;
    private static final float D = 2f;      // the xhdpi density the dp numbers are tuned at

    private static Snow field() {
        Snow snow = new Snow(60);
        snow.setMetrics(W, H, D);
        return snow;
    }

    @Test
    public void firstMetricsScatterTheFieldOverTheSurface() {
        Snow snow = field();
        for (int i = 0; i < snow.size(); i++) {
            assertTrue("flake " + i + " off the left edge: " + snow.xAt(i), snow.xAt(i) >= 0f);
            assertTrue("flake " + i + " off the right edge", snow.xAt(i) <= W);
            assertTrue("flake " + i + " off the top edge", snow.yAt(i) >= 0f);
            assertTrue("flake " + i + " off the bottom edge", snow.yAt(i) <= H);
            assertTrue("flake " + i + " has no size", snow.radiusAt(i) > 0f);
        }
    }

    @Test
    public void flakesCanLeaveAndReenterThroughTheSides() {
        Snow snow = field();
        int enteredLeft = 0;
        for (int frame = 0; frame < 8; frame++) {
            snow.step(FRAME, 100000f);
            for (int i = 0; i < snow.size(); i++) if (snow.xAt(i) < 0f) enteredLeft++;
        }
        assertTrue("flakes leaving the right edge must reenter from the left", enteredLeft > 0);
        int enteredRight = 0;
        for (int frame = 0; frame < 8; frame++) {
            snow.step(FRAME, -100000f);
            for (int i = 0; i < snow.size(); i++) if (snow.xAt(i) > W) enteredRight++;
        }
        assertTrue("flakes leaving the left edge must reenter from the right", enteredRight > 0);
    }

    @Test
    public void aFlakeThatLeavesTheBottomComesBackAtTheTop() {
        Snow snow = field();
        for (int frame = 0; frame < 2400; frame++) {
            float before = snow.yAt(0);
            snow.step(FRAME, 0f);
            float after = snow.yAt(0);
            if (after < before - H * 0.2f) {
                assertTrue("wrapped flake must re-enter from above, was " + after, after < 0f);
                return;
            }
        }
        fail("no flake ever reached the bottom edge in 80 seconds");
    }

    @Test
    public void deeperFlakesAreBiggerFasterAndBrighter() {
        Snow snow = field();
        for (int i = 0; i < snow.size(); i++) {
            for (int j = 0; j < snow.size(); j++) {
                if (snow.depthAt(i) >= snow.depthAt(j)) continue;
                assertTrue("a nearer flake must fall at least as fast",
                        snow.fallAt(i) <= snow.fallAt(j));
                assertTrue("a nearer flake must be at least as big",
                        snow.radiusAt(i) <= snow.radiusAt(j));
                assertTrue("a nearer flake must be at least as bright",
                        snow.alphaAt(i) <= snow.alphaAt(j));
            }
        }
    }

    @Test
    public void theDepthSplitCoversEveryFlakeOnce() {
        Snow snow = field();
        int back = 0, front = 0;
        for (int i = 0; i < snow.size(); i++) {
            if (snow.depthAt(i) >= Snow.DEPTH_SPLIT) front++;
            else back++;
        }
        assertEquals("every flake belongs to exactly one layer", snow.size(), back + front);
        // With sixty flakes both layers have to be populated, or the depth never shows.
        assertTrue("the far layer is empty", back > 0);
        assertTrue("the near layer is empty", front > 0);
    }

    @Test
    public void spillLetsGoAndThenFallsFasterAndFaster() {
        Snow snow = field();
        snow.spill(100f, 50f, 300f, 1f);
        int slot = firstAliveSpill(snow);
        assertTrue("nothing was knocked off", slot >= 0);

        snow.step(FRAME, 0f);
        float y0 = snow.spillYAt(slot);
        snow.step(FRAME, 0f);
        float y1 = snow.spillYAt(slot);
        snow.step(FRAME, 0f);
        float y2 = snow.spillYAt(slot);

        assertTrue("a knocked-off flake must fall", y1 > y0 && y2 > y1);
        // Gravity: the second step covers more ground than the first.
        assertTrue("a knocked-off flake must accelerate, not drift at a constant speed",
                (y2 - y1) > (y1 - y0));
    }

    @Test
    public void spillDiesOutInsteadOfPilingUp() {
        Snow snow = field();
        for (int i = 0; i < 40; i++) snow.spill(100f, 50f, 300f, 1f);
        snow.step(FRAME, 0f);
        assertTrue("the slots must wrap, not overflow", firstAliveSpill(snow) >= 0);
        // Longer than the longest life, so every particle is gone.
        for (int frame = 0; frame < 75; frame++) snow.step(FRAME, 0f);
        for (int i = 0; i < Snow.SPILL_SLOTS; i++) {
            assertFalse("slot " + i + " outlived its life", snow.spillAlive(i));
        }
    }

    @Test
    public void settledSpotsAreStableAndVaried() {
        for (int k = 0; k < 40; k++) {
            // The same spot must never move or change shape when the tile scrolls or repaints.
            assertEquals(Snow.spot(77L, k, 0), Snow.spot(77L, k, 0), 0f);
            float v = Snow.spot(77L, k, 2);
            assertTrue("spot outside [0,1)", v >= 0f && v < 1f);
        }
        // Different tiles must not carry the very same pattern.
        assertTrue("two tiles got identical spots", Snow.spot(77L, 3, 0) != Snow.spot(78L, 3, 0));
        // All four crystal designs are used along the edge.
        boolean[] seen = new boolean[Snow.PATTERNS];
        for (int k = 0; k < 48; k++) seen[(int) (Snow.spot(12L, k, 4) * Snow.PATTERNS)] = true;
        for (boolean b : seen) assertTrue("a crystal design never appears", b);
    }

    @Test
    public void snowFollowsTheRoundedTopEdgeInsteadOfHovering() {
        float l = 100f, t = 50f, r = 460f, rad = 32f;
        assertEquals(t, Snow.topEdgeY((l + r) / 2f, l, t, r, rad), 0.001f);   // straight middle
        assertEquals(t + rad, Snow.topEdgeY(l, l, t, r, rad), 0.001f);        // leftmost corner
        assertEquals(t + rad, Snow.topEdgeY(r, l, t, r, rad), 0.001f);        // rightmost corner
        assertEquals(t, Snow.topEdgeY(l + rad, l, t, r, rad), 0.001f);   // the bend meets the straight edge
        float nearLeft = Snow.topEdgeY(l + rad * 0.5f, l, t, r, rad);
        assertTrue("the bend must be between the straight edge and the corner",
                nearLeft > t && nearLeft < t + rad);
        // A square face has no bend to follow.
        assertEquals(t, Snow.topEdgeY(l + 4f, l, t, r, 0f), 0.001f);
    }

    @Test
    public void fallingFlakesCarryStableCrystalPatterns() {
        Snow snow = field();
        boolean[] seen = new boolean[Snow.PATTERNS];
        for (int i = 0; i < snow.size(); i++) {
            int pattern = snow.shapeAt(i);
            assertTrue("pattern out of range", pattern >= 0 && pattern < Snow.PATTERNS);
            seen[pattern] = true;
        }
        for (boolean b : seen) assertTrue("a crystal design never falls", b);
    }

    @Test
    public void resizingKeepsEveryFlakeOnTheNewSurface() {
        Snow snow = field();
        for (int frame = 0; frame < 120; frame++) snow.step(FRAME, 8f);
        snow.setMetrics(1920, 1080, D);
        for (int i = 0; i < snow.size(); i++) {
            float r = snow.radiusAt(i);
            // Same bounds as the falling field: the sides wrap, the top has the entry band.
            assertTrue("flake " + i + " off the resized surface sideways: " + snow.xAt(i),
                    snow.xAt(i) >= -r - 1f && snow.xAt(i) <= 1920f + r + 1f);
            assertTrue("flake " + i + " off the resized surface vertically: " + snow.yAt(i),
                    snow.yAt(i) >= -1080f * Snow.ENTRY_BAND - r - 1f
                            && snow.yAt(i) <= 1080f + r + 1f);
        }
    }

    @Test
    public void aFlakeThatLandsOnACardLeavesTheFallingField() {
        Snow snow = field();
        for (int frame = 0; frame < 30; frame++) snow.step(FRAME, 0f);
        snow.land(0);
        assertTrue("a landed flake must re-enter from above the screen, was " + snow.yAt(0),
                snow.yAt(0) < 0f);
    }

    @Test
    public void theSpeedSettingReallySlowsAndSpeedsTheFall() {
        Snow slow = field(), normal = field(), fast = field();
        slow.setSpeed(0.6f);
        normal.setSpeed(1f);
        fast.setSpeed(1.5f);
        float ys = slow.yAt(0), yn = normal.yAt(0), yf = fast.yAt(0);
        slow.step(0.1f, 0f);
        normal.step(0.1f, 0f);
        fast.step(0.1f, 0f);
        float ds = slow.yAt(0) - ys, dn = normal.yAt(0) - yn, df = fast.yAt(0) - yf;
        assertTrue("the slow setting must fall less: " + ds + " vs " + dn, ds < dn);
        assertTrue("the fast setting must fall more: " + df + " vs " + dn, df > dn);
        // Out-of-range values from an old preference cannot turn the field into a blizzard.
        normal.setSpeed(100f);
        float y = normal.yAt(0);
        normal.step(0.1f, 0f);
        assertTrue("speed must be clamped", normal.yAt(0) - y < Snow.FALL_FAST_DP * D * 0.1f * 3f);
    }

    @Test
    public void aShedCapSlumpsSlowlyInsteadOfBursting() {
        // A ledge gives way: a gentle drop, low gravity and time to slide out of sight.
        assertEquals(6f, Snow.SPILL_DROP_DP, 0.001f);
        assertEquals(160f, Snow.SPILL_GRAVITY_DP, 0.001f);
        assertTrue("a shed crystal must have time to fall", Snow.SPILL_LIFE_MAX_S >= 1.5f);
    }

    @Test
    public void anEdgePieceSlidesTowardsItsOwnSide() {
        Snow snow = field();
        snow.spill(100f, 50f, 300f, 1f, Float.NEGATIVE_INFINITY, -1f,
                Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY);
        int slot = firstAliveSpill(snow);
        assertTrue("nothing was knocked off", slot >= 0);
        float x0 = snow.spillXAt(slot);
        snow.step(FRAME, 0f);
        assertTrue("the left edge must slump left", snow.spillXAt(slot) < x0);
    }

    @Test
    public void aStalledFrameDoesNotTeleportTheField() {
        Snow snow = field();
        float[] before = new float[snow.size()];
        for (int i = 0; i < snow.size(); i++) before[i] = snow.yAt(i);
        snow.step(5f, 0f);      // a five-second hiccup
        // dt is clamped to 0.1 s, so even the fastest flake moves less than a tenth of a second.
        float limit = Snow.FALL_FAST_DP * D * 0.1f + 1f;
        for (int i = 0; i < snow.size(); i++) {
            float moved = snow.yAt(i) - before[i];
            if (moved < 0f) continue;       // this one reached the bottom and wrapped: not a teleport
            assertTrue("a stalled frame moved a flake " + moved + " px", moved <= limit);
        }
    }

    @Test
    public void aRespawnedFlakeEntersJustAboveTheTopEdge() {
        Snow snow = field();
        for (int i = 0; i < 40; i++) {
            snow.land(i);
            float r = snow.radiusAt(i);
            assertTrue("respawned flake " + i + " must start above the frame", snow.yAt(i) < 0f);
            assertTrue("respawned flake " + i + " started too high: " + snow.yAt(i),
                    snow.yAt(i) >= -H * Snow.ENTRY_BAND - r - 0.001f);
        }
    }

    @Test
    public void changingTheFlakeCountKeepsTheFieldUsable() {
        Snow snow = new Snow(10, 40);
        snow.setMetrics(W, H, D);
        snow.setCount(30);
        assertEquals(30, snow.size());
        assertEquals(40, snow.capacity());
        for (int i = 0; i < snow.size(); i++) {
            assertTrue("flake " + i + " has no size", snow.radiusAt(i) > 0f);
            assertTrue("flake " + i + " off the surface", snow.xAt(i) >= 0f && snow.xAt(i) <= W
                    && snow.yAt(i) >= 0f && snow.yAt(i) <= H);
        }
        snow.step(FRAME, 0f);
        snow.setCount(5);
        assertEquals(5, snow.size());
        // A request above the capacity is clamped instead of overflowing the arrays.
        snow.setCount(100);
        assertEquals(40, snow.size());
        snow.step(FRAME, 0f);
    }

    @Test
    public void flakeCountScalesWithScreenArea() {
        assertEquals(100, Snow.scaledCount(100, 1920f * 1080f));
        assertEquals(Math.round(100 * 1.8f), Snow.scaledCount(100, 8000f * 4000f));
        assertEquals(55, Snow.scaledCount(100, 1280f * 720f));
        assertEquals(1, Snow.scaledCount(0, 1920f * 1080f));
    }

    @Test
    public void previousYIsRecordedForSweptLanding() {
        Snow snow = field();
        float[] before = new float[snow.size()];
        for (int i = 0; i < snow.size(); i++) before[i] = snow.yAt(i);
        snow.step(FRAME, 0f);
        int moved = 0;
        for (int i = 0; i < snow.size(); i++) {
            if (snow.yAt(i) < before[i]) continue;      // wrapped at the bottom: a fresh start
            assertEquals(before[i], snow.prevYAt(i), 0.001f);
            if (snow.yAt(i) > before[i]) moved++;
        }
        assertTrue("no flake fell during the step", moved > 0);
    }

    @Test
    public void anUpdraftSlowsTheFallWithoutPushingFlakesUp() {
        Snow normal = field(), lifted = field();
        float[] n0 = new float[normal.size()];
        float[] l0 = new float[normal.size()];
        for (int i = 0; i < normal.size(); i++) {
            n0[i] = normal.yAt(i);
            l0[i] = lifted.yAt(i);
        }
        float lift = Snow.FALL_SLOW_DP * D * 0.8f;
        normal.step(FRAME, 0f);
        lifted.step(FRAME, 0f, lift);
        int compared = 0;
        for (int i = 0; i < normal.size(); i++) {
            float dn = normal.yAt(i) - n0[i], dl = lifted.yAt(i) - l0[i];
            if (dn <= 0f || dl <= 0f) continue;     // wrapped at the bottom
            assertTrue("lift must never move a flake upward", dl > 0f);
            assertTrue("lift must slow the fall: " + dl + " vs " + dn, dl < dn);
            compared++;
        }
        assertTrue("nothing to compare", compared > 0);
        // A negative lift accelerates the fall.
        Snow pressed = field();
        float p0 = pressed.yAt(0);
        pressed.step(FRAME, 0f, -lift);
        assertTrue("a downdraft must speed the fall up", pressed.yAt(0) > p0);
    }

    @Test
    public void seedsAreStableAndDistinct() {
        assertEquals(Snow.hashSeed("tile:com.example.tv/.Main"), Snow.hashSeed("tile:com.example.tv/.Main"));
        assertTrue(Snow.hashSeed("tile:com.example.tv/.Main") != Snow.hashSeed("tile:com.example.tv/.Player"));
        assertTrue(Snow.hashSeed("") != 0);
    }

    @Test
    public void weatherRecognisesSnowAndSleetConditions() {
        assertTrue(Weather.isSnowCondition(R.string.condition_snow));
        assertTrue(Weather.isSnowCondition(R.string.condition_light_snow));
        assertTrue(Weather.isSnowCondition(R.string.condition_wet_snow));
        assertTrue(Weather.isSnowCondition(R.string.condition_snow_showers));
        assertFalse(Weather.isSnowCondition(R.string.condition_clear));
        assertFalse(Weather.isSnowCondition(R.string.condition_rain));
        assertFalse(Weather.isSnowCondition(0));
    }

    private static int firstAliveSpill(Snow snow) {
        for (int i = 0; i < Snow.SPILL_SLOTS; i++) {
            if (snow.spillAlive(i)) return i;
        }
        return -1;
    }
}
