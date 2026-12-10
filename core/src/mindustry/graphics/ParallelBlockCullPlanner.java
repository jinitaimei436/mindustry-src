package mindustry.graphics;

/**
 * Pure-Java lane planner and zero-allocation AABB overlap math for Phase 7
 * ({@link BlockRenderer} 4-quadtree parallel frustum culling).
 *
 * <p>Eliminates shared {@code QuadTree.tmp} and {@code Tmp.r*} races on worker threads by
 * providing exact pure-float AABB overlap checks matching Arc {@code Rect.overlaps(Rect)}
 * and deterministic work-gated lane assignment for 1, 2, or 3 concurrent lanes.
 *
 * <p>Zero Arc/Mindustry dependencies and strictly Android minSdk 21 compatible.
 */
public final class ParallelBlockCullPlanner{

    /** Main block visibility/chunk/consumer/power-link quadtree (always assigned to lane 0 / main thread). */
    public static final int TASK_BLOCK_TREE = 1 << 0;
    /** Block light quadtree (contains every indexed block; deduplicated by building pos). */
    public static final int TASK_BLOCK_LIGHT_TREE = 1 << 1;
    /** Floor + overlay environment light quadtrees (merged in strict floor -> overlay order). */
    public static final int TASK_FLOOR_OVERLAY_TREES = 1 << 2;

    public static final int MAX_LANES = 3;

    private ParallelBlockCullPlanner(){
    }

    /**
     * Exact pure-float equivalent of Arc {@code Rect(bx, by, bw, bh).overlaps(Rect(minX, minY, maxX - minX, maxY - minY))}.
     * Uses negated comparisons only where safe; NaN inputs cleanly evaluate to {@code false}.
     */
    public static boolean overlapsBounds(
        float bx,
        float by,
        float bw,
        float bh,
        float minX,
        float minY,
        float maxX,
        float maxY
    ){
        return bx < maxX && (bx + bw) > minX && by < maxY && (by + bh) > minY;
    }

    /**
     * Exact pure-float equivalent of Arc {@code tmp.setCentered(cx, cy, clipSize, clipSize).overlaps(queryRect)}.
     */
    public static boolean overlapsCentered(
        float cx,
        float cy,
        float clipSize,
        float minX,
        float minY,
        float maxX,
        float maxY
    ){
        float half = clipSize * 0.5f;
        return (cx - half) < maxX
            && (cx + half) > minX
            && (cy - half) < maxY
            && (cy + half) > minY;
    }

    /**
     * Plans deterministic disjoint lane bitmasks for {@code BlockRenderer.processBlocks()}.
     *
     * <p>Rules:
     * <ul>
     *   <li>Lane 0 (main thread) always owns {@link #TASK_BLOCK_TREE} so chunk caching, power
     *       connections, and dynamic block lists require zero extra buffers or merge passes.</li>
     *   <li>Returns {@code 1} (serial fast-path) when {@code barrierWorkers <= 0}, when no tree
     *       has subdivided beyond a single leaf ({@code !anyTreeSubdivided}), or when there is no
     *       off-thread light work to overlap with {@code blockTree}.</li>
     *   <li>Returns {@code 2} when {@code barrierWorkers == 1} or when only one of the two light
     *       workloads ({@code blockLightTree} vs {@code floor/overlay}) is present.</li>
     *   <li>Returns {@code 3} when {@code barrierWorkers >= 2} and both light workloads are present
     *       (Lane 0 = {@code blockTree}, Lane 1 = {@code blockLightTree}, Lane 2 = {@code floor+overlay}).</li>
     * </ul>
     *
     * @param outLaneTasks caller-owned array of length {@code >= 3}; receives bitmask per active lane
     * @return number of active lanes ({@code 1..3})
     */
    public static int planLanes(
        boolean hasBlocks,
        boolean hasBlockLights,
        boolean hasFloorOrOverlay,
        boolean anyTreeSubdivided,
        int barrierWorkers,
        int[] outLaneTasks
    ){
        if(outLaneTasks == null || outLaneTasks.length < MAX_LANES){
            throw new IllegalArgumentException("outLaneTasks must have length >= " + MAX_LANES);
        }
        outLaneTasks[0] = 0;
        outLaneTasks[1] = 0;
        outLaneTasks[2] = 0;

        int allMask = (hasBlocks ? TASK_BLOCK_TREE : 0)
            | (hasBlockLights ? TASK_BLOCK_LIGHT_TREE : 0)
            | (hasFloorOrOverlay ? TASK_FLOOR_OVERLAY_TREES : 0);

        if(allMask == 0){
            return 0;
        }

        boolean hasLightWork = hasBlockLights || hasFloorOrOverlay;
        if(barrierWorkers <= 0 || !anyTreeSubdivided || !hasLightWork){
            outLaneTasks[0] = allMask;
            return 1;
        }

        // If blockTree is empty, only parallelize if BOTH light workloads exist.
        if(!hasBlocks){
            if(hasBlockLights && hasFloorOrOverlay){
                outLaneTasks[0] = TASK_BLOCK_LIGHT_TREE;
                outLaneTasks[1] = TASK_FLOOR_OVERLAY_TREES;
                return 2;
            }
            outLaneTasks[0] = allMask;
            return 1;
        }

        // Standard case: blockTree runs on lane 0 (main thread) while light trees run on barrier workers.
        outLaneTasks[0] = TASK_BLOCK_TREE;
        if(barrierWorkers >= 2 && hasBlockLights && hasFloorOrOverlay){
            outLaneTasks[1] = TASK_BLOCK_LIGHT_TREE;
            outLaneTasks[2] = TASK_FLOOR_OVERLAY_TREES;
            return 3;
        }

        outLaneTasks[1] = (hasBlockLights ? TASK_BLOCK_LIGHT_TREE : 0)
            | (hasFloorOrOverlay ? TASK_FLOOR_OVERLAY_TREES : 0);
        return 2;
    }
}
