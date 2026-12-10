package mindustry.core.parallel;

import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure-Java deterministic parity, hitbox-boundary, negative-cache, and multi-thread tests
 * for {@link ParallelTargetSolverCore}.
 */
public class ParallelTargetSolverTests{

    private static final int TEAM_DERELICT = 0;
    private static final int TEAM_SHARDED = 1;
    private static final int TEAM_CRUX = 2;
    private static final int TEAM_MALIS = 3;

    @Test
    void allEightSortModesMatchBruteForceAcrossRandomMultiCellMap(){
        Random rng = new Random(20260601L);
        ParallelWorldSnapshotData snap = new ParallelWorldSnapshotData();
        snap.beginFrame(160, 160, 100L, TEAM_DERELICT, false);
        snap.hasUnits = true;
        snap.hasBuildings = true;

        float worldSize = 160f * 8f; // 1280 world units (5x5 cells of 256)
        float[] priorities = {-1f, 0f, 0f, 1f, 2f};

        for(int i = 0; i < 300; i++){
            int id = 10000 + rng.nextInt(90000) + i * 7;
            int team = rng.nextInt(4); // 0=derelict, 1..3 active teams
            float x = rng.nextFloat() * worldSize;
            float y = rng.nextFloat() * worldSize;
            float hitSize = 8f + rng.nextInt(6) * 8f; // 8..48
            float maxHp = 100f + rng.nextInt(20) * 150f;
            boolean damaged = rng.nextInt(3) == 0;
            float hp = damaged ? maxHp * 0.5f : maxHp;
            float prio = priorities[rng.nextInt(priorities.length)];
            float armor = rng.nextInt(15);
            float shield = rng.nextInt(4) == 0 ? rng.nextInt(500) : 0f;

            byte flags = 0;
            boolean grounded = rng.nextBoolean();
            if(grounded) flags |= ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED;
            if(rng.nextInt(10) != 0) flags |= ParallelWorldSnapshotData.FLAG_UNIT_TARGETABLE_GROUND;
            if(rng.nextInt(10) != 0) flags |= ParallelWorldSnapshotData.FLAG_UNIT_TARGETABLE_AIR;
            if(rng.nextInt(8) == 0) flags |= ParallelWorldSnapshotData.FLAG_UNIT_TIMED_KILL;
            if(damaged) flags |= ParallelWorldSnapshotData.FLAG_UNIT_DAMAGED;

            snap.addUnit(id, team, x, y, hitSize, hp, maxHp, prio, armor, shield, flags);
        }

        for(int i = 0; i < 150; i++){
            int id = 500000 + rng.nextInt(90000) + i * 11;
            int team = rng.nextInt(4);
            int tx = rng.nextInt(160);
            int ty = rng.nextInt(160);
            float x = tx * 8f + 4f;
            float y = ty * 8f + 4f;
            float hitSize = (1 + rng.nextInt(5)) * 8f; // 8..40
            float maxHp = 200f + rng.nextInt(10) * 200f;
            boolean damaged = rng.nextInt(3) == 0;
            float hp = damaged ? maxHp * 0.6f : maxHp;
            float prio = rng.nextInt(5);

            byte flags = 0;
            if(damaged) flags |= ParallelWorldSnapshotData.FLAG_BUILD_DAMAGED;
            if(rng.nextInt(10) != 0) flags |= ParallelWorldSnapshotData.FLAG_BUILD_TARGETABLE;
            if(rng.nextInt(6) == 0) flags |= ParallelWorldSnapshotData.FLAG_BUILD_UNDER_BULLETS;

            snap.addBuilding(id, team, tx, ty, x, y, hitSize, hp, maxHp, prio, flags);
        }

        ParallelTargetSolverCore solver = new ParallelTargetSolverCore();
        solver.beginQueries();
        byte[] allSorts = {
            ParallelTargetSolverCore.SORT_CLOSEST,
            ParallelTargetSolverCore.SORT_FARTHEST,
            ParallelTargetSolverCore.SORT_STRONGEST,
            ParallelTargetSolverCore.SORT_WEAKEST,
            ParallelTargetSolverCore.SORT_MOST_ARMOR,
            ParallelTargetSolverCore.SORT_LEAST_ARMOR,
            ParallelTargetSolverCore.SORT_MOST_SHIELD,
            ParallelTargetSolverCore.SORT_LEAST_SHIELD
        };

        for(int q = 0; q < 80; q++){
            int selfIdx = q % snap.buildingCount;
            int selfId = snap.buildingIds[selfIdx];
            int team = 1 + (q % 3); // Sharded, Crux, Malis
            float x = rng.nextFloat() * worldSize;
            float y = rng.nextFloat() * worldSize;
            float range = 80f + rng.nextFloat() * 240f;
            float trackRange = (q % 3 == 0) ? range + 60f : range;
            byte sort = allSorts[q % allSorts.length];

            byte qFlags = 0;
            int domainMode = q % 3;
            if(domainMode == 0 || domainMode == 2) qFlags |= ParallelTargetSolverCore.QFLAG_TARGET_AIR;
            if(domainMode == 1 || domainMode == 2) qFlags |= ParallelTargetSolverCore.QFLAG_TARGET_GROUND;
            if(q % 4 != 0) qFlags |= ParallelTargetSolverCore.QFLAG_TARGET_BLOCKS;
            if(q % 5 == 0) qFlags |= ParallelTargetSolverCore.QFLAG_TARGET_UNDER_BLOCKS;
            if(q % 2 == 0) qFlags |= ParallelTargetSolverCore.QFLAG_TARGET_MISSILES;
            if(q % 4 == 1) qFlags |= ParallelTargetSolverCore.QFLAG_CAN_HEAL;

            solver.addQuery(
                selfIdx, selfId, team, x, y, range, trackRange,
                ParallelTargetSolverCore.QUERY_TURRET, sort, qFlags
            );
        }

        solver.buildSpatialIndex(snap);
        solver.solveAll();

        int[] expected = new int[4];
        for(int q = 0; q < solver.queryCount; q++){
            bruteForceTurret(
                snap,
                solver.queryTeam[q],
                solver.querySelfEntityId[q],
                solver.queryX[q],
                solver.queryY[q],
                solver.queryRange[q],
                solver.queryTrackingRange[q],
                solver.querySort[q],
                solver.queryFlags[q],
                expected
            );
            assertEquals((byte)expected[0], solver.resultKind[q], "ResultKind mismatch at query " + q);
            assertEquals(expected[1], solver.resultIndex[q], "ResultIndex mismatch at query " + q);
            assertEquals(expected[2], solver.resultEntityId[q], "ResultEntityId mismatch at query " + q);
            assertEquals((byte)expected[3], solver.resultTier[q], "ResultTier mismatch at query " + q);
        }
    }

