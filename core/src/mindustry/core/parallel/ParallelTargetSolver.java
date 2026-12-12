package mindustry.core.parallel;

import arc.Events;
import arc.util.Nullable;
import arc.util.Time;
import mindustry.entities.UnitSorts;
import mindustry.entities.Units.Sortf;
import mindustry.entities.bullet.BulletType;
import mindustry.game.EventType.BlockBuildBeginEvent;
import mindustry.game.EventType.BlockBuildEndEvent;
import mindustry.game.EventType.BlockDestroyEvent;
import mindustry.game.EventType.BuildDamageEvent;
import mindustry.game.EventType.BuildTeamChangeEvent;
import mindustry.game.EventType.TileChangeEvent;
import mindustry.game.Team;
import mindustry.game.Teams.TeamData;
import mindustry.gen.Building;
import mindustry.gen.Posc;
import mindustry.gen.TimedKillc;
import mindustry.gen.Unit;
import mindustry.world.blocks.defense.turrets.ContinuousLiquidTurret;
import mindustry.world.blocks.defense.turrets.ContinuousTurret;
import mindustry.world.blocks.defense.turrets.ItemTurret;
import mindustry.world.blocks.defense.turrets.LaserTurret;
import mindustry.world.blocks.defense.turrets.PayloadAmmoTurret;
import mindustry.world.blocks.defense.turrets.PowerTurret;
import mindustry.world.blocks.defense.turrets.Turret;
import mindustry.world.blocks.units.RepairTurret;

import java.util.Arrays;

import static mindustry.Vars.state;
import static mindustry.Vars.world;

/**
 * Runtime Render-Overlap coordinator for Phase 6 (green-bar turret & repair-turret batch
 * pre-targeting).
 *
 * <p>Lifecycle per frame:
 * <ol>
 *   <li>End of {@code Logic.update()}: {@link #dispatchRenderOverlapTasks(ParallelWorldSnapshot)}
 *       scans the captured building snapshot via bitmask, registers due whitelisted turrets and
 *       repair turrets into {@link ParallelTargetSolverCore}, and submits the spatial-hash batch
 *       solve onto the Render-Overlap worker pool.</li>
 *   <li>Start of next frame (after {@code awaitOverlapWave()}): {@link #commitCompletedTasks()}
 *       writes resolved targets into each building's transient cache tagged with the upcoming
 *       {@code state.updateId + 1}.</li>
 *   <li>During {@code Groups.build.update()}: each turret/repair turret validates the pre-solved
 *       candidate in O(1) (ammo identity, tier invariants, alive, team, range, fog, filters,
 *       monotonic spawn/mutation epochs) and adopts it directly, or seamlessly falls back to
 *       vanilla targeting on any mismatch or boundary case.</li>
 * </ol>
 */
public final class ParallelTargetSolver{

    private static final float MIN_LOOKAHEAD_TICKS = 3.1f;
    private static final float MAX_LOOKAHEAD_TICKS = 4.5f;
    private static final float REPAIR_SEARCH_INTERVAL = 20f;
    private static final long RECENT_DAMAGE_WINDOW_TICKS = 180L;

    private static final ParallelTargetSolverCore core = new ParallelTargetSolverCore();

    // Parallel main-thread-only BulletType table matching query indices (never read by workers).
    private static BulletType[] queryAmmo = new BulletType[128];
    private static int highWaterQueryAmmo = 0;

    private static boolean initialized = false;
    private static boolean waveInFlight = false;
    private static int submittedSlices = 0;
    private static volatile boolean slice0Done = false;

    private static ParallelWorldSnapshot activeSnapshot = null;
    private static long stagedSnapshotUpdateId = -1L;
    private static int stagedUnitSpawnEpoch = 0;
    private static int stagedBuildingEpoch = 0;
    private static int stagedBuildingDamageEpoch = 0;

    // Monotonic main-thread epochs invalidating negative caches & lower-tier pre-solved results.
    private static int unitSpawnEpoch = 0;
    private static int buildingMutationEpoch = 0;
    private static int buildingDamageEpoch = 0;
    private static long lastDamageUpdateId = -1000L;

