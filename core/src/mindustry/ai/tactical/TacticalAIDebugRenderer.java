package mindustry.ai.tactical;

import arc.graphics.*;
import arc.graphics.g2d.*;
import arc.math.*;
import arc.math.geom.*;
import arc.struct.*;
import arc.util.*;
import mindustry.ai.tactical.TacticalDoctrinePolicy.*;
import mindustry.ai.tactical.TacticalFieldGrid.*;
import mindustry.ai.tactical.TacticalPathSolver.*;
import mindustry.ai.tactical.TacticalStrategyPolicy.*;
import mindustry.game.*;
import mindustry.game.Teams.*;
import mindustry.gen.*;
import mindustry.graphics.*;

import static arc.Core.*;
import static mindustry.Vars.*;

/**
 * Lightweight developer visualization for Experimental Tactical AI v2.0.
 *
 * Renders high-signal, low-clutter macro telemetry (viewport-culled, zero per-frame GC):
 * - Subtle highlights only on severe killbox / bait-trap cells.
 * - Active hot-breach pulse rings (up to 4) and confirmed outgoing player thrust prediction lines.
 * - Color-coded squad centroid rings with concise 1-line archetype + state labels, macro A* routes,
 *   intercept vectors, shared focus-fire locks, and tiny '+' markers on T3-T5 wounded-rotating units.
 * - Compact 4-5 line Chinese HUD summary for {@link mindustry.ui.fragments.TacticalAIDebugFragment}.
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
    private static final Color COL_INTERCEPT = Color.valueOf("00e5c0");
    private static final Color COL_REPAIR = Color.valueOf("4ce88a");
    private static final Color COL_BREACH = Color.valueOf("ffae42");
    private static final Color COL_HOT_BREACH = Color.valueOf("ff6b2b");
    private static final Color COL_THRUST = Color.valueOf("ffe066");
    private static final Color COL_ROTATE = Color.valueOf("69f0ae");
    private static final Color COL_FOCUS = Color.valueOf("ff3b30");
    private static final Color COL_KILLBOX = Color.valueOf("ff4d4f");
    private static final Color COL_BAIT = Color.valueOf("d966ff");

    private static final Rect tmpView = new Rect();
    private static final StringBuilder labelBuf = new StringBuilder(64);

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
                    drawHotBreaches(grid, tmpView);
                    drawOutgoingThrusts(grid, tmpView);
                }

                EnemyTheaterCommander commander = hub.getCommanderIfCreated(team);
                if(commander != null){
                    drawSquads(commander.getSquads(), tmpView);
                }
            }

            Lines.stroke(1f);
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
        Lines.stroke(1f);
        Draw.reset();
    }

    /** Draws compact pulsing dashed rings for active hot defense breaches (max 4, auto-fading). */
    private static void drawHotBreaches(TacticalFieldGrid grid, Rect view){
        float pulse = Mathf.absin(Time.time, 7f, 3.5f);
        for(int i = 0; i < TacticalFieldGrid.MAX_HOT_BREACHES; i++){
            HotBreach hb = grid.getHotBreach(i);
            if(hb == null || !hb.active) continue;
            if(!view.contains(hb.worldX, hb.worldY)) continue;

            float lifeRatio = Mathf.clamp(hb.remainingSec / TacticalFieldGrid.HOT_BREACH_DURATION_SEC, 0.25f, 1f);
            float rad = 16f + pulse;

            Lines.stroke(1.35f, COL_HOT_BREACH);
            Draw.alpha(0.35f + 0.55f * lifeRatio);
            Lines.dashCircle(hb.worldX, hb.worldY, rad);
            Lines.stroke(1.05f, COL_HOT_BREACH);
            Draw.alpha(0.45f + 0.45f * lifeRatio);
            Lines.line(hb.worldX - 5.5f, hb.worldY, hb.worldX + 5.5f, hb.worldY);
            Lines.line(hb.worldX, hb.worldY - 5.5f, hb.worldX, hb.worldY + 5.5f);

            boolean g = (hb.domainMask & TacticalFieldGrid.BREACH_GROUND) != 0;
            boolean a = (hb.domainMask & TacticalFieldGrid.BREACH_AIR) != 0;
            String tag = (g && !a) ? "破口·地" : (a && !g) ? "破口·空" : "破口";
            Drawf.text(tag, hb.worldX, hb.worldY + rad + 5f, COL_HOT_BREACH, 0.68f);
        }
        Lines.stroke(1f);
        Draw.reset();
    }

    /** Draws confirmed (>=2s) outgoing player strike clusters and their predicted destination vectors. */
    private static void drawOutgoingThrusts(TacticalFieldGrid grid, Rect view){
        for(int i = 0; i < TacticalFieldGrid.MAX_THRUST_CLUSTERS; i++){
            HostileThrustCluster cl = grid.getThrustCluster(i);
            if(cl == null || !cl.isConfirmed()) continue;

            boolean srcIn = view.contains(cl.centroidX, cl.centroidY);
            boolean dstIn = view.contains(cl.predTargetX, cl.predTargetY);
            if(!srcIn && !dstIn) continue;

            if(Mathf.dst2(cl.centroidX, cl.centroidY, cl.predTargetX, cl.predTargetY) > 144f){
                Lines.stroke(1.1f);
                Drawf.dashLine(COL_THRUST, cl.centroidX, cl.centroidY, cl.predTargetX, cl.predTargetY);
            }

            if(srcIn){
                Lines.stroke(1.2f, COL_THRUST);
                Draw.alpha(0.82f);
                Lines.circle(cl.centroidX, cl.centroidY, 13f);
                String tag = cl.predictedOwnCoreIdx >= 0 ? "预警·核" : (cl.isAirDominant() ? "预警·空" : "预警");
                Drawf.text(tag, cl.centroidX, cl.centroidY + 18f, COL_THRUST, 0.66f);
            }
            if(dstIn){
                Lines.stroke(1.1f, COL_THRUST);
                Draw.alpha(0.78f);
                Lines.poly(cl.predTargetX, cl.predTargetY, 4, 6.5f);
            }
        }
        Lines.stroke(1f);
        Draw.reset();
    }

    private static void drawSquads(Seq<EnemySquad> squads, Rect view){
        if(squads == null || squads.size == 0) return;

        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            if(sq == null || sq.members.size <= 0) continue;

            Color col = squadAccentColor(sq);
            float cx = sq.centroidX;
            float cy = sq.centroidY;

            // 1. Macro path (remaining A* waypoints, or direct dashed line to objective)
            TacticalPathResult path = sq.path;
            int wpStart = Math.max(0, sq.currentWaypointIndex);
            if(path != null && path.length > 0 && wpStart < path.length){
                Lines.stroke(1.35f, col);
                Draw.alpha(0.72f);
                float prevX = cx;
                float prevY = cy;
                for(int w = wpStart; w < path.length; w++){
                    float wx = path.worldX[w];
                    float wy = path.worldY[w];
                    Lines.line(prevX, prevY, wx, wy);

                    if(path.requiresBreach[w] && view.contains(wx, wy)){
                        Lines.stroke(1.15f, COL_BREACH);
                        Draw.alpha(0.82f);
                        Lines.line(wx - 4f, wy - 4f, wx + 4f, wy + 4f);
                        Lines.line(wx - 4f, wy + 4f, wx + 4f, wy - 4f);
                        Lines.stroke(1.35f, col);
                        Draw.alpha(0.72f);
                    }
                    prevX = wx;
                    prevY = wy;
                }
                if(Mathf.dst2(prevX, prevY, sq.targetX, sq.targetY) > 64f){
                    Draw.color(col, 0.42f);
                    Lines.stroke(0.95f);
                    Lines.line(prevX, prevY, sq.targetX, sq.targetY);
                }
            }else if(Mathf.dst2(cx, cy, sq.targetX, sq.targetY) > 100f){
                Lines.stroke(1.0f);
                Drawf.dashLine(col, cx, cy, sq.targetX, sq.targetY);
            }

            // 2. Intercept meeting-point vector for active INTERCEPT squads
            if(sq.state == SquadState.INTERCEPT && Mathf.dst2(cx, cy, sq.interceptTargetX, sq.interceptTargetY) > 64f){
                if(view.contains(cx, cy) || view.contains(sq.interceptTargetX, sq.interceptTargetY)){
                    Lines.stroke(1.25f);
                    Drawf.dashLine(COL_INTERCEPT, cx, cy, sq.interceptTargetX, sq.interceptTargetY);
                    if(view.contains(sq.interceptTargetX, sq.interceptTargetY)){
                        Lines.stroke(1.3f, COL_INTERCEPT);
                        Draw.alpha(0.88f);
                        Lines.poly(sq.interceptTargetX, sq.interceptTargetY, 4, 7.5f);
                    }
                }
            }

            // 3. Staging / sync hold point when multi-squad coordination is active
            if(sq.coordMode != CoordMode.NONE){
                if(view.contains(sq.stagingX, sq.stagingY)){
                    Drawf.dashCircle(sq.stagingX, sq.stagingY, 10f, col);
                }
                if(Mathf.dst2(cx, cy, sq.stagingX, sq.stagingY) > 256f){
                    Lines.stroke(0.85f);
                    Drawf.dashLine(col, cx, cy, sq.stagingX, sq.stagingY);
                }
            }

            // 4. Final target diamond (skip duplicate if intercept diamond already sits on same point)
            if(sq.state != SquadState.INTERCEPT && view.contains(sq.targetX, sq.targetY)){
                Lines.stroke(1.35f, col);
                Draw.alpha(0.82f);
                Lines.poly(sq.targetX, sq.targetY, 4, 7.5f);
            }

            // 5. Shared squad focus-fire target line & lock ring
            Teamc focus = sq.sharedFocusTarget;
            if(focus != null && (!(focus instanceof Healthc) || ((Healthc)focus).isValid())){
                float fx = focus.getX();
                float fy = focus.getY();
                if(view.contains(cx, cy) || view.contains(fx, fy)){
                    Lines.stroke(0.85f, COL_FOCUS);
                    Draw.alpha(0.62f);
                    Lines.line(cx, cy, fx, fy);
                    Lines.circle(fx, fy, 6.5f);
                }
            }

            // 6. Tiny '+' micro-marker above T3-T5 units currently executing wounded rotation
            if(sq.woundedRotatingCount > 0){
                Lines.stroke(1.1f, COL_ROTATE);
                Draw.alpha(0.90f);
                for(int m = 0; m < sq.members.size; m++){
                    Unit u = sq.members.get(m);
                    if(u == null || !u.isValid()) continue;
                    if(!(u.controller() instanceof TacticalUnitAI)) continue;
                    if(!((TacticalUnitAI)u.controller()).isWoundedRotating()) continue;
                    if(!view.contains(u.x, u.y)) continue;
                    float py = u.y + u.hitSize * 0.55f + 5f;
                    Lines.line(u.x - 3.2f, py, u.x + 3.2f, py);
                    Lines.line(u.x, py - 3.2f, u.x, py + 3.2f);
                }
            }

            // 7. Centroid ring & concise 1-line label: #id 职能·状态(人数)[标签]
            if(view.contains(cx, cy)){
                float rad = Mathf.clamp(11f + sq.members.size * 0.60f, 12f, 23f);
                Lines.stroke(1.55f, col);
                Draw.alpha(0.88f);
                Lines.circle(cx, cy, rad);

                labelBuf.setLength(0);
                labelBuf.append('#').append(sq.id)
                    .append(' ').append(archetypeShortZh(sq.archetype, sq.role))
                    .append('·').append(squadStateLabelZh(sq))
                    .append('(').append(sq.members.size).append(')');
                if(sq.committingCoreRush){
                    labelBuf.append("[冲]");
                }else if(sq.coordMode == CoordMode.FEINT_LEAD){
                    labelBuf.append("[诱]");
                }else if(sq.coordMode == CoordMode.FEINT_HOLD || sq.coordMode == CoordMode.STAGING_SYNC){
                    labelBuf.append("[协]");
                }else if(sq.breachCommitmentLocked){
                    labelBuf.append("[破]");
                }

                Drawf.text(labelBuf.toString(), cx, cy + rad + 5.5f, col, 0.70f);
            }
        }
        Lines.stroke(1f);
        Draw.reset();
    }

    /** Formats a compact 4-5 line Chinese HUD overview for the corner debug card. */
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
        int hotBreachTotal = 0;
        int thrustTotal = 0;
        // 5-archetype counts
        int aMain = 0, aKite = 0, aDecap = 0, aHarass = 0, aRepair = 0;
        // 7-state counts
        int cRally = 0, cPush = 0, cRaid = 0, cIntercept = 0, cDefend = 0, cRetreat = 0, cHunt = 0;

        Seq<TeamData> activeTeams = state.teams.getActive();
        for(int i = 0; i < activeTeams.size; i++){
            TeamData td = activeTeams.get(i);
            if(td == null || td.team == null) continue;
            Team team = td.team;
            if(team == state.rules.defaultTeam || team == Team.derelict || !team.isAI()) continue;

            TacticalFieldGrid grid = hub.getFieldGridIfCreated(team);
            if(grid != null && grid.hasCommittedSnapshot()){
                hotBreachTotal += grid.getActiveHotBreachCount();
                thrustTotal += grid.getConfirmedThrustClusterCount();
            }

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
                if(sq.archetype != null){
                    switch(sq.archetype){
                        case MAIN_PUSH: aMain++; break;
                        case SKIRMISH_KITE: aKite++; break;
                        case DECAPITATE: aDecap++; break;
                        case HARASS: aHarass++; break;
                        case FIELD_REPAIR: aRepair++; break;
                    }
                }
                switch(sq.state){
                    case RALLY: cRally++; break;
                    case FOCUSED_PUSH: cPush++; break;
                    case FLANK_RAID: cRaid++; break;
                    case INTERCEPT: cIntercept++; break;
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

        // Line 1: Doctrine, theater posture, intensity
        out.append("[accent]实验性AI[]  学说:[stat]")
            .append(doctrine != null ? doctrine.displayNameZh : "未知")
            .append("[]  态势:")
            .append(stateShortZh(posture))
            .append("  强度:")
            .append(Strings.fixed(primary.getMapIntensity(), 2));

        // Line 2: Doctrine shift reason + live hot-breach & confirmed-thrust counts
        out.append('\n').append("[lightgray]切因: ")
            .append(reason != null ? reason.descriptionZh : "初始开局")
            .append("[]  |  [#ff6b2b]破口:").append(hotBreachTotal)
            .append("[]  [#ffe066]预警:").append(thrustTotal).append("[]");

        // Line 3: Squad count + non-zero 5-archetype breakdown
        out.append('\n').append("编队:").append(totalSquads).append('(').append(totalUnits).append("兵)");
        if(aMain > 0) out.append("  主力").append(aMain);
        if(aKite > 0) out.append("  拉扯").append(aKite);
        if(aDecap > 0) out.append("  [#ff8a65]斩首").append(aDecap).append("[]");
        if(aHarass > 0) out.append("  [#c77dff]骚扰").append(aHarass).append("[]");
        if(aRepair > 0) out.append("  [#4ce88a]救护").append(aRepair).append("[]");

        // Line 4: Non-zero 7-state breakdown
        out.append('\n').append("状态:");
        if(totalSquads == 0){
            out.append(" [lightgray]无活跃编队[]");
        }else{
            if(cPush > 0) out.append(" [#ff5c5c]强推").append(cPush).append("[]");
            if(cRaid > 0) out.append(" [#c77dff]绕后").append(cRaid).append("[]");
            if(cIntercept > 0) out.append(" [#00e5c0]拦截").append(cIntercept).append("[]");
            if(cDefend > 0) out.append(" [#56ccf2]回防").append(cDefend).append("[]");
            if(cRetreat > 0) out.append(" [#b8c2cc]撤退").append(cRetreat).append("[]");
            if(cRally > 0) out.append(" [#ffd37f]集结").append(cRally).append("[]");
            if(cHunt > 0) out.append(" [#ff9f43]清剿").append(cHunt).append("[]");
        }

        // Line 5 (optional): Casualty forensics when meaningful losses exist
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

    private static Color squadAccentColor(EnemySquad sq){
        if(sq != null && sq.archetype == TacticalArchetype.FIELD_REPAIR && sq.state != SquadState.RETREAT){
            return COL_REPAIR;
        }
        return stateColor(sq != null ? sq.state : null);
    }

    private static Color stateColor(@Nullable SquadState state){
        if(state == null) return COL_RALLY;
        switch(state){
            case RALLY: return COL_RALLY;
            case FOCUSED_PUSH: return COL_PUSH;
            case FLANK_RAID: return COL_RAID;
            case INTERCEPT: return COL_INTERCEPT;
            case DEFEND_BASE: return COL_DEFEND;
            case RETREAT: return COL_RETREAT;
            case HUNT_SURVIVORS: return COL_HUNT;
            default: return COL_RALLY;
        }
    }

    private static String squadStateLabelZh(@Nullable EnemySquad sq){
        if(sq == null) return "待机";
        if(sq.archetype == TacticalArchetype.FIELD_REPAIR){
            if(sq.state == SquadState.FOCUSED_PUSH) return "支援";
            if(sq.state == SquadState.RALLY) return "待命";
        }
        return stateShortZh(sq.state);
    }

    private static String stateShortZh(@Nullable SquadState state){
        if(state == null) return "待机";
        switch(state){
            case RALLY: return "集结";
            case FOCUSED_PUSH: return "强推";
            case FLANK_RAID: return "绕后";
            case INTERCEPT: return "拦截";
            case DEFEND_BASE: return "回防";
            case RETREAT: return "撤退";
            case HUNT_SURVIVORS: return "清剿";
            default: return "待机";
        }
    }

    private static String archetypeShortZh(@Nullable TacticalArchetype archetype, @Nullable SquadRole fallbackRole){
        if(archetype != null){
            switch(archetype){
                case MAIN_PUSH: return "主力";
                case SKIRMISH_KITE: return "拉扯";
                case DECAPITATE: return "斩首";
                case HARASS: return "骚扰";
                case FIELD_REPAIR: return "救护";
            }
        }
        return roleShortZh(fallbackRole);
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
