package mindustry.ai.tactical;

import mindustry.ai.tactical.TacticalStrategyPolicy.*;

/**
 * Layer 4 pure-Java single-unit micro math and priority policy (zero Mindustry singletons).
 *
 * Encapsulates:
 * - Role-differentiated siege focus-fire priorities:
 *   AIR_RAIDER prioritizes constructing cores, power hubs/reactors, and launch pads/ports;
 *   ground/artillery/infiltrator squads prioritize repair/shield projectors, then active turrets.
 * - Anti-army / coreless survivor focus-fire priority (support/healers first, then T5/T4 threats).
 * - 88% effective-range kiting standoff band & 65% retreat trigger.
 * - O(1) AOE anti-splash spacing (2.5x combined radius in AOE zones vs 1.15x compact spacing).
 * - Elastic synchronized march speed pacing.
 *
 * Strictly compatible with Android minSdk = 21.
 */
public final class TacticalMicroPolicy{

    /** Optimal ranged standoff fraction of effective weapon range. */
    public static final float KITING_OPTIMAL_RANGE_RATIO = 0.88f;
    /** Distance ratio below which ranged combat units actively backpedal from approaching enemies. */
    public static final float KITING_RETREAT_RANGE_RATIO = 0.65f;
    /** Minimum weapon range (world units) required to engage ranged kiting logic. */
    public static final float KITING_MIN_EFFECTIVE_RANGE = 110f;

    /** Peer separation multiplier inside active splash/AOE turret zones. */
    public static final float AOE_SPREAD_MULTIPLIER = 2.5f;
    /** Compact peer separation multiplier outside AOE zones. */
    public static final float NORMAL_SPACING_MULTIPLIER = 1.15f;

    /** Hysteresis bonus applied to the squad's current valid focus target to avoid rapid target flip-flop. */
    public static final float FOCUS_STICKINESS_BONUS = 28f;

    /** Strategic building categories for role-differentiated focus fire. */
    public enum BuildingCategory{
        CONSTRUCTING_CORE,
        /** Player defense turret/wall/shield currently under field reconstruction (v2 priority snipe). */
        CONSTRUCTING_DEFENSE,
        POWER_HUB_OR_REACTOR,
        LAUNCH_PAD_OR_PORT,
        REPAIR_OR_SHIELD,
        ACTIVE_TURRET,
        CORE,
        PRODUCTION,
        OTHER_BUILDING
    }

    /** Movement stance returned by ranged kiting evaluation. */
    public enum KiteAction{
        ADVANCE,
        HOLD,
        KITE_BACK
    }

    private TacticalMicroPolicy(){
    }

    /**
     * Scores a hostile player building for squad focus-fire selection (v1 API preserved).
     * AIR_RAIDER prioritizes power/launch infrastructure; land/artillery/infiltrators prioritize
     * repair/shield support blocks and active turrets before breaking through to the core.
     */
    public static float scoreBuildingFocusPriority(
        SquadRole role,
        BuildingCategory category,
        float healthRatio,
        float turretDps,
        float distanceWorld
    ){
        if(category == null) return 0f;
        float base;

        if(role == SquadRole.AIR_RAIDER){
            switch(category){
                case CONSTRUCTING_CORE: base = 260f; break;
                case POWER_HUB_OR_REACTOR: base = 225f; break;
                case LAUNCH_PAD_OR_PORT: base = 205f; break;
                case CONSTRUCTING_DEFENSE: base = 185f; break;
                case CORE: base = 170f; break;
                case REPAIR_OR_SHIELD: base = 145f; break;
                case ACTIVE_TURRET: base = 120f + Math.min(60f, Math.max(0f, turretDps) * 0.20f); break;
                case PRODUCTION: base = 95f; break;
                default: base = 30f; break;
            }
        }else{
            // ASSAULT, ARTILLERY, INFILTRATOR: strip repair/shields first, then active turrets
            switch(category){
                case CONSTRUCTING_CORE: base = 250f; break;
                case REPAIR_OR_SHIELD: base = 230f; break;
                case CONSTRUCTING_DEFENSE: base = 215f; break;
                case ACTIVE_TURRET: base = 180f + Math.min(70f, Math.max(0f, turretDps) * 0.25f); break;
                case CORE: base = 160f; break;
                case POWER_HUB_OR_REACTOR: base = 140f; break;
                case LAUNCH_PAD_OR_PORT: base = 135f; break;
                case PRODUCTION: base = 95f; break;
                default: base = 30f; break;
            }
        }

        // Low-HP finisher bonus encourages clean focus kills instead of leaving structures at 15% HP
        float finisherBonus = (1f - clamp01(healthRatio)) * 45f;
        float distPenalty = Math.max(0f, distanceWorld) * 0.18f;
        return base + finisherBonus - distPenalty;
    }

