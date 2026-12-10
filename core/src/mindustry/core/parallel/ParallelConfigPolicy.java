package mindustry.core.parallel;

import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * Pure-Java configuration, worker sizing, deterministic slicing, and auto-fuse
 * policy for the multicore frame scheduler.
 *
 * <p>Zero Arc/Mindustry dependencies so it can be compiled and verified directly
 * under a standalone JVM. Strictly Android minSdk 21 compatible.
 */
public final class ParallelConfigPolicy{

    public static final String SETTING_MODE = "paralleloptmode";

    /** Vanilla single-threaded execution (default). */
    public static final int MODE_OFF = 0;
    /** Balanced multicore acceleration (targets 2 barrier + 1 overlap on 6+ core mobile). */
    public static final int MODE_STANDARD = 1;
    /** High-throughput multicore acceleration (targets 2 barrier + 2 overlap on mobile, 3+2 on desktop). */
    public static final int MODE_AGGRESSIVE = 2;

    /** Consecutive uncaught worker failures before a subsystem is auto-disabled for the session. */
    public static final int AUTO_FUSE_FAILURE_THRESHOLD = 3;

    // ---- Subsystem IDs ----
    public static final int SUBSYSTEM_TEAM_TREES = 0;
    public static final int SUBSYSTEM_COARSE_GRID = 1;
    public static final int SUBSYSTEM_TACTICAL_AI = 2;
    public static final int SUBSYSTEM_GLOBAL_STRATEGY = 3;
    public static final int SUBSYSTEM_TURRET_SOLVER = 4;
    public static final int SUBSYSTEM_BLOCK_CULL = 5;
    public static final int SUBSYSTEM_DRAW_CULL = 6;
    public static final int SUBSYSTEM_LOGIC_SANDBOX = 7;
    public static final int SUBSYSTEM_POWER_GRAPH = 8;
    public static final int SUBSYSTEM_CONVEYOR_INTERIOR = 9;
    public static final int SUBSYSTEM_COUNT = 10;

    // ---- Per-subsystem master switches for device AB profiling & rapid rollback ----
    public static volatile boolean ENABLE_TEAM_TREE_PARALLEL = true;
    public static volatile boolean ENABLE_COARSE_GRID_ASYNC = true;
    public static volatile boolean ENABLE_TACTICAL_AI_ASYNC = true;
    public static volatile boolean ENABLE_GLOBAL_STRATEGY_ASYNC = true;
    public static volatile boolean ENABLE_TURRET_PRESOLVER = true;
    public static volatile boolean ENABLE_BLOCK_QUADTREE_PARALLEL = true;
    public static volatile boolean ENABLE_DRAW_FRUSTUM_CULL_PARALLEL = true;
    public static volatile boolean ENABLE_LOGIC_SANDBOX_PARALLEL = true;
    public static volatile boolean ENABLE_POWER_GRAPH_PARALLEL = true;
    public static volatile boolean ENABLE_CONVEYOR_INTERIOR_PARALLEL = true;

    private ParallelConfigPolicy(){
    }

    public static int clampMode(int mode){
        if(mode <= MODE_OFF) return MODE_OFF;
        if(mode >= MODE_AGGRESSIVE) return MODE_AGGRESSIVE;
        return MODE_STANDARD;
    }

    public static int parseMode(String raw, int fallback){
        int safeFallback = clampMode(fallback);
        if(raw == null) return safeFallback;
        String trimmed = raw.trim();
        if(trimmed.isEmpty()) return safeFallback;
        try{
            return clampMode(Integer.parseInt(trimmed));
        }catch(NumberFormatException ignored){
            return safeFallback;
        }
    }

    public static boolean isEnabled(int mode){
        return clampMode(mode) != MODE_OFF;
    }

    public static String modeLabel(int mode){
        int clamped = clampMode(mode);
        if(clamped == MODE_OFF) return "关闭（原版）";
        if(clamped == MODE_AGGRESSIVE) return "性能（高核）";
        return "标准（平衡）";
    }

    /**
     * Computes background worker count for the short-barrier frame pool.
     * Note: The main thread also executes slice 0 during barrier dispatch, so
     * {@code 1 + barrierWorkers} lanes execute concurrently.
     */
    public static int computeShortBarrierWorkerCount(int availableProcessors, boolean isMobile, int userMode){
        int mode = clampMode(userMode);
        if(mode == MODE_OFF || availableProcessors <= 2){
            return 0;
        }
        if(availableProcessors <= 4){
            return 1;
        }
        if(isMobile){
            // Keep short-barrier workers <= 2 on mobile so main + barrier + overlap stay on big/mid cores.
            return Math.min(2, availableProcessors - 2);
        }
        int maxDesktop = (mode == MODE_AGGRESSIVE) ? 3 : 2;
        return Math.max(1, Math.min(maxDesktop, availableProcessors - 2));
    }

    /**
     * Computes background worker count for the Render-Overlap async pool.
     * Kept separate from the short-barrier pool to eliminate pool-starvation deadlocks.
     */
    public static int computeOverlapWorkerCount(int availableProcessors, boolean isMobile, int userMode){
        int mode = clampMode(userMode);
        if(mode == MODE_OFF || availableProcessors <= 2){
            return 0;
        }
        if(availableProcessors <= 5){
            return 1;
        }
        if(mode == MODE_AGGRESSIVE){
            return 2;
        }
        return 1;
    }

