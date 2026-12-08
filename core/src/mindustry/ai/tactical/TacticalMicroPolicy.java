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
     * Scores a hostile player building for squad focus-fire selection.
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
     * or kite backwards from an approaching enemy.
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
     * heavy units during coordinated pushes, while moving at full urgency during defense/retreat.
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
        if(state == SquadState.DEFEND_BASE || state == SquadState.RETREAT || state == SquadState.HUNT_SURVIVORS){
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
