package mindustry.graphics;

/**
 * Pure-Java policy and zero-GC data structures for tiered rendering optimization.
 *
 * <p>Three user-selectable modes:
 * <ul>
 *   <li>{@link #MODE_OFF} (0): Vanilla rendering path with zero alteration.</li>
 *   <li>{@link #MODE_STANDARD} (1, default): Strictly visual-preserving optimizations
 *       (idle FBO skipping, viewport light clipping, chunk rebuild budgeting, stationary
 *       invalidation throttling, sub-pixel far-zoom conveyor item culling, and tight
 *       same-spot micro-spark deduplication).</li>
 *   <li>{@link #MODE_AGGRESSIVE} (2): Low-end device mode that further tightens LOD
 *       thresholds, collapses multi-layer non-turret blocks at far zoom / dense scenes,
 *       freezes distant conveyor animations, trims decorative lights/cracks/power lasers,
 *       and applies stricter spark deduplication while preserving silhouettes, team colors,
 *       turret barrels, bullets, shields, and major explosions.</li>
 * </ul>
 *
 * <p>Intentionally free of Arc/Mindustry runtime dependencies and Java 8+ API 24 methods
 * so it remains Android minSdk 21 compatible and directly unit-testable on the JVM.
 */
public final class RenderOptimizationPolicy{

    public static final int MODE_OFF = 0;
    public static final int MODE_STANDARD = 1;
    public static final int MODE_AGGRESSIVE = 2;

    /** Dynamic visible block count threshold above which Aggressive mode enables high-density protection. */
    public static final int HIGH_DENSITY_BLOCK_THRESHOLD = 800;

    /** Vanilla Lod thresholds (matching Lod.java: 1.4f and 0.8f). */
    public static final float VANILLA_LOD_THRESHOLD_1 = 1.4f;
    public static final float VANILLA_LOD_THRESHOLD_2 = 0.8f;

    /** Aggressive Lod thresholds for low-end devices (culls far details earlier as zoom pulls out). */
    public static final float AGGRESSIVE_LOD_THRESHOLD_1 = 2.0f;
    public static final float AGGRESSIVE_LOD_THRESHOLD_2 = 1.25f;

    /** Standard mode hides conveyor items only when a single tile is smaller than ~3.4px. */
    public static final float STANDARD_CONVEYOR_ITEM_MIN_SCALE = 0.42f;
    /** Aggressive mode hides conveyor items and freezes belt scrolling at mid-far zoom. */
    public static final float AGGRESSIVE_CONVEYOR_ITEM_MIN_SCALE = 0.95f;

    /** Bridge arrow & connector detail zoom thresholds (Standard: full vanilla when zoomed in, simplified when zoomed out). */
    public static final float STANDARD_BRIDGE_ARROW_MIN_SCALE = 1.55f;
    public static final float STANDARD_BRIDGE_ARROW_FULL_SCALE = 2.05f;
    public static final float AGGRESSIVE_BRIDGE_ARROW_MIN_SCALE = 2.00f;
    public static final float AGGRESSIVE_BRIDGE_ARROW_FULL_SCALE = 2.60f;
    public static final float STANDARD_BRIDGE_DETAIL_MIN_SCALE = 1.8f;
    public static final float AGGRESSIVE_BRIDGE_DETAIL_MIN_SCALE = 2.2f;

    /** Idle multi-part turret preview collapse & shadow zoom thresholds (active firing/recoiling turrets always draw full parts). */
    public static final float STANDARD_TURRET_FULL_PARTS_MIN_SCALE = 2.0f;
    public static final float AGGRESSIVE_TURRET_FULL_PARTS_MIN_SCALE = 2.6f;
    public static final float STANDARD_IDLE_TURRET_SHADOW_MIN_SCALE = 1.15f;
    public static final float AGGRESSIVE_IDLE_TURRET_SHADOW_MIN_SCALE = 2.0f;

