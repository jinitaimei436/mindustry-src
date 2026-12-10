package mindustry.core.parallel;

import mindustry.ai.tactical.*;
import mindustry.ai.tactical.TacticalPathSolver.*;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure-Java JUnit 5 unit tests for Phase 4:
 * Background Render-Overlap rasterization ({@link TacticalAsyncScanSnapshot} + {@link TacticalFieldGrid})
 * and asynchronous coarse-grid A* solving ({@link TacticalPathSolver}) on {@link ParallelExecutorEngine}.
 */
public class TacticalAIAsyncTests{

    private static TacticalFieldGrid createOpenGrid(int cellsW, int cellsH, int flags){
        TacticalFieldGrid grid = new TacticalFieldGrid();
        grid.resize(cellsW * TacticalFieldGrid.CELL_TILES, cellsH * TacticalFieldGrid.CELL_TILES);
        grid.beginBackBufferWrite();
        for(int cy = 0; cy < grid.getGridHeight(); cy++){
            for(int cx = 0; cx < grid.getGridWidth(); cx++){
                grid.setBackCellFlags(cx, cy, flags);
            }
        }
        return grid;
    }

    @Test
    void snapshotGrowsRasterizesEquivalentlyAndShrinksOnReset(){
        int w = 24, h = 24;
        int flags = TacticalDomain.PASS_GROUND | TacticalDomain.PASS_AIR;
        TacticalFieldGrid syncGrid = createOpenGrid(w, h, flags);
        TacticalFieldGrid asyncGrid = createOpenGrid(w, h, flags);

        // Add hostile wall corridor + churn heat to exercise bait suspicion computation too.
        for(int cy = 6; cy <= 12; cy++){
            syncGrid.addBackBreachWall(8, cy, 45f);
            syncGrid.addBackBreachWall(10, cy, 45f);
            asyncGrid.addBackBreachWall(8, cy, 45f);
            asyncGrid.addBackBreachWall(10, cy, 45f);
        }
        syncGrid.recordBuildChurnEvent(syncGrid.cellToWorldX(9), syncGrid.cellToWorldY(9), false, 30f);
        syncGrid.recordBuildChurnEvent(syncGrid.cellToWorldX(9), syncGrid.cellToWorldY(9), true, 30f);
        asyncGrid.recordBuildChurnEvent(asyncGrid.cellToWorldX(9), asyncGrid.cellToWorldY(9), false, 30f);
        asyncGrid.recordBuildChurnEvent(asyncGrid.cellToWorldX(9), asyncGrid.cellToWorldY(9), true, 30f);

        TacticalAsyncScanSnapshot snap = new TacticalAsyncScanSnapshot();
        snap.beginCapture(true);

        // Exceed initial capacity (64) to exercise dynamic SoA buffer growth.
        for(int i = 0; i < 80; i++){
            float x = syncGrid.cellToWorldX((i * 3) % w);
            float y = syncGrid.cellToWorldY((i * 5) % h);
            float range = 48f + (i % 4) * 24f;
            float gDps = 35f + (i % 7) * 15f;
            float aDps = (i % 2 == 0) ? (25f + (i % 5) * 10f) : 0f;
            boolean gAoe = (i % 3 == 0);
            boolean aAoe = (i % 5 == 0);

            syncGrid.stampBackThreatCircle(x, y, range, gDps, aDps, gAoe, aAoe);
            snap.addThreat(x, y, range, gDps, aDps, gAoe, aAoe);

            float val = 20f + (i % 6) * 15f;
            syncGrid.addBackTargetValue(x, y, val);
            snap.addTargetValue(x, y, val);
        }

        // Friendly defense discs (exceed initial cap 32)
        for(int i = 0; i < 40; i++){
            float x = syncGrid.cellToWorldX((i * 2) % w);
            float y = syncGrid.cellToWorldY((i * 7) % h);
            syncGrid.stampBackFriendlyDefenseCircle(x, y, 80f, 40f + i);
            snap.addFriendlyDefense(x, y, 80f, 40f + i);
        }

        // Mobile hostile unit threat discs (exceed initial cap 64)
        for(int i = 0; i < 70; i++){
            float x = syncGrid.cellToWorldX((i * 5 + 1) % w);
            float y = syncGrid.cellToWorldY((i * 3 + 2) % h);
            syncGrid.stampBackMobileThreatCircle(x, y, 56f, 20f + (i % 5) * 8f, 12f);
            snap.addMobileThreat(x, y, 56f, 20f + (i % 5) * 8f, 12f);
        }

        // Extra heavy crossfire inside corridor (9, 9) to trigger geometric pocket bait suspicion
        float pocketX = syncGrid.cellToWorldX(9);
        float pocketY = syncGrid.cellToWorldY(9);
        syncGrid.stampBackThreatCircle(pocketX, pocketY, 96f, 200f, 0f, true, false);
        snap.addThreat(pocketX, pocketY, 96f, 200f, 0f, true, false);

        syncGrid.commitBackBuffer(true);
        assertTrue(snap.rasterizeIntoBackBuffer(asyncGrid));
        asyncGrid.commitPreparedBackBuffer();

        assertEquals(syncGrid.getRevision(), asyncGrid.getRevision());
        assertTrue(asyncGrid.getBaitSuspicion(9, 9) > 20f);

        for(int cy = 0; cy < h; cy++){
            for(int cx = 0; cx < w; cx++){
                assertEquals(syncGrid.getGroundThreat(cx, cy), asyncGrid.getGroundThreat(cx, cy), 1e-4f);
                assertEquals(syncGrid.getAirThreat(cx, cy), asyncGrid.getAirThreat(cx, cy), 1e-4f);
                assertEquals(syncGrid.getMobileHostileThreat(cx, cy), asyncGrid.getMobileHostileThreat(cx, cy), 1e-4f);
                assertEquals(syncGrid.getFriendlyDefense(cx, cy), asyncGrid.getFriendlyDefense(cx, cy), 1e-4f);
                assertEquals(syncGrid.getTargetValue(cx, cy), asyncGrid.getTargetValue(cx, cy), 1e-4f);
                assertEquals(syncGrid.getBaitSuspicion(cx, cy), asyncGrid.getBaitSuspicion(cx, cy), 1e-4f);
                assertEquals(syncGrid.getBreachCost(cx, cy), asyncGrid.getBreachCost(cx, cy), 1e-4f);
                assertEquals(
                    syncGrid.isAoeHazardAtWorld(syncGrid.cellToWorldX(cx), syncGrid.cellToWorldY(cy), false),
                    asyncGrid.isAoeHazardAtWorld(asyncGrid.cellToWorldX(cx), asyncGrid.cellToWorldY(cy), false)
                );
                assertEquals(
                    syncGrid.isAoeHazardAtWorld(syncGrid.cellToWorldX(cx), syncGrid.cellToWorldY(cy), true),
                    asyncGrid.isAoeHazardAtWorld(asyncGrid.cellToWorldX(cx), asyncGrid.cellToWorldY(cy), true)
                );
            }
        }

        // Second cycle with recomputeBait = false should preserve previous bait suspicion identically
        syncGrid.beginBackBufferWrite(true, true);
        asyncGrid.beginBackBufferWrite(true, true);
        snap.beginCapture(false);
        syncGrid.commitBackBuffer(false);
        assertTrue(snap.rasterizeIntoBackBuffer(asyncGrid));
        asyncGrid.commitPreparedBackBuffer();
        assertEquals(syncGrid.getBaitSuspicion(9, 9), asyncGrid.getBaitSuspicion(9, 9), 1e-4f);

        // Grow past shrink threshold (2048) and ensure reset() shrinks buffers back to initial caps
        snap.beginCapture(true);
        for(int i = 0; i < 2100; i++){
            snap.addThreat(10f, 10f, 32f, 10f, 0f, false, false);
            snap.addTargetValue(10f, 10f, 5f);
            snap.addFriendlyDefense(10f, 10f, 32f, 10f);
            snap.addMobileThreat(10f, 10f, 32f, 10f, 0f);
        }
        assertTrue(snap.threatX.length > 2048);
        assertTrue(snap.valueX.length > 2048);
        assertTrue(snap.defenseX.length > 2048);
        assertTrue(snap.mobileX.length > 2048);

        snap.reset();
        assertEquals(0, snap.threatCount);
        assertEquals(0, snap.valueCount);
        assertEquals(0, snap.defenseCount);
        assertEquals(0, snap.mobileCount);
        assertTrue(snap.threatX.length <= 64);
        assertTrue(snap.valueX.length <= 64);
        assertTrue(snap.defenseX.length <= 32);
        assertTrue(snap.mobileX.length <= 64);
    }

