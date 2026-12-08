package mindustry.ai.tactical;

import arc.struct.*;
import arc.util.*;
import mindustry.ai.tactical.TacticalDoctrinePolicy.*;
import mindustry.ai.tactical.TacticalPathSolver.*;
import mindustry.ai.tactical.TacticalStrategyPolicy.*;
import mindustry.gen.*;

/**
 * Layer 3 coordinated enemy squad managed by {@link EnemyTheaterCommander}.
 *
 * Groups compatible enemy units by role, traversal domain, tier bracket, and staging core,
 * maintaining synchronized march speed, peak-vs-live combat power for 45% tactical retreat,
 * staggered weighted A* pathing, and a shared focus-fire target slot for M3 unit micro.
 *
 * Strictly compatible with Android minSdk = 21.
 */
public class EnemySquad{
    public final int id;
    public final SquadRole role;
    public final TacticalDomain domain;
    public final TierBracket tierBracket;

    public SquadState state = SquadState.RALLY;
    public final Seq<Unit> members = new Seq<>(false, 16);

    // Combat power & capability aggregates
    public float currentCombatPower = 0f;
    public float peakCombatPower = 0f;
    public int combatMemberCount = 0;
    public int supportMemberCount = 0;
    public boolean canHitAir = false;
    public boolean canHitGround = false;
    public float synchronizedSpeed = 1.0f;
    public float maxMemberRange = 80f;

    // Spatial centroid & anchors
    public float centroidX = 0f;
    public float centroidY = 0f;
    public float stagingCoreX = 0f;
    public float stagingCoreY = 0f;
    public float rallyX = 0f;
    public float rallyY = 0f;
    public float targetX = 0f;
    public float targetY = 0f;

    // Cross-squad coordination & M3 focus-fire handoff slot
    public int pairedVanguardSquadId = -1;
    public int assignedCoreSlot = -1;
    public @Nullable Teamc sharedFocusTarget = null;
    public float focusRefreshTime = -100f;

    // Macro timers
    public float rallyElapsedSec = 0f;
    public float stalledSec = 0f;
    private float lastTargetDist = Float.MAX_VALUE;
    private float pathRefreshCooldownSec = 0f;

    // M4 multi-squad timing coordination & breach commitment state
    public CoordMode coordMode = CoordMode.NONE;
    public int coordGroupId = -1;
    public float stagingX = 0f;
    public float stagingY = 0f;
    public float holdElapsedSec = 0f;
    public float holdMaxSec = 0f;
    public float holdStartPower = 0f;
    public boolean arrivedAtStaging = false;

    public boolean breachCommitmentLocked = false;
    public float committedPathCost = 0f;
    public TheaterDoctrine activeDoctrine = TheaterDoctrine.BLITZ;
    public float lastLocalBaitHeat = 0f;
    /** Fallback offset cycling through hostile cores when a non-air squad stalls on an unreachable core. */
    public int targetCoreFallbackIndex = 0;

    // Reusable Layer 2 path output & candidate buffer for breach hysteresis (zero allocations)
    public final TacticalPathResult path = new TacticalPathResult();
    private final TacticalPathResult candidatePath = new TacticalPathResult();
    public int currentWaypointIndex = 0;
    public boolean pathDirty = true;
    public boolean pathQueued = false;

    private final PathCallback pathCallback = new PathCallback(){
        @Override
        public void onPathComputed(int squadId, TacticalPathResult result){
            pathQueued = false;
            pathDirty = false;
            if(result == candidatePath){
                float dx = targetX - centroidX;
                float dy = targetY - centroidY;
                float distToGoal = (float)Math.sqrt(dx * dx + dy * dy);
                boolean keepOld = TacticalDoctrinePolicy.shouldKeepCommittedPath(
                    role, breachCommitmentLocked, committedPathCost, candidatePath.totalCost, distToGoal
                );
                if(keepOld && path.length > 0 && currentWaypointIndex < path.length){
                    return;
                }
                path.copyFrom(candidatePath);
            }
            if(path.totalCost > 0f){
                committedPathCost = path.totalCost;
            }
            currentWaypointIndex = 0;
        }
    };

