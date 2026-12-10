package mindustry.core.parallel;

import mindustry.graphics.ParallelDrawCullCore;
import mindustry.graphics.ParallelLightBatchCore;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

public class ParallelDrawAndLightTests{

    @Test
    public void drawCullCoreMatchesViewportBoundsAndProtectsFullscreenEntities(){
        // Viewport [100, 200] x [300, 400]
        float minX = 100f, minY = 200f, maxX = 300f, maxY = 400f;

        // Touching edge without penetration -> false (matches Arc Rect.overlaps)
        assertFalse(ParallelDrawCullCore.isEntityVisible(90f, 300f, 20f, false, minX, minY, maxX, maxY));
        assertFalse(ParallelDrawCullCore.isEntityVisible(310f, 300f, 20f, false, minX, minY, maxX, maxY));
        assertFalse(ParallelDrawCullCore.isEntityVisible(200f, 190f, 20f, false, minX, minY, maxX, maxY));
        assertFalse(ParallelDrawCullCore.isEntityVisible(200f, 410f, 20f, false, minX, minY, maxX, maxY));

        // 0.01f penetration -> true
        assertTrue(ParallelDrawCullCore.isEntityVisible(90.01f, 300f, 20f, false, minX, minY, maxX, maxY));
        assertTrue(ParallelDrawCullCore.isEntityVisible(309.99f, 300f, 20f, false, minX, minY, maxX, maxY));
        assertTrue(ParallelDrawCullCore.isEntityVisible(200f, 190.01f, 20f, false, minX, minY, maxX, maxY));
        assertTrue(ParallelDrawCullCore.isEntityVisible(200f, 409.99f, 20f, false, minX, minY, maxX, maxY));

        // Unbounded / fullscreen / special entities far outside viewport -> ALWAYS visible
        assertTrue(ParallelDrawCullCore.isEntityVisible(-9999f, -9999f, 10f, true, minX, minY, maxX, maxY));
        assertTrue(ParallelDrawCullCore.isEntityVisible(-9999f, -9999f, Float.MAX_VALUE, false, minX, minY, maxX, maxY));
        assertTrue(ParallelDrawCullCore.isEntityVisible(-9999f, -9999f, Float.POSITIVE_INFINITY, false, minX, minY, maxX, maxY));
        assertTrue(ParallelDrawCullCore.isEntityVisible(-9999f, -9999f, 0f, false, minX, minY, maxX, maxY));
        assertTrue(ParallelDrawCullCore.isEntityVisible(-9999f, -9999f, -5f, false, minX, minY, maxX, maxY));
        assertTrue(ParallelDrawCullCore.isEntityVisible(-9999f, -9999f, Float.NaN, false, minX, minY, maxX, maxY));

        // NaN coordinates -> culled unless alwaysVisible
        assertFalse(ParallelDrawCullCore.isEntityVisible(Float.NaN, 300f, 20f, false, minX, minY, maxX, maxY));
        assertFalse(ParallelDrawCullCore.isEntityVisible(200f, Float.NaN, 20f, false, minX, minY, maxX, maxY));
        assertTrue(ParallelDrawCullCore.isEntityVisible(Float.NaN, Float.NaN, 20f, true, minX, minY, maxX, maxY));

        // Thresholds & lane counts
        assertEquals(1, ParallelDrawCullCore.computeActiveLanes(0, 2));
        assertEquals(1, ParallelDrawCullCore.computeActiveLanes(255, 2));
        assertEquals(1, ParallelDrawCullCore.computeActiveLanes(1000, 0));
        assertEquals(2, ParallelDrawCullCore.computeActiveLanes(256, 1));
        assertEquals(3, ParallelDrawCullCore.computeActiveLanes(256, 2));
        assertEquals(4, ParallelDrawCullCore.computeActiveLanes(256, 3));
    }

