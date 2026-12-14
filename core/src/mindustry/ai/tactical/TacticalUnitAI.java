package mindustry.ai.tactical;

import arc.math.*;
import arc.math.geom.*;
import arc.util.*;
import mindustry.ai.*;
import mindustry.ai.tactical.TacticalMicroPolicy.*;
import mindustry.ai.tactical.TacticalStrategyPolicy.*;
import mindustry.ai.types.*;
import mindustry.core.*;
import mindustry.entities.*;
import mindustry.entities.units.*;
import mindustry.game.*;
import mindustry.gen.*;
import mindustry.world.*;
import mindustry.world.blocks.defense.turrets.*;

import static mindustry.Vars.*;

/**
 * Layer 4 single-unit tactical micro controller (M3).
 *
 * Activates automatically whenever the unit is bound to a live M2 {@link EnemySquad} and
 * falls back seamlessly to its wrapped native {@link AIController} when temporarily unassigned.
 *
 * Implements:
 * - Shared {@link Teamc} squad focus fire (role-differentiated building & unit priorities).
 * - Balanced 88% effective-range kiting & 65% back-off for ranged units (holding ground in DEFEND_BASE).
 * - O(1) AOE anti-splash spreading (expands peer spacing to 2.5x radius inside active AOE turret zones).
 * - Elastic synchronized march speed via {@link #prefSpeed()} and hybrid {@link mindustry.ai.ControlPathfinder}
 *   local obstacle navigation for non-flying domains.
 * - Preserved special unit archetypes: circle bombers, suicide chargers, and trailing support escorts.
 *
 * Strictly preserves save compatibility ({@link #keepState()} = false) and Android minSdk = 21.
 */
public class TacticalUnitAI extends AIController{
    private static final int MAX_PEER_SAMPLES = 6;
    private static final float[] FEELER_OFFSETS = {28f, 55f, 85f, 115f, 145f, 175f};

    /** Original whitelisted vanilla controller (used as safe fallback when unassigned). */
    public final @Nullable AIController delegate;
    /** Immutable unit capability profile parsed at attachment time. */
    public final TacticalUnitProfile profile;

    /** Assigned squad ID managed by M2 EnemyTheaterCommander (-1 = unassigned). */
    public int squadId = -1;
    /** Live reference to the assigned M2 squad (null when unassigned). */
    public @Nullable EnemySquad squad = null;
    /** Active flag toggled automatically when bound to a living squad. */
    protected boolean tacticalControlActive = false;

    /** Shared squad focus target hint (may be slightly outside own weapon range during approach). */
    private @Nullable Teamc squadFocusHint = null;
    /** Cached escort anchor refreshed at throttled cadence so targeting & movement don't scan twice/frame. */
    private @Nullable Unit cachedEscortAnchor = null;
    private float escortRefreshTime = -100f;
    private @Nullable Building cachedFriendlyRepairBuild = null;
    private float friendlyBuildRefreshTime = -100f;

    // v2 T3-T5 wounded-rotation hysteresis flag (read by EnemySquad & Dev debug micro indicator)
    private boolean woundedRotating = false;

    // Lightweight stuck detection & on-demand ControlPathfinder corner-escape state
    private float stuckTimer = 0f;
    private float stuckAnchorX = -999f;
    private float stuckAnchorY = -999f;
    private float escapeTimer = 0f;
    private float escapeRefreshTimer = 0f;
    private float escapeStepX = 0f;
    private float escapeStepY = 0f;
    private boolean hasEscapeStep = false;
    private int sidestepSign = 1;
    private float sidestepLockTimer = 0f;

    // Reusable zero-GC scratch vectors for per-frame micro steering
    private final Vec2 tmpMove = new Vec2();
    private final Vec2 tmpSep = new Vec2();
    private final Vec2 tmpDestVec = new Vec2();
    private final Vec2 tmpMainDestVec = new Vec2();
    private final float[] sepBuf = new float[2];
    private final float[] supportPosBuf = new float[2];
    private final float[] snappedGoalBuf = new float[2];

    public TacticalUnitAI(@Nullable AIController delegate, TacticalUnitProfile profile){
        this.delegate = delegate;
        this.profile = profile;
    }

    /** Returns true while this T3-T5 unit is executing wounded rotation behind the frontline. */
    public boolean isWoundedRotating(){
        return woundedRotating;
    }

    @Override
    public void unit(Unit unit){
        super.unit(unit);
        if(delegate != null){
            delegate.unit(unit);
        }
    }

    @Override
    public boolean keepState(){
        return false;
    }

    @Override
    public boolean isLogicControllable(){
        return true;
    }

    @Override
    public void hit(Bullet bullet){
        if(delegate != null && !tacticalControlActive){
            delegate.hit(bullet);
        }
    }

    @Override
    public void removed(Unit unit){
        setWoundedRotating(false);
        if(delegate != null){
            delegate.removed(unit);
        }
        TacticalAIControllerHub.get().onUnitRemoved(this, unit);
    }

    @Override
    public void afterRead(Unit unit){
        if(delegate != null){
            delegate.afterRead(unit);
        }
    }

    @Override
    public float prefSpeed(){
        if(!tacticalControlActive || squad == null || unit == null){
            return super.prefSpeed();
        }
        if(profile.isSuicide || woundedRotating){
            return unit.speed();
        }

        float wpX = squad.getCurrentWaypointX();
        float wpY = squad.getCurrentWaypointY();
        float dirX = wpX - squad.centroidX;
        float dirY = wpY - squad.centroidY;
        float dirLen = (float)Math.sqrt(dirX * dirX + dirY * dirY);

        float aheadProjection = 0f;
        if(dirLen > 4f){
            float ux = unit.x - squad.centroidX;
            float uy = unit.y - squad.centroidY;
            aheadProjection = (ux * dirX + uy * dirY) / dirLen;
        }

        float cohesionRadius = Math.max(48f, Math.min(140f, 36f + squad.members.size * 4f));
        return TacticalMicroPolicy.computeSynchronizedMoveSpeed(
            unit.speed(), squad.synchronizedSpeed, aheadProjection, cohesionRadius, squad.state
        );
    }

    @Override
    public void updateUnit(){
        if(unit == null || unit.dead) return;

        tacticalControlActive = (squad != null && squad.id == squadId && squad.members.size > 0);
        if(!tacticalControlActive){
            woundedRotating = false;
            squadFocusHint = null;
            if(delegate != null){
                if(delegate.unit() != unit){
                    delegate.unit(unit);
                }
                delegate.updateUnit();
            }
            return;
        }

        updateVisuals();
        updateTargeting();
        updateMovement();
    }