    public EnemySquad(
        int id,
        SquadRole role,
        TacticalDomain domain,
        TierBracket tierBracket,
        float stagingCoreX,
        float stagingCoreY,
        float rallyX,
        float rallyY
    ){
        this.id = id;
        this.role = role;
        this.domain = domain;
        this.tierBracket = tierBracket;
        this.stagingCoreX = stagingCoreX;
        this.stagingCoreY = stagingCoreY;
        this.rallyX = rallyX;
        this.rallyY = rallyY;
        this.targetX = rallyX;
        this.targetY = rallyY;
        this.centroidX = rallyX;
        this.centroidY = rallyY;
    }

    /** Returns whether this squad can accept an unassigned unit during assembly. */
    public boolean canAccept(
        TacticalUnitProfile profile,
        SquadRole candidateRole,
        TierBracket candidateBracket,
        SquadBudget budget,
        float unitX,
        float unitY,
        float maxStagingDist
    ){
        if(profile == null || budget == null) return false;
        if(state != SquadState.RALLY) return false;
        if(members.size >= budget.maxUnits) return false;
        if(currentCombatPower >= budget.maxPower && !profile.isSupportEscort) return false;

        float dx = unitX - stagingCoreX;
        float dy = unitY - stagingCoreY;
        if(dx * dx + dy * dy > maxStagingDist * maxStagingDist){
            return false;
        }

        // Allow support escorts (healers/shielders, including flying supports) to join ASSAULT squads
        if(profile.isSupportEscort && role == SquadRole.ASSAULT){
            int maxSupports = Math.max(2, (members.size + 1) / 3);
            if(supportMemberCount < maxSupports){
                return true;
            }
        }

        if(candidateRole != role) return false;
        if(profile.domain != domain) return false;
        return candidateBracket == tierBracket;
    }

    /** Adds a unit to this squad and binds its TacticalUnitAI metadata. */
    public void addMember(Unit unit, TacticalUnitAI ai){
        if(unit == null || ai == null) return;
        if(members.contains(unit, true)) return;

        members.add(unit);
        ai.squadId = id;
        ai.squad = this;

        float power = TacticalStrategyPolicy.computeUnitCombatPower(ai.profile.unitTier);
        currentCombatPower += power;
        if(currentCombatPower > peakCombatPower){
            peakCombatPower = currentCombatPower;
        }
        if(members.size == 1){
            centroidX = unit.x;
            centroidY = unit.y;
        }
    }

    /** Removes a unit from this squad and clears its controller binding. */
    public void removeMember(Unit unit){
        if(unit == null) return;
        members.remove(unit, true);
        if(unit.controller() instanceof TacticalUnitAI){
            TacticalUnitAI ai = (TacticalUnitAI)unit.controller();
            if(ai.squadId == id){
                ai.squadId = -1;
                ai.squad = null;
            }
        }
    }

