package mindustry.core.parallel;

import mindustry.core.LogicOptimizationPolicy;
import mindustry.core.LogicOptimizationPolicy.AsyncWriteThroughBuffer;
import mindustry.core.LogicOptimizationPolicy.CoarsePresenceGrid;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure-JVM tests for Phase 3: zero-GC SoA world snapshot, CoarsePresenceGrid unit/building
 * double-buffered async staging, AsyncWriteThroughBuffer replay & overflow handling, and
 * end-to-end Render-Overlap worker execution via ParallelExecutorEngine.
 */
public class ParallelCoarseGridAsyncTests{

    @Test
    public void snapshotDataGrowsCapturesAndShrinksOnReset(){
        ParallelWorldSnapshotData data = new ParallelWorldSnapshotData();
        data.beginFrame(256, 256, 42L);
        assertEquals(256, data.worldTilesW);
        assertEquals(256, data.worldTilesH);
        assertEquals(42L, data.updateId);
        assertEquals(0, data.unitCount);
        assertEquals(0, data.buildingCount);

        for(int i = 0; i < 4200; i++){
            byte flags = (i & 1) == 0 ? ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED : 0;
            data.addUnit(i + 1, (i % 5) + 1, i * 2f, i * 1.5f, 12f, 100f, 100f, flags);
        }
        data.hasUnits = true;

        for(int i = 0; i < 16500; i++){
            byte flags = (i % 3) == 0 ? ParallelWorldSnapshotData.FLAG_BUILD_DAMAGED : 0;
            data.addBuilding(i + 10, (i % 4) + 1, i % 256, (i / 256) % 256, (i % 256) * 8f, ((i / 256) % 256) * 8f, 50f, 100f, flags);
        }
        data.hasBuildings = true;

        assertEquals(4200, data.unitCount);
        assertEquals(16500, data.buildingCount);
        assertTrue(data.unitIds.length >= 4200);
        assertTrue(data.buildingIds.length >= 16500);
        assertEquals(ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED, data.unitFlags[0]);
        assertEquals(0, data.unitFlags[1]);
        assertEquals(ParallelWorldSnapshotData.FLAG_BUILD_DAMAGED, data.buildingFlags[0]);

        data.reset();
        assertEquals(0, data.unitCount);
        assertEquals(0, data.buildingCount);
        assertFalse(data.hasUnits);
        assertFalse(data.hasBuildings);
        assertTrue(data.unitIds.length <= 256, "Oversized unit snapshot buffer must shrink on reset");
        assertTrue(data.buildingIds.length <= 512, "Oversized building snapshot buffer must shrink on reset");
    }

