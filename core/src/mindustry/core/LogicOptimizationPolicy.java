package mindustry.core;

import java.util.HashMap;

/**
 * Pure-Java policy, zero-GC coarse spatial presence grid, and multiplayer max-mode arbiter
 * for tiered building-logic (green bar / buildingUpdate) optimization.
 *
 * <p>Three user-selectable modes:
 * <ul>
 *   <li>{@link #MODE_OFF} (0, default): 100% vanilla building update logic.</li>
 *   <li>{@link #MODE_STANDARD} (1): Imperceptible, behavior-preserving optimizations
 *       (short-backoff jammed conveyors/conduits with immediate event wakeups, 100% equivalent
 *       coarse-grid no-enemy/no-damage short-circuits for turrets & menders, and short blocked-dump backoff).</li>
 *   <li>{@link #MODE_AGGRESSIVE} (2): Stronger CPU reduction for low-end devices / massive bases
 *       (deeper jammed logistics backoff, 2x idle turret polling interval when no target is locked,
 *       longer blocked dump backoff, and 2x steady-state overdrive scan period with matching boost duration
 *       so overdrive never drops).</li>
 * </ul>
 *
 * <p>Intentionally free of Arc/Mindustry runtime dependencies and Java 8+ API 24 methods
 * so it remains Android minSdk 21 compatible and directly unit-testable on the JVM.
 */
public final class LogicOptimizationPolicy{

    public static final int MODE_OFF = 0;
    public static final int MODE_STANDARD = 1;
    public static final int MODE_AGGRESSIVE = 2;

    /** Coarse spatial cell size in tiles (16x16 tiles = 128x128 world units). */
    public static final int COARSE_CELL_TILES = 16;
    public static final int COARSE_CELL_SHIFT = 4;
    public static final float TILE_SIZE = 8f;
    public static final float COARSE_CELL_WORLD = COARSE_CELL_TILES * TILE_SIZE;

    /**
     * Conservative safety margin (8 tiles = 64 world units) added to coarse-grid hostile queries.
     * Covers maximum fast-unit movement between unit-grid refreshes plus largest unit hit radius.
     */
    public static final float HOSTILE_QUERY_MARGIN_WORLD = 64f;
    /** Safety margin (3 tiles = 24 world units) for multi-tile building damage queries. */
    public static final float BUILDING_QUERY_MARGIN_WORLD = 24f;

    /** Jammed conveyor / stagnant conduit backoff frames. */
    public static final int STANDARD_LOGISTICS_BACKOFF_FRAMES = 4;
    public static final int AGGRESSIVE_LOGISTICS_BACKOFF_FRAMES = 12;

    /** Blocked full crafter / drill dump() backoff frames. */
    public static final int STANDARD_DUMP_BACKOFF_FRAMES = 4;
    public static final int AGGRESSIVE_DUMP_BACKOFF_FRAMES = 10;

    /** Idle or downstream-blocked unloader backoff frames. */
    public static final int STANDARD_UNLOADER_BACKOFF_FRAMES = 8;
    public static final int AGGRESSIVE_UNLOADER_BACKOFF_FRAMES = 16;

    /** Downstream-blocked item/liquid bridge backoff frames. */
    public static final int STANDARD_BRIDGE_BACKOFF_FRAMES = 6;
    public static final int AGGRESSIVE_BRIDGE_BACKOFF_FRAMES = 14;

    /** Empty idle item/liquid bridge backoff frames (instant wakeup on item/liquid arrival or link change). */
    public static final int STANDARD_EMPTY_BRIDGE_BACKOFF_FRAMES = 15;
    public static final int AGGRESSIVE_EMPTY_BRIDGE_BACKOFF_FRAMES = 30;

    /** Steady-state idle mend-projector backoff frames while charging below reload (0-frame drift per-tick guard). */
    public static final int STANDARD_MEND_BACKOFF_FRAMES = 15;
    public static final int AGGRESSIVE_MEND_BACKOFF_FRAMES = 30;

    /** Jammed junction backoff frames (only entered when all non-empty lanes are ready and blocked). */
    public static final int STANDARD_JUNCTION_BACKOFF_FRAMES = 6;
    public static final int AGGRESSIVE_JUNCTION_BACKOFF_FRAMES = 14;

    /** Full & downstream-blocked pump / water-extractor backoff frames. */
    public static final int STANDARD_PUMP_BACKOFF_FRAMES = 8;
    public static final int AGGRESSIVE_PUMP_BACKOFF_FRAMES = 16;

