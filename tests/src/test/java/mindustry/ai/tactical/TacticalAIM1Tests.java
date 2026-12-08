package mindustry.ai.tactical;

import mindustry.ai.tactical.TacticalPathSolver.*;
import mindustry.ai.types.*;
import mindustry.entities.units.*;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure-Java JUnit 5 unit tests for Enemy Tactical AI Milestone 1:
 * - Layer 1: TacticalFieldGrid double-buffering, threat rasterization, AOE hazard lookup,
 *   casualty memory stamping/decay, and weakpoint target scoring.
 * - Layer 2: TacticalPathSolver weighted A* threat/casualty detouring, 5-domain passability,
 *   hostile wall breach routing, global 1-per-frame queue throttling & deduplication, and
 *   node-budget partial path fallback.
 * - Whitelist controller gate & TacticalUnitAI save-compatibility invariants.
 */
public class TacticalAIM1Tests{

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

    private static float maxDeviationFromRow(TacticalFieldGrid grid, TacticalPathResult result, int centerRow){
        float maxDev = 0f;
        for(int i = 0; i < result.length; i++){
            float cellY = result.worldY[i] / TacticalFieldGrid.CELL_WORLD_SIZE - 0.5f;
            float dev = Math.abs(cellY - centerRow);
            if(dev > maxDev) maxDev = dev;
        }
        return maxDev;
    }

    @Test
    void fieldGridDoubleBufferIsolatesUncommittedWrites(){
        TacticalFieldGrid grid = createOpenGrid(12, 12, TacticalDomain.PASS_GROUND | TacticalDomain.PASS_AIR);
        grid.commitBackBuffer();
        int rev1 = grid.getRevision();
        assertTrue(grid.hasCommittedSnapshot());
        assertEquals(0f, grid.getGroundThreat(5, 5), 1e-5f);

        // Write into back buffer without committing: front buffer must stay untouched
        grid.beginBackBufferWrite();
        grid.stampBackThreatCircle(
            grid.cellToWorldX(5), grid.cellToWorldY(5),
            96f, 200f, 120f, true, false
        );
        assertEquals(0f, grid.getGroundThreat(5, 5), 1e-5f);
        assertEquals(rev1, grid.getRevision());

        // Commit swaps buffers atomically
        grid.commitBackBuffer();
        assertEquals(rev1 + 1, grid.getRevision());
        assertTrue(grid.getGroundThreat(5, 5) > 180f);
        assertTrue(grid.getAirThreat(5, 5) > 100f);
    }

    @Test
    void fieldGridThreatRasterizationRangeBufferFalloffAndAoeLookup(){
        TacticalFieldGrid grid = createOpenGrid(20, 20, TacticalDomain.PASS_GROUND | TacticalDomain.PASS_AIR);
        float cxWorld = grid.cellToWorldX(10);
        float cyWorld = grid.cellToWorldY(10);

        // Range = 64 world units (2 cells) + 1-cell safety buffer -> effective 96 world units (3 cells)
        grid.stampBackThreatCircle(cxWorld, cyWorld, 64f, 150f, 0f, true, false);
        grid.commitBackBuffer();

        float center = grid.getGroundThreat(10, 10);
        float mid = grid.getGroundThreat(12, 10);
        float bufferEdge = grid.getGroundThreat(13, 10);
        float outside = grid.getGroundThreat(15, 10);

        assertTrue(center > mid && mid > bufferEdge && bufferEdge > 0f);
        assertEquals(0f, outside, 1e-5f);
        assertEquals(0f, grid.getAirThreat(10, 10), 1e-5f);

        // Ground AOE flag should trigger for ground units inside strict radius, but NOT for air units
        assertTrue(grid.isAoeHazardAtWorld(cxWorld, cyWorld, false));
        assertFalse(grid.isAoeHazardAtWorld(cxWorld, cyWorld, true));
        assertFalse(grid.isAoeHazardAtWorld(grid.cellToWorldX(16), cyWorld, false));
    }