    /**
     * v2 archetype- and doctrine-modulated building focus-fire priority.
     * Makes DECAPITATE lock onto exposed cores/vital nodes, HARASS dismantle power/logistics,
     * and all offensive archetypes aggressively deny field-reconstructed turrets/walls.
     */
    public static float scoreBuildingFocusPriorityV2(
        SquadRole role,
        TacticalArchetype archetype,
        TacticalDoctrinePolicy.TheaterDoctrine doctrine,
        BuildingCategory category,
        float healthRatio,
        float turretDps,
        float distanceWorld,
        boolean nearOpenBreach
    ){
        float score = scoreBuildingFocusPriority(role, category, healthRatio, turretDps, distanceWorld);
        if(category == null) return score;

        float coreBias = doctrine != null ? doctrine.coreRushBias : 1f;
        float econBias = doctrine != null ? doctrine.economyFocusBias : 1f;
        float archCore = archetype != null ? archetype.corePriorityMult : 1f;
        float archEcon = archetype != null ? archetype.economyPriorityMult : 1f;

        switch(category){
            case CORE:
                score += (coreBias * archCore - 1f) * 90f;
                if(nearOpenBreach){
                    score += 85f;
                }
                break;
            case CONSTRUCTING_CORE:
                score += (coreBias * archCore - 1f) * 55f + 20f;
                break;
            case CONSTRUCTING_DEFENSE:
                // Deny player frontline rebuilding immediately before turrets come online
                score += 35f;
                break;
            case POWER_HUB_OR_REACTOR:
            case LAUNCH_PAD_OR_PORT:
            case PRODUCTION:
                score += (econBias * archEcon - 1f) * 75f;
                break;
            case REPAIR_OR_SHIELD:
                if(archetype == TacticalArchetype.MAIN_PUSH || archetype == TacticalArchetype.SKIRMISH_KITE){
                    score += 28f;
                }
                break;
            default:
                break;
        }
        return score;
    }

    /**
     * Scores a hostile living player unit for anti-army / coreless survivor focus fire.
     * Always prioritizes healing/shielding support units first, then high-tier T4/T5 threats.
     */
    public static float scoreUnitFocusPriority(
        boolean targetIsSupport,
        int targetTier,
        float targetHealthRatio,
        float targetDps,
        float distanceWorld
    ){
        float base;
        if(targetIsSupport){
            base = 235f;
        }else{
            switch(targetTier){
                case 5: base = 215f; break;
                case 4: base = 185f; break;
                case 3: base = 140f; break;
                case 2: base = 105f; break;
                default: base = 80f; break;
            }
            base += Math.min(40f, Math.max(0f, targetDps) * 0.15f);
        }

        float finisherBonus = (1f - clamp01(targetHealthRatio)) * 55f;
        // Self-defense bonus: point-blank hostile combatants actively chewing up the squad
        // should outrank distant backline repair blocks during close encounters.
        float closeThreatBonus = 0f;
        if(targetDps > 5f && distanceWorld < 140f){
            closeThreatBonus = (1f - Math.max(0f, distanceWorld) / 140f) * 125f;
        }
        float distPenalty = Math.max(0f, distanceWorld) * 0.22f;
        return base + finisherBonus + closeThreatBonus - distPenalty;
    }

    /**
     * Determines whether a combat unit should advance, hold at ~88% optimal firing range,
     * or kite backwards from an approaching enemy (v1 API preserved).
     */
    public static KiteAction evaluateKiteAction(
        SquadState state,
        SquadRole role,
        boolean isSuicide,
        boolean isCircleBomber,
        boolean isSupportEscort,
        float effectiveRange,
        float distanceToTarget,
        boolean targetIsMobileUnit
    ){
        // Special archetypes and short-range brawlers never backpedal-kite
        if(isSuicide || isCircleBomber || isSupportEscort || effectiveRange < KITING_MIN_EFFECTIVE_RANGE){
            return KiteAction.ADVANCE;
        }
        // Retreating squads focus exclusively on disengaging along their retreat route
        if(state == SquadState.RETREAT){
            return KiteAction.ADVANCE;
        }

        float holdMax = effectiveRange * 0.92f;
        // During base defense, hold the fortified turret line instead of kiting away from the core
        if(state == SquadState.DEFEND_BASE){
            return distanceToTarget <= holdMax ? KiteAction.HOLD : KiteAction.ADVANCE;
        }

        if(distanceToTarget > holdMax){
            return KiteAction.ADVANCE;
        }

        float retreatRatio = (role == SquadRole.ARTILLERY) ? 0.72f : KITING_RETREAT_RANGE_RATIO;
        if(targetIsMobileUnit && distanceToTarget < effectiveRange * retreatRatio){
            return KiteAction.KITE_BACK;
        }
        if(role == SquadRole.ARTILLERY && distanceToTarget < effectiveRange * 0.60f){
            return KiteAction.KITE_BACK;
        }
        return KiteAction.HOLD;
    }