    @Override
    public void updateTargeting(){
        if(!tacticalControlActive || squad == null){
            super.updateTargeting();
            return;
        }

        // Pure support escorts track damaged/frontline teammates (and patch own structures when idle/defending)
        if(isPureSupportEscort()){
            squadFocusHint = null;
            Unit anchor = refreshEscortAnchorIfDue();
            target = anchor;
            if(unit.type.canHeal){
                if(anchor != null && anchor.damaged()){
                    updateSupportHealTarget(anchor.x, anchor.y, true);
                }else if(squad.state == SquadState.DEFEND_BASE
                    || squad.state == SquadState.RALLY
                    || squad.archetype == TacticalArchetype.FIELD_REPAIR){
                    Building friendlyBuild = refreshFriendlyRepairBuildIfDue();
                    if(friendlyBuild != null){
                        updateSupportHealTarget(friendlyBuild.x, friendlyBuild.y, true);
                    }else{
                        stopShooting();
                    }
                }else{
                    stopShooting();
                }
            }else if(unit.hasWeapons()){
                updateWeapons();
            }
            return;
        }

        // Refresh shared squad Teamc focus target at ~3 Hz (zero redundant per-unit scans)
        squadFocusHint = TacticalFocusFireSelector.refreshSquadFocusIfDue(squad, unit.team);
        if(unit.hasWeapons()){
            updateWeapons();
        }
    }

    @Override
    public Teamc findMainTarget(float x, float y, float range, boolean air, boolean ground){
        if(tacticalControlActive && squad != null){
            Teamc shared = squad.sharedFocusTarget;
            if(isReachableSharedTarget(shared, x, y, range + 24f, air, ground)){
                return shared;
            }
        }
        return super.findMainTarget(x, y, range, air, ground);
    }

    @Override
    public Teamc findTarget(float x, float y, float range, boolean air, boolean ground){
        if(tacticalControlActive && squad != null){
            Teamc shared = squad.sharedFocusTarget;
            if(isReachableSharedTarget(shared, x, y, range, air, ground)){
                return shared;
            }
        }
        return super.findTarget(x, y, range, air, ground);
    }

    @Override
    public void updateMovement(){
        if(!tacticalControlActive || squad == null) return;

        // O(1) AOE splash hazard lookup from M1 perception grid
        TacticalFieldGrid grid = TacticalAIControllerHub.get().getFieldGrid(unit.team);
        boolean inAoe = grid != null && grid.isAoeHazardAtWorld(unit.x, unit.y, unit.isFlying());

        // Bounded O(1) peer separation against up to 6 squadmates (2.5x in AOE, 1.15x normal)
        computePeerSeparation(inAoe);

        // 1. Tactical retreat: disengage swiftly along safe macro waypoints without stopping to kite
        if(squad.state == SquadState.RETREAT){
            setWoundedRotating(false);
            moveAlongHybridWaypoint(squad.getCurrentWaypointX(), squad.getCurrentWaypointY(), inAoe);
            faceMovement();
            updateBoostIfCapable(true);
            return;
        }

        // 2. Preserved special archetype: support / healer / shield escort
        if(isPureSupportEscort()){
            setWoundedRotating(false);
            updateSupportEscortMovement(inAoe);
            return;
        }

        // 3. Preserved special archetype: suicide charger (e.g., Crawler)
        if(profile.isSuicide){
            setWoundedRotating(false);
            updateSuicideMovement(inAoe);
            return;
        }

        // 4. Preserved special archetype: circle / carpet bomber (e.g., Horizon, Quad)
        if(profile.isCircleBomber){
            setWoundedRotating(false);
            updateBomberMovement(inAoe);
            return;
        }

        // 5. Standard combat micro (wounded rotation, turret outrange poking, layering, anti-kite wing flank)
        updateCombatUnitMovement(inAoe);
    }

    private void setWoundedRotating(boolean next){
        if(woundedRotating == next) return;
        woundedRotating = next;
        if(squad != null){
            if(next){
                squad.woundedRotatingCount++;
            }else if(squad.woundedRotatingCount > 0){
                squad.woundedRotatingCount--;
            }
        }
    }

    private @Nullable Unit refreshEscortAnchorIfDue(){
        float now = Time.time;
        boolean valid = cachedEscortAnchor != null && !cachedEscortAnchor.dead && cachedEscortAnchor.isValid();
        float elapsed = now - escortRefreshTime;
        if(!valid || elapsed >= 12f || elapsed < -60f){
            EnemyTheaterCommander cmd = TacticalAIControllerHub.get().getCommanderIfCreated(unit.team);
            cachedEscortAnchor = TacticalFocusFireSelector.findSmartRepairTarget(squad, unit, cmd);
            escortRefreshTime = now + (unit.id & 3);
        }
        return cachedEscortAnchor;
    }

    private @Nullable Building refreshFriendlyRepairBuildIfDue(){
        float now = Time.time;
        boolean valid = cachedFriendlyRepairBuild != null && cachedFriendlyRepairBuild.isValid()
            && cachedFriendlyRepairBuild.team == unit.team && cachedFriendlyRepairBuild.healthf() < 0.96f;
        float elapsed = now - friendlyBuildRefreshTime;
        if(!valid || elapsed >= 28f || elapsed < -60f){
            float searchRange = Math.max(unit.range() + 120f, 220f);
            cachedFriendlyRepairBuild = TacticalFocusFireSelector.findDamagedOwnBuildingForSupport(unit, searchRange);
            friendlyBuildRefreshTime = now + (unit.id & 7);
        }
        return cachedFriendlyRepairBuild;
    }

