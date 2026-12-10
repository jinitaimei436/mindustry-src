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
    /** Hostile buildings evaluated per tick during the BUILDINGS phase. */
    private static final int BUILDINGS_PER_FRAME = 28;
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

    /** Returns true when terrain is ready and dynamic threat/value rasterization awaits Render-Overlap dispatch. */
    public boolean wantsAsyncRaster(){
        return phase == ScanPhase.ASYNC_PENDING
            && grid.getCellCount() > 0
            && world != null
            && grid.getTileWidth() == world.width()
            && grid.getTileHeight() == world.height();
    }

    /**
     * Main-thread Render-Overlap snapshot capture: copies hostile turrets, high-value targets,
     * own defense turrets, and living combat units into flat primitive SoA arrays.
     */
    public boolean prepareAsyncRasterSnapshot(){
        if(!wantsAsyncRaster()) return false;

        boolean recomputeBait = (scanCycleCounter & 1) == 1;
        asyncSnapshot.beginCapture(recomputeBait);

        for(int li = 0; li < hostileBuildingLists.size; li++){
            Seq<Building> buildings = hostileBuildingLists.get(li);
            if(buildings == null) continue;
            for(int bi = 0, bn = buildings.size; bi < bn; bi++){
                Building b = buildings.get(bi);
                if(b == null || !b.isValid() || b.team == aiTeam || b.team == Team.derelict){
                    continue;
                }
                captureBuildingThreat(b);
                float value = evaluateBuildingTargetValue(b);
                if(value > 0f){
                    asyncSnapshot.addTargetValue(b.x, b.y, value);
                }
            }
        }

        if(refreshOwnDefenseThisCycle){
            for(int li = 0; li < ownDefenseLists.size; li++){
                Seq<Building> buildings = ownDefenseLists.get(li);
                if(buildings == null) continue;
                for(int bi = 0, bn = buildings.size; bi < bn; bi++){
                    Building b = buildings.get(bi);
                    if(b == null || !b.isValid() || b.team != aiTeam) continue;
                    captureFriendlyDefense(b);
                }
            }
        }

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

        if(ok){
            grid.commitPreparedBackBuffer();
            grid.decayCasualties(CASUALTY_DECAY_PER_CYCLE);
            grid.decayFriendlyDamage(FRIENDLY_DAMAGE_DECAY_PER_CYCLE);
            grid.decayBuildChurn(BUILD_CHURN_DECAY_PER_CYCLE);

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
                phase = isAsyncRasterAllowed() ? ScanPhase.ASYNC_PENDING : ScanPhase.BUILDINGS;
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
            phase = isAsyncRasterAllowed() ? ScanPhase.ASYNC_PENDING : ScanPhase.BUILDINGS;
        }
    }

    private void scanTerrainCell(int cx, int cy, int mapW, int mapH){
        int txStart = cx * TacticalFieldGrid.CELL_TILES;
        int txEnd = Math.min(mapW, txStart + TacticalFieldGrid.CELL_TILES);
        int tyStart = cy * TacticalFieldGrid.CELL_TILES;
        int tyEnd = Math.min(mapH, tyStart + TacticalFieldGrid.CELL_TILES);

        int totalTiles = 0;
        int groundPass = 0;
        int hoverPass = 0;
        int legsPass = 0;
        int navalPass = 0;
        int cellW = txEnd - txStart;
        int cellH = tyEnd - tyStart;
        int groundRowOpen = 0, groundColOpen = 0;
        int hoverRowOpen = 0, hoverColOpen = 0;
        int legsRowOpen = 0, legsColOpen = 0;
        int navalRowOpen = 0, navalColOpen = 0;
        float hostileWallHp = 0f;
        boolean hasHostileWall = false;

        for(int ty = tyStart; ty < tyEnd; ty++){
            int rBit = 1 << (ty - tyStart);
            for(int tx = txStart; tx < txEnd; tx++){
                Tile tile = world.rawTile(tx, ty);
                if(tile == null) continue;
                totalTiles++;
                int cBit = 1 << (tx - txStart);

                boolean isDeep = tile.floor().isDeep();
                boolean isLiquid = tile.floor().isLiquid;
                Building build = tile.build;
                boolean solid = tile.solid();
                boolean naturalSolid = solid && build == null;
                boolean ownTeamSolid = solid && build != null && build.team == aiTeam;
                boolean hostileSolid = solid && build != null && build.team != aiTeam && build.team != Team.derelict;

                if(!isDeep && !naturalSolid && !ownTeamSolid){
                    groundPass++;
                    groundRowOpen |= rBit;
                    groundColOpen |= cBit;
                }
                if(!naturalSolid && !ownTeamSolid){
                    hoverPass++;
                    hoverRowOpen |= rBit;
                    hoverColOpen |= cBit;
                }
                if(!isDeep && (!tile.legSolid() || hostileSolid)){
                    legsPass++;
                    legsRowOpen |= rBit;
                    legsColOpen |= cBit;
                }
                if(isLiquid && !naturalSolid && !ownTeamSolid){
                    navalPass++;
                    navalRowOpen |= rBit;
                    navalColOpen |= cBit;
                }

                if(hostileSolid){
                    hasHostileWall = true;
                    int area = Math.max(1, build.block.size * build.block.size);
                    hostileWallHp += build.health / area;
                }
            }
        }

        int fullRowMask = (1 << cellH) - 1;
        int fullColMask = (1 << cellW) - 1;

        int flags = TacticalDomain.PASS_AIR;
        if(totalTiles > 0){
            if(groundPass * 8 >= totalTiles * 3
                && (groundRowOpen == fullRowMask || groundColOpen == fullColMask)){
                flags |= TacticalDomain.PASS_GROUND;
            }
            if(hoverPass * 8 >= totalTiles * 3
                && (hoverRowOpen == fullRowMask || hoverColOpen == fullColMask)){
                flags |= TacticalDomain.PASS_HOVER;
            }
            if(legsPass * 8 >= totalTiles * 3
                && (legsRowOpen == fullRowMask || legsColOpen == fullColMask)){
                flags |= TacticalDomain.PASS_LEGS;
            }
            if(navalPass * 8 >= totalTiles * 3
                && (navalRowOpen == fullRowMask || navalColOpen == fullColMask)){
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
        int processed = 0;

        while(hostileListIdx < hostileBuildingLists.size && processed < BUILDINGS_PER_FRAME){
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

            stampBuildingThreat(b);
            float value = evaluateBuildingTargetValue(b);
            if(value > 0f){
                grid.addBackTargetValue(b.x, b.y, value);
            }
        }

        if(hostileListIdx >= hostileBuildingLists.size){
            ownListIdx = 0;
            ownBuildingCursor = 0;
            phase = refreshOwnDefenseThisCycle ? ScanPhase.OWN_DEFENSE : ScanPhase.UNITS;
        }
    }

    /**
     * Time-sliced scan of the AI team's own active turrets (pre-filtered by Block type),
     * populating {@code friendlyDefense} so defending squads rally inside intact turret cover.
     */
    private void stepOwnDefenseSlice(){
        int processed = 0;
        while(ownListIdx < ownDefenseLists.size && processed < BUILDINGS_PER_FRAME){
            Seq<Building> buildings = ownDefenseLists.get(ownListIdx);
            if(buildings == null || ownBuildingCursor >= buildings.size){
                ownListIdx++;
                ownBuildingCursor = 0;
                continue;
            }

            Building b = buildings.get(ownBuildingCursor++);
            processed++;
            if(b == null || !b.isValid() || b.team != aiTeam) continue;
            stampFriendlyDefense(b);
        }

        if(ownListIdx >= ownDefenseLists.size){
            phase = ScanPhase.UNITS;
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
        Groups.unit.each(u -> {
            if(u == null || u.dead || u.team == aiTeam || u.team == Team.derelict) return;
            if(u.controller() instanceof MissileAI) return;

            // Stamp living combat unit DPS into both pathing threat & dedicated mobileHostileThreat
            if(u.type != null && u.type.hasWeapons() && u.type.canAttack){
                float dps = Math.min(1200f, TacticalUnitProfile.getCachedEstimatedDps(u.type));
                if(dps > 0.5f){
                    float range = Math.max(48f, u.range());
                    float gDps = u.type.targetGround ? dps : 0f;
                    float aDps = u.type.targetAir ? dps : 0f;
                    grid.stampBackMobileThreatCircle(u.x, u.y, range, gDps, aDps);
                }
            }

            // Stamp survivor target value scaled by unit tier (fallback 10f for non-tiered core ships)
            int tier = u.type != null ? TacticalUnitProfile.getCachedUnitTier(u.type) : 0;
            float val = TacticalFieldGrid.unitTierTargetValue(tier);
            if(val <= 0f){
                val = 10f;
            }
            grid.addBackTargetValue(u.x, u.y, val);
        });

        phase = ScanPhase.COMMIT;
    }

    private void stepCommitAndDecay(){
        // Compute geometric bait suspicion every 2nd cycle (~1.0s) to cut full-grid passes in half
        boolean recomputeBait = (scanCycleCounter & 1) == 1;
        grid.commitBackBuffer(recomputeBait);
        grid.decayCasualties(CASUALTY_DECAY_PER_CYCLE);
        grid.decayFriendlyDamage(FRIENDLY_DAMAGE_DECAY_PER_CYCLE);
        grid.decayBuildChurn(BUILD_CHURN_DECAY_PER_CYCLE);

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