    /** Multi-tile liquid basin (e.g. LandingPad 4x4 tiled liquid) single-sprite merge zoom thresholds. */
    public static final float STANDARD_TILED_LIQUID_MIN_SCALE = 2.2f;
    public static final float AGGRESSIVE_TILED_LIQUID_MIN_SCALE = 2.8f;

    /** Power laser end-cap zoom thresholds (collapses 3-primitive laser into 1 continuous line when zoomed out). */
    public static final float STANDARD_POWER_LASER_CAPS_MIN_SCALE = 1.6f;
    public static final float AGGRESSIVE_POWER_LASER_CAPS_MIN_SCALE = 2.2f;

    /** Projector (mend / overdrive) animated line-border progressive fade zoom bands. */
    public static final float STANDARD_PROJECTOR_LINES_MIN_SCALE = 1.35f;
    public static final float STANDARD_PROJECTOR_LINES_FULL_SCALE = 1.85f;
    public static final float AGGRESSIVE_PROJECTOR_LINES_MIN_SCALE = 1.75f;
    public static final float AGGRESSIVE_PROJECTOR_LINES_FULL_SCALE = 2.35f;

    /**
     * Progressive screen-space radius fade bands (in logical dp) for small static block/environment lights.
     * Lights fade smoothly from 1.0 -> 0.0 as zoom pulls out rather than popping off or flickering by QuadTree order.
     * Large/important lights (>= IMPORTANT_LIGHT_MIN_RADIUS) and dynamic unit/bullet lights are never faded.
     */
    public static final float STANDARD_LIGHT_FADE_END_PX = 16f;
    public static final float STANDARD_LIGHT_FADE_START_PX = 44f;
    public static final float AGGRESSIVE_LIGHT_FADE_END_PX = 38f;
    public static final float AGGRESSIVE_LIGHT_FADE_START_PX = 88f;

    /** High runaway emergency ceilings only (prevents QuadTree-order quadrant blackouts during normal play). */
    public static final int STANDARD_MAX_BLOCK_CIRCLE_LIGHTS = 2048;
    public static final int STANDARD_MAX_CIRCLE_LIGHTS = 2560;
    public static final int STANDARD_IMPORTANT_CIRCLE_LIGHTS_CAP = 3072;
    public static final int AGGRESSIVE_MAX_BLOCK_CIRCLE_LIGHTS = 1024;
    public static final int AGGRESSIVE_MAX_CIRCLE_LIGHTS = 1408;
    public static final int AGGRESSIVE_IMPORTANT_CIRCLE_LIGHTS_CAP = 1792;
    public static final float IMPORTANT_LIGHT_MIN_RADIUS = 90f;
    public static final float IMPORTANT_LIGHT_MIN_OPACITY = 0.45f;
    public static final float AGGRESSIVE_SMALL_LIGHT_MAX_RADIUS = 65f;

    /** Dirty chunk rebuild budgets per frame (0 = unlimited / vanilla). */
    public static final int STANDARD_MAX_DIRTY_CHUNKS_PER_FRAME = 4;
    public static final int AGGRESSIVE_MAX_DIRTY_CHUNKS_PER_FRAME = 2;

    /** Stationary-camera TileChangeEvent view rebuild throttle in frames (0 = immediate / vanilla). */
    public static final int STANDARD_STATIC_INVALIDATION_THROTTLE_FRAMES = 2;
    public static final int AGGRESSIVE_STATIC_INVALIDATION_THROTTLE_FRAMES = 4;

    /** Eligibility bounds for micro-spark effect deduplication (protects major explosions/beams). */
    public static final float DEDUP_MAX_EFFECT_LIFETIME = 40f;
    public static final float DEDUP_MAX_EFFECT_CLIP = 96f;
    public static final float AGGRESSIVE_TINY_SPARK_MAX_LIFETIME = 26f;
    public static final float AGGRESSIVE_TINY_SPARK_MAX_CLIP = 64f;