    @Test
    void tieBreakingDeterministicallyPicksLowestEntityId(){
        ParallelWorldSnapshotData snap = new ParallelWorldSnapshotData();
        snap.beginFrame(64, 64, 1L, TEAM_DERELICT, false);
        snap.hasUnits = true;
        snap.hasBuildings = true;

        byte uFlags = (byte)(ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED
            | ParallelWorldSnapshotData.FLAG_UNIT_TARGETABLE_GROUND);
        // Same distance (140 units from turret at (256, 256)) placed in 4 different cells, scrambled IDs
        snap.addUnit(300, TEAM_CRUX, 396f, 256f, 12f, 200f, 200f, 1f, 5f, 0f, uFlags);
        snap.addUnit(100, TEAM_CRUX, 116f, 256f, 12f, 200f, 200f, 1f, 5f, 0f, uFlags);
        snap.addUnit(200, TEAM_CRUX, 256f, 396f, 12f, 200f, 200f, 1f, 5f, 0f, uFlags);
        snap.addUnit(150, TEAM_CRUX, 256f, 116f, 12f, 200f, 200f, 1f, 5f, 0f, uFlags);

        // Enemy buildings at identical distance (80 units from (256, 256)), scrambled IDs
        byte bFlags = ParallelWorldSnapshotData.FLAG_BUILD_TARGETABLE;
        snap.addBuilding(900, TEAM_CRUX, 42, 32, 336f, 256f, 16f, 500f, 500f, 2f, bFlags);
        snap.addBuilding(700, TEAM_CRUX, 22, 32, 176f, 256f, 16f, 500f, 500f, 2f, bFlags);
        snap.addBuilding(800, TEAM_CRUX, 32, 42, 256f, 336f, 16f, 500f, 500f, 2f, bFlags);

        ParallelTargetSolverCore solver = new ParallelTargetSolverCore();
        solver.beginQueries();
        byte unitQueryFlags = (byte)(ParallelTargetSolverCore.QFLAG_TARGET_GROUND
            | ParallelTargetSolverCore.QFLAG_TARGET_BLOCKS);
        solver.addQuery(0, 1, TEAM_SHARDED, 256f, 256f, 160f, 160f,
            ParallelTargetSolverCore.QUERY_TURRET, ParallelTargetSolverCore.SORT_CLOSEST, unitQueryFlags);
        // Query with range 90: units at 140 are outside range + NEGATIVE_SAFE_MARGIN (90 + 32 + 6 = 128), buildings at 80-8=72 are in range
        solver.addQuery(0, 1, TEAM_SHARDED, 256f, 256f, 90f, 90f,
            ParallelTargetSolverCore.QUERY_TURRET, ParallelTargetSolverCore.SORT_CLOSEST, unitQueryFlags);

        solver.buildSpatialIndex(snap);
        solver.solveAll();

        assertEquals(ParallelTargetSolverCore.RESULT_UNIT, solver.resultKind[0]);
        assertEquals(100, solver.resultEntityId[0]);

        assertEquals(ParallelTargetSolverCore.RESULT_BUILDING, solver.resultKind[1]);
        assertEquals(700, solver.resultEntityId[1]);
    }