    /**
     * v2 static-turret outrange poking evaluator: when this unit strictly outranges an active
     * hostile turret that can hit our domain, stay strictly inside [turretRange + 12, effectiveRange * 0.94]
     * and backpedal if momentum carried us inside the turret's firing circle.
     */
    public static KiteAction evaluateTurretOutrangeAction(
        SquadState state,
        TacticalArchetype archetype,
        boolean isSuicide,
        boolean isCircleBomber,
        boolean isSupportEscort,
        float unitEffectiveRange,
        float targetTurretRange,
        boolean turretCanHitOwnDomain,
        float distanceToTarget
    ){
        if(isSuicide || isCircleBomber || isSupportEscort
            || state == SquadState.RETREAT || state == SquadState.DEFEND_BASE){
            return KiteAction.ADVANCE;
        }
        // Must genuinely outrange an active threatening turret by at least 2 tiles (16 world units)
        if(!turretCanHitOwnDomain || targetTurretRange <= 1f || unitEffectiveRange <= targetTurretRange + 16f){
            return distanceToTarget > unitEffectiveRange * 0.92f ? KiteAction.ADVANCE : KiteAction.HOLD;
        }
        // Decapitation squads rushing a core shouldn't back away from minor peripheral turrets
        if(archetype == TacticalArchetype.DECAPITATE && targetTurretRange < 120f){
            return distanceToTarget > unitEffectiveRange * 0.90f ? KiteAction.ADVANCE : KiteAction.HOLD;
        }

        float safeFloor = targetTurretRange + 10f;
        float pokeCeiling = unitEffectiveRange * 0.96f;
        if(safeFloor + 4f < pokeCeiling){
            if(distanceToTarget < safeFloor){
                return KiteAction.KITE_BACK;
            }
            if(distanceToTarget > pokeCeiling){
                return KiteAction.ADVANCE;
            }
            return KiteAction.HOLD;
        }
        return distanceToTarget > unitEffectiveRange * 0.92f ? KiteAction.ADVANCE : KiteAction.HOLD;
    }

    /**
     * v2 single-unit T3-T5 wounded-rotation hysteresis state machine (zero jitter).
     * High-tier combatants drop behind healthy squadmates / repair bubbles when HP falls below
     * the doctrine threshold (e.g. 32%) and only return to the frontline once healed past +30% hysteresis.
     */
    public static boolean evaluateWoundedRotation(
        boolean currentlyRotating,
        int unitTier,
        boolean isSuicide,
        boolean isSupportEscort,
        boolean inCoreFinisherOrRetreat,
        float healthRatio,
        float doctrineEnterHpRatio,
        int healthyCombatPeersInSquad,
        float currentSquadRotatingRatio
    ){
        if(unitTier < 3 || isSuicide || isSupportEscort || inCoreFinisherOrRetreat){
            return false;
        }
        if(healthyCombatPeersInSquad <= 0){
            // Last standing combatant must keep fighting rather than kiting endlessly alone
            return false;
        }

        float enterRatio = Math.max(0.14f, Math.min(0.45f, doctrineEnterHpRatio));
        float exitRatio = Math.min(0.76f, enterRatio + 0.30f);

        if(currentlyRotating){
            return healthRatio < exitRatio;
        }
        // Cap simultaneous rotating members at 40% so the squad frontline never collapses
        if(currentSquadRotatingRatio >= 0.40f){
            return false;
        }
        return healthRatio <= enterRatio;
    }

    /**
     * Computes a safe back-fire position for a healer/shielder behind its protected ally
     * relative to the hostile threat direction, staying within effective heal/shield coverage.
     */
    public static void computeSupportSafePosition(
        float allyX,
        float allyY,
        float threatX,
        float threatY,
        float desiredBackOffset,
        float[] outXY
    ){
        if(outXY == null || outXY.length < 2) return;
        float dx = allyX - threatX;
        float dy = allyY - threatY;
        float distSq = dx * dx + dy * dy;
        float offset = Math.max(16f, desiredBackOffset);
        if(distSq < 1f){
            outXY[0] = allyX;
            outXY[1] = allyY;
            return;
        }
        float inv = 1f / (float)Math.sqrt(distSq);
        outXY[0] = allyX + dx * inv * offset;
        outXY[1] = allyY + dy * inv * offset;
    }

