package mindustry.game.strategy;

import arc.struct.*;
import arc.util.*;
import mindustry.core.*;
import mindustry.core.parallel.*;
import mindustry.game.*;
import mindustry.game.coop.*;
import mindustry.game.strategy.core.*;
import mindustry.gen.*;
import mindustry.type.*;
import mindustry.world.*;
import mindustry.world.blocks.campaign.*;
import mindustry.world.blocks.storage.CoreBlock.*;

import java.util.*;

import static mindustry.Vars.*;

/**
 * Bridges Mindustry's Universe / Planet / SectorInfo with the pure-Java
 * StrategySimulationEngine for real-time cross-sector logistics and future
 * strategic troop mobilization.
 */
public class GlobalStrategyManager{
    private final HashMap<String, StrategySimulationEngine> engines = new HashMap<>();
    /** Per-planet isolated shadow-engine runners for Render-Overlap async 1-second network solving. */
    private final HashMap<String, StrategyAsyncSolver> asyncSolvers = new HashMap<>();
    /** Pending planet solves staged during Universe.update() and committed after awaitOverlapWave(). */
    private final ArrayList<PendingPlanetSolve> pendingSolves = new ArrayList<>();
    /** Reusable pool of PendingPlanetSolve records to avoid per-second allocations. */
    private final ArrayList<PendingPlanetSolve> pendingSolvePool = new ArrayList<>();
    /** Scratch list used during commit so pendingSolves is cleared before callbacks run. */
    private final ArrayList<PendingPlanetSolve> commitScratch = new ArrayList<>();
    /** Scratch list of abandoned sector IDs removed during mid-frame commit reconciliation. */
    private final ArrayList<Integer> scratchRemovedSectorIds = new ArrayList<>();
    /** Count of staged solves safely published to the Render-Overlap worker thread. */
    private volatile int dispatchedSolveCount = 0;
    private boolean asyncTaskInFlight = false;
    private boolean committingAsyncSteps = false;
    private boolean parallelHookRegistered = false;
    /** Pre-allocated Render-Overlap worker task (zero per-second lambda allocations). */
    private final Runnable asyncStrategyTask = new Runnable(){
        @Override
        public void run(){
            int count = dispatchedSolveCount;
            for(int i = 0; i < count; i++){
                PendingPlanetSolve ps = pendingSolves.get(i);
                if(ps != null && ps.solver != null){
                    ps.solver.runAsyncStep();
                }
            }
        }
    };
    /**
     * Tracks the last integer item counts pushed by this manager into each background
     * sector's SectorInfo.items, keyed by planetName -> sectorId -> itemName -> intQty.
     * Used to reconcile external mutations (research spending, launch loadouts, legacy pads)
     * instead of overwriting them on the next 1-second tick.
     */
    private final HashMap<String, HashMap<Integer, HashMap<String, Integer>>> lastSyncedStorage = new HashMap<>();
    /** Max background sectors serialized per periodic 10-second save tick to keep main-thread spikes < 5ms. */
    public static final int DEFAULT_FLUSH_BATCH_SIZE = 30;
    /** FIFO-ordered background sectors whose inventory changed since the last disk flush. */
    private final LinkedHashSet<Sector> dirtySectors = new LinkedHashSet<>();
    /** Ordered pluggable cross-sector subsystems (power grid, conveyors, future devices). */
    private final ArrayList<CrossSectorExtension> extensions = new ArrayList<>();
    /** Reusable list of active player-base sectors collected in Pass 1 to avoid re-scanning 272 sectors in Pass 5. */
    private final ArrayList<Sector> scratchBaseSectors = new ArrayList<>();
    /** Cached LandingPad block definitions so foreground demand sync skips non-LandingPad buildings. */
    private @Nullable ArrayList<Block> cachedLandingPadBlocks;
    private final LogisticsPolicy policy;
    private StrategicAIController aiController;

    private static final class PendingPlanetSolve{
        Planet planet;
        StrategySimulationEngine engine;
        StrategyAsyncSolver solver;
        float dtSeconds;
        boolean legacyPads;
        boolean optInternals;
        final ArrayList<Sector> baseSectors = new ArrayList<>();
        /** Background sector item snapshots taken right before async staging to reconcile mid-frame UI spends. */
        final HashMap<Integer, HashMap<String, Integer>> preStepSectorItems = new HashMap<>();
        /** Pooled per-sector item maps to keep 1-second staging zero-GC in steady state. */
        final HashMap<Integer, HashMap<String, Integer>> preStepItemMapPool = new HashMap<>();

