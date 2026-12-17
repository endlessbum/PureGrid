package tv.puregrid.launcher;

import java.util.Random;

/**
 * Falling snow: the particle state and the physics behind it.
 *
 * Pure maths, no Android types and no clock of its own — the caller passes the frame time and the
 * wind, so the whole field can be stepped and inspected on the JVM (SnowTest). The same field holds
 * both the ambient flakes and the short-lived "spill" particles a tile sheds when it is focused and
 * zooms: they are the same kind of snow, and one array walk keeps them both cheap.
 *
 * Every flake carries a depth from 0 (far) to 1 (near). The depth decides its size, its fall speed
 * and its brightness; the home screen splits the field at {@link #DEPTH_SPLIT} and draws the far
 * half behind the interface and the near half in front of it, which is what makes the snowfall read
 * as a volume instead of a flat curtain.
 *
 * Sizes and speeds are given in dp and multiplied by the display density in {@link #setMetrics}, so
 * a 4K panel gets the same snow as a 1080p one instead of a blizzard of tiny specks.
 */
final class Snow {

    /** Depth at which a flake leaves the layer behind the interface and joins the one in front. */
    static final float DEPTH_SPLIT = 0.55f;

    /** Fall speed of the farthest and the nearest flake, dp/s. */
    static final float FALL_SLOW_DP = 26f, FALL_FAST_DP = 92f;
    /**
     * How far above the top edge a respawned flake may start, as a fraction of the height. Kept
     * short so a flake spends almost all of its cycle on screen instead of waiting for minutes
     * above the frame.
     */
    static final float ENTRY_BAND = 0.08f;
    /** Flake radius of the farthest and the nearest flake, dp: wide enough for the near ones to
     *  show their six arms, while the far ones are still only specks. */
    static final float RADIUS_MIN_DP = 0.9f, RADIUS_MAX_DP = 4.2f;
    /** Sideways swing of the sway, dp; the nearest flakes swing the widest. */
    static final float SWAY_DP = 9f;

    /** Sideways slide of a crystal that has lost its grip, dp/s. A ledge slumps; it does not burst. */
    static final float SPILL_SPREAD_DP = 16f;
    /** Downward speed a sliding crystal starts with, dp/s. */
    static final float SPILL_DROP_DP = 6f;
    /** Gentle gravity: the crystals keep drifting down instead of being flung away. */
    static final float SPILL_GRAVITY_DP = 160f;
    /** A shed takes about a second to leave the screen, rather than disappearing in a puff. */
    static final float SPILL_LIFE_MIN_S = 1.0f, SPILL_LIFE_MAX_S = 2.0f;
    /**
     * Tiny nudge for the few crystals whose landing strip overlaps the next button. Only those
     * particles turn; the rest of the slump keeps its own direction.
     */
    static final float SPILL_NEIGHBOR_NUDGE_DP = 7f;
    /** Crystal patterns a flake can be drawn with (six arms, branches, a plate, …). */
    static final int PATTERNS = 4;

    /** Fixed slots for several quick consecutive sheds, reused without allocation. */
    static final int SPILL_SLOTS = 4096;

    private final int capacity;
    private int count;
    /** Only the state that changes: position, previous Y and depth; the rest is derived. */
    private final float[] x, y, prevY, depth;

    // Knocked-off flakes. Slots are reused round-robin; a dead slot has life <= 0 and is skipped.
    private final float[] spillX = new float[SPILL_SLOTS];
    private final float[] spillY = new float[SPILL_SLOTS];
    private final float[] spillVx = new float[SPILL_SLOTS];
    private final float[] spillVy = new float[SPILL_SLOTS];
    private final float[] spillR = new float[SPILL_SLOTS];
    private final float[] spillLife = new float[SPILL_SLOTS];
    private final float[] spillMax = new float[SPILL_SLOTS];
    private final float[] spillClipTop = new float[SPILL_SLOTS];
    private int spillCursor;

    /** Seeded, so a run of the field is reproducible in a test. */
    private final Random random = new Random(0x5EED5EEDL);

    private float density = 1f;
    private int width = 1, height = 1;
    private float time;
    /** User's "snow speed" choice (Launcher settings): 0.6 slow, 1 normal, 1.5 fast. */
    private float speed = 1f;

    /** A shared sine table: 150 Math.sin calls per frame are pure overhead on a slow TV CPU. */
    private static final int SINE_SIZE = 256;
    private static final float SINE_SCALE = SINE_SIZE / 6.2832f;
    private static final float[] SINE = new float[SINE_SIZE];

