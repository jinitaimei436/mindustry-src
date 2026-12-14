package mindustry.core;

import arc.*;
import arc.struct.*;
import arc.util.*;
import mindustry.core.LogicOptimizationPolicy.*;
import mindustry.game.EventType.*;
import mindustry.game.*;
import mindustry.game.Teams.*;
import mindustry.gen.*;
import mindustry.world.*;

import static mindustry.Vars.*;

/**
 * Runtime coordinator for 3-mode building logic (green bar / buildingUpdate) optimization.
 *
 * <p>Handles:
 * <ul>
 *   <li>Persisted local preference ({@link #SETTING_MODE}, default {@code MODE_OFF}).</li>
 *   <li>Multiplayer session-wide max-mode arbitration via native reliable string packets
 *       (effective mode = max of host and all connected peers).</li>
 *   <li>Zero-GC 16x16 coarse spatial presence grid for 100% equivalent turret/mender short-circuits.</li>
 * </ul>
 */
public final class LogicOptimizer{

    public static final String SETTING_MODE = "logicoptmode";

    public static final String PACKET_CLIENT_REPORT = "mindustry_logicopt_report";
    public static final String PACKET_SERVER_SYNC = "mindustry_logicopt_sync";

    private static final CoarsePresenceGrid presenceGrid = new CoarsePresenceGrid();
    private static final MultiplayerModeArbiter arbiter = new MultiplayerModeArbiter();

    private static final int DEFAULT_BUILDING_GRID_REBUILD_CHUNKS = 4;

    private static boolean eventsInitialized = false;
    private static boolean clientNetRegistered = false;
    private static boolean serverNetRegistered = false;

    private static int localMode = LogicOptimizationPolicy.MODE_OFF;
    private static boolean localModeLoaded = false;

    // Multiplayer client state received from host.
    private static boolean remoteSyncReceived = false;
    private static int remoteSyncedMode = LogicOptimizationPolicy.MODE_OFF;

    // Coarse presence grid tracking.
    private static int lastWorldW = -1;
    private static int lastWorldH = -1;
    private static int unitRefreshTicks = 0;
    private static int buildingRefreshTicks = 0;
    private static boolean buildingRefreshDirty = false;
    private static boolean buildingChunkActive = false;
    private static int buildingChunkTeamIdx = 0;
    private static int buildingChunkBuildIdx = 0;
    private static int buildingChunkBudget = 256;
    private static final Seq<TeamData> buildingChunkTeams = new Seq<>(false);

    // Per-frame building backoff skip telemetry (read by PerformanceFragment).
    private static int currentFrameBackoffSkips = 0;
    private static int lastFrameBackoffSkips = 0;

    private LogicOptimizer(){
    }

    /** Registers world/lifecycle event hooks once (called from Logic constructor). */
    public static void init(){
        if(eventsInitialized) return;
        eventsInitialized = true;

        reloadLocalModeFromSettings();

        Events.on(WorldLoadEvent.class, e -> {
            resetGridState();
            if(net != null && net.server()){
                arbiter.setHostMode(getLocalMode());
                broadcastHostEffectiveMode();
            }
        });

        Events.on(ResetEvent.class, e -> {
            if(net == null || !net.active()){
                onSessionReset();
            }else{
                resetGridState();
            }
        });

        Events.on(BlockBuildEndEvent.class, e -> {
            if(e.tile == null || !isEnabled()) return;
            if(!e.breaking && e.team != null){
                boolean damaged = e.tile.build != null && e.tile.build.damaged();
                presenceGrid.markBuilding(e.team.id, e.tile.x, e.tile.y, damaged);
            }else{
                // Debounced refresh so cleared areas short-circuit soon without per-frame rescans.
                buildingRefreshDirty = true;
            }
        });

        Events.on(BlockDestroyEvent.class, e -> {
            if(!isEnabled()) return;
            buildingRefreshDirty = true;
        });

        Events.on(PlayerJoin.class, e -> {
            if(net == null || !net.server() || e.player == null) return;
            arbiter.setHostMode(getLocalMode());
            if(e.player.con != null){
                Call.clientPacketReliable(e.player.con, PACKET_SERVER_SYNC, Integer.toString(arbiter.getEffectiveMode()));
            }
        });

        Events.on(PlayerLeave.class, e -> {
            if(net == null || !net.server() || e.player == null) return;
            int before = arbiter.getEffectiveMode();
            int after = arbiter.removePeer(peerKey(e.player));
            if(after != before){
                broadcastHostEffectiveMode();
            }
        });
    }

