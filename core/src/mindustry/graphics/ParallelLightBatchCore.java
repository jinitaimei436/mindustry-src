package mindustry.graphics;

import mindustry.core.parallel.ParallelConfigPolicy;

/**
 * Pure-Java viewport culling and packed SpriteBatch quad vertex builder for Phase 8
 * ({@link LightRenderer} circle-light parallel preprocessing).
 *
 * <p>Builds standard 6-float-per-vertex Arc {@code SpriteBatch} quads
 * ({@code x, y, color, u, v, mixColor=0f}, 24 floats per quad) into disjoint per-lane
 * primitive buffers so the GL main thread submits lights via bulk {@code Draw.vert} calls.
 *
 * <p>Zero Arc/Mindustry engine dependencies and strictly Android minSdk 21 compatible.
 */
public final class ParallelLightBatchCore{

    /** Arc SpriteBatch quad layout: 4 vertices * 6 floats (x, y, color, u, v, mixColor). */
    public static final int FLOATS_PER_QUAD = 24;
    /** Minimum circle lights required to activate parallel vertex preprocessing. */
    public static final int MIN_CIRCLES_FOR_PARALLEL = 64;
    /** Minimum circle lights per worker slice. */
    public static final int MIN_CIRCLES_PER_WORKER = 32;
    /**
     * Maximum quads submitted per {@code Draw.vert} call (256 * 24 = 6144 floats),
     * safely below typical SpriteBatch internal vertex buffer capacity.
     */
    public static final int MAX_QUADS_PER_SUBMIT = 256;
    public static final int MAX_FLOATS_PER_SUBMIT = MAX_QUADS_PER_SUBMIT * FLOATS_PER_QUAD;

    private ParallelLightBatchCore(){
    }

    /**
     * Computes active concurrent lanes for circle-light preprocessing.
     */
    public static int computeActiveLanes(int circleCount, int barrierWorkers){
        if(barrierWorkers <= 0 || circleCount < MIN_CIRCLES_FOR_PARALLEL){
            return 1;
        }
        return ParallelConfigPolicy.computeEffectiveSlices(
            circleCount,
            MIN_CIRCLES_PER_WORKER,
            1 + barrierWorkers
        );
    }

    /**
     * Pure-float viewport culling check for a circle light of radius {@code radius} centered at {@code (x, y)}.
     * Non-positive/infinite radius or NaN/infinite coordinates evaluate to {@code false}.
     */
    public static boolean isCircleVisible(
        float x,
        float y,
        float radius,
        float viewMinX,
        float viewMinY,
        float viewMaxX,
        float viewMaxY
    ){
        if(!(radius > 0f) || Float.isInfinite(radius)
            || Float.isNaN(x) || Float.isNaN(y)
            || Float.isInfinite(x) || Float.isInfinite(y)){
            return false;
        }
        return (x + radius) > viewMinX
            && (x - radius) < viewMaxX
            && (y + radius) > viewMinY
            && (y - radius) < viewMaxY;
    }

    /**
     * Ensures a reusable lane vertex buffer can hold at least {@code requiredFloats}
     * without preserving prior contents (used for pre-sizing before writing).
     */
    public static float[] ensureFloatCapacity(float[] current, int requiredFloats){
        return ensureFloatCapacity(current, 0, requiredFloats);
    }

    /**
     * Ensures a reusable lane vertex buffer can hold at least {@code requiredFloats},
     * copying {@code [0, usedFloats)} into the newly allocated array when growing mid-loop.
     */
    public static float[] ensureFloatCapacity(float[] current, int usedFloats, int requiredFloats){
        if(requiredFloats <= 0){
            return current != null ? current : new float[64 * FLOATS_PER_QUAD];
        }
        if(current != null && current.length >= requiredFloats){
            return current;
        }
        int cap = (current == null || current.length == 0) ? (64 * FLOATS_PER_QUAD) : current.length;
        while(cap < requiredFloats){
            int next = cap << 1;
            if(next <= cap){
                cap = requiredFloats;
                break;
            }
            cap = next;
        }
        float[] nextBuf = new float[cap];
        if(current != null && usedFloats > 0){
            int toCopy = Math.min(usedFloats, Math.min(current.length, nextBuf.length));
            System.arraycopy(current, 0, nextBuf, 0, toCopy);
        }
        return nextBuf;
    }

    /**
     * Packs a single circle light quad into {@code outVerts} at {@code offset} matching
     * Arc {@code SpriteBatch.draw(TextureRegion, x, y, width, height)} and {@code LightRenderer.line()}.
     *
     * @return next write offset ({@code offset + 24})
     */
    public static int writeCircleQuad(
        float[] outVerts,
        int offset,
        float x,
        float y,
        float radius,
        float packedColor,
        float u,
        float v,
        float u2,
        float v2
    ){
        float x1 = x - radius;
        float y1 = y - radius;
        float x2 = x + radius;
        float y2 = y + radius;

        // Vertex 0: bottom-left (u, v2)
        outVerts[offset] = x1;
        outVerts[offset + 1] = y1;
        outVerts[offset + 2] = packedColor;
        outVerts[offset + 3] = u;
        outVerts[offset + 4] = v2;
        outVerts[offset + 5] = 0f;

        // Vertex 1: top-left (u, v)
        outVerts[offset + 6] = x1;
        outVerts[offset + 7] = y2;
        outVerts[offset + 8] = packedColor;
        outVerts[offset + 9] = u;
        outVerts[offset + 10] = v;
        outVerts[offset + 11] = 0f;

        // Vertex 2: top-right (u2, v)
        outVerts[offset + 12] = x2;
        outVerts[offset + 13] = y2;
        outVerts[offset + 14] = packedColor;
        outVerts[offset + 15] = u2;
        outVerts[offset + 16] = v;
        outVerts[offset + 17] = 0f;

        // Vertex 3: bottom-right (u2, v2)
        outVerts[offset + 18] = x2;
        outVerts[offset + 19] = y1;
        outVerts[offset + 20] = packedColor;
        outVerts[offset + 21] = u2;
        outVerts[offset + 22] = v2;
        outVerts[offset + 23] = 0f;

        return offset + FLOATS_PER_QUAD;
    }
}