    @Test
    void resetBackDynamicLayersPreservesTerrainAndBreachCosts(){
        TacticalFieldGrid grid = createOpenGrid(10, 10, TacticalDomain.PASS_GROUND | TacticalDomain.PASS_AIR);
        grid.stampBackFriendlyDefenseCircle(grid.cellToWorldX(2), grid.cellToWorldY(2), 64f, 100f);
        grid.commitBackBuffer();
        float committedDefense = grid.getFriendlyDefense(2, 2);
        assertTrue(committedDefense > 50f);

        // Start a new cycle, write terrain + wall breach cost + dynamic threat into back buffers
        grid.beginBackBufferWrite(true, false);
        grid.setBackCellFlags(4, 4, TacticalDomain.PASS_AIR); // ground blocked
        grid.addBackBreachWall(5, 5, 77f);
        grid.stampBackThreatCircle(grid.cellToWorldX(6), grid.cellToWorldY(6), 64f, 180f, 90f, true, true);
        grid.addBackTargetValue(grid.cellToWorldX(6), grid.cellToWorldY(6), 120f);
        grid.stampBackMobileThreatCircle(grid.cellToWorldX(6), grid.cellToWorldY(6), 64f, 40f, 40f);

        // Reset dynamic layers while preserving committed friendly defense and back terrain
        grid.resetBackDynamicLayers(true);
        grid.commitBackBuffer();

        // Terrain flags and breach cost survived the reset
        assertFalse(grid.canPass(TacticalDomain.GROUND, 4, 4));
        assertTrue(grid.canPass(TacticalDomain.AIR, 4, 4));
        assertEquals(77f, grid.getBreachCost(5, 5), 1e-4f);
        assertTrue(grid.hasHostileWall(5, 5));

        // Dynamic layers were cleanly zeroed, while friendlyDefense was restored from front
        assertEquals(0f, grid.getGroundThreat(6, 6), 1e-5f);
        assertEquals(0f, grid.getAirThreat(6, 6), 1e-5f);
        assertEquals(0f, grid.getMobileHostileThreat(6, 6), 1e-5f);
        assertEquals(0f, grid.getTargetValue(6, 6), 1e-5f);
        assertEquals(committedDefense, grid.getFriendlyDefense(2, 2), 1e-4f);
    }

