package mindustry.ai.tactical;

import mindustry.ai.tactical.TacticalStrategyPolicy.*;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure-Java JUnit 5 unit tests for Enemy Tactical AI Milestone 2:
 * - Difficulty- and tier-adaptive squad sizing & anti-turtle rally timers
 *   (early brisk skirmishes vs late-game 16-32 low-tier swarms and T4/T5 spearheads).
 * - Multi-core own-base importance classification (CRITICAL / PRIMARY / OUTPOST)
 *   and defense mobilization vs aggressive base-trade policy.
 * - Multi-core player vulnerability scoring, 45% tactical retreat, and coreless
 *   counter-domain survivor matching.
 */
public class TacticalAIM2Tests{

    @Test
    void earlyVsLateMapAdaptiveSquadBudgetsScaleByDifficultyAndTier(){
        SquadBudget earlySwarm = new SquadBudget();
        SquadBudget lateSwarm = new SquadBudget();
        SquadBudget lateHeavy = new SquadBudget();
        SquadBudget huntSwarm = new SquadBudget();

        float earlyIntensity = TacticalStrategyPolicy.computeMapIntensity(0.08f, 3, 1, 1, false);
        float midIntensity = TacticalStrategyPolicy.computeMapIntensity(0.50f, 18, 3, 2, true);
        float lateIntensity = TacticalStrategyPolicy.computeMapIntensity(1.0f, 45, 5, 3, true);

        assertTrue(earlyIntensity < 0.25f, "Early sector should map to low intensity, got " + earlyIntensity);
        assertTrue(midIntensity >= 0.35f && midIntensity < 0.70f);
        assertTrue(lateIntensity >= 0.80f, "Eradication sector should map to high intensity, got " + lateIntensity);

        // Early map: tiny/fast low-tier groups, no artificial stalling
        TacticalStrategyPolicy.computeSquadBudget(earlyIntensity, TierBracket.SWARM, false, false, earlySwarm);
        assertTrue(earlySwarm.minUnits <= 4);
        assertTrue(earlySwarm.maxRallySeconds <= 12f);

        // Late map: supports tens of low-tier units massing together
        TacticalStrategyPolicy.computeSquadBudget(lateIntensity, TierBracket.SWARM, false, false, lateSwarm);
        assertTrue(lateSwarm.minUnits >= 18, "Late swarm minUnits should be >= 18, got " + lateSwarm.minUnits);
        assertTrue(lateSwarm.maxUnits >= 28, "Late swarm maxUnits should allow 28+, got " + lateSwarm.maxUnits);
        assertTrue(lateSwarm.maxRallySeconds >= 34f && lateSwarm.maxRallySeconds <= 45f);

        // Late map T4/T5 spearhead: compact 2-6 elite units
        TacticalStrategyPolicy.computeSquadBudget(lateIntensity, TierBracket.HEAVY, false, false, lateHeavy);
        assertTrue(lateHeavy.minUnits >= 2 && lateHeavy.minUnits <= 4);
        assertTrue(lateHeavy.maxUnits >= 4 && lateHeavy.maxUnits <= 6);

        // Coreless survivor hunt compresses rally ceiling to <= 12s even on late slow-pace maps
        TacticalStrategyPolicy.computeSquadBudget(lateIntensity, TierBracket.SWARM, true, true, huntSwarm);
        assertTrue(huntSwarm.maxRallySeconds <= 12f);
        assertTrue(huntSwarm.minUnits < lateSwarm.minUnits);
    }