    /** Registers client-side reliable sync packet handler (called from NetClient constructor). */
    public static void registerClientNet(){
        registerClientNet(netClient);
    }

    public static void registerClientNet(@Nullable NetClient client){
        if(clientNetRegistered || client == null) return;
        clientNetRegistered = true;

        client.addPacketHandler(PACKET_SERVER_SYNC, contents -> {
            int synced = LogicOptimizationPolicy.parseMode(contents, LogicOptimizationPolicy.MODE_OFF);
            boolean changed = !remoteSyncReceived || remoteSyncedMode != synced;
            remoteSyncReceived = true;
            remoteSyncedMode = synced;
            if(changed){
                invalidateGridForModeSwitch();
            }
        });
    }

    /** Registers server-side reliable report packet handler (called from NetServer constructor). */
    public static void registerServerNet(){
        registerServerNet(netServer);
    }

    public static void registerServerNet(@Nullable NetServer server){
        if(serverNetRegistered || server == null) return;
        serverNetRegistered = true;

        server.addPacketHandler(PACKET_CLIENT_REPORT, (player, contents) -> {
            if(net == null || !net.server() || player == null) return;
            String key = peerKey(player);
            if(key == null) return;

            arbiter.setHostMode(getLocalMode());
            int reported = LogicOptimizationPolicy.parseMode(contents, LogicOptimizationPolicy.MODE_OFF);
            int before = arbiter.getEffectiveMode();
            int after = arbiter.setPeerMode(key, reported);

            if(after != before){
                invalidateGridForModeSwitch();
                broadcastHostEffectiveMode();
            }else if(player.con != null){
                // Always reply to the reporting client so it knows the server supports arbitration.
                Call.clientPacketReliable(player.con, PACKET_SERVER_SYNC, Integer.toString(after));
            }
        });
    }

    public static void onSessionReset(){
        remoteSyncReceived = false;
        remoteSyncedMode = LogicOptimizationPolicy.MODE_OFF;
        arbiter.reset(getLocalMode());
        resetGridState();
    }

    public static void reloadLocalModeFromSettings(){
        localModeLoaded = true;
        if(Core.settings != null){
            localMode = LogicOptimizationPolicy.clampMode(
                Core.settings.getInt(SETTING_MODE, LogicOptimizationPolicy.MODE_OFF)
            );
        }else{
            localMode = LogicOptimizationPolicy.MODE_OFF;
        }
        arbiter.setHostMode(localMode);
    }

    public static int getLocalMode(){
        if(!localModeLoaded){
            reloadLocalModeFromSettings();
        }
        return localMode;
    }

    public static void setLocalMode(int mode){
        int clamped = LogicOptimizationPolicy.clampMode(mode);
        if(localModeLoaded && localMode == clamped){
            return;
        }
        localMode = clamped;
        localModeLoaded = true;
        if(Core.settings != null){
            Core.settings.put(SETTING_MODE, clamped);
        }

        if(net != null && net.isConnectedClient()){
            reportLocalModeToServer();
        }else if(net != null && net.server()){
            int before = arbiter.getEffectiveMode();
            int after = arbiter.setHostMode(clamped);
            if(after != before){
                invalidateGridForModeSwitch();
                broadcastHostEffectiveMode();
            }
        }else{
            arbiter.setHostMode(clamped);
            invalidateGridForModeSwitch();
        }
    }

    /**
     * Returns the active simulation-wide mode:
     * - Singleplayer: local setting.
     * - Host/server: max(host setting, all connected clients' settings).
     * - Client (co-located or detached): host-broadcasted session mode (safely MODE_OFF against an unmodified server).
     */
    public static int getMode(){
        if(net != null){
            if(net.isConnectedClient()){
                return remoteSyncReceived ? remoteSyncedMode : LogicOptimizationPolicy.MODE_OFF;
            }
            if(net.server()){
                if(!localModeLoaded){
                    reloadLocalModeFromSettings();
                }
                return arbiter.getEffectiveMode();
            }
        }
        return getLocalMode();
    }

    public static boolean isEnabled(){
        return getMode() != LogicOptimizationPolicy.MODE_OFF;
    }

    public static String modeLabel(int mode){
        int m = LogicOptimizationPolicy.clampMode(mode);
        if(m == LogicOptimizationPolicy.MODE_OFF) return "关闭（原版）";
        if(m == LogicOptimizationPolicy.MODE_AGGRESSIVE) return "激进（低端机）";
        return "普通（无感）";
    }