    @Test
    void asyncPathSolveMatchesSyncAndRespectsCancel(){
        TacticalFieldGrid grid = createOpenGrid(20, 20, TacticalDomain.PASS_GROUND | TacticalDomain.PASS_AIR);
        // Place high threat in center to force a real detour
        grid.stampBackThreatCircle(grid.cellToWorldX(10), grid.cellToWorldY(10), 128f, 350f, 0f, true, false);
        grid.commitBackBuffer();

        float sx = grid.cellToWorldX(2), sy = grid.cellToWorldY(10);
        float gx = grid.cellToWorldX(18), gy = grid.cellToWorldY(10);

        TacticalPathSolver syncSolver = new TacticalPathSolver();
        TacticalPathResult syncRes = new TacticalPathResult();
        final int[] syncCbCount = {0};
        syncSolver.submitRequest(7, TacticalDomain.GROUND, sx, sy, gx, gy, 2.5f, 1.0f, 1.0f, syncRes,
            (sid, res) -> syncCbCount[0]++);
        assertTrue(syncSolver.processOneRequest(grid));
        assertEquals(1, syncCbCount[0]);
        assertTrue(syncRes.reachedGoal);
        assertTrue(syncRes.length >= 2);

        // Run identical request through async stage -> worker run -> main commit
        TacticalPathSolver asyncSolver = new TacticalPathSolver();
        TacticalPathResult asyncRes = new TacticalPathResult();
        asyncRes.length = 99; // sentinel proving targetResult is NOT mutated until commit
        final int[] asyncCbCount = {0};
        final int[] asyncCbSquad = {-1};
        asyncSolver.submitRequest(7, TacticalDomain.GROUND, sx, sy, gx, gy, 2.5f, 1.0f, 1.0f, asyncRes,
            (sid, res) -> {
                asyncCbCount[0]++;
                asyncCbSquad[0] = sid;
            });

        assertTrue(asyncSolver.prepareAsyncRequest(grid));
        assertTrue(asyncSolver.isAsyncInFlight());
        assertFalse(asyncSolver.hasPendingRequest());

        asyncSolver.runAsyncRequest();
        // Before commit, squad's live result and callback MUST remain untouched!
        assertEquals(99, asyncRes.length);
        assertEquals(0, asyncCbCount[0]);

        assertTrue(asyncSolver.commitAsyncResult(grid));
        assertFalse(asyncSolver.isAsyncInFlight());
        assertEquals(1, asyncCbCount[0]);
        assertEquals(7, asyncCbSquad[0]);
        assertEquals(syncRes.reachedGoal, asyncRes.reachedGoal);
        assertEquals(syncRes.length, asyncRes.length);
        assertEquals(syncRes.expandedNodes, asyncRes.expandedNodes);
        assertEquals(syncRes.totalCost, asyncRes.totalCost, 1e-4f);
        for(int i = 0; i < syncRes.length; i++){
            assertEquals(syncRes.worldX[i], asyncRes.worldX[i], 1e-4f);
            assertEquals(syncRes.worldY[i], asyncRes.worldY[i], 1e-4f);
            assertEquals(syncRes.requiresBreach[i], asyncRes.requiresBreach[i]);
        }

        // Cancel while in-flight must suppress copy & callback
        TacticalPathResult canceledRes = new TacticalPathResult();
        canceledRes.length = 42;
        final int[] cancelCb = {0};
        asyncSolver.submitRequest(11, TacticalDomain.GROUND, sx, sy, gx, gy, 1f, 0f, 0f, canceledRes,
            (sid, res) -> cancelCb[0]++);
        assertTrue(asyncSolver.prepareAsyncRequest(grid));
        asyncSolver.runAsyncRequest();
        asyncSolver.cancelRequest(11);
        assertFalse(asyncSolver.commitAsyncResult(grid));
        assertEquals(42, canceledRes.length);
        assertEquals(0, cancelCb[0]);
        assertFalse(asyncSolver.isAsyncInFlight());
    }