    @Test
    public void parallelDrawCullOnExecutorMatchesSerialOrderExactly(){
        Random rng = new Random(202608L);
        final int count = 1000;
        final float[] xs = new float[count];
        final float[] ys = new float[count];
        final float[] clips = new float[count];
        final boolean[] weather = new boolean[count];

        for(int i = 0; i < count; i++){
            xs[i] = rng.nextFloat() * 2000f;
            ys[i] = rng.nextFloat() * 2000f;
            if(i % 199 == 0){
                weather[i] = true;
                clips[i] = Float.MAX_VALUE;
            }else if(i % 97 == 0){
                clips[i] = Float.MAX_VALUE;
            }else{
                clips[i] = 8f + rng.nextFloat() * 120f;
            }
        }

        float[][] viewports = new float[][]{
            {400f, 400f, 1100f, 950f},
            {0f, 0f, 320f, 240f},
            {1700f, 1600f, 2100f, 2050f}
        };

        ParallelExecutorEngine engine = new ParallelExecutorEngine(null);
        try{
            engine.configureExplicit(ParallelConfigPolicy.MODE_AGGRESSIVE, 2, 2);
            @SuppressWarnings("unchecked")
            final List<Integer>[] laneOut = new List[3];
            for(int l = 0; l < 3; l++){
                laneOut[l] = new ArrayList<Integer>();
            }

            for(int v = 0; v < viewports.length; v++){
                final float minX = viewports[v][0];
                final float minY = viewports[v][1];
                final float maxX = viewports[v][2];
                final float maxY = viewports[v][3];

                List<Integer> ref = new ArrayList<Integer>();
                for(int i = 0; i < count; i++){
                    if(ParallelDrawCullCore.isEntityVisible(xs[i], ys[i], clips[i], weather[i], minX, minY, maxX, maxY)){
                        ref.add(Integer.valueOf(i));
                    }
                }

                for(int l = 0; l < 3; l++){
                    laneOut[l].clear();
                }

                boolean ok = engine.dispatchAndAwait(
                    ParallelConfigPolicy.SUBSYSTEM_DRAW_CULL,
                    count,
                    ParallelDrawCullCore.MIN_ITEMS_PER_WORKER,
                    (workerIdx, start, end) -> {
                        List<Integer> out = laneOut[workerIdx];
                        for(int i = start; i < end; i++){
                            if(ParallelDrawCullCore.isEntityVisible(xs[i], ys[i], clips[i], weather[i], minX, minY, maxX, maxY)){
                                out.add(Integer.valueOf(i));
                            }
                        }
                    }
                );
                assertTrue(ok);

                List<Integer> merged = new ArrayList<Integer>(ref.size());
                for(int l = 0; l < 3; l++){
                    merged.addAll(laneOut[l]);
                }

                assertEquals(ref, merged, "Parallel draw cull order mismatch at viewport " + v);
                assertTrue(merged.size() < count, "Expected viewport culling to filter offscreen entities");
            }
        }finally{
            engine.shutdown();
        }
    }

