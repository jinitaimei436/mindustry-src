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
    /** Cooldown when a scan found no targets in range (~0.40s) to prevent 60Hz per-unit rescan storms. */
    public static final float EMPTY_FOCUS_REFRESH_TICKS = 24f;

    /** Reusable single-threaded scratch state to avoid lambda allocation or mutable capture. */
    private static final class ScanScratch{
        Teamc bestTarget;
        float bestScore;
        Team aiTeam;
        SquadRole role;
        TacticalArchetype archetype;
        TacticalDoctrinePolicy.TheaterDoctrine doctrine;
        float cx, cy;
        boolean canHitAir, canHitGround;
        Teamc currentTarget;
        boolean preferUnits;
        boolean interceptMode;
        boolean nearOpenBreach;
        boolean breachMode;
        float wpX, wpY;

        void reset(
            Team aiTeam,
            SquadRole role,
            TacticalArchetype archetype,
            TacticalDoctrinePolicy.TheaterDoctrine doctrine,
            float cx,
            float cy,
            boolean canHitAir,
            boolean canHitGround,
            Teamc currentTarget,
            boolean preferUnits,
            boolean interceptMode,
            boolean nearOpenBreach,
            boolean breachMode,
            float wpX,
            float wpY
        ){
            this.bestTarget = null;
            this.bestScore = Float.NEGATIVE_INFINITY;
            this.aiTeam = aiTeam;
            this.role = role;
            this.archetype = archetype;
            this.doctrine = doctrine;
            this.cx = cx;
            this.cy = cy;
            this.canHitAir = canHitAir;
            this.canHitGround = canHitGround;
            this.currentTarget = currentTarget;
            this.preferUnits = preferUnits;
            this.interceptMode = interceptMode;
            this.nearOpenBreach = nearOpenBreach;
            this.breachMode = breachMode;
            this.wpX = wpX;
            this.wpY = wpY;
        }
    }

    private static final class OwnRepairScratch{
        Building bestBuild;
        float bestScore;
        Team team;
        float sx, sy;

        void reset(Team team, float sx, float sy){
            this.bestBuild = null;
            this.bestScore = Float.NEGATIVE_INFINITY;
            this.team = team;
            this.sx = sx;
            this.sy = sy;
        }
    }

    private static final ScanScratch SCRATCH = new ScanScratch();
    private static final OwnRepairScratch OWN_REPAIR_SCRATCH = new OwnRepairScratch();

    private TacticalFocusFireSelector(){
    }

    /**
     * Refreshes {@code squad.sharedFocusTarget} if stale or invalidated.
     *
     * @return the current valid shared {@link Teamc} focus target, or {@code null} if none in range.
     */
    public static @Nullable Teamc refreshSquadFocusIfDue(EnemySquad squad, Team aiTeam){
        if(squad == null || aiTeam == null || squad.members.size == 0) return null;

        Teamc prev = squad.sharedFocusTarget;
        Teamc cur = prev;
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
            float maxDist = searchRadius + 80f;
            if(dx * dx + dy * dy > maxDist * maxDist){
                currentValid = false;
                squad.sharedFocusTarget = null;
                cur = null;
            }
        }

        // Handle Time.time wrap/reset across save loads safely
        float elapsed = now - squad.focusRefreshTime;
        if(elapsed < -60f){
            elapsed = FOCUS_REFRESH_TICKS + 1f;
        }

        // Immediate re-acquire ONLY when a previously valid target just died/left range;
        // otherwise strictly enforce squad-level cooldown even when cur == null (fixes 60Hz rescan storm).
        boolean targetJustLost = (prev != null && !currentValid);
        float cooldown = currentValid
            ? FOCUS_REFRESH_TICKS
            : (squad.state == SquadState.RALLY && squad.secondsSinceLastDamage > 4f ? 45f : EMPTY_FOCUS_REFRESH_TICKS);
        if(!targetJustLost && elapsed < cooldown){
            return cur;
        }

        // Stagger slightly by squad ID so multiple squads don't all scan on the exact same tick
        squad.focusRefreshTime = now + (squad.id & 3);
        boolean interceptMode = (squad.state == SquadState.INTERCEPT);
        boolean preferUnits = interceptMode
            || squad.state == SquadState.DEFEND_BASE
            || squad.state == SquadState.HUNT_SURVIVORS;
        boolean breachMode = squad.breachCommitmentLocked || squad.isCurrentWaypointBreach();

        SCRATCH.reset(
            aiTeam, squad.role, squad.archetype, squad.activeDoctrine,
            squad.centroidX, squad.centroidY,
            squad.canHitAir, squad.canHitGround, cur, preferUnits, interceptMode,
            squad.committingCoreRush, breachMode,
            squad.getCurrentWaypointX(), squad.getCurrentWaypointY()
        );

        // 1. Scan hostile living combat/support units around squad centroid
        Units.nearbyEnemies(aiTeam, squad.centroidX, squad.centroidY, searchRadius, u -> {
            if(u == null || u.dead || !u.isValid() || !u.targetable(SCRATCH.aiTeam)) return;
            if(u.controller() instanceof MissileAI) return;
            boolean flying = u.isFlying();
            if(flying && !SCRATCH.canHitAir) return;
            if(!flying && !SCRATCH.canHitGround) return;

            float dx = u.x - SCRATCH.cx;
            float dy = u.y - SCRATCH.cy;
            float dist = (float)Math.sqrt(dx * dx + dy * dy);
            boolean isSupport = isSupportUnit(u);
            int tier = u.type != null ? TacticalUnitProfile.getCachedUnitTier(u.type) : 1;
            float dps = TacticalUnitProfile.getCachedEstimatedDps(u.type);

            float score = TacticalMicroPolicy.scoreUnitFocusPriority(isSupport, tier, u.healthf(), dps, dist);
            if(SCRATCH.preferUnits){
                score += SCRATCH.interceptMode ? 85f : 45f;
            }
            if(u == SCRATCH.currentTarget){
                score += TacticalMicroPolicy.FOCUS_STICKINESS_BONUS;
            }
            if(score > SCRATCH.bestScore){
                SCRATCH.bestScore = score;
                SCRATCH.bestTarget = u;
            }
        });

        // 2. Scan hostile buildings if squad can hit ground targets (cap radius to avoid mega-base quadtree storms)
        if(SCRATCH.canHitGround){
            float buildingSearchRadius = Math.min(Math.max(squad.maxMemberRange + 96f, 240f), 440f);
            Units.nearbyBuildings(squad.centroidX, squad.centroidY, buildingSearchRadius, b -> {
                if(b == null || !b.isValid() || b.team == SCRATCH.aiTeam || b.team == Team.derelict) return;
                if(!b.block.targetable) return;

                BuildingCategory cat = classifyBuildingCategory(b);
                boolean isBreachWall = SCRATCH.breachMode && b.block instanceof Wall;
                // Fast-skip filler conveyors/pipes/routers before Math.sqrt once any higher-value target exists
                if(cat == BuildingCategory.OTHER_BUILDING && SCRATCH.bestTarget != null
                    && !isBreachWall && b != SCRATCH.currentTarget){
                    return;
                }

                float turretDps = estimateActiveTurretDps(b);
                float dx = b.x - SCRATCH.cx;
                float dy = b.y - SCRATCH.cy;
                float distSq = dx * dx + dy * dy;
                float dist = (float)Math.sqrt(distSq);

                float score = TacticalMicroPolicy.scoreBuildingFocusPriorityV2(
                    SCRATCH.role, SCRATCH.archetype, SCRATCH.doctrine,
                    cat, b.healthf(), turretDps, dist, SCRATCH.nearOpenBreach
                );
                if(isBreachWall){
                    float wdx = b.x - SCRATCH.wpX;
                    float wdy = b.y - SCRATCH.wpY;
                    if(distSq <= 115f * 115f || (wdx * wdx + wdy * wdy) <= 72f * 72f){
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

    /**
     * Finds the highest-priority teammate for support/healer/shield escorts:
     * weights damaged T3-T5 frontliners and actively rotating wounded allies highest so
     * high-value units are saved before low-tier chaff.
     */
    public static @Nullable Unit findEscortAnchor(EnemySquad squad, Unit self){
        if(squad == null || self == null) return null;

        Unit bestDamaged = null;
        float bestDamagedUrgency = 0f;
        Unit bestFrontliner = null;
        float bestFrontScore = Float.NEGATIVE_INFINITY;

        for(int i = 0; i < squad.members.size; i++){
            Unit m = squad.members.get(i);
            if(m == null || m == self || m.dead || !m.isValid()) continue;

            TacticalUnitAI mAi = (m.controller() instanceof TacticalUnitAI) ? (TacticalUnitAI)m.controller() : null;
            boolean mSupport = mAi != null && mAi.profile.isSupportEscort;
            int mTier = mAi != null ? Math.max(1, mAi.profile.unitTier) : 1;
            boolean mRotating = mAi != null && mAi.isWoundedRotating();

            float dx = m.x - self.x;
            float dy = m.y - self.y;
            float dist = (float)Math.sqrt(dx * dx + dy * dy);

            float hpRatio = m.healthf();
            if(hpRatio < 0.96f){
                float urgency = (1f - hpRatio) * (1f + mTier * 0.45f)
                    + (mRotating ? 0.65f : 0f)
                    - dist * 0.0012f;
                if(urgency > bestDamagedUrgency){
                    bestDamagedUrgency = urgency;
                    bestDamaged = m;
                }
            }

            if(!mSupport){
                float score = m.maxHealth * (1f + mTier * 0.15f) - dist * 1.4f;
                if(score > bestFrontScore){
                    bestFrontScore = score;
                    bestFrontliner = m;
                }
            }
        }
        return bestDamaged != null ? bestDamaged : bestFrontliner;
    }

    /**
     * v2 archetype-aware repair/shield anchor lookup:
     * - For FIELD_REPAIR triage stations, scans nearby frontline & retreating squads to catch
     *   rotating or damaged T3-T5 allies across squads.
     * - For embedded squad escorts, protects the highest-priority teammate in their own squad.
     */
    public static @Nullable Unit findSmartRepairTarget(
        EnemySquad squad, Unit self, @Nullable EnemyTheaterCommander commander
    ){
        if(squad == null || self == null) return null;
        if(squad.archetype != TacticalArchetype.FIELD_REPAIR || commander == null){
            return findEscortAnchor(squad, self);
        }

        Unit bestDamaged = null;
        float bestUrgency = 0f;
        Unit bestAnchor = null;
        float bestAnchorScore = Float.NEGATIVE_INFINITY;
        float maxRangeSq = 360f * 360f;

        arc.struct.Seq<EnemySquad> allSquads = commander.getSquads();
        for(int s = 0; s < allSquads.size; s++){
            EnemySquad other = allSquads.get(s);
            if(other == null || other.members.size == 0) continue;
            boolean isShadowed = (other.id == squad.assignedRepairSquadId);
            if(other != squad && !isShadowed){
                float sdx = other.centroidX - self.x;
                float sdy = other.centroidY - self.y;
                if(sdx * sdx + sdy * sdy > 460f * 460f) continue;
            }

            for(int i = 0; i < other.members.size; i++){
                Unit m = other.members.get(i);
                if(m == null || m == self || m.dead || !m.isValid()) continue;
                float dx = m.x - self.x;
                float dy = m.y - self.y;
                float dSq = dx * dx + dy * dy;
                if(dSq > maxRangeSq && !isShadowed) continue;

                TacticalUnitAI mAi = (m.controller() instanceof TacticalUnitAI) ? (TacticalUnitAI)m.controller() : null;
                int mTier = mAi != null ? Math.max(1, mAi.profile.unitTier) : 1;
                boolean mRotating = mAi != null && mAi.isWoundedRotating();
                float dist = (float)Math.sqrt(dSq);

                float hpRatio = m.healthf();
                if(hpRatio < 0.96f){
                    float urgency = (1f - hpRatio) * (1f + mTier * 0.55f)
                        + (mRotating ? 0.85f : 0f)
                        + (other.state == SquadState.RETREAT ? 0.40f : 0f)
                        - dist * 0.0014f;
                    if(urgency > bestUrgency){
                        bestUrgency = urgency;
                        bestDamaged = m;
                    }
                }
                if(isShadowed && (mAi == null || !mAi.profile.isSupportEscort)){
                    float aScore = m.maxHealth - dist * 1.2f;
                    if(aScore > bestAnchorScore){
                        bestAnchorScore = aScore;
                        bestAnchor = m;
                    }
                }
            }
        }
        return bestDamaged != null ? bestDamaged : (bestAnchor != null ? bestAnchor : findEscortAnchor(squad, self));
    }

    /**
     * Finds the highest-priority damaged friendly core/turret/shield/power building within {@code searchRadius}
     * so idle or base-defending heal units also patch critical friendly structures.
     */
    public static @Nullable Building findDamagedOwnBuildingForSupport(Unit self, float searchRadius){
        if(self == null || self.team == null || searchRadius <= 1f) return null;
        OWN_REPAIR_SCRATCH.reset(self.team, self.x, self.y);
        Units.nearbyBuildings(self.x, self.y, searchRadius, b -> {
            if(b == null || !b.isValid() || b.team != OWN_REPAIR_SCRATCH.team) return;
            float hp = b.healthf();
            if(hp >= 0.96f) return;

            Block blk = b.block;
            float base;
            if(blk instanceof CoreBlock){
                base = 240f;
            }else if(blk instanceof BaseTurret){
                base = 175f;
            }else if(blk instanceof ForceProjector || blk instanceof MendProjector || blk instanceof RegenProjector){
                base = 155f;
            }else if(blk instanceof PowerGenerator || blk instanceof SurgeSectorPowerHub){
                base = 135f;
            }else{
                return;
            }
            float dx = b.x - OWN_REPAIR_SCRATCH.sx;
            float dy = b.y - OWN_REPAIR_SCRATCH.sy;
            float dist = (float)Math.sqrt(dx * dx + dy * dy);
            float score = base + (1f - hp) * 90f - dist * 0.25f;
            if(score > OWN_REPAIR_SCRATCH.bestScore){
                OWN_REPAIR_SCRATCH.bestScore = score;
                OWN_REPAIR_SCRATCH.bestBuild = b;
            }
        });
        return OWN_REPAIR_SCRATCH.bestBuild;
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

    /** Maps a Mindustry building into one of the M3/v2 focus-fire strategic categories. */
    public static BuildingCategory classifyBuildingCategory(Building b){
        if(b == null || b.block == null) return BuildingCategory.OTHER_BUILDING;

        if(b instanceof ConstructBlock.ConstructBuild){
            ConstructBlock.ConstructBuild cb = (ConstructBlock.ConstructBuild)b;
            boolean coreBuild = cb.current instanceof CoreBlock
                || cb.previous instanceof CoreBlock
                || (cb.tile != null && cb.tile.floor() != null
                    && (cb.tile.floor().allowCorePlacement || cb.tile.floor() == Blocks.coreZone));
            if(coreBuild){
                return BuildingCategory.CONSTRUCTING_CORE;
            }
            Block targetBlk = cb.current != null ? cb.current : cb.previous;
            if(targetBlk instanceof BaseTurret || targetBlk instanceof Wall
                || targetBlk instanceof ForceProjector || targetBlk instanceof MendProjector
                || targetBlk instanceof RegenProjector || targetBlk instanceof OverdriveProjector
                || targetBlk instanceof RepairTurret || targetBlk instanceof RepairTower){
                return BuildingCategory.CONSTRUCTING_DEFENSE;
            }
            return BuildingCategory.OTHER_BUILDING;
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
        if(TacticalUnitProfile.hasCachedSupportTrait(u.type)) return true;
        return u.controller() instanceof DefenderAI;
    }
}
