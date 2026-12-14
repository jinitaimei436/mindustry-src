package mindustry.ai.tactical;

import arc.struct.*;
import mindustry.ai.types.*;
import mindustry.content.*;
import mindustry.core.parallel.*;
import mindustry.entities.bullet.*;
import mindustry.game.*;
import mindustry.game.Teams.*;
import mindustry.game.logistics.*;
import mindustry.game.troops.*;
import mindustry.gen.*;
import mindustry.world.*;
import mindustry.world.blocks.*;
import mindustry.world.blocks.campaign.*;
import mindustry.world.blocks.defense.*;
import mindustry.world.blocks.defense.turrets.*;
import mindustry.world.blocks.distribution.*;
import mindustry.world.blocks.power.*;
import mindustry.world.blocks.storage.*;
import mindustry.world.blocks.units.*;

import static mindustry.Vars.*;

/**
 * Time-sliced world perception scanner feeding {@link TacticalFieldGrid} for an AI team.
 *
 * Spreads terrain passability, hostile building/turret threat rasterization, and living hostile
 * unit scanning across a 30-frame (~0.5s) cycle, committing atomically via double-buffering so
 * single-frame CPU time stays well within the 1.5ms Android budget.
 *
 * Strictly compatible with Android minSdk = 21.
 */
public class TacticalWorldScanner{
    /** Target refresh cadence in ticks (~0.5 seconds at 60 FPS). */
    public static final int SCAN_INTERVAL_FRAMES = 30;
    /** Coarse terrain rows scanned per tick during the TERRAIN phase. */
    private static final int TERRAIN_ROWS_PER_FRAME = 4;
    /** Hostile buildings evaluated per tick during the synchronous BUILDINGS phase. */
    private static final int BUILDINGS_PER_FRAME = 28;
    /** Buildings copied into flat async SoA arrays per tick (cheap field reads, no disc rasterization). */
    private static final int ASYNC_BUILDINGS_PER_FRAME = 64;
    /** Exponential casualty decay factor applied once per completed 0.5s scan cycle. */
    public static final float CASUALTY_DECAY_PER_CYCLE = 0.965f;
    /** Faster decay factor for recent damage heat on AI's own cores/frontline buildings. */
    public static final float FRIENDLY_DAMAGE_DECAY_PER_CYCLE = 0.88f;
    /** Decay factor (~43s half-life at 0.5s scan cycle) for player wall-juggling churn heat (M4). */
    public static final float BUILD_CHURN_DECAY_PER_CYCLE = 0.992f;

    private enum ScanPhase{
        IDLE,
        TERRAIN,
        BUILDINGS,
        OWN_DEFENSE,
        UNITS,
        COMMIT,
        ASYNC_PENDING,
        ASYNC_IN_FLIGHT
    }

    private final Team aiTeam;
    private final TacticalFieldGrid grid;
    private final TacticalAsyncScanSnapshot asyncSnapshot = new TacticalAsyncScanSnapshot();
    private volatile boolean asyncRasterDone = false;

    private ScanPhase phase = ScanPhase.IDLE;
    private int framesUntilNextScan = 0;
    private int scanCycleCounter = 0;
    private boolean refreshOwnDefenseThisCycle = true;
    private boolean capturingAsyncThisCycle = false;

    // Incremental terrain cache: full scan runs once per map, subsequent cycles only update dirty 4x4 cells
    private boolean initialTerrainScanned = false;
    private byte[] dirtyCellFlags = new byte[0];
    private final IntSeq dirtyCellQueue = new IntSeq(false, 64);

    // Cursors for sliced iteration (zero per-frame allocations)
    private int terrainRowCursor = 0;
    private final Seq<Seq<Building>> hostileBuildingLists = new Seq<>(false, 16);
    private int hostileListIdx = 0;
    private int buildingCursor = 0;
    private final Seq<Seq<Building>> ownDefenseLists = new Seq<>(false, 8);
    private int ownListIdx = 0;
    private int ownBuildingCursor = 0;

    public TacticalWorldScanner(Team aiTeam, TacticalFieldGrid grid){
        this.aiTeam = aiTeam;
        this.grid = grid;
    }

    public TacticalFieldGrid getGrid(){
        return grid;
    }

    public void reset(){
        phase = ScanPhase.IDLE;
        framesUntilNextScan = 0;
        scanCycleCounter = 0;
        refreshOwnDefenseThisCycle = true;
        capturingAsyncThisCycle = false;
        initialTerrainScanned = false;
        asyncRasterDone = false;
        asyncSnapshot.reset();
        dirtyCellQueue.clear();
        if(dirtyCellFlags.length > 0){
            java.util.Arrays.fill(dirtyCellFlags, (byte)0);
        }
        terrainRowCursor = 0;
        hostileBuildingLists.clear();
        hostileListIdx = 0;
        buildingCursor = 0;
        ownDefenseLists.clear();
        ownListIdx = 0;
        ownBuildingCursor = 0;
        grid.clearAll();
    }