    @Test
    void oversizedBossHitboxAcrossCellBoundaryIsNeverMissed(){
        ParallelWorldSnapshotData snap = new ParallelWorldSnapshotData();
        snap.beginFrame(64, 64, 2L, TEAM_DERELICT, false);
        snap.hasUnits = true;
        snap.hasBuildings = true;

        byte uFlags = (byte)(ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED
            | ParallelWorldSnapshotData.FLAG_UNIT_TARGETABLE_GROUND);
        // Turret at (200, 200), range 50 => range right edge is 250 (cell 0 ends at 256).
        // Boss center is at x = 268 (inside cell 1!), hitSize = 48 (half = 24):
        // distance = 68 < 50 + 24 = 74 => MUST be found!
        snap.addUnit(42, TEAM_CRUX, 268f, 200f, 48f, 5000f, 5000f, 0f, 10f, 0f, uFlags);

        // Large 5x5 building at (266, 400) (cell 1, y cell 1), hitSize = 40 (half = 20).
        // Second turret at (200, 400), range 50 => bdst = 66 - 20 = 46 < 50 => MUST be found!
        snap.addBuilding(77, TEAM_CRUX, 33, 50, 266f, 400f, 40f, 3000f, 3000f, 1f,
            ParallelWorldSnapshotData.FLAG_BUILD_TARGETABLE);

        ParallelTargetSolverCore solver = new ParallelTargetSolverCore();
        solver.beginQueries();
        byte flags = (byte)(ParallelTargetSolverCore.QFLAG_TARGET_GROUND
            | ParallelTargetSolverCore.QFLAG_TARGET_BLOCKS);
        solver.addQuery(0, 1, TEAM_SHARDED, 200f, 200f, 50f, 50f,
            ParallelTargetSolverCore.QUERY_TURRET, ParallelTargetSolverCore.SORT_CLOSEST, flags);
        solver.addQuery(0, 2, TEAM_SHARDED, 200f, 400f, 50f, 50f,
            ParallelTargetSolverCore.QUERY_TURRET, ParallelTargetSolverCore.SORT_CLOSEST, flags);

        solver.buildSpatialIndex(snap);
        solver.solveAll();

        assertEquals(ParallelTargetSolverCore.RESULT_UNIT, solver.resultKind[0]);
        assertEquals(42, solver.resultEntityId[0]);

        assertEquals(ParallelTargetSolverCore.RESULT_BUILDING, solver.resultKind[1]);
        assertEquals(77, solver.resultEntityId[1]);
    }

    @Test
    void derelictTeamAndCoreCaptureRuleMatchesVanilla(){
        byte uFlags = (byte)(ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED
            | ParallelWorldSnapshotData.FLAG_UNIT_TARGETABLE_GROUND);
        byte bFlags = ParallelWorldSnapshotData.FLAG_BUILD_TARGETABLE;
        byte qFlags = (byte)(ParallelTargetSolverCore.QFLAG_TARGET_GROUND
            | ParallelTargetSolverCore.QFLAG_TARGET_BLOCKS);

        // Case 1: coreCapture == false => ignore both derelict unit and derelict building
        ParallelWorldSnapshotData snapOff = new ParallelWorldSnapshotData();
        snapOff.beginFrame(64, 64, 3L, TEAM_DERELICT, false);
        snapOff.hasUnits = true;
        snapOff.hasBuildings = true;
        snapOff.addUnit(10, TEAM_DERELICT, 120f, 100f, 12f, 100f, 100f, 0f, 0f, 0f, uFlags);
        snapOff.addBuilding(20, TEAM_DERELICT, 16, 12, 130f, 100f, 16f, 200f, 200f, 1f, bFlags);

        ParallelTargetSolverCore solver = new ParallelTargetSolverCore();
        solver.beginQueries();
        solver.addQuery(0, 1, TEAM_SHARDED, 100f, 100f, 100f, 100f,
            ParallelTargetSolverCore.QUERY_TURRET, ParallelTargetSolverCore.SORT_CLOSEST, qFlags);
        solver.buildSpatialIndex(snapOff);
        solver.solveAll();
        assertEquals(ParallelTargetSolverCore.RESULT_EMPTY_SAFE, solver.resultKind[0]);

        // Case 2: coreCapture == true => still ignore derelict unit, but target derelict building
        ParallelWorldSnapshotData snapOn = new ParallelWorldSnapshotData();
        snapOn.beginFrame(64, 64, 4L, TEAM_DERELICT, true);
        snapOn.hasUnits = true;
        snapOn.hasBuildings = true;
        snapOn.addUnit(10, TEAM_DERELICT, 120f, 100f, 12f, 100f, 100f, 0f, 0f, 0f, uFlags);
        snapOn.addBuilding(20, TEAM_DERELICT, 16, 12, 130f, 100f, 16f, 200f, 200f, 1f, bFlags);

        solver.beginQueries();
        solver.addQuery(0, 1, TEAM_SHARDED, 100f, 100f, 100f, 100f,
            ParallelTargetSolverCore.QUERY_TURRET, ParallelTargetSolverCore.SORT_CLOSEST, qFlags);
        solver.buildSpatialIndex(snapOn);
        solver.solveAll();
        assertEquals(ParallelTargetSolverCore.RESULT_BUILDING, solver.resultKind[0]);
        assertEquals(20, solver.resultEntityId[0]);
    }

    @Test
    void negativeCacheSafetyMarginSeparatesEmptySafeFromUncertain(){
        byte uFlags = (byte)(ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED
            | ParallelWorldSnapshotData.FLAG_UNIT_TARGETABLE_GROUND);
        byte qFlags = (byte)(ParallelTargetSolverCore.QFLAG_TARGET_GROUND
            | ParallelTargetSolverCore.QFLAG_TARGET_BLOCKS);

        // Enemy inside (range, range + NEGATIVE_SAFE_MARGIN): must emit RESULT_UNCERTAIN
        ParallelWorldSnapshotData snapNear = new ParallelWorldSnapshotData();
        snapNear.beginFrame(128, 128, 5L, TEAM_DERELICT, false);
        snapNear.hasUnits = true;
        // Turret at (400, 400), range 100. Enemy at x=520 (dst=120), hitSize=8 (half=4).
        // 120 >= 104 (out of range), 120 < 100 + 32 + 4 = 136 (inside safety margin)
        snapNear.addUnit(55, TEAM_CRUX, 520f, 400f, 8f, 100f, 100f, 0f, 0f, 0f, uFlags);

        ParallelTargetSolverCore solver = new ParallelTargetSolverCore();
        solver.beginQueries();
        solver.addQuery(0, 1, TEAM_SHARDED, 400f, 400f, 100f, 100f,
            ParallelTargetSolverCore.QUERY_TURRET, ParallelTargetSolverCore.SORT_CLOSEST, qFlags);
        solver.buildSpatialIndex(snapNear);
        solver.solveAll();
        assertEquals(ParallelTargetSolverCore.RESULT_UNCERTAIN, solver.resultKind[0]);

        // Enemy beyond range + NEGATIVE_SAFE_MARGIN + halfHitSize: must emit RESULT_EMPTY_SAFE
        ParallelWorldSnapshotData snapFar = new ParallelWorldSnapshotData();
        snapFar.beginFrame(128, 128, 6L, TEAM_DERELICT, false);
        snapFar.hasUnits = true;
        // Enemy at x=545 (dst=145 >= 136)
        snapFar.addUnit(55, TEAM_CRUX, 545f, 400f, 8f, 100f, 100f, 0f, 0f, 0f, uFlags);

        solver.beginQueries();
        solver.addQuery(0, 1, TEAM_SHARDED, 400f, 400f, 100f, 100f,
            ParallelTargetSolverCore.QUERY_TURRET, ParallelTargetSolverCore.SORT_CLOSEST, qFlags);
        solver.buildSpatialIndex(snapFar);
        solver.solveAll();
        assertEquals(ParallelTargetSolverCore.RESULT_EMPTY_SAFE, solver.resultKind[0]);
    }