    public static final float STANDARD_EFFECT_CELL_SIZE = 16f;
    public static final float STANDARD_EFFECT_WINDOW_TICKS = 2f;
    public static final int STANDARD_EFFECT_SOFT_CAP = 450;

    public static final float AGGRESSIVE_EFFECT_CELL_SIZE = 32f;
    public static final float AGGRESSIVE_EFFECT_WINDOW_TICKS = 4f;
    public static final int AGGRESSIVE_EFFECT_SOFT_CAP = 140;

    private RenderOptimizationPolicy(){
    }

    public static int clampMode(int mode){
        if(mode <= MODE_OFF) return MODE_OFF;
        if(mode >= MODE_AGGRESSIVE) return MODE_AGGRESSIVE;
        return MODE_STANDARD;
    }

    public static boolean isEnabled(int mode){
        return clampMode(mode) != MODE_OFF;
    }

    /**
     * Normalizes physical pixel zoom scale ({@code graphics.getWidth() / camera.width}) by display/UI
     * density ({@code Scl.scl(1f)}, clamped to {@code >= 1f}) so high-DPI mobile screens trigger LOD
     * and far-zoom batch cuts at the same logical tile size as 1x desktop screens.
     */
    public static float normalizeZoomScale(float rawScale, float dpScale){
        if(!(rawScale > 0f) || rawScale == Float.POSITIVE_INFINITY) return 0f;
        float effectiveDp = dpScale > 1f ? dpScale : 1f;
        return rawScale / effectiveDp;
    }

    public static boolean isHighDensity(int mode, int visibleDynamicBlocks){
        return clampMode(mode) == MODE_AGGRESSIVE && visibleDynamicBlocks >= HIGH_DENSITY_BLOCK_THRESHOLD;
    }

    /** Lossless optimization: skip offscreen effectBuffer begin/end/blit when no draw occurred on that layer. */
    public static boolean shouldSkipIdleEffectFbo(int mode){
        return clampMode(mode) != MODE_OFF;
    }

    /** Lossless optimization: skip lights whose bounding circle/box cannot intersect the current camera viewport. */
    public static boolean shouldClipLightsToViewport(int mode){
        return clampMode(mode) != MODE_OFF;
    }

    public static float getLodThreshold1(int mode){
        return clampMode(mode) == MODE_AGGRESSIVE ? AGGRESSIVE_LOD_THRESHOLD_1 : VANILLA_LOD_THRESHOLD_1;
    }

    public static float getLodThreshold2(int mode){
        return clampMode(mode) == MODE_AGGRESSIVE ? AGGRESSIVE_LOD_THRESHOLD_2 : VANILLA_LOD_THRESHOLD_2;
    }

    /** Returns 0 for unlimited (vanilla). */
    public static int getMaxDirtyChunksPerFrame(int mode){
        int m = clampMode(mode);
        if(m == MODE_STANDARD) return STANDARD_MAX_DIRTY_CHUNKS_PER_FRAME;
        if(m == MODE_AGGRESSIVE) return AGGRESSIVE_MAX_DIRTY_CHUNKS_PER_FRAME;
        return 0;
    }

    /** Returns 0 for immediate rebuild (vanilla). */
    public static int getStaticInvalidationThrottleFrames(int mode){
        int m = clampMode(mode);
        if(m == MODE_STANDARD) return STANDARD_STATIC_INVALIDATION_THROTTLE_FRAMES;
        if(m == MODE_AGGRESSIVE) return AGGRESSIVE_STATIC_INVALIDATION_THROTTLE_FRAMES;
        return 0;
    }

    public static boolean shouldDrawConveyorItems(int mode, float zoomScale, boolean highDensity){
        int m = clampMode(mode);
        if(m == MODE_OFF) return true;
        if(m == MODE_STANDARD) return zoomScale >= STANDARD_CONVEYOR_ITEM_MIN_SCALE;
        return !highDensity && zoomScale >= AGGRESSIVE_CONVEYOR_ITEM_MIN_SCALE;
    }