    /** Marks the coarse 4x4 cell(s) overlapped by a changed tile for incremental terrain refresh. */
    public void markTileDirty(int tileX, int tileY, int blockSize){
        if(!initialTerrainScanned) return;
        int cellCount = grid.getCellCount();
        if(cellCount <= 0) return;
        ensureDirtyBufferCapacity(cellCount);

        int half = Math.max(2, blockSize / 2);
        int minCx = Math.max(0, (tileX - half) / TacticalFieldGrid.CELL_TILES);
        int maxCx = Math.min(grid.getGridWidth() - 1, (tileX + half) / TacticalFieldGrid.CELL_TILES);
        int minCy = Math.max(0, (tileY - half) / TacticalFieldGrid.CELL_TILES);
        int maxCy = Math.min(grid.getGridHeight() - 1, (tileY + half) / TacticalFieldGrid.CELL_TILES);

        int gw = grid.getGridWidth();
        for(int cy = minCy; cy <= maxCy; cy++){
            int rowBase = cy * gw;
            for(int cx = minCx; cx <= maxCx; cx++){
                int idx = rowBase + cx;
                if(dirtyCellFlags[idx] == 0){
                    dirtyCellFlags[idx] = 1;
                    dirtyCellQueue.add(idx);
                }
            }
        }
    }

    private void ensureDirtyBufferCapacity(int needed){
        if(dirtyCellFlags.length < needed){
            dirtyCellFlags = new byte[needed];
        }
    }

    /** Advances the time-sliced scan state machine by one frame. */
    public void update(){
        if(world == null || world.width() <= 0 || world.height() <= 0) return;

        if(grid.getTileWidth() != world.width() || grid.getTileHeight() != world.height()){
            grid.resize(world.width(), world.height());
            phase = ScanPhase.IDLE;
            framesUntilNextScan = 0;
            capturingAsyncThisCycle = false;
            initialTerrainScanned = false;
            asyncRasterDone = false;
            dirtyCellQueue.clear();
            ensureDirtyBufferCapacity(grid.getCellCount());
            java.util.Arrays.fill(dirtyCellFlags, 0, grid.getCellCount(), (byte)0);
        }

        switch(phase){
            case IDLE:
                if(framesUntilNextScan > 0){
                    framesUntilNextScan--;
                    return;
                }
                beginNewScanCycle();
                // Immediately process first terrain slice (or dirty cells) so snapshots converge rapidly
                stepTerrainSlice();
                break;

            case TERRAIN:
                stepTerrainSlice();
                break;

            case BUILDINGS:
                stepBuildingsSlice();
                break;

            case OWN_DEFENSE:
                stepOwnDefenseSlice();
                break;

            case UNITS:
                stepUnitsSlice();
                break;

            case COMMIT:
                stepCommitAndDecay();
                break;

            case ASYNC_PENDING:
                if(!isAsyncRasterAllowed()){
                    capturingAsyncThisCycle = false;
                    hostileListIdx = 0;
                    buildingCursor = 0;
                    ownListIdx = 0;
                    ownBuildingCursor = 0;
                    phase = ScanPhase.BUILDINGS;
                    stepBuildingsSlice();
                }
                break;

            case ASYNC_IN_FLIGHT:
                ParallelFrameScheduler.awaitOverlapWave();
                commitAsyncRaster();
                break;
        }
    }

    private static boolean isAsyncRasterAllowed(){
        return ParallelFrameScheduler.isSubsystemActive(ParallelConfigPolicy.SUBSYSTEM_TACTICAL_AI)
            && ParallelFrameScheduler.getOverlapWorkerCount() > 0;
    }

    /** Returns true when terrain and time-sliced building SoA capture are ready for Render-Overlap dispatch. */
    public boolean wantsAsyncRaster(){
        return phase == ScanPhase.ASYNC_PENDING
            && capturingAsyncThisCycle
            && grid.getCellCount() > 0
            && world != null
            && grid.getTileWidth() == world.width()
            && grid.getTileHeight() == world.height();
    }

