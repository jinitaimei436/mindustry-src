package mindustry.core.parallel;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

public class ParallelFrameSchedulerTests{

    @Test
    public void dispatchAndAwaitCoversAllIndicesDeterministically(){
        ParallelExecutorEngine engine = new ParallelExecutorEngine(null);
        try{
            engine.configureExplicit(ParallelConfigPolicy.MODE_STANDARD, 2, 1);
            assertTrue(engine.isEnabled());
            assertEquals(2, engine.getBarrierWorkerCount());
            assertEquals(1, engine.getOverlapWorkerCount());

            final int count = 513;
            final int[] visits = new int[count];
            final int[] values = new int[count];
            final AtomicInteger laneMask = new AtomicInteger(0);

            boolean ok = engine.dispatchAndAwait(
                ParallelConfigPolicy.SUBSYSTEM_TEAM_TREES,
                count,
                32,
                (workerIdx, start, end) -> {
                    laneMask.getAndAdd(1 << workerIdx);
                    for(int i = start; i < end; i++){
                        visits[i]++;
                        values[i] = i * 3 + 7;
                    }
                }
            );

            assertTrue(ok);
            // Main thread (lane 0) + 2 background workers (lanes 1 & 2) should all participate.
            assertEquals((1 << 0) | (1 << 1) | (1 << 2), laneMask.get());
            for(int i = 0; i < count; i++){
                assertEquals(1, visits[i], "Index " + i + " must be visited exactly once");
                assertEquals(i * 3 + 7, values[i]);
            }
        }finally{
            engine.shutdown();
        }
    }

    @Test
    public void modeOffAndBelowThresholdRunInlineOnMainThread(){
        ParallelExecutorEngine engine = new ParallelExecutorEngine(null);
        try{
            // Mode OFF: zero workers, executes inline on caller thread.
            engine.configure(8, true, ParallelConfigPolicy.MODE_OFF);
            assertFalse(engine.isEnabled());
            assertEquals(0, engine.getTotalWorkerCount());

            final Thread caller = Thread.currentThread();
            final AtomicInteger sum = new AtomicInteger(0);
            boolean okOff = engine.dispatchAndAwait(
                ParallelConfigPolicy.SUBSYSTEM_TEAM_TREES,
                256,
                16,
                (workerIdx, start, end) -> {
                    assertEquals(0, workerIdx);
                    assertSame(caller, Thread.currentThread());
                    sum.addAndGet(end - start);
                }
            );
            assertTrue(okOff);
            assertEquals(256, sum.get());

            // Mode ON but below minimum work threshold -> runs inline on caller thread.
            engine.configureExplicit(ParallelConfigPolicy.MODE_STANDARD, 2, 1);
            final AtomicInteger smallCount = new AtomicInteger(0);
            boolean okSmall = engine.dispatchAndAwait(
                ParallelConfigPolicy.SUBSYSTEM_TEAM_TREES,
                20,
                32,
                (workerIdx, start, end) -> {
                    assertEquals(0, workerIdx);
                    assertSame(caller, Thread.currentThread());
                    smallCount.addAndGet(end - start);
                }
            );
            assertTrue(okSmall);
            assertEquals(20, smallCount.get());
        }finally{
            engine.shutdown();
        }
    }

    @Test
    public void overlapWaveAndDrainAllGuaranteeCompletionAndRunHooks(){
        ParallelExecutorEngine engine = new ParallelExecutorEngine(null);
        try{
            engine.configureExplicit(ParallelConfigPolicy.MODE_AGGRESSIVE, 2, 2);

            final AtomicInteger completed = new AtomicInteger(0);
            final AtomicBoolean hookSawCompletedWork = new AtomicBoolean(false);
            engine.registerDrainHook(() -> {
                if(completed.get() == 6){
                    hookSawCompletedWork.set(true);
                }
            });

            for(int i = 0; i < 6; i++){
                boolean submitted = engine.submitOverlapTask(ParallelConfigPolicy.SUBSYSTEM_COARSE_GRID, () -> {
                    try{
                        Thread.sleep(5L);
                    }catch(InterruptedException ignored){
                        Thread.currentThread().interrupt();
                    }
                    completed.incrementAndGet();
                });
                assertTrue(submitted);
            }

            engine.drainAll();
            assertEquals(6, completed.get());
            assertTrue(hookSawCompletedWork.get(), "Drain hook must run only after all overlap tasks finish");
            assertFalse(engine.hasActiveOverlapTasks());
        }finally{
            engine.shutdown();
        }
    }

