package mindustry.core.parallel;

import mindustry.core.parallel.ParallelConfigPolicy.SubsystemFuseTracker;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class ParallelConfigPolicyTests{

    @Test
    public void modeOffAndLowCoreDevicesDisableWorkers(){
        assertEquals(0, ParallelConfigPolicy.computeShortBarrierWorkerCount(8, true, ParallelConfigPolicy.MODE_OFF));
        assertEquals(0, ParallelConfigPolicy.computeOverlapWorkerCount(8, true, ParallelConfigPolicy.MODE_OFF));
        assertEquals(0, ParallelConfigPolicy.computeWorkerCount(16, false, ParallelConfigPolicy.MODE_OFF));

        // 1-core and 2-core devices automatically stay single-threaded even if enabled.
        for(int cores = 1; cores <= 2; cores++){
            assertEquals(0, ParallelConfigPolicy.computeWorkerCount(cores, true, ParallelConfigPolicy.MODE_STANDARD));
            assertEquals(0, ParallelConfigPolicy.computeWorkerCount(cores, true, ParallelConfigPolicy.MODE_AGGRESSIVE));
            assertEquals(0, ParallelConfigPolicy.computeWorkerCount(cores, false, ParallelConfigPolicy.MODE_AGGRESSIVE));
        }
    }

    @Test
    public void mobileAndDesktopWorkerSizingRespectCaps(){
        // 4-core mobile: 1 barrier + 1 overlap = 2 background workers (leaves core headroom for OS/audio).
        assertEquals(1, ParallelConfigPolicy.computeShortBarrierWorkerCount(4, true, ParallelConfigPolicy.MODE_STANDARD));
        assertEquals(1, ParallelConfigPolicy.computeOverlapWorkerCount(4, true, ParallelConfigPolicy.MODE_STANDARD));
        assertEquals(2, ParallelConfigPolicy.computeWorkerCount(4, true, ParallelConfigPolicy.MODE_STANDARD));

        // 8-core mobile standard: 2 barrier + 1 overlap = 3 bg workers (1 main + 3 bg = 4 big/mid cores).
        assertEquals(2, ParallelConfigPolicy.computeShortBarrierWorkerCount(8, true, ParallelConfigPolicy.MODE_STANDARD));
        assertEquals(1, ParallelConfigPolicy.computeOverlapWorkerCount(8, true, ParallelConfigPolicy.MODE_STANDARD));
        assertEquals(3, ParallelConfigPolicy.computeWorkerCount(8, true, ParallelConfigPolicy.MODE_STANDARD));

        // 8-core mobile aggressive: 2 barrier + 2 overlap = 4 bg workers (never saturates all 8 cores).
        assertEquals(2, ParallelConfigPolicy.computeShortBarrierWorkerCount(8, true, ParallelConfigPolicy.MODE_AGGRESSIVE));
        assertEquals(2, ParallelConfigPolicy.computeOverlapWorkerCount(8, true, ParallelConfigPolicy.MODE_AGGRESSIVE));
        assertEquals(4, ParallelConfigPolicy.computeWorkerCount(8, true, ParallelConfigPolicy.MODE_AGGRESSIVE));

        // 16-core desktop aggressive: capped at 3 barrier + 2 overlap = 5 bg workers to avoid over-slicing.
        assertEquals(3, ParallelConfigPolicy.computeShortBarrierWorkerCount(16, false, ParallelConfigPolicy.MODE_AGGRESSIVE));
        assertEquals(2, ParallelConfigPolicy.computeOverlapWorkerCount(16, false, ParallelConfigPolicy.MODE_AGGRESSIVE));
        assertEquals(5, ParallelConfigPolicy.computeWorkerCount(16, false, ParallelConfigPolicy.MODE_AGGRESSIVE));
    }

    @Test
    public void clampAndParseModeHandleInvalidInputs(){
        assertEquals(ParallelConfigPolicy.MODE_OFF, ParallelConfigPolicy.clampMode(-10));
        assertEquals(ParallelConfigPolicy.MODE_STANDARD, ParallelConfigPolicy.clampMode(1));
        assertEquals(ParallelConfigPolicy.MODE_AGGRESSIVE, ParallelConfigPolicy.clampMode(99));

        assertEquals(ParallelConfigPolicy.MODE_STANDARD, ParallelConfigPolicy.parseMode("1", ParallelConfigPolicy.MODE_OFF));
        assertEquals(ParallelConfigPolicy.MODE_AGGRESSIVE, ParallelConfigPolicy.parseMode(" 2 ", ParallelConfigPolicy.MODE_OFF));
        assertEquals(ParallelConfigPolicy.MODE_OFF, ParallelConfigPolicy.parseMode("not-a-number", ParallelConfigPolicy.MODE_OFF));
        assertEquals(ParallelConfigPolicy.MODE_STANDARD, ParallelConfigPolicy.parseMode(null, ParallelConfigPolicy.MODE_STANDARD));
    }

    @Test
    public void chunkBoundsPartitionCoversAllItemsWithoutOverlapOrGap(){
        int[] bounds = new int[2];
        for(int total = 0; total <= 65; total++){
            for(int slices = 1; slices <= 7; slices++){
                int expectedStart = 0;
                int covered = 0;
                int minLen = Integer.MAX_VALUE;
                int maxLen = 0;

                for(int idx = 0; idx < slices; idx++){
                    ParallelConfigPolicy.computeChunkBounds(total, slices, idx, bounds);
                    int start = bounds[0];
                    int end = bounds[1];
                    assertEquals(expectedStart, start, "Contiguous start mismatch for total=" + total + " slices=" + slices);
                    assertTrue(end >= start, "End must be >= start");
                    int len = end - start;
                    minLen = Math.min(minLen, len);
                    maxLen = Math.max(maxLen, len);
                    covered += len;
                    expectedStart = end;
                }

                assertEquals(total, covered, "Total covered mismatch for total=" + total + " slices=" + slices);
                assertTrue(maxLen - minLen <= 1, "Partition must be balanced within 1 item");
            }
        }
    }

    @Test
    public void effectiveSlicesRespectMinimumWorkPerSlice(){
        assertEquals(0, ParallelConfigPolicy.computeEffectiveSlices(0, 16, 4));
        assertEquals(1, ParallelConfigPolicy.computeEffectiveSlices(20, 16, 4));
        assertEquals(2, ParallelConfigPolicy.computeEffectiveSlices(32, 16, 4));
        assertEquals(3, ParallelConfigPolicy.computeEffectiveSlices(50, 16, 4));
        assertEquals(4, ParallelConfigPolicy.computeEffectiveSlices(1000, 16, 4));
    }

    @Test
    public void subsystemModeGatingAndAutoFuseTracker(){
        assertFalse(ParallelConfigPolicy.isSubsystemAllowedInMode(
            ParallelConfigPolicy.SUBSYSTEM_TEAM_TREES, ParallelConfigPolicy.MODE_OFF));
        assertTrue(ParallelConfigPolicy.isSubsystemAllowedInMode(
            ParallelConfigPolicy.SUBSYSTEM_TEAM_TREES, ParallelConfigPolicy.MODE_STANDARD));
        assertFalse(ParallelConfigPolicy.isSubsystemAllowedInMode(
            ParallelConfigPolicy.SUBSYSTEM_LOGIC_SANDBOX, ParallelConfigPolicy.MODE_STANDARD));
        assertTrue(ParallelConfigPolicy.isSubsystemAllowedInMode(
            ParallelConfigPolicy.SUBSYSTEM_LOGIC_SANDBOX, ParallelConfigPolicy.MODE_AGGRESSIVE));

        SubsystemFuseTracker fuse = new SubsystemFuseTracker();
        int sub = ParallelConfigPolicy.SUBSYSTEM_TURRET_SOLVER;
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

        // Other subsystems remain unaffected.
        assertFalse(fuse.isTripped(ParallelConfigPolicy.SUBSYSTEM_TEAM_TREES));

        fuse.resetAll();
        assertFalse(fuse.isTripped(sub));
        assertEquals(0, fuse.getConsecutiveFailures(sub));
    }
}
