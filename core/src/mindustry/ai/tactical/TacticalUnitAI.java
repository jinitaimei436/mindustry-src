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
    private static final float[] FEELER_OFFSETS = {35f, 65f, 100f};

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

    // Lightweight stuck detection & sidestep bias for O(1) local obstacle steering (replaces ControlPathfinder spam)
    private float stuckTimer = 0f;
    private float stuckAnchorX = -999f;
    private float stuckAnchorY = -999f;
    private float flowFallbackTimer = 0f;
    private int sidestepSign = 1;
    private float sidestepLockTimer = 0f;

    // Reusable zero-GC scratch vectors for per-frame micro steering
    private final Vec2 tmpMove = new Vec2();
    private final Vec2 tmpSep = new Vec2();
    private final float[] sepBuf = new float[2];

    public TacticalUnitAI(@Nullable AIController delegate, TacticalUnitProfile profile){
        this.delegate = delegate;
        this.profile = profile;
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
        if(profile.isSuicide){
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

        // Pure support escorts track damaged/frontline teammates rather than hostile weapons
        if(isPureSupportEscort()){
            squadFocusHint = null;
            Unit anchor = refreshEscortAnchorIfDue();
            target = anchor;
            if(unit.type.canHeal && anchor != null){
                updateSupportHealWeapons(anchor);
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
            moveAlongHybridWaypoint(squad.getCurrentWaypointX(), squad.getCurrentWaypointY(), inAoe);
            faceMovement();
            updateBoostIfCapable(true);
            return;
        }

        // 2. Preserved special archetype: support / healer / shield escort
        if(isPureSupportEscort()){
            updateSupportEscortMovement(inAoe);
            return;
        }

        // 3. Preserved special archetype: suicide charger (e.g., Crawler)
        if(profile.isSuicide){
            updateSuicideMovement(inAoe);
            return;
        }

        // 4. Preserved special archetype: circle / carpet bomber (e.g., Horizon, Quad)
        if(profile.isCircleBomber){
            updateBomberMovement(inAoe);
            return;
        }

        // 5. Standard combat micro (88% kiting, AOE spread, synchronized march, hybrid local nav)
        updateCombatUnitMovement(inAoe);
    }

    private @Nullable Unit refreshEscortAnchorIfDue(){
        float now = Time.time;
        boolean valid = cachedEscortAnchor != null && !cachedEscortAnchor.dead && cachedEscortAnchor.isValid();
        float elapsed = now - escortRefreshTime;
        if(!valid || elapsed >= 12f || elapsed < -60f){
            cachedEscortAnchor = TacticalFocusFireSelector.findEscortAnchor(squad, unit);
            escortRefreshTime = now + (unit.id & 3);
        }
        return cachedEscortAnchor;
    }

    private void updateSupportEscortMovement(boolean inAoe){
        Unit anchor = cachedEscortAnchor;
        if(anchor != null && (anchor.dead || !anchor.isValid())){
            anchor = refreshEscortAnchorIfDue();
        }
        if(anchor != null){
            float desiredGap = anchor.hitSize * 0.55f + unit.hitSize * 0.55f + 22f;
            tmpSep.set(sepBuf[0], sepBuf[1]).scl(prefSpeed() * (inAoe ? 0.85f : 0.45f));
            moveTo(anchor, desiredGap, 45f, false, tmpSep);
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
            // Full-speed direct charge into target without kiting
            tmpSep.set(sepBuf[0], sepBuf[1]).scl(unit.speed() * (inAoe ? 0.55f : 0.2f));
            moveTo(strike, 0f, 12f, false, tmpSep);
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
            holdAtStagingLine(inAoe);
            return;
        }

        Teamc engage = squad.isStagingOrHolding() ? null : ((target != null && !invalid(target)) ? target : squadFocusHint);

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

            KiteAction action = TacticalMicroPolicy.evaluateKiteAction(
                squad.state,
                squad.role,
                profile.isSuicide,
                profile.isCircleBomber,
                profile.isSupportEscort,
                profile.effectiveRange,
                dist,
                targetIsUnit
            );

            if(action == KiteAction.KITE_BACK){
                float speed = prefSpeed();
                tmpMove.set(unit.x - engage.getX(), unit.y - engage.getY());
                if(tmpMove.isZero(0.01f)){
                    tmpMove.set(1f, 0f);
                }
                tmpMove.nor().scl(speed);
                tmpMove.add(sepBuf[0] * speed * 0.75f, sepBuf[1] * speed * 0.75f);
                tmpMove.limit(speed);
                unit.movePref(tmpMove);
                faceTarget();
                updateBoostIfCapable(false);
                return;
            }

            if(action == KiteAction.HOLD){
                // Inside 88% optimal standoff band: fan out gently if in AOE hazard, else hold steady
                float sepLenSq = sepBuf[0] * sepBuf[0] + sepBuf[1] * sepBuf[1];
                if(sepLenSq > 0.0025f){
                    float strafeSpeed = prefSpeed() * (inAoe ? 0.78f : 0.35f);
                    tmpMove.set(sepBuf[0], sepBuf[1]).nor().scl(strafeSpeed);
                    unit.movePref(tmpMove);
                }
                faceTarget();
                updateBoostIfCapable(false);
                return;
            }

            // ADVANCE into optimal firing range (short-range brawlers close to 65% for reliable hits)
            if(!unit.isFlying() && dist > profile.effectiveRange * 0.85f){
                moveAlongHybridWaypoint(engage.getX(), engage.getY(), inAoe);
            }else{
                float standoffRatio = profile.effectiveRange < TacticalMicroPolicy.KITING_MIN_EFFECTIVE_RANGE
                    ? 0.65f
                    : TacticalMicroPolicy.KITING_OPTIMAL_RANGE_RATIO;
                float standoff = Math.max(0f, profile.effectiveRange * standoffRatio);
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
     * Lightweight O(1) local navigation along Layer 2's coarse-grid waypoints:
     * - Flying units and committed wall-breach squads steer directly without obstacle detouring.
     * - Non-flying units follow Layer 2 waypoints with fast 3-tile feeler cornering around rocks/buildings,
     *   avoiding ControlPathfinder's per-unit raycast storms and background cluster thrashing.
     * - Only if a unit genuinely stalls for >1.2s does it briefly fall back to Mindustry's O(1) global
     *   Pathfinder flowfield (when pushing cores) or a wider perpendicular unstuck steer.
     */
    private void moveAlongHybridWaypoint(float goalX, float goalY, boolean inAoe){
        float speed = prefSpeed();
        float dx = goalX - unit.x;
        float dy = goalY - unit.y;
        float distSq = dx * dx + dy * dy;

        boolean directBreach = (squad.breachCommitmentLocked || squad.isCurrentWaypointBreach())
            && distSq <= 180f * 180f;

        if(!unit.isFlying() && !directBreach && distSq > 16f){
            // Update lightweight stuck tracker (mirrors vanilla GroundAI threshold)
            float stuckRange = tilesize * 1.5f;
            if(unit.within(stuckAnchorX, stuckAnchorY, stuckRange)){
                stuckTimer += Time.delta;
            }else{
                stuckAnchorX = unit.x;
                stuckAnchorY = unit.y;
                stuckTimer = 0f;
            }

            float stuckThreshold = Math.max(45f, stuckRange * 2.2f / Math.max(0.25f, unit.type.speed));
            if(stuckTimer >= stuckThreshold){
                flowFallbackTimer = 90f; // 1.5s unstuck escape window
                sidestepSign = -sidestepSign;
                sidestepLockTimer = 45f;
                stuckTimer = 0f;
            }

            if(flowFallbackTimer > 0f){
                flowFallbackTimer -= Time.delta;
                // When pushing toward hostile cores, O(1) global Pathfinder flowfield pops out of tight pockets cleanly
                if((squad.state == SquadState.FOCUSED_PUSH || squad.state == SquadState.FLANK_RAID)
                    && pathfinder != null && unit.tileOn() != null){
                    Tile curTile = unit.tileOn();
                    Tile nextTile = pathfinder.getField(unit.team, unit.type.flowfieldPathType, Pathfinder.fieldCore)
                        .getNextTile(curTile, unit.id);
                    if(nextTile != null && nextTile != curTile && unit.canPass(nextTile.x, nextTile.y)){
                        dx = nextTile.worldx() - unit.x;
                        dy = nextTile.worldy() - unit.y;
                        distSq = dx * dx + dy * dy;
                    }
                }
            }
        }else{
            stuckTimer = 0f;
            flowFallbackTimer = 0f;
        }

        if(sidestepLockTimer > 0f){
            sidestepLockTimer -= Time.delta;
        }

        if(distSq > 16f){
            float dist = (float)Math.sqrt(distSq);
            float dirX = dx / dist;
            float dirY = dy / dist;

            // O(1) local obstacle feelers for non-flying units (checks 1..2 tiles ahead)
            if(!unit.isFlying() && !directBreach){
                float probeDist = Math.max(tilesize * 1.25f, unit.hitSize * 0.65f + tilesize * 0.6f);
                if(!isLocalStepClear(dirX, dirY, probeDist)){
                    float baseAngle = Angles.angle(dirX, dirY);
                    float chosenAngle = findClearFeelerAngle(baseAngle, probeDist);
                    dirX = Mathf.cosDeg(chosenAngle);
                    dirY = Mathf.sinDeg(chosenAngle);
                }
            }

            tmpMove.set(dirX * speed, dirY * speed);
        }else{
            tmpMove.setZero();
        }

        float sepScale = speed * (inAoe ? 0.90f : 0.42f);
        tmpMove.add(sepBuf[0] * sepScale, sepBuf[1] * sepScale);
        tmpMove.limit(speed);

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

    /** O(1) passability probe along a candidate unit direction (1 and 2 steps ahead). */
    private boolean isLocalStepClear(float dirX, float dirY, float probeDist){
        int tx1 = World.toTile(unit.x + dirX * probeDist);
        int ty1 = World.toTile(unit.y + dirY * probeDist);
        if(!isTileLocallyPassable(tx1, ty1)) return false;

        int tx2 = World.toTile(unit.x + dirX * (probeDist * 0.55f));
        int ty2 = World.toTile(unit.y + dirY * (probeDist * 0.55f));
        return (tx2 == tx1 && ty2 == ty1) || isTileLocallyPassable(tx2, ty2);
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

    /** Picks the smallest-deviation clear steering angle around an immediate obstacle without oscillation. */
    private float findClearFeelerAngle(float baseAngle, float probeDist){
        int preferred = sidestepSign >= 0 ? 1 : -1;
        // Check +-35 deg, +-65 deg, +-100 deg; prefer locked side first to avoid left/right jitter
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
        return baseAngle + preferred * 125f;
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

    private void updateSupportHealWeapons(Unit ally){
        if(ally == null || !ally.damaged() || !unit.within(ally, unit.range())){
            stopShooting();
            return;
        }
        unit.isShooting = false;
        for(int i = 0; i < unit.mounts.length; i++){
            WeaponMount mount = unit.mounts[i];
            if(mount.weapon == null || mount.weapon.bullet == null) continue;
            boolean heals = mount.weapon.bullet.healPercent > 0f || mount.weapon.bullet.healAmount > 0f;
            if(heals){
                mount.aimX = ally.x;
                mount.aimY = ally.y;
                mount.rotate = true;
                mount.shoot = true;
                unit.isShooting = true;
                unit.aimX = ally.x;
                unit.aimY = ally.y;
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
