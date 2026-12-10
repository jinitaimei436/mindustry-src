package mindustry.core.parallel;

import mindustry.graphics.ParallelBlockCullPlanner;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

public class ParallelBlockCullTests{

    @Test
    public void overlapsBoundsAndCenteredMatchExactEdgeSemantics(){
        // Query rect [10, 20] x [30, 50]
        float minX = 10f, minY = 20f, maxX = 30f, maxY = 50f;

        // Touching edges without penetration -> false (matches Arc Rect.overlaps strict < / >)
        assertFalse(ParallelBlockCullPlanner.overlapsBounds(0f, 20f, 10f, 30f, minX, minY, maxX, maxY));
        assertFalse(ParallelBlockCullPlanner.overlapsBounds(30f, 20f, 10f, 30f, minX, minY, maxX, maxY));
        assertFalse(ParallelBlockCullPlanner.overlapsBounds(10f, 10f, 20f, 10f, minX, minY, maxX, maxY));
        assertFalse(ParallelBlockCullPlanner.overlapsBounds(10f, 50f, 20f, 10f, minX, minY, maxX, maxY));

        // 0.001f penetration on each side -> true
        assertTrue(ParallelBlockCullPlanner.overlapsBounds(0f, 25f, 10.001f, 5f, minX, minY, maxX, maxY));
        assertTrue(ParallelBlockCullPlanner.overlapsBounds(29.999f, 25f, 10f, 5f, minX, minY, maxX, maxY));
        assertTrue(ParallelBlockCullPlanner.overlapsBounds(15f, 10f, 5f, 10.001f, minX, minY, maxX, maxY));
        assertTrue(ParallelBlockCullPlanner.overlapsBounds(15f, 49.999f, 5f, 10f, minX, minY, maxX, maxY));

        // Centered AABB: center (5, 35), clipSize 10 -> x in [0, 10] touches minX=10 -> false
        assertFalse(ParallelBlockCullPlanner.overlapsCentered(5f, 35f, 10f, minX, minY, maxX, maxY));
        // clipSize 10.01 -> x max 10.005 > 10 -> true
        assertTrue(ParallelBlockCullPlanner.overlapsCentered(5f, 35f, 10.01f, minX, minY, maxX, maxY));
        // Completely inside
        assertTrue(ParallelBlockCullPlanner.overlapsCentered(20f, 35f, 4f, minX, minY, maxX, maxY));
        // Completely outside
        assertFalse(ParallelBlockCullPlanner.overlapsCentered(100f, 100f, 8f, minX, minY, maxX, maxY));

        // NaN safety -> must return false cleanly
        assertFalse(ParallelBlockCullPlanner.overlapsBounds(Float.NaN, 25f, 10f, 10f, minX, minY, maxX, maxY));
        assertFalse(ParallelBlockCullPlanner.overlapsBounds(15f, 25f, Float.NaN, 10f, minX, minY, maxX, maxY));
        assertFalse(ParallelBlockCullPlanner.overlapsBounds(15f, 25f, 10f, 10f, Float.NaN, minY, maxX, maxY));
        assertFalse(ParallelBlockCullPlanner.overlapsCentered(Float.NaN, 35f, 10f, minX, minY, maxX, maxY));
        assertFalse(ParallelBlockCullPlanner.overlapsCentered(20f, 35f, Float.NaN, minX, minY, maxX, maxY));
    }