    /**
     * Main-thread Render-Overlap finalization: hostile/friendly buildings were already time-sliced
     * into {@link #asyncSnapshot} during BUILDINGS/OWN_DEFENSE, so this frame only snapshots live
     * combat units before handing off heavy disc rasterization + bait suspicion to the overlap worker.
     */
    public boolean prepareAsyncRasterSnapshot(){
        if(!wantsAsyncRaster()) return false;

        grid.beginThrustCapture();
        if(Groups.unit != null){
            for(int i = 0, n = Groups.unit.size(); i < n; i++){
                Unit u = Groups.unit.index(i);
                if(u == null || u.dead || u.team == null || u.team == aiTeam || u.team == Team.derelict) continue;
                if(u.controller() instanceof MissileAI) continue;

                if(u.type != null && u.type.hasWeapons() && u.type.canAttack){
                    float dps = Math.min(1200f, TacticalUnitProfile.getCachedEstimatedDps(u.type));
                    if(dps > 0.5f){
                        float range = Math.max(48f, u.range());
                        float gDps = u.type.targetGround ? dps : 0f;
                        float aDps = u.type.targetAir ? dps : 0f;
                        asyncSnapshot.addMobileThreat(u.x, u.y, range, gDps, aDps);
                        captureOutgoingPlayerThrust(u, dps);
                    }
                }

                int tier = u.type != null ? TacticalUnitProfile.getCachedUnitTier(u.type) : 0;
                float val = TacticalFieldGrid.unitTierTargetValue(tier);
                if(val <= 0f){
                    val = 10f;
                }
                asyncSnapshot.addTargetValue(u.x, u.y, val);
            }
        }

        asyncRasterDone = false;
        phase = ScanPhase.ASYNC_IN_FLIGHT;
        return true;
    }

    /** Background overlap-worker rasterization step (pure Java; touches ONLY grid back buffers). */
    public void runAsyncRaster(){
        asyncRasterDone = asyncSnapshot.rasterizeIntoBackBuffer(grid);
    }

    /** Main-thread O(1) commit after {@code awaitOverlapWave()}, with seamless sync fallback on failure. */
    public void commitAsyncRaster(){
        if(phase != ScanPhase.ASYNC_IN_FLIGHT) return;

        boolean ok = asyncRasterDone;
        asyncRasterDone = false;
        capturingAsyncThisCycle = false;

        if(ok){
            grid.commitPreparedBackBuffer();
            grid.decayCasualties(CASUALTY_DECAY_PER_CYCLE);
            grid.decayFriendlyDamage(FRIENDLY_DAMAGE_DECAY_PER_CYCLE);
            grid.decayBuildChurn(BUILD_CHURN_DECAY_PER_CYCLE);
            grid.decayHotBreaches(0.5f);
            grid.commitThrustClusters(0.5f);

            hostileBuildingLists.clear();
            ownDefenseLists.clear();
            framesUntilNextScan = SCAN_INTERVAL_FRAMES;
            phase = ScanPhase.IDLE;
        }else{
            // Worker aborted or threw: re-zero dynamic back layers while keeping freshly scanned terrain
            // and fall back cleanly to synchronous sliced scanning.
            grid.resetBackDynamicLayers(!refreshOwnDefenseThisCycle);
            hostileListIdx = 0;
            buildingCursor = 0;
            ownListIdx = 0;
            ownBuildingCursor = 0;
            phase = ScanPhase.BUILDINGS;
        }
    }

    /** Called on non-destructive drains (pause / autosave / mode switch) after overlap workers stop. */
    public void abortAsyncRaster(){
        asyncRasterDone = false;
        capturingAsyncThisCycle = false;
        if(phase == ScanPhase.ASYNC_IN_FLIGHT){
            grid.resetBackDynamicLayers(!refreshOwnDefenseThisCycle);
            hostileListIdx = 0;
            buildingCursor = 0;
            ownListIdx = 0;
            ownBuildingCursor = 0;
            phase = ScanPhase.BUILDINGS;
        }else if(phase == ScanPhase.ASYNC_PENDING){
            hostileListIdx = 0;
            buildingCursor = 0;
            ownListIdx = 0;
            ownBuildingCursor = 0;
            phase = ScanPhase.BUILDINGS;
        }
    }

    private void beginNewScanCycle(){
        scanCycleCounter++;
        // Refresh own turret cover every 2nd cycle (~1.0s) and preserve committed heatmap in between
        refreshOwnDefenseThisCycle = (!grid.hasCommittedSnapshot() || (scanCycleCounter & 1) == 1);
        capturingAsyncThisCycle = false;
        grid.beginBackBufferWrite(initialTerrainScanned, !refreshOwnDefenseThisCycle);

        terrainRowCursor = 0;
        hostileBuildingLists.clear();
        hostileListIdx = 0;
        buildingCursor = 0;
        ownDefenseLists.clear();
        ownListIdx = 0;
        ownBuildingCursor = 0;

        Seq<TeamData> activeTeams = state.teams.getActive();
        for(int i = 0; i < activeTeams.size; i++){
            TeamData td = activeTeams.get(i);
            if(td != null && td.team != aiTeam && td.team != Team.derelict){
                collectRelevantHostileBuildingLists(td);
            }
        }

        // Also include defaultTeam even if it currently has zero cores
        TeamData playerData = state.teams.get(state.rules.defaultTeam);
        if(playerData != null && playerData.team != aiTeam && !activeTeams.contains(playerData, true)){
            collectRelevantHostileBuildingLists(playerData);
        }

        if(refreshOwnDefenseThisCycle){
            TeamData ownData = state.teams.getOrNull(aiTeam);
            if(ownData != null && ownData.buildingTypes != null){
                for(ObjectMap.Entry<Block, Seq<Building>> entry : ownData.buildingTypes.entries()){
                    if(entry.key instanceof BaseTurret && entry.value != null && entry.value.size > 0){
                        ownDefenseLists.add(entry.value);
                    }
                }
            }
        }

        phase = ScanPhase.TERRAIN;
    }

