package mindustry.ai.tactical;

import mindustry.ai.tactical.TacticalDoctrinePolicy.*;
import mindustry.ai.tactical.TacticalFieldGrid.*;
import mindustry.ai.tactical.TacticalMicroPolicy.*;
import mindustry.ai.tactical.TacticalPathSolver.*;
import mindustry.ai.tactical.TacticalStrategyPolicy.*;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure-Java JUnit 5 unit tests for Experimental Tactical AI v2.0 Stage 1 & Revision #1:
 * - Amplified 4-doctrine attitude separation (BLITZ vs OVERWHELM_SIEGE vs ECONOMIC_RAID vs ALL_IN_GAMBLE).
 * - Five v2 TacticalArchetypes layered cleanly atop v1 SquadRole/TacticalDomain.
 * - Multi-factor intelligent retreat (open-breach naked-core rush exemption even at 100% core HP,
 *   breakthrough momentum gate, effective-HP blending).
 * - Combat-locked dynamic regrouping & one-way hot reinforcement safety.
 * - Dual-domain blind-spot core vulnerability & 2.0s confirmed outgoing player thrust tracking.
 * - Hot breach tracking with local casualty suppression & corridor threat sampling.
 * - Single-unit micro policies: static turret outrange poking, T3-T5 wounded rotation hysteresis,
 *   safe back-fire support positioning, layered standoff, and anti-kite wing flanking.
 */
public class TacticalAIV2Stage1Tests{

    @Test
    void fourDoctrinesExhibitSharplyDistinctCombatAttitudes(){
        // Rally mass & tempo separation: BLITZ tiny & fast << OVERWHELM_SIEGE massive & patient
        assertTrue(TheaterDoctrine.BLITZ.rallySizeMult <= 0.65f);
        assertTrue(TheaterDoctrine.OVERWHELM_SIEGE.rallySizeMult >= 1.40f);
        assertTrue(TheaterDoctrine.BLITZ.rallyTimeMult < TheaterDoctrine.OVERWHELM_SIEGE.rallyTimeMult * 0.50f);

        // Retreat nerve separation: ECONOMIC_RAID slippery < BLITZ < OVERWHELM_SIEGE < ALL_IN_GAMBLE
        assertTrue(TheaterDoctrine.ECONOMIC_RAID.retreatLossRatio < TheaterDoctrine.BLITZ.retreatLossRatio);
        assertTrue(TheaterDoctrine.BLITZ.retreatLossRatio < TheaterDoctrine.OVERWHELM_SIEGE.retreatLossRatio);
        assertTrue(TheaterDoctrine.OVERWHELM_SIEGE.retreatLossRatio < TheaterDoctrine.ALL_IN_GAMBLE.retreatLossRatio);

        // Pathing threat boldness: ALL_IN_GAMBLE & OVERWHELM_SIEGE push bold; ECONOMIC_RAID skirts wide
        float siegeThreatW = TacticalDoctrinePolicy.computeEffectiveThreatWeight(
            SquadRole.ASSAULT, TacticalArchetype.MAIN_PUSH, TheaterDoctrine.OVERWHELM_SIEGE, SquadState.FOCUSED_PUSH, false);
        float raidThreatW = TacticalDoctrinePolicy.computeEffectiveThreatWeight(
            SquadRole.ASSAULT, TacticalArchetype.HARASS, TheaterDoctrine.ECONOMIC_RAID, SquadState.FLANK_RAID, false);
        float allInThreatW = TacticalDoctrinePolicy.computeEffectiveThreatWeight(
            SquadRole.ASSAULT, TacticalArchetype.DECAPITATE, TheaterDoctrine.ALL_IN_GAMBLE, SquadState.FOCUSED_PUSH, true);
        assertTrue(allInThreatW < siegeThreatW);
        assertTrue(raidThreatW > siegeThreatW * 3.0f, "ECONOMIC_RAID should strongly detour compared to OVERWHELM_SIEGE");

        // Full-stage coordination: OVERWHELM_SIEGE & ECONOMIC_RAID unlock even on early intensity (0.15)
        assertTrue(TacticalDoctrinePolicy.shouldEnableMultiSquadCoordination(0.15f, TheaterDoctrine.OVERWHELM_SIEGE, 2));
        assertTrue(TacticalDoctrinePolicy.shouldEnableMultiSquadCoordination(0.15f, TheaterDoctrine.ECONOMIC_RAID, 2));
        assertFalse(TacticalDoctrinePolicy.shouldEnableMultiSquadCoordination(0.15f, TheaterDoctrine.ALL_IN_GAMBLE, 3));
    }