    @Test
    public void asyncUnitAndBuildingStagingMatchesSyncEquivalence(){
        CoarsePresenceGrid syncGrid = new CoarsePresenceGrid();
        CoarsePresenceGrid asyncGrid = new CoarsePresenceGrid();
        syncGrid.resize(160, 160);
        asyncGrid.resize(160, 160);

        ParallelWorldSnapshotData snap = new ParallelWorldSnapshotData();
        snap.beginFrame(160, 160, 1L);

        // Ground enemy (team 2), air enemy (team 2), high-ID enemy (team 70), derelict (team 0), ally (team 1).
        snap.addUnit(1, 2, 200f, 220f, 10f, 100f, 100f, ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED);
        snap.addUnit(2, 2, 820f, 840f, 10f, 100f, 100f, (byte)0);
        snap.addUnit(3, 70, 1100f, 120f, 10f, 100f, 100f, ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED);
        snap.addUnit(4, 0, 500f, 500f, 10f, 100f, 100f, ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED);
        snap.addUnit(5, 1, 500f, 500f, 10f, 100f, 100f, ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED);
        snap.hasUnits = true;

        // Healthy ally building, damaged ally building, hostile building, high-ID damaged building.
        snap.addBuilding(10, 1, 20, 20, 160f, 160f, 100f, 100f, (byte)0);
        snap.addBuilding(11, 1, 70, 70, 560f, 560f, 40f, 100f, ParallelWorldSnapshotData.FLAG_BUILD_DAMAGED);
        snap.addBuilding(12, 2, 130, 130, 1040f, 1040f, 100f, 100f, (byte)0);
        snap.addBuilding(13, 80, 10, 130, 80f, 1040f, 20f, 100f, ParallelWorldSnapshotData.FLAG_BUILD_DAMAGED);
        snap.hasBuildings = true;

        // Build sync reference grid.
        syncGrid.clearAll();
        for(int i = 0; i < snap.unitCount; i++){
            boolean grounded = (snap.unitFlags[i] & ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED) != 0;
            syncGrid.markUnit(snap.unitTeams[i], snap.unitX[i], snap.unitY[i], grounded);
        }
        syncGrid.setUnitDataReady(true);
        for(int i = 0; i < snap.buildingCount; i++){
            boolean damaged = (snap.buildingFlags[i] & ParallelWorldSnapshotData.FLAG_BUILD_DAMAGED) != 0;
            syncGrid.markBuilding(snap.buildingTeams[i], snap.buildingTileX[i], snap.buildingTileY[i], damaged);
        }
        syncGrid.setBuildingDataReady(true);

        // Seed asyncGrid with empty live data and verify staging does NOT leak before commit.
        asyncGrid.setUnitDataReady(true);
        asyncGrid.setBuildingDataReady(true);
        assertTrue(asyncGrid.buildAsyncUnitStaging(
            snap.unitTeams, snap.unitX, snap.unitY, snap.unitFlags, snap.unitCount,
            ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED
        ));
        assertTrue(asyncGrid.buildAsyncBuildingStaging(
            snap.buildingTeams, snap.buildingTileX, snap.buildingTileY, snap.buildingFlags, snap.buildingCount,
            ParallelWorldSnapshotData.FLAG_BUILD_DAMAGED
        ));

        // Before commit, live buffer still reflects old empty state.
        assertFalse(asyncGrid.hasPotentialHostile(1, 0, 200f, 220f, 80f, true, true, true));
        assertFalse(asyncGrid.hasDamagedTeamBuilding(1, 560f, 560f, 40f));

        // After commit, every query must match syncGrid identically.
        asyncGrid.commitAsyncUnitStaging();
        asyncGrid.commitAsyncBuildingStaging();

        for(int gx = 0; gx < 160; gx += 12){
            for(int gy = 0; gy < 160; gy += 12){
                float wx = gx * 8f;
                float wy = gy * 8f;
                assertEquals(
                    syncGrid.hasPotentialHostile(1, 0, wx, wy, 96f, true, false, false),
                    asyncGrid.hasPotentialHostile(1, 0, wx, wy, 96f, true, false, false)
                );
                assertEquals(
                    syncGrid.hasPotentialHostile(1, 0, wx, wy, 96f, false, true, false),
                    asyncGrid.hasPotentialHostile(1, 0, wx, wy, 96f, false, true, false)
                );
                assertEquals(
                    syncGrid.hasPotentialHostile(1, 0, wx, wy, 96f, false, false, true),
                    asyncGrid.hasPotentialHostile(1, 0, wx, wy, 96f, false, false, true)
                );
                assertEquals(
                    syncGrid.hasDamagedTeamBuilding(1, wx, wy, 64f),
                    asyncGrid.hasDamagedTeamBuilding(1, wx, wy, 64f)
                );
                assertEquals(
                    syncGrid.hasDamagedTeamBuilding(80, wx, wy, 64f),
                    asyncGrid.hasDamagedTeamBuilding(80, wx, wy, 64f)
                );
            }
        }
    }