    @Test
    public void workerExceptionsTriggerFallbackAndTripAutoFuseAtThree(){
        final AtomicInteger loggedErrors = new AtomicInteger(0);
        ParallelExecutorEngine engine = new ParallelExecutorEngine((msg, err) -> loggedErrors.incrementAndGet());
        try{
            engine.configureExplicit(ParallelConfigPolicy.MODE_STANDARD, 2, 1);
            int sub = ParallelConfigPolicy.SUBSYSTEM_TURRET_SOLVER;
            final AtomicInteger fallbackRuns = new AtomicInteger(0);

            for(int attempt = 1; attempt <= 3; attempt++){
                final int attemptSnapshot = attempt;
                boolean ok = engine.dispatchAndAwait(
                    sub,
                    200,
                    32,
                    (workerIdx, start, end) -> {
                        if(workerIdx == 1){
                            throw new IllegalStateException("Simulated worker failure #" + attemptSnapshot);
                        }
                    },
                    fallbackRuns::incrementAndGet
                );
                assertFalse(ok);
                assertEquals(attempt, fallbackRuns.get());
            }

            assertEquals(3, loggedErrors.get());
            assertTrue(engine.isSubsystemTripped(sub));
            assertFalse(engine.isSubsystemRunnable(sub));

            // Subsequent dispatch bypasses worker pool cleanly and runs inline on lane 0 without failing.
            final AtomicInteger inlineCount = new AtomicInteger(0);
            boolean afterTrip = engine.dispatchAndAwait(
                sub,
                200,
                32,
                (workerIdx, start, end) -> {
                    assertEquals(0, workerIdx);
                    inlineCount.addAndGet(end - start);
                }
            );
            assertTrue(afterTrip);
            assertEquals(200, inlineCount.get());
        }finally{
            engine.shutdown();
        }
    }

    @Test
    public void thousandFrameStressAndReconfigureHaveZeroDeadlocks(){
        ParallelExecutorEngine engine = new ParallelExecutorEngine(null);
        try{
            engine.configureExplicit(ParallelConfigPolicy.MODE_STANDARD, 2, 1);

            final int items = 128;
            final int[] scratch = new int[items];
            final AtomicInteger overlapCounter = new AtomicInteger(0);

            for(int frame = 0; frame < 1000; frame++){
                final int expectedFrame = frame;

                // Simulate frame-start await from previous frame's Render-Overlap wave.
                engine.awaitOverlapWave();

                // Simulate short-barrier parallel phase.
                boolean ok = engine.dispatchAndAwait(
                    ParallelConfigPolicy.SUBSYSTEM_BLOCK_CULL,
                    items,
                    16,
                    (workerIdx, start, end) -> {
                        for(int i = start; i < end; i++){
                            scratch[i] = expectedFrame + i;
                        }
                    }
                );
                assertTrue(ok);
                assertEquals(frame, scratch[0]);
                assertEquals(frame + items - 1, scratch[items - 1]);

                // Simulate Render-Overlap async submission at end of Logic.update().
                boolean queued = engine.submitOverlapTask(
                    ParallelConfigPolicy.SUBSYSTEM_COARSE_GRID,
                    overlapCounter::incrementAndGet
                );
                assertTrue(queued);

                // Mid-stress mode switch and lifecycle drain test.
                if(frame == 333){
                    engine.configureExplicit(ParallelConfigPolicy.MODE_AGGRESSIVE, 2, 2);
                }else if(frame == 666){
                    engine.drainAll();
                    engine.configureExplicit(ParallelConfigPolicy.MODE_STANDARD, 2, 1);
                }
            }

            engine.drainAll();
            assertEquals(1000, overlapCounter.get());
        }finally{
            engine.shutdown();
        }
    }