    @Test
    void multiFactorRetreatCommitsCoreRushThroughOpenBreachEvenAtFullCoreHp(){
        RetreatContext ctx = new RetreatContext();
        // Scenario matching user's screenshot: T5 air squad paid 50% casualties breaching outer AA ring,
        // now 160u from a 100%-HP core with wide-open AA corridor (threat=12) -> MUST NOT RETREAT!
        ctx.doctrine = TheaterDoctrine.BLITZ;
        ctx.archetype = TacticalArchetype.DECAPITATE;
        ctx.state = SquadState.FLANK_RAID;
        ctx.currentCombatPower = 40f;
        ctx.peakCombatPower = 80f;
        ctx.currentEffectiveHp = 22000f;
        ctx.peakEffectiveHp = 44000f;
        ctx.stalledSec = 0.5f;
        ctx.finishingLowHpCore = false; // Core is still 100% HP!
        ctx.distToNearestPlayerCore = 160f;
        ctx.corridorThreatToCore = 12f;
        ctx.nearHotBreach = true;

        assertEquals(RetreatVerdict.COMMIT_CORE_RUSH, TacticalDoctrinePolicy.evaluateRetreatDecision(ctx),
            "Squad facing an open corridor to a nearby core must rush the core even at 100% core HP");

        // Active breakthrough momentum (just destroyed turrets, not stalled) tolerates 50% loss without aborting
        ctx.reset();
        ctx.doctrine = TheaterDoctrine.OVERWHELM_SIEGE;
        ctx.archetype = TacticalArchetype.MAIN_PUSH;
        ctx.state = SquadState.FOCUSED_PUSH;
        ctx.currentCombatPower = 40f;
        ctx.peakCombatPower = 80f;
        ctx.currentEffectiveHp = 18000f;
        ctx.peakEffectiveHp = 32000f;
        ctx.stalledSec = 1.0f;
        ctx.recentKillMomentumSec = 3.0f;
        ctx.distToNearestPlayerCore = 650f;
        ctx.corridorThreatToCore = 240f;
        assertEquals(RetreatVerdict.CONTINUE, TacticalDoctrinePolicy.evaluateRetreatDecision(ctx));

        // Stalled fruitless meat-grinder with no kill momentum triggers clean RETREAT
        ctx.recentKillMomentumSec = 0f;
        ctx.stalledSec = 14.0f;
        assertEquals(RetreatVerdict.RETREAT, TacticalDoctrinePolicy.evaluateRetreatDecision(ctx));
    }

    @Test
    void combatLockPreventsMidFightDisruptionWhileAllowingSafeHotReinforcement(){
        // Active fighting squad with combat lock cannot be split/reassigned
        assertFalse(TacticalStrategyPolicy.canRegroupOrReassign(SquadState.FOCUSED_PUSH, true, 10f));
        assertFalse(TacticalStrategyPolicy.canRegroupOrReassign(SquadState.RETREAT, true, 5f));
        // Freshly retreating squad still taking fire waits 2.5s before regrouping
        assertFalse(TacticalStrategyPolicy.canRegroupOrReassign(SquadState.RETREAT, false, 1.0f));
        // Safe RALLY or disengaged RETREAT squad can regroup cleanly
        assertTrue(TacticalStrategyPolicy.canRegroupOrReassign(SquadState.RALLY, false, 0f));
        assertTrue(TacticalStrategyPolicy.canRegroupOrReassign(SquadState.RETREAT, false, 3.0f));

        // One-way hot reinforcement succeeds for nearby healthy pushing squad of same domain
        assertTrue(TacticalStrategyPolicy.canHotReinforceSquad(
            SquadState.FOCUSED_PUSH, true, true, 3, 6, 300f, 0.80f));
        // Refuses cross-domain, full squad, distant squad, or nearly dead squad
        assertFalse(TacticalStrategyPolicy.canHotReinforceSquad(
            SquadState.FOCUSED_PUSH, false, true, 3, 6, 300f, 0.80f));
        assertFalse(TacticalStrategyPolicy.canHotReinforceSquad(
            SquadState.FOCUSED_PUSH, true, true, 6, 6, 300f, 0.80f));
        assertFalse(TacticalStrategyPolicy.canHotReinforceSquad(
            SquadState.FOCUSED_PUSH, true, true, 3, 6, 300f, 0.30f));
    }