    private static final Runnable singleWaveTask = new Runnable(){
        @Override
        public void run(){
            ParallelWorldSnapshot snap = activeSnapshot;
            if(snap == null) return;
            core.buildSpatialIndex(snap.data);
            core.solveAll();
            slice0Done = true;
        }
    };

    private ParallelTargetSolver(){
    }

    /** Registers drain hook and mutation-epoch listeners once from {@code Logic} constructor. */
    public static void init(){
        if(initialized) return;
        initialized = true;

        ParallelFrameScheduler.registerDrainHook(new Runnable(){
            @Override
            public void run(){
                clearAll();
            }
        });

        Events.on(BlockBuildBeginEvent.class, e -> buildingMutationEpoch++);
        Events.on(BlockBuildEndEvent.class, e -> buildingMutationEpoch++);
        Events.on(BlockDestroyEvent.class, e -> buildingMutationEpoch++);
        Events.on(BuildTeamChangeEvent.class, e -> buildingMutationEpoch++);
        Events.on(TileChangeEvent.class, e -> buildingMutationEpoch++);
        Events.on(BuildDamageEvent.class, e -> {
            buildingDamageEpoch++;
            if(state != null){
                lastDamageUpdateId = state.updateId;
            }
        });
    }

    /** Called on the main thread from {@code UnitComp.add()} whenever a living unit enters the world. */
    public static void notifyUnitAdded(){
        unitSpawnEpoch++;
    }

    public static boolean wantsSnapshot(){
        if(!ParallelFrameScheduler.isSubsystemActive(ParallelConfigPolicy.SUBSYSTEM_TURRET_SOLVER)
            || ParallelFrameScheduler.getOverlapWorkerCount() <= 0
            || state == null
            || !state.isGame()
            || state.isPaused()
            || state.isEditor()
            || world == null
            || world.isInvalidMap()){
            return false;
        }
        return hasCombatOrRecentDamage();
    }

    private static boolean hasCombatOrRecentDamage(){
        boolean hasRecentDamage = lastDamageUpdateId >= 0L
            && state.updateId >= lastDamageUpdateId
            && (state.updateId - lastDamageUpdateId) <= RECENT_DAMAGE_WINDOW_TICKS;
        if(hasRecentDamage){
            return ParallelTargetSolverCore.shouldRequestSnapshot(0, true);
        }

        if(state.teams == null) return false;
        boolean coreCapture = state.rules != null && state.rules.coreCapture;
        var teams = state.teams.present.size > 0 ? state.teams.present : state.teams.getActive();
        int combatTeams = 0;
        for(int i = 0, n = teams.size; i < n; i++){
            TeamData td = teams.get(i);
            if(td == null || td.team == null) continue;
            if(td.team == Team.derelict){
                if(coreCapture && td.buildings != null && !td.buildings.isEmpty()){
                    combatTeams++;
                }
                continue;
            }
            boolean hasUnits = td.units != null && !td.units.isEmpty();
            boolean hasBuilds = td.buildings != null && !td.buildings.isEmpty();
            if(hasUnits || hasBuilds){
                combatTeams++;
                if(combatTeams >= 2){
                    break;
                }
            }
        }
        return ParallelTargetSolverCore.shouldRequestSnapshot(combatTeams, false);
    }

    /**
     * Exact vanilla class whitelist so Java Mods subclassing {@code TurretBuild} with custom
     * {@code findEnemy()} / {@code findTarget()} / {@code canHeal()} overrides always run live.
     */
    private static boolean isWhitelistedTurretBuildClass(Building b){
        Class<?> cls = b.getClass();
        return cls == ItemTurret.ItemTurretBuild.class
            || cls == PowerTurret.PowerTurretBuild.class
            || cls == LaserTurret.LaserTurretBuild.class
            || cls == ContinuousTurret.ContinuousTurretBuild.class
            || cls == ContinuousLiquidTurret.ContinuousLiquidTurretBuild.class
            || cls == PayloadAmmoTurret.PayloadTurretBuild.class
            || cls == Turret.TurretBuild.class;
    }