    @Test
    public void planLanesHandlesZeroOneTwoAndThreeLanesDeterministically(){
        int[] out = new int[ParallelBlockCullPlanner.MAX_LANES];

        // Validation
        assertThrows(IllegalArgumentException.class, () ->
            ParallelBlockCullPlanner.planLanes(true, true, true, true, 2, null));
        assertThrows(IllegalArgumentException.class, () ->
            ParallelBlockCullPlanner.planLanes(true, true, true, true, 2, new int[2]));

        // Empty -> 0 lanes
        assertEquals(0, ParallelBlockCullPlanner.planLanes(false, false, false, true, 2, out));
        assertEquals(0, out[0]);
        assertEquals(0, out[1]);
        assertEquals(0, out[2]);

        // Serial fast-path: no workers, not subdivided, or no light work
        assertEquals(1, ParallelBlockCullPlanner.planLanes(true, true, true, true, 0, out));
        assertEquals(
            ParallelBlockCullPlanner.TASK_BLOCK_TREE
                | ParallelBlockCullPlanner.TASK_BLOCK_LIGHT_TREE
                | ParallelBlockCullPlanner.TASK_FLOOR_OVERLAY_TREES,
            out[0]
        );
        assertEquals(0, out[1]);

        assertEquals(1, ParallelBlockCullPlanner.planLanes(true, true, true, false, 2, out));
        assertEquals(1, ParallelBlockCullPlanner.planLanes(true, false, false, true, 2, out));
        assertEquals(ParallelBlockCullPlanner.TASK_BLOCK_TREE, out[0]);

        // 1 barrier worker with all 3 workloads -> 2 lanes (blockTree on lane 0, both light workloads on lane 1)
        assertEquals(2, ParallelBlockCullPlanner.planLanes(true, true, true, true, 1, out));
        assertEquals(ParallelBlockCullPlanner.TASK_BLOCK_TREE, out[0]);
        assertEquals(
            ParallelBlockCullPlanner.TASK_BLOCK_LIGHT_TREE | ParallelBlockCullPlanner.TASK_FLOOR_OVERLAY_TREES,
            out[1]
        );
        assertEquals(0, out[2]);

        // 2+ barrier workers with all 3 workloads -> 3 disjoint lanes
        assertEquals(3, ParallelBlockCullPlanner.planLanes(true, true, true, true, 2, out));
        assertEquals(ParallelBlockCullPlanner.TASK_BLOCK_TREE, out[0]);
        assertEquals(ParallelBlockCullPlanner.TASK_BLOCK_LIGHT_TREE, out[1]);
        assertEquals(ParallelBlockCullPlanner.TASK_FLOOR_OVERLAY_TREES, out[2]);

        // 2+ barrier workers with only 1 light workload -> 2 lanes (never wakes an idle 3rd worker)
        assertEquals(2, ParallelBlockCullPlanner.planLanes(true, true, false, true, 3, out));
        assertEquals(ParallelBlockCullPlanner.TASK_BLOCK_TREE, out[0]);
        assertEquals(ParallelBlockCullPlanner.TASK_BLOCK_LIGHT_TREE, out[1]);
        assertEquals(0, out[2]);

        assertEquals(2, ParallelBlockCullPlanner.planLanes(true, false, true, true, 3, out));
        assertEquals(ParallelBlockCullPlanner.TASK_BLOCK_TREE, out[0]);
        assertEquals(ParallelBlockCullPlanner.TASK_FLOOR_OVERLAY_TREES, out[1]);
        assertEquals(0, out[2]);

        // No blocks, both light workloads -> 2 lanes; single light workload -> 1 lane
        assertEquals(2, ParallelBlockCullPlanner.planLanes(false, true, true, true, 2, out));
        assertEquals(ParallelBlockCullPlanner.TASK_BLOCK_LIGHT_TREE, out[0]);
        assertEquals(ParallelBlockCullPlanner.TASK_FLOOR_OVERLAY_TREES, out[1]);
        assertEquals(1, ParallelBlockCullPlanner.planLanes(false, true, false, true, 2, out));
        assertEquals(ParallelBlockCullPlanner.TASK_BLOCK_LIGHT_TREE, out[0]);

        // Exhaustive disjointness & exact coverage invariant across all boolean/worker combinations
        for(int mask = 0; mask < 8; mask++){
            boolean hb = (mask & 1) != 0;
            boolean hbl = (mask & 2) != 0;
            boolean hfo = (mask & 4) != 0;
            for(int sub = 0; sub <= 1; sub++){
                for(int w = 0; w <= 3; w++){
                    int lanes = ParallelBlockCullPlanner.planLanes(hb, hbl, hfo, sub == 1, w, out);
                    int union = 0;
                    for(int i = 0; i < lanes; i++){
                        assertNotEquals(0, out[i], "Active lane must have non-zero task mask");
                        assertEquals(0, union & out[i], "Lanes must be strictly disjoint");
                        union |= out[i];
                    }
                    for(int i = lanes; i < ParallelBlockCullPlanner.MAX_LANES; i++){
                        assertEquals(0, out[i], "Inactive lane slot must be zeroed");
                    }
                    int expectedMask = (hb ? ParallelBlockCullPlanner.TASK_BLOCK_TREE : 0)
                        | (hbl ? ParallelBlockCullPlanner.TASK_BLOCK_LIGHT_TREE : 0)
                        | (hfo ? ParallelBlockCullPlanner.TASK_FLOOR_OVERLAY_TREES : 0);
                    assertEquals(expectedMask, union);
                    if(hb){
                        assertNotEquals(0, out[0] & ParallelBlockCullPlanner.TASK_BLOCK_TREE,
                            "TASK_BLOCK_TREE must always stay on lane 0 (main thread)");
                        assertEquals(0, out[1] & ParallelBlockCullPlanner.TASK_BLOCK_TREE);
                        assertEquals(0, out[2] & ParallelBlockCullPlanner.TASK_BLOCK_TREE);
                    }
                }
            }
        }
    }

