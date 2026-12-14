package mindustry.ai.tactical;

/**
 * Layer 3 pure-Java strategic policy engine for M2 (zero Mindustry runtime singletons).
 *
 * Encapsulates:
 * - Difficulty- and unit-tier-adaptive squad sizing & anti-turtle rally budgets
 *   (early maps launch quickly with small low-tier groups; late maps form large low-tier
 *    swarms or compact T4/T5 elite spearheads).
 * - Multi-core own-base importance classification (CRITICAL / PRIMARY / OUTPOST) and
 *   proportional defense vs aggressive base-trade mobilization.
 * - Multi-core player weakpoint vs secondary harassment target scoring.
 * - 45% tactical retreat decision rules & coreless counter-domain survivor matching.
 *
 * Strictly compatible with Android minSdk = 21.
 */
public final class TacticalStrategyPolicy{

    /** Four tactical squad archetypes with distinct routing weights. */
    public enum SquadRole{
        /** Frontline tanks/mechs + support escorts: willing to absorb fire and breach walls. */
        ASSAULT(0.06f, 0.14f, 0.55f),
        /** Long-range fire support: avoids lethal kill zones and backs up ASSAULT vanguards. */
        ARTILLERY(0.16f, 0.22f, 1.00f),
        /** Flying strike/bomber raiders: strongly avoids AA belts to snipe backline/secondary cores. */
        AIR_RAIDER(0.45f, 0.30f, 0.00f),
        /** Legs, hover, and naval flankers: exploits mountain/water blind spots and dead angles. */
        INFILTRATOR(0.35f, 0.28f, 1.40f);

        public final float threatWeight;
        public final float casualtyWeight;
        public final float breachWeight;

        SquadRole(float threatWeight, float casualtyWeight, float breachWeight){
            this.threatWeight = threatWeight;
            this.casualtyWeight = casualtyWeight;
            this.breachWeight = breachWeight;
        }
    }

    /** Seven macro tactical states driven by EnemyTheaterCommander (v1 6-state FSM + v2 INTERCEPT). */
    public enum SquadState{
        RALLY,
        FOCUSED_PUSH,
        FLANK_RAID,
        DEFEND_BASE,
        RETREAT,
        HUNT_SURVIVORS,
        /** Mid-route interception of confirmed outgoing player strike groups. */
        INTERCEPT
    }

    /**
     * Five v2 tactical squad archetypes layered cleanly atop {@link SquadRole} & {@link TacticalDomain}.
     * Governs assembly composition, retreat resolve, target bias, and support/repair role behavior.
     */
    public enum TacticalArchetype{
        /** Frontline breakthrough fist: high durability, leads wall/turret breaches, carries escorts. */
        MAIN_PUSH(1.15f, 0.80f, 0.78f, 0.85f, 1.15f, 0.28f, "主力"),
        /** Ranged/mobile skirmisher: kites mobile forces, outranges turrets, executes mid-route intercepts. */
        SKIRMISH_KITE(0.85f, 1.15f, 1.15f, 0.95f, 0.95f, 0.16f, "拉扯"),
        /** High-burst/air/flank core & vital-node assassin: exploits hot breaches and exposed cores relentlessly. */
        DECAPITATE(1.30f, 1.05f, 0.85f, 1.15f, 1.65f, 0.18f, "斩首"),
        /** Fast/cheap backline disruptor: snipes power, logistics, and undefended flanks; preserves lives early. */
        HARASS(0.72f, 1.40f, 1.35f, 1.60f, 0.80f, 0.08f, "骚扰"),
        /** Safe-backline mobile repair/shield station catching wounded T3-T5 rotations & repairing key turrets. */
        FIELD_REPAIR(0.75f, 1.55f, 1.50f, 0.50f, 0.40f, 1.00f, "救护");