    @Test
    void dualDomainCoreScoringAndHotBreachSuppressCasualtyFear(){
        TacticalFieldGrid grid = new TacticalFieldGrid();
        grid.resize(48, 48);
        grid.beginBackBufferWrite();
        for(int cy = 0; cy < grid.getGridHeight(); cy++){
            for(int cx = 0; cx < grid.getGridWidth(); cx++){
                grid.setBackCellFlags(cx, cy, TacticalDomain.PASS_GROUND | TacticalDomain.PASS_AIR);
            }
        }
        // Heavy ground turrets at (4, 6), wide-open corridor from (6, 6) to (10, 6)
        grid.stampBackThreatCircle(grid.cellToWorldX(4), grid.cellToWorldY(6), 48f, 220f, 0f, false, false);
        grid.commitBackBuffer();

        // Corridor threat: open AIR corridor to core is 0, blocked GROUND corridor is high
        float openAirCorridor = grid.sampleCorridorThreat(
            TacticalDomain.AIR,
            grid.cellToWorldX(6), grid.cellToWorldY(6),
            grid.cellToWorldX(10), grid.cellToWorldY(6));
        float heavyGroundCorridor = grid.sampleCorridorThreat(
            TacticalDomain.GROUND,
            grid.cellToWorldX(2), grid.cellToWorldY(6),
            grid.cellToWorldX(5), grid.cellToWorldY(6));
        assertEquals(0f, openAirCorridor, 1e-4f);
        assertTrue(heavyGroundCorridor > 120f);

        // Casualty at breach cell gets suppressed once HotBreach is recorded
        float bx = grid.cellToWorldX(6);
        float by = grid.cellToWorldY(6);
        grid.recordCasualty(bx, by, 180f);
        float beforeBreach = grid.getEffectiveCasualty(6, 6, TacticalDomain.AIR);
        grid.recordHotBreach(bx, by, false, true, 160f);
        float afterBreach = grid.getEffectiveCasualty(6, 6, TacticalDomain.AIR);
        assertTrue(afterBreach < beforeBreach * 0.10f, "Hot breach must suppress stale casualty fear");
        assertNotNull(grid.findBestHotBreach(TacticalDomain.AIR, bx + 96f, by, 320f));
        assertNull(grid.findBestHotBreach(TacticalDomain.GROUND, bx + 96f, by, 320f));

        // Dual-domain core vulnerability strongly favors AA-blind core over AA-fortified core
        float aaBlindScore = TacticalStrategyPolicy.scorePlayerCoreVulnerabilityDualDomain(
            TacticalFieldGrid.VALUE_CORE, 5f, 180f, 0f, 400f, true);
        float aaHeavyScore = TacticalStrategyPolicy.scorePlayerCoreVulnerabilityDualDomain(
            TacticalFieldGrid.VALUE_CORE, 180f, 10f, 0f, 400f, false);
        assertTrue(aaBlindScore > aaHeavyScore * 15f);
    }

    @Test
    void outgoingThrustClustersEnforceTwoSecondConfirmDelayAndInterceptDecisions(){
        TacticalFieldGrid grid = new TacticalFieldGrid();
        grid.resize(64, 64);

        // Simulate 4 consecutive 0.5s scan ticks (= 2.0s sustained outgoing player assault)
        for(int tick = 0; tick < 4; tick++){
            grid.beginThrustCapture();
            grid.addOutgoingHostileSample(200f + tick * 12f, 200f, 520f, 200f, 95f, true);
            grid.addOutgoingHostileSample(220f + tick * 12f, 210f, 520f, 200f, 85f, true);
            grid.commitThrustClusters(0.5f);
            if(tick < 2){
                assertEquals(0, grid.getConfirmedThrustClusterCount(),
                    "Outgoing thrust must NOT confirm before 2.0s delay (tick " + tick + ")");
            }
        }
        assertEquals(1, grid.getConfirmedThrustClusterCount(), "Sustained 2.0s thrust must confirm");
        HostileThrustCluster cl = grid.getThrustCluster(0);
        assertTrue(cl.isConfirmed());
        assertTrue(cl.isAirDominant());

        // Confirmed thrust toward CRITICAL own core -> EARLY_RECALL_DEFENSE
        assertEquals(InterceptDecision.EARLY_RECALL_DEFENSE, TacticalStrategyPolicy.evaluateInterceptOpportunity(
            true, 180f, true, CoreImportance.CRITICAL, 680f, 350f, 4f));
        // Confirmed isolated raiding force in open field -> MID_ROUTE_INTERCEPT
        assertEquals(InterceptDecision.MID_ROUTE_INTERCEPT, TacticalStrategyPolicy.evaluateInterceptOpportunity(
            true, 140f, false, CoreImportance.OUTPOST, 900f, 320f, 4f));
        // Massive player army far from player core -> COUNTER_STRIKE_WINDOW
        assertEquals(InterceptDecision.COUNTER_STRIKE_WINDOW, TacticalStrategyPolicy.evaluateInterceptOpportunity(
            true, 280f, false, CoreImportance.OUTPOST, 800f, 520f, 4f));
    }