    static {
        for (int i = 0; i < SINE_SIZE; i++) {
            SINE[i] = (float) Math.sin(i * 6.2832 / SINE_SIZE);
        }
    }

    Snow(int flakes) {
        this(flakes, flakes);
    }

    /**
     * A field that starts with {@code active} flakes but can grow up to {@code capacity} without
     * reallocating: the settings sliders and the weather may change the snowfall at runtime.
     */
    Snow(int active, int capacity) {
        this.capacity = Math.max(1, Math.max(active, capacity));
        count = Math.max(1, Math.min(active, this.capacity));
        x = new float[this.capacity];
        y = new float[this.capacity];
        prevY = new float[this.capacity];
        depth = new float[this.capacity];
        for (int i = 0; i < count; i++) respawn(i, true);
    }

    /** How many ambient flakes the field holds. */
    int size() {
        return count;
    }

    /** Maximum number of flakes this field can hold. */
    int capacity() {
        return capacity;
    }

    /**
     * Changes the number of falling flakes in place. Added flakes are scattered over the surface
     * so the snowfall grows evenly instead of arriving as one line from the top; removed flakes
     * simply leave the active range, keeping the rest of the field untouched.
     */
    void setCount(int flakes) {
        int next = Math.max(1, Math.min(capacity, flakes));
        if (next > count) {
            for (int i = count; i < next; i++) respawn(i, true);
        }
        count = next;
    }

    /**
     * Flake count for the screen's pixel area, scaled from a 1920×1080 reference and clamped so a
     * small panel still gets a full snowfall and a 4K panel does not flood the frame.
     */
    static int scaledCount(int base, float screenAreaPx) {
        float scale = screenAreaPx / (1920f * 1080f);
        if (!(scale > 0f)) scale = 1f;
        scale = Math.max(0.55f, Math.min(1.8f, scale));
        return Math.max(1, Math.round(base * scale));
    }

    /** Stable 31-bit seed for a tile or pill, so its snow pattern survives launcher restarts. */
    static int hashSeed(String key) {
        int h = 0x811C9DC5;
        for (int i = 0; i < key.length(); i++) {
            h ^= key.charAt(i);
            h *= 0x01000193;
        }
        return h == 0 ? 1 : h;
    }

    /** Intensity of the snowfall; the count is set in the constructor, this scales its motion. */
    void setSpeed(float multiplier) {
        speed = Math.max(0.25f, Math.min(2f, multiplier));
    }

    /**
     * Tells the field the surface it falls over and the density its dp sizes are drawn at. The
     * first call (and any later size change) scatters the flakes over the new bounds instead of
     * leaving them bunched in a corner.
     */
    void setMetrics(int w, int h, float newDensity) {
        if (newDensity > 0f) density = newDensity;
        int nw = Math.max(1, w), nh = Math.max(1, h);
        boolean first = width <= 1 || height <= 1;
        float oldW = width, oldH = height;
        width = nw;
        height = nh;
        for (int i = 0; i < count; i++) {
            if (first) {
                respawn(i, true);
            } else {
                // Same flake, same place in the picture: only the picture changed size.
                x[i] = x[i] / oldW * width;
                y[i] = y[i] / oldH * height;
                float r = radiusOf(depth[i]);
                x[i] = Math.max(-r, Math.min(width + r, x[i]));
                if (y[i] < -height * ENTRY_BAND - r || y[i] - r > height) respawn(i, false);
            }
        }
    }

    /**
     * One frame. {@code dt} is in seconds and {@code wind} in px/s: the wind leans the whole field
     * one way, and each flake adds its own sway on top of it.
     */
    void step(float dt, float wind) {
        step(dt, wind, 0f);
    }

    /**
     * One frame with an optional vertical gust: positive {@code lift} (px/s) slows the fall by
     * that much without ever turning it upward, negative speeds it up. Both are clamped, so a
     * scroll or a nav press can push the field without lifting flakes off the screen.
     */
    void step(float dt, float wind, float lift) {
        if (!(dt > 0f)) return;
        if (dt > 0.1f) dt = 0.1f;      // a stalled frame must not teleport the field
        // The cap follows the current speed: even on the slow setting no flake may be pushed
        // upward, so the updraft stays below the slowest flake's fall at this speed.
        float maxLift = FALL_SLOW_DP * density * speed * 0.8f;
        if (lift > maxLift) lift = maxLift;
        else if (lift < -maxLift) lift = -maxLift;
        time += dt;
        for (int i = 0; i < count; i++) {
            float d = depth[i];
            int sine = (int) ((time * 0.9f * speed + phaseOf(i)) * SINE_SCALE) & (SINE_SIZE - 1);
            prevY[i] = y[i];
            float r = radiusOf(d);
            x[i] += (wind * (0.35f + d) + SINE[sine] * swayOf(d)) * dt;
            y[i] += (fallOf(d) * speed - lift) * dt;
            if (y[i] - r > height) {
                respawn(i, false);
            } else if (x[i] < -r || x[i] > width + r) {
                respawnFromSide(i, x[i] > width + r);
            }
        }
        stepSpill(dt);
    }

