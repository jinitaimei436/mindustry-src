package mindustry.ai.tactical;

import arc.util.*;
import mindustry.ai.tactical.TacticalMicroPolicy.*;
import mindustry.ai.tactical.TacticalStrategyPolicy.*;
import mindustry.ai.types.*;
import mindustry.content.*;
import mindustry.entities.*;
import mindustry.entities.abilities.*;
import mindustry.game.*;
import mindustry.game.troops.*;
import mindustry.gen.*;
import mindustry.type.*;
import mindustry.world.*;
import mindustry.world.blocks.*;
import mindustry.world.blocks.campaign.*;
import mindustry.world.blocks.defense.*;
import mindustry.world.blocks.defense.turrets.*;
import mindustry.world.blocks.distribution.*;
import mindustry.world.blocks.power.*;
import mindustry.world.blocks.storage.*;
import mindustry.world.blocks.units.*;

/**
 * Squad-level shared {@link Teamc} focus-fire selector for Layer 4 micro.
 *
 * Evaluates once per squad every ~0.35s (or immediately when the locked target dies) so every
 * combat member concentrates fire on the same high-priority target without O(N*M) per-unit scans.
 *
 * Strictly compatible with Android minSdk = 21 and zero-GC on the hot path.
 */
public final class TacticalFocusFireSelector{
    /** Focus-fire re-evaluation cadence in ticks (~0.35s at 60 FPS). */
    public static final float FOCUS_REFRESH_TICKS = 21f;

    /** Reusable single-threaded scratch state to avoid lambda allocation or mutable capture. */
    private static final class ScanScratch{
        Teamc bestTarget;
        float bestScore;
        Team aiTeam;
        SquadRole role;
        float cx, cy;
        boolean canHitAir, canHitGround;
        Teamc currentTarget;
        boolean preferUnits;
        boolean breachMode;
        float wpX, wpY;

        void reset(
            Team aiTeam,
            SquadRole role,
            float cx,
            float cy,
            boolean canHitAir,
            boolean canHitGround,
            Teamc currentTarget,
            boolean preferUnits,
            boolean breachMode,
            float wpX,
            float wpY
        ){
            this.bestTarget = null;
            this.bestScore = Float.NEGATIVE_INFINITY;
            this.aiTeam = aiTeam;
            this.role = role;
            this.cx = cx;
            this.cy = cy;
            this.canHitAir = canHitAir;
            this.canHitGround = canHitGround;
            this.currentTarget = currentTarget;
            this.preferUnits = preferUnits;
            this.breachMode = breachMode;
            this.wpX = wpX;
            this.wpY = wpY;
        }
    }

    private static final ScanScratch SCRATCH = new ScanScratch();

    private TacticalFocusFireSelector(){
    }