    private void collectRelevantHostileBuildingLists(TeamData td){
        if(td == null || td.buildingTypes == null) return;
        for(ObjectMap.Entry<Block, Seq<Building>> entry : td.buildingTypes.entries()){
            if(entry.value != null && entry.value.size > 0 && isRelevantHostileBlock(entry.key)){
                hostileBuildingLists.add(entry.value);
            }
        }
    }

    private static boolean isRelevantHostileBlock(Block block){
        if(block == null) return false;
        return block instanceof BaseTurret
            || block instanceof ConstructBlock
            || block instanceof CoreBlock
            || block instanceof SurgeSectorPowerHub
            || block instanceof NuclearReactor
            || block instanceof ImpactReactor
            || block instanceof TroopLaunchPad
            || block instanceof SectorConveyorPort
            || block instanceof PowerGenerator
            || block instanceof LaunchPad
            || block instanceof MendProjector
            || block instanceof ForceProjector
            || block instanceof OverdriveProjector
            || block instanceof RegenProjector
            || block instanceof RepairTurret
            || block instanceof RepairTower
            || block instanceof UnitFactory
            || block instanceof Reconstructor;
    }

    private void stepTerrainSlice(){
        int gw = grid.getGridWidth();
        int gh = grid.getGridHeight();
        int mapW = world.width();
        int mapH = world.height();

        if(initialTerrainScanned){
            // Incremental path: only recompute 4x4 cells modified since the last scan cycle
            int processed = 0;
            while(dirtyCellQueue.size > 0 && processed < 64){
                int idx = dirtyCellQueue.pop();
                if(idx >= 0 && idx < dirtyCellFlags.length){
                    dirtyCellFlags[idx] = 0;
                    int cy = idx / gw;
                    int cx = idx - cy * gw;
                    scanTerrainCell(cx, cy, mapW, mapH);
                }
                processed++;
            }
            if(dirtyCellQueue.size == 0){
                enterBuildingsPhase();
            }
            return;
        }

        int endRow = Math.min(gh, terrainRowCursor + TERRAIN_ROWS_PER_FRAME);
        for(int cy = terrainRowCursor; cy < endRow; cy++){
            for(int cx = 0; cx < gw; cx++){
                scanTerrainCell(cx, cy, mapW, mapH);
            }
        }

        terrainRowCursor = endRow;
        if(terrainRowCursor >= gh){
            initialTerrainScanned = true;
            enterBuildingsPhase();
        }
    }

    private void enterBuildingsPhase(){
        hostileListIdx = 0;
        buildingCursor = 0;
        ownListIdx = 0;
        ownBuildingCursor = 0;
        if(isAsyncRasterAllowed()){
            capturingAsyncThisCycle = true;
            asyncSnapshot.beginCapture((scanCycleCounter & 1) == 1);
        }else{
            capturingAsyncThisCycle = false;
        }
        phase = ScanPhase.BUILDINGS;
    }

