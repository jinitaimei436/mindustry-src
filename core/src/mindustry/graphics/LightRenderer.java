package mindustry.graphics;

import arc.*;
import arc.graphics.*;
import arc.graphics.g2d.*;
import arc.graphics.gl.*;
import arc.math.*;
import arc.math.geom.*;
import arc.struct.*;
import arc.util.*;
import mindustry.*;
import mindustry.core.PerfDetailProfiler;
import mindustry.core.parallel.*;

import static mindustry.Vars.*;

/** Renders overlay lights. Client only. */
public class LightRenderer{
    private static final int scaling = 4;

    private float[] vertices = new float[24];
    private FrameBuffer buffer = new FrameBuffer();
    private Seq<Runnable> lights = new Seq<>();
    private Seq<CircleLight> circles = new Seq<>(CircleLight.class);
    private int circleIndex = 0;
    private TextureRegion circleRegion;

    // Phase 8: pre-allocated per-lane packed quad vertex buffers for parallel circle-light preprocessing.
    private final Rect parallelViewport = new Rect();
    private float[][] parallelVertBuffers = new float[0][];
    private int[] parallelVertCounts = new int[0];
    private float parallelMinX, parallelMinY, parallelMaxX, parallelMaxY;
    private float parallelU, parallelV, parallelU2, parallelV2;
    private boolean parallelCirclesUsedFallback;

    private final ParallelExecutorEngine.IntSliceTask parallelCircleSliceTask = new ParallelExecutorEngine.IntSliceTask(){
        @Override
        public void run(int workerIndex, int startInclusive, int endExclusive){
            float minX = parallelMinX;
            float minY = parallelMinY;
            float maxX = parallelMaxX;
            float maxY = parallelMaxY;
            float u = parallelU;
            float v = parallelV;
            float u2 = parallelU2;
            float v2 = parallelV2;

            float[] out = parallelVertBuffers[workerIndex];
            if(out == null){
                out = ParallelLightBatchCore.ensureFloatCapacity(null, 0, ParallelLightBatchCore.FLOATS_PER_QUAD);
                parallelVertBuffers[workerIndex] = out;
            }
            int count = 0;

            for(int i = startInclusive; i < endExclusive; i++){
                CircleLight cir = circles.get(i);
                if(cir == null) continue;
                if(!ParallelLightBatchCore.isCircleVisible(cir.x, cir.y, cir.radius, minX, minY, maxX, maxY)){
                    continue;
                }
                if(out.length < count + ParallelLightBatchCore.FLOATS_PER_QUAD){
                    out = ParallelLightBatchCore.ensureFloatCapacity(out, count, count + ParallelLightBatchCore.FLOATS_PER_QUAD);
                    parallelVertBuffers[workerIndex] = out;
                }
                count = ParallelLightBatchCore.writeCircleQuad(
                    out,
                    count,
                    cir.x,
                    cir.y,
                    cir.radius,
                    cir.color,
                    u,
                    v,
                    u2,
                    v2
                );
            }
            parallelVertCounts[workerIndex] = count;
        }
    };

    private final Runnable parallelCircleFallbackTask = new Runnable(){
        @Override
        public void run(){
            parallelCirclesUsedFallback = true;
            clearParallelVertCounts();
            drawCirclesSerial();
        }
    };

    public LightRenderer(){
        ParallelFrameScheduler.registerDrainHook(new Runnable(){
            @Override
            public void run(){
                resetParallelBuffers();
            }
        });
    }

    public void add(Runnable run){
        if(!enabled()) return;

        lights.add(run);
    }

    public void add(float x, float y, float radius, Color color, float opacity){
        if(!enabled() || radius <= 0f) return;
        if(!RenderOptimizer.shouldAcceptCircleLight(x, y, radius, opacity)) return;

        float res = Color.toFloatBits(color.r, color.g, color.b, opacity);

        if(circles.size <= circleIndex) circles.add(new CircleLight());

        //pool circles to prevent runaway GC usage from lambda capturing
        var light = circles.items[circleIndex];
        light.set(x, y, res, radius);

        circleIndex ++;
    }
    
    public void add(float x, float y, TextureRegion region, Color color, float opacity){
        add(x, y, region, 0f, color, opacity);
    }

    public void add(float x, float y, TextureRegion region, float rotation, Color color, float opacity){
        if(!enabled() || region == null) return;

        float xscl = Draw.xscl, yscl = Draw.yscl;
        float halfExtent = Math.max(Math.abs(region.width * region.scl() * xscl), Math.abs(region.height * region.scl() * yscl)) * 0.75f;
        if(!RenderOptimizer.isRegionLightInViewport(x, y, halfExtent)) return;

        float res = color.toFloatBits();
        add(() -> {
            Draw.color(res);
            Draw.alpha(opacity);
            Draw.scl(xscl, yscl);
            Draw.rect(region, x, y, rotation);
            Draw.scl();
        });
    }