    @Test
    void v2MicroPoliciesHandleOutrangePokingWoundedRotationAndSafeSupportOffset(){
        // Static turret outrange poking: unit range 240 vs turret range 160 -> KITE_BACK if inside 170, HOLD at 200
        assertEquals(KiteAction.KITE_BACK, TacticalMicroPolicy.evaluateTurretOutrangeAction(
            SquadState.FOCUSED_PUSH, TacticalArchetype.SKIRMISH_KITE, false, false, false,
            240f, 160f, true, 150f));
        assertEquals(KiteAction.HOLD, TacticalMicroPolicy.evaluateTurretOutrangeAction(
            SquadState.FOCUSED_PUSH, TacticalArchetype.SKIRMISH_KITE, false, false, false,
            240f, 160f, true, 200f));
        assertEquals(KiteAction.ADVANCE, TacticalMicroPolicy.evaluateTurretOutrangeAction(
            SquadState.FOCUSED_PUSH, TacticalArchetype.SKIRMISH_KITE, false, false, false,
            240f, 160f, true, 238f));

        // T3-T5 wounded rotation hysteresis: enters at <=32%, stays rotating at 50%, exits at >=62%
        assertTrue(TacticalMicroPolicy.evaluateWoundedRotation(false, 5, false, false, false, 0.30f, 0.32f, 2, 0.0f));
        assertTrue(TacticalMicroPolicy.evaluateWoundedRotation(true, 5, false, false, false, 0.50f, 0.32f, 2, 0.25f));
        assertFalse(TacticalMicroPolicy.evaluateWoundedRotation(true, 5, false, false, false, 0.64f, 0.32f, 2, 0.25f));
        // T1/T2 never rotate; last survivor never rotates; 40% cap prevents full collapse
        assertFalse(TacticalMicroPolicy.evaluateWoundedRotation(false, 2, false, false, false, 0.20f, 0.32f, 5, 0.0f));
        assertFalse(TacticalMicroPolicy.evaluateWoundedRotation(false, 5, false, false, false, 0.20f, 0.32f, 0, 0.0f));
        assertFalse(TacticalMicroPolicy.evaluateWoundedRotation(false, 4, false, false, false, 0.20f, 0.32f, 2, 0.45f));

        // Support safe position places healer strictly behind ally away from threat
        float[] pos = new float[2];
        TacticalMicroPolicy.computeSupportSafePosition(100f, 100f, 200f, 100f, 40f, pos);
        assertEquals(60f, pos[0], 1e-4f);
        assertEquals(100f, pos[1], 1e-4f);

        // V2 focus fire boosts CORE strongly for DECAPITATE + ALL_IN_GAMBLE + open breach
        float decapCore = TacticalMicroPolicy.scoreBuildingFocusPriorityV2(
            SquadRole.AIR_RAIDER, TacticalArchetype.DECAPITATE, TheaterDoctrine.ALL_IN_GAMBLE,
            BuildingCategory.CORE, 1f, 0f, 120f, true);
        float harassCore = TacticalMicroPolicy.scoreBuildingFocusPriorityV2(
            SquadRole.AIR_RAIDER, TacticalArchetype.HARASS, TheaterDoctrine.ECONOMIC_RAID,
            BuildingCategory.CORE, 1f, 0f, 120f, false);
        assertTrue(decapCore > harassCore + 150f);
    }