        HashMap<String, Integer> acquireSectorItemMap(int sectorId){
            Integer key = Integer.valueOf(sectorId);
            HashMap<String, Integer> map = preStepItemMapPool.get(key);
            if(map == null){
                map = new HashMap<>();
                preStepItemMapPool.put(key, map);
            }else{
                map.clear();
            }
            preStepSectorItems.put(key, map);
            return map;
        }

        void clear(){
            planet = null;
            engine = null;
            solver = null;
            dtSeconds = 0f;
            legacyPads = false;
            optInternals = false;
            baseSectors.clear();
            for(HashMap<String, Integer> map : preStepSectorItems.values()){
                if(map != null) map.clear();
            }
            preStepSectorItems.clear();
        }
    }

    public GlobalStrategyManager(){
        this(new DefaultLogisticsPolicy());
    }

    public GlobalStrategyManager(LogisticsPolicy policy){
        this.policy = policy;
        registerExtension(new CrossSectorPowerExtension());
        registerExtension(new CrossSectorConveyorExtension());
        registerExtension(new CrossSectorTroopExtension());
    }

    /** Registers a pluggable cross-sector extension (deduplicated by extensionId). */
    public void registerExtension(CrossSectorExtension extension){
        if(extension == null) return;
        String id = extension.extensionId();
        for(int i = 0; i < extensions.size(); i++){
            if(extensions.get(i).extensionId().equals(id)){
                extensions.set(i, extension);
                return;
            }
        }
        extensions.add(extension);
    }

    public List<CrossSectorExtension> getExtensions(){
        return Collections.unmodifiableList(extensions);
    }

    /** Invoked by {@link SectorProfileCompiler} so extensions can contribute compiled nodes/metadata. */
    public void notifyCompileSector(Sector sector, SectorInfo info, SectorStrategyProfile profile){
        for(int i = 0; i < extensions.size(); i++){
            extensions.get(i).onCompileSector(sector, info, profile);
        }
    }

    /** Persists ALL background sectors modified by real-time settlement (used on sector switch, save write, or exit). */
    public void flushDirtySectors(){
        // Commit any staged or in-flight Render-Overlap strategy solve before serializing to disk.
        commitCompletedAsyncSteps();
        if(dirtySectors.isEmpty()) return;
        for(Sector sector : dirtySectors){
            if(sector != null && sector.hasBase() && !sector.isBeingPlayed()){
                sector.info.items.checkNegative();
                sector.saveInfo();
            }
        }
        dirtySectors.clear();
    }

    /**
     * Persists up to {@code maxBatchSize} dirty background sectors in fair FIFO order.
     * Remaining dirty sectors stay queued for the next periodic save tick, smoothing out
     * 272-sector late-game JSON serialization without stalling the main thread.
     *
     * @return number of background sectors flushed in this batch.
     */
    public int flushDirtySectorsBatched(int maxBatchSize){
        if(dirtySectors.isEmpty() || maxBatchSize <= 0) return 0;
        int flushed = 0;
        Iterator<Sector> it = dirtySectors.iterator();
        while(it.hasNext() && flushed < maxBatchSize){
            Sector sector = it.next();
            it.remove();
            if(sector != null && sector.hasBase() && !sector.isBeingPlayed()){
                sector.info.items.checkNegative();
                sector.saveInfo();
                flushed++;
            }
        }
        return flushed;
    }

    public int getDirtySectorCount(){
        return dirtySectors.size();
    }

    public void setAIController(StrategicAIController controller){
        commitCompletedAsyncSteps();
        this.aiController = controller;
        for(StrategySimulationEngine engine : engines.values()){
            engine.setAIController(controller);
        }
    }

    public StrategySimulationEngine getEngine(Planet planet){
        StrategySimulationEngine engine = engines.get(planet.name);
        if(engine == null){
            engine = new StrategySimulationEngine(policy);
            engine.setAIController(aiController);
            engines.put(planet.name, engine);
        }
        return engine;
    }

    private StrategyAsyncSolver getAsyncSolver(Planet planet){
        StrategyAsyncSolver solver = asyncSolvers.get(planet.name);
        if(solver == null){
            solver = new StrategyAsyncSolver();
            asyncSolvers.put(planet.name, solver);
        }
        return solver;
    }

    private void ensureParallelHookRegistered(){
        if(!parallelHookRegistered){
            parallelHookRegistered = true;
            ParallelFrameScheduler.registerDrainHook(new Runnable(){
                @Override
                public void run(){
                    onParallelDrain();
                }
            });
        }
    }

