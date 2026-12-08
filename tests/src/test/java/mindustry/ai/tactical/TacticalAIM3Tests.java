package mindustry.ai.tactical;

import mindustry.ai.tactical.TacticalMicroPolicy.*;
import mindustry.ai.tactical.TacticalStrategyPolicy.*;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure-Java JUnit 5 unit tests for Enemy Tactical AI Milestone 3:
 * - Role-differentiated siege focus fire (AIR_RAIDER -> power/pads; land -> repair/shields -> turrets).
 * - Anti-army focus fire (healers/shielders first, then T5/T4 threats, plus wounded finisher bonus).
 * - 88% ranged kiting standoff, DEFEND_BASE hold discipline, and special archetype preservation
 *   (bombers, suicide units, support escorts).
 * - O(1) AOE 2.5x anti-splash peer separation vs 1.15x compact spacing.
 * - Elastic synchronized march speed pacing.
 */
public class TacticalAIM3Tests{

    @Test
    void roleDifferentiatedSiegeFocusFireMatchesAirVsLandPriorities(){
        float dist = 120f;

        // AIR_RAIDER must prioritize power hubs/reactors & launch pads ahead of repair projectors & turrets
        float airConstructCore = TacticalMicroPolicy.scoreBuildingFocusPriority(
            SquadRole.AIR_RAIDER, BuildingCategory.CONSTRUCTING_CORE, 1f, 0f, dist);
        float airPower = TacticalMicroPolicy.scoreBuildingFocusPriority(
            SquadRole.AIR_RAIDER, BuildingCategory.POWER_HUB_OR_REACTOR, 1f, 0f, dist);
        float airLaunchPad = TacticalMicroPolicy.scoreBuildingFocusPriority(
            SquadRole.AIR_RAIDER, BuildingCategory.LAUNCH_PAD_OR_PORT, 1f, 0f, dist);
        float airRepair = TacticalMicroPolicy.scoreBuildingFocusPriority(
            SquadRole.AIR_RAIDER, BuildingCategory.REPAIR_OR_SHIELD, 1f, 0f, dist);
        float airTurret = TacticalMicroPolicy.scoreBuildingFocusPriority(
            SquadRole.AIR_RAIDER, BuildingCategory.ACTIVE_TURRET, 1f, 150f, dist);

        assertTrue(airConstructCore > airPower);
        assertTrue(airPower > airLaunchPad);
        assertTrue(airLaunchPad > airRepair);
        assertTrue(airLaunchPad > airTurret);

        // ASSAULT / ARTILLERY must strip repair/shield blocks first, then active turrets, then power
        float landRepair = TacticalMicroPolicy.scoreBuildingFocusPriority(
            SquadRole.ASSAULT, BuildingCategory.REPAIR_OR_SHIELD, 1f, 0f, dist);
        float landTurret = TacticalMicroPolicy.scoreBuildingFocusPriority(
            SquadRole.ASSAULT, BuildingCategory.ACTIVE_TURRET, 1f, 120f, dist);
        float landPower = TacticalMicroPolicy.scoreBuildingFocusPriority(
            SquadRole.ASSAULT, BuildingCategory.POWER_HUB_OR_REACTOR, 1f, 0f, dist);

        assertTrue(landRepair > landTurret);
        assertTrue(landTurret > landPower);

        // Wounded target gets finisher priority over identical full-HP building
        float woundedTurret = TacticalMicroPolicy.scoreBuildingFocusPriority(
            SquadRole.ARTILLERY, BuildingCategory.ACTIVE_TURRET, 0.20f, 120f, dist);
        assertTrue(woundedTurret > landTurret + 25f);
    }

    @Test
    void antiArmyFocusFireTargetsSupportUnitsFirstThenHighTierThreats(){
        float dist = 100f;
        float supportScore = TacticalMicroPolicy.scoreUnitFocusPriority(true, 2, 1f, 20f, dist);
        float t5Score = TacticalMicroPolicy.scoreUnitFocusPriority(false, 5, 1f, 200f, dist);
        float t4Score = TacticalMicroPolicy.scoreUnitFocusPriority(false, 4, 1f, 120f, dist);
        float t1Score = TacticalMicroPolicy.scoreUnitFocusPriority(false, 1, 1f, 25f, dist);
        float woundedT4Score = TacticalMicroPolicy.scoreUnitFocusPriority(false, 4, 0.15f, 120f, dist);

        assertTrue(supportScore > t4Score, "Support healers/shielders should outrank T4 combatants");
        assertTrue(t5Score > t4Score && t4Score > t1Score, "Higher tier combatants should outrank lower tiers");
        assertTrue(woundedT4Score > t4Score + 40f, "Severely wounded threat should attract finisher focus fire");
    }

    @Test
    void closeQuartersCombatUnitOutranksDistantRepairBlock(){
        // Point-blank hostile T2 combat unit (dist=32u) must draw immediate self-defense focus fire
        // instead of being ignored while squad shoots a distant repair projector (dist=180u).
        float pointBlankCombatUnit = TacticalMicroPolicy.scoreUnitFocusPriority(false, 2, 1f, 65f, 32f);
        float distantRepairBlock = TacticalMicroPolicy.scoreBuildingFocusPriority(
            SquadRole.ASSAULT, BuildingCategory.REPAIR_OR_SHIELD, 1f, 0f, 180f);

        assertTrue(pointBlankCombatUnit > distantRepairBlock,
            "Point-blank hostile combat unit must outrank distant repair projector");
    }