    @Test
    void abortAsyncAndRequeuePreservesFifoHeadDeduplicatesAndFallbackWorks(){
        TacticalFieldGrid grid = createOpenGrid(16, 16, TacticalDomain.PASS_GROUND | TacticalDomain.PASS_AIR);
        grid.commitBackBuffer();

        TacticalPathSolver solver = new TacticalPathSolver();
        final int[] order = new int[3];
        final int[] orderIdx = {0};
        PathCallback recorder = (sid, res) -> order[orderIdx[0]++] = sid;

        TacticalPathResult r1 = new TacticalPathResult();
        TacticalPathResult r2 = new TacticalPathResult();
        TacticalPathResult r3 = new TacticalPathResult();

        solver.submitRequest(10, TacticalDomain.GROUND, 32f, 32f, 400f, 400f, 1f, 0f, 0f, r1, recorder);
        solver.submitRequest(20, TacticalDomain.GROUND, 32f, 32f, 400f, 300f, 1f, 0f, 0f, r2, recorder);
        solver.submitRequest(30, TacticalDomain.GROUND, 32f, 32f, 400f, 200f, 1f, 0f, 0f, r3, recorder);

        // Stage squad 10, then simulate non-destructive drain (e.g. pause / autosave)
        assertTrue(solver.prepareAsyncRequest(grid));
        assertEquals(2, solver.getPendingCount());
        solver.abortAsyncAndRequeue();
        assertFalse(solver.isAsyncInFlight());
        assertEquals(3, solver.getPendingCount());

        // Processing synchronously must execute 10 -> 20 -> 30 in original FIFO order
        assertTrue(solver.processOneRequest(grid));
        assertTrue(solver.processOneRequest(grid));
        assertTrue(solver.processOneRequest(grid));
        assertArrayEquals(new int[]{10, 20, 30}, order);

        // Deduplication on requeue: if squad 50 was re-submitted while in-flight, newer request wins
        final int[] dedupCb = {0};
        TacticalPathResult oldRes = new TacticalPathResult();
        TacticalPathResult newRes = new TacticalPathResult();
        solver.submitRequest(50, TacticalDomain.GROUND, 32f, 32f, 200f, 200f, 1f, 0f, 0f, oldRes,
            (sid, res) -> dedupCb[0] += 1);
        assertTrue(solver.prepareAsyncRequest(grid));
        solver.submitRequest(50, TacticalDomain.GROUND, 32f, 32f, 400f, 400f, 1f, 0f, 0f, newRes,
            (sid, res) -> dedupCb[0] += 100);
        solver.abortAsyncAndRequeue();
        assertEquals(1, solver.getPendingCount());
        assertTrue(solver.processOneRequest(grid));
        assertEquals(100, dedupCb[0]);
        assertTrue(newRes.reachedGoal);

        // Worker failure fallback: commitAsyncResult when runAsyncRequest never finished still solves synchronously
        final int[] fallbackCb = {0};
        TacticalPathResult fbRes = new TacticalPathResult();
        solver.submitRequest(60, TacticalDomain.GROUND, 32f, 32f, 380f, 380f, 1f, 0f, 0f, fbRes,
            (sid, res) -> fallbackCb[0]++);
        assertTrue(solver.prepareAsyncRequest(grid));
        // Deliberately skip solver.runAsyncRequest() to simulate worker throw / abort before completion
        assertTrue(solver.commitAsyncResult(grid));
        assertEquals(1, fallbackCb[0]);
        assertTrue(fbRes.reachedGoal);
        assertTrue(fbRes.length >= 1);
    }