    private boolean shouldUseAsyncStrategy(){
        return aiController == null
            && ParallelFrameScheduler.isSubsystemActive(ParallelConfigPolicy.SUBSYSTEM_GLOBAL_STRATEGY)
            && ParallelFrameScheduler.getOverlapWorkerCount() > 0;
    }

    private boolean hasPendingSolveFor(Planet planet){
        for(int i = 0; i < pendingSolves.size(); i++){
            PendingPlanetSolve ps = pendingSolves.get(i);
            if(ps != null && ps.planet == planet){
                return true;
            }
        }
        return false;
    }

    private PendingPlanetSolve acquirePendingSolve(){
        int n = pendingSolvePool.size();
        if(n > 0){
            return pendingSolvePool.remove(n - 1);
        }
        return new PendingPlanetSolve();
    }

    private void recyclePendingSolve(PendingPlanetSolve ps){
        if(ps == null) return;
        ps.clear();
        pendingSolvePool.add(ps);
    }

    /**
     * Dispatches any staged 1-second strategy solves onto the Render-Overlap background worker
     * immediately after {@code Logic.update()} finishes.
     */
    public void dispatchRenderOverlapTasks(){
        if(pendingSolves.isEmpty() || asyncTaskInFlight) return;

        if(!shouldUseAsyncStrategy()){
            commitCompletedAsyncSteps();
            return;
        }

        dispatchedSolveCount = pendingSolves.size();
        asyncTaskInFlight = true;
        boolean submitted = ParallelFrameScheduler.submitOverlapTask(
            ParallelConfigPolicy.SUBSYSTEM_GLOBAL_STRATEGY,
            asyncStrategyTask
        );
        if(!submitted){
            asyncTaskInFlight = false;
            dispatchedSolveCount = 0;
            commitCompletedAsyncSteps();
        }
    }

    /**
     * Main-thread commit barrier called after {@code ParallelFrameScheduler.awaitOverlapWave()}
     * (and before any full save/flush or lifecycle drain). Applies solved shadow-engine state back
     * into the live engine, reconciles any mid-frame UI/research item spends, runs post-step
     * cross-sector extensions, and pushes updated counts/rates to {@code SectorInfo}.
     */
    public void commitCompletedAsyncSteps(){
        if(committingAsyncSteps || pendingSolves.isEmpty()) return;

        if(asyncTaskInFlight){
            ParallelFrameScheduler.awaitOverlapWave();
            asyncTaskInFlight = false;
            dispatchedSolveCount = 0;
        }

        committingAsyncSteps = true;
        try{
            commitScratch.clear();
            for(int i = 0; i < pendingSolves.size(); i++){
                commitScratch.add(pendingSolves.get(i));
            }
            pendingSolves.clear();

            if(state == null || content == null || (net != null && net.isConnectedClient())){
                return;
            }

            long nowMs = Time.millis();
            boolean isHost = net != null && net.server();

            for(int i = 0; i < commitScratch.size(); i++){
                PendingPlanetSolve ps = commitScratch.get(i);
                commitScratch.set(i, null);
                if(ps == null) continue;
                try{
                    if(ps.planet != null && ps.engine != null && ps.solver != null){
                        boolean committed = ps.solver.commitAsyncStep(ps.engine);
                        if(committed){
                            reconcileMidFrameSectorStates(ps.planet, ps.engine, nowMs, isHost);
                            reconcileMidFrameExternalChanges(ps.planet, ps.engine, ps.preStepSectorItems, nowMs, isHost);
                            Iterable<Sector> pushSectors = ps.optInternals ? ps.baseSectors : ps.planet.sectors;
                            finishPostStepAndPush(
                                ps.planet,
                                ps.engine,
                                ps.dtSeconds,
                                nowMs,
                                isHost,
                                ps.legacyPads,
                                pushSectors
                            );
                        }
                    }
                }finally{
                    recyclePendingSolve(ps);
                }
            }
        }finally{
            // Guarantee any remaining staged solves (on early return or exception) are reset & recycled.
            for(int i = 0; i < commitScratch.size(); i++){
                PendingPlanetSolve remaining = commitScratch.get(i);
                if(remaining != null){
                    if(remaining.solver != null){
                        remaining.solver.reset();
                    }
                    recyclePendingSolve(remaining);
                }
            }
            commitScratch.clear();
            committingAsyncSteps = false;
        }
    }

    /** Lifecycle drain hook invoked after {@link ParallelFrameScheduler#drainAll()} awaits overlap workers. */
    private void onParallelDrain(){
        asyncTaskInFlight = false;
        dispatchedSolveCount = 0;
        commitCompletedAsyncSteps();
    }