    @Test
    void fieldGridCasualtyMemoryStampsNeighborsAndDecaysExponentially(){
        TacticalFieldGrid grid = createOpenGrid(10, 10, TacticalDomain.PASS_GROUND | TacticalDomain.PASS_AIR);
        grid.commitBackBuffer();

        float wx = grid.cellToWorldX(5);
        float wy = grid.cellToWorldY(5);
        grid.recordCasualty(wx, wy, 100f);

        assertEquals(100f, grid.getCasualty(5, 5), 1e-4f);
        assertEquals(35f, grid.getCasualty(6, 5), 1e-4f);
        assertEquals(35f, grid.getCasualty(4, 4), 1e-4f);
        assertEquals(0f, grid.getCasualty(8, 8), 1e-4f);

        // Decay repeatedly until cleared
        grid.decayCasualties(0.5f);
        assertEquals(50f, grid.getCasualty(5, 5), 1e-4f);
        for(int i = 0; i < 15; i++){
            grid.decayCasualties(0.5f);
        }
        assertEquals(0f, grid.getCasualty(5, 5), 1e-5f);
    }

    @Test
    void fieldGridWeakpointScoringAndCorelessUnitValueFallback(){
        TacticalFieldGrid grid = createOpenGrid(16, 16, TacticalDomain.PASS_GROUND | TacticalDomain.PASS_AIR);

        // Heavily defended core at (4, 4) vs lightly defended power hub at (12, 12)
        grid.addBackTargetValue(grid.cellToWorldX(4), grid.cellToWorldY(4), TacticalFieldGrid.VALUE_CORE);
        grid.stampBackThreatCircle(grid.cellToWorldX(4), grid.cellToWorldY(4), 96f, 500f, 500f, false, false);

        grid.addBackTargetValue(grid.cellToWorldX(12), grid.cellToWorldY(12), TacticalFieldGrid.VALUE_POWER_HUB);
        grid.commitBackBuffer();

        int[] best = new int[2];
        float score = grid.findBestWeakpointCell(TacticalDomain.AIR, 0.1f, 0.1f, best);
        assertTrue(score > 0f);
        assertEquals(12, best[0]);
        assertEquals(12, best[1]);

        // Coreless unit tier values must scale monotonically from T1 to T5
        assertEquals(15f, TacticalFieldGrid.unitTierTargetValue(1), 1e-5f);
        assertEquals(40f, TacticalFieldGrid.unitTierTargetValue(3), 1e-5f);
        assertEquals(90f, TacticalFieldGrid.unitTierTargetValue(5), 1e-5f);
        assertTrue(TacticalFieldGrid.unitTierTargetValue(5) > TacticalFieldGrid.unitTierTargetValue(3));
    }

