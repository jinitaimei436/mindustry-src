package mindustry.core.parallel;

import mindustry.core.parallel.ParallelConfigPolicy.SubsystemFuseTracker;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class ParallelConfigPolicyTests{

    @Test
    public void overlapWorkerSizingScalesSafelyWithCoreCount(){
        // 1-2 core devices stay single-threaded (0 background workers).
        assertEquals(0, ParallelConfigPolicy.computeOverlapWorkerCount(0));
        assertEquals(0, ParallelConfigPolicy.computeOverlapWorkerCount(1));
        assertEquals(0, ParallelConfigPolicy.computeOverlapWorkerCount(2));

        // 3-5 core devices allocate 1 lightweight background worker.
        assertEquals(1, ParallelConfigPolicy.computeOverlapWorkerCount(3));
        assertEquals(1, ParallelConfigPolicy.computeOverlapWorkerCount(4));
        assertEquals(1, ParallelConfigPolicy.computeOverlapWorkerCount(5));

        // 6+ core devices cap at 2 lightweight background workers (TacticalAI + GlobalStrategy).
        assertEquals(2, ParallelConfigPolicy.computeOverlapWorkerCount(6));
        assertEquals(2, ParallelConfigPolicy.computeOverlapWorkerCount(8));
        assertEquals(2, ParallelConfigPolicy.computeOverlapWorkerCount(16));
    }

    @Test
    public void subsystemValidationMasterSwitchesAndNames(){
        assertTrue(ParallelConfigPolicy.isValidSubsystem(ParallelConfigPolicy.SUBSYSTEM_TACTICAL_AI));
        assertTrue(ParallelConfigPolicy.isValidSubsystem(ParallelConfigPolicy.SUBSYSTEM_GLOBAL_STRATEGY));
        assertFalse(ParallelConfigPolicy.isValidSubsystem(-1));
        assertFalse(ParallelConfigPolicy.isValidSubsystem(ParallelConfigPolicy.SUBSYSTEM_COUNT));

        assertTrue(ParallelConfigPolicy.isSubsystemMasterEnabled(ParallelConfigPolicy.SUBSYSTEM_TACTICAL_AI));
        assertTrue(ParallelConfigPolicy.isSubsystemMasterEnabled(ParallelConfigPolicy.SUBSYSTEM_GLOBAL_STRATEGY));
        assertFalse(ParallelConfigPolicy.isSubsystemMasterEnabled(-1));

        assertEquals("TacticalAI", ParallelConfigPolicy.subsystemName(ParallelConfigPolicy.SUBSYSTEM_TACTICAL_AI));
        assertEquals("GlobalStrategySolver", ParallelConfigPolicy.subsystemName(ParallelConfigPolicy.SUBSYSTEM_GLOBAL_STRATEGY));
    }

    @Test
    public void autoFuseTrackerTripsAtThreeConsecutiveFailures(){
        SubsystemFuseTracker fuse = new SubsystemFuseTracker();
        int sub = ParallelConfigPolicy.SUBSYSTEM_TACTICAL_AI;
        assertFalse(fuse.isTripped(sub));

        assertFalse(fuse.recordFailure(sub));
        assertFalse(fuse.recordFailure(sub));
        assertEquals(2, fuse.getConsecutiveFailures(sub));
        assertFalse(fuse.isTripped(sub));

        // Success resets streak before tripping.
        fuse.recordSuccess(sub);
        assertEquals(0, fuse.getConsecutiveFailures(sub));

        // 3 consecutive failures trip the auto-fuse exactly on the 3rd failure.
        assertFalse(fuse.recordFailure(sub));
        assertFalse(fuse.recordFailure(sub));
        assertTrue(fuse.recordFailure(sub));
        assertTrue(fuse.isTripped(sub));
        // Already tripped -> does not report newly tripped again.
        assertFalse(fuse.recordFailure(sub));

        // Other subsystem remains unaffected.
        assertFalse(fuse.isTripped(ParallelConfigPolicy.SUBSYSTEM_GLOBAL_STRATEGY));

        fuse.resetAll();
        assertFalse(fuse.isTripped(sub));
        assertEquals(0, fuse.getConsecutiveFailures(sub));
    }
}