    @Test
    void multiCoreImportanceDrivesBaseTradeVsAllHandsDefense(){
        // Last remaining core is ALWAYS CRITICAL -> ALL_HANDS_DEFEND under serious threat
        CoreImportance lastCore = TacticalStrategyPolicy.classifyCoreImportance(1, 3, 0, 0f);
        assertEquals(CoreImportance.CRITICAL, lastCore);
        assertEquals(
            DefenseResponse.ALL_HANDS_DEFEND,
            TacticalStrategyPolicy.evaluateDefenseResponse(lastCore, 160f, 80f, 4f)
        );

        // Dominant Nucleus heartland in a 3-core base is CRITICAL -> ALL_HANDS_DEFEND under heavy assault
        CoreImportance nucleusHub = TacticalStrategyPolicy.classifyCoreImportance(3, 5, 6, 220f);
        assertEquals(CoreImportance.CRITICAL, nucleusHub);
        assertEquals(
            DefenseResponse.ALL_HANDS_DEFEND,
            TacticalStrategyPolicy.evaluateDefenseResponse(nucleusHub, 220f, 120f, 6f)
        );

        // Secondary Foundation core with moderate factories is PRIMARY -> PROPORTIONAL_DEFENSE
        CoreImportance primaryCore = TacticalStrategyPolicy.classifyCoreImportance(3, 4, 3, 80f);
        assertEquals(CoreImportance.PRIMARY, primaryCore);
        assertEquals(
            DefenseResponse.PROPORTIONAL_DEFENSE,
            TacticalStrategyPolicy.evaluateDefenseResponse(primaryCore, 100f, 60f, 10f)
        );

        // Minor isolated Shard outpost when 3 cores exist is OUTPOST -> LOCAL_GARRISON_BASE_TRADE
        CoreImportance expendableOutpost = TacticalStrategyPolicy.classifyCoreImportance(3, 3, 1, 20f);
        assertEquals(CoreImportance.OUTPOST, expendableOutpost);
        assertEquals(
            DefenseResponse.LOCAL_GARRISON_BASE_TRADE,
            TacticalStrategyPolicy.evaluateDefenseResponse(expendableOutpost, 300f, 180f, 2f)
        );

        // Peaceful core triggers NONE
        assertEquals(
            DefenseResponse.NONE,
            TacticalStrategyPolicy.evaluateDefenseResponse(lastCore, 15f, 5f, 4f)
        );
    }

    @Test
    void multiCorePlayerVulnerabilityTargetsSoftCoreAndConstructingCore(){
        float fortifiedMainCore = TacticalStrategyPolicy.scorePlayerCoreVulnerability(
            TacticalFieldGrid.VALUE_CORE, 550f, 100f, 400f
        );
        float softForwardCore = TacticalStrategyPolicy.scorePlayerCoreVulnerability(
            TacticalFieldGrid.VALUE_CORE, 35f, 0f, 600f
        );
        float constructingCore = TacticalStrategyPolicy.scorePlayerCoreVulnerability(
            TacticalFieldGrid.VALUE_CONSTRUCTING_CORE, 20f, 0f, 700f
        );

        assertTrue(softForwardCore > fortifiedMainCore * 5f,
            "Weakly defended player core should outrank heavily fortified main core");
        assertTrue(constructingCore > softForwardCore,
            "Exposed core under construction should be top breakthrough/raid priority");
    }

    @Test
    void tacticalRetreatEnforces45PercentLossStopWithoutAbortingFinisher(){
        // Healthy push continues
        assertFalse(TacticalStrategyPolicy.shouldSquadRetreat(SquadState.FOCUSED_PUSH, 20f, 25f, 6f, false));

        // 45%+ loss while stalled triggers retreat
        assertTrue(TacticalStrategyPolicy.shouldSquadRetreat(SquadState.FOCUSED_PUSH, 13f, 25f, 5f, false));

        // Catastrophic 60%+ loss retreats immediately even before stall timer expires
        assertTrue(TacticalStrategyPolicy.shouldSquadRetreat(SquadState.FLANK_RAID, 9f, 25f, 1f, false));

        // Do NOT abort when finishing a dying player core
        assertFalse(TacticalStrategyPolicy.shouldSquadRetreat(SquadState.FOCUSED_PUSH, 8f, 25f, 6f, true));

        // Defenders and rallying squads never enter RETREAT
        assertFalse(TacticalStrategyPolicy.shouldSquadRetreat(SquadState.DEFEND_BASE, 5f, 25f, 10f, false));
        assertFalse(TacticalStrategyPolicy.shouldSquadRetreat(SquadState.RALLY, 5f, 25f, 10f, false));
    }

