package mindustry.ai.tactical;

import mindustry.ai.tactical.TacticalDoctrinePolicy.*;
import mindustry.ai.tactical.TacticalPathSolver.*;
import mindustry.ai.tactical.TacticalStrategyPolicy.*;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure-Java JUnit 5 unit tests for Enemy Tactical AI Milestone 4 (Human-like Counter-Play):
 * - Situation-driven doctrine transitions (never random flips; responds to live defenses,
 *   3-cause casualty forensics, and finisher/base-trade windows).
 * - 3-cause casualty forensics attribution, decay, and AA solo-raid suppression.
 * - Wall-juggling churn & geometric killbox pocket detection in TacticalFieldGrid.
 * - Role-based anti-bait pathing (ASSAULT breaches straight through; INFILTRATOR skirts traps)
 *   and 40% breach commitment reroute hysteresis.
 * - Progressive mid/late-game Feint + Staging-Line Sync gating and early-release safety guards.
 */
public class TacticalAIM4Tests{

    @Test
    void situationDrivenDoctrineShiftsFollowRealBattlefieldConditions(){
        CasualtyForensics forensics = new CasualtyForensics();
        TheaterSituation sit = new TheaterSituation();
        DoctrineDecision dec = new DoctrineDecision();

        // 1. Early map with weak ground defense stays BLITZ
        sit.mapIntensity = 0.18f;
        sit.avgPlayerGroundThreat = 20f;
        sit.avgPlayerAirThreat = 10f;
        sit.playerCoreCount = 1;
        sit.lowestPlayerCoreHealthRatio = 1f;
        sit.timeInCurrentDoctrineSec = 50f;
        sit.forensics = forensics;

        TacticalDoctrinePolicy.evaluateDoctrine(TheaterDoctrine.BLITZ, sit, dec);
        assertEquals(TheaterDoctrine.BLITZ, dec.doctrine);
        assertFalse(dec.switched);

        // 2. Heavy frontal turret wall + weak AA + exposed backline economy -> shifts to ECONOMIC_RAID
        sit.mapIntensity = 0.65f;
        sit.avgPlayerGroundThreat = 150f;
        sit.avgPlayerAirThreat = 25f;
        sit.playerCoreCount = 2;
        sit.hasExposedBacklineEconomy = true;
        sit.airRaiderSquadCount = 2;
        forensics.recordSetback(SquadRole.ASSAULT);

        TacticalDoctrinePolicy.evaluateDoctrine(TheaterDoctrine.BLITZ, sit, dec);
        assertEquals(TheaterDoctrine.ECONOMIC_RAID, dec.doctrine);
        assertTrue(dec.switched);
        assertEquals(ShiftReason.EXPOSED_ECONOMY, dec.reason);

        // 3. Heavy AA shreds flyers -> shifts from ECONOMIC_RAID to OVERWHELM_SIEGE (ground breach)
        forensics.recordDeath(32f, true, 0f, 180f, 0f);
        forensics.recordSetback(SquadRole.AIR_RAIDER);
        forensics.recordSetback(SquadRole.AIR_RAIDER);
        sit.avgPlayerAirThreat = 140f;
        sit.groundMainSquadCount = 2;
        sit.timeInCurrentDoctrineSec = 10f; // freshSetbackFlag allows immediate counter-adaptation

        TacticalDoctrinePolicy.evaluateDoctrine(TheaterDoctrine.ECONOMIC_RAID, sit, dec);
        assertEquals(TheaterDoctrine.OVERWHELM_SIEGE, dec.doctrine);
        assertTrue(dec.switched);
        assertEquals(ShiftReason.ANTI_AIR_SUPPRESSION, dec.reason);

        // 4. Player core drops into finisher window (<42% HP) -> immediate ALL_IN_GAMBLE
        forensics.freshSetbackFlag = false;
        sit.lowestPlayerCoreHealthRatio = 0.30f;
        sit.timeInCurrentDoctrineSec = 5f;
        TacticalDoctrinePolicy.evaluateDoctrine(TheaterDoctrine.OVERWHELM_SIEGE, sit, dec);
        assertEquals(TheaterDoctrine.ALL_IN_GAMBLE, dec.doctrine);
        assertTrue(dec.switched);
        assertEquals(ShiftReason.FINISHER_WINDOW, dec.reason);
        assertTrue(TacticalDoctrinePolicy.formatDoctrineNoticeZh(dec.doctrine, dec.reason).contains("破釜沉舟"));
    }