    /** Called once per simulation tick in Logic.update() right before updateEntities(). */
    public static void updateTick(){
        int mode = getMode();
        if(mode == LogicOptimizationPolicy.MODE_OFF){
            lastFrameBackoffSkips = 0;
            currentFrameBackoffSkips = 0;
            return;
        }
        lastFrameBackoffSkips = currentFrameBackoffSkips;
        currentFrameBackoffSkips = 0;
        if(world == null || world.isInvalidMap()) return;

        int w = world.width();
        int h = world.height();
        if(w <= 0 || h <= 0) return;

        if(w != lastWorldW || h != lastWorldH){
            lastWorldW = w;
            lastWorldH = h;
            presenceGrid.resize(w, h);
            unitRefreshTicks = Integer.MAX_VALUE / 2;
            buildingRefreshTicks = Integer.MAX_VALUE / 2;
            buildingChunkActive = false;
            buildingChunkTeamIdx = 0;
            buildingChunkBuildIdx = 0;
            buildingChunkTeams.clear();
        }

        unitRefreshTicks++;
        buildingRefreshTicks++;

        int unitInterval = LogicOptimizationPolicy.getUnitGridRefreshIntervalTicks(mode);
        if(!presenceGrid.isUnitDataReady() || (unitInterval > 0 && unitRefreshTicks >= unitInterval)){
            refreshUnits();
            unitRefreshTicks = 0;
        }

        int buildInterval = LogicOptimizationPolicy.getBuildingGridRefreshIntervalTicks(mode);
        int minDirtyInterval = LogicOptimizationPolicy.getMinDirtyBuildingRefreshTicks(mode);

        if(!presenceGrid.isBuildingDataReady()){
            refreshBuildings();
            buildingRefreshTicks = 0;
            buildingRefreshDirty = false;
            buildingChunkActive = false;
        }else if(buildingChunkActive){
            stepChunkedBuildingRebuild();
        }else if((buildInterval > 0 && buildingRefreshTicks >= buildInterval)
            || (buildingRefreshDirty && minDirtyInterval > 0 && buildingRefreshTicks >= minDirtyInterval)){
            beginChunkedBuildingRebuild(DEFAULT_BUILDING_GRID_REBUILD_CHUNKS);
            stepChunkedBuildingRebuild();
        }
    }

    public static void markUnit(@Nullable Unit unit){
        if(unit == null || unit.dead() || unit.team == null || !isEnabled()) return;
        if(lastWorldW <= 0 || lastWorldH <= 0) return;
        presenceGrid.markUnit(unit.team.id, unit.x, unit.y, unit.isGrounded());
    }

    public static void markBuildingDamaged(@Nullable Building build){
        if(build == null || build.team == null || !isEnabled()) return;
        if(lastWorldW <= 0 || lastWorldH <= 0) return;
        presenceGrid.markBuildingDamaged(build.team.id, build.tileX(), build.tileY());
    }

    public static void markBuildingTeamChanged(@Nullable Building build){
        if(build == null || build.team == null || !isEnabled()) return;
        if(lastWorldW <= 0 || lastWorldH <= 0) return;
        presenceGrid.markBuilding(build.team.id, build.tileX(), build.tileY(), build.damaged());
        buildingRefreshDirty = true;
    }

    /**
     * Called when BlockIndexer unordered swap-remove moves a tail building into an earlier index.
     * Writes directly to the active staging buffer during chunked rebuilds so the swapped building
     * is never skipped even if the removal index was already scanned on an earlier frame.
     */
    public static void onBuildingSwappedInIndex(@Nullable Building swapped){
        if(!buildingChunkActive || swapped == null || swapped.dead() || swapped.team == null) return;
        if(lastWorldW <= 0 || lastWorldH <= 0) return;
        presenceGrid.markStagingBuilding(swapped.team.id, swapped.tileX(), swapped.tileY(), swapped.damaged());
    }

    /**
     * Called when BlockIndexer indexes a newly placed/loaded building (including script/world-processor tiles)
     * so both live and active chunked-staging presence buffers observe it immediately.
     */
    public static void onBuildingIndexed(@Nullable Building build){
        if(build == null || build.dead() || build.team == null || !isEnabled()) return;
        if(lastWorldW <= 0 || lastWorldH <= 0) return;
        presenceGrid.markBuilding(build.team.id, build.tileX(), build.tileY(), build.damaged());
    }