    private void scanTerrainCell(int cx, int cy, int mapW, int mapH){
        int txStart = cx * TacticalFieldGrid.CELL_TILES;
        int txEnd = Math.min(mapW, txStart + TacticalFieldGrid.CELL_TILES);
        int tyStart = cy * TacticalFieldGrid.CELL_TILES;
        int tyEnd = Math.min(mapH, tyStart + TacticalFieldGrid.CELL_TILES);

        int cellW = txEnd - txStart;
        int cellH = tyEnd - tyStart;
        int totalTiles = 0;
        int groundMask = 0;
        int hoverMask = 0;
        int legsMask = 0;
        int navalMask = 0;
        float hostileWallHp = 0f;
        boolean hasHostileWall = false;

        for(int ty = tyStart; ty < tyEnd; ty++){
            int localRow = (ty - tyStart) * cellW;
            for(int tx = txStart; tx < txEnd; tx++){
                Tile tile = world.rawTile(tx, ty);
                if(tile == null) continue;
                totalTiles++;
                int bit = 1 << (localRow + (tx - txStart));

                boolean isDeep = tile.floor().isDeep();
                boolean isLiquid = tile.floor().isLiquid;
                Building build = tile.build;
                boolean solid = tile.solid();
                boolean naturalSolid = solid && build == null;
                boolean ownTeamSolid = solid && build != null && build.team == aiTeam;
                boolean hostileSolid = solid && build != null && build.team != aiTeam && build.team != Team.derelict;

                if(!isDeep && !naturalSolid && !ownTeamSolid){
                    groundMask |= bit;
                }
                if(!naturalSolid && !ownTeamSolid){
                    hoverMask |= bit;
                }
                if(!isDeep && (!tile.legSolid() || hostileSolid)){
                    legsMask |= bit;
                }
                if(isLiquid && !naturalSolid && !ownTeamSolid){
                    navalMask |= bit;
                }

                if(hostileSolid){
                    hasHostileWall = true;
                    int area = Math.max(1, build.block.size * build.block.size);
                    hostileWallHp += build.health / area;
                }
            }
        }

        int flags = TacticalDomain.PASS_AIR;
        if(totalTiles > 0){
            int minGround = totalTiles == 16 ? 6 : Math.max(1, (6 * totalTiles + 15) / 16);
            int minNaval = totalTiles == 16 ? 7 : Math.max(1, (7 * totalTiles + 15) / 16);
            if(TacticalFieldGrid.isCoarseCellTraversable(groundMask, cellW, cellH, minGround, false)){
                flags |= TacticalDomain.PASS_GROUND;
            }
            if(TacticalFieldGrid.isCoarseCellTraversable(hoverMask, cellW, cellH, minGround, false)){
                flags |= TacticalDomain.PASS_HOVER;
            }
            if(TacticalFieldGrid.isCoarseCellTraversable(legsMask, cellW, cellH, minGround, false)){
                flags |= TacticalDomain.PASS_LEGS;
            }
            if(TacticalFieldGrid.isCoarseCellTraversable(navalMask, cellW, cellH, minNaval, true)){
                flags |= TacticalDomain.PASS_NAVAL;
            }
        }

        grid.setBackCellFlags(cx, cy, flags);
        grid.setBackBreachCost(cx, cy, 0f);
        if(hasHostileWall){
            float breachCost = Math.min(60f, Math.max(2f, hostileWallHp / 150f));
            grid.addBackBreachWall(cx, cy, breachCost);
        }
    }

    private void stepBuildingsSlice(){
        if(capturingAsyncThisCycle && !isAsyncRasterAllowed()){
            capturingAsyncThisCycle = false;
            hostileListIdx = 0;
            buildingCursor = 0;
            ownListIdx = 0;
            ownBuildingCursor = 0;
        }
        int budget = capturingAsyncThisCycle ? ASYNC_BUILDINGS_PER_FRAME : BUILDINGS_PER_FRAME;
        int processed = 0;

        while(hostileListIdx < hostileBuildingLists.size && processed < budget){
            Seq<Building> buildings = hostileBuildingLists.get(hostileListIdx);

            if(buildings == null || buildingCursor >= buildings.size){
                hostileListIdx++;
                buildingCursor = 0;
                continue;
            }

            Building b = buildings.get(buildingCursor++);
            processed++;

            if(b == null || !b.isValid() || b.team == aiTeam || b.team == Team.derelict){
                continue;
            }

            if(capturingAsyncThisCycle){
                captureBuildingThreat(b);
                float value = evaluateBuildingTargetValue(b);
                if(value > 0f){
                    asyncSnapshot.addTargetValue(b.x, b.y, value);
                }
            }else{
                stampBuildingThreat(b);
                float value = evaluateBuildingTargetValue(b);
                if(value > 0f){
                    grid.addBackTargetValue(b.x, b.y, value);
                }
            }
        }

        if(hostileListIdx >= hostileBuildingLists.size){
            ownListIdx = 0;
            ownBuildingCursor = 0;
            if(refreshOwnDefenseThisCycle){
                phase = ScanPhase.OWN_DEFENSE;
            }else{
                phase = capturingAsyncThisCycle ? ScanPhase.ASYNC_PENDING : ScanPhase.UNITS;
            }
        }
    }

    /**
     * Time-sliced scan of the AI team's own active turrets (pre-filtered by Block type),
     * populating {@code friendlyDefense} so defending squads rally inside intact turret cover.
     */
    private void stepOwnDefenseSlice(){
        if(capturingAsyncThisCycle && !isAsyncRasterAllowed()){
            capturingAsyncThisCycle = false;
            hostileListIdx = 0;
            buildingCursor = 0;
            ownListIdx = 0;
            ownBuildingCursor = 0;
            phase = ScanPhase.BUILDINGS;
            return;
        }
        int budget = capturingAsyncThisCycle ? ASYNC_BUILDINGS_PER_FRAME : BUILDINGS_PER_FRAME;
        int processed = 0;
        while(ownListIdx < ownDefenseLists.size && processed < budget){
            Seq<Building> buildings = ownDefenseLists.get(ownListIdx);
            if(buildings == null || ownBuildingCursor >= buildings.size){
                ownListIdx++;
                ownBuildingCursor = 0;
                continue;
            }

            Building b = buildings.get(ownBuildingCursor++);
            processed++;
            if(b == null || !b.isValid() || b.team != aiTeam) continue;
            if(capturingAsyncThisCycle){
                captureFriendlyDefense(b);
            }else{
                stampFriendlyDefense(b);
            }
        }

        if(ownListIdx >= ownDefenseLists.size){
            phase = capturingAsyncThisCycle ? ScanPhase.ASYNC_PENDING : ScanPhase.UNITS;
        }
    }