    @Test
    public void barrierAndOverlapWorkersHaveDisjointScratchLanes(){
        ParallelExecutorEngine engine = new ParallelExecutorEngine(null);
        try{
            engine.configureExplicit(ParallelConfigPolicy.MODE_AGGRESSIVE, 2, 2);
            // Main (0) + 2 barrier (1, 2) + 2 overlap (3, 4) = 5 disjoint lanes.
            assertEquals(5, engine.getMaxLaneCount());
            assertEquals(0, ParallelExecutorEngine.currentThreadScratchLane());

            final AtomicInteger barrierLaneBits = new AtomicInteger(0);
            final AtomicInteger overlapLaneBits = new AtomicInteger(0);

            engine.dispatchAndAwait(
                ParallelConfigPolicy.SUBSYSTEM_BLOCK_CULL,
                128,
                16,
                (workerIdx, start, end) -> {
                    int lane = ParallelExecutorEngine.currentThreadScratchLane();
                    assertTrue(lane >= 0 && lane <= 2, "Barrier lane out of range: " + lane);
                    setBit(barrierLaneBits, lane);
                }
            );

            for(int i = 0; i < 8; i++){
                assertTrue(engine.submitOverlapTask(ParallelConfigPolicy.SUBSYSTEM_COARSE_GRID, () -> {
                    int lane = ParallelExecutorEngine.currentThreadScratchLane();
                    assertTrue(lane >= 3 && lane <= 4, "Overlap lane collided with barrier/main: " + lane);
                    setBit(overlapLaneBits, lane);
                }));
            }
            engine.awaitOverlapWave();

            // Zero overlap between barrier lanes and overlap lanes.
            assertEquals(0, barrierLaneBits.get() & overlapLaneBits.get());
            assertTrue(overlapLaneBits.get() != 0);
        }finally{
            engine.shutdown();
        }
    }

    private static void setBit(AtomicInteger bits, int bitIndex){
        int mask = 1 << bitIndex;
        while(true){
            int cur = bits.get();
            int next = cur | mask;
            if(cur == next || bits.compareAndSet(cur, next)) return;
        }
    }

    @Test
    public void overlapSlotsRecycleWithoutAwaitAndShutdownIsIdempotent(){
        ParallelExecutorEngine engine = new ParallelExecutorEngine(null);
        final AtomicInteger hookCount = new AtomicInteger(0);
        engine.registerDrainHook(hookCount::incrementAndGet);
        try{
            engine.configureExplicit(ParallelConfigPolicy.MODE_STANDARD, 1, 1);

            // Submit 64 sequential fast tasks without calling awaitOverlapWave() in between:
            // slot recycling must prevent exhausting the 32-slot pool.
            final AtomicInteger done = new AtomicInteger(0);
            for(int i = 0; i < 64; i++){
                int target = i + 1;
                assertTrue(engine.submitOverlapTask(ParallelConfigPolicy.SUBSYSTEM_COARSE_GRID, done::incrementAndGet));
                long deadline = System.nanoTime() + 1_000_000_000L;
                while(done.get() < target && System.nanoTime() < deadline){
                    Thread.yield();
                }
                assertEquals(target, done.get());
            }

            engine.awaitOverlapWave();
            assertEquals(64, done.get());
            assertEquals(0, hookCount.get());

            // Repeated shutdown must be strictly idempotent (hooks run once, not twice).
            engine.shutdown();
            engine.shutdown();
            assertEquals(1, hookCount.get());
        }finally{
            engine.shutdown();
        }
    }
}