    /**
     * Collects whitelisted turrets & repair turrets due to search on the next tick and dispatches
     * their batch solve onto the Render-Overlap pool.
     */
    public static void dispatchRenderOverlapTasks(ParallelWorldSnapshot snapshot){
        if(waveInFlight || snapshot == null || !wantsSnapshot()) return;

        ParallelWorldSnapshotData data = snapshot.data;
        if(!data.hasUnits || !data.hasBuildings || data.buildingCount <= 0) return;

        core.beginQueries();

        Building[] bRefs = snapshot.buildingRefs;
        byte[] bFlags = data.buildingFlags;
        int bCount = data.buildingCount;
        float now = Time.time;
        float delta = Time.delta;
        float lookahead = (Float.isNaN(delta) || Float.isInfinite(delta))
            ? MIN_LOOKAHEAD_TICKS
            : Math.max(MIN_LOOKAHEAD_TICKS, Math.min(MAX_LOOKAHEAD_TICKS, delta * 1.25f));
        float lookaheadTime = now + lookahead;
        byte interestMask = (byte)(ParallelWorldSnapshotData.FLAG_BUILD_TURRET
            | ParallelWorldSnapshotData.FLAG_BUILD_REPAIR_TURRET);

        for(int i = 0; i < bCount; i++){
            byte bf = bFlags[i];
            if((bf & interestMask) == 0) continue;

            Building b = bRefs[i];
            if(b == null || b.dead() || !b.enabled || b.team == null) continue;

            if((bf & ParallelWorldSnapshotData.FLAG_BUILD_TURRET) != 0 && isWhitelistedTurretBuildClass(b)){
                Turret.TurretBuild tb = (Turret.TurretBuild)b;
                float nextTime = tb.getParallelNextSearchTime();
                float curInterval = tb.getParallelSearchInterval();
                if(nextTime <= now + curInterval + 1f && lookaheadTime < nextTime) continue;
                if(!tb.canUseParallelTargeting()) continue;
                if(tb.team == Team.derelict) continue;

                BulletType ammo = tb.peekAmmo();
                if(ammo == null) continue;
                Turret block = (Turret)tb.block;
                Sortf sortFn = ammo.unitSort != UnitSorts.closest ? ammo.unitSort : block.unitSort;
                byte sortCode = encodeSort(sortFn);
                if(sortCode < 0) continue;

                byte qFlags = 0;
                if(block.targetAir) qFlags |= ParallelTargetSolverCore.QFLAG_TARGET_AIR;
                if(block.targetGround) qFlags |= ParallelTargetSolverCore.QFLAG_TARGET_GROUND;
                if(block.targetBlocks && ammo.targetBlocks) qFlags |= ParallelTargetSolverCore.QFLAG_TARGET_BLOCKS;
                if(block.targetUnderBlocks) qFlags |= ParallelTargetSolverCore.QFLAG_TARGET_UNDER_BLOCKS;
                // Vanilla Turret.findEnemy: air-only turrets (targetAir && !targetGround) always target flying missiles
                if(ammo.targetMissiles || (block.targetAir && !block.targetGround)){
                    qFlags |= ParallelTargetSolverCore.QFLAG_TARGET_MISSILES;
                }
                if(tb.canHealTarget()) qFlags |= ParallelTargetSolverCore.QFLAG_CAN_HEAL;

                int qIdx = core.addQuery(
                    i,
                    tb.id,
                    tb.team.id,
                    tb.x,
                    tb.y,
                    tb.range(),
                    tb.trackingRange(),
                    ParallelTargetSolverCore.QUERY_TURRET,
                    sortCode,
                    qFlags
                );
                setQueryAmmo(qIdx, ammo);
            }else if((bf & ParallelWorldSnapshotData.FLAG_BUILD_REPAIR_TURRET) != 0
                && b.getClass() == RepairTurret.RepairPointBuild.class){

                RepairTurret.RepairPointBuild rb = (RepairTurret.RepairPointBuild)b;
                float nextTime = rb.getParallelNextSearchTime();
                if(nextTime <= now + REPAIR_SEARCH_INTERVAL + 1f && lookaheadTime < nextTime) continue;

                int qIdx = core.addQuery(
                    i,
                    rb.id,
                    rb.team.id,
                    rb.x,
                    rb.y,
                    rb.range(),
                    rb.range(),
                    ParallelTargetSolverCore.QUERY_REPAIR_UNIT,
                    ParallelTargetSolverCore.SORT_CLOSEST,
                    (byte)0
                );
                setQueryAmmo(qIdx, null);
            }
        }

        int totalQueries = core.queryCount;
        if(totalQueries <= 0){
            clearQueryAmmo();
            return;
        }

        activeSnapshot = snapshot;
        stagedSnapshotUpdateId = data.updateId;
        stagedUnitSpawnEpoch = unitSpawnEpoch;
        stagedBuildingEpoch = buildingMutationEpoch;
        stagedBuildingDamageEpoch = buildingDamageEpoch;
        slice0Done = false;

        // Always execute spatial index construction + batch solve on the background overlap worker
        // so the GL main thread never pays spatial-hash build cost during stateUpdate.
        boolean ok = ParallelFrameScheduler.submitOverlapTask(
            ParallelConfigPolicy.SUBSYSTEM_TURRET_SOLVER,
            singleWaveTask
        );
        if(ok){
            submittedSlices = 1;
            waveInFlight = true;
        }else{
            activeSnapshot = null;
            core.beginQueries();
            clearQueryAmmo();
        }
    }

