package mindustry.ai.tactical;

import arc.util.*;
import mindustry.ai.types.*;
import mindustry.entities.abilities.*;
import mindustry.game.troops.*;
import mindustry.type.*;

/**
 * Immutable capability profile derived from a {@link UnitType} and its native AI controller class.
 * Used by Layer 3 squad formation and Layer 4 unit micro without re-inspecting weapon/ability arrays every frame.
 */
public final class TacticalUnitProfile{
    public final TacticalDomain domain;
    public final boolean isSupportEscort;
    public final boolean isCircleBomber;
    public final boolean isSuicide;
    public final boolean canBoost;
    public final boolean canHitGround;
    public final boolean canHitAir;
    public final boolean hasWeapons;
    public final float effectiveRange;
    public final float estimatedDps;
    public final int unitTier;
    public final float moveSpeed;
    public final float hitSize;

    public TacticalUnitProfile(
        TacticalDomain domain,
        boolean isSupportEscort,
        boolean isCircleBomber,
        boolean isSuicide,
        boolean canBoost,
        boolean canHitGround,
        boolean canHitAir,
        boolean hasWeapons,
        float effectiveRange,
        float estimatedDps,
        int unitTier,
        float moveSpeed,
        float hitSize
    ){
        this.domain = domain;
        this.isSupportEscort = isSupportEscort;
        this.isCircleBomber = isCircleBomber;
        this.isSuicide = isSuicide;
        this.canBoost = canBoost;
        this.canHitGround = canHitGround;
        this.canHitAir = canHitAir;
        this.hasWeapons = hasWeapons;
        this.effectiveRange = effectiveRange;
        this.estimatedDps = estimatedDps;
        this.unitTier = unitTier;
        this.moveSpeed = moveSpeed;
        this.hitSize = hitSize;
    }

    private static final arc.struct.ObjectMap<UnitType, arc.struct.ObjectMap<Class<?>, TacticalUnitProfile>> PROFILE_CACHE = new arc.struct.ObjectMap<>();
    private static final arc.struct.ObjectMap<UnitType, UnitTypeMeta> META_CACHE = new arc.struct.ObjectMap<>();
    private static final Class<?> NULL_CONTROLLER_KEY = Void.class;

    private static final class UnitTypeMeta{
        final float estimatedDps;
        final int unitTier;
        final boolean hasSupportTrait;

        UnitTypeMeta(float estimatedDps, int unitTier, boolean hasSupportTrait){
            this.estimatedDps = estimatedDps;
            this.unitTier = unitTier;
            this.hasSupportTrait = hasSupportTrait;
        }
    }

    private static UnitTypeMeta getOrComputeMeta(UnitType type){
        UnitTypeMeta meta = META_CACHE.get(type);
        if(meta != null) return meta;

        float dps = Math.max(0f, type.estimateDps());
        int tier = SectorTroopAirliftManager.classifyUnitTier(type);
        boolean supportTrait = type.canHeal;
        if(!supportTrait && type.abilities != null){
            for(int i = 0; i < type.abilities.size; i++){
                Ability a = type.abilities.get(i);
                if(a instanceof RepairFieldAbility || a instanceof ForceFieldAbility || a instanceof StatusFieldAbility){
                    supportTrait = true;
                    break;
                }
            }
        }
        meta = new UnitTypeMeta(dps, tier, supportTrait);
        META_CACHE.put(type, meta);
        return meta;
    }

    /** Returns cached {@link UnitType#estimateDps()} (clamped >= 0) without re-iterating weapon arrays. */
    public static float getCachedEstimatedDps(@Nullable UnitType type){
        if(type == null) return 0f;
        return getOrComputeMeta(type).estimatedDps;
    }

    /** Returns cached {@link SectorTroopAirliftManager#classifyUnitTier(UnitType)} result. */
    public static int getCachedUnitTier(@Nullable UnitType type){
        if(type == null) return 0;
        return getOrComputeMeta(type).unitTier;
    }

    /** Returns cached static support trait (canHeal or repair/force/status field ability) for a UnitType. */
    public static boolean hasCachedSupportTrait(@Nullable UnitType type){
        if(type == null) return false;
        return getOrComputeMeta(type).hasSupportTrait;
    }

