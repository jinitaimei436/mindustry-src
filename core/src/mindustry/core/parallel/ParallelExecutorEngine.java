package mindustry.core.parallel;

import mindustry.core.parallel.ParallelConfigPolicy.SubsystemFuseTracker;

import java.util.ArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-Java lightweight background overlap executor for infrequent heavy tasks
 * (global strategy simulation steps and experimental tactical AI scans/pathing).
 *
 * <p>Features:
 * <ul>
 *   <li>Single small daemon pool (0-2 workers), zero short-barrier stalls, zero per-frame allocations.</li>
 *   <li>Lock-free volatile fast path on {@link #awaitOverlapWave()} when idle.</li>
 *   <li>Automatic uncaught exception capture with 3-strike per-subsystem auto-fuse.</li>
 *   <li>Strictly Android minSdk 21 compatible.</li>
 * </ul>
 */
public final class ParallelExecutorEngine{

    /** Pluggable error sink so core engine stays decoupled from Arc Log. */
    public interface ErrorLogger{
        void logError(String message, Throwable error);
    }

    private static final int OVERLAP_SLOT_CAPACITY = 16;

    private final SubsystemFuseTracker fuseTracker = new SubsystemFuseTracker();
    private final Object lifecycleLock = new Object();
    private final Object overlapMonitor = new Object();
    private final ArrayList<Runnable> drainHooks = new ArrayList<Runnable>();

    private volatile ErrorLogger errorLogger;
    private volatile int overlapWorkerCount = 0;
    private volatile boolean draining = false;
    private volatile boolean disposed = false;

    private volatile ThreadPoolExecutor overlapPool;
    private final OverlapSlot[] overlapSlots = new OverlapSlot[OVERLAP_SLOT_CAPACITY];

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

    /** Configures worker count automatically from available CPU cores. */
    public void configure(int availableProcessors){
        configureExplicit(ParallelConfigPolicy.computeOverlapWorkerCount(availableProcessors));
    }

    /** Explicit worker configuration entry point (also used by unit tests). */
    public void configureExplicit(int targetOverlapWorkers){
        int safeOverlap = Math.max(0, targetOverlapWorkers);

        synchronized(lifecycleLock){
            disposed = false;

            if(safeOverlap == overlapWorkerCount && (safeOverlap == 0 || overlapPool != null)){
                return;
            }

            draining = true;
            try{
                awaitOverlapWaveInternal();
                shutdownPoolQuietly(overlapPool);
                overlapPool = null;
                overlapWorkerCount = safeOverlap;

                if(safeOverlap > 0){
                    overlapPool = createBoundedPool("mindustry-async-", safeOverlap);
                }
            }finally{
                draining = false;
            }
        }
    }

    public boolean isEnabled(){
        return !disposed && overlapWorkerCount > 0;
    }

    public int getOverlapWorkerCount(){
        return overlapWorkerCount;
    }

    public boolean isSubsystemRunnable(int subsystemId){
        return !disposed
            && !draining
            && overlapWorkerCount > 0
            && ParallelConfigPolicy.isSubsystemMasterEnabled(subsystemId)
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
     * Submits an asynchronous task to the background overlap pool.
     *
     * @return {@code true} if queued, {@code false} if disabled, draining, fused, or full.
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

    /** Lock-free single volatile read when no background tasks are active. */
    public void awaitOverlapWave(){
        if(activeOverlapTasks == 0){
            return;
        }
        awaitOverlapWaveInternal();
    }

    public boolean hasActiveOverlapTasks(){
        return activeOverlapTasks > 0;
    }

    /** Lifecycle barrier: blocks new submissions, awaits active tasks, runs drain hooks. */
    public void drainAll(){
        Runnable[] hooksCopy;
        synchronized(lifecycleLock){
            draining = true;
            try{
                awaitOverlapWaveInternal();
                hooksCopy = drainHooks.isEmpty() ? null : drainHooks.toArray(new Runnable[drainHooks.size()]);
            }finally{
                draining = false;
            }
        }
        runDrainHooks(hooksCopy, "[AsyncPool] Error in drain hook");
    }

    /** Idempotent shutdown invoked on application dispose. */
    public void shutdown(){
        Runnable[] hooksCopy;
        synchronized(lifecycleLock){
            if(disposed && overlapPool == null){
                return;
            }
            draining = true;
            disposed = true;
            try{
                awaitOverlapWaveInternal();
                shutdownPoolQuietly(overlapPool);
                overlapPool = null;
                overlapWorkerCount = 0;
                hooksCopy = drainHooks.isEmpty() ? null : drainHooks.toArray(new Runnable[drainHooks.size()]);
            }finally{
                draining = false;
            }
        }
        runDrainHooks(hooksCopy, "[AsyncPool] Error in shutdown drain hook");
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

    private void recordSubsystemFailure(int subsystemId, Throwable err){
        boolean newlyTripped = fuseTracker.recordFailure(subsystemId);
        String name = ParallelConfigPolicy.subsystemName(subsystemId);
        if(newlyTripped){
            logError("[AsyncPool] Auto-disabled subsystem " + name
                + " after " + ParallelConfigPolicy.AUTO_FUSE_FAILURE_THRESHOLD
                + " consecutive failures; falling back to main thread.", err);
        }else{
            logError("[AsyncPool] Subsystem " + name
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

    private static ThreadPoolExecutor createBoundedPool(final String prefix, int threads){
        final AtomicInteger counter = new AtomicInteger(0);
        ThreadFactory factory = new ThreadFactory(){
            @Override
            public Thread newThread(Runnable r){
                Thread t = new Thread(r, prefix + (counter.getAndIncrement() + 1));
                t.setDaemon(true);
                t.setPriority(Thread.NORM_PRIORITY);
                return t;
            }
        };
        return new ThreadPoolExecutor(
            threads,
            threads,
            0L,
            TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<Runnable>(),
            factory
        );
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
                recordSubsystemFailure(localSubsystem, t);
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