    /**
     * Advances real-time global logistics for the given planet by dtSeconds.
     * Typically called once per second from Universe.update().
     */
    public void update(Planet planet, float dtSeconds){
        if(planet == null || Float.isNaN(dtSeconds) || Float.isInfinite(dtSeconds) || dtSeconds <= 0f) return;

        ensureParallelHookRegistered();
        if(asyncTaskInFlight || hasPendingSolveFor(planet)){
            commitCompletedAsyncSteps();
        }

        StrategySimulationEngine engine = getEngine(planet);
        HashMap<Integer, HashMap<String, Integer>> planetLastSynced = getPlanetLastSynced(planet.name);
        boolean legacyPads = planet.campaignRules.legacyLaunchPads;
        RemoteSectorBridge remoteBridge = MultiSectorCoordinator.get().strategyBridge;
        long nowMs = Time.millis();
        boolean isHost = net != null && net.server();
        boolean optInternals = StateOptimizer.shouldOptimizeGlobalSyncInternals();
        if(optInternals){
            scratchBaseSectors.clear();
        }

        // 1. Sync sector profiles, reconcile external storage changes, and build active routes
        for(Sector sector : planet.sectors){
            boolean hasBase = sector.hasBase();
            boolean hasEnemyBase = sector.hasEnemyBase();
            if(!hasBase && !hasEnemyBase){
                boolean needsCleanup = !optInternals
                    || engine.sectors.containsKey(sector.id)
                    || planetLastSynced.containsKey(sector.id)
                    || (sector.info.strategyProfile != null && sector.info.strategyProfile.hasBase);
                if(needsCleanup){
                    // Clean up abandoned or destroyed sectors so they never persist as ghost producers
                    engine.removeSector(sector.id);
                    planetLastSynced.remove(sector.id);
                    if(sector.info.strategyProfile != null){
                        sector.info.strategyProfile.hasBase = false;
                    }
                }
                continue;
            }
            if(optInternals && hasBase){
                scratchBaseSectors.add(sector);
            }

            SectorStrategyProfile profile = ensureProfile(sector);
            boolean localForeground = sector.isBeingPlayed();
            boolean remoteForeground = !localForeground && isHost && remoteBridge.isRemoteForegroundActive(planet.name, sector.id, nowMs);
            profile.hasBase = sector.hasBase();
            profile.enemyBase = sector.hasEnemyBase();
            profile.underAttack = sector.isAttacked();
            profile.foregroundActive = localForeground || remoteForeground;
            profile.storageCapacity = sector.info.storageCapacity;
            profile.defaultDestinationSectorId = sector.info.destination != null ? sector.info.destination.id : -1;
            profile.requireExplicitImportDemand = false;
            profile.foregroundExportRates.clear();
            profile.clearExternalStepChannels();

            if(localForeground){
                // Foreground sector runs natively; sync live storage from active core (including zeroes)
                planetLastSynced.remove(sector.id);
                CoreBuild core = state.rules.defaultTeam != null ? state.rules.defaultTeam.core() : null;
                if(core != null){
                    profile.storageCapacity = core.storageCapacity;
                    for(Item item : content.items()){
                        profile.setStored(item.name, core.items.get(item));
                    }
                }else{
                    for(Item item : content.items()){
                        profile.setStored(item.name, sector.info.items.get(item));
                    }
                }

                if(!legacyPads){
                    // In v8 LandingPad mode:
                    // - Outgoing foreground exports come from physical LaunchPad stats (sector.info.export)
                    // - Incoming foreground imports are gated by active physical LandingPads
                    sector.info.export.each((item, stat) -> {
                        if(stat != null && stat.mean > 1e-4f){
                            profile.foregroundExportRates.put(item.name, stat.mean);
                        }
                    });
                    profile.requireExplicitImportDemand = true;
                    syncForegroundLandingPadDemands(profile);
                }
                // In legacyLaunchPads mode: vanilla LaunchPad calls destsec.addItems() directly on launch
                // (absorbed by external delta reconciliation below), so foregroundExportRates stays empty.
            }else if(remoteForeground){
                // V2: Sector is actively simulated by a detached guest; project guest's live telemetry.
                planetLastSynced.remove(sector.id);
                remoteBridge.applyRemoteProfile(profile, planet.name, sector.id, nowMs);
            }else if(sector.hasBase()){
                // Reconcile any external changes to sector.info.items (tech tree, launch loadout, legacy pads)
                HashMap<String, Integer> prevSynced = planetLastSynced.get(sector.id);
                for(Item item : content.items()){
                    int actual = sector.info.items.get(item);
                    int expected;
                    if(prevSynced != null){
                        Integer prevVal = prevSynced.get(item.name);
                        expected = prevVal != null ? prevVal : 0;
                    }else{
                        expected = Math.max(0, Math.min(profile.storageCapacity, Math.round(profile.getStored(item.name))));
                    }
                    int externalDelta = actual - expected;
                    if(externalDelta != 0){
                        profile.addStored(item.name, externalDelta);
                    }
                }
            }else{
                planetLastSynced.remove(sector.id);
            }

            engine.putSector(profile);

            // Sync default route from SectorInfo.destination (or remote destination override)
            engine.clearRoutesFrom(sector.id);
            int destId = profile.defaultDestinationSectorId;
            Sector destSector = (destId >= 0 && destId < planet.sectors.size) ? planet.sectors.get(destId) : sector.info.destination;
            if(sector.hasBase() && destSector != null && destSector != sector && destSector.planet == planet){
                if(profile.foregroundActive){
                    if((!legacyPads || remoteForeground) && !profile.foregroundExportRates.isEmpty()){
                        float fgCap = 0f;
                        for(float v : profile.foregroundExportRates.values()) fgCap += v;
                        if(fgCap > 1e-4f){
                            engine.addRoute(new LogisticsRoute(sector.id, destSector.id, "*", fgCap));
                        }
                    }
                }else{
                    // Default to 0f so sectors without LaunchPads never receive phantom export capacity
                    Float capObj = profile.exportCapacities.get("*");
                    float cap = capObj != null ? capObj : 0f;
                    if(cap > 1e-4f){
                        engine.addRoute(new LogisticsRoute(sector.id, destSector.id, "*", cap));
                    }
                }
            }
        }

        // 2. Pre-step cross-sector extensions (inter-sector power grid, background conveyor receiver drain, external demands)
        for(int i = 0; i < extensions.size(); i++){
            extensions.get(i).beforeStrategyStep(planet, engine, dtSeconds);
        }

        // 3. Stage isolated shadow-engine solve for Render-Overlap when multicore strategy is enabled
        if(shouldUseAsyncStrategy()){
            StrategyAsyncSolver solver = getAsyncSolver(planet);
            if(solver.prepareAsyncStep(engine, dtSeconds)){
                PendingPlanetSolve ps = acquirePendingSolve();
                ps.planet = planet;
                ps.engine = engine;
                ps.solver = solver;
                ps.dtSeconds = dtSeconds;
                ps.legacyPads = legacyPads;
                ps.optInternals = optInternals;
                if(optInternals){
                    for(int i = 0; i < scratchBaseSectors.size(); i++){
                        ps.baseSectors.add(scratchBaseSectors.get(i));
                    }
                }
                capturePreStepSectorItems(ps, planet, optInternals ? ps.baseSectors : planet.sectors, remoteBridge, nowMs, isHost);
                pendingSolves.add(ps);
                return;
            }
        }

        // 3b. Synchronous fallback path: step engine immediately on main thread
        engine.step(dtSeconds);

        // 4 & 5. Post-step extensions + push solved inventory & rates back into SectorInfo
        Iterable<Sector> pushSectors = optInternals ? scratchBaseSectors : planet.sectors;
        finishPostStepAndPush(planet, engine, dtSeconds, nowMs, isHost, legacyPads, pushSectors);
    }

