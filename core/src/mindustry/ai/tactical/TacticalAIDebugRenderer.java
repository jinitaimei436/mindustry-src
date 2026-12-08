package mindustry.ai.tactical;

import arc.graphics.*;
import arc.graphics.g2d.*;
import arc.math.*;
import arc.math.geom.*;
import arc.struct.*;
import arc.util.*;
import mindustry.ai.tactical.TacticalDoctrinePolicy.*;
import mindustry.ai.tactical.TacticalPathSolver.*;
import mindustry.ai.tactical.TacticalStrategyPolicy.*;
import mindustry.game.*;
import mindustry.game.Teams.*;
import mindustry.gen.*;
import mindustry.graphics.*;

import static arc.Core.*;
import static mindustry.Vars.*;

/**
 * Lightweight developer visualization for the Experimental Tactical AI.
 *
 * Renders high-signal, uncluttered macro telemetry:
 * - Subtle viewport-culled markers only on high-casualty killboxes and detected bait traps.
 * - Color-coded squad centroid rings, macro A* routes, breach markers, staging points, and
 *   shared squad focus-fire targets.
 * - Compact 3-4 line Chinese HUD summary for {@link mindustry.ui.fragments.TacticalAIDebugFragment}.
 *
 * Strictly compatible with Android minSdk = 21.
 */
public final class TacticalAIDebugRenderer{
    private static final Color COL_RALLY = Color.valueOf("ffd37f");
    private static final Color COL_PUSH = Color.valueOf("ff5c5c");
    private static final Color COL_RAID = Color.valueOf("c77dff");
    private static final Color COL_DEFEND = Color.valueOf("56ccf2");
    private static final Color COL_RETREAT = Color.valueOf("b8c2cc");
    private static final Color COL_HUNT = Color.valueOf("ff9f43");
    private static final Color COL_BREACH = Color.valueOf("ffae42");
    private static final Color COL_FOCUS = Color.valueOf("ff3b30");
    private static final Color COL_KILLBOX = Color.valueOf("ff4d4f");
    private static final Color COL_BAIT = Color.valueOf("d966ff");

    private static final Rect tmpView = new Rect();
    private static final StringBuilder labelBuf = new StringBuilder(48);

    private TacticalAIDebugRenderer(){
    }

    /** Called from {@link mindustry.core.Renderer#draw()} when the dev debug toggle is enabled. */
    public static void draw(){
        TacticalAIControllerHub hub = TacticalAIControllerHub.get();
        if(!hub.isActiveForGame() || state == null || state.teams == null || camera == null) return;

        Draw.draw(Layer.overlayUI, () -> {
            camera.bounds(tmpView);
            tmpView.grow(128f);

            Seq<TeamData> activeTeams = state.teams.getActive();
            for(int t = 0; t < activeTeams.size; t++){
                TeamData td = activeTeams.get(t);
                if(td == null || td.team == null) continue;
                Team team = td.team;
                if(team == state.rules.defaultTeam || team == Team.derelict || !team.isAI()) continue;

                TacticalFieldGrid grid = hub.getFieldGridIfCreated(team);
                if(grid != null && grid.hasCommittedSnapshot()){
                    drawNotableDangerCells(grid, tmpView);
                }

                EnemyTheaterCommander commander = hub.getCommanderIfCreated(team);
                if(commander != null){
                    drawSquads(commander.getSquads(), tmpView);
                }
            }

            Draw.reset();
        });
    }

    /** Draws faint highlights ONLY on severe killbox / bait-trap cells inside camera bounds. */
    private static void drawNotableDangerCells(TacticalFieldGrid grid, Rect view){
        int gw = grid.getGridWidth();
        int gh = grid.getGridHeight();
        if(gw <= 0 || gh <= 0) return;

        float cellSize = TacticalFieldGrid.CELL_WORLD_SIZE;
        int minCx = Math.max(0, grid.worldToCellX(view.x));
        int maxCx = Math.min(gw - 1, grid.worldToCellX(view.x + view.width));
        int minCy = Math.max(0, grid.worldToCellY(view.y));
        int maxCy = Math.min(gh - 1, grid.worldToCellY(view.y + view.height));

        for(int cy = minCy; cy <= maxCy; cy++){
            float wy = grid.cellToWorldY(cy);
            for(int cx = minCx; cx <= maxCx; cx++){
                float casualty = grid.getCasualty(cx, cy);
                float bait = grid.getBaitSuspicion(cx, cy);
                if(casualty < 45f && bait < 30f) continue;

                float wx = grid.cellToWorldX(cx);
                if(bait >= 30f){
                    float a = Mathf.clamp((bait - 25f) / 140f, 0.10f, 0.24f);
                    Draw.color(COL_BAIT, a);
                    Fill.square(wx, wy, cellSize * 0.44f);
                    Lines.stroke(0.75f, COL_BAIT);
                    Draw.alpha(a + 0.22f);
                    Lines.square(wx, wy, cellSize * 0.44f);
                }else{
                    float a = Mathf.clamp((casualty - 40f) / 220f, 0.08f, 0.22f);
                    Draw.color(COL_KILLBOX, a);
                    Fill.square(wx, wy, cellSize * 0.44f);
                }
            }
        }
        Draw.reset();
    }