    @Test
    public void parallelThreeLaneCullOnExecutorMatchesSerialExactlyAndPreservesOrder(){
        // Build a deterministic 256x256 world with 400 tiles across all 4 mock quadtrees
        Random rng = new Random(202607L);
        MockQuadTree blockTree = new MockQuadTree(0f, 0f, 256f, 256f, 0);
        MockQuadTree blockLightTree = new MockQuadTree(0f, 0f, 256f, 256f, 0);
        MockQuadTree floorTree = new MockQuadTree(0f, 0f, 256f, 256f, 0);
        MockQuadTree overlayTree = new MockQuadTree(0f, 0f, 256f, 256f, 0);

        for(int i = 0; i < 400; i++){
            float wx = rng.nextFloat() * 256f;
            float wy = rng.nextFloat() * 256f;
            // Deliberately create multi-tile buildings sharing buildPos to exercise deduplication
            int buildPos = (i % 5 == 0) ? (i / 10) : (1000 + i);
            boolean emitLight = (i % 3 != 0);
            MockTile t = new MockTile(
                i,
                wx,
                wy,
                (i % 2 == 0) ? 0f : 4f,
                8f + rng.nextFloat() * 24f,
                16f + rng.nextFloat() * 32f,
                12f + rng.nextFloat() * 20f,
                10f + rng.nextFloat() * 18f,
                emitLight,
                buildPos
            );
            blockTree.insert(t, t.wx + t.blockOffset, t.wy + t.blockOffset, t.blockClipSize);
            blockLightTree.insert(t, t.wx + t.blockOffset, t.wy + t.blockOffset, t.blockLightClipSize);
            if(i % 4 == 0){
                floorTree.insert(t, t.wx, t.wy, t.floorLightClipSize);
            }
            if(i % 6 == 0){
                overlayTree.insert(t, t.wx, t.wy, t.overlayLightClipSize);
            }
        }

        assertFalse(blockTree.leaf);
        assertFalse(blockLightTree.leaf);

        float[][] viewports = new float[][]{
            {40f, 40f, 180f, 180f},
            {0f, 0f, 64f, 64f},
            {192f, 192f, 260f, 260f},
            {110f, 110f, 145f, 145f},
            {-50f, -50f, -10f, -10f},
            {0f, 0f, 256f, 256f}
        };

        int[][] workerConfigs = new int[][]{
            {ParallelConfigPolicy.MODE_AGGRESSIVE, 2, 2}, // 3 lanes
            {ParallelConfigPolicy.MODE_STANDARD, 1, 1}    // 2 lanes
        };

        for(int cfgIdx = 0; cfgIdx < workerConfigs.length; cfgIdx++){
            int[] cfg = workerConfigs[cfgIdx];
            ParallelExecutorEngine engine = new ParallelExecutorEngine(null);
            try{
                engine.configureExplicit(cfg[0], cfg[1], cfg[2]);
                final int[] laneTasks = new int[ParallelBlockCullPlanner.MAX_LANES];
                final List<Integer> parBlocks = new ArrayList<Integer>();
                final List<Integer> parFloorOverlay = new ArrayList<Integer>();
                final List<Integer> parBlockLights = new ArrayList<Integer>();
                final HashSet<Integer> parProcLights = new HashSet<Integer>();

                for(int v = 0; v < viewports.length; v++){
                    final float minX = viewports[v][0];
                    final float minY = viewports[v][1];
                    final float maxX = viewports[v][2];
                    final float maxY = viewports[v][3];

                    // Serial reference
                    List<Integer> refBlocks = new ArrayList<Integer>();
                    List<Integer> refLights = new ArrayList<Integer>();
                    HashSet<Integer> refProcLights = new HashSet<Integer>();

                    cullMockBlockTree(blockTree, minX, minY, maxX, maxY, refBlocks);
                    cullMockFloorTree(floorTree, minX, minY, maxX, maxY, refLights);
                    cullMockOverlayTree(overlayTree, minX, minY, maxX, maxY, refLights);
                    cullMockBlockLightTree(blockLightTree, minX, minY, maxX, maxY, refProcLights, refLights);

                    // Parallel execution mirroring BlockRenderer.processBlocks()
                    parBlocks.clear();
                    parFloorOverlay.clear();
                    parBlockLights.clear();
                    parProcLights.clear();

                    int activeLanes = ParallelBlockCullPlanner.planLanes(
                        true,
                        true,
                        true,
                        !blockTree.leaf || !blockLightTree.leaf || !floorTree.leaf || !overlayTree.leaf,
                        engine.getBarrierWorkerCount(),
                        laneTasks
                    );
                    assertEquals(cfg[1] >= 2 ? 3 : 2, activeLanes);

                    boolean ok = engine.dispatchAndAwait(
                        ParallelConfigPolicy.SUBSYSTEM_BLOCK_CULL,
                        activeLanes,
                        1,
                        (workerIdx, startLane, endLane) -> {
                            for(int lane = startLane; lane < endLane; lane++){
                                int mask = laneTasks[lane];
                                if((mask & ParallelBlockCullPlanner.TASK_BLOCK_TREE) != 0){
                                    cullMockBlockTree(blockTree, minX, minY, maxX, maxY, parBlocks);
                                }
                                if((mask & ParallelBlockCullPlanner.TASK_FLOOR_OVERLAY_TREES) != 0){
                                    cullMockFloorTree(floorTree, minX, minY, maxX, maxY, parFloorOverlay);
                                    cullMockOverlayTree(overlayTree, minX, minY, maxX, maxY, parFloorOverlay);
                                }
                                if((mask & ParallelBlockCullPlanner.TASK_BLOCK_LIGHT_TREE) != 0){
                                    cullMockBlockLightTree(blockLightTree, minX, minY, maxX, maxY, parProcLights, parBlockLights);
                                }
                            }
                        }
                    );
                    assertTrue(ok);

                    // Deterministic merge in exact vanilla order: floor -> overlay -> blockLight
                    List<Integer> parLightsMerged = new ArrayList<Integer>(parFloorOverlay.size() + parBlockLights.size());
                    parLightsMerged.addAll(parFloorOverlay);
                    parLightsMerged.addAll(parBlockLights);

                    assertEquals(refBlocks, parBlocks, "Block cull mismatch at viewport " + v + " cfg " + cfgIdx);
                    assertEquals(refLights, parLightsMerged, "Light cull mismatch/order drift at viewport " + v + " cfg " + cfgIdx);
                }
            }finally{
                engine.shutdown();
            }
        }
    }

