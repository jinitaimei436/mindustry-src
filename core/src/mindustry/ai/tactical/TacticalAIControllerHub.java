package mindustry.ai.tactical;

import arc.*;
import arc.struct.*;
import arc.util.*;
import mindustry.ai.types.*;
import mindustry.content.*;
import mindustry.entities.units.*;
import mindustry.game.*;
import mindustry.game.EventType.*;
import mindustry.game.Teams.*;
import mindustry.gen.*;
import mindustry.world.*;
import mindustry.world.blocks.defense.*;
import mindustry.world.blocks.defense.turrets.*;
import mindustry.world.blocks.power.*;
import mindustry.world.blocks.storage.*;
import mindustry.world.blocks.units.*;

import static mindustry.Vars.*;

/**
 * Singleton lifecycle hub coordinating the enemy tactical AI subsystem.
 *
 * Responsibilities:
 * - Enforces Serpulo-only activation gated by {@code state.rules.experimentalTacticalAi}.
 * - Enforces strict combat controller whitelist wrapping on {@link mindustry.type.UnitType#createController(Unit)}.
 * - Drives per-team time-sliced {@link TacticalWorldScanner} updates and global 1-per-frame A* path solving.
 * - Listens to {@link WorldLoadEvent}, {@link ResetEvent}, and {@link UnitDestroyEvent} to maintain clean
 *   lifecycle state and casualty memory with zero leaks across sectors/saves.
 *
 * Strictly compatible with Android minSdk = 21.
 */
public final class TacticalAIControllerHub{
    /** Client preference key controlling optional HUD notices when the AI switches tactical doctrine (M4). */
    public static final String SETTING_DOCTRINE_NOTICE = "enemyaitacticnotice";
    /** Dev setting key controlling lightweight world & HUD visualization of experimental tactical AI logic. */
    public static final String SETTING_DEBUG_VISUALIZE = "enemyaitacticdebug";
    private static final int MAX_TEAMS = 256;
    private static final TacticalAIControllerHub INSTANCE = new TacticalAIControllerHub();

    private static final class TeamTacticalContext{
        final Team team;
        final TacticalFieldGrid grid;
        final TacticalWorldScanner scanner;
        final TacticalPathSolver pathSolver;
        final EnemyTheaterCommander commander;

        TeamTacticalContext(Team team){
            this.team = team;
            this.grid = new TacticalFieldGrid();
            this.scanner = new TacticalWorldScanner(team, grid);
            this.pathSolver = new TacticalPathSolver();
            this.commander = new EnemyTheaterCommander(team, grid, pathSolver);
        }

        void reset(){
            commander.reset();
            pathSolver.clearQueue();
            scanner.reset();
        }
    }

    private final TeamTacticalContext[] teamContexts = new TeamTacticalContext[MAX_TEAMS];
    private final Seq<TeamTacticalContext> createdContexts = new Seq<>(false, 4);
    private final Seq<TeamTacticalContext> activeContextsScratch = new Seq<>(false, 4);
    private int pathRoundRobinCursor = 0;
    private boolean eventsRegistered = false;
    private boolean wasActive = false;

    private TacticalAIControllerHub(){
    }

    public static TacticalAIControllerHub get(){
        return INSTANCE;
    }

    /**
     * Pure-Java exact-class whitelist for controllers eligible for tactical AI takeover.
     * Explicitly excludes MissileAI, BuilderAI, MinerAI, LogicAI, AssemblerAI, CargoAI,
     * RepairAI, CommandAI, NoAI, and any unknown subclasses.
     */
    public static boolean isWhitelistedControllerClass(@Nullable Class<?> controllerClass){
        if(controllerClass == null) return false;
        return controllerClass == GroundAI.class
            || controllerClass == FlyingAI.class
            || controllerClass == HugAI.class
            || controllerClass == DefenderAI.class
            || controllerClass == FlyingFollowAI.class
            || controllerClass == SuicideAI.class;
    }

    /**
     * Returns whether the Experimental Tactical AI is currently active for the running game.
     * Restricted strictly to singleplayer/server Serpulo non-PvP matches when the rule is enabled.
     */
    public boolean isActiveForGame(){
        if(state == null || state.rules == null) return false;
        if(net != null && net.client()) return false;
        if(state.isEditor() || state.rules.pvp) return false;
        if(!state.rules.experimentalTacticalAi) return false;
        return state.getPlanet() == Planets.serpulo;
    }