    /** Full & output-blocked or unconfigured idle landing-pad backoff frames. */
    public static final int STANDARD_LANDING_PAD_BACKOFF_FRAMES = 8;
    public static final int AGGRESSIVE_LANDING_PAD_BACKOFF_FRAMES = 16;

    /** Steady-state force/overdrive projector fast-path backoff frames (0-frame drift per-tick guard). */
    public static final int STANDARD_PROJECTOR_BACKOFF_FRAMES = 15;
    public static final int AGGRESSIVE_PROJECTOR_BACKOFF_FRAMES = 30;

    /**
     * Idle no-target settled turret backoff frames.
     * Standard: 4 skipped + 1 active = 5-tick cadence (divides vanilla targetInterval 20 evenly).
     * Aggressive: 9 skipped + 1 active = 10-tick cadence (divides 2x targetInterval 40 evenly).
     */
    public static final int STANDARD_IDLE_TURRET_BACKOFF_FRAMES = 4;
    public static final int AGGRESSIVE_IDLE_TURRET_BACKOFF_FRAMES = 9;

    /** Idle (no-target) turret target search interval multipliers. */
    public static final float STANDARD_IDLE_TURRET_MULTIPLIER = 1f;
    public static final float AGGRESSIVE_IDLE_TURRET_MULTIPLIER = 2f;

    /** Overdrive projector reload multipliers (kept at 1x vanilla speed across all modes). */
    public static final float STANDARD_OVERDRIVE_RELOAD_MULTIPLIER = 1f;
    public static final float AGGRESSIVE_OVERDRIVE_RELOAD_MULTIPLIER = 1f;

    /** Periodic refresh cadences (in simulation ticks) for the coarse spatial presence grid. */
    public static final int STANDARD_UNIT_GRID_REFRESH_TICKS = 8;
    public static final int AGGRESSIVE_UNIT_GRID_REFRESH_TICKS = 10;
    public static final int STANDARD_BUILDING_GRID_REFRESH_TICKS = 60;
    public static final int AGGRESSIVE_BUILDING_GRID_REFRESH_TICKS = 90;
    /** Minimum interval between debounced full building-grid refreshes during heavy combat destruction. */
    public static final int MIN_DIRTY_BUILDING_REFRESH_TICKS = 20;

    private LogicOptimizationPolicy(){
    }

    public static int clampMode(int mode){
        if(mode <= MODE_OFF) return MODE_OFF;
        if(mode >= MODE_AGGRESSIVE) return MODE_AGGRESSIVE;
        return MODE_STANDARD;
    }

    public static boolean isEnabled(int mode){
        return clampMode(mode) != MODE_OFF;
    }

    public static int parseMode(String raw, int fallback){
        if(raw == null) return clampMode(fallback);
        String trimmed = raw.trim();
        if(trimmed.isEmpty()) return clampMode(fallback);
        try{
            return clampMode(Integer.parseInt(trimmed));
        }catch(NumberFormatException ignored){
            return clampMode(fallback);
        }
    }

    public static int getJammedConveyorBackoffFrames(int mode){
        int m = clampMode(mode);
        if(m == MODE_STANDARD) return STANDARD_LOGISTICS_BACKOFF_FRAMES;
        if(m == MODE_AGGRESSIVE) return AGGRESSIVE_LOGISTICS_BACKOFF_FRAMES;
        return 0;
    }

    public static int getStagnantConduitBackoffFrames(int mode){
        int m = clampMode(mode);
        if(m == MODE_STANDARD) return STANDARD_LOGISTICS_BACKOFF_FRAMES;
        if(m == MODE_AGGRESSIVE) return AGGRESSIVE_LOGISTICS_BACKOFF_FRAMES;
        return 0;
    }

    public static int getBlockedDumpBackoffFrames(int mode){
        int m = clampMode(mode);
        if(m == MODE_STANDARD) return STANDARD_DUMP_BACKOFF_FRAMES;
        if(m == MODE_AGGRESSIVE) return AGGRESSIVE_DUMP_BACKOFF_FRAMES;
        return 0;
    }

    public static int getIdleUnloaderBackoffFrames(int mode){
        int m = clampMode(mode);
        if(m == MODE_STANDARD) return STANDARD_UNLOADER_BACKOFF_FRAMES;
        if(m == MODE_AGGRESSIVE) return AGGRESSIVE_UNLOADER_BACKOFF_FRAMES;
        return 0;
    }