    @Test
    public void workerFailureTriggersFallbackAndAutoFuseCleanly(){
        ParallelExecutorEngine engine = new ParallelExecutorEngine(null);
        try{
            engine.configureExplicit(ParallelConfigPolicy.MODE_AGGRESSIVE, 2, 2);
            final AtomicInteger fallbackRuns = new AtomicInteger(0);

            for(int attempt = 0; attempt < ParallelConfigPolicy.AUTO_FUSE_FAILURE_THRESHOLD; attempt++){
                boolean ok = engine.dispatchAndAwait(
                    ParallelConfigPolicy.SUBSYSTEM_BLOCK_CULL,
                    3,
                    1,
                    (workerIdx, startLane, endLane) -> {
                        if(workerIdx == 1){
                            throw new IllegalStateException("Simulated quadtree read fault");
                        }
                    },
                    () -> fallbackRuns.incrementAndGet()
                );
                assertFalse(ok);
            }

            assertEquals(ParallelConfigPolicy.AUTO_FUSE_FAILURE_THRESHOLD, fallbackRuns.get());
            assertTrue(engine.isSubsystemTripped(ParallelConfigPolicy.SUBSYSTEM_BLOCK_CULL));
            assertFalse(engine.isSubsystemRunnable(ParallelConfigPolicy.SUBSYSTEM_BLOCK_CULL));

            // Subsequent dispatch must short-circuit to inline worker 0 without waking background workers
            final AtomicInteger inlineRuns = new AtomicInteger(0);
            final AtomicInteger bgRuns = new AtomicInteger(0);
            boolean afterFuse = engine.dispatchAndAwait(
                ParallelConfigPolicy.SUBSYSTEM_BLOCK_CULL,
                3,
                1,
                (workerIdx, startLane, endLane) -> {
                    if(workerIdx == 0){
                        assertEquals(0, startLane);
                        assertEquals(3, endLane);
                        inlineRuns.incrementAndGet();
                    }else{
                        bgRuns.incrementAndGet();
                    }
                },
                () -> fallbackRuns.incrementAndGet()
            );
            assertTrue(afterFuse);
            assertEquals(1, inlineRuns.get());
            assertEquals(0, bgRuns.get());
            assertEquals(ParallelConfigPolicy.AUTO_FUSE_FAILURE_THRESHOLD, fallbackRuns.get());
        }finally{
            engine.shutdown();
        }
    }

