package mindustry.ai.tactical;

import mindustry.ai.tactical.TacticalStrategyPolicy.*;

/**
 * Layer 3/4 pure-Java M4 human-like counter-play & strategic doctrine policy engine.
 *
 * Implements the four M4 anti-predictability pillars without blind randomness:
 * 1. Situation-driven dynamic doctrines (BLITZ / OVERWHELM_SIEGE / ECONOMIC_RAID / ALL_IN_GAMBLE)
 *    with strict cooldown/hysteresis and optional human-readable shift reasons for HUD notices.
 * 2. Three-cause after-action casualty forensics (GROUND_TURRET_FIRE / ANTI_AIR_FIRE /
 *    PLAYER_MOBILE_FORCE) with exponential decay driving doctrine shifts and counter-tactics.
 * 3. Role-differentiated anti-bait & breach commitment: ASSAULT/ARTILLERY lock onto breaches
 *    (40% reroute hysteresis) and smash wall-juggling obstacles; INFILTRATOR/AIR_RAIDER detour
 *    around detected killbox/churn traps.
 * 4. Progressive mid/late-game multi-squad coordination: Feint + Main Blow stagger (5-8s)
 *    and Staging-Line Synchronized Assault (hard 6s cap + instant damage/crisis unlock).
 *
 * Strictly zero-GC on hot paths and compatible with Android minSdk = 21.
 */
public final class TacticalDoctrinePolicy{
    /** Minimum time (seconds) to hold a doctrine before normal re-evaluation can switch it. */
    public static final float MIN_DOCTRINE_HOLD_SEC = 35f;
    /** Score advantage required over the current doctrine to prevent oscillating switches. */
    public static final float DOCTRINE_SWITCH_HYSTERESIS = 16f;
    /** Minimum cost improvement ratio (40%) required to abandon a committed ASSAULT/ARTILLERY breach. */
    public static final float BREACH_COMMIT_IMPROVEMENT_RATIO = 0.40f;
    /** Distance from objective within which ASSAULT/ARTILLERY engage breach commitment lock. */
    public static final float BREACH_COMMIT_RANGE_WORLD = 420f;
    /** Map intensity threshold below which early games stay fast-paced without staging delays. */
    public static final float COORD_MIN_INTENSITY = 0.35f;
    /** Safe standoff distance (~22 tiles = 176 world units) for staging-line synchronization. */
    public static final float STAGING_STANDOFF_WORLD = 176f;
    /** Hard cap (seconds) for waiting at the staging line before forcing an immediate assault. */
    public static final float STAGING_SYNC_HARD_CAP_SEC = 6.0f;
    /** Power loss threshold during staging/feint hold that triggers immediate combat release. */
    public static final float HOLD_DAMAGE_UNLOCK_RATIO = 0.05f;

    /**
     * Four war-logic strategic doctrines for EnemyTheaterCommander (v2 amplified profiles).
     * Each doctrine drives visibly distinct rally tempo, pathing boldness, retreat resolve,
     * archetype balance, breach exploitation reach, and single-unit wounded rotation.
     */
    public enum TheaterDoctrine{
        /**
         * 速攻压制: relentless rapid-tempo multi-point pressure.
         * Tiny fast-launching strike packs, zero staging-line stalling, brisk routes, quick pull-outs before grind.
         */
        BLITZ(
            0.58f, 0.55f, 0.42f, 0.95f, 1.15f,
            0.85f, 0.80f, 1.25f, 1.00f, 1.20f, 1.25f, 0.30f, false,
            "速攻压制"
        ),
        /**
         * 重拳总攻: heavy combined-arms siege fist.
         * Large escorted formations, synchronized staging blows, low wall/threat fear, stubborn attrition nerve,
         * active wounded rotation behind repair/shield bubbles.
         */
        OVERWHELM_SIEGE(
            1.45f, 1.35f, 0.54f, 0.42f, 0.65f,
            0.55f, 0.55f, 0.95f, 0.70f, 0.75f, 1.10f, 0.38f, true,
            "重拳总攻"
        ),
        /**
         * 绞杀经济: slippery surgical economic & blind-spot warfare.
         * Strongly skirts frontal killboxes/AA rings, withdraws early to preserve elites, pours raiders into
         * power hubs/logistics/exposed cores with feint diversions.
         */
        ECONOMIC_RAID(
            0.76f, 0.70f, 0.32f, 1.45f, 1.85f,
            1.65f, 1.55f, 0.85f, 1.75f, 1.50f, 1.35f, 0.42f, true,
            "绞杀经济"
        ),
        /**
         * 破釜沉舟: all-out decisive core-kill surge.
         * Instant launch with no staging delay, nearly ignores static threat/casualties, smashes straight through
         * walls, fights down to 68%+ loss and trades HP aggressively to finish the core.
         */
        ALL_IN_GAMBLE(
            0.82f, 0.55f, 0.68f, 0.35f, 1.25f,
            0.35f, 0.25f, 1.85f, 0.65f, 0.45f, 1.60f, 0.16f, false,
            "破釜沉舟"
        );

