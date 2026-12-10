package mindustry.graphics;

import mindustry.core.parallel.ParallelConfigPolicy;

/**
 * Pure-Java visibility culling math and lane planner for Phase 8
 * ({@code Groups.draw} parallel frustum culling).
 *
 * <p>Zero Arc/Mindustry engine dependencies (compiles standalone under JVM)
 * and strictly Android minSdk 21 compatible.
 */
public final class ParallelDrawCullCore{

    /** Minimum drawable entity count required to activate parallel frustum culling. */
    public static final int MIN_ENTITIES_FOR_PARALLEL = 256;
    /** Minimum entities per worker slice so barrier overhead never outweighs culling savings. */
    public static final int MIN_ITEMS_PER_WORKER = 64;
    /**
     * Any {@code clipSize >= UNBOUNDED_CLIP_THRESHOLD} (including {@link Float#MAX_VALUE}
     * and {@link Float#POSITIVE_INFINITY}) is treated as unbounded/fullscreen and never culled.
     */
    public static final float UNBOUNDED_CLIP_THRESHOLD = 1e30f;

    private ParallelDrawCullCore(){
    }

    /**
     * Computes how many concurrent lanes (main thread + barrier workers) should be used
     * to frustum-cull {@code entityCount} drawables.
     *
     * @return {@code 1} for serial fast-path, or {@code 2..(1 + barrierWorkers)} for parallel culling
     */
    public static int computeActiveLanes(int entityCount, int barrierWorkers){
        if(barrierWorkers <= 0 || entityCount < MIN_ENTITIES_FOR_PARALLEL){
            return 1;
        }
        return ParallelConfigPolicy.computeEffectiveSlices(
            entityCount,
            MIN_ITEMS_PER_WORKER,
            1 + barrierWorkers
        );
    }

    /**
     * Pure-float visibility test matching Arc {@code viewport.overlaps(x - clip/2f, y - clip/2f, clip, clip)}
     * with conservative protection for unbounded/fullscreen entities ({@code WeatherState},
     * {@code Float.MAX_VALUE}, {@code Infinity}, or non-positive/NaN {@code clipSize}).
     */
    public static boolean isEntityVisible(
        float x,
        float y,
        float clipSize,
        boolean alwaysVisible,
        float viewMinX,
        float viewMinY,
        float viewMaxX,
        float viewMaxY
    ){
        if(alwaysVisible){
            return true;
        }
        if(Float.isNaN(x) || Float.isNaN(y)){
            return false;
        }
        if(clipSize <= 0f || Float.isNaN(clipSize) || clipSize >= UNBOUNDED_CLIP_THRESHOLD){
            return true;
        }
        float half = clipSize * 0.5f;
        return (x - half) < viewMaxX
            && (x + half) > viewMinX
            && (y - half) < viewMaxY
            && (y + half) > viewMinY;
    }
}