    /**
     * Hook invoked from {@link mindustry.type.UnitType#createController(Unit)}.
     * Wraps whitelisted enemy combat controllers in {@link TacticalUnitAI}; leaves all other
     * units, player units, non-Serpulo planets, and exempted controllers completely untouched.
     */
    public UnitController maybeWrapController(@Nullable Unit unit, UnitController base){
        if(unit == null || base == null) return base;
        if(!isActiveForGame()) return base;
        if(!(base instanceof AIController)) return base;
        if(unit.team == null || unit.team == state.rules.defaultTeam || unit.team == Team.derelict) return base;
        if(!unit.team.isAI()) return base;
        if(!isWhitelistedControllerClass(base.getClass())) return base;

        TacticalUnitProfile profile = TacticalUnitProfile.from(unit.type, base.getClass());
        return new TacticalUnitAI((AIController)base, profile);
    }

    /** Called once per tick from {@link mindustry.core.Logic#update()} on server/singleplayer. */
    public void update(){
        ensureEventsRegistered();

        if(!isActiveForGame()){
            if(wasActive){
                resetAll();
                wasActive = false;
            }
            return;
        }
        wasActive = true;

        Seq<TeamData> activeTeams = state.teams.getActive();
        activeContextsScratch.clear();
        for(int i = 0; i < activeTeams.size; i++){
            TeamData td = activeTeams.get(i);
            if(td == null || td.team == null) continue;
            Team team = td.team;
            if(team == state.rules.defaultTeam || team == Team.derelict || !team.isAI()) continue;

            TeamTacticalContext ctx = getOrCreateContext(team);
            if(ctx == null) continue;
            ctx.scanner.update();
            ctx.commander.update(Time.delta);
            if(ctx.grid.hasCommittedSnapshot()){
                activeContextsScratch.add(ctx);
            }
        }

        // Enforce global 1-A*-per-frame budget across all AI teams using each team's own grid & solver
        int activeCount = activeContextsScratch.size;
        if(activeCount > 0){
            if(pathRoundRobinCursor >= activeCount){
                pathRoundRobinCursor = 0;
            }
            for(int attempt = 0; attempt < activeCount; attempt++){
                int idx = (pathRoundRobinCursor + attempt) % activeCount;
                TeamTacticalContext ctx = activeContextsScratch.get(idx);
                if(ctx.pathSolver.processOneRequest(ctx.grid)){
                    pathRoundRobinCursor = (idx + 1) % activeCount;
                    break;
                }
            }
        }
    }

    /** Callback from {@link TacticalUnitAI#removed(Unit)} to cleanly detach squad membership. */
    public void onUnitRemoved(TacticalUnitAI controller, @Nullable Unit unit){
        if(controller == null) return;
        if(controller.squad != null){
            controller.squad.removeMember(unit);
            controller.squad = null;
        }
        controller.squadId = -1;
    }

    /** Returns the live {@link TacticalFieldGrid} for an AI team, creating it if needed. */
    public @Nullable TacticalFieldGrid getFieldGrid(@Nullable Team team){
        TeamTacticalContext ctx = getOrCreateContext(team);
        return ctx != null ? ctx.grid : null;
    }

    /** Returns the live {@link EnemyTheaterCommander} for an AI team, creating it if needed. */
    public @Nullable EnemyTheaterCommander getCommander(@Nullable Team team){
        TeamTacticalContext ctx = getOrCreateContext(team);
        return ctx != null ? ctx.commander : null;
    }

    public @Nullable TacticalPathSolver getPathSolver(@Nullable Team team){
        TeamTacticalContext ctx = getOrCreateContext(team);
        return ctx != null ? ctx.pathSolver : null;
    }

    /** Read-only lookup for debug visualization; never lazily creates a team context. */
    public @Nullable TacticalFieldGrid getFieldGridIfCreated(@Nullable Team team){
        if(team == null) return null;
        int id = team.id;
        if(id < 0 || id >= MAX_TEAMS) return null;
        TeamTacticalContext ctx = teamContexts[id];
        return ctx != null ? ctx.grid : null;
    }