    /**
     * Total dedicated background worker threads across both pools (excluding main thread).
     */
    public static int computeWorkerCount(int availableProcessors, boolean isMobile, int userMode){
        return computeShortBarrierWorkerCount(availableProcessors, isMobile, userMode)
            + computeOverlapWorkerCount(availableProcessors, isMobile, userMode);
    }

    /**
     * Computes the number of slices to partition {@code totalItems} into, ensuring
     * every active slice processes at least {@code minItemsPerSlice} items when possible.
     */
    public static int computeEffectiveSlices(int totalItems, int minItemsPerSlice, int maxSlices){
        if(totalItems <= 0 || maxSlices <= 1){
            return totalItems > 0 ? 1 : 0;
        }
        int safeMin = Math.max(1, minItemsPerSlice);
        int byWork = totalItems / safeMin;
        if(byWork <= 1){
            return 1;
        }
        return Math.min(maxSlices, Math.min(totalItems, byWork));
    }

    /**
     * Deterministic, balanced, zero-allocation partition of {@code [0, totalItems)}
     * into {@code sliceCount} contiguous disjoint ranges.
     *
     * <p>Writes {@code startInclusive} to {@code outBounds[0]} and {@code endExclusive}
     * to {@code outBounds[1]}.
     */
    public static void computeChunkBounds(int totalItems, int sliceCount, int sliceIndex, int[] outBounds){
        if(outBounds == null || outBounds.length < 2){
            throw new IllegalArgumentException("outBounds must have length >= 2");
        }
        if(totalItems <= 0 || sliceCount <= 0 || sliceIndex < 0 || sliceIndex >= sliceCount){
            outBounds[0] = 0;
            outBounds[1] = 0;
            return;
        }
        int base = totalItems / sliceCount;
        int rem = totalItems % sliceCount;
        int start = sliceIndex * base + Math.min(sliceIndex, rem);
        int len = base + (sliceIndex < rem ? 1 : 0);
        outBounds[0] = start;
        outBounds[1] = start + len;
    }

    public static boolean isValidSubsystem(int subsystemId){
        return subsystemId >= 0 && subsystemId < SUBSYSTEM_COUNT;
    }

    public static boolean isSubsystemMasterEnabled(int subsystemId){
        switch(subsystemId){
            case SUBSYSTEM_TEAM_TREES: return ENABLE_TEAM_TREE_PARALLEL;
            case SUBSYSTEM_COARSE_GRID: return ENABLE_COARSE_GRID_ASYNC;
            case SUBSYSTEM_TACTICAL_AI: return ENABLE_TACTICAL_AI_ASYNC;
            case SUBSYSTEM_GLOBAL_STRATEGY: return ENABLE_GLOBAL_STRATEGY_ASYNC;
            case SUBSYSTEM_TURRET_SOLVER: return ENABLE_TURRET_PRESOLVER;
            case SUBSYSTEM_BLOCK_CULL: return ENABLE_BLOCK_QUADTREE_PARALLEL;
            case SUBSYSTEM_DRAW_CULL: return ENABLE_DRAW_FRUSTUM_CULL_PARALLEL;
            case SUBSYSTEM_LOGIC_SANDBOX: return ENABLE_LOGIC_SANDBOX_PARALLEL;
            case SUBSYSTEM_POWER_GRAPH: return ENABLE_POWER_GRAPH_PARALLEL;
            case SUBSYSTEM_CONVEYOR_INTERIOR: return ENABLE_CONVEYOR_INTERIOR_PARALLEL;
            default: return false;
        }
    }

    /**
     * Whether a subsystem is eligible to run in the given user mode.
     * Phase 3 advanced subsystems require {@link #MODE_AGGRESSIVE}.
     */
    public static boolean isSubsystemAllowedInMode(int subsystemId, int userMode){
        int mode = clampMode(userMode);
        if(mode == MODE_OFF || !isSubsystemMasterEnabled(subsystemId)){
            return false;
        }
        if(subsystemId == SUBSYSTEM_LOGIC_SANDBOX
            || subsystemId == SUBSYSTEM_POWER_GRAPH
            || subsystemId == SUBSYSTEM_CONVEYOR_INTERIOR){
            return mode == MODE_AGGRESSIVE;
        }
        return true;
    }

    public static String subsystemName(int subsystemId){
        switch(subsystemId){
            case SUBSYSTEM_TEAM_TREES: return "TeamUnitTrees";
            case SUBSYSTEM_COARSE_GRID: return "CoarsePresenceGrid";
            case SUBSYSTEM_TACTICAL_AI: return "TacticalAI";
            case SUBSYSTEM_GLOBAL_STRATEGY: return "GlobalStrategySolver";
            case SUBSYSTEM_TURRET_SOLVER: return "TurretTargetSolver";
            case SUBSYSTEM_BLOCK_CULL: return "BlockQuadTreeCull";
            case SUBSYSTEM_DRAW_CULL: return "DrawFrustumCull";
            case SUBSYSTEM_LOGIC_SANDBOX: return "LogicSandbox";
            case SUBSYSTEM_POWER_GRAPH: return "PowerGraph";
            case SUBSYSTEM_CONVEYOR_INTERIOR: return "ConveyorInterior";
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
