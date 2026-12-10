package mindustry.core.parallel;

import mindustry.core.parallel.ParallelConfigPolicy.SubsystemFuseTracker;

import java.util.ArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-Java bounded dual-pool frame parallel executor engine.
 *
 * <p>Architecture:
 * <ul>
 *   <li>Dedicated short-barrier pool ({@link #dispatchAndAwait}) where the calling
 *       main thread executes worker lane 0 and background threads run lanes {@code 1..N}.</li>
 *   <li>Dedicated Render-Overlap async pool ({@link #submitOverlapTask} /
 *       {@link #awaitOverlapWave}) isolated from the short-barrier pool to eliminate
 *       pool-starvation deadlocks.</li>
 *   <li>Disjoint per-thread scratch lane indices assigned on {@link ParallelWorkerThread}:
 *       {@code 0} = main thread, {@code 1..barrierWorkers} = barrier pool,
 *       {@code 1 + barrierWorkers .. barrierWorkers + overlapWorkers} = overlap pool.</li>
 *   <li>Zero per-frame object allocations in steady state (reusable runnable slots,
 *       volatile fast-path await, and monitor barriers; strictly Android minSdk 21 compatible).</li>
 *   <li>Automatic uncaught exception capture with 3-strike per-subsystem auto-fuse
 *       and safe single-threaded fallback.</li>
 * </ul>
 */
public final class ParallelExecutorEngine{

    /** Functional task interface for short-barrier parallel slices. */
    public interface IntSliceTask{
        void run(int workerIndex, int startInclusive, int endExclusive);
    }

    /** Pluggable error sink so core engine stays decoupled from Arc Log. */
    public interface ErrorLogger{
        void logError(String message, Throwable error);
    }

    /**
     * Worker thread carrying a fixed, collision-free scratch lane index so barrier and
     * overlap threads never share a {@code ThreadScratch} instance.
     */
    public static final class ParallelWorkerThread extends Thread{
        public final int scratchLaneIndex;

        public ParallelWorkerThread(Runnable target, String name, int scratchLaneIndex){
            super(target, name);
            this.scratchLaneIndex = scratchLaneIndex;
        }
    }

    private static final int OVERLAP_SLOT_CAPACITY = 32;

    private final SubsystemFuseTracker fuseTracker = new SubsystemFuseTracker();
    private final Object lifecycleLock = new Object();
    private final Object barrierMonitor = new Object();
    private final Object overlapMonitor = new Object();
    private final ArrayList<Runnable> drainHooks = new ArrayList<Runnable>();
    private final int[] chunkBoundsScratch = new int[2];

    private volatile ErrorLogger errorLogger;
    private volatile int mode = ParallelConfigPolicy.MODE_OFF;
    private volatile int barrierWorkerCount = 0;
    private volatile int overlapWorkerCount = 0;
    private volatile boolean draining = false;
    private volatile boolean disposed = false;

    private volatile ThreadPoolExecutor barrierPool;
    private volatile ThreadPoolExecutor overlapPool;
    private volatile BarrierSlot[] barrierSlots = new BarrierSlot[0];

    private final OverlapSlot[] overlapSlots = new OverlapSlot[OVERLAP_SLOT_CAPACITY];

    // Guarded by barrierMonitor.
    private boolean inBarrierDispatch = false;
    private volatile int activeBarrierTasks = 0;
    private final AtomicReference<Throwable> barrierError = new AtomicReference<Throwable>(null);

    // Guarded by overlapMonitor; volatile read enables lock-free zero-cost await when idle.
    private volatile int activeOverlapTasks = 0;

    public ParallelExecutorEngine(ErrorLogger errorLogger){
        this.errorLogger = errorLogger;
        for(int i = 0; i < OVERLAP_SLOT_CAPACITY; i++){
            overlapSlots[i] = new OverlapSlot();
        }
    }

    public void setErrorLogger(ErrorLogger logger){
        this.errorLogger = logger;
    }

    /**
     * Returns the guaranteed exclusive scratch lane index for the currently executing thread:
     * {@code 0} for the main/caller thread, {@code 1..barrierWorkers} for short-barrier workers,
     * and {@code 1+barrierWorkers .. barrierWorkers+overlapWorkers} for Render-Overlap workers.
     */
    public static int currentThreadScratchLane(){
        Thread current = Thread.currentThread();
        if(current instanceof ParallelWorkerThread){
            return ((ParallelWorkerThread)current).scratchLaneIndex;
        }
        return 0;
    }

    /**
     * Reconfigures thread pools according to device cores, platform, and user mode.
     * Always drains both barrier and overlap tasks before resizing or shutting down pools.
     */
    public void configure(int availableProcessors, boolean isMobile, int userMode){
        int clampedMode = ParallelConfigPolicy.clampMode(userMode);
        int targetBarrier = ParallelConfigPolicy.computeShortBarrierWorkerCount(availableProcessors, isMobile, clampedMode);
        int targetOverlap = ParallelConfigPolicy.computeOverlapWorkerCount(availableProcessors, isMobile, clampedMode);
        configureExplicit(clampedMode, targetBarrier, targetOverlap);
    }

    /**
     * Explicit worker configuration entry point (also useful for deterministic unit tests).
     */
    public void configureExplicit(int userMode, int targetBarrierWorkers, int targetOverlapWorkers){
        int clampedMode = ParallelConfigPolicy.clampMode(userMode);
        int safeBarrier = clampedMode == ParallelConfigPolicy.MODE_OFF ? 0 : Math.max(0, targetBarrierWorkers);
        int safeOverlap = clampedMode == ParallelConfigPolicy.MODE_OFF ? 0 : Math.max(0, targetOverlapWorkers);

        synchronized(lifecycleLock){
            disposed = false;
            mode = clampedMode;

            if(safeBarrier == barrierWorkerCount && safeOverlap == overlapWorkerCount
                && (safeBarrier == 0 || barrierPool != null)
                && (safeOverlap == 0 || overlapPool != null)){
                return;
            }

            // Block new submissions and wait for both barrier & overlap tasks before changing pools.
            draining = true;
            try{
                awaitBarrierIdleInternal();
                awaitOverlapWaveInternal();
                shutdownPoolQuietly(barrierPool);
                shutdownPoolQuietly(overlapPool);
                barrierPool = null;
                overlapPool = null;

                barrierWorkerCount = safeBarrier;
                overlapWorkerCount = safeOverlap;

                if(safeBarrier > 0){
                    BarrierSlot[] newSlots = new BarrierSlot[safeBarrier];
                    for(int i = 0; i < safeBarrier; i++){
                        newSlots[i] = new BarrierSlot();
                    }
                    barrierSlots = newSlots;
                    barrierPool = createBoundedPool("mindustry-parallel-barrier-", safeBarrier, 1);
                }else{
                    barrierSlots = new BarrierSlot[0];
                }

                if(safeOverlap > 0){
                    overlapPool = createBoundedPool("mindustry-parallel-overlap-", safeOverlap, 1 + safeBarrier);
                }
            }finally{
                draining = false;
            }
        }
    }

    public int getMode(){
        return mode;
    }

    public boolean isEnabled(){
        return !disposed && mode != ParallelConfigPolicy.MODE_OFF
            && (barrierWorkerCount > 0 || overlapWorkerCount > 0);
    }

    public int getBarrierWorkerCount(){
        return barrierWorkerCount;
    }

    public int getOverlapWorkerCount(){
        return overlapWorkerCount;
    }

    public int getTotalWorkerCount(){
        return barrierWorkerCount + overlapWorkerCount;
    }

    /**
     * Total disjoint scratch lanes required:
     * main thread (1) + short-barrier workers + Render-Overlap workers.
     */
    public int getMaxLaneCount(){
        return 1 + barrierWorkerCount + overlapWorkerCount;
    }

    public boolean isSubsystemRunnable(int subsystemId){
        return !disposed
            && !draining
            && ParallelConfigPolicy.isSubsystemAllowedInMode(subsystemId, mode)
            && !fuseTracker.isTripped(subsystemId);
    }

    public boolean isSubsystemTripped(int subsystemId){
        return fuseTracker.isTripped(subsystemId);
    }

    public int getConsecutiveFailures(int subsystemId){
        return fuseTracker.getConsecutiveFailures(subsystemId);
    }

    public void resetAutoFuse(){
        fuseTracker.resetAll();
    }

    public void registerDrainHook(Runnable hook){
        if(hook == null) return;
        synchronized(lifecycleLock){
            if(!drainHooks.contains(hook)){
                drainHooks.add(hook);
            }
        }
    }

    /**
     * Dispatches a short-barrier parallel slice task across main thread (lane 0) and
     * background barrier workers (lanes 1..N), waiting until all lanes finish.
     *
     * @return {@code true} if the task completed without worker failures (either inline or parallel),
     *         {@code false} if a worker threw an exception and was caught (fallback already executed if provided).
     */
    public boolean dispatchAndAwait(
        int subsystemId,
        int taskCount,
        int minItemsPerWorker,
        IntSliceTask task
    ){
        return dispatchAndAwait(subsystemId, taskCount, minItemsPerWorker, task, null);
    }

    public boolean dispatchAndAwait(
        int subsystemId,
        int taskCount,
        int minItemsPerWorker,
        IntSliceTask task,
        Runnable serialFallback
    ){
        if(task == null || taskCount <= 0){
            return true;
        }

        // Snapshot volatile pool & slots together and guard against concurrent drain/reconfigure.
        ThreadPoolExecutor pool;
        BarrierSlot[] slots;
        int lanes;
        synchronized(barrierMonitor){
            pool = this.barrierPool;
            slots = this.barrierSlots;
            int workers = Math.min(this.barrierWorkerCount, slots.length);
            if(pool == null || workers <= 0 || inBarrierDispatch || !isSubsystemRunnable(subsystemId)){
                pool = null;
                lanes = 1;
            }else{
                lanes = ParallelConfigPolicy.computeEffectiveSlices(taskCount, minItemsPerWorker, 1 + workers);
                if(lanes > 1){
                    inBarrierDispatch = true;
                    activeBarrierTasks = lanes - 1;
                }
            }
        }

        if(pool == null || lanes <= 1){
            task.run(0, 0, taskCount);
            return true;
        }

        barrierError.set(null);
        boolean succeeded = false;

        try{
            // Submit background lanes 1..lanes-1 first so workers wake immediately.
            for(int lane = 1; lane < lanes; lane++){
                ParallelConfigPolicy.computeChunkBounds(taskCount, lanes, lane, chunkBoundsScratch);
                int start = chunkBoundsScratch[0];
                int end = chunkBoundsScratch[1];
                BarrierSlot slot = slots[lane - 1];
                slot.reset(task, lane, start, end);
                try{
                    pool.execute(slot);
                }catch(RejectedExecutionException rejected){
                    // Pool is shutting down; execute this slice inline on caller thread.
                    try{
                        task.run(lane, start, end);
                    }catch(Throwable t){
                        barrierError.compareAndSet(null, t);
                    }finally{
                        slot.clear();
                        synchronized(barrierMonitor){
                            activeBarrierTasks--;
                            if(activeBarrierTasks == 0){
                                barrierMonitor.notifyAll();
                            }
                        }
                    }
                }
            }

            // Main thread executes lane 0 concurrently with background workers.
            ParallelConfigPolicy.computeChunkBounds(taskCount, lanes, 0, chunkBoundsScratch);
            try{
                task.run(0, chunkBoundsScratch[0], chunkBoundsScratch[1]);
            }catch(Throwable t){
                barrierError.compareAndSet(null, t);
            }

            // Strict barrier: wait until all background lanes exit before touching shared state or fallback.
            awaitBarrierIdleInternal();

            Throwable err = barrierError.getAndSet(null);
            if(err != null){
                recordSubsystemFailure(subsystemId, "barrier", err);
                if(serialFallback != null){
                    serialFallback.run();
                }
                succeeded = false;
            }else{
                fuseTracker.recordSuccess(subsystemId);
                succeeded = true;
            }
        }finally{
            synchronized(barrierMonitor){
                inBarrierDispatch = false;
                barrierMonitor.notifyAll();
            }
        }
        return succeeded;
    }

    /**
     * Submits an asynchronous task to the Render-Overlap pool.
     *
     * @return {@code true} if queued to the async worker pool, {@code false} if parallel is off,
     *         draining, fused, or all overlap slots are currently busy.
     */
    public boolean submitOverlapTask(int subsystemId, Runnable work){
        if(work == null) return false;
        ThreadPoolExecutor pool = this.overlapPool;
        if(pool == null || overlapWorkerCount <= 0 || !isSubsystemRunnable(subsystemId)){
            return false;
        }

        OverlapSlot slot = null;
        synchronized(overlapMonitor){
            if(draining || disposed){
                return false;
            }
            for(int i = 0; i < overlapSlots.length; i++){
                if(!overlapSlots[i].inUse){
                    slot = overlapSlots[i];
                    slot.inUse = true;
                    slot.reset(subsystemId, work);
                    activeOverlapTasks++;
                    break;
                }
            }
            if(slot == null){
                return false;
            }
        }

        try{
            pool.execute(slot);
            return true;
        }catch(RejectedExecutionException rejected){
            slot.clear();
            synchronized(overlapMonitor){
                slot.inUse = false;
                activeOverlapTasks--;
                if(activeOverlapTasks == 0){
                    overlapMonitor.notifyAll();
                }
            }
            return false;
        }
    }

    /**
     * Waits until all tasks submitted to the current Render-Overlap wave have finished.
     * Lock-free single volatile read when no overlap tasks are active (menu / MODE_OFF / already done).
     */
    public void awaitOverlapWave(){
        if(activeOverlapTasks == 0){
            return;
        }
        awaitOverlapWaveInternal();
    }

    /**
     * Returns whether any Render-Overlap tasks are still running.
     */
    public boolean hasActiveOverlapTasks(){
        return activeOverlapTasks > 0;
    }

    /**
     * Strict lifecycle barrier: blocks new submissions, waits for all in-flight barrier &
     * overlap tasks to finish, runs registered drain hooks on the caller thread, then reopens.
     */
    public void drainAll(){
        Runnable[] hooksCopy;
        synchronized(lifecycleLock){
            draining = true;
            try{
                awaitBarrierIdleInternal();
                awaitOverlapWaveInternal();
                hooksCopy = drainHooks.isEmpty() ? null : drainHooks.toArray(new Runnable[drainHooks.size()]);
            }finally{
                draining = false;
            }
        }
        runDrainHooks(hooksCopy, "[Parallel] Error in drain hook");
    }

    /**
     * Drains all active tasks and terminates all worker pools (called on application dispose).
     * Strictly idempotent so repeated calls from {@code Logic.dispose()} and {@code DisposeEvent}
     * do not double-run shutdown hooks.
     */
    public void shutdown(){
        Runnable[] hooksCopy;
        synchronized(lifecycleLock){
            if(disposed && barrierPool == null && overlapPool == null){
                return;
            }
            draining = true;
            disposed = true;
            try{
                awaitBarrierIdleInternal();
                awaitOverlapWaveInternal();
                shutdownPoolQuietly(barrierPool);
                shutdownPoolQuietly(overlapPool);
                barrierPool = null;
                overlapPool = null;
                barrierWorkerCount = 0;
                overlapWorkerCount = 0;
                barrierSlots = new BarrierSlot[0];
                hooksCopy = drainHooks.isEmpty() ? null : drainHooks.toArray(new Runnable[drainHooks.size()]);
            }finally{
                draining = false;
            }
        }
        runDrainHooks(hooksCopy, "[Parallel] Error in shutdown drain hook");
    }

    private void runDrainHooks(Runnable[] hooks, String errorPrefix){
        if(hooks == null) return;
        for(int i = 0; i < hooks.length; i++){
            try{
                hooks[i].run();
            }catch(Throwable t){
                logError(errorPrefix, t);
            }
        }
    }

    private void awaitBarrierIdleInternal(){
        if(activeBarrierTasks == 0){
            return;
        }
        boolean interrupted = false;
        synchronized(barrierMonitor){
            while(activeBarrierTasks > 0){
                try{
                    barrierMonitor.wait();
                }catch(InterruptedException e){
                    interrupted = true;
                }
            }
        }
        if(interrupted){
            Thread.currentThread().interrupt();
        }
    }

    private void awaitOverlapWaveInternal(){
        if(activeOverlapTasks == 0){
            return;
        }
        boolean interrupted = false;
        synchronized(overlapMonitor){
            while(activeOverlapTasks > 0){
                try{
                    overlapMonitor.wait();
                }catch(InterruptedException e){
                    interrupted = true;
                }
            }
        }
        if(interrupted){
            Thread.currentThread().interrupt();
        }
    }

    private void recordSubsystemFailure(int subsystemId, String phase, Throwable err){
        boolean newlyTripped = fuseTracker.recordFailure(subsystemId);
        String name = ParallelConfigPolicy.subsystemName(subsystemId);
        if(newlyTripped){
            logError("[Parallel] Auto-disabled subsystem " + name
                + " after " + ParallelConfigPolicy.AUTO_FUSE_FAILURE_THRESHOLD
                + " consecutive " + phase + " failures; falling back to single-threaded mode.", err);
        }else{
            logError("[Parallel] Subsystem " + name + " " + phase
                + " failure (" + fuseTracker.getConsecutiveFailures(subsystemId)
                + "/" + ParallelConfigPolicy.AUTO_FUSE_FAILURE_THRESHOLD + "); falling back safely.", err);
        }
    }

    private void logError(String msg, Throwable err){
        ErrorLogger logger = this.errorLogger;
        if(logger != null){
            try{
                logger.logError(msg, err);
            }catch(Throwable ignored){
            }
        }
    }

    private static ThreadPoolExecutor createBoundedPool(final String prefix, int threads, final int baseScratchLane){
        final AtomicInteger counter = new AtomicInteger(0);
        ThreadFactory factory = new ThreadFactory(){
            @Override
            public Thread newThread(Runnable r){
                int idx = counter.getAndIncrement();
                ParallelWorkerThread t = new ParallelWorkerThread(r, prefix + (idx + 1), baseScratchLane + idx);
                t.setDaemon(true);
                t.setPriority(Thread.NORM_PRIORITY);
                return t;
            }
        };
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
            threads,
            threads,
            0L,
            TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<Runnable>(),
            factory
        );
        pool.prestartAllCoreThreads();
        return pool;
    }

    private static void shutdownPoolQuietly(ThreadPoolExecutor pool){
        if(pool == null) return;
        pool.shutdown();
        try{
            if(!pool.awaitTermination(500L, TimeUnit.MILLISECONDS)){
                pool.shutdownNow();
            }
        }catch(InterruptedException e){
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private final class BarrierSlot implements Runnable{
        private IntSliceTask task;
        private int workerIndex;
        private int start;
        private int end;

        void reset(IntSliceTask task, int workerIndex, int start, int end){
            this.task = task;
            this.workerIndex = workerIndex;
            this.start = start;
            this.end = end;
        }

        void clear(){
            this.task = null;
        }

        @Override
        public void run(){
            IntSliceTask localTask = this.task;
            int localWorker = this.workerIndex;
            int localStart = this.start;
            int localEnd = this.end;
            try{
                if(localTask != null){
                    localTask.run(localWorker, localStart, localEnd);
                }
            }catch(Throwable t){
                barrierError.compareAndSet(null, t);
            }finally{
                this.task = null;
                synchronized(barrierMonitor){
                    activeBarrierTasks--;
                    if(activeBarrierTasks == 0){
                        barrierMonitor.notifyAll();
                    }
                }
            }
        }
    }

    private final class OverlapSlot implements Runnable{
        private boolean inUse;
        private int subsystemId;
        private Runnable work;

        void reset(int subsystemId, Runnable work){
            this.subsystemId = subsystemId;
            this.work = work;
        }

        void clear(){
            this.work = null;
        }

        @Override
        public void run(){
            int localSubsystem = this.subsystemId;
            Runnable localWork = this.work;
            try{
                if(localWork != null){
                    localWork.run();
                }
                fuseTracker.recordSuccess(localSubsystem);
            }catch(Throwable t){
                recordSubsystemFailure(localSubsystem, "overlap", t);
            }finally{
                this.work = null;
                synchronized(overlapMonitor){
                    this.inUse = false;
                    activeOverlapTasks--;
                    if(activeOverlapTasks == 0){
                        overlapMonitor.notifyAll();
                    }
                }
            }
        }
    }
}