    private HashMap<Integer, HashMap<String, Integer>> getPlanetLastSynced(String planetName){
        HashMap<Integer, HashMap<String, Integer>> planetLastSynced = lastSyncedStorage.get(planetName);
        if(planetLastSynced == null){
            planetLastSynced = new HashMap<>();
            lastSyncedStorage.put(planetName, planetLastSynced);
        }
        return planetLastSynced;
    }

    private void capturePreStepSectorItems(
        PendingPlanetSolve ps,
        Planet planet,
        Iterable<Sector> sectors,
        RemoteSectorBridge remoteBridge,
        long nowMs,
        boolean isHost
    ){
        if(content == null) return;
        for(Sector sector : sectors){
            if(sector == null || !sector.hasBase() || sector.isBeingPlayed()) continue;
            if(isHost && remoteBridge.isRemoteForegroundActive(planet.name, sector.id, nowMs)) continue;

            HashMap<String, Integer> snapshot = ps.acquireSectorItemMap(sector.id);
            for(Item item : content.items()){
                int qty = sector.info.items.get(item);
                if(qty != 0){
                    snapshot.put(item.name, Integer.valueOf(qty));
                }
            }
        }
    }

    /**
     * Synchronizes live sector liveness/attack/foreground flags after async shadow commit and
     * before Pass 4 extensions run, so any background sector abandoned or attacked during the
     * previous frame's UI/Render window is immediately pruned or frozen.
     */
    private void reconcileMidFrameSectorStates(
        Planet planet,
        StrategySimulationEngine engine,
        long nowMs,
        boolean isHost
    ){
        if(planet == null || engine == null || engine.sectors.isEmpty()) return;
        HashMap<Integer, HashMap<String, Integer>> planetLastSynced = getPlanetLastSynced(planet.name);
        RemoteSectorBridge remoteBridge = MultiSectorCoordinator.get().strategyBridge;
        scratchRemovedSectorIds.clear();

        for(Map.Entry<Integer, SectorStrategyProfile> entry : engine.sectors.entrySet()){
            Integer idObj = entry.getKey();
            SectorStrategyProfile profile = entry.getValue();
            if(idObj == null || profile == null) continue;
            int sectorId = idObj.intValue();
            if(sectorId < 0 || sectorId >= planet.sectors.size){
                scratchRemovedSectorIds.add(idObj);
                continue;
            }
            Sector sector = planet.sectors.get(sectorId);
            if(sector == null || (!sector.hasBase() && !sector.hasEnemyBase())){
                scratchRemovedSectorIds.add(idObj);
                planetLastSynced.remove(idObj);
                profile.hasBase = false;
                profile.enemyBase = false;
                if(sector != null){
                    dirtySectors.remove(sector);
                    if(sector.info != null && sector.info.strategyProfile != null){
                        sector.info.strategyProfile.hasBase = false;
                    }
                }
                continue;
            }

            boolean localForeground = sector.isBeingPlayed();
            boolean remoteForeground = !localForeground && isHost && remoteBridge.isRemoteForegroundActive(planet.name, sector.id, nowMs);
            profile.hasBase = sector.hasBase();
            profile.enemyBase = sector.hasEnemyBase();
            profile.underAttack = sector.isAttacked();
            profile.foregroundActive = localForeground || remoteForeground;
        }

        for(int i = 0; i < scratchRemovedSectorIds.size(); i++){
            engine.removeSector(scratchRemovedSectorIds.get(i).intValue());
        }
        scratchRemovedSectorIds.clear();
    }