    private void updateSupportEscortMovement(boolean inAoe){
        Unit anchor = cachedEscortAnchor;
        if(anchor != null && (anchor.dead || !anchor.isValid())){
            anchor = refreshEscortAnchorIfDue();
        }
        boolean healOwnBuildNow = unit.type.canHeal
            && (anchor == null || !anchor.damaged())
            && cachedFriendlyRepairBuild != null && cachedFriendlyRepairBuild.isValid()
            && cachedFriendlyRepairBuild.healthf() < 0.96f
            && (squad.state == SquadState.DEFEND_BASE
                || squad.state == SquadState.RALLY
                || squad.archetype == TacticalArchetype.FIELD_REPAIR);

        if(healOwnBuildNow){
            float standoff = Math.max(32f, unit.range() * 0.75f);
            float distToBuild = unit.dst(cachedFriendlyRepairBuild);
            if(!unit.isFlying() && distToBuild > standoff + tilesize * 1.5f
                && !isDirectPathLocallyClear(cachedFriendlyRepairBuild.x, cachedFriendlyRepairBuild.y, distToBuild)){
                moveAlongHybridWaypoint(cachedFriendlyRepairBuild.x, cachedFriendlyRepairBuild.y, inAoe);
            }else{
                tmpSep.set(sepBuf[0], sepBuf[1]).scl(prefSpeed() * (inAoe ? 0.80f : 0.35f));
                moveTo(cachedFriendlyRepairBuild, standoff, 40f, false, tmpSep);
            }
            unit.lookAt(cachedFriendlyRepairBuild);
            updateBoostIfCapable(distToBuild > 140f);
            return;
        }

        if(anchor != null){
            float desiredGap = anchor.hitSize * 0.55f + unit.hitSize * 0.55f + 26f;
            float threatX = squad.targetX;
            float threatY = squad.targetY;
            if(squad.sharedFocusTarget != null){
                threatX = squad.sharedFocusTarget.getX();
                threatY = squad.sharedFocusTarget.getY();
            }else if(anchor.controller() instanceof TacticalUnitAI){
                TacticalUnitAI aAi = (TacticalUnitAI)anchor.controller();
                if(aAi.squad != null){
                    if(aAi.squad.sharedFocusTarget != null){
                        threatX = aAi.squad.sharedFocusTarget.getX();
                        threatY = aAi.squad.sharedFocusTarget.getY();
                    }else{
                        threatX = aAi.squad.targetX;
                        threatY = aAi.squad.targetY;
                    }
                }
            }

            // Tuck safely on the back-fire side of the protected ally instead of floating into enemy turrets
            TacticalMicroPolicy.computeSupportSafePosition(
                anchor.x, anchor.y, threatX, threatY, desiredGap, supportPosBuf
            );
            float safeX = clampWorldX(supportPosBuf[0]);
            float safeY = clampWorldY(supportPosBuf[1]);
            float distToSafe = unit.dst(safeX, safeY);
            if(distToSafe <= 18f){
                float sepLenSq = sepBuf[0] * sepBuf[0] + sepBuf[1] * sepBuf[1];
                if(sepLenSq > 0.005f){
                    tmpMove.set(sepBuf[0], sepBuf[1]).nor().scl(prefSpeed() * (inAoe ? 0.78f : 0.35f));
                    unit.movePref(tmpMove);
                }
            }else{
                moveAlongHybridWaypoint(safeX, safeY, inAoe);
            }
            unit.lookAt(anchor);
            updateBoostIfCapable(unit.dst(anchor) > 140f);
        }else{
            moveAlongHybridWaypoint(squad.getCurrentWaypointX(), squad.getCurrentWaypointY(), inAoe);
            faceMovement();
            updateBoostIfCapable(false);
        }
    }

    private void updateSuicideMovement(boolean inAoe){
        if(squad.isHoldingForCoordination()){
            holdAtStagingLine(inAoe);
            return;
        }
        Teamc strike = (target != null && !invalid(target)) ? target : squadFocusHint;
        float chargeRange = Math.max(200f, profile.effectiveRange * 2.5f);
        if(!squad.isStagingOrHolding() && strike != null && unit.within(strike, chargeRange)){
            // Full-speed direct charge into target without kiting (detour around impassable cliffs/water)
            float strikeDist = unit.dst(strike);
            if(!unit.isFlying() && strikeDist > tilesize * 2f
                && !isDirectPathLocallyClear(strike.getX(), strike.getY(), strikeDist)){
                moveAlongHybridWaypoint(strike.getX(), strike.getY(), inAoe);
            }else{
                tmpSep.set(sepBuf[0], sepBuf[1]).scl(unit.speed() * (inAoe ? 0.55f : 0.2f));
                moveTo(strike, 0f, 12f, false, tmpSep);
            }
            faceTarget();
            updateBoostIfCapable(false);
            return;
        }
        moveAlongHybridWaypoint(squad.getCurrentWaypointX(), squad.getCurrentWaypointY(), inAoe);
        faceMovement();
        updateBoostIfCapable(false);
    }

    private void updateBomberMovement(boolean inAoe){
        Teamc bombTarget = (target != null && !invalid(target)) ? target : squadFocusHint;
        float circleRadius = Math.max(48f, unit.type.circleTargetRadius);
        float engageDist = Math.max(220f, circleRadius * 2.4f);

        if(bombTarget != null && unit.within(bombTarget, engageDist)){
            Teamc prev = target;
            target = bombTarget;
            circleAttack(circleRadius);
            if(prev != null && !invalid(prev)){
                target = prev;
            }
            return;
        }
        moveAlongHybridWaypoint(squad.getCurrentWaypointX(), squad.getCurrentWaypointY(), inAoe);
        faceMovement();
    }

    private void holdAtStagingLine(boolean inAoe){
        float stageDist = unit.dst(squad.stagingX, squad.stagingY);
        if(stageDist <= 78f){
            float sepLenSq = sepBuf[0] * sepBuf[0] + sepBuf[1] * sepBuf[1];
            if(sepLenSq > 0.005f){
                tmpMove.set(sepBuf[0], sepBuf[1]).nor().scl(prefSpeed() * (inAoe ? 0.75f : 0.40f));
                unit.movePref(tmpMove);
            }
            unit.lookAt(squad.targetX, squad.targetY);
            updateBoostIfCapable(false);
            return;
        }
        moveAlongHybridWaypoint(squad.stagingX, squad.stagingY, inAoe);
        faceMovement();
        updateBoostIfCapable(unit.dst(squad.stagingX, squad.stagingY) > 220f);
    }

