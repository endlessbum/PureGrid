package tv.puregrid.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * One layer of the falling snow.
 *
 * The home screen puts two of these in its root: a far one just above the backdrop, whose flakes
 * pass behind the clock, the dock and the tiles, and a near one above everything, whose flakes —
 * and the snow lying on the tiles — pass in front of them. Both read the same {@link Snow} field
 * and each draws only its own half of the depth range, so the two layers together are one
 * snowfall with a front and a back instead of two unrelated curtains.
 *
 * Performance: falling flakes are batched into a few round-cap drawPoints calls (grouped by size
 * bucket and quantised opacity) instead of one draw call per flake. There is no blur, no crystal
 * geometry and no per-frame allocation. Snow lying on the top buttons and the dock band is one
 * vector path per face (only seven faces exist), so its edge stays crisp at every density and it
 * never flashes or flickers through an intermediate bitmap. No per-crystal state or landing
 * collision walk is kept at all.
 *
 * The near layer also owns accumulation: each face grows at its own pace toward its own limit.
 * Focus changes drop a button's full cap at once; each piece of the dock sheds on its own clock,
 * so no wave runs across the band. The face rect is resampled while it animates so its cap follows
 * the zoomed size.
 *
 * Neither layer is clickable or focusable, so the remote and the touch panel pass straight through
 * to the interface underneath.
 */
public class SnowView extends View {

    /** The half of the field behind the interface. */
    static final int BAND_BACK = 0;
    /** The half in front of it, plus the snow lying on the surfaces. */
    static final int BAND_FRONT = 1;

    /** One top face that can hold snow, in this view's coordinates. */
    static final class Surface {
        float left, top, right, bottom;
        /** Corner radius of the card (half the height for a capsule pill). */
        float radius;
        /** Stable per-view seed for the drift profile. */
        int seed;
        /** How much snow lies on it, 0 to 1 (grows again after a reset or a shed). */
        float amount;
        /** Independent snow volume for each visible part of the edge. */
        static final int SEGMENTS = 18;
        final float[] segmentAmount = new float[SEGMENTS];
        /** A segment currently letting go: how long is left, its starting volume and emit clock. */
        final float[] shedTime = new float[SEGMENTS];
        final float[] shedFrom = new float[SEGMENTS];
        final float[] shedEmit = new float[SEGMENTS];
        /** Volume a dock piece keeps when it sheds; zero on the top buttons. */
        final float[] shedFloor = new float[SEGMENTS];
        /** Seconds of slow regrowth left after a piece has let go. */
        final float[] regrowDelay = new float[SEGMENTS];
        /** Each piece has its own ceiling and pace, so a new cap is never a copy of the old one. */
        final float[] segmentLimit = new float[SEGMENTS];
        final float[] segmentRate = new float[SEGMENTS];
        /** A whole pill waits between sheds; the dock lets individual pieces go independently. */
        float surfaceCooldown;
        /** Height multiplier: the dock is deep, while small pills stay visually lighter. */
        float heightScale = 1f;
        float clipTop = Float.NEGATIVE_INFINITY;
        float clipBottom = Float.POSITIVE_INFINITY;
        /** Personal rhythm: faces must not all reach their limit on the same frame. */
        float rate = -1f, limit = 1f;
        /**
         * Every piece of the edge keeps its own clock. Sheds are independent events, so two
         * pieces can only let go together by chance — there is no wave across the dock.
         */
        final float[] segmentCooldown = new float[SEGMENTS];
        /** Monotonic id: each automatic shed gets a fresh random span and delay. */
        int shedId;
        void init(int surfaceSeed) {
            rate = BUILD_PER_SECOND * (0.7f + 0.6f * Snow.spot(surfaceSeed, 0, 6));
            limit = 0.82f + 0.18f * Snow.spot(surfaceSeed, 0, 7);
            reseedSegments(0);
            for (int i = 0; i < SEGMENTS; i++) {
                float initial = amount * (0.82f + 0.36f * Snow.spot(surfaceSeed, i, 31));
                segmentAmount[i] = Math.min(initial, segmentLimit[i]);
            }
            amount = segmentAverage();
            surfaceCooldown = heightScale > 3f ? 0f : 12f + 22f * Snow.spot(surfaceSeed, 0, 17);
            resetCooldowns();
        }