    private void reconcileMidFrameExternalChanges(
        Planet planet,
        StrategySimulationEngine engine,
        HashMap<Integer, HashMap<String, Integer>> preStepSectorItems,
        long nowMs,
        boolean isHost
    ){
        if(preStepSectorItems == null || preStepSectorItems.isEmpty() || content == null) return;
        RemoteSectorBridge remoteBridge = MultiSectorCoordinator.get().strategyBridge;
        for(Map.Entry<Integer, HashMap<String, Integer>> entry : preStepSectorItems.entrySet()){
            Integer idObj = entry.getKey();
            HashMap<String, Integer> preItems = entry.getValue();
            if(idObj == null || preItems == null) continue;
            int sectorId = idObj.intValue();
            if(sectorId < 0 || sectorId >= planet.sectors.size) continue;

            Sector sector = planet.sectors.get(sectorId);
            if(sector == null || !sector.hasBase() || sector.isBeingPlayed()) continue;
            if(isHost && remoteBridge.isRemoteForegroundActive(planet.name, sector.id, nowMs)) continue;

            SectorStrategyProfile profile = engine.sectors.get(idObj);
            if(profile == null) continue;

            for(Item item : content.items()){
                int currentInfoQty = sector.info.items.get(item);
                Integer preObj = preItems.get(item.name);
                int preQty = preObj != null ? preObj.intValue() : 0;
                int midFrameDelta = currentInfoQty - preQty;
                if(midFrameDelta != 0){
                    profile.addStored(item.name, midFrameDelta);
                }
            }
        }
    }