    private void updateCombatUnitMovement(boolean inAoe){
        // M4 staging-line sync / feint stagger hold takes precedence over premature combat chasing
        // (weapons in updateTargeting still defend automatically; >5% loss releases the hold via commander)
        if(squad.isHoldingForCoordination()){
            setWoundedRotating(false);
            holdAtStagingLine(inAoe);
            return;
        }

        if(squad.state == SquadState.RALLY){
            setWoundedRotating(false);
        }

        Teamc engage = squad.isStagingOrHolding() ? null : ((target != null && !invalid(target)) ? target : squadFocusHint);

        // v2 T3-T5 single-unit wounded rotation (strict 32%->62% hysteresis & <= 40% squad quota)
        if(squad.state != SquadState.RALLY){
            int healthyPeers = Math.max(0, squad.combatMemberCount - squad.woundedRotatingCount - (woundedRotating ? 0 : 1));
            boolean shouldRotate = TacticalMicroPolicy.evaluateWoundedRotation(
                woundedRotating,
                profile.unitTier,
                profile.isSuicide,
                profile.isSupportEscort,
                squad.committingCoreRush || squad.state == SquadState.RETREAT,
                unit.healthf(),
                squad.activeDoctrine != null ? squad.activeDoctrine.woundedRotationHpRatio : 0.32f,
                healthyPeers,
                squad.getWoundedRotatingRatio()
            );
            setWoundedRotating(shouldRotate);
            if(woundedRotating){
                executeWoundedRotationMovement(engage, inAoe);
                return;
            }
        }

        // Defense discipline: hold the fortified turret line while still sorting out to intercept long-range siegers
        if(squad.state == SquadState.DEFEND_BASE && engage != null){
            float leash = Math.max(profile.effectiveRange * 1.25f, 340f);
            float dx = engage.getX() - squad.targetX;
            float dy = engage.getY() - squad.targetY;
            float cdx = engage.getX() - squad.stagingCoreX;
            float cdy = engage.getY() - squad.stagingCoreY;
            float coreLeash = Math.max(leash, 380f);
            if(dx * dx + dy * dy > leash * leash && cdx * cdx + cdy * cdy > coreLeash * coreLeash){
                engage = null;
            }
        }

        float engageRadius = Math.max(profile.effectiveRange * 1.25f, 160f);
        if(engage != null && squad.state != SquadState.RALLY && unit.within(engage, engageRadius)){
            float dist = unit.dst(engage);
            boolean targetIsUnit = (engage instanceof Unit);

            // v2 Static-turret outrange poking: stay cleanly outside enemy turret firing radius when we outrange it
            float outrangeTurretRadius = getActiveThreateningTurretRange(engage);
            boolean canOutrangeTurret = outrangeTurretRadius > 1f
                && profile.effectiveRange > outrangeTurretRadius + 16f;

            KiteAction action;
            if(canOutrangeTurret){
                action = TacticalMicroPolicy.evaluateTurretOutrangeAction(
                    squad.state,
                    squad.archetype,
                    profile.isSuicide,
                    profile.isCircleBomber,
                    profile.isSupportEscort,
                    profile.effectiveRange,
                    outrangeTurretRadius,
                    true,
                    dist
                );
            }else{
                action = TacticalMicroPolicy.evaluateKiteAction(
                    squad.state,
                    squad.role,
                    profile.isSuicide,
                    profile.isCircleBomber,
                    profile.isSupportEscort,
                    profile.effectiveRange,
                    dist,
                    targetIsUnit
                );
            }

            if(action == KiteAction.KITE_BACK){
                float speed = prefSpeed();
                tmpMove.set(unit.x - engage.getX(), unit.y - engage.getY());
                if(tmpMove.isZero(0.01f)){
                    tmpMove.set(1f, 0f);
                }
                tmpMove.nor();
                if(!unit.isFlying()){
                    float probeDist = Math.max(tilesize * 1.25f, unit.hitSize * 0.65f + tilesize * 0.55f);
                    if(!isLocalStepClear(tmpMove.x, tmpMove.y, probeDist)){
                        float clearAng = findClearFeelerAngle(Angles.angle(tmpMove.x, tmpMove.y), probeDist);
                        tmpMove.set(Mathf.cosDeg(clearAng), Mathf.sinDeg(clearAng));
                    }
                }
                float baseMoveX = tmpMove.x * speed;
                float baseMoveY = tmpMove.y * speed;
                tmpMove.set(baseMoveX + sepBuf[0] * speed * 0.65f, baseMoveY + sepBuf[1] * speed * 0.65f);
                tmpMove.limit(speed);
                if(!unit.isFlying() && !tmpMove.isZero(0.01f)){
                    float len = tmpMove.len();
                    if(!isLocalStepClear(tmpMove.x / len, tmpMove.y / len, tilesize * 1.15f)){
                        tmpMove.set(baseMoveX, baseMoveY);
                    }
                }
                unit.movePref(tmpMove);
                faceTarget();
                updateBoostIfCapable(false);
                return;
            }

            if(action == KiteAction.HOLD){
                // Inside optimal standoff band: fan out gently if in AOE hazard, else hold steady
                float sepLenSq = sepBuf[0] * sepBuf[0] + sepBuf[1] * sepBuf[1];
                if(sepLenSq > 0.0025f){
                    float strafeSpeed = prefSpeed() * (inAoe ? 0.78f : 0.35f);
                    tmpMove.set(sepBuf[0], sepBuf[1]).nor();
                    if(unit.isFlying() || isLocalStepClear(tmpMove.x, tmpMove.y, tilesize * 1.15f)){
                        tmpMove.scl(strafeSpeed);
                        unit.movePref(tmpMove);
                    }
                }
                faceTarget();
                updateBoostIfCapable(false);
                return;
            }

            // ADVANCE with v2 formation vertical layering & obstacle-safe anti-kite twin-wing flank pinch
            if(targetIsUnit){
                Unit targetUnit = (Unit)engage;
                float toTargetX = targetUnit.x - unit.x;
                float toTargetY = targetUnit.y - unit.y;
                boolean targetRetreating = dist > 8f
                    && (targetUnit.vel.x * toTargetX + targetUnit.vel.y * toTargetY) > (0.25f * dist);
                float flankDeg = TacticalMicroPolicy.computeAntiKiteFlankAngleDeg(
                    unit.id, targetRetreating, dist, profile.effectiveRange
                );
                if(flankDeg != 0f){
                    float pursuitAngle = Angles.angle(toTargetX, toTargetY) + flankDeg;
                    float stepLen = Math.min(dist, 96f);
                    float flankX = clampWorldX(unit.x + Mathf.cosDeg(pursuitAngle) * stepLen);
                    float flankY = clampWorldY(unit.y + Mathf.sinDeg(pursuitAngle) * stepLen);
                    moveAlongHybridWaypoint(flankX, flankY, inAoe);
                    faceTarget();
                    updateBoostIfCapable(dist > profile.effectiveRange * 0.95f);
                    return;
                }
            }

            float standoffRatio = TacticalMicroPolicy.computeFormationLayerStandoffRatio(
                squad.archetype, profile.effectiveRange, profile.isSupportEscort
            );
            float standoff = Math.max(0f, profile.effectiveRange * standoffRatio);
            if(canOutrangeTurret){
                standoff = Math.min(profile.effectiveRange * 0.95f, Math.max(standoff, outrangeTurretRadius + 14f));
            }

            if(!unit.isFlying()
                && (dist > profile.effectiveRange * 0.85f
                    || (dist > standoff + tilesize && !isDirectPathLocallyClear(engage.getX(), engage.getY(), dist)))){
                moveAlongHybridWaypoint(engage.getX(), engage.getY(), inAoe);
            }else{
                tmpSep.set(sepBuf[0], sepBuf[1]).scl(prefSpeed() * (inAoe ? 0.85f : 0.40f));
                moveTo(engage, standoff, 40f, false, tmpSep);
            }
            faceTarget();
            updateBoostIfCapable(false);
            return;
        }

        // Marching along Layer 2 macro route, rallying, or ARTILLERY trailing ASSAULT vanguard
        float goalX = squad.getCurrentWaypointX();
        float goalY = squad.getCurrentWaypointY();

        if(squad.role == SquadRole.ARTILLERY && squad.state == SquadState.FOCUSED_PUSH && squad.pairedVanguardSquadId > 0){
            EnemySquad vanguard = findPairedVanguard(squad.pairedVanguardSquadId);
            if(vanguard != null && vanguard.members.size > 0){
                float vanDist = unit.dst(vanguard.centroidX, vanguard.centroidY);
                if(vanDist > 130f){
                    goalX = vanguard.centroidX;
                    goalY = vanguard.centroidY;
                }
            }
        }

        if(squad.state == SquadState.RALLY){
            float rallyDist = unit.dst(squad.rallyX, squad.rallyY);
            if(rallyDist <= 72f){
                float sepLenSq = sepBuf[0] * sepBuf[0] + sepBuf[1] * sepBuf[1];
                if(sepLenSq > 0.01f){
                    tmpMove.set(sepBuf[0], sepBuf[1]).nor().scl(prefSpeed() * 0.45f);
                    unit.movePref(tmpMove);
                }
                faceMovement();
                updateBoostIfCapable(false);
                return;
            }
            goalX = squad.rallyX;
            goalY = squad.rallyY;
        }

        moveAlongHybridWaypoint(goalX, goalY, inAoe);
        faceMovement();
        updateBoostIfCapable(unit.dst(goalX, goalY) > 220f);
    }