    public static boolean shouldAnimateConveyorBelt(int mode, float zoomScale, boolean highDensity){
        if(clampMode(mode) != MODE_AGGRESSIVE) return true;
        return !highDensity && zoomScale >= AGGRESSIVE_CONVEYOR_ITEM_MIN_SCALE;
    }

    /** Smoothstep helper in [0, 1] for gradual visual fade bands without abrupt popping. */
    public static float smoothStep(float value, float edge0, float edge1){
        if(edge1 <= edge0) return value >= edge1 ? 1f : 0f;
        float t = (value - edge0) / (edge1 - edge0);
        if(t <= 0f) return 0f;
        if(t >= 1f) return 1f;
        return t * t * (3f - 2f * t);
    }

    public static boolean shouldDrawPowerLasers(int mode, boolean lod2, boolean highDensity){
        if(clampMode(mode) != MODE_AGGRESSIVE) return true;
        return lod2;
    }

    public static boolean shouldDrawPowerLaserCaps(int mode, float zoomScale, boolean highDensity){
        int m = clampMode(mode);
        if(m == MODE_OFF) return true;
        if(m == MODE_STANDARD) return zoomScale >= STANDARD_POWER_LASER_CAPS_MIN_SCALE;
        return !highDensity && zoomScale >= AGGRESSIVE_POWER_LASER_CAPS_MIN_SCALE;
    }

    public static boolean shouldDrawBridgeSpan(int mode, boolean lod2, boolean highDensity){
        if(clampMode(mode) != MODE_AGGRESSIVE) return true;
        return lod2;
    }

    public static boolean shouldDrawBridgeEndCaps(int mode, float zoomScale, boolean highDensity){
        int m = clampMode(mode);
        if(m == MODE_OFF) return true;
        if(m == MODE_STANDARD) return zoomScale >= STANDARD_BRIDGE_DETAIL_MIN_SCALE;
        return !highDensity && zoomScale >= AGGRESSIVE_BRIDGE_DETAIL_MIN_SCALE;
    }

    /** Progressive alpha multiplier for bridge flow arrows (fades smoothly instead of popping). */
    public static float getBridgeArrowAlpha(int mode, float zoomScale, float lodAlpha1){
        if(lodAlpha1 <= 0f) return 0f;
        int m = clampMode(mode);
        if(m == MODE_OFF) return lodAlpha1;
        if(m == MODE_STANDARD){
            return lodAlpha1 * smoothStep(zoomScale, STANDARD_BRIDGE_ARROW_MIN_SCALE, STANDARD_BRIDGE_ARROW_FULL_SCALE);
        }
        return lodAlpha1 * smoothStep(zoomScale, AGGRESSIVE_BRIDGE_ARROW_MIN_SCALE, AGGRESSIVE_BRIDGE_ARROW_FULL_SCALE);
    }

    public static boolean shouldDrawBridgeArrows(int mode, float zoomScale, boolean lod1, boolean highDensity){
        if(!lod1) return false;
        int m = clampMode(mode);
        if(m == MODE_OFF) return true;
        return getBridgeArrowAlpha(m, zoomScale, 1f) >= (1f / 255f);
    }

    public static boolean shouldDrawProjectorOverlay(int mode, boolean lod2, boolean highDensity){
        // Relies on smooth Lod.alpha2 fade (Aggressive already tightens Lod.threshold2) so panning never pops glows.
        return lod2;
    }

    /** Progressive alpha multiplier for mend/overdrive projector animated fluorescent squares. */
    public static float getProjectorLineAlpha(int mode, float zoomScale, float lodAlpha2){
        if(lodAlpha2 <= 0f) return 0f;
        int m = clampMode(mode);
        if(m == MODE_OFF) return lodAlpha2;
        if(m == MODE_STANDARD){
            return lodAlpha2 * smoothStep(zoomScale, STANDARD_PROJECTOR_LINES_MIN_SCALE, STANDARD_PROJECTOR_LINES_FULL_SCALE);
        }
        return lodAlpha2 * smoothStep(zoomScale, AGGRESSIVE_PROJECTOR_LINES_MIN_SCALE, AGGRESSIVE_PROJECTOR_LINES_FULL_SCALE);
    }

