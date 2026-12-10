package mindustry.core.parallel;

import arc.Core;
import arc.Events;
import arc.util.Log;
import arc.util.OS;
import mindustry.core.parallel.ParallelExecutorEngine.ErrorLogger;
import mindustry.core.parallel.ParallelExecutorEngine.IntSliceTask;
import mindustry.game.EventType.DisposeEvent;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.SaveLoadEvent;
import mindustry.game.EventType.SaveWriteEvent;
import mindustry.game.EventType.WorldLoadBeginEvent;
import mindustry.game.EventType.WorldLoadEvent;

/**
 * Runtime facade and lifecycle coordinator for the Mindustry multicore frame scheduler.
 *
 * <p>Owns:
 * <ul>
 *   <li>Persisted client-local setting ({@link #SETTING_MODE}, default {@code MODE_OFF}).</li>
 *   <li>Dedicated dual-pool {@link ParallelExecutorEngine} isolated from {@code Vars.mainExecutor}.</li>
 *   <li>Per-lane {@link ThreadScratch} pool.</li>
 *   <li>Mandatory {@link #drainAll()} barriers wired to world load, reset, save, disconnect, and dispose events.</li>
 * </ul>
 */
public final class ParallelFrameScheduler{

    public static final String SETTING_MODE = ParallelConfigPolicy.SETTING_MODE;

    private static final ErrorLogger ARC_LOGGER = new ErrorLogger(){
        @Override
        public void logError(String message, Throwable error){
            if(error != null){
                Log.err(message, error);
            }else{
                Log.err(message);
            }
        }
    };

    private static final ParallelExecutorEngine engine = new ParallelExecutorEngine(ARC_LOGGER);

    private static boolean eventsInitialized = false;
    private static boolean localModeLoaded = false;
    private static int localMode = ParallelConfigPolicy.MODE_OFF;
    private static volatile ThreadScratch[] scratchLanes = new ThreadScratch[]{new ThreadScratch()};

    private ParallelFrameScheduler(){
    }

    /** Registers lifecycle drain hooks and applies persisted user setting (called once from Logic constructor). */
    public static void init(){
        if(eventsInitialized) return;
        eventsInitialized = true;

        engine.registerDrainHook(new Runnable(){
            @Override
            public void run(){
                clearAllScratch();
            }
        });

        reloadModeFromSettings();

        // Drain BEFORE world tiles/entities are wiped or replaced.
        Events.on(WorldLoadBeginEvent.class, e -> drainAll());

        Events.on(WorldLoadEvent.class, e -> {
            drainAll();
            engine.resetAutoFuse();
        });

        Events.on(ResetEvent.class, e -> {
            drainAll();
            engine.resetAutoFuse();
        });

        Events.on(SaveLoadEvent.class, e -> drainAll());
        Events.on(SaveWriteEvent.class, e -> drainAll());
        Events.on(DisposeEvent.class, e -> shutdown());
    }

    public static void reloadModeFromSettings(){
        localModeLoaded = true;
        int loaded = ParallelConfigPolicy.MODE_OFF;
        if(Core.settings != null){
            loaded = ParallelConfigPolicy.clampMode(
                Core.settings.getInt(SETTING_MODE, ParallelConfigPolicy.MODE_OFF)
            );
        }
        localMode = loaded;
        applyEngineConfig(loaded);
    }

    public static int getMode(){
        if(!localModeLoaded){
            reloadModeFromSettings();
        }
        return localMode;
    }

    public static void setMode(int mode){
        int clamped = ParallelConfigPolicy.clampMode(mode);
        if(localModeLoaded && localMode == clamped){
            return;
        }
        localMode = clamped;
        localModeLoaded = true;
        if(Core.settings != null){
            Core.settings.put(SETTING_MODE, clamped);
        }
        applyEngineConfig(clamped);
        if(clamped == ParallelConfigPolicy.MODE_OFF){
            engine.drainAll();
        }
    }

    public static boolean isEnabled(){
        if(!localModeLoaded){
            reloadModeFromSettings();
        }
        return engine.isEnabled();
    }

    public static String modeLabel(int mode){
        return ParallelConfigPolicy.modeLabel(mode);
    }

    public static boolean isSubsystemActive(int subsystemId){
        if(!localModeLoaded){
            reloadModeFromSettings();
        }
        return engine.isSubsystemRunnable(subsystemId);
    }

    public static int getBarrierWorkerCount(){
        return engine.getBarrierWorkerCount();
    }

    public static int getOverlapWorkerCount(){
        return engine.getOverlapWorkerCount();
    }

    public static int getTotalWorkerCount(){
        return engine.getTotalWorkerCount();
    }

    /**
     * Returns the dedicated {@link ThreadScratch} buffer for the currently executing thread
     * using disjoint lane indices (main = 0, barrier = 1..B, overlap = 1+B..B+O).
     */
    public static ThreadScratch currentScratch(){
        return scratch(ParallelExecutorEngine.currentThreadScratchLane());
    }

    /**
     * Returns the dedicated {@link ThreadScratch} buffer for the given lane index.
     */
    public static ThreadScratch scratch(int laneIndex){
        ThreadScratch[] lanes = scratchLanes;
        if(laneIndex >= 0 && laneIndex < lanes.length){
            return lanes[laneIndex];
        }
        return lanes[0];
    }

    public static boolean dispatchAndAwait(
        int subsystemId,
        int taskCount,
        int minItemsPerWorker,
        IntSliceTask task
    ){
        return engine.dispatchAndAwait(subsystemId, taskCount, minItemsPerWorker, task, null);
    }

    public static boolean dispatchAndAwait(
        int subsystemId,
        int taskCount,
        int minItemsPerWorker,
        IntSliceTask task,
        Runnable serialFallback
    ){
        return engine.dispatchAndAwait(subsystemId, taskCount, minItemsPerWorker, task, serialFallback);
    }

    public static boolean submitOverlapTask(int subsystemId, Runnable work){
        return engine.submitOverlapTask(subsystemId, work);
    }

    public static void awaitOverlapWave(){
        engine.awaitOverlapWave();
    }

    public static void drainAll(){
        engine.drainAll();
    }

    public static void registerDrainHook(Runnable hook){
        engine.registerDrainHook(hook);
    }

    /** Called on client disconnect or incoming WorldStream reload before world state mutates. */
    public static void onSessionReset(){
        engine.drainAll();
        engine.resetAutoFuse();
    }

    public static void shutdown(){
        engine.shutdown();
    }

    private static void applyEngineConfig(int mode){
        int procs = Runtime.getRuntime().availableProcessors();
        boolean isMobile = OS.isAndroid || OS.isIos;
        engine.configure(procs, isMobile, mode);
        ensureScratchLanes(engine.getMaxLaneCount());
    }

    private static void ensureScratchLanes(int laneCount){
        int required = Math.max(1, laneCount);
        ThreadScratch[] current = scratchLanes;
        if(current.length >= required) return;

        ThreadScratch[] next = new ThreadScratch[required];
        for(int i = 0; i < current.length; i++){
            next[i] = current[i];
        }
        for(int i = current.length; i < required; i++){
            next[i] = new ThreadScratch();
        }
        scratchLanes = next;
    }

    private static void clearAllScratch(){
        ThreadScratch[] lanes = scratchLanes;
        for(int i = 0; i < lanes.length; i++){
            if(lanes[i] != null){
                lanes[i].clear();
            }
        }
    }
}