    @Test
    void pathSolverDetoursAroundHighThreatAndCasualtyZones(){
        int allLand = TacticalDomain.PASS_GROUND | TacticalDomain.PASS_AIR;
        TacticalFieldGrid grid = createOpenGrid(20, 15, allLand);

        // Place strong turret battery dead-center at (10, 7)
        grid.stampBackThreatCircle(
            grid.cellToWorldX(10), grid.cellToWorldY(7),
            64f, 400f, 400f, false, false
        );
        grid.commitBackBuffer();

        TacticalPathSolver solver = new TacticalPathSolver();
        TacticalPathResult heavyResult = new TacticalPathResult();
        TacticalPathResult flankResult = new TacticalPathResult();

        float sx = grid.cellToWorldX(1);
        float sy = grid.cellToWorldY(7);
        float gx = grid.cellToWorldX(18);
        float gy = grid.cellToWorldY(7);

        // Zero threat weight pushes straight through center row y=7
        assertTrue(solver.findPath(grid, TacticalDomain.GROUND, sx, sy, gx, gy, 0f, 0f, 0f, heavyResult));
        assertTrue(heavyResult.reachedGoal);
        assertTrue(maxDeviationFromRow(grid, heavyResult, 7) <= 0.5f);

        // High threat weight detours cleanly above or below turret kill zone
        assertTrue(solver.findPath(grid, TacticalDomain.AIR, sx, sy, gx, gy, 0.4f, 0f, 0f, flankResult));
        assertTrue(flankResult.reachedGoal);
        assertTrue(maxDeviationFromRow(grid, flankResult, 7) >= 2.5f,
            "High threat weight should detour around the central turret zone");

        // Now test casualty memory avoidance with zero turret threat
        TacticalFieldGrid casualtyGrid = createOpenGrid(20, 15, allLand);
        casualtyGrid.commitBackBuffer();
        casualtyGrid.recordCasualty(casualtyGrid.cellToWorldX(10), casualtyGrid.cellToWorldY(7), 600f);

        TacticalPathResult casualtyAvoid = new TacticalPathResult();
        assertTrue(solver.findPath(casualtyGrid, TacticalDomain.GROUND, sx, sy, gx, gy, 0f, 0.35f, 0f, casualtyAvoid));
        assertTrue(casualtyAvoid.reachedGoal);
        assertTrue(maxDeviationFromRow(casualtyGrid, casualtyAvoid, 7) >= 1.5f,
            "Casualty memory should steer squads away from meat-grinder choke points");
    }

    @Test
    void pathSolverEnforcesFiveDomainPassabilityRules(){
        TacticalFieldGrid grid = new TacticalFieldGrid();
        grid.resize(12 * TacticalFieldGrid.CELL_TILES, 7 * TacticalFieldGrid.CELL_TILES);
        grid.beginBackBufferWrite();

        // Columns 0..4 and 7..11: dry ground (GROUND + HOVER + LEGS + AIR)
        // Column 5: deep water river (HOVER + NAVAL + AIR only)
        // Column 6: solid cliff barrier climbable by legs (LEGS + AIR only)
        for(int cy = 0; cy < 7; cy++){
            for(int cx = 0; cx < 12; cx++){
                int flags;
                if(cx == 5){
                    flags = TacticalDomain.PASS_HOVER | TacticalDomain.PASS_NAVAL | TacticalDomain.PASS_AIR;
                }else if(cx == 6){
                    flags = TacticalDomain.PASS_LEGS | TacticalDomain.PASS_AIR;
                }else{
                    flags = TacticalDomain.PASS_GROUND | TacticalDomain.PASS_HOVER | TacticalDomain.PASS_LEGS | TacticalDomain.PASS_AIR;
                }
                grid.setBackCellFlags(cx, cy, flags);
            }
        }
        grid.commitBackBuffer();

        TacticalPathSolver solver = new TacticalPathSolver();
        TacticalPathResult res = new TacticalPathResult();
        float sx = grid.cellToWorldX(1), sy = grid.cellToWorldY(3);
        float gx = grid.cellToWorldX(10), gy = grid.cellToWorldY(3);

        // GROUND cannot cross deep water or cliff -> partial path only
        assertFalse(solver.findPath(grid, TacticalDomain.GROUND, sx, sy, gx, gy, 0f, 0f, 0f, res));
        assertFalse(res.reachedGoal);
        assertTrue(res.length > 0);

        // HOVER crosses col 5 (deep water), stops before col 6 (cliff)
        assertFalse(solver.findPath(grid, TacticalDomain.HOVER, sx, sy, gx, gy, 0f, 0f, 0f, res));
        assertFalse(res.reachedGoal);
        assertEquals(5, grid.worldToCellX(res.worldX[res.length - 1]));

        // LEGS crosses col 6 (cliff) if starting at col 6, but cannot cross col 5 (deep water)
        assertTrue(solver.findPath(grid, TacticalDomain.LEGS, grid.cellToWorldX(6), sy, gx, gy, 0f, 0f, 0f, res));
        assertTrue(res.reachedGoal);
        assertFalse(solver.findPath(grid, TacticalDomain.LEGS, sx, sy, gx, gy, 0f, 0f, 0f, res));

        // NAVAL travels along deep water river col 5
        assertTrue(solver.findPath(
            grid, TacticalDomain.NAVAL,
            grid.cellToWorldX(5), grid.cellToWorldY(0),
            grid.cellToWorldX(5), grid.cellToWorldY(6),
            0f, 0f, 0f, res
        ));
        assertTrue(res.reachedGoal);

        // AIR flies straight across both barriers
        assertTrue(solver.findPath(grid, TacticalDomain.AIR, sx, sy, gx, gy, 0f, 0f, 0f, res));
        assertTrue(res.reachedGoal);
    }