    public static boolean shouldDrawProjectorLines(int mode, float zoomScale, boolean lod2, boolean highDensity){
        if(!lod2) return false;
        int m = clampMode(mode);
        if(m == MODE_OFF) return true;
        return getProjectorLineAlpha(m, zoomScale, 1f) >= (1f / 255f);
    }

    /** Progressive alpha multiplier for additive DrawGlowRegion layers in Aggressive mode before DrawMulti collapse. */
    public static float getGlowRegionAlpha(int mode, float lodAlpha2){
        if(clampMode(mode) != MODE_AGGRESSIVE) return 1f;
        return lodAlpha2 <= 0f ? 0f : (lodAlpha2 >= 1f ? 1f : lodAlpha2);
    }

    public static boolean shouldDrawBlockStatus(int mode, boolean lod2, boolean highDensity){
        return lod2;
    }

    /**
     * Whether multi-drawer non-turret blocks may collapse into a single fullIcon draw.
     * Callers MUST still preserve BaseTurret (barrels/rotation) even when this returns true.
     * Triggered strictly by zoom (!lod2) so glows fade smoothly first and panning never snaps blocks.
     */
    public static boolean shouldSimplifyMultiDraw(int mode, boolean lod2, boolean highDensity){
        if(clampMode(mode) != MODE_AGGRESSIVE) return false;
        return !lod2;
    }

    public static boolean shouldDrawBlockCracks(int mode, boolean lod2, boolean highDensity){
        if(clampMode(mode) != MODE_AGGRESSIVE) return true;
        return lod2;
    }

    /**
     * Whether a completely stationary/idle multi-part turret may collapse its body/outline/parts
     * into a single rotated {@code preview} sprite at mid/far zoom. Firing, recoiling, heating,
     * or charging turrets always retain full animated parts.
     */
    public static boolean shouldSimplifyIdleTurret(int mode, float zoomScale, boolean highDensity){
        int m = clampMode(mode);
        if(m == MODE_OFF) return false;
        if(m == MODE_STANDARD) return zoomScale < STANDARD_TURRET_FULL_PARTS_MIN_SCALE;
        return highDensity || zoomScale < AGGRESSIVE_TURRET_FULL_PARTS_MIN_SCALE;
    }

    /** Whether an idle simplified turret should still draw its drop shadow sprite. */
    public static boolean shouldDrawIdleTurretShadow(int mode, float zoomScale, boolean highDensity){
        int m = clampMode(mode);
        if(m == MODE_OFF) return true;
        if(m == MODE_STANDARD) return zoomScale >= STANDARD_IDLE_TURRET_SHADOW_MIN_SCALE;
        return !highDensity && zoomScale >= AGGRESSIVE_IDLE_TURRET_SHADOW_MIN_SCALE;
    }

    /**
     * Whether multi-tile tiled fluid basins (e.g. 4x4 LandingPad = 16 sprites) should merge into
     * a single scaled fluid sprite at mid/far zoom while preserving block z-order.
     */
    public static boolean shouldUseSimpleTiledLiquid(int mode, float zoomScale, boolean highDensity){
        int m = clampMode(mode);
        if(m == MODE_OFF) return false;
        if(m == MODE_STANDARD) return zoomScale < STANDARD_TILED_LIQUID_MIN_SCALE;
        return highDensity || zoomScale < AGGRESSIVE_TILED_LIQUID_MIN_SCALE;
    }

    /** AABB intersection test between a circle (x, y, radius) and viewport [minX, maxX] x [minY, maxY]. */
    public static boolean isCircleInViewport(float x, float y, float radius, float minX, float minY, float maxX, float maxY){
        float r = radius < 0f ? 0f : radius;
        return x + r >= minX && x - r <= maxX && y + r >= minY && y - r <= maxY;
    }