    private void stampFriendlyDefense(Building b){
        if(b instanceof Turret.TurretBuild){
            Turret.TurretBuild tb = (Turret.TurretBuild)b;
            if(!tb.hasAmmo() || tb.efficiency <= 0.01f) return;
            float dps = tb.estimateDps();
            if(dps <= 0.01f) return;
            grid.stampBackFriendlyDefenseCircle(tb.x, tb.y, tb.range(), dps);
        }else if(b instanceof TractorBeamTurret.TractorBeamBuild){
            TractorBeamTurret.TractorBeamBuild tbb = (TractorBeamTurret.TractorBeamBuild)b;
            if(tbb.efficiency <= 0.02f) return;
            TractorBeamTurret tbt = (TractorBeamTurret)tbb.block;
            float dps = Math.max(15f, tbt.damage * 60f * tbb.efficiency);
            grid.stampBackFriendlyDefenseCircle(tbb.x, tbb.y, tbb.range(), dps);
        }
    }

    private void stepUnitsSlice(){
        // Scan living hostile units (ensures targets exist even when player is coreless / buildingless)
        grid.beginThrustCapture();
        if(Groups.unit != null){
            for(int i = 0, n = Groups.unit.size(); i < n; i++){
                Unit u = Groups.unit.index(i);
                if(u == null || u.dead || u.team == null || u.team == aiTeam || u.team == Team.derelict) continue;
                if(u.controller() instanceof MissileAI) continue;

                // Stamp living combat unit DPS into both pathing threat & dedicated mobileHostileThreat
                if(u.type != null && u.type.hasWeapons() && u.type.canAttack){
                    float dps = Math.min(1200f, TacticalUnitProfile.getCachedEstimatedDps(u.type));
                    if(dps > 0.5f){
                        float range = Math.max(48f, u.range());
                        float gDps = u.type.targetGround ? dps : 0f;
                        float aDps = u.type.targetAir ? dps : 0f;
                        grid.stampBackMobileThreatCircle(u.x, u.y, range, gDps, aDps);
                        captureOutgoingPlayerThrust(u, dps);
                    }
                }

                // Stamp survivor target value scaled by unit tier (fallback 10f for non-tiered core ships)
                int tier = u.type != null ? TacticalUnitProfile.getCachedUnitTier(u.type) : 0;
                float val = TacticalFieldGrid.unitTierTargetValue(tier);
                if(val <= 0f){
                    val = 10f;
                }
                grid.addBackTargetValue(u.x, u.y, val);
            }
        }

        phase = ScanPhase.COMMIT;
    }

    /**
     * Extracts predicted destination for outgoing player combat units only (strictly filtering out
     * idle garrison units parked inside the player's own core defense perimeter).
     * Runs inside the existing 0.5s unit loop with zero extra traversals and zero allocations.
     */
    private void captureOutgoingPlayerThrust(Unit u, float dps){
        if(dps < 6f || world == null || state == null || state.teams == null) return;
        if(u.team != state.rules.defaultTeam) return;

        boolean hasExplicitDest = false;
        float destX = u.x;
        float destY = u.y;

        if(u.controller() instanceof CommandAI){
            CommandAI cmd = (CommandAI)u.controller();
            if(cmd.attackTarget != null && (!(cmd.attackTarget instanceof Healthc) || ((Healthc)cmd.attackTarget).isValid())){
                destX = cmd.attackTarget.getX();
                destY = cmd.attackTarget.getY();
                hasExplicitDest = true;
            }else if(cmd.targetBuild != null && cmd.targetBuild.isValid() && cmd.targetBuild.team == aiTeam){
                destX = cmd.targetBuild.x;
                destY = cmd.targetBuild.y;
                hasExplicitDest = true;
            }else if(cmd.targetPos != null){
                destX = cmd.targetPos.x;
                destY = cmd.targetPos.y;
                hasExplicitDest = true;
            }else if(cmd.commandQueue != null && cmd.commandQueue.size > 0){
                arc.math.geom.Position p = cmd.commandQueue.first();
                if(p != null){
                    destX = p.getX();
                    destY = p.getY();
                    hasExplicitDest = true;
                }
            }
        }

        // Measure distance from player's own cores to filter out idle home defenders
        float minPlayerCoreDistSq = Float.MAX_VALUE;
        float minDestToPlayerCoreSq = Float.MAX_VALUE;
        TeamData playerData = state.teams.get(state.rules.defaultTeam);
        if(playerData != null && playerData.cores != null && playerData.cores.size > 0){
            for(int i = 0; i < playerData.cores.size; i++){
                CoreBlock.CoreBuild c = playerData.cores.get(i);
                if(c == null || !c.isValid()) continue;
                float dx = u.x - c.x;
                float dy = u.y - c.y;
                float dSq = dx * dx + dy * dy;
                if(dSq < minPlayerCoreDistSq){
                    minPlayerCoreDistSq = dSq;
                }
                if(hasExplicitDest){
                    float tdx = destX - c.x;
                    float tdy = destY - c.y;
                    float tdSq = tdx * tdx + tdy * tdy;
                    if(tdSq < minDestToPlayerCoreSq){
                        minDestToPlayerCoreSq = tdSq;
                    }
                }
            }
        }

        boolean outsideHomePerimeter = minPlayerCoreDistSq >= 240f * 240f;
        if(hasExplicitDest){
            float cdx = destX - u.x;
            float cdy = destY - u.y;
            boolean meaningfulMove = (cdx * cdx + cdy * cdy) >= 96f * 96f;
            boolean destLeavesHome = minDestToPlayerCoreSq >= 270f * 270f;
            if(!destLeavesHome && !outsideHomePerimeter){
                // Commanded inside player's own home base (repositioning garrison) -> ignore
                return;
            }
            if(!meaningfulMove && !outsideHomePerimeter){
                return;
            }
        }else{
            // No CommandAI destination (e.g., player-piloted or free-moving unit): require active advance outside home
            if(!outsideHomePerimeter) return;
            float vx = u.vel.x;
            float vy = u.vel.y;
            float vSq = vx * vx + vy * vy;
            if(vSq < 0.35f * 0.35f) return;
            float invV = 1f / (float)Math.sqrt(vSq);
            destX = Math.max(0f, Math.min(world.unitWidth(), u.x + vx * invV * 320f));
            destY = Math.max(0f, Math.min(world.unitHeight(), u.y + vy * invV * 320f));
        }

        grid.addOutgoingHostileSample(u.x, u.y, destX, destY, dps, u.isFlying());
    }

