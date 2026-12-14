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

    // v2 tactical archetype, combat lock, effective-HP attrition, momentum, and support/intercept tracking
    public TacticalArchetype archetype = TacticalArchetype.MAIN_PUSH;
    public boolean combatLocked = false;
    public boolean committingCoreRush = false;
    public float recentKillMomentumSec = 0f;
    public float secondsSinceLastDamage = 99f;
    public float currentEffectiveHp = 0f;
    public float peakEffectiveHp = 0f;
    public int woundedRotatingCount = 0;
    public int assignedRepairSquadId = -1;
    public float interceptTargetX = 0f;
    public float interceptTargetY = 0f;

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

        // Allow same-domain or flying support escorts (healers/shielders) to join frontline/triage squads
        // (never mix ground/naval supports into incompatible terrain domains where they stall against shores/walls)
        if(profile.isSupportEscort && (profile.domain == domain || profile.domain == TacticalDomain.AIR)){
            if(archetype == TacticalArchetype.FIELD_REPAIR){
                return members.size < Math.max(3, Math.min(6, budget.maxUnits));
            }
            if(role == SquadRole.ASSAULT
                || archetype == TacticalArchetype.MAIN_PUSH
                || archetype == TacticalArchetype.DECAPITATE){
                float share = archetype != null ? archetype.supportShareRatio : 0.30f;
                int maxSupports = Math.max(2, Math.round((members.size + 1) * share + 0.5f));
                if(supportMemberCount < maxSupports){
                    return true;
                }
            }
        }

        if(archetype == TacticalArchetype.FIELD_REPAIR && !profile.isSupportEscort){
            return false;
        }
        if(candidateRole != role) return false;
        if(profile.domain != domain) return false;
        return candidateBracket == tierBracket;
    }

    /**
     * One-way hot-reinforcement acceptance: folds nearby newly spawned/unassigned units directly into
     * an active under-strength offensive squad without ever splitting or interrupting its active route.
     */
    public boolean canHotReinforceAccept(
        TacticalUnitProfile profile,
        SquadRole candidateRole,
        TierBracket candidateBracket,
        SquadBudget budget,
        float unitX,
        float unitY
    ){
        if(profile == null || budget == null) return false;
        if(archetype == TacticalArchetype.FIELD_REPAIR){
            return false;
        }
        float share = archetype != null ? archetype.supportShareRatio : 0.30f;
        boolean supportDomainOk = (profile.domain == domain || profile.domain == TacticalDomain.AIR);
        boolean compatibleSupport = profile.isSupportEscort
            && supportDomainOk
            && (role == SquadRole.ASSAULT || archetype == TacticalArchetype.MAIN_PUSH || archetype == TacticalArchetype.DECAPITATE)
            && supportMemberCount < Math.max(2, Math.round((members.size + 1) * share + 0.5f));
        boolean compatibleRole = compatibleSupport || (candidateRole == role && candidateBracket == tierBracket);
        boolean sameDomain = (profile.domain == domain) || (compatibleSupport && profile.domain == TacticalDomain.AIR);
        float dx = unitX - centroidX;
        float dy = unitY - centroidY;
        float dist = (float)Math.sqrt(dx * dx + dy * dy);
        return TacticalStrategyPolicy.canHotReinforceSquad(
            state, sameDomain, compatibleRole, members.size, budget.maxUnits, dist, getEffectiveHpRatio()
        );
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
        float unitEffHp = Math.max(0f, unit.health) + Math.max(0f, unit.shield);
        currentEffectiveHp += unitEffHp;
        if(currentEffectiveHp > peakEffectiveHp){
            peakEffectiveHp = currentEffectiveHp;
        }
        if(ai.profile.isSupportEscort){
            supportMemberCount++;
        }else{
            combatMemberCount++;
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
        float prevPower = currentCombatPower;
        float prevEffHp = currentEffectiveHp;

        float sumX = 0f;
        float sumY = 0f;
        float powerSum = 0f;
        float effHpSum = 0f;
        float minSpeed = Float.MAX_VALUE;
        float maxRange = 64f;
        int combatCount = 0;
        int supportCount = 0;
        int rotatingCount = 0;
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
            effHpSum += Math.max(0f, u.health) + Math.max(0f, u.shield);

            if(p.isSupportEscort){
                supportCount++;
            }else{
                combatCount++;
                if(ai.isWoundedRotating()){
                    rotatingCount++;
                }
                if(p.moveSpeed > 0.05f && p.moveSpeed < minSpeed){
                    minSpeed = p.moveSpeed;
                }
            }

            if(p.canHitAir && p.hasWeapons) hitAir = true;
            if(p.canHitGround && p.hasWeapons) hitGround = true;
            if(p.effectiveRange > maxRange) maxRange = p.effectiveRange;
        }

        currentCombatPower = powerSum;
        currentEffectiveHp = effHpSum;
        combatMemberCount = combatCount;
        supportMemberCount = supportCount;
        woundedRotatingCount = rotatingCount;
        canHitAir = hitAir;
        canHitGround = hitGround;
        maxMemberRange = maxRange;

        if(prevEffHp > 1f && (effHpSum < prevEffHp - 6f || powerSum < prevPower - 0.25f)){
            secondsSinceLastDamage = 0f;
        }else{
            secondsSinceLastDamage = Math.min(60f, secondsSinceLastDamage + dtSec);
        }
        if(recentKillMomentumSec > 0f){
            recentKillMomentumSec = Math.max(0f, recentKillMomentumSec - dtSec);
        }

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
            combatLocked = false;
            return 0;
        }

        float distToGoal = Float.MAX_VALUE;
        if(state == SquadState.RALLY){
            rallyElapsedSec += dtSec;
            stalledSec = 0f;
            if(currentCombatPower > peakCombatPower){
                peakCombatPower = currentCombatPower;
            }
            if(currentEffectiveHp > peakEffectiveHp){
                peakEffectiveHp = currentEffectiveHp;
            }
        }else{
            rallyElapsedSec = 0f;
            float gdx = targetX - centroidX;
            float gdy = targetY - centroidY;
            distToGoal = (float)Math.sqrt(gdx * gdx + gdy * gdy);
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

        // Maintain combat lock: never split or reassign an actively fighting/breaching/intercepting squad
        boolean offensiveOrIntercept = (state == SquadState.FOCUSED_PUSH
            || state == SquadState.FLANK_RAID
            || state == SquadState.INTERCEPT);
        combatLocked = offensiveOrIntercept && (
            secondsSinceLastDamage < 4.5f
            || recentKillMomentumSec > 0f
            || committingCoreRush
            || breachCommitmentLocked
            || sharedFocusTarget != null
            || distToGoal <= Math.max(maxMemberRange * 1.45f, 240f)
        );

        advanceWaypointIfReached();
        return members.size;
    }

    /** Records recent breakthrough kills (destroyed hostile turret/wall/unit) to sustain push momentum. */
    public void recordKillMomentum(float durationSec){
        if(durationSec > recentKillMomentumSec){
            recentKillMomentumSec = Math.min(8f, durationSec);
        }
    }

    /** Marks that a squad member was just damaged/destroyed (refreshes combat lock & disengage timer). */
    public void recordMemberDamaged(){
        secondsSinceLastDamage = 0f;
    }

    /** Returns live effective-HP ratio (0..1) relative to peak effective HP at launch. */
    public float getEffectiveHpRatio(){
        if(peakEffectiveHp <= 1f) return 1f;
        float r = currentEffectiveHp / peakEffectiveHp;
        return r < 0f ? 0f : (r > 1f ? 1f : r);
    }

    /** Returns fraction of living combat members currently executing wounded rotation (0..1). */
    public float getWoundedRotatingRatio(){
        if(combatMemberCount <= 0) return 0f;
        return (float)woundedRotatingCount / (float)combatMemberCount;
    }

    /** Returns true when this squad consists solely of support/healer/shield units. */
    public boolean isPureSupportSquad(){
        return supportMemberCount > 0 && combatMemberCount == 0;
    }

    /** Transitions macro state and updates target coordinates cleanly. */
    public void transitionState(SquadState nextState, float goalX, float goalY){
        if(nextState == null) return;
        boolean stateChanged = (this.state != nextState);

        if(stateChanged){
            if(this.state == SquadState.RALLY && nextState != SquadState.RALLY){
                // Lock peak combat power & effective HP at launch so multi-factor attrition starts cleanly
                peakCombatPower = Math.max(peakCombatPower, currentCombatPower);
                peakEffectiveHp = Math.max(peakEffectiveHp, currentEffectiveHp);
            }
            if(nextState == SquadState.RALLY){
                rallyElapsedSec = 0f;
                peakCombatPower = currentCombatPower;
                peakEffectiveHp = currentEffectiveHp;
                combatLocked = false;
                committingCoreRush = false;
            }
            if(nextState != SquadState.FOCUSED_PUSH && nextState != SquadState.FLANK_RAID){
                clearCoordination();
                breachCommitmentLocked = false;
                committedPathCost = 0f;
                targetCoreFallbackIndex = 0;
            }
            if(nextState != SquadState.FOCUSED_PUSH
                && nextState != SquadState.FLANK_RAID
                && nextState != SquadState.INTERCEPT){
                committingCoreRush = false;
                combatLocked = false;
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
        return TacticalDoctrinePolicy.computeEffectiveThreatWeight(
            role, archetype, activeDoctrine, state, committingCoreRush
        );
    }

    public float getActiveCasualtyWeight(){
        return TacticalDoctrinePolicy.computeEffectiveCasualtyWeight(
            role, activeDoctrine, state, committingCoreRush
        );
    }

    public float getActiveBreachWeight(){
        return TacticalDoctrinePolicy.computeEffectiveBreachWeightV2(
            role, archetype, activeDoctrine, state, breachCommitmentLocked, lastLocalBaitHeat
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
        other.currentEffectiveHp = 0f;
        other.combatMemberCount = 0;
        other.supportMemberCount = 0;
        other.woundedRotatingCount = 0;
        other.combatLocked = false;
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
        currentEffectiveHp = 0f;
        combatMemberCount = 0;
        supportMemberCount = 0;
        woundedRotatingCount = 0;
        combatLocked = false;
        sharedFocusTarget = null;
    }
}
