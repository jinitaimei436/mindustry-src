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

    /** Six macro tactical states driven by EnemyTheaterCommander. */
    public enum SquadState{
        RALLY,
        FOCUSED_PUSH,
        FLANK_RAID,
        DEFEND_BASE,
        RETREAT,
        HUNT_SURVIVORS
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

    private static float clamp01(float v){
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }
}