    private void stepCommitAndDecay(){
        // Compute geometric bait suspicion every 2nd cycle (~1.0s) to cut full-grid passes in half
        boolean recomputeBait = (scanCycleCounter & 1) == 1;
        grid.commitBackBuffer(recomputeBait);
        grid.decayCasualties(CASUALTY_DECAY_PER_CYCLE);
        grid.decayFriendlyDamage(FRIENDLY_DAMAGE_DECAY_PER_CYCLE);
        grid.decayBuildChurn(BUILD_CHURN_DECAY_PER_CYCLE);
        grid.decayHotBreaches(0.5f);
        grid.commitThrustClusters(0.5f);

        hostileBuildingLists.clear();
        ownDefenseLists.clear();
        framesUntilNextScan = SCAN_INTERVAL_FRAMES;
        phase = ScanPhase.IDLE;
    }

    private void stampBuildingThreat(Building b){
        if(b instanceof Turret.TurretBuild){
            Turret.TurretBuild tb = (Turret.TurretBuild)b;
            // Unpowered or out-of-ammo turrets contribute ZERO threat (exploits logistics weaknesses)
            if(!tb.hasAmmo() || tb.efficiency <= 0.01f) return;

            Turret turret = (Turret)tb.block;
            float dps = tb.estimateDps();
            if(dps <= 0.01f) return;

            float range = tb.range();
            BulletType ammo = tb.peekAmmo();
            boolean isAoe = ammo != null && ammo.splashDamageRadius > TacticalFieldGrid.AOE_SPLASH_RADIUS_THRESHOLD;

            float gDps = turret.targetGround ? dps : 0f;
            float aDps = turret.targetAir ? dps : 0f;
            grid.stampBackThreatCircle(
                tb.x, tb.y, range,
                gDps, aDps,
                isAoe && turret.targetGround,
                isAoe && turret.targetAir
            );
        }else if(b instanceof TractorBeamTurret.TractorBeamBuild){
            TractorBeamTurret.TractorBeamBuild tbb = (TractorBeamTurret.TractorBeamBuild)b;
            if(tbb.efficiency <= 0.02f) return;

            TractorBeamTurret tbt = (TractorBeamTurret)tbb.block;
            float dps = Math.max(15f, tbt.damage * 60f * tbb.efficiency);
            float range = tbb.range();

            float gDps = tbt.targetGround ? dps : 0f;
            float aDps = tbt.targetAir ? dps : 0f;
            grid.stampBackThreatCircle(tbb.x, tbb.y, range, gDps, aDps, false, false);
        }
    }

