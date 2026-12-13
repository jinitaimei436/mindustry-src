package mindustry.core.parallel;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

public class ParallelFrameSchedulerTests{

    @Test
    public void zeroWorkersDisableSubmissionCleanly(){
        ParallelExecutorEngine engine = new ParallelExecutorEngine(null);
        try{
            engine.configure(2);
            assertFalse(engine.isEnabled());
            assertEquals(0, engine.getOverlapWorkerCount());
            assertFalse(engine.isSubsystemRunnable(ParallelConfigPolicy.SUBSYSTEM_TACTICAL_AI));
            assertFalse(engine.submitOverlapTask(ParallelConfigPolicy.SUBSYSTEM_TACTICAL_AI, () -> {}));
        }finally{
            engine.shutdown();
        }
    }

    @Test
    public void overlapWaveAndDrainAllGuaranteeCompletionAndRunHooks(){
        ParallelExecutorEngine engine = new ParallelExecutorEngine(null);
        try{
            engine.configureExplicit(2);
            assertTrue(engine.isEnabled());
            assertEquals(2, engine.getOverlapWorkerCount());

            final AtomicInteger completed = new AtomicInteger(0);
            final AtomicBoolean hookSawCompletedWork = new AtomicBoolean(false);
            engine.registerDrainHook(() -> {
                if(completed.get() == 6){
                    hookSawCompletedWork.set(true);
                }
            });

            for(int i = 0; i < 6; i++){
                boolean submitted = engine.submitOverlapTask(ParallelConfigPolicy.SUBSYSTEM_GLOBAL_STRATEGY, () -> {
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
    public void workerExceptionsTripAutoFuseAtThree(){
        final AtomicInteger loggedErrors = new AtomicInteger(0);
        ParallelExecutorEngine engine = new ParallelExecutorEngine((msg, err) -> loggedErrors.incrementAndGet());
        try{
            engine.configureExplicit(1);
            int sub = ParallelConfigPolicy.SUBSYSTEM_TACTICAL_AI;

            for(int attempt = 1; attempt <= 3; attempt++){
                final int attemptSnapshot = attempt;
                assertTrue(engine.submitOverlapTask(sub, () -> {
                    throw new IllegalStateException("Simulated async failure #" + attemptSnapshot);
                }));
                engine.awaitOverlapWave();
            }

            assertEquals(3, loggedErrors.get());
            assertTrue(engine.isSubsystemTripped(sub));
            assertFalse(engine.isSubsystemRunnable(sub));
            assertFalse(engine.submitOverlapTask(sub, () -> {}));

            // Other subsystem stays runnable.
            assertTrue(engine.isSubsystemRunnable(ParallelConfigPolicy.SUBSYSTEM_GLOBAL_STRATEGY));
        }finally{
            engine.shutdown();
        }
    }

    @Test
    public void thousandFrameOverlapStressAndReconfigureHaveZeroDeadlocks(){
        ParallelExecutorEngine engine = new ParallelExecutorEngine(null);
        try{
            engine.configureExplicit(1);
            final AtomicInteger overlapCounter = new AtomicInteger(0);

            for(int frame = 0; frame < 1000; frame++){
                engine.awaitOverlapWave();

                int sub = (frame & 1) == 0
                    ? ParallelConfigPolicy.SUBSYSTEM_TACTICAL_AI
                    : ParallelConfigPolicy.SUBSYSTEM_GLOBAL_STRATEGY;
                boolean queued = engine.submitOverlapTask(sub, overlapCounter::incrementAndGet);
                assertTrue(queued);

                if(frame == 333){
                    engine.configureExplicit(2);
                }else if(frame == 666){
                    engine.drainAll();
                    engine.configureExplicit(1);
                }
            }

            engine.drainAll();
            assertEquals(1000, overlapCounter.get());
        }finally{
            engine.shutdown();
        }
    }

    @Test
    public void overlapSlotsRecycleWithoutAwaitAndShutdownIsIdempotent(){
        ParallelExecutorEngine engine = new ParallelExecutorEngine(null);
        final AtomicInteger hookCount = new AtomicInteger(0);
        engine.registerDrainHook(hookCount::incrementAndGet);
        try{
            engine.configureExplicit(1);

            final AtomicInteger done = new AtomicInteger(0);
            for(int i = 0; i < 64; i++){
                int target = i + 1;
                assertTrue(engine.submitOverlapTask(ParallelConfigPolicy.SUBSYSTEM_GLOBAL_STRATEGY, done::incrementAndGet));
                long deadline = System.nanoTime() + 1_000_000_000L;
                while(done.get() < target && System.nanoTime() < deadline){
                    Thread.yield();
                }
                assertEquals(target, done.get());
            }

            engine.awaitOverlapWave();
            assertEquals(64, done.get());
            assertEquals(0, hookCount.get());

            engine.shutdown();
            engine.shutdown();
            assertEquals(1, hookCount.get());
        }finally{
            engine.shutdown();
        }
    }
}