    public void line(float x, float y, float x2, float y2, float stroke, Color tint, float alpha){
        if(!enabled()) return;
        if(!RenderOptimizer.isLineLightInViewport(x, y, x2, y2, stroke)) return;

        add(() -> {
            Draw.color(tint, alpha);

            float rot = Mathf.angleExact(x2 - x, y2 - y);
            TextureRegion ledge = Core.atlas.find("circle-end"), lmid = Core.atlas.find("circle-mid");

            float color = Draw.getColorPacked();
            float u = lmid.u;
            float v = lmid.v2;
            float u2 = lmid.u2;
            float v2 = lmid.v;

            Vec2 v1 = Tmp.v1.trnsExact(rot + 90f, stroke);
            float lx1 = x - v1.x, ly1 = y - v1.y,
            lx2 = x + v1.x, ly2 = y + v1.y,
            lx3 = x2 + v1.x, ly3 = y2 + v1.y,
            lx4 = x2 - v1.x, ly4 = y2 - v1.y;

            vertices[0] = lx1;
            vertices[1] = ly1;
            vertices[2] = color;
            vertices[3] = u;
            vertices[4] = v;
            vertices[5] = 0;

            vertices[6] = lx2;
            vertices[7] = ly2;
            vertices[8] = color;
            vertices[9] = u;
            vertices[10] = v2;
            vertices[11] = 0;

            vertices[12] = lx3;
            vertices[13] = ly3;
            vertices[14] = color;
            vertices[15] = u2;
            vertices[16] = v2;
            vertices[17] = 0;

            vertices[18] = lx4;
            vertices[19] = ly4;
            vertices[20] = color;
            vertices[21] = u2;
            vertices[22] = v;
            vertices[23] = 0;

            Draw.vert(ledge.texture, vertices, 0, vertices.length);

            Vec2 v3 = Tmp.v2.trnsExact(rot, stroke);

            u = ledge.u;
            v = ledge.v2;
            u2 = ledge.u2;
            v2 = ledge.v;

            vertices[0] = lx4;
            vertices[1] = ly4;
            vertices[2] = color;
            vertices[3] = u;
            vertices[4] = v;
            vertices[5] = 0;

            vertices[6] = lx3;
            vertices[7] = ly3;
            vertices[8] = color;
            vertices[9] = u;
            vertices[10] = v2;
            vertices[11] = 0;

            vertices[12] = lx3 + v3.x;
            vertices[13] = ly3 + v3.y;
            vertices[14] = color;
            vertices[15] = u2;
            vertices[16] = v2;
            vertices[17] = 0;

            vertices[18] = lx4 + v3.x;
            vertices[19] = ly4 + v3.y;
            vertices[20] = color;
            vertices[21] = u2;
            vertices[22] = v;
            vertices[23] = 0;

            Draw.vert(ledge.texture, vertices, 0, vertices.length);

            vertices[0] = lx2;
            vertices[1] = ly2;
            vertices[2] = color;
            vertices[3] = u;
            vertices[4] = v;
            vertices[5] = 0;

            vertices[6] = lx1;
            vertices[7] = ly1;
            vertices[8] = color;
            vertices[9] = u;
            vertices[10] = v2;
            vertices[11] = 0;

            vertices[12] = lx1 - v3.x;
            vertices[13] = ly1 - v3.y;
            vertices[14] = color;
            vertices[15] = u2;
            vertices[16] = v2;
            vertices[17] = 0;

            vertices[18] = lx2 - v3.x;
            vertices[19] = ly2 - v3.y;
            vertices[20] = color;
            vertices[21] = u2;
            vertices[22] = v;
            vertices[23] = 0;

            Draw.vert(ledge.texture, vertices, 0, vertices.length);
        });
    }

    public boolean enabled(){
        return state.rules.lighting && state.rules.ambientLight.a > 0.0001f && renderer.drawLight;
    }

    public void draw(){
        if(!Vars.enableLight){
            lights.clear();
            circleIndex = 0;
            return;
        }

        long lightPerfT0 = PerfDetailProfiler.isEnabled() ? Time.nanos() : 0L;

        if(circleRegion == null) circleRegion = Core.atlas.find("circle-shadow");

        buffer.resize(Core.graphics.getWidth()/scaling, Core.graphics.getHeight()/scaling);

        Draw.color();
        buffer.begin(Color.clear);
        Draw.sort(false);
        Gl.blendEquationSeparate(Gl.funcAdd, Gl.max);
        //apparently necessary
        Blending.normal.apply();

        for(Runnable run : lights){
            run.run();
        }
        Draw.color();
        Draw.mixcol();
        Draw.scl();
        drawCircles();
        Draw.reset();
        Draw.sort(true);
        buffer.end();
        Gl.blendEquationSeparate(Gl.funcAdd, Gl.funcAdd);

        Draw.color();
        Shaders.light.ambient.set(state.rules.ambientLight);
        buffer.blit(Shaders.light);

        lights.clear();
        circleIndex = 0;
        RenderOptimizer.beginLightPass();
        if(lightPerfT0 != 0L) PerfDetailProfiler.addNanos(PerfDetailProfiler.RENDER_LIGHTS, Time.timeSinceNanos(lightPerfT0));
    }