    @Test
    void repairUnitQuerySelectsClosestDamagedAllyUnitWithIdTieBreak(){
        ParallelWorldSnapshotData snap = new ParallelWorldSnapshotData();
        snap.beginFrame(64, 64, 7L, TEAM_DERELICT, false);
        snap.hasUnits = true;

        byte dmgFlag = ParallelWorldSnapshotData.FLAG_UNIT_DAMAGED;
        // Closer undamaged ally -> ignored
        snap.addUnit(1, TEAM_SHARDED, 210f, 200f, 8f, 100f, 100f, 0f, 0f, 0f, (byte)0);
        // Closer damaged enemy -> ignored
        snap.addUnit(2, TEAM_CRUX, 205f, 200f, 8f, 50f, 100f, 0f, 0f, 0f, dmgFlag);
        // Two equidistant damaged allies at distance 40 -> lowest ID (11) wins
        snap.addUnit(22, TEAM_SHARDED, 240f, 200f, 8f, 50f, 100f, 0f, 0f, 0f, dmgFlag);
        snap.addUnit(11, TEAM_SHARDED, 160f, 200f, 8f, 50f, 100f, 0f, 0f, 0f, dmgFlag);

        ParallelTargetSolverCore solver = new ParallelTargetSolverCore();
        solver.beginQueries();
        solver.addQuery(0, 100, TEAM_SHARDED, 200f, 200f, 80f, 80f,
            ParallelTargetSolverCore.QUERY_REPAIR_UNIT, ParallelTargetSolverCore.SORT_CLOSEST, (byte)0);
        // Second repair turret far away (no damaged ally within range+margin)
        solver.addQuery(1, 101, TEAM_SHARDED, 450f, 450f, 60f, 60f,
            ParallelTargetSolverCore.QUERY_REPAIR_UNIT, ParallelTargetSolverCore.SORT_CLOSEST, (byte)0);

        solver.buildSpatialIndex(snap);
        solver.solveAll();

        assertEquals(ParallelTargetSolverCore.RESULT_UNIT, solver.resultKind[0]);
        assertEquals(11, solver.resultEntityId[0]);
        assertEquals(ParallelTargetSolverCore.RESULT_EMPTY_SAFE, solver.resultKind[1]);
    }