    private void finishPostStepAndPush(
        Planet planet,
        StrategySimulationEngine engine,
        float dtSeconds,
        long nowMs,
        boolean isHost,
        boolean legacyPads,
        Iterable<Sector> pushSectors
    ){
        HashMap<Integer, HashMap<String, Integer>> planetLastSynced = getPlanetLastSynced(planet.name);
        RemoteSectorBridge remoteBridge = MultiSectorCoordinator.get().strategyBridge;

        // 4. Post-step cross-sector extensions (background conveyor sender refill + power/freeze-aware transfer)
        for(int i = 0; i < extensions.size(); i++){
            extensions.get(i).afterStrategyStep(planet, engine, dtSeconds);
        }

        // 5. Push solved inventory & rates back into Mindustry SectorInfo (and foreground core / detached guests)
        Sector foregroundSector = null;
        for(Sector sector : pushSectors){
            if(!sector.hasBase()) continue;

            SectorStrategyProfile profile = engine.sectors.get(sector.id);
            if(profile == null) continue;

            if(sector.isBeingPlayed()){
                foregroundSector = sector;
                if(legacyPads){
                    flushForegroundDeliveries(profile);
                }else{
                    profile.foregroundPendingDelivery.clear();
                }
                continue;
            }

            if(isHost && remoteBridge.isRemoteForegroundActive(planet.name, sector.id, nowMs)){
                flushRemoteForegroundDeliveries(remoteBridge, planet.name, sector.id, profile);
                // Keep host's SectorInfo item & rate displays roughly in sync for PlanetDialog UI
                for(Item item : content.items()){
                    int qty = Math.max(0, Math.min(profile.storageCapacity, Math.round(profile.getStored(item.name))));
                    sector.info.items.set(item, qty);
                }
                syncRatesToExportStat(profile.solvedExportRates, sector.info.export);
                syncRatesToExportStat(profile.solvedImportRates, sector.info.imports);
                continue;
            }

            // Update core items from float accumulator and snapshot pushed integers
            HashMap<String, Integer> syncedMap = planetLastSynced.get(sector.id);
            if(syncedMap == null){
                syncedMap = new HashMap<>();
                planetLastSynced.put(sector.id, syncedMap);
            }
            syncedMap.clear();
            boolean inventoryChanged = false;
            for(Item item : content.items()){
                int prevQty = sector.info.items.get(item);
                int qty = Math.max(0, Math.min(sector.info.storageCapacity, Math.round(profile.getStored(item.name))));
                if(qty != prevQty){
                    sector.info.items.set(item, qty);
                    inventoryChanged = true;
                }
                if(qty > 0){
                    syncedMap.put(item.name, qty);
                }
            }
            if(inventoryChanged){
                dirtySectors.add(sector);
            }

            // Mirror solved rates into SectorInfo so PlanetDialog HUD and LandingPads show live numbers
            syncRatesToExportStat(profile.solvedNetRates, sector.info.production);
            syncRatesToExportStat(profile.solvedGrossProduction, sector.info.rawProduction);
            syncRatesToExportStat(profile.solvedExportRates, sector.info.export);
            syncRatesToExportStat(profile.solvedImportRates, sector.info.imports);
        }

        // Immediately refresh foreground LandingPad import rate cache so background export changes take effect now
        if(foregroundSector != null && !legacyPads){
            foregroundSector.info.refreshImportRates(planet);
        }

        // Push queued cross-sector logistics deliveries to detached guests
        if(isHost){
            MultiSectorCoordinator.get().flushRemoteLogisticsDeliveries();
        }
    }

    private void syncForegroundLandingPadDemands(SectorStrategyProfile profile){
        profile.importDemands.clear();
        if(state.rules.defaultTeam == null) return;

        if(StateOptimizer.shouldOptimizeGlobalSyncInternals()){
            ArrayList<Block> padBlocks = getLandingPadBlocks();
            var buildingTypes = state.rules.defaultTeam.data().buildingTypes;
            for(int p = 0; p < padBlocks.size(); p++){
                Seq<Building> pads = buildingTypes.get(padBlocks.get(p));
                if(pads == null || pads.isEmpty()) continue;
                for(int i = 0; i < pads.size; i++){
                    Building build = pads.get(i);
                    if(build == null || !build.enabled) continue;
                    if(build instanceof LandingPad.LandingPadBuild landingBuild && build.block instanceof LandingPad pad){
                        if(landingBuild.config != null){
                            float cycleTicks = Math.max(1f, pad.cooldownTime + pad.arrivalDuration);
                            float demand = (60f / cycleTicks) * pad.itemCapacity;
                            Float prevDemand = profile.importDemands.get(landingBuild.config.name);
                            profile.importDemands.put(
                                landingBuild.config.name,
                                (prevDemand != null ? prevDemand : 0f) + demand
                            );
                        }
                    }
                }
            }
            return;
        }

        for(Building build : state.rules.defaultTeam.data().buildings){
            if(build == null || !build.enabled) continue;
            if(build instanceof LandingPad.LandingPadBuild landingBuild && build.block instanceof LandingPad pad){
                if(landingBuild.config != null){
                    float cycleTicks = Math.max(1f, pad.cooldownTime + pad.arrivalDuration);
                    float demand = (60f / cycleTicks) * pad.itemCapacity;
                    Float prevDemand = profile.importDemands.get(landingBuild.config.name);
                    profile.importDemands.put(
                        landingBuild.config.name,
                        (prevDemand != null ? prevDemand : 0f) + demand
                    );
                }
            }
        }
    }