    @Test
    void renderOverlapExecutorRunsScanAndPathConcurrentlyWithoutRace(){
        TacticalFieldGrid grid = createOpenGrid(24, 24, TacticalDomain.PASS_GROUND | TacticalDomain.PASS_AIR);
        grid.commitBackBuffer();

        TacticalAsyncScanSnapshot snapshot = new TacticalAsyncScanSnapshot();
        TacticalPathSolver solver = new TacticalPathSolver();
        ParallelExecutorEngine engine = new ParallelExecutorEngine(null);
        engine.configureExplicit(ParallelConfigPolicy.MODE_STANDARD, 2, 1);

        try{
            final int[] completedCallbacks = {0};
            final TacticalPathResult squadPath = new TacticalPathResult();

            for(int frame = 0; frame < 25; frame++){
                final int f = frame;
                // 1. Main thread prepares back buffer & captures snapshot + stages A* request
                grid.beginBackBufferWrite(true, false);
                snapshot.beginCapture((f & 1) == 0);
                float turretX = grid.cellToWorldX(6 + (f % 10));
                float turretY = grid.cellToWorldY(12);
                snapshot.addThreat(turretX, turretY, 96f, 220f + f * 5f, 80f, true, false);
                snapshot.addTargetValue(grid.cellToWorldX(20), grid.cellToWorldY(12), TacticalFieldGrid.VALUE_CORE);
                snapshot.addFriendlyDefense(grid.cellToWorldX(3), grid.cellToWorldY(12), 80f, 90f);
                snapshot.addMobileThreat(grid.cellToWorldX(10), grid.cellToWorldY(8), 64f, 50f, 20f);

                solver.submitRequest(
                    100 + f,
                    TacticalDomain.GROUND,
                    grid.cellToWorldX(2), grid.cellToWorldY(12),
                    grid.cellToWorldX(21), grid.cellToWorldY(12),
                    2.0f, 1.0f, 1.0f,
                    squadPath,
                    (sid, res) -> completedCallbacks[0]++
                );
                assertTrue(solver.prepareAsyncRequest(grid));

                // 2. Dispatch combined Render-Overlap task (rasterize back* + solve A* on front*)
                final boolean[] rasterOk = {false};
                assertTrue(engine.submitOverlapTask(ParallelConfigPolicy.SUBSYSTEM_TACTICAL_AI, () -> {
                    rasterOk[0] = snapshot.rasterizeIntoBackBuffer(grid);
                    solver.runAsyncRequest();
                }));

                // 3. Simulate concurrent main-thread Renderer / TacticalAIDebugRenderer reading front*
                float readSum = 0f;
                for(int cx = 0; cx < 24; cx++){
                    readSum += grid.getGroundThreat(cx, 12) + grid.getFriendlyDefense(cx, 12);
                }
                assertTrue(readSum >= 0f);

                // 4. Frame boundary wait + main-thread commit
                engine.awaitOverlapWave();
                assertTrue(rasterOk[0]);
                grid.commitPreparedBackBuffer();
                assertTrue(solver.commitAsyncResult(grid));

                assertEquals(f + 2, grid.getRevision());
                assertTrue(grid.getGroundThreat(6 + (f % 10), 12) > 180f);
                assertTrue(squadPath.reachedGoal);
                assertTrue(squadPath.length >= (f == 0 ? 1 : 2));
            }

            assertEquals(25, completedCallbacks[0]);
            assertFalse(engine.isSubsystemTripped(ParallelConfigPolicy.SUBSYSTEM_TACTICAL_AI));
        }finally{
            engine.shutdown();
        }
    }