    @Test
    public void protrudingRootBorderLightMatchesArcQuadTreeIntersectEvenOutsideMapBounds(){
        // World bounds [0, 0, 256, 256], with a large light (e.g. ThermalGenerator) at (4, 4)
        // whose lightClipSize=280 extends to [-136, 144], straddling midpoint 128 -> stays in root.objects.
        MockQuadTree lightTree = new MockQuadTree(0f, 0f, 256f, 256f, 0);
        for(int i = 0; i < 20; i++){
            MockTile filler = new MockTile(i, 160f + i * 2f, 160f + i * 2f, 0f, 8f, 16f, 8f, 8f, true, 100 + i);
            lightTree.insert(filler, filler.wx, filler.wy, filler.blockLightClipSize);
        }
        MockTile borderLight = new MockTile(999, 4f, 4f, 0f, 8f, 280f, 280f, 280f, true, 999);
        lightTree.insert(borderLight, borderLight.wx, borderLight.wy, borderLight.blockLightClipSize);
        assertFalse(lightTree.leaf);
        assertTrue(lightTree.objects.contains(borderLight));

        // Camera panned just outside the left/bottom map edge: [-80, -80] .. [-10, -10]
        // Does NOT overlap root.bounds [0, 0, 256, 256], yet DOES overlap borderLight [-136, 144]!
        assertFalse(ParallelBlockCullPlanner.overlapsBounds(0f, 0f, 256f, 256f, -80f, -80f, -10f, -10f));

        List<Integer> out = new ArrayList<Integer>();
        HashSet<Integer> proc = new HashSet<Integer>();
        cullMockBlockLightTree(lightTree, -80f, -80f, -10f, -10f, proc, out);
        assertEquals(1, out.size());
        assertEquals(999, out.get(0).intValue());
    }

    // --- Pure-Java mock quadtree matching Arc QuadTree bounds/leaf/child semantics ---