        public final float rallySizeMult;
        public final float rallyTimeMult;
        public final float retreatLossRatio;
        public final float heavyBreachMult;
        public final float raidPriorityMult;

        /** v2 pathing multiplier on domain threat avoidance (<1 = bold push, >1 = wide detour). */
        public final float threatAvoidanceMult;
        /** v2 pathing multiplier on casualty memory avoidance. */
        public final float casualtyAvoidanceMult;
        /** v2 priority bias toward direct core kills & decapitation pushes. */
        public final float coreRushBias;
        /** v2 priority bias toward backline power/logistics/economy targets. */
        public final float economyFocusBias;
        /** v2 composition bias toward mobile skirmish/harass/decapitate vs frontal MAIN_PUSH. */
        public final float skirmishKiteBias;
        /** v2 multiplier expanding how far away squads respond to a newly opened hot breach. */
        public final float breachExploitRadiusMult;
        /** v2 HP ratio below which T3-T5 units initiate single-unit wounded rotation. */
        public final float woundedRotationHpRatio;
        /** Whether this doctrine uses staging-line synchronization / feint holds (false = nonstop surge). */
        public final boolean usesStagingHold;
        public final String displayNameZh;

        TheaterDoctrine(
            float rallySizeMult,
            float rallyTimeMult,
            float retreatLossRatio,
            float heavyBreachMult,
            float raidPriorityMult,
            float threatAvoidanceMult,
            float casualtyAvoidanceMult,
            float coreRushBias,
            float economyFocusBias,
            float skirmishKiteBias,
            float breachExploitRadiusMult,
            float woundedRotationHpRatio,
            boolean usesStagingHold,
            String displayNameZh
        ){
            this.rallySizeMult = rallySizeMult;
            this.rallyTimeMult = rallyTimeMult;
            this.retreatLossRatio = retreatLossRatio;
            this.heavyBreachMult = heavyBreachMult;
            this.raidPriorityMult = raidPriorityMult;
            this.threatAvoidanceMult = threatAvoidanceMult;
            this.casualtyAvoidanceMult = casualtyAvoidanceMult;
            this.coreRushBias = coreRushBias;
            this.economyFocusBias = economyFocusBias;
            this.skirmishKiteBias = skirmishKiteBias;
            this.breachExploitRadiusMult = breachExploitRadiusMult;
            this.woundedRotationHpRatio = woundedRotationHpRatio;
            this.usesStagingHold = usesStagingHold;
            this.displayNameZh = displayNameZh;
        }
    }

    /** Primary battlefield cause explaining why the commander switched doctrine. */
    public enum ShiftReason{
        EARLY_PRESSURE("敌方防线初成，抢占快攻节奏"),
        FRONTAL_TURRET_WALL("正面炮塔密集受阻，转入重装协同强推"),
        EXPOSED_ECONOMY("后方电力与防空存在空当，转入绕后袭扰"),
        ANTI_AIR_SUPPRESSION("防空火力密集，改由地面重装先撕缺口"),
        MOBILE_COUNTER_PRESSURE("玩家机动部队活跃，集结主力成建制压进"),
        FINISHER_WINDOW("敌方核心已现破绽，全军放宽止损强攻"),
        BASE_TRADE_GAMBLE("战局进入决胜换家窗口，全力强突"),
        MOMENTUM_PRESSURE("战局占优，保持多线高压推进");

        public final String descriptionZh;

        ShiftReason(String descriptionZh){
            this.descriptionZh = descriptionZh;
        }
    }

    /** Three-category after-action casualty forensics cause. */
    public enum CasualtyCause{
        NONE,
        GROUND_TURRET_FIRE,
        ANTI_AIR_FIRE,
        PLAYER_MOBILE_FORCE
    }

    /** Multi-squad timing coordination mode assigned to an offensive squad. */
    public enum CoordMode{
        NONE,
        /** Decoy / harassment wing striking first to pull player attention and repair units. */
        FEINT_LEAD,
        /** Main blow holding briefly (5-8s) behind staging line until feint pulls defenders. */
        FEINT_HOLD,
        /** Multiple main squads pausing briefly (<=6s) at staging line to strike simultaneously. */
        STAGING_SYNC
    }

    /** Reusable zero-GC after-action casualty ledger owned per AI team. */
    public static final class CasualtyForensics{
        /** Half-life ~120s -> decay factor per second is 2^(-1/120) ~= 0.99424f. */
        private static final float LOSS_DECAY_PER_SEC = 0.99424f;
        private static final float SETBACK_DECAY_PER_SEC = 0.991f;

        public float groundTurretLoss = 0f;
        public float antiAirLoss = 0f;
        public float mobileForceLoss = 0f;
        public float groundSetbacks = 0f;
        public float airSetbacks = 0f;
        public boolean freshSetbackFlag = false;