    public static int getIdleBridgeBackoffFrames(int mode){
        int m = clampMode(mode);
        if(m == MODE_STANDARD) return STANDARD_BRIDGE_BACKOFF_FRAMES;
        if(m == MODE_AGGRESSIVE) return AGGRESSIVE_BRIDGE_BACKOFF_FRAMES;
        return 0;
    }

    public static int getEmptyBridgeBackoffFrames(int mode){
        int m = clampMode(mode);
        if(m == MODE_STANDARD) return STANDARD_EMPTY_BRIDGE_BACKOFF_FRAMES;
        if(m == MODE_AGGRESSIVE) return AGGRESSIVE_EMPTY_BRIDGE_BACKOFF_FRAMES;
        return 0;
    }

    public static int getIdleMendBackoffFrames(int mode){
        int m = clampMode(mode);
        if(m == MODE_STANDARD) return STANDARD_MEND_BACKOFF_FRAMES;
        if(m == MODE_AGGRESSIVE) return AGGRESSIVE_MEND_BACKOFF_FRAMES;
        return 0;
    }

    public static int getJammedJunctionBackoffFrames(int mode){
        int m = clampMode(mode);
        if(m == MODE_STANDARD) return STANDARD_JUNCTION_BACKOFF_FRAMES;
        if(m == MODE_AGGRESSIVE) return AGGRESSIVE_JUNCTION_BACKOFF_FRAMES;
        return 0;
    }

    public static int getBlockedPumpBackoffFrames(int mode){
        int m = clampMode(mode);
        if(m == MODE_STANDARD) return STANDARD_PUMP_BACKOFF_FRAMES;
        if(m == MODE_AGGRESSIVE) return AGGRESSIVE_PUMP_BACKOFF_FRAMES;
        return 0;
    }

    public static int getBlockedLandingPadBackoffFrames(int mode){
        int m = clampMode(mode);
        if(m == MODE_STANDARD) return STANDARD_LANDING_PAD_BACKOFF_FRAMES;
        if(m == MODE_AGGRESSIVE) return AGGRESSIVE_LANDING_PAD_BACKOFF_FRAMES;
        return 0;
    }

    public static int getSteadyProjectorBackoffFrames(int mode){
        int m = clampMode(mode);
        if(m == MODE_STANDARD) return STANDARD_PROJECTOR_BACKOFF_FRAMES;
        if(m == MODE_AGGRESSIVE) return AGGRESSIVE_PROJECTOR_BACKOFF_FRAMES;
        return 0;
    }

    public static int getIdleTurretBackoffFrames(int mode){
        int m = clampMode(mode);
        if(m == MODE_STANDARD) return STANDARD_IDLE_TURRET_BACKOFF_FRAMES;
        if(m == MODE_AGGRESSIVE) return AGGRESSIVE_IDLE_TURRET_BACKOFF_FRAMES;
        return 0;
    }

    public static int computeBackoffSkipPercent(int skips, int totalBuildings){
        if(skips <= 0 || totalBuildings <= 0) return 0;
        long pct = (skips * 100L) / totalBuildings;
        return pct >= 100L ? 100 : (int)pct;
    }

    public static boolean shouldSkipCooledIdleCrafterWork(int mode){
        return clampMode(mode) == MODE_AGGRESSIVE;
    }

    /** 100% behavior-equivalent spatial short-circuit enabled in both Standard and Aggressive modes. */
    public static boolean shouldUseCoarsePresenceShortCircuit(int mode){
        return clampMode(mode) != MODE_OFF;
    }

    public static float getIdleTurretTargetIntervalMultiplier(int mode){
        return clampMode(mode) == MODE_AGGRESSIVE ? AGGRESSIVE_IDLE_TURRET_MULTIPLIER : STANDARD_IDLE_TURRET_MULTIPLIER;
    }

    public static float getOverdriveReloadMultiplier(int mode){
        return clampMode(mode) == MODE_AGGRESSIVE ? AGGRESSIVE_OVERDRIVE_RELOAD_MULTIPLIER : STANDARD_OVERDRIVE_RELOAD_MULTIPLIER;
    }

    public static int getUnitGridRefreshIntervalTicks(int mode){
        int m = clampMode(mode);
        if(m == MODE_STANDARD) return STANDARD_UNIT_GRID_REFRESH_TICKS;
        if(m == MODE_AGGRESSIVE) return AGGRESSIVE_UNIT_GRID_REFRESH_TICKS;
        return 0;
    }