    @Test
    void casualtyForensicsAttributesThreeCausesAndTriggersAntiAirSuppression(){
        CasualtyForensics f = new CasualtyForensics();

        // Ground unit killed in heavy static ground turret zone
        f.recordDeath(16f, false, 180f, 0f, 10f);
        assertEquals(CasualtyCause.GROUND_TURRET_FIRE, f.getDominantCause());
        assertFalse(f.shouldSuppressSoloAirRaid());

        // Multiple flying units shredded by AA turrets
        f.recordDeath(20f, true, 0f, 220f, 0f);
        f.recordDeath(20f, true, 0f, 200f, 0f);
        assertEquals(CasualtyCause.ANTI_AIR_FIRE, f.getDominantCause());
        assertTrue(f.shouldSuppressSoloAirRaid());

        // Decay eventually clears old memory
        f.decay(600f);
        assertTrue(f.antiAirLoss < 10f);
    }

    @Test
    void baitDetectorAndRoleBasedAntiBaitRoutingSplitHeavyBreachVsFlankerDetour(){
        // Build a 14x10 coarse grid (56x40 tiles) with two corridors:
        // Direct middle corridor y=5 has heavy wall-juggling churn + pocket trap;
        // Upper detour corridor y=1 is clean.
        TacticalFieldGrid grid = new TacticalFieldGrid();
        grid.resize(56, 40);
        grid.beginBackBufferWrite();
        for(int cy = 0; cy < grid.getGridHeight(); cy++){
            for(int cx = 0; cx < grid.getGridWidth(); cx++){
                grid.setBackCellFlags(cx, cy, TacticalDomain.PASS_GROUND | TacticalDomain.PASS_LEGS | TacticalDomain.PASS_HOVER);
            }
        }
        // Place walls flanking the middle corridor (y=4 and y=6) and heavy fire in y=5 (pocket trap!)
        for(int cx = 4; cx <= 9; cx++){
            grid.addBackBreachWall(cx, 4, 8f);
            grid.addBackBreachWall(cx, 6, 8f);
            grid.stampBackThreatCircle(grid.cellToWorldX(cx), grid.cellToWorldY(5), 16f, 120f, 0f, true, false);
        }
        // Simulate player rapidly toggling walls in the middle corridor
        grid.recordBuildChurn(grid.cellToWorldX(6), grid.cellToWorldY(5), 60f);
        grid.recordBuildChurn(grid.cellToWorldX(7), grid.cellToWorldY(5), 60f);
        grid.commitBackBuffer();

        assertTrue(grid.getBaitSuspicion(6, 5) > 70f, "Churn + pocket corridor should carry high bait suspicion");
        assertEquals(0f, grid.getBaitSuspicion(6, 1), 1e-4f, "Clean upper corridor should have zero bait suspicion");

        TacticalPathSolver solver = new TacticalPathSolver();
        TacticalPathResult flankerPath = new TacticalPathResult();
        float startX = grid.cellToWorldX(1);
        float startY = grid.cellToWorldY(5);
        float goalX = grid.cellToWorldX(12);
        float goalY = grid.cellToWorldY(5);

        // INFILTRATOR uses high bait avoidance weight -> skirts around the trap corridor
        boolean reached = solver.findPath(
            grid, TacticalDomain.LEGS, startX, startY, goalX, goalY,
            0.05f, 0f, 1.4f, TacticalDoctrinePolicy.getBaitAvoidanceWeight(SquadRole.INFILTRATOR),
            1200, flankerPath
        );
        assertTrue(reached);
        boolean detouredOutsideMiddle = false;
        for(int i = 0; i < flankerPath.length; i++){
            int cy = grid.worldToCellY(flankerPath.worldY[i]);
            if(cy <= 3 || cy >= 7){
                detouredOutsideMiddle = true;
                break;
            }
        }
        assertTrue(detouredOutsideMiddle, "INFILTRATOR must detour around high-suspicion bait corridor");

        // ASSAULT with breach commitment + bait churn drastically drops breachWeight & resists <40% reroutes
        float normalAssaultBreach = TacticalDoctrinePolicy.computeEffectiveBreachWeight(
            SquadRole.ASSAULT, TheaterDoctrine.BLITZ, SquadState.FOCUSED_PUSH, false, 0f);
        float committedAssaultBreach = TacticalDoctrinePolicy.computeEffectiveBreachWeight(
            SquadRole.ASSAULT, TheaterDoctrine.OVERWHELM_SIEGE, SquadState.FOCUSED_PUSH, true, 50f);
        assertTrue(committedAssaultBreach < normalAssaultBreach * 0.45f,
            "Committed ASSAULT facing bait churn should forcefully smash through walls");

        // 40% reroute hysteresis check: 25% cheaper detour is rejected, 45% cheaper detour is accepted
        assertTrue(TacticalDoctrinePolicy.shouldKeepCommittedPath(
            SquadRole.ASSAULT, true, 100f, 75f, 250f));
        assertFalse(TacticalDoctrinePolicy.shouldKeepCommittedPath(
            SquadRole.ASSAULT, true, 100f, 55f, 250f));
        assertFalse(TacticalDoctrinePolicy.shouldKeepCommittedPath(
            SquadRole.INFILTRATOR, true, 100f, 95f, 250f));
    }

