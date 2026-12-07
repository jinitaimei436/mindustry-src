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
    private static final int MAX_TEAMS = 256;
    private static final TacticalAIControllerHub INSTANCE = new TacticalAIControllerHub();

    private static final class TeamTacticalContext{
        final Team team;
        final TacticalFieldGrid grid;
        final TacticalWorldScanner scanner;

        TeamTacticalContext(Team team){
            this.team = team;
            this.grid = new TacticalFieldGrid();
            this.scanner = new TacticalWorldScanner(team, grid);
        }

        void reset(){
            scanner.reset();
        }
    }

    private final TeamTacticalContext[] teamContexts = new TeamTacticalContext[MAX_TEAMS];
    private final TacticalPathSolver pathSolver = new TacticalPathSolver();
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
        TeamTacticalContext primaryCtx = null;
        for(int i = 0; i < activeTeams.size; i++){
            TeamData td = activeTeams.get(i);
            if(td == null || td.team == null) continue;
            Team team = td.team;
            if(team == state.rules.defaultTeam || team == Team.derelict || !team.isAI()) continue;

            TeamTacticalContext ctx = getOrCreateContext(team);
            if(ctx == null) continue;
            ctx.scanner.update();
            if(primaryCtx == null || team == state.rules.waveTeam){
                primaryCtx = ctx;
            }
        }

        // Enforce global 1-A*-per-frame budget across all active squads
        if(primaryCtx != null && primaryCtx.grid.hasCommittedSnapshot()){
            pathSolver.processOneRequest(primaryCtx.grid);
        }
    }

    /** Callback from {@link TacticalUnitAI#removed(Unit)} (reserved for M2 squad membership cleanup). */
    public void onUnitRemoved(TacticalUnitAI controller, @Nullable Unit unit){
        if(controller != null){
            controller.squadId = -1;
        }
    }

    /** Returns the live {@link TacticalFieldGrid} for an AI team, creating it if needed. */
    public @Nullable TacticalFieldGrid getFieldGrid(@Nullable Team team){
        TeamTacticalContext ctx = getOrCreateContext(team);
        return ctx != null ? ctx.grid : null;
    }

    public TacticalPathSolver getPathSolver(){
        return pathSolver;
    }

    /** Clears all per-team perception grids, scanners, and queued path requests. */
    public void resetAll(){
        pathSolver.clearQueue();
        for(int i = 0; i < teamContexts.length; i++){
            if(teamContexts[i] != null){
                teamContexts[i].reset();
            }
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
        });
    }
}