    public static int getBuildingGridRefreshIntervalTicks(int mode){
        int m = clampMode(mode);
        if(m == MODE_STANDARD) return STANDARD_BUILDING_GRID_REFRESH_TICKS;
        if(m == MODE_AGGRESSIVE) return AGGRESSIVE_BUILDING_GRID_REFRESH_TICKS;
        return 0;
    }

    public static int getMinDirtyBuildingRefreshTicks(int mode){
        return isEnabled(mode) ? MIN_DIRTY_BUILDING_REFRESH_TICKS : 0;
    }

    /**
     * Zero-GC coarse spatial presence bitmask grid (16x16 tiles per cell).
     * Exact per-team bitmasks for team IDs 0..63; conservative fallback flags for team IDs >= 64
     * so queries never produce false negatives for any team.
     */
    public static final class CoarsePresenceGrid{
        private int gridW = 0;
        private int gridH = 0;
        private int cellCount = 0;

        private long[] groundUnitMask = new long[0];
        private long[] airUnitMask = new long[0];
        private long[] nextGroundUnitMask = new long[0];
        private long[] nextAirUnitMask = new long[0];
        private long[] buildingMask = new long[0];
        private long[] damagedBuildingMask = new long[0];
        private long[] nextBuildingMask = new long[0];
        private long[] nextDamagedBuildingMask = new long[0];

        private boolean[] groundHighTeam = new boolean[0];
        private boolean[] airHighTeam = new boolean[0];
        private boolean[] nextGroundHighTeam = new boolean[0];
        private boolean[] nextAirHighTeam = new boolean[0];
        private boolean[] buildingHighTeam = new boolean[0];
        private boolean[] damagedHighTeam = new boolean[0];
        private boolean[] nextBuildingHighTeam = new boolean[0];
        private boolean[] nextDamagedHighTeam = new boolean[0];

        private boolean unitDataReady = false;
        private boolean buildingDataReady = false;
        private boolean stagingUnitActive = false;
        private boolean stagingBuildingActive = false;

        public void resize(int worldTilesW, int worldTilesH){
            int newW = Math.max(1, (worldTilesW + COARSE_CELL_TILES - 1) >> COARSE_CELL_SHIFT);
            int newH = Math.max(1, (worldTilesH + COARSE_CELL_TILES - 1) >> COARSE_CELL_SHIFT);
            int newCount = newW * newH;

            if(newW != gridW || newH != gridH || groundUnitMask.length < newCount){
                gridW = newW;
                gridH = newH;
                cellCount = newCount;

                groundUnitMask = new long[newCount];
                airUnitMask = new long[newCount];
                nextGroundUnitMask = new long[newCount];
                nextAirUnitMask = new long[newCount];
                buildingMask = new long[newCount];
                damagedBuildingMask = new long[newCount];
                nextBuildingMask = new long[newCount];
                nextDamagedBuildingMask = new long[newCount];

                groundHighTeam = new boolean[newCount];
                airHighTeam = new boolean[newCount];
                nextGroundHighTeam = new boolean[newCount];
                nextAirHighTeam = new boolean[newCount];
                buildingHighTeam = new boolean[newCount];
                damagedHighTeam = new boolean[newCount];
                nextBuildingHighTeam = new boolean[newCount];
                nextDamagedHighTeam = new boolean[newCount];
            }else{
                clearAll();
            }
            unitDataReady = false;
            buildingDataReady = false;
            stagingUnitActive = false;
            stagingBuildingActive = false;
        }

        public void clearAll(){
            clearUnits();
            clearBuildings();
        }

        public void clearUnits(){
            for(int i = 0; i < cellCount; i++){
                groundUnitMask[i] = 0L;
                airUnitMask[i] = 0L;
                groundHighTeam[i] = false;
                airHighTeam[i] = false;
            }
            unitDataReady = false;
            stagingUnitActive = false;
        }

        public void clearBuildings(){
            for(int i = 0; i < cellCount; i++){
                buildingMask[i] = 0L;
                damagedBuildingMask[i] = 0L;
                buildingHighTeam[i] = false;
                damagedHighTeam[i] = false;
            }
            buildingDataReady = false;
            stagingBuildingActive = false;
        }