    @Test
    void parallelTwoSliceSolveOnExecutorMatchesSingleThreadExactly(){
        Random rng = new Random(991122L);
        ParallelWorldSnapshotData snap = new ParallelWorldSnapshotData();
        snap.beginFrame(128, 128, 9L, TEAM_DERELICT, true);
        snap.hasUnits = true;
        snap.hasBuildings = true;

        float worldSize = 128f * 8f;
        for(int i = 0; i < 240; i++){
            byte flags = (byte)(ParallelWorldSnapshotData.FLAG_UNIT_TARGETABLE_AIR
                | ParallelWorldSnapshotData.FLAG_UNIT_TARGETABLE_GROUND);
            if(rng.nextBoolean()) flags |= ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED;
            if(rng.nextBoolean()) flags |= ParallelWorldSnapshotData.FLAG_UNIT_DAMAGED;
            snap.addUnit(
                1000 + i, 1 + (i % 3),
                rng.nextFloat() * worldSize, rng.nextFloat() * worldSize,
                8f + rng.nextInt(4) * 8f,
                50f, 100f + rng.nextInt(10) * 50f,
                rng.nextInt(3), rng.nextInt(10), rng.nextInt(100), flags
            );
        }
        for(int i = 0; i < 120; i++){
            byte flags = ParallelWorldSnapshotData.FLAG_BUILD_TARGETABLE;
            if(rng.nextBoolean()) flags |= ParallelWorldSnapshotData.FLAG_BUILD_DAMAGED;
            snap.addBuilding(
                5000 + i, i % 4, i % 128, (i * 3) % 128,
                rng.nextFloat() * worldSize, rng.nextFloat() * worldSize,
                16f, 80f, 160f, rng.nextInt(4), flags
            );
        }

        ParallelTargetSolverCore serialSolver = new ParallelTargetSolverCore();
        ParallelTargetSolverCore parallelSolver = new ParallelTargetSolverCore();
        serialSolver.beginQueries();
        parallelSolver.beginQueries();

        byte tFlags = (byte)(ParallelTargetSolverCore.QFLAG_TARGET_AIR
            | ParallelTargetSolverCore.QFLAG_TARGET_GROUND
            | ParallelTargetSolverCore.QFLAG_TARGET_BLOCKS
            | ParallelTargetSolverCore.QFLAG_TARGET_MISSILES
            | ParallelTargetSolverCore.QFLAG_CAN_HEAL);

        for(int q = 0; q < 200; q++){
            int team = 1 + (q % 3);
            float x = rng.nextFloat() * worldSize;
            float y = rng.nextFloat() * worldSize;
            float range = 120f + rng.nextFloat() * 140f;
            float trackRange = range + (q % 2 == 0 ? 40f : 0f);
            byte kind = (q % 5 == 0) ? ParallelTargetSolverCore.QUERY_REPAIR_UNIT : ParallelTargetSolverCore.QUERY_TURRET;
            byte sort = (byte)(q % 8);

            serialSolver.addQuery(q, 90000 + q, team, x, y, range, trackRange, kind, sort, tFlags);
            parallelSolver.addQuery(q, 90000 + q, team, x, y, range, trackRange, kind, sort, tFlags);
        }

        serialSolver.buildSpatialIndex(snap);
        serialSolver.solveAll();

        ParallelExecutorEngine engine = new ParallelExecutorEngine(null);
        engine.configureExplicit(ParallelConfigPolicy.MODE_AGGRESSIVE, 2, 2);
        try{
            parallelSolver.buildSpatialIndex(snap);
            final int total = parallelSolver.queryCount;
            final int mid = total / 2;

            assertTrue(engine.submitOverlapTask(ParallelConfigPolicy.SUBSYSTEM_TURRET_SOLVER, new Runnable(){
                @Override
                public void run(){
                    parallelSolver.solveQueryRange(0, mid);
                }
            }));
            assertTrue(engine.submitOverlapTask(ParallelConfigPolicy.SUBSYSTEM_TURRET_SOLVER, new Runnable(){
                @Override
                public void run(){
                    parallelSolver.solveQueryRange(mid, total);
                }
            }));
            engine.awaitOverlapWave();

            for(int q = 0; q < total; q++){
                assertEquals(serialSolver.resultKind[q], parallelSolver.resultKind[q], "Kind mismatch at " + q);
                assertEquals(serialSolver.resultTier[q], parallelSolver.resultTier[q], "Tier mismatch at " + q);
                assertEquals(serialSolver.resultIndex[q], parallelSolver.resultIndex[q], "Index mismatch at " + q);
                assertEquals(serialSolver.resultEntityId[q], parallelSolver.resultEntityId[q], "Id mismatch at " + q);
            }
        }finally{
            engine.shutdown();
        }
    }

    @Test
    void lowerTierTargetEmitsUncertainWhenHigherPriorityEnemyNearBorder(){
        byte uFlags = (byte)(ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED
            | ParallelWorldSnapshotData.FLAG_UNIT_TARGETABLE_GROUND);
        byte bFlags = ParallelWorldSnapshotData.FLAG_BUILD_TARGETABLE;
        byte qFlags = (byte)(ParallelTargetSolverCore.QFLAG_TARGET_GROUND
            | ParallelTargetSolverCore.QFLAG_TARGET_BLOCKS
            | ParallelTargetSolverCore.QFLAG_CAN_HEAL);

        // Case 1: Enemy building inside range (dst=60), enemy unit hovering at range + 10 (dst=110, hitSize=8 -> 106 < 132)
        ParallelWorldSnapshotData snapHover = new ParallelWorldSnapshotData();
        snapHover.beginFrame(128, 128, 10L, TEAM_DERELICT, false);
        snapHover.hasUnits = true;
        snapHover.hasBuildings = true;
        snapHover.addBuilding(201, TEAM_CRUX, 57, 50, 460f, 400f, 16f, 300f, 300f, 1f, bFlags);
        snapHover.addUnit(301, TEAM_CRUX, 510f, 400f, 8f, 100f, 100f, 0f, 0f, 0f, uFlags);

        ParallelTargetSolverCore solver = new ParallelTargetSolverCore();
        solver.beginQueries();
        solver.addQuery(0, 1, TEAM_SHARDED, 400f, 400f, 100f, 100f,
            ParallelTargetSolverCore.QUERY_TURRET, ParallelTargetSolverCore.SORT_CLOSEST, qFlags);
        solver.buildSpatialIndex(snapHover);
        solver.solveAll();
        assertEquals(ParallelTargetSolverCore.RESULT_UNCERTAIN, solver.resultKind[0]);

        // Case 2: Move hovering enemy unit safely beyond range + NEGATIVE_SAFE_MARGIN -> building resolves as TIER_PRIMARY_BUILDING
        ParallelWorldSnapshotData snapClear = new ParallelWorldSnapshotData();
        snapClear.beginFrame(128, 128, 11L, TEAM_DERELICT, false);
        snapClear.hasUnits = true;
        snapClear.hasBuildings = true;
        snapClear.addBuilding(201, TEAM_CRUX, 57, 50, 460f, 400f, 16f, 300f, 300f, 1f, bFlags);
        snapClear.addUnit(301, TEAM_CRUX, 560f, 400f, 8f, 100f, 100f, 0f, 0f, 0f, uFlags);

        solver.beginQueries();
        solver.addQuery(0, 1, TEAM_SHARDED, 400f, 400f, 100f, 100f,
            ParallelTargetSolverCore.QUERY_TURRET, ParallelTargetSolverCore.SORT_CLOSEST, qFlags);
        solver.buildSpatialIndex(snapClear);
        solver.solveAll();
        assertEquals(ParallelTargetSolverCore.RESULT_BUILDING, solver.resultKind[0]);
        assertEquals(ParallelTargetSolverCore.TIER_PRIMARY_BUILDING, solver.resultTier[0]);
        assertEquals(201, solver.resultEntityId[0]);

        // Case 3: Damaged ally building in range, enemy unit hovering at range + 10 -> MUST emit RESULT_UNCERTAIN (never heal over approaching enemy)
        ParallelWorldSnapshotData snapHealHover = new ParallelWorldSnapshotData();
        snapHealHover.beginFrame(128, 128, 12L, TEAM_DERELICT, false);
        snapHealHover.hasUnits = true;
        snapHealHover.hasBuildings = true;
        snapHealHover.addBuilding(202, TEAM_SHARDED, 55, 50, 440f, 400f, 16f, 100f, 300f, 1f,
            (byte)(bFlags | ParallelWorldSnapshotData.FLAG_BUILD_DAMAGED));
        snapHealHover.addUnit(302, TEAM_CRUX, 510f, 400f, 8f, 100f, 100f, 0f, 0f, 0f, uFlags);

        solver.beginQueries();
        solver.addQuery(0, 1, TEAM_SHARDED, 400f, 400f, 100f, 100f,
            ParallelTargetSolverCore.QUERY_TURRET, ParallelTargetSolverCore.SORT_CLOSEST, qFlags);
        solver.buildSpatialIndex(snapHealHover);
        solver.solveAll();
        assertEquals(ParallelTargetSolverCore.RESULT_UNCERTAIN, solver.resultKind[0]);
    }