        public void reset(){
            groundTurretLoss = 0f;
            antiAirLoss = 0f;
            mobileForceLoss = 0f;
            groundSetbacks = 0f;
            airSetbacks = 0f;
            freshSetbackFlag = false;
        }

        /**
         * Attributes a dead AI unit's combat power loss proportionally across the 3 forensic causes
         * based on local battlefield threat readings at the death coordinates.
         */
        public void recordDeath(
            float unitPower,
            boolean wasFlying,
            float localGroundThreat,
            float localAirThreat,
            float localMobileThreat
        ){
            if(unitPower <= 0f) return;

            float g = Math.max(0f, localGroundThreat);
            float a = Math.max(0f, localAirThreat);
            float m = Math.max(0f, localMobileThreat);

            // Subtract mobile threat estimate from static turret estimate so player armies aren't double-counted
            float staticGround = wasFlying ? 0f : Math.max(0f, g - m * 0.5f);
            float staticAir = wasFlying ? Math.max(0f, a - m * 0.5f) : 0f;
            float mobileShare = m * 0.95f;

            float sum = staticGround + staticAir + mobileShare;
            if(sum <= 0.01f){
                if(wasFlying){
                    antiAirLoss += unitPower;
                }else{
                    groundTurretLoss += unitPower;
                }
                return;
            }

            float inv = unitPower / sum;
            groundTurretLoss = Math.min(400f, groundTurretLoss + staticGround * inv);
            antiAirLoss = Math.min(400f, antiAirLoss + staticAir * inv);
            mobileForceLoss = Math.min(400f, mobileForceLoss + mobileShare * inv);
        }

        /** Records an offensive squad forced into tactical retreat. */
        public void recordSetback(SquadRole role){
            if(role == SquadRole.AIR_RAIDER){
                airSetbacks = Math.min(5f, airSetbacks + 1f);
            }else{
                groundSetbacks = Math.min(5f, groundSetbacks + 1f);
            }
            freshSetbackFlag = true;
        }

        /** Exponentially decays forensic memory over elapsed seconds. */
        public void decay(float dtSec){
            if(dtSec <= 0f) return;
            float lossFactor = (float)Math.pow(LOSS_DECAY_PER_SEC, dtSec);
            groundTurretLoss *= lossFactor;
            antiAirLoss *= lossFactor;
            mobileForceLoss *= lossFactor;
            if(groundTurretLoss < 0.25f) groundTurretLoss = 0f;
            if(antiAirLoss < 0.25f) antiAirLoss = 0f;
            if(mobileForceLoss < 0.25f) mobileForceLoss = 0f;

            float sbFactor = (float)Math.pow(SETBACK_DECAY_PER_SEC, dtSec);
            groundSetbacks *= sbFactor;
            airSetbacks *= sbFactor;
            if(groundSetbacks < 0.05f) groundSetbacks = 0f;
            if(airSetbacks < 0.05f) airSetbacks = 0f;
        }

        /** Returns the dominant recent casualty cause if significant losses occurred. */
        public CasualtyCause getDominantCause(){
            float max = Math.max(groundTurretLoss, Math.max(antiAirLoss, mobileForceLoss));
            if(max < 6f) return CasualtyCause.NONE;
            if(antiAirLoss >= groundTurretLoss && antiAirLoss >= mobileForceLoss){
                return CasualtyCause.ANTI_AIR_FIRE;
            }
            if(mobileForceLoss >= groundTurretLoss && mobileForceLoss >= antiAirLoss){
                return CasualtyCause.PLAYER_MOBILE_FORCE;
            }
            return CasualtyCause.GROUND_TURRET_FIRE;
        }

        /**
         * Returns true when heavy AA interception means solo air raids should pause
         * until ground heavy squads open an AA gap.
         */
        public boolean shouldSuppressSoloAirRaid(){
            return (antiAirLoss >= 18f && antiAirLoss > groundTurretLoss * 1.15f) || airSetbacks >= 1.4f;
        }
    }

    /** Reusable zero-GC input snapshot for doctrine selection. */
    public static final class TheaterSituation{
        public float mapIntensity;
        public float avgPlayerGroundThreat;
        public float avgPlayerAirThreat;
        public float lowestPlayerCoreHealthRatio = 1f;
        public int playerCoreCount;
        public boolean hasExposedBacklineEconomy;
        public boolean hasOutpostBaseTrade;
        public boolean hasCriticalOwnCoreThreat;
        public int airRaiderSquadCount;
        public int groundMainSquadCount;
        public float timeInCurrentDoctrineSec;
        public CasualtyForensics forensics;
    }

    /** Reusable zero-GC output container for doctrine evaluation. */
    public static final class DoctrineDecision{
        public TheaterDoctrine doctrine = TheaterDoctrine.BLITZ;
        public ShiftReason reason = ShiftReason.EARLY_PRESSURE;
        public boolean switched = false;
    }

    private TacticalDoctrinePolicy(){
    }

