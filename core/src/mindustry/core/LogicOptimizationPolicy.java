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

        /**
         * Worker-thread Render-Overlap builder for unit presence staging arrays.
         * Touches ONLY {@code nextGroundUnitMask}/{@code nextAirUnitMask}/{@code nextGroundHighTeam}/{@code nextAirHighTeam}.
         * Caller must ensure no resize or synchronous staging runs concurrently and must call
         * {@link #commitAsyncUnitStaging()} on the main thread strictly after {@code awaitOverlapWave()}.
         */
        public boolean buildAsyncUnitStaging(
            short[] unitTeams,
            float[] unitX,
            float[] unitY,
            byte[] unitFlags,
            int unitCount,
            byte groundedFlagBit
        ){
            int cells = cellCount;
            int w = gridW;
            int h = gridH;
            if(cells <= 0 || w <= 0 || h <= 0) return false;

            long[] dstGround = nextGroundUnitMask;
            long[] dstAir = nextAirUnitMask;
            boolean[] dstGroundHigh = nextGroundHighTeam;
            boolean[] dstAirHigh = nextAirHighTeam;
            if(dstGround.length < cells || dstAir.length < cells || dstGroundHigh.length < cells || dstAirHigh.length < cells){
                return false;
            }

            for(int i = 0; i < cells; i++){
                dstGround[i] = 0L;
                dstAir[i] = 0L;
                dstGroundHigh[i] = false;
                dstAirHigh[i] = false;
            }

            int n = unitCount;
            if(unitTeams != null && unitX != null && unitY != null && unitFlags != null){
                if(n > unitTeams.length) n = unitTeams.length;
                if(n > unitX.length) n = unitX.length;
                if(n > unitY.length) n = unitY.length;
                if(n > unitFlags.length) n = unitFlags.length;
            }else{
                n = 0;
            }

            int maxCx = w - 1;
            int maxCy = h - 1;
            for(int i = 0; i < n; i++){
                int cx = fastFloor(unitX[i] / COARSE_CELL_WORLD);
                if(cx < 0) cx = 0;
                else if(cx > maxCx) cx = maxCx;

                int cy = fastFloor(unitY[i] / COARSE_CELL_WORLD);
                if(cy < 0) cy = 0;
                else if(cy > maxCy) cy = maxCy;

                int idx = cy * w + cx;
                int teamId = unitTeams[i];
                boolean grounded = (unitFlags[i] & groundedFlagBit) != 0;
                if(teamId >= 0 && teamId < 64){
                    long bit = 1L << teamId;
                    if(grounded){
                        dstGround[idx] |= bit;
                    }else{
                        dstAir[idx] |= bit;
                    }
                }else{
                    if(grounded){
                        dstGroundHigh[idx] = true;
                    }else{
                        dstAirHigh[idx] = true;
                    }
                }
            }
            return true;
        }

        /** Main-thread commit for {@link #buildAsyncUnitStaging} after the Render-Overlap wave completes. */
        public void commitAsyncUnitStaging(){
            if(cellCount <= 0) return;
            swapUnitBuffers();
            stagingUnitActive = false;
            unitDataReady = true;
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

        /**
         * Worker-thread Render-Overlap builder for building presence staging arrays.
         * Touches ONLY {@code nextBuildingMask}/{@code nextDamagedBuildingMask}/{@code nextBuildingHighTeam}/{@code nextDamagedHighTeam}.
         * Caller must ensure {@code stagingBuildingActive == false} and no resize runs concurrently, and must call
         * {@link #commitAsyncBuildingStaging()} on the main thread strictly after {@code awaitOverlapWave()}.
         */
        public boolean buildAsyncBuildingStaging(
            short[] buildingTeams,
            short[] buildingTileX,
            short[] buildingTileY,
            byte[] buildingFlags,
            int buildingCount,
            byte damagedFlagBit
        ){
            int cells = cellCount;
            int w = gridW;
            int h = gridH;
            if(cells <= 0 || w <= 0 || h <= 0) return false;

            long[] dstBuild = nextBuildingMask;
            long[] dstDamaged = nextDamagedBuildingMask;
            boolean[] dstBuildHigh = nextBuildingHighTeam;
            boolean[] dstDamagedHigh = nextDamagedHighTeam;
            if(dstBuild.length < cells || dstDamaged.length < cells || dstBuildHigh.length < cells || dstDamagedHigh.length < cells){
                return false;
            }

            for(int i = 0; i < cells; i++){
                dstBuild[i] = 0L;
                dstDamaged[i] = 0L;
                dstBuildHigh[i] = false;
                dstDamagedHigh[i] = false;
            }

            int n = buildingCount;
            if(buildingTeams != null && buildingTileX != null && buildingTileY != null && buildingFlags != null){
                if(n > buildingTeams.length) n = buildingTeams.length;
                if(n > buildingTileX.length) n = buildingTileX.length;
                if(n > buildingTileY.length) n = buildingTileY.length;
                if(n > buildingFlags.length) n = buildingFlags.length;
            }else{
                n = 0;
            }

            int maxCx = w - 1;
            int maxCy = h - 1;
            for(int i = 0; i < n; i++){
                int cx = buildingTileX[i] >> COARSE_CELL_SHIFT;
                if(cx < 0) cx = 0;
                else if(cx > maxCx) cx = maxCx;

                int cy = buildingTileY[i] >> COARSE_CELL_SHIFT;
                if(cy < 0) cy = 0;
                else if(cy > maxCy) cy = maxCy;

                int idx = cy * w + cx;
                int teamId = buildingTeams[i];
                boolean damaged = (buildingFlags[i] & damagedFlagBit) != 0;
                if(teamId >= 0 && teamId < 64){
                    long bit = 1L << teamId;
                    dstBuild[idx] |= bit;
                    if(damaged){
                        dstDamaged[idx] |= bit;
                    }
                }else{
                    dstBuildHigh[idx] = true;
                    if(damaged){
                        dstDamagedHigh[idx] = true;
                    }
                }
            }
            return true;
        }

        /** Main-thread commit for {@link #buildAsyncBuildingStaging} after the Render-Overlap wave completes. */
        public void commitAsyncBuildingStaging(){
            if(cellCount <= 0) return;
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
     * Zero-GC main-thread write-through delta log used while a Render-Overlap background
     * worker exclusively writes {@link CoarsePresenceGrid}'s staging arrays.
     *
     * <p>Any main-thread mutation arriving between {@code Logic.update()} end and next frame's
     * {@code awaitOverlapWave()} (e.g. multiplayer {@code NetClient.update()} block/unit packets)
     * is recorded here without touching the worker's {@code next*} buffers, then replayed onto the
     * newly swapped active buffers on commit.
     */
    public static final class AsyncWriteThroughBuffer{
        public static final int UNIT_CAPACITY = 128;
        public static final int BUILDING_CAPACITY = 128;

        private final int[] unitTeamIds = new int[UNIT_CAPACITY];
        private final float[] unitX = new float[UNIT_CAPACITY];
        private final float[] unitY = new float[UNIT_CAPACITY];
        private final boolean[] unitGrounded = new boolean[UNIT_CAPACITY];
        private int unitCount = 0;
        private boolean unitOverflow = false;

        private final int[] buildTeamIds = new int[BUILDING_CAPACITY];
        private final int[] buildTileX = new int[BUILDING_CAPACITY];
        private final int[] buildTileY = new int[BUILDING_CAPACITY];
        private final boolean[] buildDamaged = new boolean[BUILDING_CAPACITY];
        private int buildCount = 0;
        private boolean buildOverflow = false;
        private boolean buildDirtyDuringAsync = false;

        public void recordUnit(int teamId, float x, float y, boolean grounded){
            if(unitCount < UNIT_CAPACITY){
                int idx = unitCount++;
                unitTeamIds[idx] = teamId;
                unitX[idx] = x;
                unitY[idx] = y;
                unitGrounded[idx] = grounded;
            }else{
                unitOverflow = true;
            }
        }

        public void recordBuilding(int teamId, int tileX, int tileY, boolean damaged){
            if(buildCount < BUILDING_CAPACITY){
                int idx = buildCount++;
                buildTeamIds[idx] = teamId;
                buildTileX[idx] = tileX;
                buildTileY[idx] = tileY;
                buildDamaged[idx] = damaged;
            }else{
                buildOverflow = true;
            }
        }

        public void markBuildingDirtyDuringAsync(){
            buildDirtyDuringAsync = true;
        }

        /**
         * Replays buffered unit mutations onto {@code grid} and clears the unit log.
         * @return {@code true} if the log overflowed and the caller should schedule a follow-up refresh.
         */
        public boolean replayUnits(CoarsePresenceGrid grid){
            boolean overflow = unitOverflow;
            if(grid != null){
                for(int i = 0; i < unitCount; i++){
                    grid.markUnit(unitTeamIds[i], unitX[i], unitY[i], unitGrounded[i]);
                }
            }
            clearUnits();
            return overflow;
        }

        /**
         * Replays buffered building mutations onto {@code grid} and clears the building log.
         * @return {@code true} if the log overflowed or a block destruction/team change occurred
         *         during the async window, indicating building presence remains dirty.
         */
        public boolean replayBuildings(CoarsePresenceGrid grid){
            boolean needsFollowUp = buildOverflow || buildDirtyDuringAsync;
            if(grid != null){
                for(int i = 0; i < buildCount; i++){
                    grid.markBuilding(buildTeamIds[i], buildTileX[i], buildTileY[i], buildDamaged[i]);
                }
            }
            clearBuildings();
            return needsFollowUp;
        }

        public void clearUnits(){
            unitCount = 0;
            unitOverflow = false;
        }

        public void clearBuildings(){
            buildCount = 0;
            buildOverflow = false;
            buildDirtyDuringAsync = false;
        }

        public void clearAll(){
            clearUnits();
            clearBuildings();
        }

        public int getUnitCount(){
            return unitCount;
        }

        public int getBuildingCount(){
            return buildCount;
        }

        public boolean isUnitOverflow(){
            return unitOverflow;
        }

        public boolean isBuildingOverflow(){
            return buildOverflow;
        }

        public boolean isBuildingDirtyDuringAsync(){
            return buildDirtyDuringAsync;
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