    /**
     * Refreshes {@code squad.sharedFocusTarget} if stale or invalidated.
     *
     * @return the current valid shared {@link Teamc} focus target, or {@code null} if none in range.
     */
    public static @Nullable Teamc refreshSquadFocusIfDue(EnemySquad squad, Team aiTeam){
        if(squad == null || aiTeam == null || squad.members.size == 0) return null;

        Teamc cur = squad.sharedFocusTarget;
        boolean currentValid = isValidHostileTarget(cur, aiTeam, squad.canHitAir, squad.canHitGround);
        if(!currentValid){
            squad.sharedFocusTarget = null;
            cur = null;
        }

        float now = Time.time;
        float searchRadius = Math.max(squad.maxMemberRange + 140f, 260f);
        if(cur != null){
            float dx = cur.getX() - squad.centroidX;
            float dy = cur.getY() - squad.centroidY;
            if(dx * dx + dy * dy > (searchRadius + 80f) * (searchRadius + 80f)){
                currentValid = false;
                squad.sharedFocusTarget = null;
                cur = null;
            }
        }

        // Skip scan if lock is still fresh and valid
        if(currentValid && (now - squad.focusRefreshTime) < FOCUS_REFRESH_TICKS){
            return cur;
        }

        // Stagger slightly by squad ID so multiple squads don't all scan on the exact same tick
        squad.focusRefreshTime = now + (squad.id & 3);
        boolean preferUnits = (squad.state == SquadState.DEFEND_BASE || squad.state == SquadState.HUNT_SURVIVORS);
        boolean breachMode = squad.breachCommitmentLocked || squad.isCurrentWaypointBreach();

        SCRATCH.reset(
            aiTeam, squad.role, squad.centroidX, squad.centroidY,
            squad.canHitAir, squad.canHitGround, cur, preferUnits,
            breachMode, squad.getCurrentWaypointX(), squad.getCurrentWaypointY()
        );

        // 1. Scan hostile living combat/support units around squad centroid
        Units.nearbyEnemies(aiTeam, squad.centroidX, squad.centroidY, searchRadius, u -> {
            if(u == null || u.dead || !u.isValid() || !u.targetable(SCRATCH.aiTeam)) return;
            if(u.controller() instanceof MissileAI) return;
            boolean flying = u.isFlying();
            if(flying && !SCRATCH.canHitAir) return;
            if(!flying && !SCRATCH.canHitGround) return;

            float dist = (float)Math.hypot(u.x - SCRATCH.cx, u.y - SCRATCH.cy);
            boolean isSupport = isSupportUnit(u);
            int tier = u.type != null ? SectorTroopAirliftManager.classifyUnitTier(u.type) : 1;
            float dps = u.type != null ? Math.max(0f, u.type.estimateDps()) : 0f;

            float score = TacticalMicroPolicy.scoreUnitFocusPriority(isSupport, tier, u.healthf(), dps, dist);
            if(SCRATCH.preferUnits){
                score += 45f;
            }
            if(u == SCRATCH.currentTarget){
                score += TacticalMicroPolicy.FOCUS_STICKINESS_BONUS;
            }
            if(score > SCRATCH.bestScore){
                SCRATCH.bestScore = score;
                SCRATCH.bestTarget = u;
            }
        });

        // 2. Scan hostile buildings if squad can hit ground targets
        if(SCRATCH.canHitGround){
            Units.nearbyBuildings(squad.centroidX, squad.centroidY, searchRadius, b -> {
                if(b == null || !b.isValid() || b.team == SCRATCH.aiTeam || b.team == Team.derelict) return;
                if(!b.block.targetable) return;

                BuildingCategory cat = classifyBuildingCategory(b);
                float turretDps = estimateActiveTurretDps(b);
                float dist = (float)Math.hypot(b.x - SCRATCH.cx, b.y - SCRATCH.cy);

                float score = TacticalMicroPolicy.scoreBuildingFocusPriority(
                    SCRATCH.role, cat, b.healthf(), turretDps, dist
                );
                if(SCRATCH.breachMode && b.block instanceof Wall){
                    float wpDist = (float)Math.hypot(b.x - SCRATCH.wpX, b.y - SCRATCH.wpY);
                    if(dist <= 115f || wpDist <= 72f){
                        score += 165f;
                    }
                }
                if(b == SCRATCH.currentTarget){
                    score += TacticalMicroPolicy.FOCUS_STICKINESS_BONUS;
                }
                if(score > SCRATCH.bestScore){
                    SCRATCH.bestScore = score;
                    SCRATCH.bestTarget = b;
                }
            });
        }

        squad.sharedFocusTarget = SCRATCH.bestTarget;
        return SCRATCH.bestTarget;
    }

    /** Finds the most damaged (or highest-maxHP frontline) teammate for support/healer escorts. */
    public static @Nullable Unit findEscortAnchor(EnemySquad squad, Unit self){
        if(squad == null || self == null) return null;

        Unit mostDamaged = null;
        float lowestHpRatio = 0.96f;
        Unit bestFrontliner = null;
        float bestFrontScore = Float.NEGATIVE_INFINITY;

        for(int i = 0; i < squad.members.size; i++){
            Unit m = squad.members.get(i);
            if(m == null || m == self || m.dead || !m.isValid()) continue;

            float hpRatio = m.healthf();
            if(hpRatio < lowestHpRatio){
                lowestHpRatio = hpRatio;
                mostDamaged = m;
            }

            boolean mSupport = (m.controller() instanceof TacticalUnitAI)
                && ((TacticalUnitAI)m.controller()).profile.isSupportEscort;
            if(!mSupport){
                float score = m.maxHealth - (float)Math.hypot(m.x - self.x, m.y - self.y) * 1.5f;
                if(score > bestFrontScore){
                    bestFrontScore = score;
                    bestFrontliner = m;
                }
            }
        }
        return mostDamaged != null ? mostDamaged : bestFrontliner;
    }

