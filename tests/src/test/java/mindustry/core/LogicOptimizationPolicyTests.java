package mindustry.core;

import mindustry.core.LogicOptimizationPolicy.CoarsePresenceGrid;
import mindustry.core.LogicOptimizationPolicy.MultiplayerModeArbiter;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class LogicOptimizationPolicyTests{

    @Test
    public void modeOffPreservesExactVanillaBehavior(){
        int off = LogicOptimizationPolicy.MODE_OFF;
        assertFalse(LogicOptimizationPolicy.isEnabled(off));
        assertEquals(0, LogicOptimizationPolicy.getJammedConveyorBackoffFrames(off));
        assertEquals(0, LogicOptimizationPolicy.getStagnantConduitBackoffFrames(off));
        assertEquals(0, LogicOptimizationPolicy.getBlockedDumpBackoffFrames(off));
        assertEquals(0, LogicOptimizationPolicy.getIdleUnloaderBackoffFrames(off));
        assertEquals(0, LogicOptimizationPolicy.getIdleBridgeBackoffFrames(off));
        assertEquals(0, LogicOptimizationPolicy.getEmptyBridgeBackoffFrames(off));
        assertEquals(0, LogicOptimizationPolicy.getIdleMendBackoffFrames(off));
        assertEquals(0, LogicOptimizationPolicy.getJammedJunctionBackoffFrames(off));
        assertEquals(0, LogicOptimizationPolicy.getBlockedPumpBackoffFrames(off));
        assertEquals(0, LogicOptimizationPolicy.getBlockedLandingPadBackoffFrames(off));
        assertEquals(0, LogicOptimizationPolicy.getSteadyProjectorBackoffFrames(off));
        assertEquals(0, LogicOptimizationPolicy.getIdleTurretBackoffFrames(off));
        assertFalse(LogicOptimizationPolicy.shouldSkipCooledIdleCrafterWork(off));
        assertFalse(LogicOptimizationPolicy.shouldUseCoarsePresenceShortCircuit(off));
        assertEquals(1f, LogicOptimizationPolicy.getIdleTurretTargetIntervalMultiplier(off), 0.0001f);
        assertEquals(1f, LogicOptimizationPolicy.getOverdriveReloadMultiplier(off), 0.0001f);
        assertEquals(0, LogicOptimizationPolicy.getUnitGridRefreshIntervalTicks(off));
        assertEquals(0, LogicOptimizationPolicy.getBuildingGridRefreshIntervalTicks(off));
        assertEquals(0, LogicOptimizationPolicy.getMinDirtyBuildingRefreshTicks(off));
    }

    @Test
    public void standardVsAggressiveTiersAreMonotonicAndSafe(){
        int std = LogicOptimizationPolicy.MODE_STANDARD;
        int agg = LogicOptimizationPolicy.MODE_AGGRESSIVE;

        assertTrue(LogicOptimizationPolicy.isEnabled(std));
        assertTrue(LogicOptimizationPolicy.isEnabled(agg));

        // Standard mode: short backoff, equivalent spatial short-circuit, zero turret/overdrive slowdown.
        assertTrue(LogicOptimizationPolicy.getJammedConveyorBackoffFrames(std) > 0);
        assertTrue(LogicOptimizationPolicy.getStagnantConduitBackoffFrames(std) > 0);
        assertTrue(LogicOptimizationPolicy.getBlockedDumpBackoffFrames(std) > 0);
        assertTrue(LogicOptimizationPolicy.getIdleUnloaderBackoffFrames(std) > 0);
        assertTrue(LogicOptimizationPolicy.getIdleBridgeBackoffFrames(std) > 0);
        assertTrue(LogicOptimizationPolicy.getEmptyBridgeBackoffFrames(std) > LogicOptimizationPolicy.getIdleBridgeBackoffFrames(std));
        assertTrue(LogicOptimizationPolicy.getIdleMendBackoffFrames(std) > 0);
        assertTrue(LogicOptimizationPolicy.getJammedJunctionBackoffFrames(std) > 0);
        assertTrue(LogicOptimizationPolicy.getBlockedPumpBackoffFrames(std) > 0);
        assertTrue(LogicOptimizationPolicy.getBlockedLandingPadBackoffFrames(std) > 0);
        assertTrue(LogicOptimizationPolicy.getSteadyProjectorBackoffFrames(std) > 0);
        assertTrue(LogicOptimizationPolicy.getIdleTurretBackoffFrames(std) > 0);
        // Standard idle turret wake cycle evenly divides vanilla 20-tick targetInterval.
        assertEquals(0, 20 % (LogicOptimizationPolicy.getIdleTurretBackoffFrames(std) + 1));
        assertFalse(LogicOptimizationPolicy.shouldSkipCooledIdleCrafterWork(std));
        assertTrue(LogicOptimizationPolicy.shouldUseCoarsePresenceShortCircuit(std));
        assertEquals(1f, LogicOptimizationPolicy.getIdleTurretTargetIntervalMultiplier(std), 0.0001f);
        assertEquals(1f, LogicOptimizationPolicy.getOverdriveReloadMultiplier(std), 0.0001f);
        assertTrue(LogicOptimizationPolicy.getMinDirtyBuildingRefreshTicks(std) > 0);
        assertTrue(LogicOptimizationPolicy.getMinDirtyBuildingRefreshTicks(std) < LogicOptimizationPolicy.getBuildingGridRefreshIntervalTicks(std));

        // Aggressive mode: deeper backoff, cooled idle skip, 2x idle turret period; overdrive stays 1x vanilla speed.
        assertTrue(LogicOptimizationPolicy.getJammedConveyorBackoffFrames(agg) > LogicOptimizationPolicy.getJammedConveyorBackoffFrames(std));
        assertTrue(LogicOptimizationPolicy.getStagnantConduitBackoffFrames(agg) > LogicOptimizationPolicy.getStagnantConduitBackoffFrames(std));
        assertTrue(LogicOptimizationPolicy.getBlockedDumpBackoffFrames(agg) > LogicOptimizationPolicy.getBlockedDumpBackoffFrames(std));
        assertTrue(LogicOptimizationPolicy.getIdleUnloaderBackoffFrames(agg) > LogicOptimizationPolicy.getIdleUnloaderBackoffFrames(std));
        assertTrue(LogicOptimizationPolicy.getIdleBridgeBackoffFrames(agg) > LogicOptimizationPolicy.getIdleBridgeBackoffFrames(std));
        assertTrue(LogicOptimizationPolicy.getEmptyBridgeBackoffFrames(agg) > LogicOptimizationPolicy.getEmptyBridgeBackoffFrames(std));
        assertTrue(LogicOptimizationPolicy.getIdleMendBackoffFrames(agg) > LogicOptimizationPolicy.getIdleMendBackoffFrames(std));
        assertTrue(LogicOptimizationPolicy.getJammedJunctionBackoffFrames(agg) > LogicOptimizationPolicy.getJammedJunctionBackoffFrames(std));
        assertTrue(LogicOptimizationPolicy.getBlockedPumpBackoffFrames(agg) > LogicOptimizationPolicy.getBlockedPumpBackoffFrames(std));
        assertTrue(LogicOptimizationPolicy.getBlockedLandingPadBackoffFrames(agg) > LogicOptimizationPolicy.getBlockedLandingPadBackoffFrames(std));
        assertTrue(LogicOptimizationPolicy.getSteadyProjectorBackoffFrames(agg) > LogicOptimizationPolicy.getSteadyProjectorBackoffFrames(std));
        assertTrue(LogicOptimizationPolicy.getIdleTurretBackoffFrames(agg) > LogicOptimizationPolicy.getIdleTurretBackoffFrames(std));
        // Aggressive idle turret wake cycle evenly divides 40-tick (2x) targetInterval.
        assertEquals(0, 40 % (LogicOptimizationPolicy.getIdleTurretBackoffFrames(agg) + 1));
        assertTrue(LogicOptimizationPolicy.shouldSkipCooledIdleCrafterWork(agg));
        assertTrue(LogicOptimizationPolicy.shouldUseCoarsePresenceShortCircuit(agg));
        assertTrue(LogicOptimizationPolicy.getIdleTurretTargetIntervalMultiplier(agg) > 1f);
        assertEquals(1f, LogicOptimizationPolicy.getOverdriveReloadMultiplier(agg), 0.0001f);
        assertTrue(LogicOptimizationPolicy.getUnitGridRefreshIntervalTicks(agg) >= LogicOptimizationPolicy.getUnitGridRefreshIntervalTicks(std));
        assertTrue(LogicOptimizationPolicy.getBuildingGridRefreshIntervalTicks(agg) >= LogicOptimizationPolicy.getBuildingGridRefreshIntervalTicks(std));
        assertTrue(LogicOptimizationPolicy.getMinDirtyBuildingRefreshTicks(agg) > 0);
    }

    @Test
    public void backoffSkipPercentHandlesEdgesAndClamping(){
        assertEquals(0, LogicOptimizationPolicy.computeBackoffSkipPercent(0, 100));
        assertEquals(0, LogicOptimizationPolicy.computeBackoffSkipPercent(-5, 100));
        assertEquals(0, LogicOptimizationPolicy.computeBackoffSkipPercent(50, 0));
        assertEquals(0, LogicOptimizationPolicy.computeBackoffSkipPercent(50, -10));
        assertEquals(50, LogicOptimizationPolicy.computeBackoffSkipPercent(7413, 14826));
        assertEquals(100, LogicOptimizationPolicy.computeBackoffSkipPercent(20000, 14827));
        // Large counts must not overflow 32-bit int arithmetic.
        assertEquals(50, LogicOptimizationPolicy.computeBackoffSkipPercent(50_000_000, 100_000_000));
    }

    @Test
    public void clampAndParseModeHandleInvalidInput(){
        assertEquals(LogicOptimizationPolicy.MODE_OFF, LogicOptimizationPolicy.clampMode(-5));
        assertEquals(LogicOptimizationPolicy.MODE_STANDARD, LogicOptimizationPolicy.clampMode(1));
        assertEquals(LogicOptimizationPolicy.MODE_AGGRESSIVE, LogicOptimizationPolicy.clampMode(99));

        assertEquals(LogicOptimizationPolicy.MODE_STANDARD, LogicOptimizationPolicy.parseMode("1", LogicOptimizationPolicy.MODE_OFF));
        assertEquals(LogicOptimizationPolicy.MODE_AGGRESSIVE, LogicOptimizationPolicy.parseMode(" 2 ", LogicOptimizationPolicy.MODE_OFF));
        assertEquals(LogicOptimizationPolicy.MODE_AGGRESSIVE, LogicOptimizationPolicy.parseMode("42", LogicOptimizationPolicy.MODE_OFF));
        assertEquals(LogicOptimizationPolicy.MODE_OFF, LogicOptimizationPolicy.parseMode("bad", LogicOptimizationPolicy.MODE_OFF));
        assertEquals(LogicOptimizationPolicy.MODE_STANDARD, LogicOptimizationPolicy.parseMode(null, LogicOptimizationPolicy.MODE_STANDARD));
    }

    @Test
    public void coarsePresenceGridRespectsDomainTeamDerelictAndMargins(){
        CoarsePresenceGrid grid = new CoarsePresenceGrid();
        // Before resize / ready: always conservative true (zero false negatives).
        assertTrue(grid.hasPotentialHostile(1, 0, 100f, 100f, 160f, true, true, true));
        assertTrue(grid.hasDamagedTeamBuilding(1, 100f, 100f, 80f));

        grid.resize(256, 256); // 2048x2048 world units, 16x16 coarse cells
        grid.setUnitDataReady(true);
        grid.setBuildingDataReady(true);

        // Empty map -> no hostiles, no damaged ally buildings.
        assertFalse(grid.hasPotentialHostile(1, 0, 500f, 500f, 160f, true, true, true));
        assertFalse(grid.hasDamagedTeamBuilding(1, 500f, 500f, 80f));

        // Derelict (team 0) and friendly (team 1) entities must not trigger hostile detection.
        grid.markUnit(1, 500f, 500f, true);
        grid.markBuilding(0, 62, 62, false);
        grid.markBuilding(1, 62, 62, false);
        assertFalse(grid.hasPotentialHostile(1, 0, 500f, 500f, 160f, true, true, true));

        // Enemy (team 2) air unit only triggers air-capable turrets, not ground-only turrets.
        grid.markUnit(2, 520f, 520f, false);
        assertTrue(grid.hasPotentialHostile(1, 0, 500f, 500f, 160f, false, true, false));
        assertFalse(grid.hasPotentialHostile(1, 0, 500f, 500f, 160f, true, false, false));
        assertFalse(grid.hasPotentialHostile(1, 0, 500f, 500f, 160f, false, false, true));

        // Enemy ground unit triggers ground query and safety margin catches unit just outside nominal range.
        grid.clearUnits();
        grid.setUnitDataReady(true);
        grid.markUnit(2, 500f + 190f, 500f, true); // 190 > 160 range, but within 160 + 64 margin
        assertTrue(grid.hasPotentialHostile(1, 0, 500f, 500f, 160f, true, false, false));
        // Far away turret still short-circuits cleanly.
        assertFalse(grid.hasPotentialHostile(1, 0, 1800f, 1800f, 160f, true, true, true));

        // Enemy building triggers targetBlocks only.
        grid.markBuilding(2, 200, 200, false); // world (1600, 1600)
        assertTrue(grid.hasPotentialHostile(1, 0, 1600f, 1600f, 120f, false, false, true));
        assertFalse(grid.hasPotentialHostile(1, 0, 1600f, 1600f, 120f, true, true, false));

        // Damaged ally building triggers mender/heal-turret only for matching team.
        grid.markBuildingDamaged(1, 63, 63); // world ~504
        assertTrue(grid.hasDamagedTeamBuilding(1, 500f, 500f, 80f));
        assertFalse(grid.hasDamagedTeamBuilding(2, 500f, 500f, 80f));
        assertFalse(grid.hasDamagedTeamBuilding(1, 1600f, 1600f, 80f));

        // High team ID (>= 64) conservative fallback never misses.
        grid.markUnit(120, 1800f, 1800f, true);
        assertTrue(grid.hasPotentialHostile(1, 0, 1800f, 1800f, 80f, true, false, false));
        grid.markBuildingDamaged(120, 225, 225);
        assertTrue(grid.hasDamagedTeamBuilding(120, 1800f, 1800f, 80f));
    }

    @Test
    public void multiplayerArbiterAlwaysSelectsMostAggressiveConnectedMode(){
        MultiplayerModeArbiter arbiter = new MultiplayerModeArbiter();

        // Single host defaults to MODE_OFF.
        assertEquals(LogicOptimizationPolicy.MODE_OFF, arbiter.getEffectiveMode());

        // Host at OFF, client A joins with STANDARD -> session upgrades to STANDARD.
        assertEquals(LogicOptimizationPolicy.MODE_STANDARD, arbiter.setPeerMode("client-a", LogicOptimizationPolicy.MODE_STANDARD));

        // Client B joins with AGGRESSIVE -> session upgrades to AGGRESSIVE.
        assertEquals(LogicOptimizationPolicy.MODE_AGGRESSIVE, arbiter.setPeerMode("client-b", LogicOptimizationPolicy.MODE_AGGRESSIVE));
        assertEquals(2, arbiter.getPeerCount());

        // Client B leaves -> session drops back down to STANDARD (client A).
        assertEquals(LogicOptimizationPolicy.MODE_STANDARD, arbiter.removePeer("client-b"));

        // Host raises local mode to AGGRESSIVE -> session becomes AGGRESSIVE.
        assertEquals(LogicOptimizationPolicy.MODE_AGGRESSIVE, arbiter.setHostMode(LogicOptimizationPolicy.MODE_AGGRESSIVE));

        // Host lowers local mode back to OFF while client A is still STANDARD -> stays STANDARD.
        assertEquals(LogicOptimizationPolicy.MODE_STANDARD, arbiter.setHostMode(LogicOptimizationPolicy.MODE_OFF));

        // Client A switches to OFF -> session drops to OFF.
        assertEquals(LogicOptimizationPolicy.MODE_OFF, arbiter.setPeerMode("client-a", LogicOptimizationPolicy.MODE_OFF));

        // Session reset clears all peers and applies fresh host mode.
        arbiter.setPeerMode("client-c", LogicOptimizationPolicy.MODE_AGGRESSIVE);
        assertEquals(LogicOptimizationPolicy.MODE_STANDARD, arbiter.reset(LogicOptimizationPolicy.MODE_STANDARD));
        assertEquals(0, arbiter.getPeerCount());
    }

    @Test
    public void doubleBufferedBuildingRebuildWriteThroughPreservesLiveChanges(){
        CoarsePresenceGrid grid = new CoarsePresenceGrid();
        grid.resize(256, 256);
        grid.setUnitDataReady(true);
        grid.setBuildingDataReady(true);

        // Initial building at (20, 20) -> world (160, 160) for enemy team 2.
        grid.markBuilding(2, 20, 20, false);
        assertTrue(grid.hasPotentialHostile(1, 0, 160f, 160f, 80f, false, false, true));

        // Begin chunked rebuild (old building at (20, 20) was destroyed, not added to staging).
        grid.beginBuildingRebuild();
        assertTrue(grid.isStagingBuildingActive());
        // Active buffer still answers queries cleanly during staging.
        assertTrue(grid.hasPotentialHostile(1, 0, 160f, 160f, 80f, false, false, true));

        // Chunk loop marks a surviving enemy building at (100, 100) -> world (800, 800).
        grid.markStagingBuilding(2, 100, 100, false);

        // Mid-rebuild live event: ally team 1 building at (50, 50) -> world (400, 400) gets damaged!
        grid.markBuildingDamaged(1, 50, 50);
        // Immediately visible BEFORE commit:
        assertTrue(grid.hasDamagedTeamBuilding(1, 400f, 400f, 80f));

        // Commit swap: destroyed (20, 20) clears, staged (100, 100) active, AND live damaged (50, 50) preserved!
        grid.commitBuildingRebuild();
        assertFalse(grid.isStagingBuildingActive());
        assertFalse(grid.hasPotentialHostile(1, 0, 160f, 160f, 80f, false, false, true));
        assertTrue(grid.hasPotentialHostile(1, 0, 800f, 800f, 80f, false, false, true));
        assertTrue(grid.hasDamagedTeamBuilding(1, 400f, 400f, 80f));

        // Cancel mid-rebuild leaves live active buffer intact and clears staging flag.
        grid.beginBuildingRebuild();
        assertTrue(grid.isStagingBuildingActive());
        grid.cancelBuildingRebuild();
        assertFalse(grid.isStagingBuildingActive());
        assertTrue(grid.hasPotentialHostile(1, 0, 800f, 800f, 80f, false, false, true));
    }
}