        /** Multiplier applied to base doctrine retreat loss threshold (>1 = more stubborn, <1 = preserves lives). */
        public final float retreatToleranceMult;
        /** Multiplier applied to domain threat avoidance during A* routing. */
        public final float threatAvoidMult;
        /** Multiplier applied to wall-breach reluctance during A* routing. */
        public final float breachReluctanceMult;
        /** Priority multiplier for economic/power/logistics targets. */
        public final float economyPriorityMult;
        /** Priority multiplier for cores, constructing cores, and hot-breach pushes. */
        public final float corePriorityMult;
        /** Target fraction of squad slots reserved for support/healer escorts. */
        public final float supportShareRatio;
        /** Concise Chinese label for Dev debug visualization. */
        public final String displayNameZh;

        TacticalArchetype(
            float retreatToleranceMult,
            float threatAvoidMult,
            float breachReluctanceMult,
            float economyPriorityMult,
            float corePriorityMult,
            float supportShareRatio,
            String displayNameZh
        ){
            this.retreatToleranceMult = retreatToleranceMult;
            this.threatAvoidMult = threatAvoidMult;
            this.breachReluctanceMult = breachReluctanceMult;
            this.economyPriorityMult = economyPriorityMult;
            this.corePriorityMult = corePriorityMult;
            this.supportShareRatio = supportShareRatio;
            this.displayNameZh = displayNameZh;
        }
    }

    /** Strategic response selected for a confirmed (>=2s) outgoing player strike cluster. */
    public enum InterceptDecision{
        /** Cluster is too weak, idle, or out of actionable window. */
        NONE,
        /** Cluster heads toward a vital own core: pre-position defenders BEFORE core takes damage. */
        EARLY_RECALL_DEFENSE,
        /** Isolated or exposed strike force crossing open ground/air: dispatch counter-domain interceptors. */
        MID_ROUTE_INTERCEPT,
        /** Major player army left their own base undefended: trigger counter-strike window on player flanks. */
        COUNTER_STRIKE_WINDOW
    }

    /** Unit tier grouping so low-tier swarms and T4/T5 elite spearheads form naturally. */
    public enum TierBracket{
        /** T1–T2 mass units (can form 16–32 unit swarms on late-game maps). */
        SWARM,
        /** T3 mid-heavy strike units (typically 4–10 per squad). */
        STRIKE,
        /** T4–T5 elite/boss units (typically 1–4 + support escorts). */
        HEAVY
    }

    /** Strategic importance classification of each AI-owned core in multi-core maps. */
    public enum CoreImportance{
        /** Disposable secondary Shard core when primary/critical cores remain intact. */
        OUTPOST,
        /** Major Foundation/industrial core supporting production and frontlines. */
        PRIMARY,
        /** Last surviving core or dominant Nucleus industrial heartland. */
        CRITICAL
    }

    /** Mobilization decision when an AI-owned core comes under player attack. */
    public enum DefenseResponse{
        /** No credible threat near this core. */
        NONE,
        /** Expendable outpost: local garrison holds while main offensive squads trade bases. */
        LOCAL_GARRISON_BASE_TRADE,
        /** Primary core: mobilize nearby/reserve squads to its fortified turret line. */
        PROPORTIONAL_DEFENSE,
        /** Critical/last core or overwhelming assault: recall active squads to turret defense line. */
        ALL_HANDS_DEFEND
    }

    /** Reusable zero-GC squad formation & anti-turtle timeout budget. */
    public static final class SquadBudget{
        public int minUnits;
        public int maxUnits;
        public float minPower;
        public float maxPower;
        public float maxRallySeconds;
    }

    private TacticalStrategyPolicy(){
    }

    /** Maps Mindustry unit tier (T1..T5) to combat power weight for squad budgeting and loss tracking. */
    public static float computeUnitCombatPower(int unitTier){
        switch(unitTier){
            case 1: return 1.0f;
            case 2: return 2.5f;
            case 3: return 6.0f;
            case 4: return 16.0f;
            case 5: return 40.0f;
            default: return unitTier > 5 ? 40.0f : 1.0f;
        }
    }

    /** Groups a unit tier into SWARM (T1–T2), STRIKE (T3), or HEAVY (T4–T5). */
    public static TierBracket classifyTierBracket(int unitTier){
        if(unitTier >= 4) return TierBracket.HEAVY;
        if(unitTier == 3) return TierBracket.STRIKE;
        return TierBracket.SWARM;
    }