    // ---- Policy queries for hot building loops ----

    public static int getJammedConveyorBackoffFrames(){
        return LogicOptimizationPolicy.getJammedConveyorBackoffFrames(getMode());
    }

    public static int getStagnantConduitBackoffFrames(){
        return LogicOptimizationPolicy.getStagnantConduitBackoffFrames(getMode());
    }

    public static int getBlockedDumpBackoffFrames(){
        return LogicOptimizationPolicy.getBlockedDumpBackoffFrames(getMode());
    }

    public static int getIdleUnloaderBackoffFrames(){
        return LogicOptimizationPolicy.getIdleUnloaderBackoffFrames(getMode());
    }

    public static int getIdleBridgeBackoffFrames(){
        return LogicOptimizationPolicy.getIdleBridgeBackoffFrames(getMode());
    }

    public static int getEmptyBridgeBackoffFrames(){
        return LogicOptimizationPolicy.getEmptyBridgeBackoffFrames(getMode());
    }

    public static int getIdleMendBackoffFrames(){
        return LogicOptimizationPolicy.getIdleMendBackoffFrames(getMode());
    }

    public static int getJammedJunctionBackoffFrames(){
        return LogicOptimizationPolicy.getJammedJunctionBackoffFrames(getMode());
    }

    public static int getBlockedPumpBackoffFrames(){
        return LogicOptimizationPolicy.getBlockedPumpBackoffFrames(getMode());
    }

    public static int getBlockedLandingPadBackoffFrames(){
        return LogicOptimizationPolicy.getBlockedLandingPadBackoffFrames(getMode());
    }

    public static int getSteadyProjectorBackoffFrames(){
        return LogicOptimizationPolicy.getSteadyProjectorBackoffFrames(getMode());
    }

    public static int getIdleTurretBackoffFrames(){
        return LogicOptimizationPolicy.getIdleTurretBackoffFrames(getMode());
    }

    public static void recordBackoffSkip(){
        currentFrameBackoffSkips++;
    }

    public static int getLastFrameBackoffSkips(){
        return lastFrameBackoffSkips;
    }

    public static boolean shouldSkipCooledIdleCrafterWork(){
        return LogicOptimizationPolicy.shouldSkipCooledIdleCrafterWork(getMode());
    }

    public static float getIdleTurretTargetIntervalMultiplier(){
        return LogicOptimizationPolicy.getIdleTurretTargetIntervalMultiplier(getMode());
    }

    public static float getOverdriveReloadMultiplier(){
        return LogicOptimizationPolicy.getOverdriveReloadMultiplier(getMode());
    }

    public static boolean hasPotentialHostile(Team team, float worldX, float worldY, float rangeWorld, boolean targetGround, boolean targetAir, boolean targetBlocks){
        int mode = getMode();
        if(!LogicOptimizationPolicy.shouldUseCoarsePresenceShortCircuit(mode) || team == null){
            return true;
        }
        return presenceGrid.hasPotentialHostile(
            team.id,
            Team.derelict.id,
            worldX,
            worldY,
            rangeWorld,
            targetGround,
            targetAir,
            targetBlocks
        );
    }

    public static boolean hasDamagedAllyBuilding(Team team, float worldX, float worldY, float rangeWorld){
        int mode = getMode();
        if(!LogicOptimizationPolicy.shouldUseCoarsePresenceShortCircuit(mode) || team == null){
            return true;
        }
        return presenceGrid.hasDamagedTeamBuilding(team.id, worldX, worldY, rangeWorld);
    }

    // ---- Internal helpers ----

    private static void refreshUnits(){
        presenceGrid.clearUnits();
        for(Unit u : Groups.unit){
            if(u != null && !u.dead() && u.team != null){
                presenceGrid.markUnit(u.team.id, u.x, u.y, u.isGrounded());
            }
        }
        presenceGrid.setUnitDataReady(true);
    }

    private static void refreshBuildings(){
        presenceGrid.clearBuildings();
        if(state != null && state.teams != null){
            var teams = state.teams.present.size > 0 ? state.teams.present : state.teams.getActive();
            for(int t = 0; t < teams.size; t++){
                TeamData data = teams.get(t);
                if(data == null || data.team == null) continue;
                int teamId = data.team.id;
                var builds = data.buildings;
                for(int i = 0; i < builds.size; i++){
                    Building b = builds.get(i);
                    if(b != null && !b.dead()){
                        presenceGrid.markBuilding(teamId, b.tileX(), b.tileY(), b.damaged());
                    }
                }
            }
        }
        presenceGrid.setBuildingDataReady(true);
    }