    /**
     * Retires a wounded T3-T5 unit behind healthy teammates toward the nearest FIELD_REPAIR triage
     * squad, embedded squad support unit, or back-fire rear of the squad formation.
     */
    private void executeWoundedRotationMovement(@Nullable Teamc engage, boolean inAoe){
        float safeX = squad.rallyX;
        float safeY = squad.rallyY;
        boolean foundSafeAnchor = false;

        // 1. Prefer an active nearby FIELD_REPAIR triage squad
        EnemyTheaterCommander cmd = TacticalAIControllerHub.get().getCommanderIfCreated(unit.team);
        if(cmd != null){
            float bestSq = 380f * 380f;
            arc.struct.Seq<EnemySquad> all = cmd.getSquads();
            for(int i = 0; i < all.size; i++){
                EnemySquad other = all.get(i);
                if(other.archetype != TacticalArchetype.FIELD_REPAIR || other.members.size == 0) continue;
                float dx = other.centroidX - unit.x;
                float dy = other.centroidY - unit.y;
                float dSq = dx * dx + dy * dy;
                if(dSq < bestSq){
                    bestSq = dSq;
                    safeX = other.centroidX;
                    safeY = other.centroidY;
                    foundSafeAnchor = true;
                }
            }
        }

        // 2. Otherwise step toward an embedded squad healer/shielder if one is nearby
        if(!foundSafeAnchor && squad.supportMemberCount > 0){
            float bestSupSq = 260f * 260f;
            for(int i = 0; i < squad.members.size; i++){
                Unit m = squad.members.get(i);
                if(m == null || m == unit || m.dead || !m.isValid()) continue;
                if(m.controller() instanceof TacticalUnitAI && ((TacticalUnitAI)m.controller()).profile.isSupportEscort){
                    float dx = m.x - unit.x;
                    float dy = m.y - unit.y;
                    float dSq = dx * dx + dy * dy;
                    if(dSq < bestSupSq){
                        bestSupSq = dSq;
                        safeX = m.x;
                        safeY = m.y;
                        foundSafeAnchor = true;
                    }
                }
            }
        }

        // 3. Otherwise step to the back-fire rear of the squad formation (away from active threat)
        if(!foundSafeAnchor){
            float threatX = engage != null ? engage.getX() : squad.targetX;
            float threatY = engage != null ? engage.getY() : squad.targetY;
            TacticalMicroPolicy.computeSupportSafePosition(
                squad.centroidX, squad.centroidY, threatX, threatY, 105f, supportPosBuf
            );
            safeX = clampWorldX(supportPosBuf[0]);
            safeY = clampWorldY(supportPosBuf[1]);
        }

        if(unit.dst(safeX, safeY) <= 28f){
            float sepLenSq = sepBuf[0] * sepBuf[0] + sepBuf[1] * sepBuf[1];
            if(sepLenSq > 0.005f){
                tmpMove.set(sepBuf[0], sepBuf[1]).nor().scl(prefSpeed() * (inAoe ? 0.80f : 0.35f));
                unit.movePref(tmpMove);
            }
            faceTarget();
            updateBoostIfCapable(false);
            return;
        }
        moveAlongHybridWaypoint(safeX, safeY, inAoe);
        faceMovement();
        updateBoostIfCapable(true);
    }

    private float clampWorldX(float x){
        if(world == null) return x;
        float max = Math.max(24f, world.unitWidth() - 24f);
        return x < 24f ? 24f : (x > max ? max : x);
    }

    private float clampWorldY(float y){
        if(world == null) return y;
        float max = Math.max(24f, world.unitHeight() - 24f);
        return y < 24f ? 24f : (y > max ? max : y);
    }

    /** Returns target turret's firing range if {@code engage} is an active turret that can hit our flight plane. */
    private float getActiveThreateningTurretRange(@Nullable Teamc engage){
        if(engage instanceof Turret.TurretBuild){
            Turret.TurretBuild tb = (Turret.TurretBuild)engage;
            if(!(tb.block instanceof Turret) || !tb.hasAmmo() || tb.efficiency <= 0.01f) return 0f;
            Turret turret = (Turret)tb.block;
            boolean threatensUs = unit.isFlying() ? turret.targetAir : turret.targetGround;
            return threatensUs ? tb.range() : 0f;
        }
        if(engage instanceof TractorBeamTurret.TractorBeamBuild){
            TractorBeamTurret.TractorBeamBuild tbb = (TractorBeamTurret.TractorBeamBuild)engage;
            if(!(tbb.block instanceof TractorBeamTurret) || tbb.efficiency <= 0.02f) return 0f;
            TractorBeamTurret tbt = (TractorBeamTurret)tbb.block;
            boolean threatensUs = unit.isFlying() ? tbt.targetAir : tbt.targetGround;
            return threatensUs ? tbb.range() : 0f;
        }
        return 0f;
    }

