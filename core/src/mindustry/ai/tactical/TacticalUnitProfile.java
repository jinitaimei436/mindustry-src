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

    /** Classifies a Mindustry {@link UnitType} into one of the 5 coarse-grid traversal domains. */
    public static TacticalDomain classifyDomain(@Nullable UnitType type){
        if(type == null) return TacticalDomain.GROUND;
        if(type.flying) return TacticalDomain.AIR;
        if(type.naval) return TacticalDomain.NAVAL;
        if(type.hovering) return TacticalDomain.HOVER;
        if(type.allowLegStep) return TacticalDomain.LEGS;
        return TacticalDomain.GROUND;
    }

    /** Builds a tactical profile from a live {@link UnitType} and its wrapped native controller class. */
    public static TacticalUnitProfile from(UnitType type, @Nullable Class<?> originalControllerClass){
        TacticalDomain domain = classifyDomain(type);
        boolean support = (originalControllerClass == DefenderAI.class) || type.canHeal;
        boolean suicide = (originalControllerClass == SuicideAI.class);
        boolean circleBomber = type.circleTarget || type.autoDropBombs;

        if(type.weapons != null){
            for(int i = 0; i < type.weapons.size; i++){
                Weapon w = type.weapons.get(i);
                if(w == null || w.bullet == null) continue;
                if(w.bullet.killShooter){
                    suicide = true;
                }
                if(w.bullet.healPercent > 0f || w.bullet.healAmount > 0f){
                    support = true;
                }
            }
        }

        if(!support && type.abilities != null){
            for(int i = 0; i < type.abilities.size; i++){
                Ability a = type.abilities.get(i);
                if(a instanceof RepairFieldAbility || a instanceof ForceFieldAbility || a instanceof StatusFieldAbility){
                    support = true;
                    break;
                }
            }
        }

        float range = type.maxRange > 0f ? type.maxRange : (type.range > 0f ? type.range : 80f);
        float dps = Math.max(0f, type.estimateDps());
        int tier = SectorTroopAirliftManager.classifyUnitTier(type);

        return new TacticalUnitProfile(
            domain,
            support,
            circleBomber,
            suicide,
            type.canBoost,
            type.targetGround,
            type.targetAir,
            type.hasWeapons() && type.canAttack,
            range,
            dps,
            tier,
            type.speed,
            type.hitSize
        );
    }
}