    /**
     * Knocks the snow off a top face: {@code amount} decides how many crystals let go. The dock
     * passes more than 1 to release a denser fall from its much larger cap; the count keeps
     * growing with the volume instead of being clipped at one face's worth.
     * They start along the edge, slump towards the side the snow came from and fall gently — the
     * way a ledge of snow gives way, not an explosion.
     */
    void spill(float left, float top, float right, float amount) {
        spill(left, top, right, amount, Float.NEGATIVE_INFINITY);
    }

    void spill(float left, float top, float right, float amount, float clipTop) {
        spill(left, top, right, amount, clipTop, 0f,
                Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY);
    }

    /**
     * @param direction -1 slides left, +1 slides right, 0 keeps the old "nearest end" behaviour.
     * @param neighborLeft/right the horizontal strip of a neighbouring button, if this face has
     *                           one. Only crystals born inside that strip get the small nudge.
     */
    void spill(float left, float top, float right, float amount, float clipTop, float direction,
            float neighborLeft, float neighborRight) {
        float a = Math.max(0f, amount);
        if (a <= 0.02f) return;
        // More of the lost cap becomes visible snowfall; the gentle speeds keep it calm.
        int particles = Math.max(2, Math.round(1f + 3f * a));
        float span = Math.max(1f, right - left);
        boolean edge = direction != 0f;
        for (int k = 0; k < particles; k++) {
            int i = spillCursor;
            spillCursor = (spillCursor + 1) % SPILL_SLOTS;
            float t = random.nextFloat();
            spillX[i] = left + t * span;
            spillY[i] = top + random.nextFloat() * 2f * density;
            float side = edge ? direction : (t < 0.5f ? -1f : 1f);
            float slide = (0.12f + random.nextFloat() * 0.5f) * SPILL_SPREAD_DP * density;
            spillVx[i] = side * slide * (edge ? 1f : 0.55f);
            spillVy[i] = SPILL_DROP_DP * density * (0.7f + random.nextFloat());
            // The few crystals that actually sit over the next pill glance off it; the rest of the
            // slump is untouched, so a neighbouring button never yanks the whole drift sideways.
            if (spillX[i] >= neighborLeft && spillX[i] <= neighborRight) {
                float away = (spillX[i] - neighborLeft) < (neighborRight - spillX[i]) ? -1f : 1f;
                spillVx[i] += away * SPILL_NEIGHBOR_NUDGE_DP * density
                        * (0.4f + 0.6f * random.nextFloat());
                spillVy[i] *= 0.82f;
            }
            spillClipTop[i] = clipTop;
            spillR[i] = (RADIUS_MIN_DP + random.nextFloat() * 1.6f) * density;
            spillMax[i] = SPILL_LIFE_MIN_S + random.nextFloat() * (SPILL_LIFE_MAX_S - SPILL_LIFE_MIN_S);
            spillLife[i] = spillMax[i];
        }
    }

    /**
     * Y of a rounded rectangle's top edge at {@code x}, relative to its top. On the straight part
     * that is 0; near a corner it follows the quarter circle instead, so snow can sit on the
     * outline itself instead of hovering above an empty corner.
     */
    static float topEdgeY(float x, float left, float top, float right, float radius) {
        float rad = Math.max(0f, radius);
        if (rad <= 0f) return top;
        if (x <= left || x >= right) return top + rad;
        if (x < left + rad) {
            float d = left + rad - x;
            return top + rad - (float) Math.sqrt(Math.max(0f, rad * rad - d * d));
        }
        if (x > right - rad) {
            float d = x - (right - rad);
            return top + rad - (float) Math.sqrt(Math.max(0f, rad * rad - d * d));
        }
        return top;
    }