    /** Classifies a Mindustry {@link UnitType} into one of the 5 coarse-grid traversal domains. */
    public static TacticalDomain classifyDomain(@Nullable UnitType type){
        if(type == null) return TacticalDomain.GROUND;
        if(type.flying) return TacticalDomain.AIR;
        if(type.naval) return TacticalDomain.NAVAL;
        if(type.hovering) return TacticalDomain.HOVER;
        if(type.allowLegStep) return TacticalDomain.LEGS;
        return TacticalDomain.GROUND;
    }

    /** Builds (or retrieves cached) tactical profile from a {@link UnitType} and its wrapped native controller class. */
    public static TacticalUnitProfile from(UnitType type, @Nullable Class<?> originalControllerClass){
        Class<?> keyClass = originalControllerClass != null ? originalControllerClass : NULL_CONTROLLER_KEY;
        arc.struct.ObjectMap<Class<?>, TacticalUnitProfile> byCtrl = PROFILE_CACHE.get(type);
        if(byCtrl != null){
            TacticalUnitProfile cached = byCtrl.get(keyClass);
            if(cached != null) return cached;
        }

        TacticalDomain domain = classifyDomain(type);
        boolean suicide = (originalControllerClass == SuicideAI.class);
        boolean circleBomber = type.circleTarget || type.autoDropBombs;

        boolean hasOffensiveWeapon = false;
        boolean hasHealWeapon = false;

        float dpsWeightedRangeSum = 0f;
        float dpsWeightTotal = 0f;
        float maxOffensiveRange = 0f;

        if(type.weapons != null){
            for(int i = 0; i < type.weapons.size; i++){
                Weapon w = type.weapons.get(i);
                if(w == null || w.bullet == null) continue;
                if(w.bullet.killShooter){
                    suicide = true;
                }
                if(w.bullet.healPercent > 0f || w.bullet.healAmount > 0f){
                    hasHealWeapon = true;
                }

                float bDmg = Math.max(0f, w.bullet.damage)
                    + Math.max(0f, w.bullet.splashDamage) * 0.75f
                    + Math.max(0f, w.bullet.lightningDamage) * Math.max(1, w.bullet.lightning);
                boolean dealsDamage = bDmg > 0.01f || w.bullet.fragBullet != null || w.bullet.intervalBullet != null;
                if(dealsDamage && type.canAttack){
                    hasOffensiveWeapon = true;
                    float wRange = w.bullet.range > 0f ? w.bullet.range : w.range();
                    float wDps = w.reload > 0.01f ? (bDmg * (60f / w.reload)) : Math.max(1f, bDmg);
                    if(wRange > 0f){
                        dpsWeightedRangeSum += wRange * wDps;
                        dpsWeightTotal += wDps;
                        if(wRange > maxOffensiveRange) maxOffensiveRange = wRange;
                    }
                }
            }
        }

        UnitTypeMeta meta = getOrComputeMeta(type);
        boolean hasSupportAbility = meta.hasSupportTrait;

        // Only true support escorts (DefenderAI like Oct, or units lacking offensive damage weapons)
        // are flagged as isSupportEscort. Armed green-tree units (Nova..Corvus) and Quad stay combatants!
        boolean support = (originalControllerClass == DefenderAI.class)
            || (!hasOffensiveWeapon && !circleBomber && !suicide && (type.canHeal || hasHealWeapon || hasSupportAbility));

        float fallbackRange = type.maxRange > 0f ? type.maxRange : (type.range > 0f ? type.range : 80f);
        float range;
        if(dpsWeightTotal > 0.01f){
            // Blend DPS-weighted primary range with max offensive range so mixed-weapon heavies
            // (Scepter/Eclipse/Reign) engage within their main cannon range while snipers (Corvus) stay long.
            float weighted = dpsWeightedRangeSum / dpsWeightTotal;
            range = Math.min(fallbackRange, weighted * 0.70f + maxOffensiveRange * 0.30f);
        }else{
            range = fallbackRange;
        }
        if(range <= 1f) range = 80f;

        TacticalUnitProfile profile = new TacticalUnitProfile(
            domain,
            support,
            circleBomber,
            suicide,
            type.canBoost,
            type.targetGround,
            type.targetAir,
            type.hasWeapons() && type.canAttack,
            range,
            meta.estimatedDps,
            meta.unitTier,
            type.speed,
            type.hitSize
        );

        if(byCtrl == null){
            byCtrl = new arc.struct.ObjectMap<>(4);
            PROFILE_CACHE.put(type, byCtrl);
        }
        byCtrl.put(keyClass, profile);
        return profile;
    }
}