    /** Classifies a unit capability profile into one of the 4 tactical squad roles. */
    public static SquadRole classifySquadRole(
        TacticalDomain domain,
        boolean isSupportEscort,
        boolean isCircleBomber,
        float effectiveRange
    ){
        if(domain == TacticalDomain.AIR){
            return SquadRole.AIR_RAIDER;
        }
        if(domain == TacticalDomain.NAVAL || domain == TacticalDomain.HOVER || domain == TacticalDomain.LEGS){
            if(!isSupportEscort && effectiveRange >= 210f){
                return SquadRole.ARTILLERY;
            }
            return SquadRole.INFILTRATOR;
        }
        // GROUND domain
        if(!isSupportEscort && !isCircleBomber && effectiveRange >= 175f){
            return SquadRole.ARTILLERY;
        }
        return SquadRole.ASSAULT;
    }

    /**
     * Computes normalized map intensity in {@code [0.0, 1.0]} from campaign sector threat,
     * current wave number, highest active enemy unit tier, own core count, and attack-mode flag.
     */
    public static float computeMapIntensity(
        float sectorThreat,
        int wave,
        int highestEnemyTier,
        int ownCoreCount,
        boolean attackMode
    ){
        float tierFactor = clamp01((Math.max(1, highestEnemyTier) - 1) / 4f);
        float waveFactor = clamp01(Math.max(0, wave - 1) / 55f);
        float coreFactor = ownCoreCount >= 3 ? 0.14f : (ownCoreCount == 2 ? 0.07f : 0f);
        float attackBonus = attackMode ? 0.12f : 0f;

        float base;
        if(sectorThreat > 0.001f){
            float threatClamped = clamp01(sectorThreat);
            // Campaign sector threat is primary signal; live wave & tier refine progression
            base = threatClamped * 0.58f + tierFactor * 0.27f + waveFactor * 0.15f;
        }else{
            // Non-campaign / custom maps derive intensity from live tier, wave, and base scale
            base = tierFactor * 0.55f + waveFactor * 0.35f + coreFactor;
        }
        return clamp01(base + attackBonus);
    }

