package mindustry.core.parallel;

import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * Pure-Java configuration and auto-fuse policy for the lightweight background overlap pool.
 *
 * <p>Dedicated strictly to infrequent, heavy non-per-frame background work
 * ({@link #SUBSYSTEM_TACTICAL_AI} and {@link #SUBSYSTEM_GLOBAL_STRATEGY}) with zero
 * per-frame world snapshot overhead. Strictly Android minSdk 21 compatible.
 */
public final class ParallelConfigPolicy{

    /** Consecutive uncaught worker failures before a subsystem is auto-disabled for the session. */
    public static final int AUTO_FUSE_FAILURE_THRESHOLD = 3;

    // ---- Active Background Async Subsystem IDs ----
    public static final int SUBSYSTEM_TACTICAL_AI = 0;
    public static final int SUBSYSTEM_GLOBAL_STRATEGY = 1;
    public static final int SUBSYSTEM_COUNT = 2;

    // ---- Per-subsystem master switches for rapid rollback ----
    public static volatile boolean ENABLE_TACTICAL_AI_ASYNC = true;
    public static volatile boolean ENABLE_GLOBAL_STRATEGY_ASYNC = true;

    private ParallelConfigPolicy(){
    }

    /**
     * Computes background worker count for the lightweight overlap async pool.
     * Uses 0 workers on 1-2 core devices, 1 worker on 3-5 core devices, and 2 workers on 6+ cores.
     */
    public static int computeOverlapWorkerCount(int availableProcessors){
        if(availableProcessors <= 2){
            return 0;
        }
        if(availableProcessors <= 5){
            return 1;
        }
        return 2;
    }

    public static boolean isValidSubsystem(int subsystemId){
        return subsystemId >= 0 && subsystemId < SUBSYSTEM_COUNT;
    }

    public static boolean isSubsystemMasterEnabled(int subsystemId){
        switch(subsystemId){
            case SUBSYSTEM_TACTICAL_AI: return ENABLE_TACTICAL_AI_ASYNC;
            case SUBSYSTEM_GLOBAL_STRATEGY: return ENABLE_GLOBAL_STRATEGY_ASYNC;
            default: return false;
        }
    }

    public static String subsystemName(int subsystemId){
        switch(subsystemId){
            case SUBSYSTEM_TACTICAL_AI: return "TacticalAI";
            case SUBSYSTEM_GLOBAL_STRATEGY: return "GlobalStrategySolver";
            default: return "Unknown(" + subsystemId + ")";
        }
    }

    /**
     * Thread-safe per-subsystem consecutive failure tracker with automatic fuse tripping.
     */
    public static final class SubsystemFuseTracker{
        private final int threshold;
        private final AtomicIntegerArray consecutiveFailures;
        private final AtomicIntegerArray trippedFlags;

        public SubsystemFuseTracker(){
            this(AUTO_FUSE_FAILURE_THRESHOLD);
        }

        public SubsystemFuseTracker(int threshold){
            this.threshold = Math.max(1, threshold);
            this.consecutiveFailures = new AtomicIntegerArray(SUBSYSTEM_COUNT);
            this.trippedFlags = new AtomicIntegerArray(SUBSYSTEM_COUNT);
        }

        public boolean isTripped(int subsystemId){
            if(!isValidSubsystem(subsystemId)) return true;
            return trippedFlags.get(subsystemId) != 0;
        }

        public int getConsecutiveFailures(int subsystemId){
            if(!isValidSubsystem(subsystemId)) return 0;
            return consecutiveFailures.get(subsystemId);
        }

        public void recordSuccess(int subsystemId){
            if(!isValidSubsystem(subsystemId)) return;
            if(consecutiveFailures.get(subsystemId) != 0){
                consecutiveFailures.set(subsystemId, 0);
            }
        }

        /**
         * Records a failure and returns {@code true} if this failure newly tripped the auto-fuse.
         */
        public boolean recordFailure(int subsystemId){
            if(!isValidSubsystem(subsystemId)) return false;
            int failures = consecutiveFailures.incrementAndGet(subsystemId);
            if(failures >= threshold){
                return trippedFlags.compareAndSet(subsystemId, 0, 1);
            }
            return false;
        }

        public void resetAll(){
            for(int i = 0; i < SUBSYSTEM_COUNT; i++){
                consecutiveFailures.set(i, 0);
                trippedFlags.set(i, 0);
            }
        }
    }
}