    private static final class MockTile{
        final int id;
        final float wx;
        final float wy;
        final float blockOffset;
        final float blockClipSize;
        final float blockLightClipSize;
        final float floorLightClipSize;
        final float overlayLightClipSize;
        final boolean emitLight;
        final int buildPos;

        MockTile(
            int id,
            float wx,
            float wy,
            float blockOffset,
            float blockClipSize,
            float blockLightClipSize,
            float floorLightClipSize,
            float overlayLightClipSize,
            boolean emitLight,
            int buildPos
        ){
            this.id = id;
            this.wx = wx;
            this.wy = wy;
            this.blockOffset = blockOffset;
            this.blockClipSize = blockClipSize;
            this.blockLightClipSize = blockLightClipSize;
            this.floorLightClipSize = floorLightClipSize;
            this.overlayLightClipSize = overlayLightClipSize;
            this.emitLight = emitLight;
            this.buildPos = buildPos;
        }
    }

    private static final class MockQuadTree{
        final float x, y, w, h;
        final int depth;
        boolean leaf = true;
        final List<MockTile> objects = new ArrayList<MockTile>();
        MockQuadTree topLeft, topRight, botLeft, botRight;

        MockQuadTree(float x, float y, float w, float h, int depth){
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
            this.depth = depth;
        }

        void insert(MockTile tile, float cx, float cy, float clipSize){
            if(leaf && objects.size() >= 8 && depth < 4){
                split();
            }
            if(!leaf){
                MockQuadTree child = fittingChild(cx, cy, clipSize);
                if(child != null){
                    child.insert(tile, cx, cy, clipSize);
                    return;
                }
            }
            objects.add(tile);
        }

        private void split(){
            float hw = w * 0.5f;
            float hh = h * 0.5f;
            botLeft = new MockQuadTree(x, y, hw, hh, depth + 1);
            botRight = new MockQuadTree(x + hw, y, hw, hh, depth + 1);
            topLeft = new MockQuadTree(x, y + hh, hw, hh, depth + 1);
            topRight = new MockQuadTree(x + hw, y + hh, hw, hh, depth + 1);
            leaf = false;
        }

        private MockQuadTree fittingChild(float cx, float cy, float clipSize){
            float half = clipSize * 0.5f;
            float minX = cx - half, maxX = cx + half;
            float minY = cy - half, maxY = cy + half;
            float midX = x + w * 0.5f;
            float midY = y + h * 0.5f;
            if(maxX < midX){
                if(maxY < midY) return botLeft;
                if(minY >= midY) return topLeft;
            }else if(minX >= midX){
                if(maxY < midY) return botRight;
                if(minY >= midY) return topRight;
            }
            return null;
        }
    }

    private static boolean overlapsMockNode(MockQuadTree child, float minX, float minY, float maxX, float maxY){
        return child != null && ParallelBlockCullPlanner.overlapsBounds(child.x, child.y, child.w, child.h, minX, minY, maxX, maxY);
    }

    private static void cullMockBlockTree(MockQuadTree node, float minX, float minY, float maxX, float maxY, List<Integer> out){
        if(node == null) return;
        if(!node.leaf){
            if(overlapsMockNode(node.topLeft, minX, minY, maxX, maxY)) cullMockBlockTree(node.topLeft, minX, minY, maxX, maxY, out);
            if(overlapsMockNode(node.topRight, minX, minY, maxX, maxY)) cullMockBlockTree(node.topRight, minX, minY, maxX, maxY, out);
            if(overlapsMockNode(node.botLeft, minX, minY, maxX, maxY)) cullMockBlockTree(node.botLeft, minX, minY, maxX, maxY, out);
            if(overlapsMockNode(node.botRight, minX, minY, maxX, maxY)) cullMockBlockTree(node.botRight, minX, minY, maxX, maxY, out);
        }
        for(int i = 0, n = node.objects.size(); i < n; i++){
            MockTile t = node.objects.get(i);
            if(ParallelBlockCullPlanner.overlapsCentered(t.wx + t.blockOffset, t.wy + t.blockOffset, t.blockClipSize, minX, minY, maxX, maxY)){
                out.add(Integer.valueOf(t.id));
            }
        }
    }