    /**
     * Prunes dead/invalid/reassigned members, refreshes aggregate combat power, centroid,
     * slowest-member synchronized speed, and progress/stall timers.
     *
     * @return number of living members remaining.
     */
    public int pruneAndRecalculate(float dtSec){
        float sumX = 0f;
        float sumY = 0f;
        float powerSum = 0f;
        float minSpeed = Float.MAX_VALUE;
        float maxRange = 64f;
        int combatCount = 0;
        int supportCount = 0;
        boolean hitAir = false;
        boolean hitGround = false;

        for(int i = members.size - 1; i >= 0; i--){
            Unit u = members.get(i);
            if(u == null || u.dead || !u.isValid() || !(u.controller() instanceof TacticalUnitAI)){
                members.remove(i);
                continue;
            }
            TacticalUnitAI ai = (TacticalUnitAI)u.controller();
            if(ai.squadId != id){
                members.remove(i);
                continue;
            }

            TacticalUnitProfile p = ai.profile;
            sumX += u.x;
            sumY += u.y;
            powerSum += TacticalStrategyPolicy.computeUnitCombatPower(p.unitTier);

            if(p.isSupportEscort){
                supportCount++;
            }else{
                combatCount++;
                if(p.moveSpeed > 0.05f && p.moveSpeed < minSpeed){
                    minSpeed = p.moveSpeed;
                }
            }

            if(p.canHitAir && p.hasWeapons) hitAir = true;
            if(p.canHitGround && p.hasWeapons) hitGround = true;
            if(p.effectiveRange > maxRange) maxRange = p.effectiveRange;
        }

        currentCombatPower = powerSum;
        combatMemberCount = combatCount;
        supportMemberCount = supportCount;
        canHitAir = hitAir;
        canHitGround = hitGround;
        maxMemberRange = maxRange;

        if(members.size > 0){
            float inv = 1f / members.size;
            centroidX = sumX * inv;
            centroidY = sumY * inv;
            if(minSpeed < Float.MAX_VALUE){
                synchronizedSpeed = minSpeed;
            }else{
                // Support-only fallback
                Unit first = members.first();
                synchronizedSpeed = first.type != null ? Math.max(0.25f, first.type.speed) : 0.8f;
            }
        }else{
            synchronizedSpeed = 0f;
            sharedFocusTarget = null;
            return 0;
        }

        if(state == SquadState.RALLY){
            rallyElapsedSec += dtSec;
            stalledSec = 0f;
            if(currentCombatPower > peakCombatPower){
                peakCombatPower = currentCombatPower;
            }
        }else{
            rallyElapsedSec = 0f;
            float gdx = targetX - centroidX;
            float gdy = targetY - centroidY;
            float distToGoal = (float)Math.sqrt(gdx * gdx + gdy * gdy);
            if(distToGoal < lastTargetDist - 24f){
                lastTargetDist = distToGoal;
                stalledSec = 0f;
            }else if(distToGoal > maxMemberRange * 1.15f){
                stalledSec += dtSec;
            }else{
                stalledSec = Math.max(0f, stalledSec - dtSec * 0.5f);
            }
        }

        // Invalidate dead shared focus target
        if(sharedFocusTarget != null){
            if(sharedFocusTarget instanceof Healthc && !((Healthc)sharedFocusTarget).isValid()){
                sharedFocusTarget = null;
            }
        }

        advanceWaypointIfReached();
        return members.size;
    }

    /** Transitions macro state and updates target coordinates cleanly. */
    public void transitionState(SquadState nextState, float goalX, float goalY){
        if(nextState == null) return;
        boolean stateChanged = (this.state != nextState);

        if(stateChanged){
            if(this.state == SquadState.RALLY && nextState != SquadState.RALLY){
                // Lock peak combat power at launch so casualty tracking starts cleanly
                peakCombatPower = Math.max(peakCombatPower, currentCombatPower);
            }
            if(nextState == SquadState.RALLY){
                rallyElapsedSec = 0f;
                peakCombatPower = currentCombatPower;
            }
            if(nextState != SquadState.FOCUSED_PUSH && nextState != SquadState.FLANK_RAID){
                clearCoordination();
                breachCommitmentLocked = false;
                committedPathCost = 0f;
                targetCoreFallbackIndex = 0;
            }
            this.state = nextState;
            stalledSec = 0f;
            lastTargetDist = Float.MAX_VALUE;
            pathDirty = true;
        }

        setGoal(goalX, goalY);
    }

    /** Clears M4 staging-line sync / feint coordination state and unlocks immediate movement. */
    public void clearCoordination(){
        coordMode = CoordMode.NONE;
        coordGroupId = -1;
        holdElapsedSec = 0f;
        holdMaxSec = 0f;
        holdStartPower = 0f;
        arrivedAtStaging = false;
    }