    /**
     * Lightweight O(1) local navigation along Layer 2's coarse-grid waypoints with on-demand corner escape:
     * - Flying units and committed wall-breach squads steer directly without obstacle detouring.
     * - Non-flying units snap coarse waypoints off blocked tiles and use hitbox-width feelers (up to +-175 deg)
     *   in steady state (zero ControlPathfinder overhead).
     * - Only when a non-flying unit genuinely stalls against a corner/wall does it engage throttled
     *   ControlPathfinder (every 6 ticks) -> global flowfield -> open-neighbor backing escape, never letting
     *   coarse feelers or peer separation shove it back into the corner.
     */
    private void moveAlongHybridWaypoint(float goalX, float goalY, boolean inAoe){
        float speed = prefSpeed();
        float rawDx = goalX - unit.x;
        float rawDy = goalY - unit.y;
        float rawDistSq = rawDx * rawDx + rawDy * rawDy;

        boolean directBreach = (squad.breachCommitmentLocked || squad.isCurrentWaypointBreach())
            && rawDistSq <= 180f * 180f;

        if(!unit.isFlying() && !directBreach){
            snapLocalGoalToPassable(goalX, goalY, snappedGoalBuf);
            goalX = snappedGoalBuf[0];
            goalY = snappedGoalBuf[1];
        }

        float dx = goalX - unit.x;
        float dy = goalY - unit.y;
        float distSq = dx * dx + dy * dy;
        boolean usingEscapeStep = false;

        if(!unit.isFlying() && !directBreach && distSq > 16f){
            // Update lightweight stuck tracker (mirrors vanilla GroundAI threshold)
            float stuckRange = tilesize * 1.5f;
            if(unit.within(stuckAnchorX, stuckAnchorY, stuckRange)){
                stuckTimer += Time.delta;
            }else{
                stuckAnchorX = unit.x;
                stuckAnchorY = unit.y;
                stuckTimer = 0f;
                // Unit broke free: keep brief tail so it clears the corner lip cleanly, then exit escape mode
                if(escapeTimer > 30f){
                    escapeTimer = 30f;
                }
            }

            float stuckThreshold = Math.max(40f, stuckRange * 2.0f / Math.max(0.25f, unit.type.speed));
            if(stuckTimer >= stuckThreshold){
                escapeTimer = 160f;
                escapeRefreshTimer = 0f;
                hasEscapeStep = false;
                sidestepSign = -sidestepSign;
                sidestepLockTimer = 45f;
                stuckTimer = 0f;
            }

            if(escapeTimer > 0f){
                escapeTimer -= Time.delta;
                escapeRefreshTimer -= Time.delta;
                if(escapeRefreshTimer <= 0f || !hasEscapeStep || unit.within(escapeStepX, escapeStepY, tilesize * 0.9f)){
                    refreshCornerEscapeStep(goalX, goalY);
                    escapeRefreshTimer = 6f;
                }
                if(hasEscapeStep){
                    dx = escapeStepX - unit.x;
                    dy = escapeStepY - unit.y;
                    distSq = dx * dx + dy * dy;
                    usingEscapeStep = distSq > 4f;
                }
            }else{
                hasEscapeStep = false;
            }
        }else{
            stuckTimer = 0f;
            escapeTimer = 0f;
            hasEscapeStep = false;
        }

        if(sidestepLockTimer > 0f){
            sidestepLockTimer -= Time.delta;
        }

        boolean detouring = false;
        float baseMoveX = 0f;
        float baseMoveY = 0f;

        if(distSq > 16f){
            float dist = (float)Math.sqrt(distSq);
            float dirX = dx / dist;
            float dirY = dy / dist;

            // O(1) hitbox-width feelers in steady state (never overwrite a valid ControlPathfinder escape step!)
            if(!unit.isFlying() && !directBreach && !usingEscapeStep){
                float probeDist = Math.max(tilesize * 1.25f, unit.hitSize * 0.65f + tilesize * 0.6f);
                if(!isLocalStepClear(dirX, dirY, probeDist)){
                    float baseAngle = Angles.angle(dirX, dirY);
                    float chosenAngle = findClearFeelerAngle(baseAngle, probeDist);
                    dirX = Mathf.cosDeg(chosenAngle);
                    dirY = Mathf.sinDeg(chosenAngle);
                    detouring = true;
                }
            }

            baseMoveX = dirX * speed;
            baseMoveY = dirY * speed;
            tmpMove.set(baseMoveX, baseMoveY);
        }else{
            tmpMove.setZero();
        }

        float sepScale;
        if(!unit.isFlying() && (usingEscapeStep || detouring)){
            // Attenuate peer separation while rounding corners/escaping so allies don't shove unit into walls
            sepScale = speed * (inAoe ? 0.35f : 0.12f);
        }else{
            sepScale = speed * (inAoe ? 0.90f : 0.42f);
        }
        tmpMove.add(sepBuf[0] * sepScale, sepBuf[1] * sepScale);
        tmpMove.limit(speed);

        // Guard: never let peer separation deflect a non-flying unit back into an impassable wall/shoreline
        if(!unit.isFlying() && !directBreach && (baseMoveX != 0f || baseMoveY != 0f) && !tmpMove.isZero(0.01f)){
            float moveLen = tmpMove.len();
            if(!isLocalStepClear(tmpMove.x / moveLen, tmpMove.y / moveLen, tilesize * 1.15f)){
                tmpMove.set(baseMoveX, baseMoveY);
            }
        }

        if(!tmpMove.isZero(0.001f)){
            if(!unit.type.omniMovement && unit.type.rotateMoveFirst){
                float angle = tmpMove.angle();
                unit.lookAt(angle);
                if(Angles.within(unit.rotation, angle, 6f)){
                    unit.movePref(tmpMove);
                }
            }else{
                unit.movePref(tmpMove);
            }
        }
    }