    /** AABB intersection test between a line segment (with padding) and viewport. */
    public static boolean isSegmentInViewport(float x1, float y1, float x2, float y2, float pad, float minX, float minY, float maxX, float maxY){
        float p = pad < 0f ? 0f : pad;
        float segMinX = (x1 < x2 ? x1 : x2) - p;
        float segMaxX = (x1 > x2 ? x1 : x2) + p;
        float segMinY = (y1 < y2 ? y1 : y2) - p;
        float segMaxY = (y1 > y2 ? y1 : y2) + p;
        return segMaxX >= minX && segMinX <= maxX && segMaxY >= minY && segMinY <= maxY;
    }

    /**
     * Computes a smooth, camera-pan-invariant opacity multiplier in [0, 1] for a circle light.
     * <ul>
     *   <li>Dynamic unit/bullet/explosion lights and large important lights ({@code radius >= 90}) always keep 1.0.</li>
     *   <li>Small static block/environment lights fade progressively by screen-space radius ({@code radius * zoomScale})
     *       as zoom pulls out, reaching 0.0 smoothly before being skipped—eliminating both QuadTree-order shadow/light
     *       flickering on pan and abrupt glow pop-off on zoom.</li>
     * </ul>
     */
    public static float getCircleLightOpacityScale(
        int mode,
        float radius,
        float opacity,
        int acceptedCount,
        float zoomScale,
        boolean isStaticBlockPass
    ){
        int m = clampMode(mode);
        if(m == MODE_OFF) return 1f;
        if(radius <= 0.001f || opacity <= 0.001f) return 0f;

        boolean important = radius >= IMPORTANT_LIGHT_MIN_RADIUS && opacity >= IMPORTANT_LIGHT_MIN_OPACITY;
        int limit;
        if(m == MODE_STANDARD){
            limit = isStaticBlockPass
                ? (important ? STANDARD_MAX_CIRCLE_LIGHTS : STANDARD_MAX_BLOCK_CIRCLE_LIGHTS)
                : (important ? STANDARD_IMPORTANT_CIRCLE_LIGHTS_CAP : STANDARD_MAX_CIRCLE_LIGHTS);
        }else{
            limit = isStaticBlockPass
                ? (important ? AGGRESSIVE_MAX_CIRCLE_LIGHTS : AGGRESSIVE_MAX_BLOCK_CIRCLE_LIGHTS)
                : (important ? AGGRESSIVE_IMPORTANT_CIRCLE_LIGHTS_CAP : AGGRESSIVE_MAX_CIRCLE_LIGHTS);
        }
        if(acceptedCount >= limit){
            return 0f;
        }

        // Dynamic entities (units/bullets/explosions) and large landmarks (cores/reactors/illuminators) never fade.
        if(!isStaticBlockPass || radius >= IMPORTANT_LIGHT_MIN_RADIUS){
            return 1f;
        }

        float screenRadius = radius * (zoomScale > 0f ? zoomScale : 0f);
        if(m == MODE_STANDARD){
            return smoothStep(screenRadius, STANDARD_LIGHT_FADE_END_PX, STANDARD_LIGHT_FADE_START_PX);
        }
        return smoothStep(screenRadius, AGGRESSIVE_LIGHT_FADE_END_PX, AGGRESSIVE_LIGHT_FADE_START_PX);
    }

    public static boolean shouldAcceptCircleLight(int mode, float radius, float opacity, int acceptedCount, boolean lod2, boolean highDensity){
        return shouldAcceptCircleLight(mode, radius, opacity, acceptedCount, lod2, highDensity, false);
    }