    /** Returns true while this squad is actively holding at its staging line awaiting feint/sync release. */
    public boolean isHoldingForCoordination(){
        return (coordMode == CoordMode.FEINT_HOLD || coordMode == CoordMode.STAGING_SYNC) && arrivedAtStaging;
    }

    /** Returns true while this squad is marching to or holding at a staging line for M4 coordination. */
    public boolean isStagingOrHolding(){
        return coordMode == CoordMode.FEINT_HOLD || coordMode == CoordMode.STAGING_SYNC;
    }

    /** Returns true if the current Layer 2 macro waypoint cuts through a player wall requiring breach. */
    public boolean isCurrentWaypointBreach(){
        return path.length > 0 && currentWaypointIndex < path.length && path.requiresBreach[currentWaypointIndex];
    }

    /** Returns true if this squad's latest macro path could not reach its goal and progress has stalled. */
    public boolean isUnreachableStalled(){
        return path.length > 0 && !path.reachedGoal && stalledSec >= 6f;
    }

    /** Updates squad goal and flags path dirty only when target shifted meaningfully (>= 2 coarse cells). */
    public void setGoal(float goalX, float goalY){
        float dx = goalX - targetX;
        float dy = goalY - targetY;
        if(dx * dx + dy * dy >= 64f * 64f){
            targetX = goalX;
            targetY = goalY;
            breachCommitmentLocked = false;
            committedPathCost = 0f;
            pathDirty = true;
        }
    }

    /** Enqueues a throttled Layer 2 A* request when stale or invalidated. */
    public void submitPathIfDue(TacticalPathSolver solver, float dtSec){
        submitPathIfDue(solver, null, dtSec);
    }

    /** M4-aware throttled Layer 2 A* submission with bait avoidance & breach commitment hysteresis. */
    public void submitPathIfDue(TacticalPathSolver solver, @Nullable TacticalFieldGrid grid, float dtSec){
        if(solver == null || members.size == 0) return;

        pathRefreshCooldownSec -= dtSec;
        if(pathQueued) return;
        if(!pathDirty && pathRefreshCooldownSec > 0f) return;

        float activeGoalX = (coordMode == CoordMode.FEINT_HOLD || coordMode == CoordMode.STAGING_SYNC) ? stagingX : targetX;
        float activeGoalY = (coordMode == CoordMode.FEINT_HOLD || coordMode == CoordMode.STAGING_SYNC) ? stagingY : targetY;

        float dx = activeGoalX - centroidX;
        float dy = activeGoalY - centroidY;
        float distSq = dx * dx + dy * dy;
        float skipRadiusSq = state == SquadState.RALLY
            ? (112f * 112f)
            : (TacticalFieldGrid.CELL_WORLD_SIZE * TacticalFieldGrid.CELL_WORLD_SIZE);
        if(distSq <= skipRadiusSq){
            pathDirty = false;
            pathRefreshCooldownSec = state == SquadState.RALLY ? 3.0f : 2.0f;
            return;
        }

        if(grid != null){
            lastLocalBaitHeat = Math.max(
                grid.getBaitSuspicionAtWorld(centroidX, centroidY),
                grid.getBaitSuspicionAtWorld(getCurrentWaypointX(), getCurrentWaypointY())
            );
        }else{
            lastLocalBaitHeat = 0f;
        }

        boolean steadyRefresh = !pathDirty && path.length > 0 && path.reachedGoal;
        pathQueued = true;
        // Stagger refresh interval: responsive on dirty/incomplete paths (2.4..3.4s), relaxed when steady (3.6..4.8s)
        pathRefreshCooldownSec = steadyRefresh
            ? (3.6f + (id % 5) * 0.30f)
            : (2.4f + (id % 5) * 0.25f);

        boolean useCandidateBuffer = breachCommitmentLocked && path.length > 0 && currentWaypointIndex < path.length;
        TacticalPathResult outBuf = useCandidateBuffer ? candidatePath : path;

        solver.submitRequest(
            id,
            domain,
            centroidX,
            centroidY,
            activeGoalX,
            activeGoalY,
            getActiveThreatWeight(),
            getActiveCasualtyWeight(),
            getActiveBreachWeight(),
            getActiveBaitWeight(),
            TacticalPathSolver.DEFAULT_MAX_EXPANDED_NODES,
            outBuf,
            pathCallback
        );
    }