    @Test
    public void lightBatchCoreCullsAndPacksExact24FloatSpriteBatchQuads(){
        float minX = 0f, minY = 0f, maxX = 200f, maxY = 200f;

        // Boundary & degenerate checks
        assertFalse(ParallelLightBatchCore.isCircleVisible(-10f, 100f, 10f, minX, minY, maxX, maxY));
        assertTrue(ParallelLightBatchCore.isCircleVisible(-9.99f, 100f, 10f, minX, minY, maxX, maxY));
        assertFalse(ParallelLightBatchCore.isCircleVisible(100f, 100f, 0f, minX, minY, maxX, maxY));
        assertFalse(ParallelLightBatchCore.isCircleVisible(100f, 100f, -5f, minX, minY, maxX, maxY));
        assertFalse(ParallelLightBatchCore.isCircleVisible(Float.NaN, 100f, 20f, minX, minY, maxX, maxY));
        assertFalse(ParallelLightBatchCore.isCircleVisible(100f, 100f, Float.NaN, minX, minY, maxX, maxY));

        // Lane thresholds
        assertEquals(1, ParallelLightBatchCore.computeActiveLanes(63, 2));
        assertEquals(1, ParallelLightBatchCore.computeActiveLanes(200, 0));
        assertEquals(2, ParallelLightBatchCore.computeActiveLanes(64, 1));
        assertEquals(2, ParallelLightBatchCore.computeActiveLanes(64, 2)); // 64 / 32 = 2 slices
        assertEquals(3, ParallelLightBatchCore.computeActiveLanes(96, 2)); // 96 / 32 = 3 slices

        // Exact 24-float quad layout check
        float[] buf = ParallelLightBatchCore.ensureFloatCapacity(null, ParallelLightBatchCore.FLOATS_PER_QUAD);
        assertTrue(buf.length >= ParallelLightBatchCore.FLOATS_PER_QUAD);
        float[] same = ParallelLightBatchCore.ensureFloatCapacity(buf, ParallelLightBatchCore.FLOATS_PER_QUAD);
        assertSame(buf, same);

        float color = 1.25f;
        int next = ParallelLightBatchCore.writeCircleQuad(buf, 0, 50f, 80f, 20f, color, 0.1f, 0.2f, 0.9f, 0.8f);
        assertEquals(24, next);

        // Vertex 0: BL (x-r, y-r, color, u, v2, 0)
        assertEquals(30f, buf[0], 1e-6f);
        assertEquals(60f, buf[1], 1e-6f);
        assertEquals(color, buf[2], 1e-6f);
        assertEquals(0.1f, buf[3], 1e-6f);
        assertEquals(0.8f, buf[4], 1e-6f);
        assertEquals(0f, buf[5], 1e-6f);

        // Vertex 1: TL (x-r, y+r, color, u, v, 0)
        assertEquals(30f, buf[6], 1e-6f);
        assertEquals(100f, buf[7], 1e-6f);
        assertEquals(color, buf[8], 1e-6f);
        assertEquals(0.1f, buf[9], 1e-6f);
        assertEquals(0.2f, buf[10], 1e-6f);
        assertEquals(0f, buf[11], 1e-6f);

        // Vertex 2: TR (x+r, y+r, color, u2, v, 0)
        assertEquals(70f, buf[12], 1e-6f);
        assertEquals(100f, buf[13], 1e-6f);
        assertEquals(color, buf[14], 1e-6f);
        assertEquals(0.9f, buf[15], 1e-6f);
        assertEquals(0.2f, buf[16], 1e-6f);
        assertEquals(0f, buf[17], 1e-6f);

        // Vertex 3: BR (x+r, y-r, color, u2, v2, 0)
        assertEquals(70f, buf[18], 1e-6f);
        assertEquals(60f, buf[19], 1e-6f);
        assertEquals(color, buf[20], 1e-6f);
        assertEquals(0.9f, buf[21], 1e-6f);
        assertEquals(0.8f, buf[22], 1e-6f);
        assertEquals(0f, buf[23], 1e-6f);
    }