    @Test
    public void writeThroughBufferPreservesInFlightMutationsAndDetectsOverflow(){
        CoarsePresenceGrid grid = new CoarsePresenceGrid();
        grid.resize(128, 128);
        grid.setUnitDataReady(true);
        grid.setBuildingDataReady(true);

        // Worker builds empty staging from snapshot taken BEFORE new enemy spawned & ally took damage.
        assertTrue(grid.buildAsyncUnitStaging(new short[0], new float[0], new float[0], new byte[0], 0, ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED));
        assertTrue(grid.buildAsyncBuildingStaging(new short[0], new short[0], new short[0], new byte[0], 0, ParallelWorldSnapshotData.FLAG_BUILD_DAMAGED));

        AsyncWriteThroughBuffer wt = new AsyncWriteThroughBuffer();
        wt.recordUnit(2, 400f, 400f, true);
        wt.recordBuilding(1, 30, 30, true);
        assertFalse(wt.isUnitOverflow());
        assertFalse(wt.isBuildingOverflow());

        // Commit empty worker output, then immediately replay write-through log.
        grid.commitAsyncUnitStaging();
        assertFalse(wt.replayUnits(grid));
        grid.commitAsyncBuildingStaging();
        assertFalse(wt.replayBuildings(grid));

        // Newly spawned unit and damaged building must survive the swap without false negatives!
        assertTrue(grid.hasPotentialHostile(1, 0, 400f, 400f, 40f, true, false, false));
        assertTrue(grid.hasDamagedTeamBuilding(1, 30 * 8f, 30 * 8f, 40f));

        // Test overflow detection and dirty-during-async flag.
        for(int i = 0; i < AsyncWriteThroughBuffer.UNIT_CAPACITY + 5; i++){
            wt.recordUnit(2, 64f, 64f, false);
        }
        assertTrue(wt.isUnitOverflow());
        assertTrue(wt.replayUnits(grid));
        assertEquals(0, wt.getUnitCount());
        assertFalse(wt.isUnitOverflow());

        wt.markBuildingDirtyDuringAsync();
        assertTrue(wt.isBuildingDirtyDuringAsync());
        assertTrue(wt.replayBuildings(grid));
        assertFalse(wt.isBuildingDirtyDuringAsync());
    }

    @Test
    public void renderOverlapExecutorEndToEndRebuildIsRaceFree(){
        ParallelExecutorEngine engine = new ParallelExecutorEngine(null);
        engine.configureExplicit(ParallelConfigPolicy.MODE_STANDARD, 2, 1);
        try{
            final CoarsePresenceGrid grid = new CoarsePresenceGrid();
            grid.resize(192, 192);
            grid.setUnitDataReady(true);
            grid.setBuildingDataReady(true);

            final ParallelWorldSnapshotData snap = new ParallelWorldSnapshotData();
            final boolean[] doneFlags = new boolean[2];

            for(int frame = 0; frame < 30; frame++){
                snap.beginFrame(192, 192, frame);
                float unitPos = 100f + (frame % 10) * 120f;
                int buildTile = 10 + (frame % 10) * 15;
                snap.addUnit(frame + 1, 2, unitPos, unitPos, 10f, 100f, 100f, ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED);
                snap.hasUnits = true;
                snap.addBuilding(frame + 100, 1, buildTile, buildTile, buildTile * 8f, buildTile * 8f, 30f, 100f, ParallelWorldSnapshotData.FLAG_BUILD_DAMAGED);
                snap.hasBuildings = true;

                doneFlags[0] = false;
                doneFlags[1] = false;

                boolean submitted = engine.submitOverlapTask(ParallelConfigPolicy.SUBSYSTEM_COARSE_GRID, new Runnable(){
                    @Override
                    public void run(){
                        doneFlags[0] = grid.buildAsyncUnitStaging(
                            snap.unitTeams, snap.unitX, snap.unitY, snap.unitFlags, snap.unitCount,
                            ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED
                        );
                        doneFlags[1] = grid.buildAsyncBuildingStaging(
                            snap.buildingTeams, snap.buildingTileX, snap.buildingTileY, snap.buildingFlags, snap.buildingCount,
                            ParallelWorldSnapshotData.FLAG_BUILD_DAMAGED
                        );
                    }
                });
                assertTrue(submitted, "Overlap task should submit in STANDARD mode");

                // Simulate main-thread queries running concurrently with worker writing next* arrays.
                grid.hasPotentialHostile(1, 0, 500f, 500f, 160f, true, true, true);
                grid.hasDamagedTeamBuilding(1, 500f, 500f, 160f);

                // Frame boundary barrier before commit.
                engine.awaitOverlapWave();
                assertTrue(doneFlags[0]);
                assertTrue(doneFlags[1]);

                grid.commitAsyncUnitStaging();
                grid.commitAsyncBuildingStaging();

                assertTrue(grid.hasPotentialHostile(1, 0, unitPos, unitPos, 32f, true, false, false));
                assertTrue(grid.hasDamagedTeamBuilding(1, buildTile * 8f, buildTile * 8f, 32f));
            }
        }finally{
            engine.shutdown();
        }
    }