    /**
     * Computes a tile-exact corner-escape step for genuinely stalled ground/naval units (throttled every 6 ticks):
     * 1. Mindustry's native {@code controlPath.getPathPosition} (works for ALL states: RALLY, RETREAT, FLANK, PUSH).
     * 2. Global O(1) {@code pathfinder.getField(..., fieldCore)} when pushing cores.
     * 3. Local open-space neighbor unwind (backs trapped tanks/warships out of U-shaped corners/inlets).
     */
    private void refreshCornerEscapeStep(float goalX, float goalY){
        hasEscapeStep = false;
        if(world == null) return;

        // 1. Tile-exact native ControlPathfinder (zero GC via reused PathfindResult)
        if(controlPath != null){
            float destX = clampWorldX(goalX);
            float destY = clampWorldY(goalY);
            float mainX = squad.state == SquadState.RALLY ? destX : clampWorldX(squad.targetX);
            float mainY = squad.state == SquadState.RALLY ? destY : clampWorldY(squad.targetY);
            tmpDestVec.set(destX, destY);
            tmpMainDestVec.set(mainX, mainY);

            ControlPathfinder.PathfindResult res = controlPath.getPathPosition(unit, tmpDestVec, tmpMainDestVec);
            if(res != null && res.move && !res.unreachable){
                boolean navalEdgeBlocked = unit.type.naval && res.next != null && !unit.canPass(res.next.x, res.next.y);
                if(!navalEdgeBlocked){
                    float rdx = res.dest.x - unit.x;
                    float rdy = res.dest.y - unit.y;
                    if(rdx * rdx + rdy * rdy > 4f){
                        escapeStepX = res.dest.x;
                        escapeStepY = res.dest.y;
                        hasEscapeStep = true;
                        return;
                    }
                }
            }
        }

        // 2. Global O(1) core flowfield when actively advancing toward enemy cores
        if((squad.state == SquadState.FOCUSED_PUSH || squad.state == SquadState.FLANK_RAID)
            && pathfinder != null && unit.tileOn() != null){
            Tile curTile = unit.tileOn();
            Tile nextTile = pathfinder.getField(unit.team, unit.type.flowfieldPathType, Pathfinder.fieldCore)
                .getNextTile(curTile, unit.id);
            if(nextTile != null && nextTile != curTile && unit.canPass(nextTile.x, nextTile.y)){
                escapeStepX = nextTile.worldx();
                escapeStepY = nextTile.worldy();
                hasEscapeStep = true;
                return;
            }
        }

        // 3. Fallback: back out of tight corners toward the most open nearby passable tile
        findMostOpenNeighborTile(goalX, goalY);
    }

    /** Scores nearby passable tiles (radius 2, fallback radius 1) by open clearance to pull units out of dead-end pockets. */
    private void findMostOpenNeighborTile(float goalX, float goalY){
        int ux = unit.tileX();
        int uy = unit.tileY();
        float gdx = goalX - unit.x;
        float gdy = goalY - unit.y;
        float gLen = (float)Math.sqrt(gdx * gdx + gdy * gdy);
        float gxDir = gLen > 1f ? gdx / gLen : 0f;
        float gyDir = gLen > 1f ? gdy / gLen : 0f;

        float bestScore = Float.NEGATIVE_INFINITY;
        int bestTx = -1;
        int bestTy = -1;

        for(int radius = 2; radius >= 1; radius--){
            for(int dy = -radius; dy <= radius; dy++){
                for(int dx = -radius; dx <= radius; dx++){
                    if(Math.abs(dx) != radius && Math.abs(dy) != radius) continue;
                    int tx = ux + dx;
                    int ty = uy + dy;
                    if(!unit.canPass(tx, ty)) continue;
                    // For radius-2 steps, require midpoint passable so we don't pick a tile across a wall
                    if(radius == 2 && !unit.canPass(ux + (dx / 2), uy + (dy / 2))) continue;

                    int openNeighbors = 0;
                    for(int ny = -1; ny <= 1; ny++){
                        for(int nx = -1; nx <= 1; nx++){
                            if(nx == 0 && ny == 0) continue;
                            if(unit.canPass(tx + nx, ty + ny)) openNeighbors++;
                        }
                    }

                    float stepLen = (float)Math.sqrt(dx * dx + dy * dy);
                    float goalDot = (dx * gxDir + dy * gyDir) / stepLen;
                    // Reward open clearance strongly so unit backs out of 90-degree/U corners into open terrain/water
                    float score = openNeighbors * 14f + goalDot * 10f;
                    if(score > bestScore){
                        bestScore = score;
                        bestTx = tx;
                        bestTy = ty;
                    }
                }
            }
            if(bestTx >= 0) break;
        }

        if(bestTx >= 0){
            escapeStepX = bestTx * tilesize;
            escapeStepY = bestTy * tilesize;
            hasEscapeStep = true;
        }
    }

    /**
     * Snaps a coarse 4x4 waypoint center off a blocked rock/shoreline tile onto the nearest open tile
     * within 2 tiles so non-flying units don't drive nose-first into a wall sitting at a cell's midpoint.
     */
    private void snapLocalGoalToPassable(float gx, float gy, float[] outXY){
        if(world == null){
            outXY[0] = gx;
            outXY[1] = gy;
            return;
        }
        int tx0 = World.toTile(gx);
        int ty0 = World.toTile(gy);
        if(isTileLocallyPassable(tx0, ty0)){
            outXY[0] = gx;
            outXY[1] = gy;
            return;
        }

        int bestTx = -1;
        int bestTy = -1;
        int bestScore = Integer.MIN_VALUE;
        for(int r = 1; r <= 2; r++){
            for(int dy = -r; dy <= r; dy++){
                for(int dx = -r; dx <= r; dx++){
                    if(Math.abs(dx) != r && Math.abs(dy) != r) continue;
                    int tx = tx0 + dx;
                    int ty = ty0 + dy;
                    if(!isTileLocallyPassable(tx, ty)) continue;
                    int open4 = 0;
                    if(isTileLocallyPassable(tx + 1, ty)) open4++;
                    if(isTileLocallyPassable(tx - 1, ty)) open4++;
                    if(isTileLocallyPassable(tx, ty + 1)) open4++;
                    if(isTileLocallyPassable(tx, ty - 1)) open4++;
                    int score = open4 * 12 - (dx * dx + dy * dy) * 3;
                    if(score > bestScore){
                        bestScore = score;
                        bestTx = tx;
                        bestTy = ty;
                    }
                }
            }
            if(bestTx >= 0) break;
        }

        if(bestTx >= 0){
            outXY[0] = bestTx * tilesize;
            outXY[1] = bestTy * tilesize;
        }else{
            outXY[0] = gx;
            outXY[1] = gy;
        }
    }

    private boolean isDirectPathLocallyClear(float targetX, float targetY, float dist){
        if(dist <= 4f) return true;
        float probe = Math.min(dist, Math.max(tilesize * 1.5f, unit.hitSize * 0.7f + tilesize * 0.6f));
        return isLocalStepClear((targetX - unit.x) / dist, (targetY - unit.y) / dist, probe);
    }