    /**
     * Evaluates real battlefield conditions and selects the most war-logical doctrine.
     * Enforces cooldown & score hysteresis so switches happen ONLY due to genuine tactical shifts,
     * never arbitrary RNG flips.
     */
    public static void evaluateDoctrine(
        TheaterDoctrine current,
        TheaterSituation sit,
        DoctrineDecision out
    ){
        if(out == null) return;
        TheaterDoctrine cur = current != null ? current : TheaterDoctrine.BLITZ;
        out.doctrine = cur;
        out.switched = false;
        if(sit == null) return;

        CasualtyForensics f = sit.forensics;
        float gLoss = f != null ? f.groundTurretLoss : 0f;
        float aLoss = f != null ? f.antiAirLoss : 0f;
        float mLoss = f != null ? f.mobileForceLoss : 0f;
        float gSetbacks = f != null ? f.groundSetbacks : 0f;
        float aSetbacks = f != null ? f.airSetbacks : 0f;
        boolean freshSetback = f != null && f.freshSetbackFlag;

        float gThreat = Math.max(0f, sit.avgPlayerGroundThreat);
        float aThreat = Math.max(0f, sit.avgPlayerAirThreat);
        float intensity = clamp01(sit.mapIntensity);

        // 1. BLITZ score: strong early game, weak defenses, or low recent casualties
        float blitzScore = 52f * (1f - intensity * 0.72f);
        if(gThreat < 45f) blitzScore += 22f;
        if(gSetbacks < 0.5f && gLoss < 10f) blitzScore += 10f;
        blitzScore -= gSetbacks * 18f + gLoss * 0.35f;

        // 2. OVERWHELM_SIEGE score: heavy frontal turret wall, strong AA blocking air, or mobile resistance
        float siegeScore = 18f + intensity * 30f;
        if(gThreat >= 55f) siegeScore += Math.min(28f, (gThreat - 40f) * 0.28f);
        if(gSetbacks >= 0.8f && aThreat >= 40f) siegeScore += 20f;
        if(aLoss >= 16f || aSetbacks >= 1.2f) siegeScore += 20f; // AA stopped air -> ground breach needed
        if(mLoss >= 18f) siegeScore += 14f; // Player mobile army -> form cohesive combined-arms wall
        if(sit.groundMainSquadCount >= 2) siegeScore += 8f;
        siegeScore = Math.min(115f, siegeScore);

        // 3. ECONOMIC_RAID score: strong frontal ground line + weaker AA or exposed backline/multi-core
        float raidScore = 14f + intensity * 22f;
        if(sit.hasExposedBacklineEconomy) raidScore += 22f;
        if(sit.playerCoreCount >= 2) raidScore += 14f;
        if(gThreat > aThreat * 1.35f + 15f) raidScore += 24f;
        if(gSetbacks >= 0.8f && aLoss < 14f && aThreat < 75f) raidScore += 22f;
        if(sit.airRaiderSquadCount > 0) raidScore += 12f;
        // Suppress ECONOMIC_RAID if AA is shredding flyers
        raidScore -= aLoss * 0.85f + aSetbacks * 22f;
        raidScore = Math.min(115f, raidScore);

        // 4. ALL_IN_GAMBLE score: decisive finisher window or high-stakes base trade
        float allInScore = 4f;
        boolean decisiveWindow = false;
        if(sit.lowestPlayerCoreHealthRatio < 0.42f && sit.playerCoreCount > 0){
            allInScore += 128f + (0.42f - sit.lowestPlayerCoreHealthRatio) * 80f;
            decisiveWindow = true;
        }
        if(sit.hasOutpostBaseTrade){
            allInScore += 108f;
            decisiveWindow = true;
        }
        if(sit.hasCriticalOwnCoreThreat && sit.lowestPlayerCoreHealthRatio < 0.60f){
            allInScore += 42f;
        }

        // Identify highest-scoring candidate
        TheaterDoctrine best = TheaterDoctrine.BLITZ;
        float bestScore = blitzScore;
        if(siegeScore > bestScore){
            best = TheaterDoctrine.OVERWHELM_SIEGE;
            bestScore = siegeScore;
        }
        if(raidScore > bestScore){
            best = TheaterDoctrine.ECONOMIC_RAID;
            bestScore = raidScore;
        }
        if(allInScore > bestScore){
            best = TheaterDoctrine.ALL_IN_GAMBLE;
            bestScore = allInScore;
        }

        float curScore = scoreForDoctrine(cur, blitzScore, siegeScore, raidScore, allInScore);
        boolean cooldownPassed = sit.timeInCurrentDoctrineSec >= MIN_DOCTRINE_HOLD_SEC;
        boolean urgentOverride = decisiveWindow || freshSetback;

        if(best != cur && (cooldownPassed || urgentOverride)){
            float requiredLead = urgentOverride ? (DOCTRINE_SWITCH_HYSTERESIS * 0.5f) : DOCTRINE_SWITCH_HYSTERESIS;
            if(bestScore >= curScore + requiredLead){
                out.doctrine = best;
                out.switched = true;
                out.reason = classifyShiftReason(best, sit);
                return;
            }
        }

        out.doctrine = cur;
        out.switched = false;
        out.reason = classifyShiftReason(cur, sit);
    }