    @Test
    void bugfixRegressionsEvictionIsolationAndNarrowOutrangeBand(){
        // 1. HotBreach 5th-slot eviction must NOT inherit evicted slot's domainMask or threatDrop
        TacticalFieldGrid grid = new TacticalFieldGrid();
        grid.resize(64, 64);
        grid.recordHotBreach(100f, 100f, false, true, 300f); // air-only, strong
        grid.recordHotBreach(400f, 100f, false, true, 260f);
        grid.recordHotBreach(700f, 100f, false, true, 240f);
        grid.recordHotBreach(1000f, 100f, false, true, 90f); // weakest -> will be evicted
        // 5th breach is GROUND-only with modest drop 45f at a distant location
        grid.recordHotBreach(100f, 1000f, true, false, 45f);
        HotBreach groundFound = grid.findBestHotBreach(TacticalDomain.GROUND, 120f, 1000f, 160f);
        HotBreach airLeakCheck = grid.findBestHotBreach(TacticalDomain.AIR, 120f, 1000f, 160f);
        assertNotNull(groundFound, "Newly evicted slot must store the new GROUND breach");
        assertNull(airLeakCheck, "Evicted AIR domain bit must NOT leak onto the new GROUND-only breach");
        assertEquals(45f, groundFound.threatDrop, 1e-4f, "Evicted threatDrop must NOT leak onto new breach");

        // 2. HostileThrustCluster 5th-slot eviction must reset confirmedSec and target coordinates
        TacticalFieldGrid thrustGrid = new TacticalFieldGrid();
        thrustGrid.resize(64, 64);
        for(int tick = 0; tick < 5; tick++){
            thrustGrid.beginThrustCapture();
            thrustGrid.addOutgoingHostileSample(100f, 100f, 500f, 100f, 200f, true);
            thrustGrid.addOutgoingHostileSample(100f, 500f, 500f, 500f, 180f, true);
            thrustGrid.addOutgoingHostileSample(100f, 900f, 500f, 900f, 160f, true);
            thrustGrid.addOutgoingHostileSample(100f, 1300f, 500f, 1300f, 60f, true); // weakest
            thrustGrid.commitThrustClusters(0.5f);
        }
        assertEquals(4, thrustGrid.getConfirmedThrustClusterCount(), "All 4 sustained clusters should confirm");

        // Replace the 4th cluster with a brand-new cluster at (1400, 1400) heading to (1800, 1400)
        thrustGrid.beginThrustCapture();
        thrustGrid.addOutgoingHostileSample(100f, 100f, 500f, 100f, 200f, true);
        thrustGrid.addOutgoingHostileSample(100f, 500f, 500f, 500f, 180f, true);
        thrustGrid.addOutgoingHostileSample(100f, 900f, 500f, 900f, 160f, true);
        thrustGrid.addOutgoingHostileSample(1400f, 1400f, 1800f, 1400f, 120f, false);
        thrustGrid.commitThrustClusters(0.5f);

        assertEquals(3, thrustGrid.getConfirmedThrustClusterCount(),
            "Brand-new cluster evicting an old confirmed slot must NOT bypass the 2.0s confirm delay");
        HostileThrustCluster newCl = null;
        for(int i = 0; i < TacticalFieldGrid.MAX_THRUST_CLUSTERS; i++){
            HostileThrustCluster c = thrustGrid.getThrustCluster(i);
            if(c.active && c.centroidX > 1000f){
                newCl = c;
                break;
            }
        }
        assertNotNull(newCl);
        assertFalse(newCl.isConfirmed(), "Newly evicted thrust cluster must start unconfirmed");
        assertEquals(1800f, newCl.predTargetX, 1e-3f, "Evicted cluster predTargetX must NOT blend into new cluster");
        assertEquals(1400f, newCl.predTargetY, 1e-3f, "Evicted cluster predTargetY must NOT blend into new cluster");

        // 3. Narrow-margin turret outrange (unit 240 vs turret 220): must not collapse into KITE/ADVANCE thrash
        assertEquals(KiteAction.HOLD, TacticalMicroPolicy.evaluateTurretOutrangeAction(
            SquadState.FOCUSED_PUSH, TacticalArchetype.SKIRMISH_KITE, false, false, false,
            240f, 220f, true, 215f));
        assertEquals(KiteAction.ADVANCE, TacticalMicroPolicy.evaluateTurretOutrangeAction(
            SquadState.FOCUSED_PUSH, TacticalArchetype.SKIRMISH_KITE, false, false, false,
            240f, 220f, true, 232f));
    }