        /** Starts a double-buffered synchronous unit rebuild without interrupting active queries. */
        public void beginUnitRebuild(){
            for(int i = 0; i < cellCount; i++){
                nextGroundUnitMask[i] = 0L;
                nextAirUnitMask[i] = 0L;
                nextGroundHighTeam[i] = false;
                nextAirHighTeam[i] = false;
            }
            stagingUnitActive = true;
        }

        public void markStagingUnit(int teamId, float worldX, float worldY, boolean grounded){
            if(cellCount <= 0 || !stagingUnitActive) return;
            int idx = worldToCellIndex(worldX, worldY);
            if(teamId >= 0 && teamId < 64){
                long bit = 1L << teamId;
                if(grounded){
                    nextGroundUnitMask[idx] |= bit;
                }else{
                    nextAirUnitMask[idx] |= bit;
                }
            }else{
                if(grounded){
                    nextGroundHighTeam[idx] = true;
                }else{
                    nextAirHighTeam[idx] = true;
                }
            }
        }

        /** Atomically swaps the completed staging buffer into the active unit presence buffer. */
        public void commitUnitRebuild(){
            if(!stagingUnitActive) return;
            swapUnitBuffers();
            stagingUnitActive = false;
            unitDataReady = true;
        }

        public boolean isStagingUnitActive(){
            return stagingUnitActive;
        }

        public void cancelUnitRebuild(){
            stagingUnitActive = false;
        }

        private void swapUnitBuffers(){
            long[] tmpGround = groundUnitMask;
            groundUnitMask = nextGroundUnitMask;
            nextGroundUnitMask = tmpGround;

            long[] tmpAir = airUnitMask;
            airUnitMask = nextAirUnitMask;
            nextAirUnitMask = tmpAir;

            boolean[] tmpGroundHigh = groundHighTeam;
            groundHighTeam = nextGroundHighTeam;
            nextGroundHighTeam = tmpGroundHigh;

            boolean[] tmpAirHigh = airHighTeam;
            airHighTeam = nextAirHighTeam;
            nextAirHighTeam = tmpAirHigh;
        }

        /** Starts a double-buffered chunked building rebuild without interrupting active queries. */
        public void beginBuildingRebuild(){
            for(int i = 0; i < cellCount; i++){
                nextBuildingMask[i] = 0L;
                nextDamagedBuildingMask[i] = 0L;
                nextBuildingHighTeam[i] = false;
                nextDamagedHighTeam[i] = false;
            }
            stagingBuildingActive = true;
        }

        public void markStagingBuilding(int teamId, int tileX, int tileY, boolean damaged){
            if(cellCount <= 0 || !stagingBuildingActive) return;
            int idx = tileToCellIndex(tileX, tileY);
            if(teamId >= 0 && teamId < 64){
                long bit = 1L << teamId;
                nextBuildingMask[idx] |= bit;
                if(damaged){
                    nextDamagedBuildingMask[idx] |= bit;
                }
            }else{
                nextBuildingHighTeam[idx] = true;
                if(damaged){
                    nextDamagedHighTeam[idx] = true;
                }
            }
        }

        /** Atomically swaps the completed staging buffer into the active building presence buffer. */
        public void commitBuildingRebuild(){
            if(!stagingBuildingActive) return;
            swapBuildingBuffers();
            stagingBuildingActive = false;
            buildingDataReady = true;
        }

        private void swapBuildingBuffers(){
            long[] tmpMask = buildingMask;
            buildingMask = nextBuildingMask;
            nextBuildingMask = tmpMask;

            long[] tmpDamaged = damagedBuildingMask;
            damagedBuildingMask = nextDamagedBuildingMask;
            nextDamagedBuildingMask = tmpDamaged;

            boolean[] tmpHigh = buildingHighTeam;
            buildingHighTeam = nextBuildingHighTeam;
            nextBuildingHighTeam = tmpHigh;

            boolean[] tmpDamagedHigh = damagedHighTeam;
            damagedHighTeam = nextDamagedHighTeam;
            nextDamagedHighTeam = tmpDamagedHigh;
        }

        public boolean isStagingBuildingActive(){
            return stagingBuildingActive;
        }

        public void cancelBuildingRebuild(){
            stagingBuildingActive = false;
        }

        public void setUnitDataReady(boolean ready){
            this.unitDataReady = ready;
        }

        public void setBuildingDataReady(boolean ready){
            this.buildingDataReady = ready;
        }

        public boolean isUnitDataReady(){
            return unitDataReady;
        }