    @Test
    void repairTurretNegativeCacheEmitsUncertainWhenUndamagedAllyNearby(){
        ParallelWorldSnapshotData snap = new ParallelWorldSnapshotData();
        snap.beginFrame(64, 64, 13L, TEAM_DERELICT, false);
        snap.hasUnits = true;
        // Undamaged ally standing right inside repair radius (dst=20)
        snap.addUnit(50, TEAM_SHARDED, 220f, 200f, 8f, 100f, 100f, 0f, 0f, 0f, (byte)0);

        ParallelTargetSolverCore solver = new ParallelTargetSolverCore();
        solver.beginQueries();
        solver.addQuery(0, 100, TEAM_SHARDED, 200f, 200f, 80f, 80f,
            ParallelTargetSolverCore.QUERY_REPAIR_UNIT, ParallelTargetSolverCore.SORT_CLOSEST, (byte)0);
        // Far away repair turret with no ally nearby -> RESULT_EMPTY_SAFE
        solver.addQuery(1, 101, TEAM_SHARDED, 450f, 450f, 80f, 80f,
            ParallelTargetSolverCore.QUERY_REPAIR_UNIT, ParallelTargetSolverCore.SORT_CLOSEST, (byte)0);

        solver.buildSpatialIndex(snap);
        solver.solveAll();

        assertEquals(ParallelTargetSolverCore.RESULT_UNCERTAIN, solver.resultKind[0]);
        assertEquals(ParallelTargetSolverCore.RESULT_EMPTY_SAFE, solver.resultKind[1]);
    }

    @Test
    void nanCoordinatesAndNonPositiveRangeSafelyReturnUncertain(){
        ParallelWorldSnapshotData snap = new ParallelWorldSnapshotData();
        snap.beginFrame(64, 64, 14L, TEAM_DERELICT, false);
        snap.hasUnits = true;
        byte uFlags = (byte)(ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED
            | ParallelWorldSnapshotData.FLAG_UNIT_TARGETABLE_GROUND);
        // Unit with NaN coordinates must never pass range checks
        snap.addUnit(999, TEAM_CRUX, Float.NaN, 100f, 12f, 100f, 100f, 10f, 0f, 0f, uFlags);

        ParallelTargetSolverCore solver = new ParallelTargetSolverCore();
        solver.beginQueries();
        byte qFlags = (byte)(ParallelTargetSolverCore.QFLAG_TARGET_GROUND
            | ParallelTargetSolverCore.QFLAG_TARGET_BLOCKS);
        solver.addQuery(0, 1, TEAM_SHARDED, 100f, 100f, 100f, 100f,
            ParallelTargetSolverCore.QUERY_TURRET, ParallelTargetSolverCore.SORT_CLOSEST, qFlags);
        solver.addQuery(1, 2, TEAM_SHARDED, 100f, 100f, Float.NaN, 100f,
            ParallelTargetSolverCore.QUERY_TURRET, ParallelTargetSolverCore.SORT_CLOSEST, qFlags);
        solver.addQuery(2, 3, TEAM_SHARDED, 100f, 100f, 0f, 0f,
            ParallelTargetSolverCore.QUERY_REPAIR_UNIT, ParallelTargetSolverCore.SORT_CLOSEST, (byte)0);

        solver.buildSpatialIndex(snap);
        solver.solveAll();

        assertEquals(ParallelTargetSolverCore.RESULT_EMPTY_SAFE, solver.resultKind[0]);
        assertEquals(ParallelTargetSolverCore.RESULT_UNCERTAIN, solver.resultKind[1]);
        assertEquals(ParallelTargetSolverCore.RESULT_UNCERTAIN, solver.resultKind[2]);
    }