    /**
     * Computes adaptive squad size and anti-turtle rally timeout based on map intensity,
     * unit tier bracket, slow-combat-pace setting, and coreless survivor-hunt state.
     */
    public static void computeSquadBudget(
        float mapIntensity,
        TierBracket bracket,
        boolean slowCombatPace,
        boolean huntSurvivors,
        SquadBudget out
    ){
        if(out == null || bracket == null) return;
        float t = clamp01(mapIntensity);

        if(bracket == TierBracket.SWARM){
            if(t < 0.28f){
                // Early maps: tiny/near-instant low-tier groups, no artificial stalling
                out.minUnits = t < 0.15f ? 2 : 4;
                out.maxUnits = 6;
                out.minPower = out.minUnits * 1.0f;
                out.maxPower = 9f;
                out.maxRallySeconds = 8f + t * 14f;
            }else if(t < 0.65f){
                // Mid-game maps: 8–14 T1/T2 combined squads
                float u = (t - 0.28f) / 0.37f;
                out.minUnits = Math.round(7f + u * 5f);
                out.maxUnits = Math.round(12f + u * 6f);
                out.minPower = 9f + u * 11f;
                out.maxPower = 22f + u * 14f;
                out.maxRallySeconds = 22f + u * 12f;
            }else{
                // Late / eradication maps: large 16–32 unit low-tier swarms
                float u = (t - 0.65f) / 0.35f;
                out.minUnits = Math.round(14f + u * 10f);
                out.maxUnits = Math.round(24f + u * 8f);
                out.minPower = 20f + u * 18f;
                out.maxPower = 44f + u * 24f;
                out.maxRallySeconds = 34f + u * 8f;
            }
        }else if(bracket == TierBracket.STRIKE){
            if(t < 0.28f){
                out.minUnits = 2;
                out.maxUnits = 4;
                out.minPower = 12f;
                out.maxPower = 24f;
                out.maxRallySeconds = 15f;
            }else if(t < 0.65f){
                float u = (t - 0.28f) / 0.37f;
                out.minUnits = Math.round(3f + u * 3f);
                out.maxUnits = Math.round(6f + u * 3f);
                out.minPower = 18f + u * 18f;
                out.maxPower = 36f + u * 18f;
                out.maxRallySeconds = 26f + u * 9f;
            }else{
                float u = (t - 0.65f) / 0.35f;
                out.minUnits = Math.round(6f + u * 3f);
                out.maxUnits = Math.round(10f + u * 4f);
                out.minPower = 36f + u * 18f;
                out.maxPower = 60f + u * 24f;
                out.maxRallySeconds = 35f + u * 8f;
            }
        }else{
            // HEAVY (T4–T5 elite spearheads: e.g. 2–4 T4 or 1–2 T5 + support escorts)
            if(t < 0.28f){
                out.minUnits = 1;
                out.maxUnits = 2;
                out.minPower = 16f;
                out.maxPower = 40f;
                out.maxRallySeconds = 18f;
            }else if(t < 0.65f){
                float u = (t - 0.28f) / 0.37f;
                out.minUnits = t < 0.45f ? 1 : 2;
                out.maxUnits = 4;
                out.minPower = 16f + u * 16f;
                out.maxPower = 56f + u * 16f;
                out.maxRallySeconds = 28f + u * 10f;
            }else{
                float u = (t - 0.65f) / 0.35f;
                out.minUnits = Math.round(2f + u * 2f);
                out.maxUnits = Math.round(4f + u * 2f);
                out.minPower = 32f + u * 24f;
                out.maxPower = 72f + u * 32f;
                out.maxRallySeconds = 36f + u * 8f;
            }
        }

        if(slowCombatPace){
            out.maxRallySeconds = Math.min(48f, out.maxRallySeconds * 1.12f);
        }

        if(huntSurvivors){
            // Coreless endgame: compress assembly ceiling to 10–15s so clearing never stalls
            out.maxRallySeconds = Math.min(out.maxRallySeconds, 12f);
            out.minUnits = Math.max(bracket == TierBracket.HEAVY ? 1 : 2, out.minUnits / 2);
            out.minPower = Math.max(2f, out.minPower * 0.5f);
        }
    }

    /**
     * Classifies an AI-owned core's strategic importance so defense mobilization protects
     * critical hubs and the final core while allowing base-trades on expendable outposts.
     */
    public static CoreImportance classifyCoreImportance(
        int totalOwnCores,
        int coreFootprintSize,
        int nearbyIndustrialBuildings,
        float nearbyFriendlyDefenseDps
    ){
        if(totalOwnCores <= 1){
            return CoreImportance.CRITICAL;
        }
        int baseScore = coreFootprintSize >= 5 ? 45 : (coreFootprintSize >= 4 ? 28 : 12);
        int industryScore = Math.min(40, Math.max(0, nearbyIndustrialBuildings) * 6);
        int defenseScore = nearbyFriendlyDefenseDps >= 180f ? 16 : (nearbyFriendlyDefenseDps >= 60f ? 8 : 0);
        int total = baseScore + industryScore + defenseScore;

        if(total >= 62){
            return CoreImportance.CRITICAL;
        }
        if(total >= 32){
            return CoreImportance.PRIMARY;
        }
        return CoreImportance.OUTPOST;
    }

    /**
     * Evaluates how strongly the commander should mobilize to defend a specific AI core.
     */
    public static DefenseResponse evaluateDefenseResponse(
        CoreImportance importance,
        float mobileThreatNearCore,
        float damageHeatNearCore,
        float localDefenderPower
    ){
        float urgency = Math.max(0f, mobileThreatNearCore) * 0.65f + Math.max(0f, damageHeatNearCore) * 0.85f;
        if(urgency < 35f){
            return DefenseResponse.NONE;
        }

        float localCapacity = Math.max(1f, localDefenderPower) * 24f;
        if(importance == CoreImportance.CRITICAL){
            if(urgency >= 110f || mobileThreatNearCore > localCapacity){
                return DefenseResponse.ALL_HANDS_DEFEND;
            }
            return DefenseResponse.PROPORTIONAL_DEFENSE;
        }
        if(importance == CoreImportance.PRIMARY){
            if(urgency >= 260f && mobileThreatNearCore > localCapacity * 1.6f){
                return DefenseResponse.ALL_HANDS_DEFEND;
            }
            return DefenseResponse.PROPORTIONAL_DEFENSE;
        }
        // Disposable outpost: hold locally if convenient, never abort main offensive push
        return DefenseResponse.LOCAL_GARRISON_BASE_TRADE;
    }