    private static void beginChunkedBuildingRebuild(int chunks){
        int totalBuildings = 0;
        buildingChunkTeams.clear();
        if(state != null && state.teams != null){
            var teams = state.teams.present.size > 0 ? state.teams.present : state.teams.getActive();
            for(int t = 0; t < teams.size; t++){
                TeamData data = teams.get(t);
                if(data != null && data.team != null && data.buildings != null){
                    buildingChunkTeams.add(data);
                    totalBuildings += data.buildings.size;
                }
            }
        }
        buildingChunkBudget = Math.max(64, (totalBuildings + chunks - 1) / chunks);
        buildingChunkTeamIdx = 0;
        buildingChunkBuildIdx = 0;
        buildingChunkActive = true;
        buildingRefreshDirty = false;
        presenceGrid.beginBuildingRebuild();
    }

    private static void stepChunkedBuildingRebuild(){
        if(state == null || state.teams == null){
            presenceGrid.commitBuildingRebuild();
            buildingChunkActive = false;
            buildingChunkTeams.clear();
            buildingRefreshTicks = 0;
            buildingRefreshDirty = false;
            return;
        }

        int remaining = buildingChunkBudget;

        while(buildingChunkTeamIdx < buildingChunkTeams.size && remaining > 0){
            TeamData data = buildingChunkTeams.get(buildingChunkTeamIdx);
            if(data == null || data.team == null || data.buildings == null || buildingChunkBuildIdx >= data.buildings.size){
                buildingChunkTeamIdx++;
                buildingChunkBuildIdx = 0;
                continue;
            }

            int teamId = data.team.id;
            var builds = data.buildings;
            int end = Math.min(builds.size, buildingChunkBuildIdx + remaining);
            for(int i = buildingChunkBuildIdx; i < end; i++){
                Building b = builds.get(i);
                if(b != null && !b.dead()){
                    presenceGrid.markStagingBuilding(teamId, b.tileX(), b.tileY(), b.damaged());
                }
            }
            remaining -= (end - buildingChunkBuildIdx);
            buildingChunkBuildIdx = end;

            if(buildingChunkBuildIdx >= builds.size){
                buildingChunkTeamIdx++;
                buildingChunkBuildIdx = 0;
            }
        }

        if(buildingChunkTeamIdx >= buildingChunkTeams.size){
            presenceGrid.commitBuildingRebuild();
            buildingChunkActive = false;
            buildingChunkTeams.clear();
            buildingRefreshTicks = 0;
        }
    }

    private static void resetGridState(){
        lastWorldW = -1;
        lastWorldH = -1;
        unitRefreshTicks = 0;
        buildingRefreshTicks = 0;
        buildingRefreshDirty = false;
        buildingChunkActive = false;
        buildingChunkTeamIdx = 0;
        buildingChunkBuildIdx = 0;
        buildingChunkTeams.clear();
        currentFrameBackoffSkips = 0;
        lastFrameBackoffSkips = 0;
        presenceGrid.clearAll();
    }

    private static void invalidateGridForModeSwitch(){
        unitRefreshTicks = Integer.MAX_VALUE / 2;
        buildingRefreshTicks = Integer.MAX_VALUE / 2;
        buildingRefreshDirty = false;
        buildingChunkActive = false;
        buildingChunkTeamIdx = 0;
        buildingChunkBuildIdx = 0;
        buildingChunkTeams.clear();
        presenceGrid.cancelUnitRebuild();
        presenceGrid.cancelBuildingRebuild();
        presenceGrid.setUnitDataReady(false);
        presenceGrid.setBuildingDataReady(false);
    }

    public static void reportLocalModeToServer(){
        if(net == null || !net.isConnectedClient()) return;
        Call.serverPacketReliable(PACKET_CLIENT_REPORT, Integer.toString(getLocalMode()));
    }

    private static void broadcastHostEffectiveMode(){
        if(net == null || !net.server()) return;
        Call.clientPacketReliable(PACKET_SERVER_SYNC, Integer.toString(arbiter.getEffectiveMode()));
    }

    private static @Nullable String peerKey(@Nullable Player player){
        if(player == null) return null;
        String uuid = player.uuid();
        if(uuid != null && !uuid.isEmpty()){
            return uuid;
        }
        return "p:" + player.id;
    }
}
