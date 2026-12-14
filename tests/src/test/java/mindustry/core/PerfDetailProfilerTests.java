package mindustry.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class PerfDetailProfilerTests{

    @Test
    public void disabledProfilerIgnoresAllRecordsAndResetsCleanly(){
        PerfDetailProfiler.setEnabled(false);
        assertFalse(PerfDetailProfiler.isEnabled());

        PerfDetailProfiler.addNanos(PerfDetailProfiler.STATE_UNIVERSE, 15_000_000L);
        PerfDetailProfiler.beginBuildingFrame();
        PerfDetailProfiler.recordBuildingUpdate("titanium-conveyor", 1_000_000L, true);
        PerfDetailProfiler.endFrame();

        assertEquals(0f, PerfDetailProfiler.meanMs(PerfDetailProfiler.STATE_UNIVERSE), 1e-6f);
        assertEquals(0f, PerfDetailProfiler.peakMs(PerfDetailProfiler.STATE_UNIVERSE), 1e-6f);
        assertEquals(0, PerfDetailProfiler.topBlockCount());
    }

    @Test
    public void tracksMeanPeakAndRemainderAccurately(){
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
    public void blockIdIndexedRecordingMatchesNameBasedStatsAndHandlesHighIds(){
        PerfDetailProfiler.setEnabled(true);
        PerfDetailProfiler.reset();
        try{
            for(int f = 0; f < 25; f++){
                PerfDetailProfiler.beginBuildingFrame();
                for(int i = 0; i < 8; i++){
                    boolean s1 = PerfDetailProfiler.shouldSampleNextBuilding();
                    PerfDetailProfiler.recordBuildingUpdate(12, "bridge-conveyor", s1 ? 200_000L : 0L, s1);
                    boolean s2 = PerfDetailProfiler.shouldSampleNextBuilding();
                    PerfDetailProfiler.recordBuildingUpdate(700, "landing-pad", s2 ? 900_000L : 0L, s2);
                    boolean s3 = PerfDetailProfiler.shouldSampleNextBuilding();
                    PerfDetailProfiler.recordBuildingUpdate(-1, "unknown-fallback", s3 ? 50_000L : 0L, s3);
                }
                PerfDetailProfiler.endFrame();
            }

            assertEquals(24, PerfDetailProfiler.lastTotalBuildings());
            assertEquals(3, PerfDetailProfiler.topBlockCount());
            assertEquals("landing-pad", PerfDetailProfiler.topBlockName(0));
            assertEquals(8, PerfDetailProfiler.topBlockEntityCount(0));
            assertEquals("bridge-conveyor", PerfDetailProfiler.topBlockName(1));
            assertEquals("unknown-fallback", PerfDetailProfiler.topBlockName(2));
        }finally{
            PerfDetailProfiler.setEnabled(false);
        }
    }

    @Test
    public void flushBreakdownExcludesNestedCacheRebuildAndClampsAtZero(){
        PerfDetailProfiler.setEnabled(true);
        PerfDetailProfiler.reset();
        try{
            // Frame 1: flush = 25ms, callbacks sum = 1.0 + 0.5 + 0.8 + 2.2 (contains 1.5 rebuild) + 4.0 + 1.5 = 10.0ms -> pure = 15.0ms
            PerfDetailProfiler.addNanos(PerfDetailProfiler.RENDER_FLUSH, 25_000_000L);
            PerfDetailProfiler.addNanos(PerfDetailProfiler.RENDER_FLOOR, 1_000_000L);
            PerfDetailProfiler.addNanos(PerfDetailProfiler.RENDER_LIGHTS, 500_000L);
            PerfDetailProfiler.addNanos(PerfDetailProfiler.RENDER_SHADOW, 800_000L);
            PerfDetailProfiler.addNanos(PerfDetailProfiler.RENDER_BLK_CACHE, 2_200_000L);
            PerfDetailProfiler.addNanos(PerfDetailProfiler.RENDER_BLK_CACHE_REBUILD, 1_500_000L);
            PerfDetailProfiler.addNanos(PerfDetailProfiler.RENDER_BLOOM, 4_000_000L);
            PerfDetailProfiler.addNanos(PerfDetailProfiler.RENDER_POST_OVL, 1_500_000L);
            PerfDetailProfiler.recordRenderFlushBreakdown();
            PerfDetailProfiler.endFrame();

            assertEquals(15.0f, PerfDetailProfiler.meanMs(PerfDetailProfiler.RENDER_BATCH_PURE), 0.01f);
            assertEquals(2.2f, PerfDetailProfiler.meanMs(PerfDetailProfiler.RENDER_BLK_CACHE), 0.01f);
            assertEquals(1.5f, PerfDetailProfiler.meanMs(PerfDetailProfiler.RENDER_BLK_CACHE_REBUILD), 0.01f);
            assertEquals(4.0f, PerfDetailProfiler.meanMs(PerfDetailProfiler.RENDER_BLOOM), 0.01f);

            // Frame 2: callbacks slightly exceed flush -> RENDER_BATCH_PURE must clamp to 0
            PerfDetailProfiler.addNanos(PerfDetailProfiler.RENDER_FLUSH, 5_000_000L);
            PerfDetailProfiler.addNanos(PerfDetailProfiler.RENDER_BLOOM, 6_000_000L);
            PerfDetailProfiler.recordRenderFlushBreakdown();
            PerfDetailProfiler.endFrame();

            // Mean of [15.0, 0.0] = 7.5ms; peak remains 15.0ms
            assertEquals(7.5f, PerfDetailProfiler.meanMs(PerfDetailProfiler.RENDER_BATCH_PURE), 0.01f);
            assertEquals(15.0f, PerfDetailProfiler.peakMs(PerfDetailProfiler.RENDER_BATCH_PURE), 0.01f);
        }finally{
            PerfDetailProfiler.setEnabled(false);
        }
    }

    @Test
    public void drawCallSamplerSamplesOnIntervalRanksTopFiveAndResetsCleanly(){
        PerfDetailProfiler.setEnabled(true);
        PerfDetailProfiler.reset();
        try{
            assertFalse(PerfDetailProfiler.hasDrawCallSample());

            // Frame 0: immediate first sample
            assertTrue(PerfDetailProfiler.beginDrawCallSampleIfDue());
            assertTrue(PerfDetailProfiler.isDrawCallSampleActive());
            PerfDetailProfiler.recordBlockDrawCalls(1, "copper-wall", 10);
            PerfDetailProfiler.recordBlockDrawCalls(2, "titanium-conveyor", 400);
            PerfDetailProfiler.recordBlockDrawCalls(2, "titanium-conveyor", 600);
            PerfDetailProfiler.recordBlockDrawCalls(3, "bridge-conveyor", 350);
            PerfDetailProfiler.recordBlockDrawCalls(4, "pulse-conduit", 800);
            PerfDetailProfiler.recordBlockDrawCalls(700, "phase-conveyor", 500);
            PerfDetailProfiler.recordBlockDrawCalls(-1, "custom-fallback", 200);
            PerfDetailProfiler.recordBlockDrawCalls(5, "zero-ignored", 0);
            PerfDetailProfiler.recordStatusDrawCalls(120);
            PerfDetailProfiler.recordEntityDrawCalls(330);
            PerfDetailProfiler.endDrawCallSample();
            PerfDetailProfiler.endFrame();

            assertFalse(PerfDetailProfiler.isDrawCallSampleActive());
            assertTrue(PerfDetailProfiler.hasDrawCallSample());
            assertEquals(2860, PerfDetailProfiler.lastBlockDrawCalls());
            assertEquals(120, PerfDetailProfiler.lastStatusDrawCalls());
            assertEquals(330, PerfDetailProfiler.lastEntityDrawCalls());
            assertEquals(3310, PerfDetailProfiler.lastTotalDrawCalls());

            assertEquals(PerfDetailProfiler.TOP_DRAW_BLOCK_SLOTS, PerfDetailProfiler.topDrawBlockCount());
            assertEquals("titanium-conveyor", PerfDetailProfiler.topDrawBlockName(0));
            assertEquals(2, PerfDetailProfiler.topDrawBlockInstances(0));
            assertEquals(1000, PerfDetailProfiler.topDrawBlockCalls(0));
            assertEquals("pulse-conduit", PerfDetailProfiler.topDrawBlockName(1));
            assertEquals(800, PerfDetailProfiler.topDrawBlockCalls(1));
            assertEquals("phase-conveyor", PerfDetailProfiler.topDrawBlockName(2));
            assertEquals(500, PerfDetailProfiler.topDrawBlockCalls(2));
            assertEquals("bridge-conveyor", PerfDetailProfiler.topDrawBlockName(3));
            assertEquals(350, PerfDetailProfiler.topDrawBlockCalls(3));
            assertEquals("custom-fallback", PerfDetailProfiler.topDrawBlockName(4));
            assertEquals(200, PerfDetailProfiler.topDrawBlockCalls(4));

            // Frames 1..29: sampler stays idle
            for(int f = 1; f < PerfDetailProfiler.DRAW_CALL_SAMPLE_INTERVAL; f++){
                assertFalse(PerfDetailProfiler.beginDrawCallSampleIfDue());
                assertFalse(PerfDetailProfiler.isDrawCallSampleActive());
                PerfDetailProfiler.endFrame();
            }

            // Frame 30: sampler fires again and replaces previous Top-5 cleanly
            assertTrue(PerfDetailProfiler.beginDrawCallSampleIfDue());
            PerfDetailProfiler.recordBlockDrawCalls(9, "mend-projector", 42);
            PerfDetailProfiler.endDrawCallSample();
            PerfDetailProfiler.endFrame();

            assertEquals(1, PerfDetailProfiler.topDrawBlockCount());
            assertEquals("mend-projector", PerfDetailProfiler.topDrawBlockName(0));
            assertEquals(1, PerfDetailProfiler.topDrawBlockInstances(0));
            assertEquals(42, PerfDetailProfiler.topDrawBlockCalls(0));
            assertEquals(42, PerfDetailProfiler.lastTotalDrawCalls());

            // Disable clears everything
            PerfDetailProfiler.setEnabled(false);
            assertFalse(PerfDetailProfiler.hasDrawCallSample());
            assertEquals(0, PerfDetailProfiler.topDrawBlockCount());
            assertEquals(0, PerfDetailProfiler.lastTotalDrawCalls());
        }finally{
            PerfDetailProfiler.setEnabled(false);
        }
    }
}