        public boolean isBuildingDataReady(){
            return buildingDataReady;
        }

        public void markUnit(int teamId, float worldX, float worldY, boolean grounded){
            if(cellCount <= 0) return;
            int idx = worldToCellIndex(worldX, worldY);
            if(teamId >= 0 && teamId < 64){
                long bit = 1L << teamId;
                if(grounded){
                    groundUnitMask[idx] |= bit;
                    if(stagingUnitActive){
                        nextGroundUnitMask[idx] |= bit;
                    }
                }else{
                    airUnitMask[idx] |= bit;
                    if(stagingUnitActive){
                        nextAirUnitMask[idx] |= bit;
                    }
                }
            }else{
                if(grounded){
                    groundHighTeam[idx] = true;
                    if(stagingUnitActive){
                        nextGroundHighTeam[idx] = true;
                    }
                }else{
                    airHighTeam[idx] = true;
                    if(stagingUnitActive){
                        nextAirHighTeam[idx] = true;
                    }
                }
            }
        }

        public void markBuilding(int teamId, int tileX, int tileY, boolean damaged){
            if(cellCount <= 0) return;
            int idx = tileToCellIndex(tileX, tileY);
            if(teamId >= 0 && teamId < 64){
                long bit = 1L << teamId;
                buildingMask[idx] |= bit;
                if(damaged){
                    damagedBuildingMask[idx] |= bit;
                }
                if(stagingBuildingActive){
                    nextBuildingMask[idx] |= bit;
                    if(damaged){
                        nextDamagedBuildingMask[idx] |= bit;
                    }
                }
            }else{
                buildingHighTeam[idx] = true;
                if(damaged){
                    damagedHighTeam[idx] = true;
                }
                if(stagingBuildingActive){
                    nextBuildingHighTeam[idx] = true;
                    if(damaged){
                        nextDamagedHighTeam[idx] = true;
                    }
                }
            }
        }

        public void markBuildingDamaged(int teamId, int tileX, int tileY){
            if(cellCount <= 0) return;
            int idx = tileToCellIndex(tileX, tileY);
            if(teamId >= 0 && teamId < 64){
                long bit = 1L << teamId;
                buildingMask[idx] |= bit;
                damagedBuildingMask[idx] |= bit;
                if(stagingBuildingActive){
                    nextBuildingMask[idx] |= bit;
                    nextDamagedBuildingMask[idx] |= bit;
                }
            }else{
                buildingHighTeam[idx] = true;
                damagedHighTeam[idx] = true;
                if(stagingBuildingActive){
                    nextBuildingHighTeam[idx] = true;
                    nextDamagedHighTeam[idx] = true;
                }
            }
        }

        /**
         * Conservative O(cells-in-range) check for whether ANY potential hostile unit or building
         * exists within {@code rangeWorld + HOSTILE_QUERY_MARGIN_WORLD}.
         *
         * @param neutralDerelictTeamId team ID ignored as non-hostile (Team.derelict.id = 0), or -1 if none.
         */
        public boolean hasPotentialHostile(
            int myTeamId,
            int neutralDerelictTeamId,
            float worldX,
            float worldY,
            float rangeWorld,
            boolean targetGround,
            boolean targetAir,
            boolean targetBlocks
        ){
            if(cellCount <= 0) return true;
            if((targetGround || targetAir) && !unitDataReady) return true;
            if(targetBlocks && !buildingDataReady) return true;
            if(!targetGround && !targetAir && !targetBlocks) return false;

            float r = (rangeWorld < 0f ? 0f : rangeWorld) + HOSTILE_QUERY_MARGIN_WORLD;
            int minCx = clampCellX(fastFloor((worldX - r) / COARSE_CELL_WORLD));
            int maxCx = clampCellX(fastFloor((worldX + r) / COARSE_CELL_WORLD));
            int minCy = clampCellY(fastFloor((worldY - r) / COARSE_CELL_WORLD));
            int maxCy = clampCellY(fastFloor((worldY + r) / COARSE_CELL_WORLD));

            boolean highTeamSelf = myTeamId < 0 || myTeamId >= 64;
            long ignoredMask = 0L;
            if(!highTeamSelf){
                ignoredMask |= (1L << myTeamId);
            }
            if(neutralDerelictTeamId >= 0 && neutralDerelictTeamId < 64 && neutralDerelictTeamId != myTeamId){
                ignoredMask |= (1L << neutralDerelictTeamId);
            }
            long hostileMask = ~ignoredMask;

            for(int cy = minCy; cy <= maxCy; cy++){
                int row = cy * gridW;
                for(int cx = minCx; cx <= maxCx; cx++){
                    int idx = row + cx;
                    if(targetGround){
                        if(groundHighTeam[idx] || (groundUnitMask[idx] & hostileMask) != 0L) return true;
                    }
                    if(targetAir){
                        if(airHighTeam[idx] || (airUnitMask[idx] & hostileMask) != 0L) return true;
                    }
                    if(targetBlocks){
                        if(buildingHighTeam[idx] || (buildingMask[idx] & hostileMask) != 0L) return true;
                    }
                }
            }
            return false;
        }