        /** Fresh heights and speeds for every piece; one id gives one distinct new cap shape. */
        void reseedSegments(int id) {
            for (int i = 0; i < SEGMENTS; i++) {
                int spot = id * SEGMENTS + i;
                segmentLimit[i] = 0.74f + 0.26f * Snow.spot(seed, spot, 33);
                segmentRate[i] = 0.55f + 0.9f * Snow.spot(seed, spot, 34);
            }
        }

        void resetCooldowns() {
            int id = ++shedId;
            for (int i = 0; i < SEGMENTS; i++) {
                float u = Snow.spot(seed, id * SEGMENTS + i, 13);
                segmentCooldown[i] = heightScale > 3f ? 60f + 140f * u : 8f + 24f * u;
            }
        }

        void resetSegments() {
            for (int i = 0; i < SEGMENTS; i++) {
                segmentAmount[i] = 0f;
                shedTime[i] = 0f;
                shedFloor[i] = 0f;
                regrowDelay[i] = 0f;
            }
            amount = 0f;
            surfaceCooldown = heightScale > 3f ? 0f : 12f + 22f * Snow.spot(seed, shedId, 17);
            resetCooldowns();
        }

        void fillSegments(float value) {
            float total = 0f;
            for (int i = 0; i < SEGMENTS; i++) {
                segmentAmount[i] = Math.min(value, segmentLimit[i]);
                shedTime[i] = 0f;
                shedFloor[i] = 0f;
                regrowDelay[i] = 0f;
                total += segmentAmount[i];
            }
            amount = total / SEGMENTS;
        }

        float segmentAverage() {
            return segmentTotal() / SEGMENTS;
        }

        float segmentTotal() {
            float total = 0f;
            for (float value : segmentAmount) total += value;
            return total;
        }
    }

    /** Hands the layer the faces to draw snow on when the layout moved. */
    interface SurfaceSource {
        void collect(List<Surface> out);
    }

    /** Base snowfall rate, of full depth per second (about six seconds from bare to full). */
    private static final float BUILD_PER_SECOND = 0.16f;
    /** The smallest and largest dot radii, dp. */
    private static final float SPRITE_MIN_DP = 1.2f, SPRITE_MAX_DP = 5.2f;
    /** Cached dot sizes, so growth and depth do not pop. */
    private static final int SIZE_BUCKETS = 6;
    /** Quantised opacity levels for batching the points into a few draw calls. */
    private static final int ALPHA_LEVELS = 4;
    private static final int GROUP_COUNT = SIZE_BUCKETS * ALPHA_LEVELS;
    /** Frames between the slow safety refresh of the face list; explicit requests refresh at once. */
    private static final int IDLE_REFRESH_FRAMES = 48;
    /** Samples per corner arc of a rounded top edge. */
    private static final int ARC_SAMPLES = 8;
    /** Scratch sample positions for one drift outline; plenty for every width and corner size. */
    private static final int MAX_LIP_SAMPLES = 128;
    /**
     * Snow depth above an edge (dp at full fill). The cap sits mostly *above* a pill or the dock;
     * the part hanging inside it is deliberately much shallower, so the lower outline stays a
     * soft, almost flat ripple instead of reading as a row of triangles. The volume removed from
     * the inside is put back on top: the total amount of snow is unchanged.
     */
    private static final float DRIFT_TOP_DP = 4.9f;
    private static final float DRIFT_INSIDE_DP = 2.4f;
    /** How long one piece of a cap takes to melt away instead of vanishing in a single frame. */
    private static final float SHED_DURATION_S = 0.42f;
    /**
     * The dock keeps this share of a piece: only 41% of a cap lets go instead of 82%, so a shed
     * reads as a lighter slump while the band keeps most of its snow.
     */
    private static final float DOCK_SHED_FLOOR = 0.59f;
    /** Every drawn flake is 30% smaller than the physics radius it is binned by. */
    private static final float DOT_SIZE_SCALE = 0.7f;

    private final Snow snow;
    private final int band;
    private final float density;
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint driftDrawPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path lipPath = new Path();
    private final float[] lipSamples = new float[MAX_LIP_SAMPLES];
    private final float[] lipTop = new float[MAX_LIP_SAMPLES];
    private final float[] lipBottom = new float[MAX_LIP_SAMPLES];
    private final float[] spriteRadius = new float[SIZE_BUCKETS];
    /** Packed point batches: [x,y] pairs for every active flake and shed particle of this layer. */
    private final float[] pointBuffer;
    private final int[] groupCount = new int[GROUP_COUNT];
    private final int[] groupStart = new int[GROUP_COUNT];
    private final int[] groupCursor = new int[GROUP_COUNT];
    private final List<Surface> surfaces = new ArrayList<>();
    private SurfaceSource source;
    private boolean surfacesDirty = true;
    private boolean reducedMotion;
    private boolean driftsEnabled = true;
    private boolean driftAnimationsEnabled = true;
    private boolean flakesEnabled = true;
    private long lastDraw;
    private int frame;