    private static float scoreForDoctrine(
        TheaterDoctrine d, float blitz, float siege, float raid, float allIn
    ){
        switch(d){
            case OVERWHELM_SIEGE: return siege;
            case ECONOMIC_RAID: return raid;
            case ALL_IN_GAMBLE: return allIn;
            default: return blitz;
        }
    }

    private static ShiftReason classifyShiftReason(TheaterDoctrine next, TheaterSituation sit){
        CasualtyForensics f = sit.forensics;
        CasualtyCause cause = f != null ? f.getDominantCause() : CasualtyCause.NONE;

        switch(next){
            case ALL_IN_GAMBLE:
                return sit.lowestPlayerCoreHealthRatio < 0.45f
                    ? ShiftReason.FINISHER_WINDOW
                    : ShiftReason.BASE_TRADE_GAMBLE;
            case ECONOMIC_RAID:
                return ShiftReason.EXPOSED_ECONOMY;
            case OVERWHELM_SIEGE:
                if(cause == CasualtyCause.ANTI_AIR_FIRE) return ShiftReason.ANTI_AIR_SUPPRESSION;
                if(cause == CasualtyCause.PLAYER_MOBILE_FORCE) return ShiftReason.MOBILE_COUNTER_PRESSURE;
                return ShiftReason.FRONTAL_TURRET_WALL;
            default:
                return sit.mapIntensity < 0.35f ? ShiftReason.EARLY_PRESSURE : ShiftReason.MOMENTUM_PRESSURE;
        }
    }

    /** Applies the active doctrine's sizing and anti-turtle timer modifiers onto a computed SquadBudget. */
    public static void applyDoctrineToBudget(
        TheaterDoctrine doctrine,
        SquadRole role,
        boolean huntSurvivors,
        SquadBudget budget
    ){
        if(doctrine == null || budget == null || huntSurvivors) return;

        float sizeMult = doctrine.rallySizeMult;
        float timeMult = doctrine.rallyTimeMult;

        // Under ECONOMIC_RAID, air/infiltrator squads launch noticeably faster than ground pinning forces
        if(doctrine == TheaterDoctrine.ECONOMIC_RAID
            && (role == SquadRole.AIR_RAIDER || role == SquadRole.INFILTRATOR)){
            sizeMult *= 0.85f;
            timeMult *= 0.80f;
        }

        budget.minUnits = Math.max(1, Math.round(budget.minUnits * sizeMult));
        budget.maxUnits = Math.max(budget.minUnits, Math.round(budget.maxUnits * Math.max(1f, sizeMult)));
        budget.minPower = Math.max(1f, budget.minPower * sizeMult);
        budget.maxPower = Math.max(budget.minPower, budget.maxPower * Math.max(1f, sizeMult));
        budget.maxRallySeconds = Math.max(6f, Math.min(50f, budget.maxRallySeconds * timeMult));
    }

    /**
     * Doctrine-aware tactical retreat evaluation (v1 API preserved for backwards compatibility).
     */
    public static boolean shouldSquadRetreatWithDoctrine(
        TheaterDoctrine doctrine,
        SquadState state,
        float currentPower,
        float peakPower,
        float stalledSec,
        boolean finishingLowHpCore
    ){
        if(state != SquadState.FOCUSED_PUSH && state != SquadState.FLANK_RAID){
            return false;
        }
        if(finishingLowHpCore) return false;
        if(peakPower <= 1.5f) return false;

        float lossRatio = 1f - (currentPower / peakPower);
        float maxLoss = doctrine != null ? doctrine.retreatLossRatio : 0.45f;
        if(lossRatio >= maxLoss){
            return true;
        }
        if(stalledSec >= 18f && lossRatio >= maxLoss * 0.55f){
            return true;
        }
        return false;
    }

    // ==================== V2 MULTI-FACTOR RETREAT & BREACH COMMITMENT ====================

    /** Outcome returned by {@link #evaluateRetreatDecision(RetreatContext)}. */
    public enum RetreatVerdict{
        /** Continue pressing current mission. */
        CONTINUE,
        /** Open breach or naked core corridor ahead: forbid retreat and rush core! */
        COMMIT_CORE_RUSH,
        /** Disengage to safe core/repair station to preserve surviving forces. */
        RETREAT
    }