    /**
     * Evaluates a player core's vulnerability score for multi-core target selection.
     * Higher score = softer, higher-priority breakthrough target.
     */
    public static float scorePlayerCoreVulnerability(
        float coreStrategicValue,
        float areaDefenseThreat,
        float areaCasualtyHeat,
        float distanceToSquadCenter
    ){
        float denom = 1f + Math.max(0f, areaDefenseThreat) * 0.08f
            + Math.max(0f, areaCasualtyHeat) * 0.03f
            + Math.max(0f, distanceToSquadCenter) * 0.0005f;
        return Math.max(1f, coreStrategicValue) / denom;
    }

    /**
     * Determines whether an attacking squad should execute a tactical retreat (45% loss stop).
     */
    public static boolean shouldSquadRetreat(
        SquadState currentState,
        float currentCombatPower,
        float peakCombatPower,
        float stalledSeconds,
        boolean nearFinishingPlayerCore
    ){
        if(nearFinishingPlayerCore) return false;
        if(currentState != SquadState.FOCUSED_PUSH && currentState != SquadState.FLANK_RAID){
            return false;
        }
        if(peakCombatPower <= 0.01f) return false;

        float ratio = currentCombatPower / peakCombatPower;
        if(ratio <= 0.40f){
            // Catastrophic 60%+ loss: immediately save remaining survivors
            return true;
        }
        // Standard 45% loss threshold combined with stalled breakthrough progress
        return ratio <= 0.55f && stalledSeconds >= 4.5f;
    }

    /**
     * Scores how well a squad counters a surviving player unit's domain during coreless hunting.
     * Returns {@code -1f} if the squad cannot effectively engage that domain (e.g. pure-ground vs air).
     */
    public static float scoreCounterDomainMatch(
        boolean squadCanHitAir,
        boolean squadCanHitGround,
        TacticalDomain squadDomain,
        TacticalDomain survivorDomain
    ){
        if(survivorDomain == TacticalDomain.AIR){
            if(!squadCanHitAir) return -1f;
            if(squadDomain == TacticalDomain.AIR) return 3.0f;
            return 2.0f;
        }
        if(survivorDomain == TacticalDomain.NAVAL){
            if(!squadCanHitGround) return -1f;
            if(squadDomain == TacticalDomain.NAVAL) return 3.0f;
            if(squadDomain == TacticalDomain.AIR) return 2.8f;
            if(squadDomain == TacticalDomain.HOVER) return 2.2f;
            return 0.4f;
        }
        // GROUND / LEGS / HOVER survivor
        if(!squadCanHitGround) return -1f;
        if(squadDomain == TacticalDomain.NAVAL) return 0.5f;
        return squadDomain == TacticalDomain.AIR ? 2.4f : 2.2f;
    }

    // ==================== V2 ARCHETYPE, DUAL-DOMAIN, REGROUPING & INTERCEPT POLICIES ====================