    @Test
    public void syncUnitDoubleBufferingSupportsWriteThroughAndCancel(){
        CoarsePresenceGrid grid = new CoarsePresenceGrid();
        grid.resize(64, 64);
        grid.setUnitDataReady(true);

        grid.beginUnitRebuild();
        assertTrue(grid.isStagingUnitActive());
        grid.markStagingUnit(2, 100f, 100f, true);
        // Live markUnit writes through to staging while stagingUnitActive is true.
        grid.markUnit(2, 400f, 400f, false);

        grid.commitUnitRebuild();
        assertFalse(grid.isStagingUnitActive());
        assertTrue(grid.hasPotentialHostile(1, 0, 100f, 100f, 32f, true, false, false));
        assertTrue(grid.hasPotentialHostile(1, 0, 400f, 400f, 32f, false, true, false));

        grid.beginUnitRebuild();
        assertTrue(grid.isStagingUnitActive());
        grid.cancelUnitRebuild();
        assertFalse(grid.isStagingUnitActive());
    }

    @Test
    public void overflowSkipsStaleCommitToPreventFalseNegatives(){
        CoarsePresenceGrid grid = new CoarsePresenceGrid();
        grid.resize(128, 128);
        grid.setUnitDataReady(true);
        grid.setBuildingDataReady(true);

        // Worker builds an empty staging buffer from a pre-wave snapshot.
        assertTrue(grid.buildAsyncUnitStaging(
            new short[0], new float[0], new float[0], new byte[0], 0,
            ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED
        ));
        assertTrue(grid.buildAsyncBuildingStaging(
            new short[0], new short[0], new short[0], new byte[0], 0,
            ParallelWorldSnapshotData.FLAG_BUILD_DAMAGED
        ));

        // Simulate >128 units spawned in runWave() + >128 buildings damaged during overlap window:
        // live buffer receives every mark, while write-through buffer overflows after capacity 128.
        AsyncWriteThroughBuffer wt = new AsyncWriteThroughBuffer();
        for(int i = 0; i < AsyncWriteThroughBuffer.UNIT_CAPACITY + 20; i++){
            float pos = (i == AsyncWriteThroughBuffer.UNIT_CAPACITY + 19) ? 900f : 64f;
            grid.markUnit(2, pos, pos, true);
            wt.recordUnit(2, pos, pos, true);
        }
        for(int i = 0; i < AsyncWriteThroughBuffer.BUILDING_CAPACITY + 20; i++){
            int tile = (i == AsyncWriteThroughBuffer.BUILDING_CAPACITY + 19) ? 110 : 8;
            grid.markBuildingDamaged(1, tile, tile);
            wt.recordBuilding(1, tile, tile, true);
        }

        assertTrue(wt.isUnitOverflow());
        assertTrue(wt.isBuildingOverflow());

        // LogicOptimizer.commitCompletedAsyncRebuilds checks overflow BEFORE committing:
        // when overflow is true, skip commitAsync*Staging() and clear the log so live buffer stays intact.
        if(!wt.isUnitOverflow()){
            grid.commitAsyncUnitStaging();
            wt.replayUnits(grid);
        }else{
            wt.clearUnits();
        }
        if(!wt.isBuildingOverflow()){
            grid.commitAsyncBuildingStaging();
            wt.replayBuildings(grid);
        }else{
            wt.clearBuildings();
        }

        // Entity #148 (beyond capacity 128) MUST remain visible on the live grid with zero false negatives!
        assertTrue(grid.hasPotentialHostile(1, 0, 900f, 900f, 32f, true, false, false));
        assertTrue(grid.hasDamagedTeamBuilding(1, 110 * 8f, 110 * 8f, 32f));
        assertFalse(wt.isUnitOverflow());
        assertFalse(wt.isBuildingOverflow());
    }
}