    private void captureBuildingThreat(Building b){
        if(b instanceof Turret.TurretBuild){
            Turret.TurretBuild tb = (Turret.TurretBuild)b;
            if(!(tb.block instanceof Turret)) return;
            if(!tb.hasAmmo() || tb.efficiency <= 0.01f) return;

            Turret turret = (Turret)tb.block;
            float dps = tb.estimateDps();
            if(dps <= 0.01f) return;

            float range = tb.range();
            BulletType ammo = tb.peekAmmo();
            boolean isAoe = ammo != null && ammo.splashDamageRadius > TacticalFieldGrid.AOE_SPLASH_RADIUS_THRESHOLD;

            float gDps = turret.targetGround ? dps : 0f;
            float aDps = turret.targetAir ? dps : 0f;
            asyncSnapshot.addThreat(
                tb.x, tb.y, range,
                gDps, aDps,
                isAoe && turret.targetGround,
                isAoe && turret.targetAir
            );
        }else if(b instanceof TractorBeamTurret.TractorBeamBuild){
            TractorBeamTurret.TractorBeamBuild tbb = (TractorBeamTurret.TractorBeamBuild)b;
            if(!(tbb.block instanceof TractorBeamTurret)) return;
            if(tbb.efficiency <= 0.02f) return;

            TractorBeamTurret tbt = (TractorBeamTurret)tbb.block;
            float dps = Math.max(15f, tbt.damage * 60f * tbb.efficiency);
            float range = tbb.range();

            float gDps = tbt.targetGround ? dps : 0f;
            float aDps = tbt.targetAir ? dps : 0f;
            asyncSnapshot.addThreat(tbb.x, tbb.y, range, gDps, aDps, false, false);
        }
    }

    private void captureFriendlyDefense(Building b){
        if(b instanceof Turret.TurretBuild){
            Turret.TurretBuild tb = (Turret.TurretBuild)b;
            if(!(tb.block instanceof Turret)) return;
            if(!tb.hasAmmo() || tb.efficiency <= 0.01f) return;
            float dps = tb.estimateDps();
            if(dps <= 0.01f) return;
            asyncSnapshot.addFriendlyDefense(tb.x, tb.y, tb.range(), dps);
        }else if(b instanceof TractorBeamTurret.TractorBeamBuild){
            TractorBeamTurret.TractorBeamBuild tbb = (TractorBeamTurret.TractorBeamBuild)b;
            if(!(tbb.block instanceof TractorBeamTurret)) return;
            if(tbb.efficiency <= 0.02f) return;
            TractorBeamTurret tbt = (TractorBeamTurret)tbb.block;
            float dps = Math.max(15f, tbt.damage * 60f * tbb.efficiency);
            asyncSnapshot.addFriendlyDefense(tbb.x, tbb.y, tbb.range(), dps);
        }
    }

    /** Evaluates strategic target weight for both vanilla and fork-custom buildings. */
    public static float evaluateBuildingTargetValue(Building b){
        if(b == null || b.block == null) return 0f;

        if(b instanceof ConstructBlock.ConstructBuild){
            ConstructBlock.ConstructBuild cb = (ConstructBlock.ConstructBuild)b;
            boolean coreConstruction = cb.current instanceof CoreBlock
                || cb.previous instanceof CoreBlock
                || (cb.tile != null && cb.tile.floor() != null
                    && (cb.tile.floor().allowCorePlacement || cb.tile.floor() == Blocks.coreZone));
            return coreConstruction ? TacticalFieldGrid.VALUE_CONSTRUCTING_CORE : 0f;
        }

        Block block = b.block;
        if(block instanceof CoreBlock){
            return TacticalFieldGrid.VALUE_CORE;
        }
        if(block instanceof SurgeSectorPowerHub){
            return TacticalFieldGrid.VALUE_POWER_HUB;
        }
        if(block instanceof NuclearReactor || block instanceof ImpactReactor){
            return TacticalFieldGrid.VALUE_REACTOR;
        }
        if(block instanceof TroopLaunchPad){
            return TacticalFieldGrid.VALUE_TROOP_LAUNCH_PAD;
        }
        if(block instanceof SectorConveyorPort){
            SectorConveyorPort port = (SectorConveyorPort)block;
            return port.portTier == SectorConveyorMath.TIER_SENIOR
                ? TacticalFieldGrid.VALUE_ADVANCED_CONVEYOR_PORT
                : TacticalFieldGrid.VALUE_BASIC_CONVEYOR_PORT;
        }
        if(block instanceof PowerGenerator){
            return TacticalFieldGrid.VALUE_GENERATOR;
        }
        if(block instanceof LaunchPad){
            return TacticalFieldGrid.VALUE_LAUNCH_PAD;
        }
        if(block instanceof MendProjector
            || block instanceof ForceProjector
            || block instanceof OverdriveProjector
            || block instanceof RegenProjector
            || block instanceof RepairTurret
            || block instanceof RepairTower){
            return TacticalFieldGrid.VALUE_SUPPORT_DEFENSE;
        }
        if(block instanceof UnitFactory || block instanceof Reconstructor){
            return TacticalFieldGrid.VALUE_UNIT_FACTORY;
        }

        return 0f;
    }
}