    @Test
    void progressiveCoordinationStaysFastEarlyAndUnlocksSafelyInLateGame(){
        // Early game (<0.35 intensity) stays fast-paced with no artificial coordination hold
        assertFalse(TacticalDoctrinePolicy.shouldEnableMultiSquadCoordination(0.20f, TheaterDoctrine.BLITZ, 3));
        // Mid/late game with >=2 ready offensive squads enables Feint / Staging-Line Sync
        assertTrue(TacticalDoctrinePolicy.shouldEnableMultiSquadCoordination(0.55f, TheaterDoctrine.OVERWHELM_SIEGE, 2));
        assertTrue(TacticalDoctrinePolicy.shouldEnableMultiSquadCoordination(0.75f, TheaterDoctrine.ECONOMIC_RAID, 2));

        // Feint hold 5..8s, Staging sync <= 6s hard cap
        float feintSec = TacticalDoctrinePolicy.computeFeintHoldDurationSec(0.80f);
        assertTrue(feintSec >= 5.0f && feintSec <= 8.0f);
        float syncCap = TacticalDoctrinePolicy.computeStagingSyncMaxWaitSec(0.90f, TheaterDoctrine.OVERWHELM_SIEGE);
        assertEquals(6.0f, syncCap, 1e-4f);

        // Safety release guards: hold normally, unlock immediately on damage >5%, partner ready, or timeout
        assertFalse(TacticalDoctrinePolicy.shouldReleaseHoldEarly(
            CoordMode.STAGING_SYNC, 2.0f, 6.0f, 0.0f, false, false, false));
        assertTrue(TacticalDoctrinePolicy.shouldReleaseHoldEarly(
            CoordMode.STAGING_SYNC, 2.0f, 6.0f, 0.08f, false, false, false));
        assertTrue(TacticalDoctrinePolicy.shouldReleaseHoldEarly(
            CoordMode.STAGING_SYNC, 2.0f, 6.0f, 0.0f, false, false, true));
        assertTrue(TacticalDoctrinePolicy.shouldReleaseHoldEarly(
            CoordMode.FEINT_HOLD, 6.5f, 6.0f, 0.0f, false, false, false));
        assertTrue(TacticalDoctrinePolicy.shouldReleaseHoldEarly(
            CoordMode.FEINT_HOLD, 1.0f, 6.0f, 0.0f, true, false, false));

        // ALL_IN_GAMBLE relaxes retreat stop from 45% to 68%
        assertTrue(TacticalDoctrinePolicy.shouldSquadRetreatWithDoctrine(
            TheaterDoctrine.BLITZ, SquadState.FOCUSED_PUSH, 50f, 100f, 0f, false));
        assertFalse(TacticalDoctrinePolicy.shouldSquadRetreatWithDoctrine(
            TheaterDoctrine.ALL_IN_GAMBLE, SquadState.FOCUSED_PUSH, 50f, 100f, 0f, false));
        assertTrue(TacticalDoctrinePolicy.shouldSquadRetreatWithDoctrine(
            TheaterDoctrine.ALL_IN_GAMBLE, SquadState.FOCUSED_PUSH, 30f, 100f, 0f, false));
    }

