package mindustry.graphics;

import arc.Core;
import arc.math.geom.Rect;
import arc.struct.Seq;
import mindustry.core.parallel.ParallelConfigPolicy;
import mindustry.core.parallel.ParallelExecutorEngine;
import mindustry.core.parallel.ParallelFrameScheduler;
import mindustry.entities.EntityGroup;
import mindustry.gen.Drawc;
import mindustry.gen.WeatherStatec;

/**
 * Runtime coordinator for Phase 8 parallel {@code Groups.draw} frustum culling.
 *
 * <p>Architecture:
 * <ul>
 *   <li>Reads {@code Groups.draw.rawSeq()} via {@code .get(i)} across disjoint worker slices
 *       using pure-float bounds checks (zero {@code Tmp.*}, zero GL calls, zero steady-state GC).</li>
 *   <li>Writes visible {@link Drawc} references into per-lane typed {@code Seq<Drawc>} buffers.</li>
 *   <li>After the barrier completes, the GL main thread draws lanes {@code 0..N-1} in strict
 *       original group order, guarding {@code d.isAdded()} in case a {@code draw()} removes a
 *       later entity and handling any entities appended dynamically during drawing.</li>
 *   <li>Automatically falls back to vanilla {@code group.draw(Drawc::draw)} on small entity
 *       counts, disabled mode, or worker exception (with 3-strike auto-fuse).</li>
 * </ul>
 */
public final class ParallelDrawCuller{

    private final Rect cullViewport = new Rect();
    @SuppressWarnings("unchecked")
    private Seq<Drawc>[] laneBuffers = new Seq[0];

    private Seq<Drawc> activeRawSeq;
    private EntityGroup<Drawc> activeGroup;
    private float viewMinX, viewMinY, viewMaxX, viewMaxY;
    private boolean usedFallback;

    private final ParallelExecutorEngine.IntSliceTask cullSliceTask = new ParallelExecutorEngine.IntSliceTask(){
        @Override
        public void run(int workerIndex, int startInclusive, int endExclusive){
            Seq<Drawc> raw = activeRawSeq;
            if(raw == null) return;
            Seq<Drawc> out = laneBuffers[workerIndex];
            if(out == null) return;
            float minX = viewMinX;
            float minY = viewMinY;
            float maxX = viewMaxX;
            float maxY = viewMaxY;

            for(int i = startInclusive; i < endExclusive; i++){
                Drawc d = raw.get(i);
                if(d == null) continue;
                boolean alwaysVisible = (d instanceof WeatherStatec);
                if(ParallelDrawCullCore.isEntityVisible(
                    d.x(),
                    d.y(),
                    d.clipSize(),
                    alwaysVisible,
                    minX,
                    minY,
                    maxX,
                    maxY
                )){
                    out.add(d);
                }
            }
        }
    };

    private final Runnable fallbackTask = new Runnable(){
        @Override
        public void run(){
            usedFallback = true;
            EntityGroup<Drawc> group = activeGroup;
            clearLaneBuffersOnly();
            if(group != null){
                group.draw(Drawc::draw);
            }
        }
    };

    public ParallelDrawCuller(){
        ParallelFrameScheduler.registerDrainHook(new Runnable(){
            @Override
            public void run(){
                resetOnDrain();
            }
        });
    }