    @Test
    void pathSolverRoutesAroundWallGapOrBreachesWeakestSealedWall(){
        int land = TacticalDomain.PASS_GROUND | TacticalDomain.PASS_AIR;
        TacticalFieldGrid grid = createOpenGrid(12, 9, land);

        // Build vertical hostile wall at x=6 with an open gap at y=1
        for(int cy = 0; cy < 9; cy++){
            if(cy == 1) continue;
            grid.addBackBreachWall(6, cy, 40f);
        }
        grid.commitBackBuffer();

        TacticalPathSolver solver = new TacticalPathSolver();
        TacticalPathResult res = new TacticalPathResult();
        float sx = grid.cellToWorldX(2), sy = grid.cellToWorldY(4);
        float gx = grid.cellToWorldX(10), gy = grid.cellToWorldY(4);

        // With gap open, ground squad detours through gap without breaching
        assertTrue(solver.findPath(grid, TacticalDomain.GROUND, sx, sy, gx, gy, 0f, 0f, 1.5f, res));
        assertTrue(res.reachedGoal);
        assertFalse(res.hasBreachOnPath, "Squad should use open gap instead of breaching a heavy wall");

        // Now seal the entire column with walls, making y=6 much thinner (cost=5) than the rest (cost=50)
        grid.beginBackBufferWrite();
        for(int cy = 0; cy < 9; cy++){
            for(int cx = 0; cx < 12; cx++){
                grid.setBackCellFlags(cx, cy, land);
            }
        }
        for(int cy = 0; cy < 9; cy++){
            grid.addBackBreachWall(6, cy, cy == 6 ? 5f : 50f);
        }
        grid.commitBackBuffer();

        assertTrue(solver.findPath(grid, TacticalDomain.GROUND, sx, sy, gx, gy, 0f, 0f, 1.5f, res));
        assertTrue(res.reachedGoal);
        assertTrue(res.hasBreachOnPath, "Sealed perimeter must flag breach routing");
        // Verify breach waypoint went through weak section y=6
        boolean breachedAtWeakRow = false;
        for(int i = 0; i < res.length; i++){
            if(res.requiresBreach[i] && grid.worldToCellY(res.worldY[i]) == 6){
                breachedAtWeakRow = true;
                break;
            }
        }
        assertTrue(breachedAtWeakRow, "Breach path should pick weakest wall segment");
    }