    @Test
    void oscillationAwareChurnIgnoresNormalBuildingAndSpikesOnWallToggling(){
        TacticalFieldGrid grid = new TacticalFieldGrid();
        grid.resize(32, 32);
        grid.beginBackBufferWrite();
        for(int cy = 0; cy < grid.getGridHeight(); cy++){
            for(int cx = 0; cx < grid.getGridWidth(); cx++){
                grid.setBackCellFlags(cx, cy, TacticalDomain.PASS_GROUND | TacticalDomain.PASS_LEGS | TacticalDomain.PASS_HOVER);
            }
        }
        grid.commitBackBuffer();

        float normalX = grid.cellToWorldX(2);
        float normalY = grid.cellToWorldY(2);
        // Normal one-way construction of 2 blocks in same area should stay mild (< 18 heat)
        grid.recordBuildChurnEvent(normalX, normalY, false, 20f);
        grid.recordBuildChurnEvent(normalX, normalY, false, 20f);
        float normalHeat = grid.getBaitSuspicion(2, 2);

        float toggleX = grid.cellToWorldX(6);
        float toggleY = grid.cellToWorldY(6);
        // Wall-juggling oscillation (build -> break -> build) must spike sharply (> 65 heat)
        grid.recordBuildChurnEvent(toggleX, toggleY, false, 20f);
        grid.recordBuildChurnEvent(toggleX, toggleY, true, 20f);
        grid.recordBuildChurnEvent(toggleX, toggleY, false, 20f);
        float toggleHeat = grid.getBaitSuspicion(6, 6);

        assertTrue(normalHeat < 18f, "Normal one-way building should not trigger false bait suspicion: " + normalHeat);
        assertTrue(toggleHeat > 65f, "Build/deconstruct toggling must spike bait suspicion: " + toggleHeat);
    }

    @Test
    void safeStagingPointWalksOutsideActiveTurretFireZone(){
        TacticalFieldGrid grid = new TacticalFieldGrid();
        grid.resize(80, 40);
        grid.beginBackBufferWrite();
        for(int cy = 0; cy < grid.getGridHeight(); cy++){
            for(int cx = 0; cx < grid.getGridWidth(); cx++){
                grid.setBackCellFlags(cx, cy, TacticalDomain.PASS_GROUND | TacticalDomain.PASS_LEGS | TacticalDomain.PASS_HOVER);
            }
        }
        // Player core at cell (18, 5) surrounded by heavy turret ring extending 260 world units (~8 cells)
        float targetX = grid.cellToWorldX(18);
        float targetY = grid.cellToWorldY(5);
        grid.stampBackThreatCircle(targetX, targetY, 260f, 180f, 0f, false, false);
        grid.commitBackBuffer();

        float approachX = grid.cellToWorldX(2);
        float approachY = grid.cellToWorldY(5);
        float[] stagingXY = new float[2];
        grid.findSafeStagingPoint(
            TacticalDomain.GROUND, approachX, approachY, targetX, targetY,
            TacticalDoctrinePolicy.STAGING_STANDOFF_WORLD, stagingXY
        );

        int scx = grid.worldToCellX(stagingXY[0]);
        int scy = grid.worldToCellY(stagingXY[1]);
        float stagingThreat = grid.getThreatForDomain(TacticalDomain.GROUND, scx, scy);
        assertTrue(stagingThreat <= 12f,
            "Staging point must walk back outside player turret fire zone, got threat=" + stagingThreat);
        assertTrue(Math.hypot(stagingXY[0] - targetX, stagingXY[1] - targetY) > 250f,
            "Staging point must stand farther back than 260u turret kill zone");
    }
}