    /**
     * Frustum-culls {@code group} in parallel when beneficial and draws all visible entities
     * on the calling GL main thread in deterministic order.
     */
    public void drawVisible(EntityGroup<Drawc> group){
        if(group == null || group.isEmpty()) return;

        Seq<Drawc> raw = group.rawSeq();
        int initialSize = raw.size;

        if(Core.camera == null
            || !ParallelFrameScheduler.isSubsystemActive(ParallelConfigPolicy.SUBSYSTEM_DRAW_CULL)){
            group.draw(Drawc::draw);
            return;
        }

        int barrierWorkers = ParallelFrameScheduler.getBarrierWorkerCount();
        int activeLanes = ParallelDrawCullCore.computeActiveLanes(initialSize, barrierWorkers);
        if(activeLanes <= 1){
            group.draw(Drawc::draw);
            return;
        }

        Core.camera.bounds(cullViewport);
        float minX = cullViewport.x;
        float minY = cullViewport.y;
        float maxX = cullViewport.x + cullViewport.width;
        float maxY = cullViewport.y + cullViewport.height;
        if(Float.isNaN(minX) || Float.isNaN(minY) || Float.isNaN(maxX) || Float.isNaN(maxY)
            || minX > maxX || minY > maxY){
            group.draw(Drawc::draw);
            return;
        }

        int requiredLanes = Math.max(activeLanes, 1 + barrierWorkers);
        ensureLaneBuffers(requiredLanes);
        clearLaneBuffersOnly();

        activeRawSeq = raw;
        activeGroup = group;
        viewMinX = minX;
        viewMinY = minY;
        viewMaxX = maxX;
        viewMaxY = maxY;
        usedFallback = false;

        boolean dispatched;
        try{
            dispatched = ParallelFrameScheduler.dispatchAndAwait(
                ParallelConfigPolicy.SUBSYSTEM_DRAW_CULL,
                initialSize,
                ParallelDrawCullCore.MIN_ITEMS_PER_WORKER,
                cullSliceTask,
                fallbackTask
            );

            if(dispatched && !usedFallback){
                // Track minimum observed raw.size during main-thread drawing so any entity
                // appended after an earlier swap-remove (filling index < initialSize) is still visited
                // without ever double-drawing a pre-existing entity.
                int minObservedSize = initialSize;
                for(int lane = 0; lane < laneBuffers.length; lane++){
                    Seq<Drawc> buf = laneBuffers[lane];
                    for(int j = 0, n = buf.size; j < n; j++){
                        Drawc d = buf.get(j);
                        if(d != null && d.isAdded()){
                            d.draw();
                            if(raw.size < minObservedSize){
                                minObservedSize = raw.size;
                            }
                        }
                    }
                }

                // Process newly appended tail items (guarding swap-remove and capping iterations
                // so a buggy mod spawning/removing inside draw() cannot infinite-loop).
                int tailSteps = 0;
                int maxTailSteps = Math.max(256, initialSize);
                for(int i = minObservedSize; i < raw.size && tailSteps < maxTailSteps; i++){
                    tailSteps++;
                    Drawc d = raw.get(i);
                    if(d != null && d.isAdded() && ParallelDrawCullCore.isEntityVisible(
                        d.x(),
                        d.y(),
                        d.clipSize(),
                        d instanceof WeatherStatec,
                        minX,
                        minY,
                        maxX,
                        maxY
                    )){
                        d.draw();
                    }
                    if(i < raw.size && raw.get(i) != d){
                        i--;
                    }
                }
            }
        }finally{
            clearAllState();
        }
    }

    @SuppressWarnings("unchecked")
    private void ensureLaneBuffers(int requiredLanes){
        if(laneBuffers.length >= requiredLanes) return;
        Seq<Drawc>[] next = new Seq[requiredLanes];
        for(int i = 0; i < laneBuffers.length; i++){
            next[i] = laneBuffers[i];
        }
        for(int i = laneBuffers.length; i < requiredLanes; i++){
            next[i] = new Seq<>(false, 128, Drawc.class);
        }
        laneBuffers = next;
    }

    private void clearLaneBuffersOnly(){
        for(int i = 0; i < laneBuffers.length; i++){
            if(laneBuffers[i] != null){
                laneBuffers[i].clear();
            }
        }
    }

    private void clearAllState(){
        clearLaneBuffersOnly();
        activeRawSeq = null;
        activeGroup = null;
    }

    @SuppressWarnings("unchecked")
    private void resetOnDrain(){
        clearAllState();
        laneBuffers = new Seq[0];
    }
}