    @Test
    void pathSolverQueueThrottlesOnePerFrameDeduplicatesAndRespectsBudget(){
        int land = TacticalDomain.PASS_GROUND | TacticalDomain.PASS_AIR;
        TacticalFieldGrid grid = createOpenGrid(24, 24, land);
        grid.commitBackBuffer();

        TacticalPathSolver solver = new TacticalPathSolver();
        TacticalPathResult r1 = new TacticalPathResult();
        TacticalPathResult r2 = new TacticalPathResult();
        int[] callbackOrder = new int[2];
        int[] callbackIdx = new int[1];

        PathCallback cb = (squadId, result) -> callbackOrder[callbackIdx[0]++] = squadId;

        solver.submitRequest(101, TacticalDomain.GROUND, 32f, 32f, 320f, 320f, 0f, 0f, 0f, r1, cb);
        solver.submitRequest(202, TacticalDomain.AIR, 32f, 64f, 400f, 400f, 0f, 0f, 0f, r2, cb);
        // Resubmitting squad 101 must deduplicate in-place without inflating queue count
        solver.submitRequest(101, TacticalDomain.GROUND, 32f, 32f, 500f, 500f, 0f, 0f, 0f, r1, cb);
        assertEquals(2, solver.getPendingCount());

        // Frame 1: strictly solves squad 101 only
        assertTrue(solver.processOneRequest(grid));
        assertEquals(1, solver.getPendingCount());
        assertEquals(101, callbackOrder[0]);
        assertTrue(r1.reachedGoal);
        assertEquals(500f, r1.worldX[r1.length - 1], 1e-4f);
        assertEquals(0, r2.length);

        // Frame 2: solves squad 202
        assertTrue(solver.processOneRequest(grid));
        assertEquals(0, solver.getPendingCount());
        assertEquals(202, callbackOrder[1]);
        assertTrue(r2.reachedGoal);

        // Frame 3: queue empty
        assertFalse(solver.processOneRequest(grid));

        // Tiny node expansion budget must gracefully return a partial progress path instead of empty
        TacticalPathResult partial = new TacticalPathResult();
        assertFalse(solver.findPath(
            grid, TacticalDomain.GROUND,
            grid.cellToWorldX(0), grid.cellToWorldY(0),
            grid.cellToWorldX(23), grid.cellToWorldY(23),
            0f, 0f, 0f, 8, partial
        ));
        assertFalse(partial.reachedGoal);
        assertEquals(8, partial.expandedNodes);
        assertTrue(partial.length > 0);
    }

    @Test
    void controllerWhitelistAndSaveCompatibilityInvariants(){
        // Whitelisted combat/escort AI classes
        assertTrue(TacticalAIControllerHub.isWhitelistedControllerClass(GroundAI.class));
        assertTrue(TacticalAIControllerHub.isWhitelistedControllerClass(FlyingAI.class));
        assertTrue(TacticalAIControllerHub.isWhitelistedControllerClass(HugAI.class));
        assertTrue(TacticalAIControllerHub.isWhitelistedControllerClass(DefenderAI.class));
        assertTrue(TacticalAIControllerHub.isWhitelistedControllerClass(FlyingFollowAI.class));
        assertTrue(TacticalAIControllerHub.isWhitelistedControllerClass(SuicideAI.class));

        // Strictly exempted non-combat / special AI classes
        assertFalse(TacticalAIControllerHub.isWhitelistedControllerClass(MissileAI.class));
        assertFalse(TacticalAIControllerHub.isWhitelistedControllerClass(BuilderAI.class));
        assertFalse(TacticalAIControllerHub.isWhitelistedControllerClass(MinerAI.class));
        assertFalse(TacticalAIControllerHub.isWhitelistedControllerClass(LogicAI.class));
        assertFalse(TacticalAIControllerHub.isWhitelistedControllerClass(AssemblerAI.class));
        assertFalse(TacticalAIControllerHub.isWhitelistedControllerClass(CargoAI.class));
        assertFalse(TacticalAIControllerHub.isWhitelistedControllerClass(RepairAI.class));
        assertFalse(TacticalAIControllerHub.isWhitelistedControllerClass(CommandAI.class));
        assertFalse(TacticalAIControllerHub.isWhitelistedControllerClass(TacticalUnitAI.class));
        assertFalse(TacticalAIControllerHub.isWhitelistedControllerClass(null));

        // TacticalUnitAI must preserve save compatibility and logic takeover
        TacticalUnitProfile dummyProfile = new TacticalUnitProfile(
            TacticalDomain.GROUND, false, false, false, false,
            true, true, true, 120f, 60f, 2, 1.0f, 10f
        );
        TacticalUnitAI ai = new TacticalUnitAI(null, dummyProfile);
        assertFalse(ai.keepState());
        assertTrue(ai.isLogicControllable());
        assertTrue(ai instanceof AIController);
    }