    /**
     * Classifies a squad into one of the five v2 {@link TacticalArchetype} roles using its
     * underlying {@link SquadRole}, traversal domain, tier bracket, support composition, active
     * doctrine biases, and current theater counts so v1 roles and v2 archetypes operate as one system.
     */
    public static TacticalArchetype classifyTacticalArchetype(
        SquadRole role,
        TacticalDomain domain,
        TierBracket bracket,
        boolean pureSupportSquad,
        boolean hasHighTierAllyFrontline,
        boolean hasHotBreachOrExposedCore,
        float doctrineCoreRushBias,
        float doctrineEconomyFocusBias,
        float doctrineSkirmishKiteBias,
        int existingMainPushCount,
        int existingDecapitateCount,
        int existingHarassCount,
        int existingFieldRepairCount
    ){
        if(pureSupportSquad){
            // Dedicated field-repair station only when high-tier combat squads exist and we don't oversupply stations
            return (hasHighTierAllyFrontline && existingFieldRepairCount < 2)
                ? TacticalArchetype.FIELD_REPAIR
                : TacticalArchetype.MAIN_PUSH;
        }
        if(role == null){
            return TacticalArchetype.MAIN_PUSH;
        }

        // AIR_RAIDER splits naturally between DECAPITATE (heavy/strike core & breach killers) and HARASS (light/economic)
        if(role == SquadRole.AIR_RAIDER){
            if(doctrineCoreRushBias >= 1.50f || hasHotBreachOrExposedCore){
                return TacticalArchetype.DECAPITATE;
            }
            if(bracket == TierBracket.HEAVY){
                if(doctrineEconomyFocusBias >= 1.50f && existingHarassCount == 0 && existingDecapitateCount >= 1){
                    return TacticalArchetype.HARASS;
                }
                return TacticalArchetype.DECAPITATE;
            }
            if(bracket == TierBracket.SWARM){
                if(doctrineEconomyFocusBias >= 1.35f || existingDecapitateCount >= 1){
                    return TacticalArchetype.HARASS;
                }
                return TacticalArchetype.SKIRMISH_KITE;
            }
            // STRIKE air: split cleanly between decapitation and harassment
            return (existingDecapitateCount <= existingHarassCount && doctrineEconomyFocusBias < 1.55f)
                ? TacticalArchetype.DECAPITATE
                : TacticalArchetype.HARASS;
        }

        // ARTILLERY: long-range kiting / siege skirmisher, or MAIN_PUSH support under heavy siege / all-in
        if(role == SquadRole.ARTILLERY){
            if(doctrineCoreRushBias >= 1.50f){
                return TacticalArchetype.MAIN_PUSH;
            }
            if(doctrineSkirmishKiteBias >= 0.80f){
                return TacticalArchetype.SKIRMISH_KITE;
            }
            return TacticalArchetype.MAIN_PUSH;
        }

        // INFILTRATOR (legs / hover / naval): exploits flanks -> DECAPITATE on heavy/breach, HARASS on light, SKIRMISH mid
        if(role == SquadRole.INFILTRATOR){
            if(bracket == TierBracket.HEAVY || hasHotBreachOrExposedCore || doctrineCoreRushBias >= 1.50f){
                return TacticalArchetype.DECAPITATE;
            }
            if(bracket == TierBracket.SWARM || doctrineEconomyFocusBias >= 1.40f){
                return TacticalArchetype.HARASS;
            }
            return existingDecapitateCount == 0 ? TacticalArchetype.DECAPITATE : TacticalArchetype.SKIRMISH_KITE;
        }

        // ASSAULT (ground brawlers/tanks): backbone MAIN_PUSH, with light swarms able to HARASS under ECONOMIC_RAID
        if(bracket == TierBracket.SWARM && doctrineEconomyFocusBias >= 1.50f && existingMainPushCount >= 1){
            return TacticalArchetype.HARASS;
        }
        return TacticalArchetype.MAIN_PUSH;
    }

    /**
     * Domain-aware player core vulnerability score for v2 multi-core & blind-spot targeting.
     * Rewards cores whose defenses are weak against THIS squad's domain (e.g. AA-blind core for AIR,
     * ground-blind or empty-ammo flank for GROUND) and gives a blind-spot bonus when the opposing
     * domain is heavily fortified while our own domain is exposed.
     */
    public static float scorePlayerCoreVulnerabilityDualDomain(
        float coreStrategicValue,
        float ownDomainThreat,
        float oppositeDomainThreat,
        float areaCasualtyHeat,
        float distanceToSquadCenter,
        boolean hasHotBreachNearCore
    ){
        float own = Math.max(0f, ownDomainThreat);
        float opp = Math.max(0f, oppositeDomainThreat);
        float cas = Math.max(0f, areaCasualtyHeat);
        float dist = Math.max(0f, distanceToSquadCenter);

        float denom = 1f + own * 0.09f + cas * 0.025f + dist * 0.00045f;
        float score = Math.max(1f, coreStrategicValue) / denom;

        // Blind-spot exploitation bonus: player invested in the wrong turret domain here (or ran out of ammo)
        if(own <= 25f && opp >= 60f){
            score *= 1.35f;
        }else if(own <= 8f){
            // Completely undefended / empty-ammo core corridor
            score *= 1.25f;
        }
        if(hasHotBreachNearCore){
            score *= 1.60f;
        }
        return score;
    }