    /** Validates whether a Teamc target is still alive, hostile, and attackable by air/ground rules. */
    public static boolean isValidHostileTarget(@Nullable Teamc target, Team aiTeam, boolean canHitAir, boolean canHitGround){
        if(target == null) return false;
        if(target.team() == aiTeam || target.team() == Team.derelict) return false;
        if(target instanceof Healthc && !((Healthc)target).isValid()) return false;

        if(target instanceof Unit){
            Unit u = (Unit)target;
            if(u.dead || !u.targetable(aiTeam)) return false;
            boolean flying = u.isFlying();
            return flying ? canHitAir : canHitGround;
        }
        if(target instanceof Building){
            Building b = (Building)target;
            return canHitGround && b.block != null && b.block.targetable;
        }
        return false;
    }

    /** Maps a Mindustry building into one of the M3 focus-fire strategic categories. */
    public static BuildingCategory classifyBuildingCategory(Building b){
        if(b == null || b.block == null) return BuildingCategory.OTHER_BUILDING;

        if(b instanceof ConstructBlock.ConstructBuild){
            ConstructBlock.ConstructBuild cb = (ConstructBlock.ConstructBuild)b;
            boolean coreBuild = cb.current instanceof CoreBlock
                || cb.previous instanceof CoreBlock
                || (cb.tile != null && cb.tile.floor() != null
                    && (cb.tile.floor().allowCorePlacement || cb.tile.floor() == Blocks.coreZone));
            return coreBuild ? BuildingCategory.CONSTRUCTING_CORE : BuildingCategory.OTHER_BUILDING;
        }

        Block block = b.block;
        if(block instanceof CoreBlock){
            return BuildingCategory.CORE;
        }
        if(block instanceof SurgeSectorPowerHub || block instanceof NuclearReactor
            || block instanceof ImpactReactor || block instanceof PowerGenerator){
            return BuildingCategory.POWER_HUB_OR_REACTOR;
        }
        if(block instanceof TroopLaunchPad || block instanceof LaunchPad || block instanceof SectorConveyorPort){
            return BuildingCategory.LAUNCH_PAD_OR_PORT;
        }
        if(block instanceof MendProjector || block instanceof ForceProjector
            || block instanceof OverdriveProjector || block instanceof RegenProjector
            || block instanceof RepairTurret || block instanceof RepairTower){
            return BuildingCategory.REPAIR_OR_SHIELD;
        }
        if(block instanceof BaseTurret){
            return BuildingCategory.ACTIVE_TURRET;
        }
        if(block instanceof UnitFactory || block instanceof Reconstructor){
            return BuildingCategory.PRODUCTION;
        }
        return BuildingCategory.OTHER_BUILDING;
    }

    private static float estimateActiveTurretDps(Building b){
        if(b instanceof Turret.TurretBuild){
            Turret.TurretBuild tb = (Turret.TurretBuild)b;
            if(!tb.hasAmmo() || tb.efficiency <= 0.01f) return 0f;
            return tb.estimateDps();
        }
        if(b instanceof TractorBeamTurret.TractorBeamBuild){
            TractorBeamTurret.TractorBeamBuild tbb = (TractorBeamTurret.TractorBeamBuild)b;
            if(tbb.efficiency <= 0.02f) return 0f;
            TractorBeamTurret tbt = (TractorBeamTurret)tbb.block;
            return Math.max(15f, tbt.damage * 60f * tbb.efficiency);
        }
        return 0f;
    }

    private static boolean isSupportUnit(Unit u){
        if(u == null || u.type == null) return false;
        if(u.type.canHeal) return true;
        if(u.controller() instanceof DefenderAI) return true;
        if(u.type.abilities != null){
            for(int i = 0; i < u.type.abilities.size; i++){
                Ability a = u.type.abilities.get(i);
                if(a instanceof RepairFieldAbility || a instanceof ForceFieldAbility || a instanceof StatusFieldAbility){
                    return true;
                }
            }
        }
        return false;
    }
}