    @Test
    void resubmittingSameSquadWhileInFlightSupersedesStaleAsyncSolve(){
        TacticalFieldGrid grid = createOpenGrid(16, 16, TacticalDomain.PASS_GROUND | TacticalDomain.PASS_AIR);
        grid.commitBackBuffer();

        TacticalPathSolver solver = new TacticalPathSolver();
        TacticalPathResult staleRes = new TacticalPathResult();
        staleRes.length = 77;
        TacticalPathResult freshRes = new TacticalPathResult();
        final int[] staleCallbacks = {0};
        final int[] freshCallbacks = {0};

        solver.submitRequest(42, TacticalDomain.GROUND, 32f, 32f, 200f, 200f, 1f, 0f, 0f, staleRes,
            (sid, res) -> staleCallbacks[0]++);
        assertTrue(solver.prepareAsyncRequest(grid));
        solver.runAsyncRequest();

        // Submit a newer request for squad 42 while the previous solve is still in-flight
        solver.submitRequest(42, TacticalDomain.GROUND, 32f, 32f, 420f, 420f, 1f, 0f, 0f, freshRes,
            (sid, res) -> freshCallbacks[0]++);

        // Committing the superseded in-flight solve must NOT mutate staleRes or invoke stale callback
        assertFalse(solver.commitAsyncResult(grid));
        assertEquals(77, staleRes.length);
        assertEquals(0, staleCallbacks[0]);

        // The newer queued request must still be intact and solve cleanly
        assertEquals(1, solver.getPendingCount());
        assertTrue(solver.processOneRequest(grid));
        assertEquals(1, freshCallbacks[0]);
        assertTrue(freshRes.reachedGoal);
    }

    @Test
    void snapshotFiltersNonFiniteAndNonPositiveEntriesWithoutPoisoningGrid(){
        TacticalFieldGrid grid = createOpenGrid(12, 12, TacticalDomain.PASS_GROUND | TacticalDomain.PASS_AIR);
        TacticalAsyncScanSnapshot snap = new TacticalAsyncScanSnapshot();
        snap.beginCapture(true);

        snap.addThreat(Float.NaN, 64f, 64f, 100f, 50f, true, false);
        snap.addThreat(64f, Float.POSITIVE_INFINITY, 64f, 100f, 50f, false, false);
        snap.addThreat(64f, 64f, Float.POSITIVE_INFINITY, 100f, 50f, false, false);
        snap.addThreat(64f, 64f, 64f, 0f, -5f, true, true);
        snap.addTargetValue(64f, 64f, Float.NaN);
        snap.addTargetValue(64f, 64f, -10f);
        snap.addFriendlyDefense(64f, 64f, Float.NEGATIVE_INFINITY, 50f);
        snap.addMobileThreat(64f, 64f, 64f, Float.NaN, 10f);
        assertEquals(0, snap.threatCount);
        assertEquals(0, snap.valueCount);
        assertEquals(0, snap.defenseCount);
        assertEquals(0, snap.mobileCount);

        // Valid entry with negative range clamps range safely to 0 and rasterizes cleanly
        snap.addThreat(grid.cellToWorldX(5), grid.cellToWorldY(5), -20f, 120f, 0f, false, false);
        assertEquals(1, snap.threatCount);
        assertTrue(snap.rasterizeIntoBackBuffer(grid));
        grid.commitPreparedBackBuffer();

        float threat = grid.getGroundThreat(5, 5);
        assertFalse(Float.isNaN(threat));
        assertFalse(Float.isInfinite(threat));
        assertTrue(threat > 80f);
    }
}
