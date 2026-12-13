package mindustry.core.parallel;

import arc.Events;
import arc.util.Log;
import mindustry.core.parallel.ParallelExecutorEngine.ErrorLogger;
import mindustry.game.EventType.DisposeEvent;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.SaveLoadEvent;
import mindustry.game.EventType.SaveWriteEvent;
import mindustry.game.EventType.WorldLoadBeginEvent;
import mindustry.game.EventType.WorldLoadEvent;

/**
 * Transparent lifecycle facade for the lightweight background overlap pool
 * (serving infrequent heavy work: global strategy simulation and experimental tactical AI).
 */
public final class ParallelFrameScheduler{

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

    private ParallelFrameScheduler(){
    }

    /** Registers lifecycle drain hooks and auto-configures the lightweight background pool once. */
    public static void init(){
        if(eventsInitialized) return;
        eventsInitialized = true;

        engine.configure(Runtime.getRuntime().availableProcessors());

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

    public static boolean isEnabled(){
        return engine.isEnabled();
    }

    public static boolean isSubsystemActive(int subsystemId){
        return engine.isSubsystemRunnable(subsystemId);
    }

    public static int getOverlapWorkerCount(){
        return engine.getOverlapWorkerCount();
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
}