    @Test
    void rangedKitingHoldsAt88PercentBacksOffAt65PercentAndPreservesArchetypes(){
        float range = 200f;

        // Far outside range -> ADVANCE
        assertEquals(KiteAction.ADVANCE, TacticalMicroPolicy.evaluateKiteAction(
            SquadState.FOCUSED_PUSH, SquadRole.ARTILLERY, false, false, false, range, 220f, true));

        // Optimal 88% standoff (176u) -> HOLD
        assertEquals(KiteAction.HOLD, TacticalMicroPolicy.evaluateKiteAction(
            SquadState.FOCUSED_PUSH, SquadRole.ARTILLERY, false, false, false, range, 176f, true));

        // Enemy unit closing inside 65% range (110u) -> KITE_BACK
        assertEquals(KiteAction.KITE_BACK, TacticalMicroPolicy.evaluateKiteAction(
            SquadState.FOCUSED_PUSH, SquadRole.ASSAULT, false, false, false, range, 110f, true));

        // During DEFEND_BASE, hold the turret line instead of kiting away from the core
        assertEquals(KiteAction.HOLD, TacticalMicroPolicy.evaluateKiteAction(
            SquadState.DEFEND_BASE, SquadRole.ARTILLERY, false, false, false, range, 110f, true));

        // Special archetypes (suicide, bomber, support) and short-range brawlers never kite back
        assertEquals(KiteAction.ADVANCE, TacticalMicroPolicy.evaluateKiteAction(
            SquadState.FOCUSED_PUSH, SquadRole.ASSAULT, true, false, false, range, 80f, true));
        assertEquals(KiteAction.ADVANCE, TacticalMicroPolicy.evaluateKiteAction(
            SquadState.FOCUSED_PUSH, SquadRole.AIR_RAIDER, false, true, false, range, 80f, true));
        assertEquals(KiteAction.ADVANCE, TacticalMicroPolicy.evaluateKiteAction(
            SquadState.FOCUSED_PUSH, SquadRole.ASSAULT, false, false, true, range, 80f, true));
        assertEquals(KiteAction.ADVANCE, TacticalMicroPolicy.evaluateKiteAction(
            SquadState.FOCUSED_PUSH, SquadRole.ASSAULT, false, false, false, 80f, 40f, true));
    }

    @Test
    void aoeAntiSplashSpacingExpandsTo25xRadiusInsideHazardZone(){
        float normalSpacing = TacticalMicroPolicy.computeDesiredPeerSpacing(16f, 16f, false);
        float aoeSpacing = TacticalMicroPolicy.computeDesiredPeerSpacing(16f, 16f, true);

        assertEquals(16f * 1.15f, normalSpacing, 1e-4f);
        assertEquals(16f * 2.5f, aoeSpacing, 1e-4f);

        // Two peers 28 units apart: outside compact spacing (18.4), INSIDE AOE spacing (40.0)
        float[] safeSep = new float[2];
        float[] aoeSep = new float[2];
        TacticalMicroPolicy.accumulatePeerSeparation(128f, 100f, 16f, 100f, 100f, 16f, false, safeSep);
        TacticalMicroPolicy.accumulatePeerSeparation(128f, 100f, 16f, 100f, 100f, 16f, true, aoeSep);

        assertEquals(0f, safeSep[0], 1e-5f);
        assertEquals(0f, safeSep[1], 1e-5f);
        assertTrue(aoeSep[0] > 0.25f, "AOE hazard must push squadmate east away from peer");
        assertEquals(0f, aoeSep[1], 1e-5f);
    }

    @Test
    void elasticSynchronizedSpeedThrottlesFastFrontlinersAndReleasesOnEmergency(){
        // Fast unit (2.5) marching with slow heavy (0.6) throttles to 0.6 at centroid
        float aligned = TacticalMicroPolicy.computeSynchronizedMoveSpeed(
            2.5f, 0.6f, 0f, 64f, SquadState.FOCUSED_PUSH);
        assertEquals(0.6f, aligned, 1e-5f);

        // Well ahead of centroid -> brakes below 0.6
        float ahead = TacticalMicroPolicy.computeSynchronizedMoveSpeed(
            2.5f, 0.6f, 90f, 64f, SquadState.FOCUSED_PUSH);
        assertTrue(ahead > 0f && ahead < 0.6f);

        // Lagging behind centroid -> catch-up boost above 0.6, capped by own speed
        float lagging = TacticalMicroPolicy.computeSynchronizedMoveSpeed(
            2.5f, 0.6f, -90f, 64f, SquadState.FOCUSED_PUSH);
        assertTrue(lagging > 0.6f && lagging <= 0.6f * 1.35f + 1e-4f);

        // Urgent states (DEFEND_BASE, RETREAT, HUNT_SURVIVORS) unlock full top speed
        assertEquals(2.5f, TacticalMicroPolicy.computeSynchronizedMoveSpeed(
            2.5f, 0.6f, 90f, 64f, SquadState.DEFEND_BASE), 1e-5f);
        assertEquals(2.5f, TacticalMicroPolicy.computeSynchronizedMoveSpeed(
            2.5f, 0.6f, 90f, 64f, SquadState.RETREAT), 1e-5f);
        assertEquals(2.5f, TacticalMicroPolicy.computeSynchronizedMoveSpeed(
            2.5f, 0.6f, 90f, 64f, SquadState.HUNT_SURVIVORS), 1e-5f);
    }
}