    /**
     * O(1) hitbox-width passability probe along a candidate unit direction:
     * checks center ray plus left/right hitbox shoulders for medium/large ground and naval hulls
     * so wide T3-T5 units and warships don't snag their corners on walls or shorelines.
     */
    private boolean isLocalStepClear(float dirX, float dirY, float probeDist){
        float farX = unit.x + dirX * probeDist;
        float farY = unit.y + dirY * probeDist;
        int tx1 = World.toTile(farX);
        int ty1 = World.toTile(farY);
        if(!isTileLocallyPassable(tx1, ty1)) return false;

        float midX = unit.x + dirX * (probeDist * 0.55f);
        float midY = unit.y + dirY * (probeDist * 0.55f);
        int tx2 = World.toTile(midX);
        int ty2 = World.toTile(midY);
        if((tx2 != tx1 || ty2 != ty1) && !isTileLocallyPassable(tx2, ty2)) return false;

        if(unit.hitSize > 10f){
            float shoulder = Math.min(14f, unit.hitSize * 0.34f);
            float perpX = -dirY * shoulder;
            float perpY = dirX * shoulder;

            int lx = World.toTile(farX + perpX);
            int ly = World.toTile(farY + perpY);
            if((lx != tx1 || ly != ty1) && !isTileLocallyPassable(lx, ly)) return false;

            int rx = World.toTile(farX - perpX);
            int ry = World.toTile(farY - perpY);
            if((rx != tx1 || ry != ty1) && !isTileLocallyPassable(rx, ry)) return false;

            if(unit.hitSize > 20f){
                int mlx = World.toTile(midX + perpX);
                int mly = World.toTile(midY + perpY);
                if((mlx != tx2 || mly != ty2) && !isTileLocallyPassable(mlx, mly)) return false;

                int mrx = World.toTile(midX - perpX);
                int mry = World.toTile(midY - perpY);
                if((mrx != tx2 || mry != ty2) && !isTileLocallyPassable(mrx, mry)) return false;
            }
        }
        return true;
    }

    private boolean isTileLocallyPassable(int tx, int ty){
        if(unit.canPass(tx, ty)) return true;
        // Allow committed breachers to keep pushing against hostile walls
        if(squad != null && (squad.breachCommitmentLocked || squad.isCurrentWaypointBreach())){
            Tile t = world.tile(tx, ty);
            if(t != null && t.build != null && t.build.team != unit.team && t.build.team != Team.derelict){
                return true;
            }
        }
        return false;
    }

    /** Picks the smallest-deviation clear steering angle around an immediate obstacle (up to +-175 deg for U-corners). */
    private float findClearFeelerAngle(float baseAngle, float probeDist){
        int preferred = sidestepSign >= 0 ? 1 : -1;
        // Prefer locked side first to avoid left/right oscillation
        for(int i = 0; i < FEELER_OFFSETS.length; i++){
            float angA = baseAngle + preferred * FEELER_OFFSETS[i];
            if(isLocalStepClear(Mathf.cosDeg(angA), Mathf.sinDeg(angA), probeDist)){
                if(sidestepLockTimer <= 0f){
                    sidestepLockTimer = 20f;
                }
                return angA;
            }
            float angB = baseAngle - preferred * FEELER_OFFSETS[i];
            if(isLocalStepClear(Mathf.cosDeg(angB), Mathf.sinDeg(angB), probeDist)){
                if(sidestepLockTimer <= 0f){
                    sidestepSign = -preferred;
                    sidestepLockTimer = 20f;
                }
                return angB;
            }
        }
        return baseAngle + 180f;
    }

    /** Computes O(1) bounded peer-separation force against up to 6 squadmates. */
    private void computePeerSeparation(boolean inAoe){
        sepBuf[0] = 0f;
        sepBuf[1] = 0f;
        if(squad == null) return;

        int n = squad.members.size;
        if(n <= 1) return;

        int start = Math.abs(unit.id) % n;
        int stride = n > MAX_PEER_SAMPLES ? (n / MAX_PEER_SAMPLES) : 1;
        int checked = 0;

        for(int k = 0; k < n && checked < MAX_PEER_SAMPLES; k++){
            int idx = (start + k * stride) % n;
            Unit peer = squad.members.get(idx);
            if(peer == null || peer == unit || peer.dead) continue;
            // Only separate within matching flight plane (ground doesn't push flyers)
            if(peer.isFlying() != unit.isFlying()) continue;

            TacticalMicroPolicy.accumulatePeerSeparation(
                unit.x, unit.y, unit.hitSize,
                peer.x, peer.y, peer.hitSize,
                inAoe, sepBuf
            );
            checked++;
        }

        float lenSq = sepBuf[0] * sepBuf[0] + sepBuf[1] * sepBuf[1];
        if(lenSq > 2.25f){
            float inv = 1.5f / (float)Math.sqrt(lenSq);
            sepBuf[0] *= inv;
            sepBuf[1] *= inv;
        }
    }

    private void updateSupportHealTarget(float tx, float ty, boolean active){
        if(!active || !unit.within(tx, ty, unit.range())){
            stopShooting();
            return;
        }
        unit.isShooting = false;
        for(int i = 0; i < unit.mounts.length; i++){
            WeaponMount mount = unit.mounts[i];
            if(mount.weapon == null || mount.weapon.bullet == null) continue;
            boolean heals = mount.weapon.bullet.healPercent > 0f || mount.weapon.bullet.healAmount > 0f;
            if(heals){
                mount.aimX = tx;
                mount.aimY = ty;
                mount.rotate = true;
                mount.shoot = true;
                unit.isShooting = true;
                unit.aimX = tx;
                unit.aimY = ty;
            }else{
                mount.shoot = false;
            }
        }
    }

    private boolean isPureSupportEscort(){
        return profile.isSupportEscort && (!profile.hasWeapons || delegate instanceof DefenderAI);
    }

    private boolean isReachableSharedTarget(@Nullable Teamc candidate, float x, float y, float range, boolean air, boolean ground){
        if(!TacticalFocusFireSelector.isValidHostileTarget(candidate, unit.team, air, ground)){
            return false;
        }
        float extra = (candidate instanceof Sized) ? ((Sized)candidate).hitSize() * 0.5f : 0f;
        return candidate.within(x, y, range + extra);
    }

    private @Nullable EnemySquad findPairedVanguard(int vanguardId){
        EnemyTheaterCommander cmd = TacticalAIControllerHub.get().getCommander(unit.team);
        if(cmd == null) return null;
        for(int i = 0; i < cmd.getSquads().size; i++){
            EnemySquad sq = cmd.getSquads().get(i);
            if(sq.id == vanguardId) return sq;
        }
        return null;
    }

    private void updateBoostIfCapable(boolean shouldBoost){
        if(profile.canBoost && !unit.type.flying){
            unit.updateBoosting(shouldBoost);
        }
    }
}