    @Test
    public void parallelLightVertexAssemblyMatchesSerialBitForBit(){
        Random rng = new Random(2026082L);
        final int count = 500;
        final float[] xs = new float[count];
        final float[] ys = new float[count];
        final float[] rs = new float[count];
        final float[] cs = new float[count];
        for(int i = 0; i < count; i++){
            xs[i] = rng.nextFloat() * 1000f;
            ys[i] = rng.nextFloat() * 1000f;
            rs[i] = (i % 25 == 0) ? 0f : (12f + rng.nextFloat() * 80f);
            cs[i] = (i + 1) * 0.01f;
        }

        final float minX = 200f, minY = 200f, maxX = 750f, maxY = 750f;
        final float u = 0.05f, v = 0.1f, u2 = 0.95f, v2 = 0.9f;

        // Serial reference
        float[] refBuf = new float[count * ParallelLightBatchCore.FLOATS_PER_QUAD];
        int refLen = 0;
        for(int i = 0; i < count; i++){
            if(ParallelLightBatchCore.isCircleVisible(xs[i], ys[i], rs[i], minX, minY, maxX, maxY)){
                refLen = ParallelLightBatchCore.writeCircleQuad(refBuf, refLen, xs[i], ys[i], rs[i], cs[i], u, v, u2, v2);
            }
        }
        assertTrue(refLen > 0);
        assertEquals(0, refLen % ParallelLightBatchCore.FLOATS_PER_QUAD);

        ParallelExecutorEngine engine = new ParallelExecutorEngine(null);
        try{
            engine.configureExplicit(ParallelConfigPolicy.MODE_AGGRESSIVE, 2, 2);
            final float[][] laneBufs = new float[3][];
            final int[] laneLens = new int[3];
            for(int l = 0; l < 3; l++){
                laneBufs[l] = ParallelLightBatchCore.ensureFloatCapacity(null, 64 * ParallelLightBatchCore.FLOATS_PER_QUAD);
            }

            boolean ok = engine.dispatchAndAwait(
                ParallelConfigPolicy.SUBSYSTEM_DRAW_CULL,
                count,
                ParallelLightBatchCore.MIN_CIRCLES_PER_WORKER,
                (workerIdx, start, end) -> {
                    float[] out = laneBufs[workerIdx];
                    int off = 0;
                    for(int i = start; i < end; i++){
                        if(!ParallelLightBatchCore.isCircleVisible(xs[i], ys[i], rs[i], minX, minY, maxX, maxY)){
                            continue;
                        }
                        if(out.length < off + ParallelLightBatchCore.FLOATS_PER_QUAD){
                            out = ParallelLightBatchCore.ensureFloatCapacity(out, off, off + ParallelLightBatchCore.FLOATS_PER_QUAD);
                            laneBufs[workerIdx] = out;
                        }
                        off = ParallelLightBatchCore.writeCircleQuad(out, off, xs[i], ys[i], rs[i], cs[i], u, v, u2, v2);
                    }
                    laneLens[workerIdx] = off;
                }
            );
            assertTrue(ok);

            int totalParLen = laneLens[0] + laneLens[1] + laneLens[2];
            assertEquals(refLen, totalParLen);

            int cursor = 0;
            for(int l = 0; l < 3; l++){
                int totalFloats = laneLens[l];
                int offset = 0;
                while(offset < totalFloats){
                    int chunk = Math.min(ParallelLightBatchCore.MAX_FLOATS_PER_SUBMIT, totalFloats - offset);
                    assertEquals(0, chunk % ParallelLightBatchCore.FLOATS_PER_QUAD);
                    for(int k = 0; k < chunk; k++){
                        assertEquals(refBuf[cursor], laneBufs[l][offset + k], 0f, "Vertex mismatch at float " + cursor);
                        cursor++;
                    }
                    offset += chunk;
                }
            }
            assertEquals(refLen, cursor);
        }finally{
            engine.shutdown();
        }
    }

    @Test
    public void workerFailureOnDrawCullSubsystemTriggersFallbackAndAutoFuses(){
        ParallelExecutorEngine engine = new ParallelExecutorEngine(null);
        try{
            engine.configureExplicit(ParallelConfigPolicy.MODE_AGGRESSIVE, 2, 2);
            final AtomicInteger fallbacks = new AtomicInteger(0);

            for(int attempt = 0; attempt < ParallelConfigPolicy.AUTO_FUSE_FAILURE_THRESHOLD; attempt++){
                boolean ok = engine.dispatchAndAwait(
                    ParallelConfigPolicy.SUBSYSTEM_DRAW_CULL,
                    512,
                    ParallelDrawCullCore.MIN_ITEMS_PER_WORKER,
                    (workerIdx, start, end) -> {
                        if(workerIdx == 1){
                            throw new RuntimeException("Simulated draw cull fault");
                        }
                    },
                    () -> fallbacks.incrementAndGet()
                );
                assertFalse(ok);
            }

            assertEquals(ParallelConfigPolicy.AUTO_FUSE_FAILURE_THRESHOLD, fallbacks.get());
            assertTrue(engine.isSubsystemTripped(ParallelConfigPolicy.SUBSYSTEM_DRAW_CULL));
            assertFalse(engine.isSubsystemRunnable(ParallelConfigPolicy.SUBSYSTEM_DRAW_CULL));
        }finally{
            engine.shutdown();
        }
    }
}
