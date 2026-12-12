package mindustry.core;

import mindustry.core.parallel.ParallelTargetSolverCore;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class PerfDetailProfilerTests{

    @Test
    public void disabledProfilerIgnoresAllRecordsAndResetsCleanly(){
        PerfDetailProfiler.setEnabled(false);
        assertFalse(PerfDetailProfiler.isEnabled());

        PerfDetailProfiler.addNanos(PerfDetailProfiler.STATE_UNIVERSE, 15_000_000L);
        PerfDetailProfiler.recordSnapshotCapture();
        PerfDetailProfiler.beginBuildingFrame();
        PerfDetailProfiler.recordBuildingUpdate("titanium-conveyor", 1_000_000L, true);
        PerfDetailProfiler.endFrame();

        assertEquals(0f, PerfDetailProfiler.meanMs(PerfDetailProfiler.STATE_UNIVERSE), 1e-6f);
        assertEquals(0f, PerfDetailProfiler.peakMs(PerfDetailProfiler.STATE_UNIVERSE), 1e-6f);
        assertEquals(0, PerfDetailProfiler.snapshotCapturesInWindow());
        assertEquals(0, PerfDetailProfiler.topBlockCount());
    }

    @Test
    public void tracksMeanPeakRemainderAndSnapshotWindowAccurately(){
        PerfDetailProfiler.setEnabled(true);
        PerfDetailProfiler.reset();
        try{
            // Simulate 10 frames where frame 0 has a 20ms GlobalStrategy spike inside universe
            for(int f = 0; f < 10; f++){
                long stratNs = (f == 0) ? 20_000_000L : 0L;
                long univNs = 1_000_000L + stratNs;
                long fogNs = 2_000_000L;
                long totalStateNs = univNs + fogNs + 3_000_000L; // 3ms unaccounted -> STATE_OTHER

                PerfDetailProfiler.addNanos(PerfDetailProfiler.STATE_UNIVERSE, univNs);
                PerfDetailProfiler.addNanos(PerfDetailProfiler.STATE_GLOBAL_STRAT, stratNs);
                PerfDetailProfiler.addNanos(PerfDetailProfiler.STATE_FOG, fogNs);
                PerfDetailProfiler.recordStateTotalNanos(totalStateNs);

                if(f % 2 == 0){
                    PerfDetailProfiler.recordSnapshotCapture();
                }
                PerfDetailProfiler.endFrame();
            }

            assertEquals(10, PerfDetailProfiler.windowSampleCount());
            assertEquals(3.0f, PerfDetailProfiler.meanMs(PerfDetailProfiler.STATE_UNIVERSE), 0.01f);
            assertEquals(21.0f, PerfDetailProfiler.peakMs(PerfDetailProfiler.STATE_UNIVERSE), 0.01f);
            assertEquals(2.0f, PerfDetailProfiler.meanMs(PerfDetailProfiler.STATE_GLOBAL_STRAT), 0.01f);
            assertEquals(20.0f, PerfDetailProfiler.peakMs(PerfDetailProfiler.STATE_GLOBAL_STRAT), 0.01f);
            assertEquals(2.0f, PerfDetailProfiler.meanMs(PerfDetailProfiler.STATE_FOG), 0.01f);
            // STATE_OTHER must NOT double-subtract STATE_GLOBAL_STRAT (nested inside STATE_UNIVERSE)
            assertEquals(3.0f, PerfDetailProfiler.meanMs(PerfDetailProfiler.STATE_OTHER), 0.01f);
            assertEquals(5, PerfDetailProfiler.snapshotCapturesInWindow());
        }finally{
            PerfDetailProfiler.setEnabled(false);
        }
    }

    @Test
    public void buildingSamplingRanksTopSixBlocksAndFreezesWhenPaused(){
        PerfDetailProfiler.setEnabled(true);
        PerfDetailProfiler.reset();
        try{
            String[] names = new String[]{
                "copper-wall",
                "titanium-conveyor",
                "phase-conveyor",
                "micro-processor",
                "surge-smelter",
                "liquid-router",
                "mend-projector",
                "solar-panel"
            };
            // Each block type has 16 instances; per-instance cost increases with index
            for(int f = 0; f < 40; f++){
                PerfDetailProfiler.beginBuildingFrame();
                for(int t = 0; t < names.length; t++){
                    long perBuildNs = (t + 1) * 50_000L; // 0.05ms .. 0.40ms per building
                    for(int i = 0; i < 16; i++){
                        boolean sample = PerfDetailProfiler.shouldSampleNextBuilding();
                        PerfDetailProfiler.recordBuildingUpdate(names[t], sample ? perBuildNs : 0L, sample);
                    }
                }
                PerfDetailProfiler.endFrame();
            }

            assertEquals(PerfDetailProfiler.TOP_BLOCK_SLOTS, PerfDetailProfiler.topBlockCount());
            assertEquals(names.length * 16, PerfDetailProfiler.lastTotalBuildings());
            // Highest cost block ("solar-panel", index 7) must rank #1, descending order
            assertEquals("solar-panel", PerfDetailProfiler.topBlockName(0));
            assertEquals(16, PerfDetailProfiler.topBlockEntityCount(0));
            assertEquals("mend-projector", PerfDetailProfiler.topBlockName(1));
            for(int r = 1; r < PerfDetailProfiler.topBlockCount(); r++){
                assertTrue(PerfDetailProfiler.topBlockMeanMs(r - 1) >= PerfDetailProfiler.topBlockMeanMs(r));
            }

            // Simulate paused frames (endFrame without beginBuildingFrame): Top-6 readout must stay frozen
            float beforeMs = PerfDetailProfiler.topBlockMeanMs(0);
            for(int p = 0; p < 10; p++){
                PerfDetailProfiler.endFrame();
            }
            assertEquals("solar-panel", PerfDetailProfiler.topBlockName(0));
            assertEquals(beforeMs, PerfDetailProfiler.topBlockMeanMs(0), 1e-6f);
        }finally{
            PerfDetailProfiler.setEnabled(false);
        }
    }

    @Test
    public void targetSolverSnapshotEligibilitySkipsClearedMegaBases(){
        // Single active team (enemies cleared) and no recent damage -> skip full-world snapshot!
        assertFalse(ParallelTargetSolverCore.shouldRequestSnapshot(0, false));
        assertFalse(ParallelTargetSolverCore.shouldRequestSnapshot(1, false));

        // Opposing teams present OR recent building damage -> allow snapshot
        assertTrue(ParallelTargetSolverCore.shouldRequestSnapshot(2, false));
        assertTrue(ParallelTargetSolverCore.shouldRequestSnapshot(3, false));
        assertTrue(ParallelTargetSolverCore.shouldRequestSnapshot(1, true));
        assertTrue(ParallelTargetSolverCore.shouldRequestSnapshot(0, true));
    }
}