    private ArrayList<Block> getLandingPadBlocks(){
        if(cachedLandingPadBlocks == null){
            ArrayList<Block> list = new ArrayList<>();
            if(content != null && content.blocks() != null && !content.blocks().isEmpty()){
                for(Block block : content.blocks()){
                    if(block instanceof LandingPad){
                        list.add(block);
                    }
                }
                cachedLandingPadBlocks = list;
            }
            return list;
        }
        return cachedLandingPadBlocks;
    }

    private void flushForegroundDeliveries(SectorStrategyProfile profile){
        if(profile.foregroundPendingDelivery.isEmpty()) return;
        CoreBuild core = state.rules.defaultTeam != null ? state.rules.defaultTeam.core() : null;
        if(core == null) return;

        Iterator<Map.Entry<String, Float>> it = profile.foregroundPendingDelivery.entrySet().iterator();
        while(it.hasNext()){
            Map.Entry<String, Float> entry = it.next();
            float pending = entry.getValue();
            int whole = (int)Math.floor(pending);
            if(whole <= 0) continue;

            Item item = content.item(entry.getKey());
            if(item == null){
                it.remove();
                continue;
            }
            int room = Math.max(0, core.storageCapacity - core.items.get(item));
            int toAdd = Math.min(whole, room);
            if(toAdd > 0){
                core.items.add(item, toAdd);
            }
            float remainder = pending - whole;
            if(remainder <= 1e-5f){
                it.remove();
            }else{
                entry.setValue(remainder);
            }
        }
    }

    private void flushRemoteForegroundDeliveries(RemoteSectorBridge bridge, String planetName, int sectorId, SectorStrategyProfile profile){
        if(profile.foregroundPendingDelivery.isEmpty()) return;
        Iterator<Map.Entry<String, Float>> it = profile.foregroundPendingDelivery.entrySet().iterator();
        while(it.hasNext()){
            Map.Entry<String, Float> entry = it.next();
            float pending = entry.getValue();
            int whole = (int)Math.floor(pending);
            if(whole <= 0) continue;

            bridge.queueDelivery(planetName, sectorId, entry.getKey(), whole);
            float remainder = pending - whole;
            if(remainder <= 1e-5f){
                it.remove();
            }else{
                entry.setValue(remainder);
            }
        }
    }

    private SectorStrategyProfile ensureProfile(Sector sector){
        SectorStrategyProfile profile = sector.info.strategyProfile;
        if(profile == null){
            profile = new SectorStrategyProfile(sector.id);
            profile.hasBase = sector.hasBase();
            profile.enemyBase = sector.hasEnemyBase();
            profile.storageCapacity = sector.info.storageCapacity;
            final SectorStrategyProfile created = profile;
            sector.info.items.each((item, amount) -> created.setStored(item.name, amount));

            // Bootstrap legacy sectors that have not been re-visited yet using vanilla mean rates
            ProductionNode legacyNode = new ProductionNode("legacy-bootstrap");
            boolean hasLegacy = false;
            for(Item item : content.items()){
                SectorInfo.ExportStat stat = sector.info.production.get(item);
                if(stat != null && stat.mean > 0.01f){
                    legacyNode.addOutput(item.name, stat.mean);
                    hasLegacy = true;
                }
            }
            if(hasLegacy){
                profile.nodes.add(legacyNode);
            }

            // Preserve recorded launch pad export throughput for legacy unvisited sectors (0 if none)
            float legacyExportTotal = 0f;
            for(Item item : content.items()){
                SectorInfo.ExportStat expStat = sector.info.export.get(item);
                if(expStat != null && expStat.mean > 0.01f){
                    legacyExportTotal += expStat.mean;
                }
            }
            profile.exportCapacities.put("*", legacyExportTotal);

            for(Sector near : sector.near()){
                profile.adjacentSectorIds.add(near.id);
            }
            sector.info.strategyProfile = profile;
        }
        return profile;
    }

    private void syncRatesToExportStat(Map<String, Float> source, arc.struct.ObjectMap<Item, SectorInfo.ExportStat> target){
        // Clear stale entries that are no longer present in the solved rates
        target.each((item, stat) -> {
            if(!source.containsKey(item.name)){
                stat.mean = 0f;
                stat.counter = 0f;
            }
        });
        for(Map.Entry<String, Float> entry : source.entrySet()){
            Item item = content.item(entry.getKey());
            if(item != null){
                target.get(item, SectorInfo.ExportStat::new).mean = entry.getValue();
            }
        }
    }
}
