package mindustry.core;

import mindustry.core.StateOptimizationPolicy.CompactIdSet;
import mindustry.core.StateOptimizationPolicy.MultiplayerModeArbiter;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class StateOptimizationPolicyTests{

    @Test
    public void modeOffPreservesExactVanillaStateUpdateBehavior(){
        int off = StateOptimizationPolicy.MODE_OFF;
        assertFalse(StateOptimizationPolicy.isEnabled(off));
        assertFalse(StateOptimizationPolicy.shouldOptimizeTeamStats(off));
        assertFalse(StateOptimizationPolicy.shouldOptimizeFogLocks(off));
        assertEquals(StateOptimizationPolicy.VANILLA_FOG_BUILD_CHUNKS, StateOptimizationPolicy.getFogBuildVisibilityChunks(off));
        assertEquals(StateOptimizationPolicy.VANILLA_FOG_DYNAMIC_INTERVAL_MS, StateOptimizationPolicy.getFogDynamicUpdateIntervalMs(off));
        assertFalse(StateOptimizationPolicy.shouldUseZeroGcPathCleanup(off));
        assertEquals(StateOptimizationPolicy.VANILLA_PATH_REFRESH_INTERVAL_MS, StateOptimizationPolicy.getPathfinderRefreshIntervalMs(off));
        assertFalse(StateOptimizationPolicy.shouldOptimizeGlobalSyncInternals(off));
        assertFalse(StateOptimizationPolicy.shouldOptimizeMacroAiInternals(off));
        assertFalse(StateOptimizationPolicy.shouldSkipIdleEnvAttrs(off));
        assertEquals(1, StateOptimizationPolicy.getBuildingGridRebuildChunks(off));
    }

    @Test
    public void standardIsLosslessAndAggressiveRelaxesOnlyApprovedSubsystems(){
        int std = StateOptimizationPolicy.MODE_STANDARD;
        int agg = StateOptimizationPolicy.MODE_AGGRESSIVE;

        assertTrue(StateOptimizationPolicy.isEnabled(std));
        assertTrue(StateOptimizationPolicy.isEnabled(agg));

        // Standard: all lossless internal wins enabled, vanilla fog & pathfinder cadences preserved.
        assertTrue(StateOptimizationPolicy.shouldOptimizeTeamStats(std));
        assertTrue(StateOptimizationPolicy.shouldOptimizeFogLocks(std));
        assertEquals(StateOptimizationPolicy.VANILLA_FOG_BUILD_CHUNKS, StateOptimizationPolicy.getFogBuildVisibilityChunks(std));
        assertEquals(StateOptimizationPolicy.VANILLA_FOG_DYNAMIC_INTERVAL_MS, StateOptimizationPolicy.getFogDynamicUpdateIntervalMs(std));
        assertTrue(StateOptimizationPolicy.shouldUseZeroGcPathCleanup(std));
        assertEquals(StateOptimizationPolicy.VANILLA_PATH_REFRESH_INTERVAL_MS, StateOptimizationPolicy.getPathfinderRefreshIntervalMs(std));
        assertTrue(StateOptimizationPolicy.shouldOptimizeGlobalSyncInternals(std));
        assertTrue(StateOptimizationPolicy.shouldOptimizeMacroAiInternals(std));
        assertTrue(StateOptimizationPolicy.shouldSkipIdleEnvAttrs(std));
        assertTrue(StateOptimizationPolicy.getBuildingGridRebuildChunks(std) > 1);

        // Aggressive: relaxed fog slicing/interval, longer pathfinder debounce, deeper grid chunking.
        assertTrue(StateOptimizationPolicy.getFogBuildVisibilityChunks(agg) > StateOptimizationPolicy.getFogBuildVisibilityChunks(std));
        assertTrue(StateOptimizationPolicy.getFogDynamicUpdateIntervalMs(agg) > StateOptimizationPolicy.getFogDynamicUpdateIntervalMs(std));
        assertTrue(StateOptimizationPolicy.getPathfinderRefreshIntervalMs(agg) > StateOptimizationPolicy.getPathfinderRefreshIntervalMs(std));
        assertTrue(StateOptimizationPolicy.getBuildingGridRebuildChunks(agg) > StateOptimizationPolicy.getBuildingGridRebuildChunks(std));
        assertTrue(StateOptimizationPolicy.shouldOptimizeGlobalSyncInternals(agg));
        assertTrue(StateOptimizationPolicy.shouldOptimizeMacroAiInternals(agg));
    }

    @Test
    public void clampParseAndPhaseOffsetStaySafeAndSpread(){
        assertEquals(StateOptimizationPolicy.MODE_OFF, StateOptimizationPolicy.clampMode(-3));
        assertEquals(StateOptimizationPolicy.MODE_STANDARD, StateOptimizationPolicy.clampMode(1));
        assertEquals(StateOptimizationPolicy.MODE_AGGRESSIVE, StateOptimizationPolicy.clampMode(50));

        assertEquals(StateOptimizationPolicy.MODE_STANDARD, StateOptimizationPolicy.parseMode("1", StateOptimizationPolicy.MODE_OFF));
        assertEquals(StateOptimizationPolicy.MODE_AGGRESSIVE, StateOptimizationPolicy.parseMode(" 2 ", StateOptimizationPolicy.MODE_OFF));
        assertEquals(StateOptimizationPolicy.MODE_OFF, StateOptimizationPolicy.parseMode("invalid", StateOptimizationPolicy.MODE_OFF));
        assertEquals(StateOptimizationPolicy.MODE_STANDARD, StateOptimizationPolicy.parseMode(null, StateOptimizationPolicy.MODE_STANDARD));

        float p1 = StateOptimizationPolicy.computeTeamPhaseOffset(1, 120f);
        float p2 = StateOptimizationPolicy.computeTeamPhaseOffset(2, 120f);
        float p3 = StateOptimizationPolicy.computeTeamPhaseOffset(3, 120f);
        assertTrue(p1 >= 0f && p1 < 120f);
        assertTrue(p2 >= 0f && p2 < 120f);
        assertTrue(p3 >= 0f && p3 < 120f);
        assertTrue(Math.abs(p1 - p2) > 1f);
        assertTrue(Math.abs(p2 - p3) > 1f);
        assertEquals(0f, StateOptimizationPolicy.computeTeamPhaseOffset(2, 0.5f), 0.0001f);
    }

    @Test
    public void compactIdSetDeduplicatesAndClearsCleanly(){
        CompactIdSet set = new CompactIdSet(256);
        assertEquals(0, set.size());
        assertFalse(set.add(-1));
        assertFalse(set.add(256));

        assertTrue(set.add(1));
        assertTrue(set.add(2));
        assertFalse(set.add(1));
        assertEquals(2, set.size());
        assertTrue(set.contains(1));
        assertTrue(set.contains(2));
        assertFalse(set.contains(3));

        set.clear();
        assertEquals(0, set.size());
        assertFalse(set.contains(1));
        assertTrue(set.add(1));
        assertEquals(1, set.size());
        assertEquals(1, set.get(0));
    }

    @Test
    public void multiplayerArbiterTracksHighestRequestedMode(){
        MultiplayerModeArbiter arbiter = new MultiplayerModeArbiter();
        assertEquals(StateOptimizationPolicy.MODE_OFF, arbiter.getEffectiveMode());

        assertEquals(StateOptimizationPolicy.MODE_STANDARD, arbiter.setPeerMode("p1", StateOptimizationPolicy.MODE_STANDARD));
        assertEquals(StateOptimizationPolicy.MODE_AGGRESSIVE, arbiter.setPeerMode("p2", StateOptimizationPolicy.MODE_AGGRESSIVE));
        assertEquals(2, arbiter.getPeerCount());

        assertEquals(StateOptimizationPolicy.MODE_STANDARD, arbiter.removePeer("p2"));
        assertEquals(StateOptimizationPolicy.MODE_AGGRESSIVE, arbiter.setHostMode(StateOptimizationPolicy.MODE_AGGRESSIVE));
        assertEquals(StateOptimizationPolicy.MODE_STANDARD, arbiter.setHostMode(StateOptimizationPolicy.MODE_OFF));
        assertEquals(StateOptimizationPolicy.MODE_OFF, arbiter.removePeer("p1"));
        assertEquals(StateOptimizationPolicy.MODE_STANDARD, arbiter.reset(StateOptimizationPolicy.MODE_STANDARD));
        assertEquals(0, arbiter.getPeerCount());
    }
}