    SnowView(Context context, Snow snow, int band) {
        super(context);
        this.snow = snow;
        this.band = band;
        this.density = context.getResources().getDisplayMetrics().density;
        pointBuffer = new float[(snow.capacity() + Snow.SPILL_SLOTS) * 2];
        for (int b = 0; b < SIZE_BUCKETS; b++) {
            spriteRadius[b] = (SPRITE_MIN_DP + (SPRITE_MAX_DP - SPRITE_MIN_DP) * b
                    / (float) (SIZE_BUCKETS - 1)) * density;
        }
        dotPaint.setStyle(Paint.Style.STROKE);
        dotPaint.setStrokeCap(Paint.Cap.ROUND);
        dotPaint.setColor(0xFFFFFFFF);
        driftDrawPaint.setStyle(Paint.Style.FILL);
        driftDrawPaint.setColor(0xFFFFFFFF);
        // Full-screen and alpha-free, like the backdrop: no offscreen layer on any frame.
        setWillNotDraw(false);
        setClickable(false);
        setFocusable(false);
        setFocusableInTouchMode(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    /** Full-screen and alpha-free, like the backdrop: no offscreen layer on any frame. */
    @Override
    public boolean hasOverlappingRendering() {
        return false;
    }

    void setSurfaceSource(SurfaceSource source) {
        this.source = source;
        surfaces.clear();
        surfacesDirty = true;
    }

    /**
     * The home screen moved something: scroll, focus zoom, a pill appearing. The face list is
     * rebuilt on the next draw instead of every frame.
     */
    void requestSurfaceRefresh() {
        surfacesDirty = true;
    }

    /** Reduced motion keeps the accumulation but stops it from shedding and falling. */
    void setReducedMotion(boolean reduced) {
        reducedMotion = reduced;
    }

    void setDriftsEnabled(boolean enabled) {
        driftsEnabled = enabled;
        invalidate();
    }

    void setFlakesEnabled(boolean enabled) {
        flakesEnabled = enabled;
        invalidate();
    }

    void setDriftAnimationsEnabled(boolean enabled) {
        driftAnimationsEnabled = enabled;
        if (!enabled) {
            for (Surface surface : surfaces) {
                if (surface.rate < 0f) surface.init(surface.seed);
                surface.fillSegments(surface.limit);
                surface.resetCooldowns();
            }
        }
        invalidate();
    }

    /** Used by callers that just want a face bare; the animated path is {@link #shedAll}. */
    void clearSurface(Surface surface) {
        // Static drifts must not react to focus at all: no shed, no reset, no particles.
        if (surface == null || !driftAnimationsEnabled) return;
        surface.resetSegments();
    }

    /**
     * Focus leaves a top button: its whole cap slumps off over a few tenths of a second instead of
     * vanishing in one frame. The pieces start at slightly different moments, so even a full shed
     * reads as snow giving way, not a puff.
     */
    void shedAll(Surface surface) {
        if (surface == null || !driftAnimationsEnabled || surface.amount <= 0.02f) return;
        int id = ++surface.shedId;
        // The cap that grows back is a new one: different heights and different speeds everywhere.
        surface.reseedSegments(id);
        for (int i = 0; i < Surface.SEGMENTS; i++) {
            float amount = surface.segmentAmount[i];
            if (amount <= 0.01f) continue;
            surface.shedFrom[i] = amount;
            surface.shedFloor[i] = surface.heightScale > 3f ? amount * DOCK_SHED_FLOOR : 0f;
            surface.shedTime[i] = SHED_DURATION_S;
            surface.shedEmit[i] = 0.05f + 0.05f * Snow.spot(surface.seed, id + i, 16);
            float base = surface.heightScale > 3f ? 4f : 2f;
            surface.regrowDelay[i] = base + base * Snow.spot(surface.seed, id + i, 19);
        }
    }

    /**
     * Each edge piece has its own timer. When one runs out, only that piece lets go; the next one
     * is elsewhere and at another time. Two pieces can still coincide, but only by chance.
     */
    private void advanceAutoShed(Surface surface, float dt) {
        // A pill sheds as a rare event on the whole face, not once per tiny segment.
        boolean pill = surface.heightScale <= 2f;
        surface.surfaceCooldown -= dt;
        for (int i = 0; i < Surface.SEGMENTS; i++) {
            // A piece already sliding handles its own volume and particles; don't start it twice.
            if (advanceSegmentShed(surface, i, dt)) continue;
            surface.segmentCooldown[i] -= dt;
            if (surface.segmentCooldown[i] > 0f) continue;
            if (pill && surface.surfaceCooldown > 0f) continue;
            if (surface.segmentAmount[i] <= 0.05f) {
                surface.segmentCooldown[i] = 1f;   // it has not grown back yet; try again shortly
                continue;
            }
            int id = ++surface.shedId;
            beginSegmentShed(surface, i);
            surface.segmentCooldown[i] = pill
                    ? 12f + 28f * Snow.spot(surface.seed, id, 14)
                    : 75f + 150f * Snow.spot(surface.seed, id, 14);
            if (pill) surface.surfaceCooldown = 14f + 24f * Snow.spot(surface.seed, id, 18);
        }
        surface.amount = surface.segmentAverage();
    }

    private void beginSegmentShed(Surface surface, int segment) {
        float amount = surface.segmentAmount[segment];
        if (amount <= 0.01f) return;
        surface.shedFrom[segment] = amount;
        surface.shedFloor[segment] = surface.heightScale > 3f ? amount * DOCK_SHED_FLOOR : 0f;
        surface.shedTime[segment] = SHED_DURATION_S;
        // Let the cap visibly start receding before the first crystals appear.
        surface.shedEmit[segment] = 0.05f;
        surface.regrowDelay[segment] = surface.heightScale > 3f ? 6f : 3f;
    }

    /**
     * Melts one cap piece over time and releases small groups of crystals as it goes. Returns true
     * while that piece is still shedding.
     */
    private boolean advanceSegmentShed(Surface surface, int segment, float dt) {
        if (surface.shedTime[segment] <= 0f) return false;
        surface.shedTime[segment] -= dt;
        float progress = 1f - Math.max(0f, surface.shedTime[segment]) / SHED_DURATION_S;
        float floor = surface.shedFloor[segment];
        float current = floor + (surface.shedFrom[segment] - floor) * (1f - progress);
        if (surface.shedTime[segment] <= 0f) current = floor;
        surface.segmentAmount[segment] = current;
        // Only the snow actually leaving the cap becomes particles: the dock's retained share
        // never turns into a visible puff, so its sheds stay gentle.
        float release = current - floor;
        surface.shedEmit[segment] -= dt;
        if (surface.shedEmit[segment] <= 0f && release > 0.01f) {
            emitSpill(surface, segment, surface.shedId * 32 + segment, release);
            surface.shedEmit[segment] = 0.075f;
        }
        return true;
    }

    /** Scratch strip for the neighbouring button, reused by every emit in a frame. */
    private final float[] neighborRange = new float[2];

    /** Finds the next pill in the same row whose top edge covers this piece of the cap. */
    private void findNeighborStrip(Surface s, float segLeft, float segRight) {
        neighborRange[0] = Float.POSITIVE_INFINITY;
        neighborRange[1] = Float.NEGATIVE_INFINITY;
        for (Surface other : surfaces) {
            if (other == s || Math.abs(other.top - s.top) > density * 12f) continue;
            if (other.right <= segLeft || other.left >= segRight) continue;
            neighborRange[0] = other.left;
            neighborRange[1] = other.right;
            return;
        }
    }

    /**
     * Releases a small group of crystals. Edge pieces slide towards their own edge; only crystals
     * born over a neighbouring button get the slight deflection, never the whole sliding mass.
     */
    private void emitSpill(Surface surface, int segment, int seed, float release) {
        // The visible edge comes from the volume still lying there; the particles themselves come
        // only from the share that is leaving, so a floor on the dock never produces a bare patch.
        float amount = surface.segmentAmount[segment];
        if (amount <= 0.01f || release <= 0.01f) return;
        float width = Math.max(1f, surface.right - surface.left);
        float segmentWidth = width / Surface.SEGMENTS;
        float left = surface.left + segment * segmentWidth;
        float span = segmentWidth * (0.58f + 0.38f * Snow.spot(surface.seed, seed, 10));
        float right = Math.min(surface.right, left + span);
        float edge = Snow.topEdgeY(left + span * 0.5f, surface.left, surface.top,
                surface.right, surface.radius);
        float top = edge - density * DRIFT_TOP_DP * surface.heightScale * amount;
        float direction = segment <= 1 ? -1f
                : segment >= Surface.SEGMENTS - 2 ? 1f : 0f;
        findNeighborStrip(surface, left, right);
        // The dock carries a much larger cap: one shed puts twice as much snow into the air as the
        // previous version, while the top buttons keep their previous amount.
        float volume = release * (surface.heightScale > 3f ? 4f : 0.5f);
        snow.spill(left, top, right, volume,
                surface.clipTop, direction, neighborRange[0], neighborRange[1]);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        snow.setMetrics(w, h, density);
        surfacesDirty = true;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        long now = SystemClock.uptimeMillis();
        float dt = lastDraw == 0L ? 0f : Math.min(0.1f, (now - lastDraw) / 1000f);
        lastDraw = now;
        frame++;

        if (band == BAND_FRONT) {
            if (surfacesDirty || (frame % IDLE_REFRESH_FRAMES) == 0) collectSurfaces();
            refreshSurfaces(dt);
            drawDrifts(canvas);
        }
        if (flakesEnabled) drawFlakes(canvas);
    }

    /** Re-measures the faces: only when the home screen says something moved, plus a slow safety pass. */
    private void collectSurfaces() {
        surfaces.clear();
        if (source != null) source.collect(surfaces);
        surfacesDirty = false;
    }

    /**
     * Runs the surfaces' clocks: a drift grows at its own pace toward its own limit, and a shed
     * lets go in small pieces from a different random span each time.
     */
    private void refreshSurfaces(float dt) {
        for (int i = 0; i < surfaces.size(); i++) {
            Surface s = surfaces.get(i);
            if (s.rate < 0f) {
                s.init(s.seed);
                // A surface collected while drifts were static starts at its full, frozen cap.
                if (!driftAnimationsEnabled) s.fillSegments(s.limit);
            }
            // Static mode freezes the caps completely: no growth, no shed, no particles.
            if (!driftAnimationsEnabled) continue;
            // Drifts disabled: no growth, no shed, no particles at all (not just no drawing).
            if (!driftsEnabled) continue;
            if (!reducedMotion) advanceAutoShed(s, dt);
            // Reduced motion keeps the accumulation but never lets a shed run: any leftover shedTime
            // would otherwise strand segments forever (they are excluded from regrowth).
            if (reducedMotion) {
                for (int segment = 0; segment < Surface.SEGMENTS; segment++)
                    s.shedTime[segment] = 0f;
            }
            float growth = dt * s.rate;
            for (int segment = 0; segment < Surface.SEGMENTS; segment++) {
                // A piece that is already sliding must melt, not grow back underneath itself.
                if (s.shedTime[segment] > 0f) continue;
                float pace = 1f;
                if (s.regrowDelay[segment] > 0f) {
                    s.regrowDelay[segment] = Math.max(0f, s.regrowDelay[segment] - dt);
                    // The dock's shed patch fills in faster still; buttons keep their slow pace.
                    pace = s.heightScale > 3f ? 1.4f : 0.35f;
                }
                float variation = 0.8f + 0.4f * Snow.spot(s.seed, segment, 32);
                s.segmentAmount[segment] = Math.min(s.segmentLimit[segment],
                        s.segmentAmount[segment] + growth * s.segmentRate[segment] * variation * pace);
            }
            s.amount = s.segmentAverage();
        }
    }

    /**
     * Draws one growing snowdrift per face as a crisp vector path. There are only seven faces
     * (six top buttons and the dock band), so drawing the paths directly every frame is cheap and
     * avoids any bitmap update or flicker; anti-aliasing is done on the final edge.
     */
    private void drawDrifts(Canvas canvas) {
        if (!driftsEnabled) return;
        for (int i = 0; i < surfaces.size(); i++) {
            Surface s = surfaces.get(i);
            if (s.amount <= 0.02f) continue;
            float width = s.right - s.left;
            if (width <= 0f) continue;
            float rad = Math.max(0f, Math.min(s.radius, width * 0.5f));
            buildLip(s, width, rad);
            int save = canvas.save();
            if (s.clipTop > Float.NEGATIVE_INFINITY || s.clipBottom < Float.POSITIVE_INFINITY) {
                // clipRect needs a finite bottom: an infinite rect is rejected by Skia, which made
                // the dock's cap paint straight over the header instead of disappearing behind it.
                float bottom = s.clipBottom == Float.POSITIVE_INFINITY
                        ? getHeight() : Math.min(s.clipBottom, getHeight());
                canvas.clipRect(0f, s.clipTop, getWidth(), bottom);
            }
            driftDrawPaint.setColor(0xFFFFFFFF);
            driftDrawPaint.setAlpha(255);
            canvas.drawPath(lipPath, driftDrawPaint);
            canvas.restoreToCount(save);
        }
    }

    private void buildLip(Surface s, float width, float rad) {
        lipPath.reset();
        int n = 0;
        if (rad <= 0.5f) {
            int samples = Math.max(2, Math.min(MAX_LIP_SAMPLES - 1,
                    Math.round(width / (density * 3f)) + 1));
            for (int k = 0; k <= samples; k++) lipSamples[n++] = s.left + width * k / samples;
        } else {
            // Left quarter arc: the leftmost point up to the start of the straight top edge.
            for (int k = 0; k <= ARC_SAMPLES; k++) {
                float t = k / (float) ARC_SAMPLES;
                lipSamples[n++] = s.left + rad * (1f - (float) Math.cos(t * Math.PI * 0.5));
            }
            float straight = Math.max(0f, width - 2f * rad);
            int mid = straight > 0.5f
                    ? Math.max(2, Math.min(64, Math.round(straight / (density * 3f)) + 1))
                    : 1;
            for (int k = 1; k < mid; k++) {
                lipSamples[n++] = s.left + rad + straight * k / mid;
            }
            // Right quarter arc: the start of the straight top edge to the rightmost point.
            for (int k = 0; k <= ARC_SAMPLES; k++) {
                float t = k / (float) ARC_SAMPLES;
                lipSamples[n++] = s.right - rad + rad * (float) Math.sin(t * Math.PI * 0.5);
            }
        }
        if (n < 2) return;
        for (int k = 0; k < n; k++) {
            float x = lipSamples[k];
            float t = (x - s.left) / width;
            float localAmount = segmentAmountAt(s, t);
            float edge = Snow.topEdgeY(x, s.left, s.top, s.right, s.radius);
            lipTop[k] = edge - density * DRIFT_TOP_DP * localAmount * s.heightScale
                    * topProfile(s.seed, t);
            lipBottom[k] = edge + density * DRIFT_INSIDE_DP * localAmount * s.heightScale
                    * bottomProfile(s.seed, t);
        }
        lipPath.moveTo(lipSamples[0], lipTop[0]);
        appendSmoothCurve(lipPath, lipSamples, lipTop, n, false);
        lipPath.lineTo(lipSamples[n - 1], lipBottom[n - 1]);
        appendSmoothCurve(lipPath, lipSamples, lipBottom, n, true);
        lipPath.close();
    }

    private static void appendSmoothCurve(Path path, float[] x, float[] y, int count, boolean reverse) {
        if (reverse) {
            for (int i = count - 2; i >= 0; i--) {
                float midX = (x[i] + x[i + 1]) * 0.5f;
                float midY = (y[i] + y[i + 1]) * 0.5f;
                path.quadTo(x[i], y[i], midX, midY);
            }
            path.lineTo(x[0], y[0]);
        } else {
            for (int i = 1; i < count - 1; i++) {
                float midX = (x[i] + x[i + 1]) * 0.5f;
                float midY = (y[i] + y[i + 1]) * 0.5f;
                path.quadTo(x[i], y[i], midX, midY);
            }
            path.lineTo(x[count - 1], y[count - 1]);
        }
    }

    /**
     * Smooth rounded ends: the drift meets the card outline over the first few percent of its width
     * instead of ending in a sharp corner.
     */
    private static float driftTaper(float t) {
        float end = Math.min(t, 1f - t);
        float u = Math.max(0f, Math.min(1f, end * 12f));
        return u * u * (3f - 2f * u);
    }

    /** Smooth value noise along a face, 0..1, stable for a given seed and salt. */
    private static float smoothNoise(long seed, float t, int salt) {
        float g = t * 17f;
        int i = (int) Math.floor(g);
        float f = g - i;
        float u = f * f * (3f - 2f * f);
        float a = Snow.spot(seed, i, salt), b = Snow.spot(seed, i + 1, salt);
        return a + (b - a) * u;
    }

    private static float segmentAmountAt(Surface surface, float t) {
        float p = Math.max(0f, Math.min(Surface.SEGMENTS - 1f, t * Surface.SEGMENTS - 0.5f));
        int left = (int) p;
        int right = Math.min(Surface.SEGMENTS - 1, left + 1);
        float fraction = p - left;
        return surface.segmentAmount[left]
                + (surface.segmentAmount[right] - surface.segmentAmount[left]) * fraction;
    }

    /** Wavy top of the drift: clearly uneven, with a smooth taper at both ends. */
    private static float topProfile(long seed, float t) {
        return driftTaper(t) * (0.55f + 0.65f * smoothNoise(seed, t, 21));
    }

    /** Lower edge of the drift: follows the outline with a flat, shallow ripple, never spikes. */
    private static float bottomProfile(long seed, float t) {
        return driftTaper(t) * (0.78f + 0.22f * smoothNoise(seed, t, 22));
    }

    /**
     * Batches this layer's flakes — and, on the front layer, the shed particles — into a handful of
     * round-cap drawPoints calls, grouped by size bucket and quantised opacity. One draw call per
     * flake was the main frame cost on the TV GPU; now the whole snowfall is a few calls.
     */
    private void drawFlakes(Canvas canvas) {
        boolean front = band == BAND_FRONT;
        for (int g = 0; g < GROUP_COUNT; g++) groupCount[g] = 0;
        int n = snow.size();
        for (int i = 0; i < n; i++) {
            if ((snow.depthAt(i) >= Snow.DEPTH_SPLIT) != front) continue;
            groupCount[groupFor(snow.radiusAt(i), snow.alphaAt(i))]++;
        }
        if (front) {
            for (int i = 0; i < Snow.SPILL_SLOTS; i++) {
                if (!snow.spillAlive(i) || !snow.spillVisibleAt(i)) continue;
                int alpha = (int) (235f * snow.spillFade(i));
                groupCount[groupFor(snow.spillRadiusAt(i), alpha)]++;
            }
        }
        int offset = 0;
        for (int g = 0; g < GROUP_COUNT; g++) {
            groupStart[g] = offset;
            groupCursor[g] = offset;
            offset += groupCount[g];
        }
        if (offset == 0) return;
        for (int i = 0; i < n; i++) {
            if ((snow.depthAt(i) >= Snow.DEPTH_SPLIT) != front) continue;
            int g = groupFor(snow.radiusAt(i), snow.alphaAt(i));
            int at = groupCursor[g]++ * 2;
            pointBuffer[at] = snow.xAt(i);
            pointBuffer[at + 1] = snow.yAt(i);
        }
        if (front) {
            for (int i = 0; i < Snow.SPILL_SLOTS; i++) {
                if (!snow.spillAlive(i) || !snow.spillVisibleAt(i)) continue;
                int alpha = (int) (235f * snow.spillFade(i));
                int g = groupFor(snow.spillRadiusAt(i), alpha);
                int at = groupCursor[g]++ * 2;
                pointBuffer[at] = snow.spillXAt(i);
                pointBuffer[at + 1] = snow.spillYAt(i);
            }
        }
        for (int g = 0; g < GROUP_COUNT; g++) {
            int count = groupCount[g];
            if (count == 0) continue;
            int bucket = g / ALPHA_LEVELS;
            int alphaLevel = g % ALPHA_LEVELS;
            dotPaint.setStrokeWidth(spriteRadius[bucket] * 2f * DOT_SIZE_SCALE);
            dotPaint.setAlpha((alphaLevel * 256 + 128) / ALPHA_LEVELS);
            canvas.drawPoints(pointBuffer, groupStart[g] * 2, count * 2, dotPaint);
        }
    }

    private int groupFor(float r, int alpha) {
        int bucket = bucketFor(r);
        int a = Math.max(0, Math.min(255, alpha));
        int level = Math.min(ALPHA_LEVELS - 1, a * ALPHA_LEVELS / 256);
        return bucket * ALPHA_LEVELS + level;
    }

    private int bucketFor(float r) {
        int bucket = 0;
        for (int b = 1; b < SIZE_BUCKETS; b++) {
            if (r < (spriteRadius[b] + spriteRadius[b - 1]) * 0.5f) break;
            bucket = b;
        }
        return bucket;
    }
}