    /** Independent O(N) linear brute-force oracle mirroring ParallelTargetSolverCore tier & border invariants. */
    private static void bruteForceTurret(
        ParallelWorldSnapshotData snap,
        int team,
        int selfEntityId,
        float x,
        float y,
        float range,
        float trackRange,
        byte sort,
        byte flags,
        int[] out
    ){
        if(team == snap.derelictTeamId){
            out[0] = ParallelTargetSolverCore.RESULT_EMPTY_SAFE;
            out[1] = -1;
            out[2] = -1;
            out[3] = ParallelTargetSolverCore.TIER_NONE;
            return;
        }
        boolean targetAir = (flags & ParallelTargetSolverCore.QFLAG_TARGET_AIR) != 0;
        boolean targetGround = (flags & ParallelTargetSolverCore.QFLAG_TARGET_GROUND) != 0;
        boolean targetBlocks = (flags & ParallelTargetSolverCore.QFLAG_TARGET_BLOCKS) != 0;
        boolean targetUnder = (flags & ParallelTargetSolverCore.QFLAG_TARGET_UNDER_BLOCKS) != 0;
        boolean targetMissiles = (flags & ParallelTargetSolverCore.QFLAG_TARGET_MISSILES) != 0;
        boolean canHeal = (flags & ParallelTargetSolverCore.QFLAG_CAN_HEAL) != 0;
        boolean allowBuildings = targetGround && targetBlocks;

        int uIdx = bruteBestUnit(snap, team, x, y, range, targetAir, targetGround, targetMissiles, sort);
        if(uIdx >= 0){
            out[0] = ParallelTargetSolverCore.RESULT_UNIT;
            out[1] = uIdx;
            out[2] = snap.unitIds[uIdx];
            out[3] = ParallelTargetSolverCore.TIER_PRIMARY_UNIT;
            return;
        }
        if(allowBuildings){
            int bIdx = bruteBestBuilding(snap, team, x, y, range, targetUnder);
            if(bIdx >= 0){
                boolean nearPrimaryUnit = bruteBestUnit(snap, team, x, y,
                    range + ParallelTargetSolverCore.NEGATIVE_SAFE_MARGIN,
                    targetAir, targetGround, targetMissiles, sort) >= 0;
                if(nearPrimaryUnit){
                    out[0] = ParallelTargetSolverCore.RESULT_UNCERTAIN;
                    out[1] = -1;
                    out[2] = -1;
                    out[3] = ParallelTargetSolverCore.TIER_NONE;
                }else{
                    out[0] = ParallelTargetSolverCore.RESULT_BUILDING;
                    out[1] = bIdx;
                    out[2] = snap.buildingIds[bIdx];
                    out[3] = ParallelTargetSolverCore.TIER_PRIMARY_BUILDING;
                }
                return;
            }
        }

        float effectiveMax = range;
        if(trackRange > range + 1e-3f){
            effectiveMax = trackRange;
            boolean nearPrimaryEnemy = bruteBestUnit(snap, team, x, y,
                range + ParallelTargetSolverCore.NEGATIVE_SAFE_MARGIN,
                targetAir, targetGround, targetMissiles, sort) >= 0
                || (allowBuildings && bruteBestBuilding(snap, team, x, y,
                range + ParallelTargetSolverCore.NEGATIVE_SAFE_MARGIN, targetUnder) >= 0);

            uIdx = bruteBestUnit(snap, team, x, y, trackRange, targetAir, targetGround, targetMissiles, sort);
            if(uIdx >= 0){
                if(nearPrimaryEnemy){
                    out[0] = ParallelTargetSolverCore.RESULT_UNCERTAIN;
                    out[1] = -1;
                    out[2] = -1;
                    out[3] = ParallelTargetSolverCore.TIER_NONE;
                }else{
                    out[0] = ParallelTargetSolverCore.RESULT_UNIT;
                    out[1] = uIdx;
                    out[2] = snap.unitIds[uIdx];
                    out[3] = ParallelTargetSolverCore.TIER_TRACKING_UNIT;
                }
                return;
            }
            if(allowBuildings){
                int bIdx = bruteBestBuilding(snap, team, x, y, trackRange, targetUnder);
                if(bIdx >= 0){
                    if(nearPrimaryEnemy || bruteBestUnit(snap, team, x, y,
                        trackRange + ParallelTargetSolverCore.NEGATIVE_SAFE_MARGIN,
                        targetAir, targetGround, targetMissiles, sort) >= 0){
                        out[0] = ParallelTargetSolverCore.RESULT_UNCERTAIN;
                        out[1] = -1;
                        out[2] = -1;
                        out[3] = ParallelTargetSolverCore.TIER_NONE;
                    }else{
                        out[0] = ParallelTargetSolverCore.RESULT_BUILDING;
                        out[1] = bIdx;
                        out[2] = snap.buildingIds[bIdx];
                        out[3] = ParallelTargetSolverCore.TIER_TRACKING_BUILDING;
                    }
                    return;
                }
            }
        }

        float marginRange = effectiveMax + ParallelTargetSolverCore.NEGATIVE_SAFE_MARGIN;
        boolean nearUnit = bruteBestUnit(snap, team, x, y, marginRange, targetAir, targetGround, targetMissiles, sort) >= 0;
        boolean nearBuild = !nearUnit && allowBuildings && bruteBestBuilding(snap, team, x, y, marginRange, targetUnder) >= 0;

        if(canHeal){
            int allyIdx = bruteBestAllyBuilding(snap, team, selfEntityId, x, y, range);
            if(allyIdx >= 0){
                if(nearUnit || nearBuild){
                    out[0] = ParallelTargetSolverCore.RESULT_UNCERTAIN;
                    out[1] = -1;
                    out[2] = -1;
                    out[3] = ParallelTargetSolverCore.TIER_NONE;
                }else{
                    out[0] = ParallelTargetSolverCore.RESULT_BUILDING;
                    out[1] = allyIdx;
                    out[2] = snap.buildingIds[allyIdx];
                    out[3] = ParallelTargetSolverCore.TIER_ALLY_HEAL;
                }
                return;
            }
        }

        boolean nearAlly = !nearUnit && !nearBuild && canHeal
            && bruteBestAllyBuilding(snap, team, selfEntityId, x, y, range + ParallelTargetSolverCore.NEGATIVE_SAFE_MARGIN) >= 0;

        out[0] = (!nearUnit && !nearBuild && !nearAlly)
            ? ParallelTargetSolverCore.RESULT_EMPTY_SAFE
            : ParallelTargetSolverCore.RESULT_UNCERTAIN;
        out[1] = -1;
        out[2] = -1;
        out[3] = ParallelTargetSolverCore.TIER_NONE;
    }