    @Test
    void fiveArchetypeClassificationFormationLayeringAndAntiKitePinch(){
        // All 5 archetypes produced cleanly with cap enforcement for FIELD_REPAIR
        assertEquals(TacticalArchetype.FIELD_REPAIR, TacticalStrategyPolicy.classifyTacticalArchetype(
            SquadRole.ASSAULT, TacticalDomain.AIR, TierBracket.STRIKE, true, true, false,
            1.0f, 1.0f, 1.0f, 1, 0, 0, 0));
        assertEquals(TacticalArchetype.MAIN_PUSH, TacticalStrategyPolicy.classifyTacticalArchetype(
            SquadRole.ASSAULT, TacticalDomain.AIR, TierBracket.STRIKE, true, true, false,
            1.0f, 1.0f, 1.0f, 1, 0, 0, 2), "At most 2 dedicated FIELD_REPAIR stations should be formed");
        assertEquals(TacticalArchetype.DECAPITATE, TacticalStrategyPolicy.classifyTacticalArchetype(
            SquadRole.AIR_RAIDER, TacticalDomain.AIR, TierBracket.HEAVY, false, true, true,
            1.0f, 1.0f, 1.0f, 1, 0, 0, 0));
        assertEquals(TacticalArchetype.HARASS, TacticalStrategyPolicy.classifyTacticalArchetype(
            SquadRole.AIR_RAIDER, TacticalDomain.AIR, TierBracket.SWARM, false, false, false,
            0.8f, 1.6f, 1.0f, 1, 1, 0, 0));
        assertEquals(TacticalArchetype.SKIRMISH_KITE, TacticalStrategyPolicy.classifyTacticalArchetype(
            SquadRole.ARTILLERY, TacticalDomain.GROUND, TierBracket.STRIKE, false, false, false,
            0.9f, 1.0f, 1.2f, 1, 0, 0, 0));
        assertEquals(TacticalArchetype.MAIN_PUSH, TacticalStrategyPolicy.classifyTacticalArchetype(
            SquadRole.ASSAULT, TacticalDomain.GROUND, TierBracket.HEAVY, false, false, false,
            1.0f, 1.0f, 1.0f, 0, 0, 0, 0));

        // Formation standoff layering: brawler < frontline main-push < mid-range < sniper / support
        float brawler = TacticalMicroPolicy.computeFormationLayerStandoffRatio(TacticalArchetype.MAIN_PUSH, 80f, false);
        float frontTank = TacticalMicroPolicy.computeFormationLayerStandoffRatio(TacticalArchetype.MAIN_PUSH, 140f, false);
        float midUnit = TacticalMicroPolicy.computeFormationLayerStandoffRatio(TacticalArchetype.DECAPITATE, 180f, false);
        float sniper = TacticalMicroPolicy.computeFormationLayerStandoffRatio(TacticalArchetype.SKIRMISH_KITE, 240f, false);
        float support = TacticalMicroPolicy.computeFormationLayerStandoffRatio(TacticalArchetype.MAIN_PUSH, 120f, true);
        assertTrue(brawler < frontTank && frontTank < midUnit && midUnit < sniper && sniper <= support);

        // Anti-kite wing flank splits even/odd unit IDs deterministically to +24 / -24 deg and zeroes outside band
        assertEquals(24f, TacticalMicroPolicy.computeAntiKiteFlankAngleDeg(10, true, 160f, 140f), 1e-4f);
        assertEquals(-24f, TacticalMicroPolicy.computeAntiKiteFlankAngleDeg(11, true, 160f, 140f), 1e-4f);
        assertEquals(0f, TacticalMicroPolicy.computeAntiKiteFlankAngleDeg(10, false, 160f, 140f), 1e-4f);
        assertEquals(0f, TacticalMicroPolicy.computeAntiKiteFlankAngleDeg(10, true, 90f, 140f), 1e-4f);

        // Constructing player defense outranks standard production / walls in v2 focus fire
        float constructingScore = TacticalMicroPolicy.scoreBuildingFocusPriorityV2(
            SquadRole.ASSAULT, TacticalArchetype.MAIN_PUSH, TheaterDoctrine.OVERWHELM_SIEGE,
            BuildingCategory.CONSTRUCTING_DEFENSE, 0.5f, 0f, 120f, false);
        float prodScore = TacticalMicroPolicy.scoreBuildingFocusPriorityV2(
            SquadRole.ASSAULT, TacticalArchetype.MAIN_PUSH, TheaterDoctrine.OVERWHELM_SIEGE,
            BuildingCategory.PRODUCTION, 0.5f, 0f, 120f, false);
        assertTrue(constructingScore > prodScore + 60f);
    }