    /** Reusable zero-GC input snapshot for v2 multi-factor squad retreat evaluation. */
    public static final class RetreatContext{
        public TheaterDoctrine doctrine = TheaterDoctrine.BLITZ;
        public TacticalArchetype archetype = TacticalArchetype.MAIN_PUSH;
        public SquadState state = SquadState.FOCUSED_PUSH;
        public float currentCombatPower = 0f;
        public float peakCombatPower = 0f;
        public float currentEffectiveHp = 0f;
        public float peakEffectiveHp = 0f;
        public float stalledSec = 0f;
        /** Positive while this squad recently destroyed hostile structures/units (active breakthrough). */
        public float recentKillMomentumSec = 0f;
        public boolean finishingLowHpCore = false;
        /** World distance from squad centroid to the nearest surviving player core. */
        public float distToNearestPlayerCore = Float.MAX_VALUE;
        /** Average domain threat sampled along the straight corridor from squad to nearest player core. */
        public float corridorThreatToCore = Float.MAX_VALUE;
        public boolean nearHotBreach = false;

        public void reset(){
            doctrine = TheaterDoctrine.BLITZ;
            archetype = TacticalArchetype.MAIN_PUSH;
            state = SquadState.FOCUSED_PUSH;
            currentCombatPower = 0f;
            peakCombatPower = 0f;
            currentEffectiveHp = 0f;
            peakEffectiveHp = 0f;
            stalledSec = 0f;
            recentKillMomentumSec = 0f;
            finishingLowHpCore = false;
            distToNearestPlayerCore = Float.MAX_VALUE;
            corridorThreatToCore = Float.MAX_VALUE;
            nearHotBreach = false;
        }
    }

    /**
     * v2 multi-factor intelligent retreat & open-breach commitment evaluator.
     *
     * Fixes the classic "breached wall then immediately retreated outside a full-HP naked core" flaw:
     * 1. Open-breach / low-threat corridor to a nearby core forces COMMIT_CORE_RUSH even at 100% core HP.
     * 2. Active breakthrough momentum (recent kills + non-stalled) raises stop-loss tolerance by +18%.
     * 3. Blends combat-power loss with live effective-HP (HP + shield) loss so tiny T4/T5 packs don't
     *    flee when one unit falls while full-HP survivors stand inside a broken defense line.
     * 4. Scales threshold sharply by both TheaterDoctrine and TacticalArchetype.
     */
    public static RetreatVerdict evaluateRetreatDecision(RetreatContext ctx){
        if(ctx == null) return RetreatVerdict.CONTINUE;
        if(ctx.state != SquadState.FOCUSED_PUSH
            && ctx.state != SquadState.FLANK_RAID
            && ctx.state != SquadState.INTERCEPT){
            return RetreatVerdict.CONTINUE;
        }
        if(ctx.finishingLowHpCore){
            return RetreatVerdict.COMMIT_CORE_RUSH;
        }
        if(ctx.peakCombatPower <= 1.5f || ctx.currentCombatPower <= 0.1f){
            return RetreatVerdict.CONTINUE;
        }

        TheaterDoctrine doc = ctx.doctrine != null ? ctx.doctrine : TheaterDoctrine.BLITZ;
        TacticalArchetype arch = ctx.archetype != null ? ctx.archetype : TacticalArchetype.MAIN_PUSH;

        // 1. Open-breach / naked-core rush exemption (applies even when player core is still 100% HP!)
        boolean coreAssassin = (doc == TheaterDoctrine.ALL_IN_GAMBLE || arch == TacticalArchetype.DECAPITATE);
        float rushRange = coreAssassin ? 460f : 340f;
        float safeCorridorCap = coreAssassin ? 95f : 55f;
        if(ctx.nearHotBreach){
            rushRange += 80f;
            safeCorridorCap += 25f;
        }
        if(ctx.distToNearestPlayerCore <= rushRange
            && ctx.corridorThreatToCore <= safeCorridorCap
            && ctx.currentCombatPower >= 6f){
            return RetreatVerdict.COMMIT_CORE_RUSH;
        }

        // 2. Compute effective attrition blending combat-power loss & live HP/shield pool
        float powerLoss = clamp01(1f - (ctx.currentCombatPower / ctx.peakCombatPower));
        float effectiveLoss = powerLoss;
        if(ctx.peakEffectiveHp > 10f){
            float hpLoss = clamp01(1f - (ctx.currentEffectiveHp / ctx.peakEffectiveHp));
            effectiveLoss = powerLoss * 0.55f + hpLoss * 0.45f;
        }

        // 3. Doctrine x Archetype tolerance scaling
        float maxLoss = doc.retreatLossRatio * arch.retreatToleranceMult;
        // Active breakthrough momentum: don't abort the exact second we finish tearing through a wall
        boolean activeBreakthrough = (ctx.recentKillMomentumSec > 0f && ctx.stalledSec < 3.5f);
        if(activeBreakthrough){
            maxLoss += 0.18f;
        }
        if(ctx.nearHotBreach){
            maxLoss += 0.10f;
        }
        maxLoss = Math.max(0.24f, Math.min(0.86f, maxLoss));

        // Catastrophic / threshold loss check
        if(effectiveLoss >= maxLoss){
            return RetreatVerdict.RETREAT;
        }
        // Stalled meat-grinder check: stuck against unbreakable turrets/mend without momentum
        float stallLimit = (arch == TacticalArchetype.HARASS || arch == TacticalArchetype.SKIRMISH_KITE) ? 8.5f : 13.0f;
        if(ctx.stalledSec >= stallLimit && ctx.recentKillMomentumSec <= 0f && effectiveLoss >= maxLoss * 0.58f){
            return RetreatVerdict.RETREAT;
        }
        return RetreatVerdict.CONTINUE;
    }