    @Test
    void corelessCounterDomainMatchingPreventsPureGroundChasingAircraft(){
        // Pure-ground squad must reject AIR survivors (-1)
        assertTrue(TacticalStrategyPolicy.scoreCounterDomainMatch(
            false, true, TacticalDomain.GROUND, TacticalDomain.AIR
        ) < 0f);

        // Air squad strongly counters AIR and NAVAL survivors
        float airVsAir = TacticalStrategyPolicy.scoreCounterDomainMatch(true, true, TacticalDomain.AIR, TacticalDomain.AIR);
        float groundAaVsAir = TacticalStrategyPolicy.scoreCounterDomainMatch(true, true, TacticalDomain.GROUND, TacticalDomain.AIR);
        assertTrue(airVsAir > groundAaVsAir && groundAaVsAir > 0f);

        // Naval and Air squads outrank pure land squads against surviving player ships
        float navalVsNaval = TacticalStrategyPolicy.scoreCounterDomainMatch(true, true, TacticalDomain.NAVAL, TacticalDomain.NAVAL);
        float airVsNaval = TacticalStrategyPolicy.scoreCounterDomainMatch(true, true, TacticalDomain.AIR, TacticalDomain.NAVAL);
        float groundVsNaval = TacticalStrategyPolicy.scoreCounterDomainMatch(false, true, TacticalDomain.GROUND, TacticalDomain.NAVAL);
        assertTrue(navalVsNaval > groundVsNaval && airVsNaval > groundVsNaval);
    }

    @Test
    void squadRoleClassificationAndRoutingWeightOrdering(){
        assertEquals(SquadRole.ASSAULT,
            TacticalStrategyPolicy.classifySquadRole(TacticalDomain.GROUND, false, false, 120f));
        assertEquals(SquadRole.ARTILLERY,
            TacticalStrategyPolicy.classifySquadRole(TacticalDomain.GROUND, false, false, 220f));
        assertEquals(SquadRole.AIR_RAIDER,
            TacticalStrategyPolicy.classifySquadRole(TacticalDomain.AIR, false, true, 140f));
        assertEquals(SquadRole.INFILTRATOR,
            TacticalStrategyPolicy.classifySquadRole(TacticalDomain.LEGS, false, false, 150f));
        assertEquals(SquadRole.INFILTRATOR,
            TacticalStrategyPolicy.classifySquadRole(TacticalDomain.NAVAL, false, false, 160f));

        assertEquals(TierBracket.SWARM, TacticalStrategyPolicy.classifyTierBracket(1));
        assertEquals(TierBracket.SWARM, TacticalStrategyPolicy.classifyTierBracket(2));
        assertEquals(TierBracket.STRIKE, TacticalStrategyPolicy.classifyTierBracket(3));
        assertEquals(TierBracket.HEAVY, TacticalStrategyPolicy.classifyTierBracket(4));
        assertEquals(TierBracket.HEAVY, TacticalStrategyPolicy.classifyTierBracket(5));

        // Threat avoidance weight must increase from frontline ASSAULT -> ARTILLERY -> INFILTRATOR -> AIR_RAIDER
        assertTrue(SquadRole.ASSAULT.threatWeight < SquadRole.ARTILLERY.threatWeight);
        assertTrue(SquadRole.ARTILLERY.threatWeight < SquadRole.INFILTRATOR.threatWeight);
        assertTrue(SquadRole.INFILTRATOR.threatWeight < SquadRole.AIR_RAIDER.threatWeight);
    }
}