    @Test
    void hotBreachSuppressesAStarCasualtyWallAndOpensFollowUpCorridor(){
        TacticalFieldGrid grid = new TacticalFieldGrid();
        grid.resize(80, 80); // 20 x 20 coarse cells
        grid.beginBackBufferWrite();
        for(int cy = 0; cy < grid.getGridHeight(); cy++){
            for(int cx = 0; cx < grid.getGridWidth(); cx++){
                grid.setBackCellFlags(cx, cy, TacticalDomain.PASS_GROUND | TacticalDomain.PASS_AIR);
            }
        }
        grid.commitBackBuffer();

        // Build a full-height casualty wall across x=10 (all y=0..19) simulating heavy losses while breaching
        for(int cy = 0; cy < grid.getGridHeight(); cy++){
            grid.recordCasualty(grid.cellToWorldX(10), grid.cellToWorldY(cy), 220f);
        }

        TacticalPathSolver solver = new TacticalPathSolver();
        TacticalPathResult before = new TacticalPathResult();
        TacticalPathResult after = new TacticalPathResult();
        float sx = grid.cellToWorldX(3), sy = grid.cellToWorldY(10);
        float gx = grid.cellToWorldX(16), gy = grid.cellToWorldY(10);

        assertTrue(solver.findPath(grid, TacticalDomain.AIR, sx, sy, gx, gy, 1.0f, 1.5f, 1.0f, before));
        // Now a hot AIR breach opens at (10, 10)
        grid.recordHotBreach(grid.cellToWorldX(10), grid.cellToWorldY(10), false, true, 180f);
        assertTrue(solver.findPath(grid, TacticalDomain.AIR, sx, sy, gx, gy, 1.0f, 1.5f, 1.0f, after));

        assertTrue(after.totalCost < before.totalCost * 0.45f,
            "Hot breach must dramatically cut A* cost through the opened defense corridor ("
                + before.totalCost + " -> " + after.totalCost + ")");
    }

    @Test
    void coarseCellTraversabilityRejectsDiagonalWallAndThinNavalCrack(){
        // 1. Diagonal solid wall (0,0),(1,1),(2,2),(3,3) blocked -> 12 open tiles touching every row & col,
        //    yet physically splits the 4x4 cell into two disconnected triangles! Must be REJECTED.
        int diagBlocked = 0xFFFF & ~((1 << 0) | (1 << 5) | (1 << 10) | (1 << 15));
        assertFalse(TacticalFieldGrid.isCoarseCellTraversable(diagBlocked, 4, 4, 6, false),
            "Diagonal wall splitting a 4x4 cell must not be falsely marked passable");

        // 2. Thin 1-tile cross slit (7 open tiles, no 2x2 block): passable for narrow ground, REJECTED for NAVAL
        int thinCross = (1 << 1) | (1 << 5) | (1 << 9) | (1 << 13) | (1 << 4) | (1 << 6) | (1 << 7);
        assertTrue(TacticalFieldGrid.isCoarseCellTraversable(thinCross, 4, 4, 6, false),
            "1-tile ground passage should stay traversable for ground units");
        assertFalse(TacticalFieldGrid.isCoarseCellTraversable(thinCross, 4, 4, 7, true),
            "1-tile coastal crack without a 2x2 open block must be rejected for naval hulls");

        // 3. 2-tile wide vertical naval canal (8 open tiles, multiple 2x2 blocks) -> ACCEPTED for NAVAL
        int navalCanal = (1 << 1) | (1 << 2) | (1 << 5) | (1 << 6) | (1 << 9) | (1 << 10) | (1 << 13) | (1 << 14);
        assertTrue(TacticalFieldGrid.isCoarseCellTraversable(navalCanal, 4, 4, 7, true),
            "2-tile wide water channel must be passable for NAVAL");

        // 4. Genuine 3x3 inner cliff corner (bottom row + right col solid, top-left 3x3 open = 9 tiles) -> ACCEPTED
        int cliffCorner = (1 << 4) | (1 << 5) | (1 << 6) | (1 << 8) | (1 << 9) | (1 << 10) | (1 << 12) | (1 << 13) | (1 << 14);
        assertTrue(TacticalFieldGrid.isCoarseCellTraversable(cliffCorner, 4, 4, 6, false),
            "Wide 3x3 inner cliff corner turn must stay passable");
    }