    /** Read-only lookup for debug visualization; never lazily creates a team context. */
    public @Nullable EnemyTheaterCommander getCommanderIfCreated(@Nullable Team team){
        if(team == null) return null;
        int id = team.id;
        if(id < 0 || id >= MAX_TEAMS) return null;
        TeamTacticalContext ctx = teamContexts[id];
        return ctx != null ? ctx.commander : null;
    }

    /** Clears all per-team perception grids, scanners, commanders, and queued path requests. */
    public void resetAll(){
        activeContextsScratch.clear();
        pathRoundRobinCursor = 0;
        for(int i = 0; i < createdContexts.size; i++){
            createdContexts.get(i).reset();
        }
    }

    private @Nullable TeamTacticalContext getOrCreateContext(@Nullable Team team){
        if(team == null) return null;
        int id = team.id;
        if(id < 0 || id >= MAX_TEAMS) return null;
        TeamTacticalContext ctx = teamContexts[id];
        if(ctx == null){
            ctx = new TeamTacticalContext(team);
            teamContexts[id] = ctx;
            createdContexts.add(ctx);
        }
        return ctx;
    }

    private void ensureEventsRegistered(){
        if(eventsRegistered) return;
        eventsRegistered = true;

        Events.on(WorldLoadEvent.class, e -> resetAll());
        Events.on(ResetEvent.class, e -> resetAll());
        Events.on(UnitDestroyEvent.class, e -> {
            if(!isActiveForGame() || e == null || e.unit == null) return;
            Unit dead = e.unit;
            Team team = dead.team;
            if(team == null || team == state.rules.defaultTeam || team == Team.derelict || !team.isAI()) return;
            if(dead.controller() instanceof MissileAI) return;

            TeamTacticalContext ctx = getOrCreateContext(team);
            if(ctx == null || ctx.grid.getCellCount() <= 0) return;

            float penalty = Math.max(12f, Math.min(250f, dead.maxHealth * 0.08f));
            ctx.grid.recordCasualty(dead.x, dead.y, penalty);
            ctx.commander.recordUnitDeathForensics(dead);
        });
        Events.on(TileChangeEvent.class, e -> {
            if(e == null || e.tile == null || createdContexts.size == 0) return;
            if(world != null && world.isGenerating()) return;
            if(!isActiveForGame()) return;

            int tx = e.tile.x;
            int ty = e.tile.y;
            int size = e.tile.block() != null ? e.tile.block().size : 1;
            for(int i = 0; i < createdContexts.size; i++){
                createdContexts.get(i).scanner.markTileDirty(tx, ty, size);
            }
        });
        Events.on(BlockBuildEndEvent.class, e -> {
            if(!isActiveForGame() || e == null || e.tile == null || e.team == null) return;
            if(e.team == Team.derelict || e.team.isAI()) return;

            float wx = e.tile.worldx();
            float wy = e.tile.worldy();
            Block blk = e.tile.block();
            int size = blk != null ? blk.size : 1;
            float heat = e.breaking ? 24f : 18f;
            if(blk instanceof Wall || blk instanceof BaseTurret){
                heat *= 1.35f;
            }

            for(int i = 0; i < createdContexts.size; i++){
                TeamTacticalContext ctx = createdContexts.get(i);
                if(ctx.grid.getCellCount() > 0){
                    ctx.grid.recordBuildChurnEvent(wx, wy, e.breaking, heat);
                    ctx.scanner.markTileDirty(e.tile.x, e.tile.y, size);
                }
            }
        });
        Events.on(BuildDamageEvent.class, e -> {
            if(!isActiveForGame() || e == null || e.build == null) return;
            Building b = e.build;
            Team team = b.team;
            if(team == null || team == state.rules.defaultTeam || team == Team.derelict || !team.isAI()) return;

            TeamTacticalContext ctx = getOrCreateContext(team);
            if(ctx == null || ctx.grid.getCellCount() <= 0) return;

            float rawDmg = e.source != null ? Math.max(8f, Math.min(200f, e.source.damage)) : 20f;
            float mult = 1f;
            Block block = b.block;
            if(block instanceof CoreBlock){
                mult = 3.0f;
            }else if(block instanceof BaseTurret || block instanceof PowerGenerator
                || block instanceof UnitFactory || block instanceof Reconstructor){
                mult = 1.5f;
            }
            ctx.grid.recordFriendlyDamage(b.x, b.y, rawDmg * mult);
        });
    }
}
