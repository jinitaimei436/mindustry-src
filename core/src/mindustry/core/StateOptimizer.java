package mindustry.core;

import arc.*;
import arc.util.*;
import mindustry.core.StateOptimizationPolicy.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;

import static mindustry.Vars.*;

/**
 * Runtime coordinator for 3-mode state-update (cyan bar / stateUpdate) optimization.
 *
 * <p>Independent from {@link LogicOptimizer} ({@code "logicoptmode"}) and
 * {@code RenderOptimizer} ({@code "renderoptmode"}), persisted under {@link #SETTING_MODE}
 * (default {@code MODE_OFF}). Uses the same reliable custom-packet max-mode arbitration
 * in multiplayer so all peers share identical simulation parameters, while purely local
 * visual fog optimizations can also honor the client's local setting.
 */
public final class StateOptimizer{

    public static final String SETTING_MODE = "stateoptmode";

    public static final String PACKET_CLIENT_REPORT = "mindustry_stateopt_report";
    public static final String PACKET_SERVER_SYNC = "mindustry_stateopt_sync";

    private static final MultiplayerModeArbiter arbiter = new MultiplayerModeArbiter();

    private static boolean eventsInitialized = false;
    private static boolean clientNetRegistered = false;
    private static boolean serverNetRegistered = false;

    private static int localMode = StateOptimizationPolicy.MODE_OFF;
    private static boolean localModeLoaded = false;

    private static boolean remoteSyncReceived = false;
    private static int remoteSyncedMode = StateOptimizationPolicy.MODE_OFF;

    private StateOptimizer(){
    }

    /** Registers lifecycle event hooks once (called from Logic constructor). */
    public static void init(){
        if(eventsInitialized) return;
        eventsInitialized = true;

        reloadLocalModeFromSettings();

        Events.on(WorldLoadEvent.class, e -> {
            if(net != null && net.server()){
                arbiter.setHostMode(getLocalMode());
                broadcastHostEffectiveMode();
            }
        });

        Events.on(ResetEvent.class, e -> {
            if(net == null || !net.active()){
                onSessionReset();
            }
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
            int synced = StateOptimizationPolicy.parseMode(contents, StateOptimizationPolicy.MODE_OFF);
            remoteSyncReceived = true;
            remoteSyncedMode = synced;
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
            int reported = StateOptimizationPolicy.parseMode(contents, StateOptimizationPolicy.MODE_OFF);
            int before = arbiter.getEffectiveMode();
            int after = arbiter.setPeerMode(key, reported);

            if(after != before){
                broadcastHostEffectiveMode();
            }else if(player.con != null){
                Call.clientPacketReliable(player.con, PACKET_SERVER_SYNC, Integer.toString(after));
            }
        });
    }

    public static void onSessionReset(){
        remoteSyncReceived = false;
        remoteSyncedMode = StateOptimizationPolicy.MODE_OFF;
        arbiter.reset(getLocalMode());
    }

    public static void reloadLocalModeFromSettings(){
        localModeLoaded = true;
        if(Core.settings != null){
            localMode = StateOptimizationPolicy.clampMode(
                Core.settings.getInt(SETTING_MODE, StateOptimizationPolicy.MODE_OFF)
            );
        }else{
            localMode = StateOptimizationPolicy.MODE_OFF;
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
        int clamped = StateOptimizationPolicy.clampMode(mode);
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
                broadcastHostEffectiveMode();
            }
        }else{
            arbiter.setHostMode(clamped);
        }
    }

    /**
     * Returns the simulation-wide arbitrated mode:
     * - Singleplayer: local setting.
     * - Host/server: max(host setting, all connected clients' settings).
     * - Client (co-located or detached): host-broadcasted mode (safely MODE_OFF against an unmodified server).
     */
    public static int getMode(){
        if(net != null){
            if(net.isConnectedClient()){
                return remoteSyncReceived ? remoteSyncedMode : StateOptimizationPolicy.MODE_OFF;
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

    /**
     * Mode for purely client-local visual state work (such as FogControl visibility slicing):
     * respects both the session-wide mode and the local client's setting without causing desync.
     */
    public static int getVisualMode(){
        int simMode = getMode();
        int locMode = getLocalMode();
        return locMode > simMode ? locMode : simMode;
    }

    public static boolean isEnabled(){
        return getMode() != StateOptimizationPolicy.MODE_OFF;
    }

    public static String modeLabel(int mode){
        int m = StateOptimizationPolicy.clampMode(mode);
        if(m == StateOptimizationPolicy.MODE_OFF) return "关闭（原版）";
        if(m == StateOptimizationPolicy.MODE_AGGRESSIVE) return "激进（低端机）";
        return "普通（无感）";
    }

    public static void reportLocalModeToServer(){
        if(net == null || !net.isConnectedClient()) return;
        Call.serverPacketReliable(PACKET_CLIENT_REPORT, Integer.toString(getLocalMode()));
    }

    // ---- Policy queries for stateUpdate subsystems ----

    public static boolean shouldOptimizeTeamStats(){
        return StateOptimizationPolicy.shouldOptimizeTeamStats(getMode());
    }

    public static boolean shouldOptimizeFogLocks(){
        return StateOptimizationPolicy.shouldOptimizeFogLocks(getVisualMode());
    }

    public static int getFogBuildVisibilityChunks(){
        return StateOptimizationPolicy.getFogBuildVisibilityChunks(getVisualMode());
    }

    public static int getFogDynamicUpdateIntervalMs(){
        return StateOptimizationPolicy.getFogDynamicUpdateIntervalMs(getVisualMode());
    }

    public static boolean shouldUseZeroGcPathCleanup(){
        return StateOptimizationPolicy.shouldUseZeroGcPathCleanup(getMode());
    }

    public static long getPathfinderRefreshIntervalMs(){
        return StateOptimizationPolicy.getPathfinderRefreshIntervalMs(getMode());
    }

    public static boolean shouldOptimizeGlobalSyncInternals(){
        return StateOptimizationPolicy.shouldOptimizeGlobalSyncInternals(getMode());
    }

    public static boolean shouldOptimizeMacroAiInternals(){
        return StateOptimizationPolicy.shouldOptimizeMacroAiInternals(getMode());
    }

    public static boolean shouldSkipIdleEnvAttrs(){
        return StateOptimizationPolicy.shouldSkipIdleEnvAttrs(getMode());
    }

    public static int getBuildingGridRebuildChunks(){
        return StateOptimizationPolicy.getBuildingGridRebuildChunks(getMode());
    }

    public static float computeTeamPhaseOffset(int teamId, float periodTicks){
        return StateOptimizationPolicy.computeTeamPhaseOffset(teamId, periodTicks);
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