    private static void setQueryAmmo(int qIdx, @Nullable BulletType ammo){
        if(qIdx >= queryAmmo.length){
            queryAmmo = Arrays.copyOf(queryAmmo, Math.max(qIdx + 1, queryAmmo.length * 2));
        }
        queryAmmo[qIdx] = ammo;
        if(qIdx + 1 > highWaterQueryAmmo){
            highWaterQueryAmmo = qIdx + 1;
        }
    }

    private static void clearQueryAmmo(){
        if(highWaterQueryAmmo > 0){
            Arrays.fill(queryAmmo, 0, highWaterQueryAmmo, null);
            highWaterQueryAmmo = 0;
        }
    }

    /**
     * Commits completed Render-Overlap pre-solved targets onto each building's transient cache.
     * Must be called on the main thread strictly after {@link ParallelFrameScheduler#awaitOverlapWave()}.
     */
    public static void commitCompletedTasks(){
        if(!waveInFlight) return;
        waveInFlight = false;

        ParallelWorldSnapshot snap = activeSnapshot;
        activeSnapshot = null;

        boolean completed = (submittedSlices == 1 && slice0Done);
        submittedSlices = 0;

        if(!completed || snap == null || state == null || !state.isGame() || state.isPaused() || state.isEditor()){
            core.beginQueries();
            clearQueryAmmo();
            return;
        }

        // Snapshot was captured at end of updateId N; Groups.build.update() runs on updateId N + 1.
        long targetUpdateId = stagedSnapshotUpdateId + 1L;
        int snapUnitEpoch = stagedUnitSpawnEpoch;
        int snapBuildEpoch = stagedBuildingEpoch;
        int snapBuildDamageEpoch = stagedBuildingDamageEpoch;

        Building[] bRefs = snap.buildingRefs;
        Unit[] uRefs = snap.unitRefs;
        int bCap = snap.data.buildingCount;
        int uCap = snap.data.unitCount;

        int qCount = core.queryCount;
        for(int q = 0; q < qCount; q++){
            byte rKind = core.resultKind[q];
            if(rKind == ParallelTargetSolverCore.RESULT_UNCERTAIN) continue;

            int selfIdx = core.querySelfBuildingIndex[q];
            if(selfIdx < 0 || selfIdx >= bCap) continue;
            Building self = bRefs[selfIdx];
            if(self == null || self.dead() || self.id != core.querySelfEntityId[q]) continue;

            Posc resolved = null;
            boolean emptySafe = false;
            if(rKind == ParallelTargetSolverCore.RESULT_UNIT){
                int uIdx = core.resultIndex[q];
                if(uIdx < 0 || uIdx >= uCap) continue;
                Unit u = uRefs[uIdx];
                if(u == null || u.dead() || u.id != core.resultEntityId[q]) continue;
                resolved = u;
            }else if(rKind == ParallelTargetSolverCore.RESULT_BUILDING){
                int targetBIdx = core.resultIndex[q];
                if(targetBIdx < 0 || targetBIdx >= bCap) continue;
                Building tb = bRefs[targetBIdx];
                if(tb == null || tb.dead() || tb.id != core.resultEntityId[q]) continue;
                resolved = tb;
            }else if(rKind == ParallelTargetSolverCore.RESULT_EMPTY_SAFE){
                emptySafe = true;
            }else{
                continue;
            }

            if(core.queryKind[q] == ParallelTargetSolverCore.QUERY_TURRET && isWhitelistedTurretBuildClass(self)){
                BulletType ammo = q < queryAmmo.length ? queryAmmo[q] : null;
                if(ammo == null) continue;
                ((Turret.TurretBuild)self).setParallelPreSolvedTarget(
                    targetUpdateId,
                    resolved,
                    core.resultTier[q],
                    emptySafe,
                    ammo,
                    snapUnitEpoch,
                    snapBuildEpoch,
                    snapBuildDamageEpoch
                );
            }else if(core.queryKind[q] == ParallelTargetSolverCore.QUERY_REPAIR_UNIT
                && self.getClass() == RepairTurret.RepairPointBuild.class){
                Unit uResolved = (resolved instanceof Unit) ? (Unit)resolved : null;
                ((RepairTurret.RepairPointBuild)self).setParallelPreSolvedTarget(
                    targetUpdateId, uResolved, emptySafe, snapUnitEpoch
                );
            }
        }

        core.beginQueries();
        clearQueryAmmo();
    }