    @Test
    void navalAndGroundSafeAnchorSnapsOffDryLandAndImpassableStagingLine(){
        TacticalFieldGrid grid = new TacticalFieldGrid();
        grid.resize(80, 80); // 20 x 20 coarse cells
        grid.beginBackBufferWrite();
        for(int cy = 0; cy < grid.getGridHeight(); cy++){
            for(int cx = 0; cx < grid.getGridWidth(); cx++){
                // Left half (cx <= 7) is open sea (NAVAL), right half (cx >= 8) is dry land (GROUND)
                int flags = TacticalDomain.PASS_AIR | (cx <= 7 ? TacticalDomain.PASS_NAVAL : TacticalDomain.PASS_GROUND);
                grid.setBackCellFlags(cx, cy, flags);
            }
        }
        grid.commitBackBuffer();

        // Inland core at cx=11, cy=10: nearest NAVAL cell must snap onto water (cx <= 7), never dry land
        int[] outCell = new int[2];
        assertTrue(grid.findNearestPassableCell(TacticalDomain.NAVAL, grid.cellToWorldX(11), grid.cellToWorldY(10), 10, outCell));
        assertTrue(outCell[0] <= 7 && grid.canPass(TacticalDomain.NAVAL, outCell[0], outCell[1]),
            "Naval safe anchor must snap onto navigable water cell, got cx=" + outCell[0]);

        // findSafeStagingPoint when straight line from approach (cx=2) to target (cx=18) has impassable stretch:
        // make all cells between cx=4..18 impassable for NAVAL so straight-line samples all fail
        grid.beginBackBufferWrite();
        for(int cy = 0; cy < grid.getGridHeight(); cy++){
            for(int cx = 0; cx < grid.getGridWidth(); cx++){
                int flags = TacticalDomain.PASS_AIR | (cx <= 2 ? TacticalDomain.PASS_NAVAL : TacticalDomain.PASS_GROUND);
                grid.setBackCellFlags(cx, cy, flags);
            }
        }
        grid.commitBackBuffer();

        float approachX = grid.cellToWorldX(1);
        float approachY = grid.cellToWorldY(10);
        float[] stageOut = new float[2];
        grid.findSafeStagingPoint(
            TacticalDomain.NAVAL, approachX, approachY,
            grid.cellToWorldX(18), grid.cellToWorldY(10), 120f, stageOut
        );
        assertEquals(approachX, stageOut[0], 1e-3f, "Impassable straight-line staging must fall back to passable approachX");
        assertEquals(approachY, stageOut[1], 1e-3f, "Impassable straight-line staging must fall back to passable approachY");
    }

    @Test
    void navalPathSolverSnapsToCoastWithinEightCellsAndTracksBreachCountInO1(){
        TacticalFieldGrid grid = new TacticalFieldGrid();
        grid.resize(80, 80); // 20 x 20 coarse cells
        grid.beginBackBufferWrite();
        for(int cy = 0; cy < grid.getGridHeight(); cy++){
            for(int cx = 0; cx < grid.getGridWidth(); cx++){
                // Water on cx <= 9, dry land on cx >= 10
                int flags = TacticalDomain.PASS_AIR | (cx <= 9 ? TacticalDomain.PASS_NAVAL : TacticalDomain.PASS_GROUND);
                grid.setBackCellFlags(cx, cy, flags);
            }
        }
        grid.commitBackBuffer();

        // Core sits 6 coarse cells inland (cx=15, cy=10): previously failed radius-3 snap; now routes to coast (cx=9)
        TacticalPathSolver solver = new TacticalPathSolver();
        TacticalPathResult res = new TacticalPathResult();
        assertTrue(solver.findPath(
            grid, TacticalDomain.NAVAL,
            grid.cellToWorldX(2), grid.cellToWorldY(10),
            grid.cellToWorldX(15), grid.cellToWorldY(10),
            1.0f, 1.0f, 1.0f, res
        ), "Naval A* must snap inland core target onto coast within 8 coarse cells instead of failing");
        assertTrue(res.length > 0);
        int endCx = grid.worldToCellX(res.worldX[res.length - 1]);
        assertTrue(endCx <= 9 && grid.canPass(TacticalDomain.NAVAL, endCx, grid.worldToCellY(res.worldY[res.length - 1])),
            "Naval path endpoint must lie on navigable coast, got cx=" + endCx);

        // Verify O(1) activeHotBreachCount stays exact across record & expiry
        assertEquals(0, grid.getActiveHotBreachCount());
        grid.recordHotBreach(grid.cellToWorldX(5), grid.cellToWorldY(5), true, false, 80f);
        assertEquals(1, grid.getActiveHotBreachCount());
        grid.decayHotBreaches(TacticalFieldGrid.HOT_BREACH_DURATION_SEC + 1f);
        assertEquals(0, grid.getActiveHotBreachCount());
    }
}