    /**
     * The {@code salt}-th random value of one landing spot. Deterministic for a given surface seed
     * and index: the pattern of snow on a tile must not flicker as it scrolls or repaints, and no
     * array of flakes has to be allocated per surface.
     */
    static float spot(long seed, int index, int salt) {
        long h = seed * 0x9E3779B97F4A7C15L
                ^ (long) index * 0xBF58476D1CE4E5B9L
                ^ (long) salt * 0x94D049BB133111EBL;
        h ^= h >>> 30;
        h *= 0xBF58476D1CE4E5B9L;
        h ^= h >>> 27;
        return (float) ((h >>> 40) & 0xFFFFFF) / 16777216f;
    }

    // ---- reading the field -----------------------------------------------------------------------

    float xAt(int i) {
        return x[i];
    }

    float yAt(int i) {
        return y[i];
    }

    /** Y of this flake on the previous physics step (see the swept landing test). */
    float prevYAt(int i) {
        return prevY[i];
    }

    float radiusAt(int i) {
        return radiusOf(depth[i]);
    }

    float depthAt(int i) {
        return depth[i];
    }

    /** Fall speed of a flake, px/s; the nearest flakes are the fastest, which is the depth cue. */
    float fallAt(int i) {
        return fallOf(depth[i]);
    }

    /** Flake opacity, 0 to 255: far flakes are dim, near ones almost solid. */
    int alphaAt(int i) {
        return (int) (90f + 150f * depth[i]);
    }

    /** Crystal pattern of a flake, kept across respawns so it does not change shape mid-fall. */
    int shapeAt(int i) {
        return (int) (spot(0x5EED5EEDL, i, 8) * PATTERNS) % PATTERNS;
    }

    /** A flake that reached a card stops falling: take it out of the field and send it to the top. */
    void land(int i) {
        respawn(i, false);
    }

    boolean spillAlive(int i) {
        return spillLife[i] > 0f;
    }

    float spillXAt(int i) {
        return spillX[i];
    }

    float spillYAt(int i) {
        return spillY[i];
    }

    float spillRadiusAt(int i) {
        return spillR[i];
    }

    boolean spillVisibleAt(int i) {
        return spillY[i] >= spillClipTop[i];
    }

    /** Stays solid while the crystal slides, then fades out over the last part of its fall. */
    float spillFade(int i) {
        if (spillMax[i] <= 0f) return 0f;
        float left = Math.max(0f, spillLife[i] / spillMax[i]);
        return left > 0.45f ? 1f : left / 0.45f;
    }

    // ---- internals -------------------------------------------------------------------------------

    private void stepSpill(float dt) {
        float gravity = SPILL_GRAVITY_DP * density;
        for (int i = 0; i < SPILL_SLOTS; i++) {
            if (spillLife[i] <= 0f) continue;
            spillLife[i] -= dt;
            if (spillLife[i] <= 0f) {
                spillLife[i] = 0f;
                continue;
            }
            spillVy[i] += gravity * dt;
            spillX[i] += spillVx[i] * dt;
            spillY[i] += spillVy[i] * dt;
        }
    }

    /**
     * Puts a flake back into play. {@code anywhere} scatters it over the whole surface (the first
     * frame, a resize); otherwise it enters from just above the top edge, at a random height so the
     * field never arrives as one line of dots.
     */
    private void respawn(int i, boolean anywhere) {
        depth[i] = random.nextFloat();
        x[i] = random.nextFloat() * width;
        y[i] = anywhere
                ? random.nextFloat() * height
                : -radiusOf(depth[i]) - random.nextFloat() * height * ENTRY_BAND;
    }

    private void respawnFromSide(int i, boolean fromRight) {
        depth[i] = random.nextFloat();
        float radius = radiusOf(depth[i]);
        x[i] = fromRight ? -radius - random.nextFloat() * width * ENTRY_BAND
                : width + radius + random.nextFloat() * width * ENTRY_BAND;
        y[i] = random.nextFloat() * height;
    }

    private float radiusOf(float d) {
        return lerp(RADIUS_MIN_DP, RADIUS_MAX_DP, d) * density;
    }

    private float fallOf(float d) {
        return lerp(FALL_SLOW_DP, FALL_FAST_DP, d) * density;
    }

    private float swayOf(float d) {
        return SWAY_DP * density * (0.4f + d);
    }

    /** Deterministic per-index phase: no array is needed for the sway. */
    private static float phaseOf(int i) {
        return spot(0x5EED5EEDL, i, 9) * 6.2832f;
    }

    private static float lerp(float from, float to, float t) {
        return from + (to - from) * t;
    }
}