    // ==================== ROLE-BASED ANTI-BAIT & BREACH COMMITMENT ====================

    /**
     * Role-differentiated penalty weight for cells flagged with wall-churn / pocket-trap bait suspicion:
     * - INFILTRATOR & AIR_RAIDER strongly avoid bait corridors and flank around them.
     * - ASSAULT & ARTILLERY largely ignore bait churn and smash straight through.
     */
    public static float getBaitAvoidanceWeight(SquadRole role){
        if(role == null) return 0.25f;
        switch(role){
            case INFILTRATOR: return 1.65f;
            case AIR_RAIDER: return 1.35f;
            case ARTILLERY: return 0.20f;
            case ASSAULT: return 0.05f;
            default: return 0.25f;
        }
    }

    /**
     * Computes v2 effective domain threat weight for Layer 2 A*, combining SquadRole,
     * TacticalArchetype, TheaterDoctrine, and SquadState so doctrine shifts dramatically alter routing boldness.
     */
    public static float computeEffectiveThreatWeight(
        SquadRole role,
        TacticalArchetype archetype,
        TheaterDoctrine doctrine,
        SquadState state,
        boolean committingCoreRush
    ){
        float base = role != null ? role.threatWeight : 0.15f;
        if(state == SquadState.DEFEND_BASE){
            return base * 0.45f;
        }
        if(state == SquadState.RETREAT){
            return Math.max(0.32f, base * 1.40f);
        }
        if(committingCoreRush){
            return Math.max(0.02f, base * 0.25f);
        }
        float archMult = archetype != null ? archetype.threatAvoidMult : 1f;
        float docMult = doctrine != null ? doctrine.threatAvoidanceMult : 1f;
        if(state == SquadState.INTERCEPT){
            return Math.max(0.04f, base * archMult * 0.65f);
        }
        return Math.max(0.02f, Math.min(1.25f, base * archMult * docMult));
    }

    /**
     * Computes v2 effective casualty-memory weight for Layer 2 A*, modulated by doctrine
     * and suppressed during open-breach core rushes so squads never fear their own fresh breach.
     */
    public static float computeEffectiveCasualtyWeight(
        SquadRole role,
        TheaterDoctrine doctrine,
        SquadState state,
        boolean committingCoreRush
    ){
        float base = role != null ? role.casualtyWeight : 0.20f;
        if(state == SquadState.DEFEND_BASE){
            return base * 0.50f;
        }
        if(committingCoreRush){
            return base * 0.15f;
        }
        float docMult = doctrine != null ? doctrine.casualtyAvoidanceMult : 1f;
        return Math.max(0.02f, Math.min(0.85f, base * docMult));
    }

    /**
     * Computes effective wall-breach weight for Layer 2 A* (v1 API preserved).
     */
    public static float computeEffectiveBreachWeight(
        SquadRole role,
        TheaterDoctrine doctrine,
        SquadState state,
        boolean commitmentLocked,
        float localBaitHeat
    ){
        return computeEffectiveBreachWeightV2(role, null, doctrine, state, commitmentLocked, localBaitHeat);
    }

    /**
     * v2 archetype-aware wall-breach weight for Layer 2 A*.
     */
    public static float computeEffectiveBreachWeightV2(
        SquadRole role,
        TacticalArchetype archetype,
        TheaterDoctrine doctrine,
        SquadState state,
        boolean commitmentLocked,
        float localBaitHeat
    ){
        if(role == null) return 0.8f;
        float base = role.breachWeight;
        if(state == SquadState.DEFEND_BASE || state == SquadState.RETREAT){
            return base * 1.5f;
        }
        float archMult = archetype != null ? archetype.breachReluctanceMult : 1f;
        if(role == SquadRole.ASSAULT || role == SquadRole.ARTILLERY){
            float mult = (doctrine != null ? doctrine.heavyBreachMult : 1f) * archMult;
            if(commitmentLocked){
                mult *= 0.60f;
            }
            if(localBaitHeat >= 15f){
                // Counter wall-juggling: treat bait walls as cheap obstacles to demolish immediately
                mult *= 0.55f;
            }
            return Math.max(0.15f, base * mult);
        }
        return base * archMult;
    }