    private static void drawSquads(Seq<EnemySquad> squads, Rect view){
        if(squads == null || squads.size == 0) return;

        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            if(sq == null || sq.members.size <= 0) continue;

            Color col = stateColor(sq.state);
            float cx = sq.centroidX;
            float cy = sq.centroidY;

            // 1. Macro path (remaining A* waypoints, or direct dashed line to objective)
            TacticalPathResult path = sq.path;
            int wpStart = Math.max(0, sq.currentWaypointIndex);
            if(path != null && path.length > 0 && wpStart < path.length){
                Lines.stroke(1.4f, col);
                Draw.alpha(0.75f);
                float prevX = cx;
                float prevY = cy;
                for(int w = wpStart; w < path.length; w++){
                    float wx = path.worldX[w];
                    float wy = path.worldY[w];
                    Lines.line(prevX, prevY, wx, wy);

                    if(path.requiresBreach[w] && view.contains(wx, wy)){
                        Lines.stroke(1.2f, COL_BREACH);
                        Draw.alpha(0.85f);
                        Lines.line(wx - 4.5f, wy - 4.5f, wx + 4.5f, wy + 4.5f);
                        Lines.line(wx - 4.5f, wy + 4.5f, wx + 4.5f, wy - 4.5f);
                        Lines.stroke(1.4f, col);
                        Draw.alpha(0.75f);
                    }
                    prevX = wx;
                    prevY = wy;
                }
                // Subtle link from final waypoint to exact target anchor if offset
                if(Mathf.dst2(prevX, prevY, sq.targetX, sq.targetY) > 64f){
                    Draw.color(col, 0.45f);
                    Lines.stroke(1.0f);
                    Lines.line(prevX, prevY, sq.targetX, sq.targetY);
                }
            }else if(Mathf.dst2(cx, cy, sq.targetX, sq.targetY) > 100f){
                Lines.stroke(1.0f);
                Drawf.dashLine(col, cx, cy, sq.targetX, sq.targetY);
            }

            // 2. Staging / sync hold point when multi-squad coordination is active
            if(sq.coordMode != CoordMode.NONE){
                if(view.contains(sq.stagingX, sq.stagingY)){
                    Drawf.dashCircle(sq.stagingX, sq.stagingY, 10f, col);
                }
                if(Mathf.dst2(cx, cy, sq.stagingX, sq.stagingY) > 256f){
                    Lines.stroke(0.9f);
                    Drawf.dashLine(col, cx, cy, sq.stagingX, sq.stagingY);
                }
            }

            // 3. Final target diamond
            if(view.contains(sq.targetX, sq.targetY)){
                Lines.stroke(1.4f, col);
                Draw.alpha(0.85f);
                Lines.poly(sq.targetX, sq.targetY, 4, 8f);
            }

            // 4. Shared squad focus-fire target line & lock ring
            Teamc focus = sq.sharedFocusTarget;
            if(focus != null && (!(focus instanceof Healthc) || ((Healthc)focus).isValid())){
                float fx = focus.getX();
                float fy = focus.getY();
                if(view.contains(cx, cy) || view.contains(fx, fy)){
                    Lines.stroke(0.9f, COL_FOCUS);
                    Draw.alpha(0.65f);
                    Lines.line(cx, cy, fx, fy);
                    Lines.circle(fx, fy, 7f);
                }
            }

            // 5. Centroid ring & concise 1-line label
            if(view.contains(cx, cy)){
                float rad = Mathf.clamp(11f + sq.members.size * 0.65f, 12f, 24f);
                Lines.stroke(1.6f, col);
                Draw.alpha(0.88f);
                Lines.circle(cx, cy, rad);

                labelBuf.setLength(0);
                labelBuf.append('#').append(sq.id)
                    .append(' ').append(roleShortZh(sq.role))
                    .append('·').append(stateShortZh(sq.state))
                    .append('(').append(sq.members.size).append(')');
                if(sq.coordMode == CoordMode.FEINT_LEAD){
                    labelBuf.append("[诱]");
                }else if(sq.coordMode == CoordMode.FEINT_HOLD || sq.coordMode == CoordMode.STAGING_SYNC){
                    labelBuf.append("[协]");
                }else if(sq.breachCommitmentLocked){
                    labelBuf.append("[锁]");
                }

                Drawf.text(labelBuf.toString(), cx, cy + rad + 6f, col, 0.72f);
            }
        }
        Draw.reset();
    }

    /** Formats a minimal 3-4 line Chinese HUD overview for the corner debug card. */
    public static void buildHudSummary(StringBuilder out){
        out.setLength(0);
        TacticalAIControllerHub hub = TacticalAIControllerHub.get();
        if(!hub.isActiveForGame() || state == null || state.teams == null){
            out.append("[lightgray]实验性AI调试: 当前地图未启用[]");
            return;
        }

        EnemyTheaterCommander primary = null;
        int totalSquads = 0;
        int totalUnits = 0;
        int cRally = 0, cPush = 0, cRaid = 0, cDefend = 0, cRetreat = 0, cHunt = 0;

        Seq<TeamData> activeTeams = state.teams.getActive();
        for(int i = 0; i < activeTeams.size; i++){
            TeamData td = activeTeams.get(i);
            if(td == null || td.team == null) continue;
            Team team = td.team;
            if(team == state.rules.defaultTeam || team == Team.derelict || !team.isAI()) continue;

            EnemyTheaterCommander cmd = hub.getCommanderIfCreated(team);
            if(cmd == null) continue;
            if(primary == null || cmd.getSquads().size > primary.getSquads().size){
                primary = cmd;
            }

            Seq<EnemySquad> squads = cmd.getSquads();
            for(int s = 0; s < squads.size; s++){
                EnemySquad sq = squads.get(s);
                if(sq == null || sq.members.size <= 0) continue;
                totalSquads++;
                totalUnits += sq.members.size;
                switch(sq.state){
                    case RALLY: cRally++; break;
                    case FOCUSED_PUSH: cPush++; break;
                    case FLANK_RAID: cRaid++; break;
                    case DEFEND_BASE: cDefend++; break;
                    case RETREAT: cRetreat++; break;
                    case HUNT_SURVIVORS: cHunt++; break;
                }
            }
        }

        if(primary == null){
            out.append("[accent]实验性AI[]  [lightgray]等待敌方指挥官初始化...[]");
            return;
        }

        TheaterDoctrine doctrine = primary.getActiveDoctrine();
        ShiftReason reason = primary.getLastShiftReason();
        SquadState posture = primary.getTheaterPosture();

        out.append("[accent]实验性AI[]  学说:[stat]")
            .append(doctrine != null ? doctrine.displayNameZh : "未知")
            .append("[]  态势:")
            .append(stateShortZh(posture))
            .append("  强度:")
            .append(Strings.fixed(primary.getMapIntensity(), 2));

        if(reason != null){
            out.append('\n').append("[lightgray]切因: ").append(reason.descriptionZh).append("[]");
        }

        out.append('\n').append("编队:").append(totalSquads).append(" (单位").append(totalUnits).append(')');
        if(cRally > 0) out.append("  [#ffd37f]集结").append(cRally).append("[]");
        if(cPush > 0) out.append("  [#ff5c5c]强推").append(cPush).append("[]");
        if(cRaid > 0) out.append("  [#c77dff]绕后").append(cRaid).append("[]");
        if(cDefend > 0) out.append("  [#56ccf2]回防").append(cDefend).append("[]");
        if(cRetreat > 0) out.append("  [#b8c2cc]撤退").append(cRetreat).append("[]");
        if(cHunt > 0) out.append("  [#ff9f43]清剿").append(cHunt).append("[]");

        CasualtyForensics f = primary.getCasualtyForensics();
        if(f != null){
            float sum = f.groundTurretLoss + f.antiAirLoss + f.mobileForceLoss;
            if(sum > 1f){
                int gPct = Math.round(f.groundTurretLoss * 100f / sum);
                int aPct = Math.round(f.antiAirLoss * 100f / sum);
                int mPct = Math.max(0, 100 - gPct - aPct);
                out.append('\n').append("[lightgray]战损归因: 炮塔").append(gPct)
                    .append("%  防空").append(aPct)
                    .append("%  机动").append(mPct).append("%[]");
            }
        }
    }

    private static Color stateColor(@Nullable SquadState state){
        if(state == null) return COL_RALLY;
        switch(state){
            case RALLY: return COL_RALLY;
            case FOCUSED_PUSH: return COL_PUSH;
            case FLANK_RAID: return COL_RAID;
            case DEFEND_BASE: return COL_DEFEND;
            case RETREAT: return COL_RETREAT;
            case HUNT_SURVIVORS: return COL_HUNT;
            default: return COL_RALLY;
        }
    }

    private static String stateShortZh(@Nullable SquadState state){
        if(state == null) return "待机";
        switch(state){
            case RALLY: return "集结";
            case FOCUSED_PUSH: return "强推";
            case FLANK_RAID: return "绕后";
            case DEFEND_BASE: return "回防";
            case RETREAT: return "撤退";
            case HUNT_SURVIVORS: return "清剿";
            default: return "待机";
        }
    }

    private static String roleShortZh(@Nullable SquadRole role){
        if(role == null) return "编队";
        switch(role){
            case ASSAULT: return "突击";
            case ARTILLERY: return "炮火";
            case AIR_RAIDER: return "空袭";
            case INFILTRATOR: return "渗透";
            default: return "编队";
        }
    }
}