    /** Advances macro waypoint cursor as the squad centroid clears each coarse waypoint. */
    public void advanceWaypointIfReached(){
        if(path.length <= 0) return;
        float arriveRadiusSq = (TacticalFieldGrid.CELL_WORLD_SIZE * 1.45f) * (TacticalFieldGrid.CELL_WORLD_SIZE * 1.45f);
        while(currentWaypointIndex < path.length - 1){
            float wx = path.worldX[currentWaypointIndex];
            float wy = path.worldY[currentWaypointIndex];
            float dx = wx - centroidX;
            float dy = wy - centroidY;
            if(dx * dx + dy * dy <= arriveRadiusSq){
                currentWaypointIndex++;
            }else{
                break;
            }
        }
    }

    public float getCurrentWaypointX(){
        if(path.length > 0 && currentWaypointIndex < path.length){
            return path.worldX[currentWaypointIndex];
        }
        return (coordMode == CoordMode.FEINT_HOLD || coordMode == CoordMode.STAGING_SYNC) ? stagingX : targetX;
    }

    public float getCurrentWaypointY(){
        if(path.length > 0 && currentWaypointIndex < path.length){
            return path.worldY[currentWaypointIndex];
        }
        return (coordMode == CoordMode.FEINT_HOLD || coordMode == CoordMode.STAGING_SYNC) ? stagingY : targetY;
    }

    public float getActiveThreatWeight(){
        if(state == SquadState.DEFEND_BASE){
            // Defenders rush along safe corridors to intercept attackers without detouring halfway across the map
            return role.threatWeight * 0.45f;
        }
        if(state == SquadState.RETREAT){
            // Retreating squads strongly avoid hostile fire to preserve survivors
            return Math.max(0.30f, role.threatWeight * 1.35f);
        }
        return role.threatWeight;
    }

    public float getActiveCasualtyWeight(){
        if(state == SquadState.DEFEND_BASE){
            return role.casualtyWeight * 0.5f;
        }
        return role.casualtyWeight;
    }

    public float getActiveBreachWeight(){
        return TacticalDoctrinePolicy.computeEffectiveBreachWeight(
            role, activeDoctrine, state, breachCommitmentLocked, lastLocalBaitHeat
        );
    }

    public float getActiveBaitWeight(){
        if(state == SquadState.DEFEND_BASE){
            return 0f;
        }
        return TacticalDoctrinePolicy.getBaitAvoidanceWeight(role);
    }

    /** Merges all living members of {@code other} into this squad and clears {@code other}. */
    public void absorbMembersFrom(EnemySquad other){
        if(other == null || other == this) return;
        for(int i = 0; i < other.members.size; i++){
            Unit u = other.members.get(i);
            if(u != null && !u.dead && u.controller() instanceof TacticalUnitAI){
                addMember(u, (TacticalUnitAI)u.controller());
            }
        }
        other.members.clear();
        other.currentCombatPower = 0f;
        other.sharedFocusTarget = null;
    }

    /** Releases all members and cancels any pending path request. */
    public void disband(@Nullable TacticalPathSolver solver){
        if(solver != null){
            solver.cancelRequest(id);
        }
        pathQueued = false;
        for(int i = 0; i < members.size; i++){
            Unit u = members.get(i);
            if(u != null && u.controller() instanceof TacticalUnitAI){
                TacticalUnitAI ai = (TacticalUnitAI)u.controller();
                if(ai.squadId == id){
                    ai.squadId = -1;
                    ai.squad = null;
                }
            }
        }
        members.clear();
        currentCombatPower = 0f;
        sharedFocusTarget = null;
    }
}