    private static int bruteBestUnit(
        ParallelWorldSnapshotData snap, int team, float x, float y, float range,
        boolean targetAir, boolean targetGround, boolean targetMissiles, byte sort
    ){
        if(!targetAir && !targetGround) return -1;
        int best = -1;
        float bestCost = 0f;
        float bestPrio = -99999f;
        int bestId = Integer.MAX_VALUE;
        for(int i = 0; i < snap.unitCount; i++){
            int ut = snap.unitTeams[i];
            if(ut == team || ut == snap.derelictTeamId) continue;
            byte f = snap.unitFlags[i];
            boolean grounded = (f & ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED) != 0;
            if(grounded){
                if(!targetGround || (f & ParallelWorldSnapshotData.FLAG_UNIT_TARGETABLE_GROUND) == 0) continue;
            }else{
                if(!targetAir || (f & ParallelWorldSnapshotData.FLAG_UNIT_TARGETABLE_AIR) == 0) continue;
            }
            if(!targetMissiles && (f & ParallelWorldSnapshotData.FLAG_UNIT_TIMED_KILL) != 0) continue;
            float dx = snap.unitX[i] - x;
            float dy = snap.unitY[i] - y;
            float maxR = range + snap.unitHitSize[i] * 0.5f;
            float dst2 = dx * dx + dy * dy;
            if(dst2 >= maxR * maxR) continue;
            float prio = snap.unitTargetPriority[i];
            if(best >= 0 && prio < bestPrio) continue;
            float cost = ParallelTargetSolverCore.computeUnitSortCost(snap, i, dst2, sort);
            int id = snap.unitIds[i];
            if(best < 0 || prio > bestPrio || cost < bestCost || (cost == bestCost && id < bestId)){
                best = i;
                bestCost = cost;
                bestPrio = prio;
                bestId = id;
            }
        }
        return best;
    }

    private static int bruteBestBuilding(
        ParallelWorldSnapshotData snap, int team, float x, float y, float range, boolean targetUnder
    ){
        int best = -1;
        float bestDist = Float.POSITIVE_INFINITY;
        float bestPrio = Float.NEGATIVE_INFINITY;
        int bestId = Integer.MAX_VALUE;
        for(int i = 0; i < snap.buildingCount; i++){
            int bt = snap.buildingTeams[i];
            if(bt == team) continue;
            if(bt == snap.derelictTeamId && !snap.coreCapture) continue;
            byte f = snap.buildingFlags[i];
            if((f & ParallelWorldSnapshotData.FLAG_BUILD_TARGETABLE) == 0) continue;
            if(!targetUnder && (f & ParallelWorldSnapshotData.FLAG_BUILD_UNDER_BULLETS) != 0) continue;
            float dx = snap.buildingX[i] - x;
            float dy = snap.buildingY[i] - y;
            float bdst = (float)Math.sqrt(dx * dx + dy * dy) - snap.buildingHitSize[i] * 0.5f;
            if(bdst >= range) continue;
            float prio = snap.buildingPriority[i];
            if(best >= 0 && prio < bestPrio) continue;
            int id = snap.buildingIds[i];
            if(best < 0 || prio > bestPrio || bdst < bestDist || (bdst == bestDist && id < bestId)){
                best = i;
                bestDist = bdst;
                bestPrio = prio;
                bestId = id;
            }
        }
        return best;
    }

    private static int bruteBestAllyBuilding(
        ParallelWorldSnapshotData snap, int team, int selfId, float x, float y, float range
    ){
        int best = -1;
        float bestDist = Float.POSITIVE_INFINITY;
        int bestId = Integer.MAX_VALUE;
        for(int i = 0; i < snap.buildingCount; i++){
            if(snap.buildingTeams[i] != team) continue;
            byte f = snap.buildingFlags[i];
            if((f & ParallelWorldSnapshotData.FLAG_BUILD_DAMAGED) == 0) continue;
            if((f & ParallelWorldSnapshotData.FLAG_BUILD_TARGETABLE) == 0) continue;
            int id = snap.buildingIds[i];
            if(id == selfId) continue;
            float dx = snap.buildingX[i] - x;
            float dy = snap.buildingY[i] - y;
            float bdst = (float)Math.sqrt(dx * dx + dy * dy) - snap.buildingHitSize[i] * 0.5f;
            if(bdst >= range) continue;
            if(best < 0 || bdst < bestDist || (bdst == bestDist && id < bestId)){
                best = i;
                bestDist = bdst;
                bestId = id;
            }
        }
        return best;
    }
}