    /** O(1) check whether a {@code RESULT_EMPTY_SAFE} negative cache is still guaranteed valid. */
    public static boolean isNegativeCacheSafe(
        int snapUnitEpoch,
        int snapBuildEpoch,
        boolean checkBuildDamage,
        int snapBuildDamageEpoch
    ){
        if(unitSpawnEpoch != snapUnitEpoch) return false;
        if(buildingMutationEpoch != snapBuildEpoch) return false;
        if(checkBuildDamage && buildingDamageEpoch != snapBuildDamageEpoch) return false;
        return true;
    }

    /** O(1) check whether no new units entered the world since snapshot capture. */
    public static boolean isUnitNegativeCacheSafe(int snapUnitEpoch){
        return unitSpawnEpoch == snapUnitEpoch;
    }

    /**
     * O(1) main-thread verification of a pre-solved turret candidate before adopting it.
     * Enforces ammo identity, priority-tier invariants (preventing priority inversion), alive/team
     * checks, fog-of-war visibility, exact range bounds, and filter compliance.
     */
    public static boolean isTurretCandidateValid(
        Turret.TurretBuild turret,
        @Nullable Posc candidate,
        byte tier,
        @Nullable BulletType snapAmmo,
        int snapUnitEpoch,
        int snapBuildEpoch,
        float range,
        float trackRange
    ){
        if(turret == null || candidate == null || snapAmmo == null) return false;
        BulletType ammo = turret.peekAmmo();
        if(ammo != snapAmmo) return false;
        if(!turret.hasDefaultTargetFilters()) return false;

        Turret block = (Turret)turret.block;
        Team team = turret.team;
        if(team == null || team == Team.derelict) return false;

        if(candidate instanceof Unit){
            if(tier != ParallelTargetSolverCore.TIER_PRIMARY_UNIT
                && tier != ParallelTargetSolverCore.TIER_TRACKING_UNIT){
                return false;
            }
            float allowedRange;
            if(tier == ParallelTargetSolverCore.TIER_PRIMARY_UNIT){
                allowedRange = range;
            }else{
                // Tracking-range unit must not shadow any newly spawned unit or newly built enemy block in primary range.
                if(unitSpawnEpoch != snapUnitEpoch || buildingMutationEpoch != snapBuildEpoch) return false;
                allowedRange = trackRange;
            }

            Unit u = (Unit)candidate;
            if(u.dead() || !u.isValid() || u.team == null || u.team == team || u.team == Team.derelict){
                return false;
            }
            if(!u.targetable(team) || u.inFogTo(team)) return false;
            boolean grounded = u.isGrounded();
            if(grounded && !block.targetGround) return false;
            if(!grounded && !block.targetAir) return false;
            boolean airOnly = block.targetAir && !block.targetGround;
            if(!airOnly && !ammo.targetMissiles && (u instanceof TimedKillc)) return false;
            if(!u.within(turret.x, turret.y, allowedRange + u.hitSize / 2f)) return false;
            return block.unitFilter.get(u);
        }

        if(candidate instanceof Building){
            Building b = (Building)candidate;
            if(b.dead() || !b.isValid() || b.team == null || b.block == null) return false;
            float bdst = b.dst(turret.x, turret.y) - b.hitSize() / 2f;

            if(tier == ParallelTargetSolverCore.TIER_ALLY_HEAL){
                // Ally healing must not shadow any newly spawned enemy unit or newly placed enemy building.
                if(unitSpawnEpoch != snapUnitEpoch || buildingMutationEpoch != snapBuildEpoch) return false;
                return b.team == team
                    && turret.canHealTarget()
                    && b != turret
                    && b.damaged()
                    && b.block.targetable
                    && bdst < range;
            }

            if(tier != ParallelTargetSolverCore.TIER_PRIMARY_BUILDING
                && tier != ParallelTargetSolverCore.TIER_TRACKING_BUILDING){
                return false;
            }
            if(b.team == team) return false;
            if(!block.targetGround || !block.targetBlocks || !ammo.targetBlocks) return false;
            if(b.team == Team.derelict && (state == null || state.rules == null || !state.rules.coreCapture)){
                return false;
            }
            // Any enemy building target loses to a newly spawned enemy unit; tracking-range also loses to new buildings in primary range.
            if(unitSpawnEpoch != snapUnitEpoch) return false;
            if(tier == ParallelTargetSolverCore.TIER_TRACKING_BUILDING && buildingMutationEpoch != snapBuildEpoch){
                return false;
            }
            float allowedRange = (tier == ParallelTargetSolverCore.TIER_PRIMARY_BUILDING) ? range : trackRange;
            if(!b.block.targetable || !b.isDiscovered(team)) return false;
            if(!(bdst < allowedRange)) return false;
            return block.buildingFilter.get(b);
        }

        return false;
    }