    /**
     * Backward-compatible boolean predicate backed by {@link #getCircleLightOpacityScale}.
     */
    public static boolean shouldAcceptCircleLight(int mode, float radius, float opacity, int acceptedCount, boolean lod2, boolean highDensity, boolean isStaticBlockPass){
        int m = clampMode(mode);
        if(m == MODE_OFF) return true;
        float fallbackScale = lod2
            ? (m == MODE_AGGRESSIVE ? AGGRESSIVE_LOD_THRESHOLD_2 + 0.5f : VANILLA_LOD_THRESHOLD_2 + 0.5f)
            : (m == MODE_AGGRESSIVE ? AGGRESSIVE_LOD_THRESHOLD_2 * 0.45f : VANILLA_LOD_THRESHOLD_2 * 0.45f);
        return getCircleLightOpacityScale(m, radius, opacity, acceptedCount, fallbackScale, isStaticBlockPass) >= (1f / 255f);
    }

    /**
     * Zero-GC fixed-size spatial-temporal hash table for deduplicating dense, short-lived micro-sparks.
     */
    public static final class EffectDedupTable{
        private static final int CAPACITY = 512;
        private static final int MASK = CAPACITY - 1;

        private final long[] keys = new long[CAPACITY];
        private final float[] timestamps = new float[CAPACITY];

        public void reset(){
            for(int i = 0; i < CAPACITY; i++){
                keys[i] = 0L;
                timestamps[i] = 0f;
            }
        }

        public boolean shouldAllowEffect(
            int mode,
            int effectId,
            float x,
            float y,
            float lifetime,
            float clip,
            boolean attachedToParent,
            boolean criticalLayer,
            int activeEffectCount,
            float nowTicks,
            boolean lod2,
            boolean highDensity
        ){
            int m = clampMode(mode);
            if(m == MODE_OFF) return true;

            // Never suppress parent-attached effects, shield/build-beam effects, or large/long explosions.
            if(attachedToParent || criticalLayer) return true;
            if(lifetime > DEDUP_MAX_EFFECT_LIFETIME || clip > DEDUP_MAX_EFFECT_CLIP) return true;

            if(m == MODE_AGGRESSIVE){
                if((!lod2 || highDensity) && lifetime <= AGGRESSIVE_TINY_SPARK_MAX_LIFETIME && clip <= AGGRESSIVE_TINY_SPARK_MAX_CLIP){
                    return false;
                }
                if(activeEffectCount >= AGGRESSIVE_EFFECT_SOFT_CAP){
                    return false;
                }
                return acceptInSpatialWindow(effectId, x, y, nowTicks, AGGRESSIVE_EFFECT_CELL_SIZE, AGGRESSIVE_EFFECT_WINDOW_TICKS);
            }

            // MODE_STANDARD
            if(activeEffectCount >= STANDARD_EFFECT_SOFT_CAP){
                return false;
            }
            return acceptInSpatialWindow(effectId, x, y, nowTicks, STANDARD_EFFECT_CELL_SIZE, STANDARD_EFFECT_WINDOW_TICKS);
        }

        private boolean acceptInSpatialWindow(int effectId, float x, float y, float nowTicks, float cellSize, float windowTicks){
            int cx = fastFloor(x / cellSize);
            int cy = fastFloor(y / cellSize);

            long key = (((long)(effectId & 0xFFFF)) << 44)
                | (((long)(cx & 0x3FFFFF)) << 22)
                | ((long)(cy & 0x3FFFFF));
            if(key == 0L) key = 1L;

            int slot = mixSlot(key);
            long existingKey = keys[slot];
            float existingTime = timestamps[slot];

            if(existingKey == key && nowTicks >= existingTime && (nowTicks - existingTime) < windowTicks){
                return false;
            }

            keys[slot] = key;
            timestamps[slot] = nowTicks;
            return true;
        }

        private static int fastFloor(float v){
            int i = (int)v;
            return v < i ? i - 1 : i;
        }

        private static int mixSlot(long k){
            long h = k;
            h ^= (h >>> 33);
            h *= 0xff51afd7ed558ccdL;
            h ^= (h >>> 33);
            h *= 0xc4ceb9fe1a85ec53L;
            h ^= (h >>> 33);
            return ((int)h) & MASK;
        }
    }
}