    /**
     * Computes role/range-layered standoff ratio inside a mixed squad so tanks step forward,
     * mid-range units hold center, and long-range artillery/snipers stay cleanly at the rear.
     */
    public static float computeFormationLayerStandoffRatio(
        TacticalArchetype archetype,
        float effectiveRange,
        boolean isSupportEscort
    ){
        if(isSupportEscort) return 0.94f;
        if(effectiveRange < KITING_MIN_EFFECTIVE_RANGE) return 0.65f;
        if(archetype == TacticalArchetype.SKIRMISH_KITE || effectiveRange >= 210f){
            return 0.93f;
        }
        if(archetype == TacticalArchetype.MAIN_PUSH && effectiveRange < 165f){
            return 0.78f;
        }
        return KITING_OPTIMAL_RANGE_RATIO;
    }

    /**
     * Deterministic wing-flank angle offset (in degrees) when pinching a retreating player mobile unit:
     * prevents single-file chasing while guaranteeing zero left/right jitter.
     */
    public static float computeAntiKiteFlankAngleDeg(
        int unitId,
        boolean targetIsRetreatingMobileUnit,
        float distanceToTarget,
        float effectiveRange
    ){
        if(!targetIsRetreatingMobileUnit) return 0f;
        if(distanceToTarget <= effectiveRange * 0.78f || distanceToTarget > effectiveRange * 2.2f){
            return 0f;
        }
        return (unitId & 1) == 0 ? 24f : -24f;
    }

    /** Computes desired center-to-center spacing between two same-squad units. */
    public static float computeDesiredPeerSpacing(float selfHitSize, float peerHitSize, boolean inAoeHazard){
        float combinedRadius = Math.max(8f, (Math.max(4f, selfHitSize) + Math.max(4f, peerHitSize)) * 0.5f);
        return combinedRadius * (inAoeHazard ? AOE_SPREAD_MULTIPLIER : NORMAL_SPACING_MULTIPLIER);
    }

    /**
     * Accumulates a lightweight artificial-potential-field repulsion vector away from a nearby
     * squadmate into {@code outXY[0..1]}. Expands automatically to 2.5x radius inside AOE zones.
     */
    public static void accumulatePeerSeparation(
        float selfX,
        float selfY,
        float selfHitSize,
        float peerX,
        float peerY,
        float peerHitSize,
        boolean inAoeHazard,
        float[] outXY
    ){
        if(outXY == null || outXY.length < 2) return;
        float desired = computeDesiredPeerSpacing(selfHitSize, peerHitSize, inAoeHazard);
        float dx = selfX - peerX;
        float dy = selfY - peerY;
        float distSq = dx * dx + dy * dy;
        if(distSq >= desired * desired) return;

        if(distSq < 0.0001f){
            // Deterministic micro nudge to break exact spawn overlap without RNG
            outXY[0] += 0.5f;
            outXY[1] += 0.5f;
            return;
        }

        float dist = (float)Math.sqrt(distSq);
        float strength = (desired - dist) / desired;
        if(inAoeHazard){
            strength *= 1.35f;
        }
        float invDist = 1f / dist;
        outXY[0] += dx * invDist * strength;
        outXY[1] += dy * invDist * strength;
    }

    /**
     * Computes elastic synchronized march speed so fast frontliners stay aligned with slower
     * heavy units during coordinated pushes, while moving at full urgency during defense/retreat/intercept.
     */
    public static float computeSynchronizedMoveSpeed(
        float unitBaseSpeed,
        float squadSyncSpeed,
        float aheadProjection,
        float cohesionRadius,
        SquadState state
    ){
        float safeBase = Math.max(0.1f, unitBaseSpeed);
        if(squadSyncSpeed <= 0.05f){
            return safeBase;
        }
        if(state == SquadState.DEFEND_BASE || state == SquadState.RETREAT
            || state == SquadState.HUNT_SURVIVORS || state == SquadState.INTERCEPT){
            return safeBase;
        }

        float cruise = Math.min(safeBase, squadSyncSpeed);
        float radius = Math.max(32f, cohesionRadius);

        if(aheadProjection > radius * 0.65f){
            // Ahead of squad column: smoothly brake down to 35% cruise so slower members catch up
            float excess = Math.min(1f, (aheadProjection - radius * 0.65f) / radius);
            return cruise * (1f - 0.65f * excess);
        }
        if(aheadProjection < -radius * 0.5f){
            // Trailing behind column: allow up to 1.35x catch-up burst capped by unit's own top speed
            float lag = Math.min(1f, (-aheadProjection - radius * 0.5f) / radius);
            return Math.min(safeBase, cruise * (1f + 0.35f * lag));
        }
        return cruise;
    }

    private static float clamp01(float v){
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }
}