    /** Encodes a vanilla {@link UnitSorts} comparator to a pure-Java sort code, or {@code -1} if custom/unsupported. */
    public static byte encodeSort(@Nullable Sortf sort){
        if(sort == null || sort == UnitSorts.closest) return ParallelTargetSolverCore.SORT_CLOSEST;
        if(sort == UnitSorts.farthest) return ParallelTargetSolverCore.SORT_FARTHEST;
        if(sort == UnitSorts.strongest) return ParallelTargetSolverCore.SORT_STRONGEST;
        if(sort == UnitSorts.weakest) return ParallelTargetSolverCore.SORT_WEAKEST;
        if(sort == UnitSorts.mostArmor) return ParallelTargetSolverCore.SORT_MOST_ARMOR;
        if(sort == UnitSorts.leastArmor) return ParallelTargetSolverCore.SORT_LEAST_ARMOR;
        if(sort == UnitSorts.mostShield) return ParallelTargetSolverCore.SORT_MOST_SHIELD;
        if(sort == UnitSorts.leastShield) return ParallelTargetSolverCore.SORT_LEAST_SHIELD;
        return -1;
    }

    /** Invoked on main thread inside {@link ParallelFrameScheduler#drainAll()} barrier. */
    public static void clearAll(){
        waveInFlight = false;
        submittedSlices = 0;
        slice0Done = false;
        activeSnapshot = null;
        stagedSnapshotUpdateId = -1L;
        stagedUnitSpawnEpoch = 0;
        stagedBuildingEpoch = 0;
        stagedBuildingDamageEpoch = 0;
        lastDamageUpdateId = -1000L;
        unitSpawnEpoch++;
        buildingMutationEpoch++;
        buildingDamageEpoch++;
        core.reset();
        clearQueryAmmo();
        if(queryAmmo.length > 4096){
            queryAmmo = new BulletType[128];
        }
    }
}