    /**
     * Combat-lock guard for dynamic squad regrouping & archetype reassignment.
     * Prevents mid-fight splits or role flips that would break attack tempo:
     * only idle/rallying or disengaged retreating squads without a combat lock may be reorganized.
     */
    public static boolean canRegroupOrReassign(
        SquadState state,
        boolean combatLocked,
        float secondsSinceLastDamage
    ){
        if(combatLocked) return false;
        if(state == SquadState.RALLY) return true;
        return state == SquadState.RETREAT && secondsSinceLastDamage >= 2.5f;
    }

    /**
     * One-way hot-reinforcement eligibility: allows nearby rallying reinforcements to fold into
     * an active under-strength offensive squad of the same domain without ever pulling units OUT of combat.
     */
    public static boolean canHotReinforceSquad(
        SquadState targetState,
        boolean sameDomain,
        boolean compatibleRoleOrSupport,
        int targetMembers,
        int maxUnits,
        float distanceWorld,
        float targetEffectiveHpRatio
    ){
        if(!sameDomain || !compatibleRoleOrSupport) return false;
        if(targetState != SquadState.FOCUSED_PUSH && targetState != SquadState.FLANK_RAID
            && targetState != SquadState.INTERCEPT){
            return false;
        }
        if(targetMembers <= 0 || targetMembers >= maxUnits) return false;
        if(distanceWorld > 440f) return false;
        // Don't feed fresh reinforcements into a doomed squad that is seconds away from retreating
        return targetEffectiveHpRatio >= 0.48f;
    }

    /**
     * Evaluates a confirmed (>=2.0s) outgoing player strike cluster to decide between
     * early core defense pre-positioning, mid-route interception, or counter-strike window.
     */
    public static InterceptDecision evaluateInterceptOpportunity(
        boolean clusterConfirmed,
        float clusterTotalDps,
        boolean headingTowardOwnCore,
        CoreImportance threatenedCoreImportance,
        float distToOwnCoreWorld,
        float distFromPlayerCoreWorld,
        float ownLocalDefenderPower
    ){
        if(!clusterConfirmed || clusterTotalDps < 22f){
            return InterceptDecision.NONE;
        }

        // 1. Heading toward a vital AI core from mid/long distance -> pre-position defenders BEFORE impact
        if(headingTowardOwnCore
            && (threatenedCoreImportance == CoreImportance.CRITICAL || threatenedCoreImportance == CoreImportance.PRIMARY)
            && distToOwnCoreWorld <= 920f){
            float localCap = Math.max(1f, ownLocalDefenderPower) * 26f;
            if(threatenedCoreImportance == CoreImportance.CRITICAL || clusterTotalDps >= localCap * 0.75f){
                return InterceptDecision.EARLY_RECALL_DEFENSE;
            }
        }

        // 2. Heavy player main army committed far away from player's own core -> strike exposed player flanks!
        if(clusterTotalDps >= 220f && distFromPlayerCoreWorld >= 420f
            && (!headingTowardOwnCore || threatenedCoreImportance == CoreImportance.OUTPOST)){
            return InterceptDecision.COUNTER_STRIKE_WINDOW;
        }

        // 3. Isolated or mid-sized player strike force crossing open field -> ambush/intercept mid-route!
        if(distFromPlayerCoreWorld >= 220f && clusterTotalDps <= 320f){
            return InterceptDecision.MID_ROUTE_INTERCEPT;
        }

        return InterceptDecision.NONE;
    }

    private static float clamp01(float v){
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }
}