    private void drawCircles(){
        int count = Math.min(circleIndex, circles.size);
        if(count <= 0) return;

        if(circleRegion != null
            && circleRegion.texture != null
            && Core.camera != null
            && ParallelFrameScheduler.isSubsystemActive(ParallelConfigPolicy.SUBSYSTEM_DRAW_CULL)){
            int barrierWorkers = ParallelFrameScheduler.getBarrierWorkerCount();
            int activeLanes = ParallelLightBatchCore.computeActiveLanes(count, barrierWorkers);
            if(activeLanes > 1){
                Core.camera.bounds(parallelViewport);
                float pad = (float)scaling;
                float minX = parallelViewport.x - pad;
                float minY = parallelViewport.y - pad;
                float maxX = parallelViewport.x + parallelViewport.width + pad;
                float maxY = parallelViewport.y + parallelViewport.height + pad;
                if(!Float.isNaN(minX) && !Float.isNaN(minY) && !Float.isNaN(maxX) && !Float.isNaN(maxY)
                    && minX <= maxX && minY <= maxY){
                    int requiredLanes = Math.max(activeLanes, 1 + barrierWorkers);
                    int maxItemsPerLane = (count + activeLanes - 1) / activeLanes;
                    ensureParallelLaneCapacity(requiredLanes, maxItemsPerLane * ParallelLightBatchCore.FLOATS_PER_QUAD);
                    clearParallelVertCounts();

                    parallelMinX = minX;
                    parallelMinY = minY;
                    parallelMaxX = maxX;
                    parallelMaxY = maxY;
                    parallelU = circleRegion.u;
                    parallelV = circleRegion.v;
                    parallelU2 = circleRegion.u2;
                    parallelV2 = circleRegion.v2;
                    parallelCirclesUsedFallback = false;

                    try{
                        boolean dispatched = ParallelFrameScheduler.dispatchAndAwait(
                            ParallelConfigPolicy.SUBSYSTEM_DRAW_CULL,
                            count,
                            ParallelLightBatchCore.MIN_CIRCLES_PER_WORKER,
                            parallelCircleSliceTask,
                            parallelCircleFallbackTask
                        );

                        if(dispatched && !parallelCirclesUsedFallback){
                            Texture tex = circleRegion.texture;
                            for(int lane = 0; lane < parallelVertCounts.length; lane++){
                                int totalFloats = parallelVertCounts[lane];
                                if(totalFloats <= 0) continue;
                                float[] verts = parallelVertBuffers[lane];
                                if(verts == null) continue;
                                int offset = 0;
                                while(offset < totalFloats){
                                    int chunk = Math.min(ParallelLightBatchCore.MAX_FLOATS_PER_SUBMIT, totalFloats - offset);
                                    Draw.vert(tex, verts, offset, chunk);
                                    offset += chunk;
                                }
                            }
                        }
                    }finally{
                        clearParallelVertCounts();
                    }
                    return;
                }
            }
        }

        drawCirclesSerial();
    }

    private void drawCirclesSerial(){
        if(circleRegion == null) return;
        int count = Math.min(circleIndex, circles.size);
        for(int i = 0; i < count; i++){
            var cir = circles.items[i];
            if(cir == null) continue;
            Draw.color(cir.color);
            Draw.rect(circleRegion, cir.x, cir.y, cir.radius * 2, cir.radius * 2);
        }
    }

    private void ensureParallelLaneCapacity(int requiredLanes, int floatsPerLane){
        if(parallelVertBuffers.length < requiredLanes){
            float[][] nextBufs = new float[requiredLanes][];
            int[] nextCounts = new int[requiredLanes];
            for(int i = 0; i < parallelVertBuffers.length; i++){
                nextBufs[i] = parallelVertBuffers[i];
            }
            parallelVertBuffers = nextBufs;
            parallelVertCounts = nextCounts;
        }
        for(int i = 0; i < requiredLanes; i++){
            parallelVertBuffers[i] = ParallelLightBatchCore.ensureFloatCapacity(parallelVertBuffers[i], floatsPerLane);
        }
    }

    private void clearParallelVertCounts(){
        for(int i = 0; i < parallelVertCounts.length; i++){
            parallelVertCounts[i] = 0;
        }
    }

    private void resetParallelBuffers(){
        parallelVertBuffers = new float[0][];
        parallelVertCounts = new int[0];
    }

    static class CircleLight{
        float x, y, color, radius;

        public void set(float x, float y, float color, float radius){
            this.x = x;
            this.y = y;
            this.color = color;
            this.radius = radius;
        }
    }
}