    /**
     * Breach commitment hysteresis check: prevents ASSAULT/ARTILLERY squads near their target
     * from flipping back and forth when the player toggles walls unless the new route is >=40% better.
     */
    public static boolean shouldKeepCommittedPath(
        SquadRole role,
        boolean commitmentLocked,
        float committedPathCost,
        float candidatePathCost,
        float distToTargetWorld
    ){
        if(!commitmentLocked) return false;
        if(role != SquadRole.ASSAULT && role != SquadRole.ARTILLERY) return false;
        if(distToTargetWorld > BREACH_COMMIT_RANGE_WORLD) return false;
        if(committedPathCost <= 0.01f || candidatePathCost <= 0.01f) return false;

        // Require at least 40% total cost reduction to abandon an active breach commitment
        return candidatePathCost >= committedPathCost * (1f - BREACH_COMMIT_IMPROVEMENT_RATIO);
    }

    // ==================== FULL-STAGE DOCTRINE-DRIVEN COORDINATION ====================

    /**
     * Doctrine-driven coordination gate (v2 full-stage intensity):
     * - OVERWHELM_SIEGE & ECONOMIC_RAID coordinate synced blows / feints from Wave 1 (any intensity).
     * - BLITZ & ALL_IN_GAMBLE stay zero-wait nonstop surges in early/mid maps unless high-intensity multi-wave.
     */
    public static boolean shouldEnableMultiSquadCoordination(
        float mapIntensity,
        TheaterDoctrine doctrine,
        int readyOffensiveSquads
    ){
        if(readyOffensiveSquads < 2) return false;
        if(doctrine == TheaterDoctrine.ALL_IN_GAMBLE) return false;
        if(doctrine == TheaterDoctrine.BLITZ && mapIntensity < 0.55f) return false;
        if(doctrine == TheaterDoctrine.OVERWHELM_SIEGE || doctrine == TheaterDoctrine.ECONOMIC_RAID){
            return true;
        }
        return mapIntensity >= COORD_MIN_INTENSITY;
    }

    /** Computes feint stagger hold duration in seconds (4.5s .. 8.0s scaled by map intensity). */
    public static float computeFeintHoldDurationSec(float mapIntensity){
        float t = clamp01((mapIntensity - COORD_MIN_INTENSITY) / (1f - COORD_MIN_INTENSITY));
        return 5.0f + t * 3.0f;
    }

    /** Computes staging-line synchronization max wait cap in seconds (4.0s .. 6.0s hard cap). */
    public static float computeStagingSyncMaxWaitSec(float mapIntensity, TheaterDoctrine doctrine){
        if(doctrine == TheaterDoctrine.OVERWHELM_SIEGE){
            return STAGING_SYNC_HARD_CAP_SEC;
        }
        float t = clamp01((mapIntensity - COORD_MIN_INTENSITY) / (1f - COORD_MIN_INTENSITY));
        return Math.min(STAGING_SYNC_HARD_CAP_SEC, 4.0f + t * 2.0f);
    }

    /**
     * Safety release guard for FEINT_HOLD and STAGING_SYNC so waiting squads never stall or take free hits.
     */
    public static boolean shouldReleaseHoldEarly(
        CoordMode mode,
        float elapsedHoldSec,
        float maxHoldSec,
        float powerLostRatioDuringHold,
        boolean targetCoreLowHp,
        boolean ownCoreCrisis,
        boolean allPartnersReady
    ){
        if(mode == null || mode == CoordMode.NONE || mode == CoordMode.FEINT_LEAD){
            return true;
        }
        if(elapsedHoldSec >= maxHoldSec) return true;
        if(powerLostRatioDuringHold >= HOLD_DAMAGE_UNLOCK_RATIO) return true;
        if(targetCoreLowHp || ownCoreCrisis) return true;
        if(mode == CoordMode.STAGING_SYNC && allPartnersReady) return true;
        return false;
    }

    /**
     * Computes a staging-line world coordinate positioned {@code standoffWorld} units outside
     * the target perimeter along the incoming approach vector.
     */
    public static void computeStagingPoint(
        float approachFromX,
        float approachFromY,
        float targetX,
        float targetY,
        float standoffWorld,
        float[] outXY
    ){
        if(outXY == null || outXY.length < 2) return;
        float dx = approachFromX - targetX;
        float dy = approachFromY - targetY;
        float len = (float)Math.hypot(dx, dy);
        if(len <= standoffWorld + 16f || len <= 1f){
            outXY[0] = approachFromX;
            outXY[1] = approachFromY;
            return;
        }
        float scale = standoffWorld / len;
        outXY[0] = targetX + dx * scale;
        outXY[1] = targetY + dy * scale;
    }

    /** Player-facing HUD alert displayed when the enemy commander shifts global tactical doctrine. */
    public static final String DOCTRINE_SHIFT_ALERT_ZH = "敌方似乎制订了新战术，请保持警惕";

    /** Formats the concise Chinese HUD strategy-shift notice (retained for diagnostics and unit tests). */
    public static String formatDoctrineNoticeZh(TheaterDoctrine doctrine, ShiftReason reason){
        String dName = doctrine != null ? doctrine.displayNameZh : "未知";
        String rDesc = reason != null ? reason.descriptionZh : "战况变化";
        return "敌方策略切换：" + dName + "（" + rDesc + "）";
    }

    private static float clamp01(float v){
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }
}