    @Test
    void fieldGridSeparatesMobileAssaultFromStaticTurretsAcrossMultipleCores(){
        TacticalFieldGrid grid = createOpenGrid(24, 16, TacticalDomain.PASS_GROUND | TacticalDomain.PASS_AIR);

        // Static player turret near AI Core A (4, 8): contributes to ground threat, NOT mobileHostileThreat
        grid.stampBackThreatCircle(grid.cellToWorldX(6), grid.cellToWorldY(8), 64f, 180f, 0f, false, false);

        // Mobile player assault army approaching AI Core B (18, 8): contributes to BOTH threat and mobileHostileThreat
        grid.stampBackMobileThreatCircle(grid.cellToWorldX(16), grid.cellToWorldY(8), 80f, 320f, 120f);
        grid.commitBackBuffer();

        // Core A has static threat nearby, zero mobile assault
        assertTrue(grid.sampleAreaThreat(TacticalDomain.GROUND, 4, 8, 3) > 0f);
        assertEquals(0f, grid.sampleAreaMobileThreat(4, 8, 3), 1e-5f);

        // Core B detects strong mobile assault wave
        assertTrue(grid.sampleAreaMobileThreat(18, 8, 3) > 300f);

        // Friendly damage heat near Core B triggers alert and decays cleanly
        grid.recordFriendlyDamage(grid.cellToWorldX(18), grid.cellToWorldY(8), 240f);
        assertTrue(grid.sampleAreaFriendlyDamage(18, 8, 2) > 240f);
        assertEquals(0f, grid.sampleAreaFriendlyDamage(4, 8, 2), 1e-5f);

        for(int i = 0; i < 60; i++){
            grid.decayFriendlyDamage(0.85f);
        }
        assertEquals(0f, grid.sampleAreaFriendlyDamage(18, 8, 2), 1e-5f);
    }

    @Test
    void fieldGridFindBestFrontlineCellPrefersTurretCoverFacingAttacker(){
        TacticalFieldGrid grid = createOpenGrid(24, 16, TacticalDomain.PASS_GROUND | TacticalDomain.PASS_AIR);

        // AI Core at (6, 8); incoming player force from east at (18, 8)
        float coreX = grid.cellToWorldX(6);
        float coreY = grid.cellToWorldY(8);
        float threatX = grid.cellToWorldX(18);
        float threatY = grid.cellToWorldY(8);

        // Friendly active turret belt deployed east of the core around (10, 8)
        grid.stampBackFriendlyDefenseCircle(grid.cellToWorldX(10), grid.cellToWorldY(8), 64f, 250f);
        grid.commitBackBuffer();

        assertTrue(grid.getFriendlyDefense(10, 8) > 200f);
        assertEquals(0f, grid.getFriendlyDefense(2, 8), 1e-5f);

        int[] rally = new int[2];
        assertTrue(grid.findBestFrontlineCell(
            TacticalDomain.GROUND, coreX, coreY, threatX, threatY,
            TacticalFieldGrid.CELL_WORLD_SIZE * 7f, rally
        ));

        // Rally point must sit east of core (between core and attacker) inside friendly turret umbrella
        assertTrue(rally[0] >= 8 && rally[0] <= 12,
            "Frontline rally X should lie on fortified eastern defense belt, got " + rally[0]);
        assertTrue(Math.abs(rally[1] - 8) <= 2,
            "Frontline rally Y should align with turret belt, got " + rally[1]);
        assertTrue(grid.getFriendlyDefense(rally[0], rally[1]) > 100f);
    }
}