        /**
         * Conservative check for whether ANY damaged building belonging to {@code teamId}
         * exists within {@code rangeWorld + BUILDING_QUERY_MARGIN_WORLD}.
         */
        public boolean hasDamagedTeamBuilding(int teamId, float worldX, float worldY, float rangeWorld){
            if(cellCount <= 0 || !buildingDataReady) return true;

            float r = (rangeWorld < 0f ? 0f : rangeWorld) + BUILDING_QUERY_MARGIN_WORLD;
            int minCx = clampCellX(fastFloor((worldX - r) / COARSE_CELL_WORLD));
            int maxCx = clampCellX(fastFloor((worldX + r) / COARSE_CELL_WORLD));
            int minCy = clampCellY(fastFloor((worldY - r) / COARSE_CELL_WORLD));
            int maxCy = clampCellY(fastFloor((worldY + r) / COARSE_CELL_WORLD));

            boolean highTeam = teamId < 0 || teamId >= 64;
            long teamBit = highTeam ? 0L : (1L << teamId);

            for(int cy = minCy; cy <= maxCy; cy++){
                int row = cy * gridW;
                for(int cx = minCx; cx <= maxCx; cx++){
                    int idx = row + cx;
                    if(highTeam){
                        if(damagedHighTeam[idx]) return true;
                    }else{
                        if((damagedBuildingMask[idx] & teamBit) != 0L) return true;
                    }
                }
            }
            return false;
        }

        private int worldToCellIndex(float worldX, float worldY){
            int cx = clampCellX(fastFloor(worldX / COARSE_CELL_WORLD));
            int cy = clampCellY(fastFloor(worldY / COARSE_CELL_WORLD));
            return cy * gridW + cx;
        }

        private int tileToCellIndex(int tileX, int tileY){
            int cx = clampCellX(tileX >> COARSE_CELL_SHIFT);
            int cy = clampCellY(tileY >> COARSE_CELL_SHIFT);
            return cy * gridW + cx;
        }

        private int clampCellX(int cx){
            if(cx < 0) return 0;
            if(cx >= gridW) return gridW - 1;
            return cx;
        }

        private int clampCellY(int cy){
            if(cy < 0) return 0;
            if(cy >= gridH) return gridH - 1;
            return cy;
        }

        private static int fastFloor(float v){
            int i = (int)v;
            return v < i ? i - 1 : i;
        }
    }

    /**
     * Host-side multiplayer session arbiter: effective logic optimization mode is always
     * the maximum (most aggressive) mode requested by the host or any connected peer.
     */
    public static final class MultiplayerModeArbiter{
        private int hostMode = MODE_OFF;
        private final HashMap<String, Integer> peerModes = new HashMap<String, Integer>();

        public int reset(int newHostMode){
            peerModes.clear();
            hostMode = clampMode(newHostMode);
            return getEffectiveMode();
        }

        public int setHostMode(int newHostMode){
            hostMode = clampMode(newHostMode);
            return getEffectiveMode();
        }

        public int setPeerMode(String peerKey, int mode){
            if(peerKey == null || peerKey.isEmpty()){
                return getEffectiveMode();
            }
            peerModes.put(peerKey, clampMode(mode));
            return getEffectiveMode();
        }

        public int removePeer(String peerKey){
            if(peerKey != null){
                peerModes.remove(peerKey);
            }
            return getEffectiveMode();
        }

        public int getPeerCount(){
            return peerModes.size();
        }

        public int getEffectiveMode(){
            int max = hostMode;
            for(Integer v : peerModes.values()){
                if(v != null && v.intValue() > max){
                    max = v.intValue();
                }
            }
            return clampMode(max);
        }
    }
}