    private static void cullMockFloorTree(MockQuadTree node, float minX, float minY, float maxX, float maxY, List<Integer> out){
        if(node == null) return;
        if(!node.leaf){
            if(overlapsMockNode(node.topLeft, minX, minY, maxX, maxY)) cullMockFloorTree(node.topLeft, minX, minY, maxX, maxY, out);
            if(overlapsMockNode(node.topRight, minX, minY, maxX, maxY)) cullMockFloorTree(node.topRight, minX, minY, maxX, maxY, out);
            if(overlapsMockNode(node.botLeft, minX, minY, maxX, maxY)) cullMockFloorTree(node.botLeft, minX, minY, maxX, maxY, out);
            if(overlapsMockNode(node.botRight, minX, minY, maxX, maxY)) cullMockFloorTree(node.botRight, minX, minY, maxX, maxY, out);
        }
        for(int i = 0, n = node.objects.size(); i < n; i++){
            MockTile t = node.objects.get(i);
            if(ParallelBlockCullPlanner.overlapsCentered(t.wx, t.wy, t.floorLightClipSize, minX, minY, maxX, maxY)){
                out.add(Integer.valueOf(t.id));
            }
        }
    }

    private static void cullMockOverlayTree(MockQuadTree node, float minX, float minY, float maxX, float maxY, List<Integer> out){
        if(node == null) return;
        if(!node.leaf){
            if(overlapsMockNode(node.topLeft, minX, minY, maxX, maxY)) cullMockOverlayTree(node.topLeft, minX, minY, maxX, maxY, out);
            if(overlapsMockNode(node.topRight, minX, minY, maxX, maxY)) cullMockOverlayTree(node.topRight, minX, minY, maxX, maxY, out);
            if(overlapsMockNode(node.botLeft, minX, minY, maxX, maxY)) cullMockOverlayTree(node.botLeft, minX, minY, maxX, maxY, out);
            if(overlapsMockNode(node.botRight, minX, minY, maxX, maxY)) cullMockOverlayTree(node.botRight, minX, minY, maxX, maxY, out);
        }
        for(int i = 0, n = node.objects.size(); i < n; i++){
            MockTile t = node.objects.get(i);
            if(ParallelBlockCullPlanner.overlapsCentered(t.wx, t.wy, t.overlayLightClipSize, minX, minY, maxX, maxY)){
                out.add(Integer.valueOf(t.id));
            }
        }
    }

    private static void cullMockBlockLightTree(
        MockQuadTree node,
        float minX,
        float minY,
        float maxX,
        float maxY,
        HashSet<Integer> procLights,
        List<Integer> out
    ){
        if(node == null) return;
        if(!node.leaf){
            if(overlapsMockNode(node.topLeft, minX, minY, maxX, maxY)) cullMockBlockLightTree(node.topLeft, minX, minY, maxX, maxY, procLights, out);
            if(overlapsMockNode(node.topRight, minX, minY, maxX, maxY)) cullMockBlockLightTree(node.topRight, minX, minY, maxX, maxY, procLights, out);
            if(overlapsMockNode(node.botLeft, minX, minY, maxX, maxY)) cullMockBlockLightTree(node.botLeft, minX, minY, maxX, maxY, procLights, out);
            if(overlapsMockNode(node.botRight, minX, minY, maxX, maxY)) cullMockBlockLightTree(node.botRight, minX, minY, maxX, maxY, procLights, out);
        }
        for(int i = 0, n = node.objects.size(); i < n; i++){
            MockTile t = node.objects.get(i);
            if(!t.emitLight) continue;
            if(ParallelBlockCullPlanner.overlapsCentered(t.wx + t.blockOffset, t.wy + t.blockOffset, t.blockLightClipSize, minX, minY, maxX, maxY)){
                if(procLights.add(Integer.valueOf(t.buildPos))){
                    out.add(Integer.valueOf(t.id));
                }
            }
        }
    }
}
