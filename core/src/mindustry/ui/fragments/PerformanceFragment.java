package mindustry.ui.fragments;

import arc.*;
import arc.graphics.*;
import arc.graphics.g2d.*;
import arc.math.geom.*;
import arc.scene.*;
import arc.scene.event.*;
import arc.scene.ui.layout.*;
import arc.struct.*;
import arc.util.*;
import arc.util.pooling.*;
import mindustry.core.*;
import mindustry.core.parallel.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.ui.*;

import static mindustry.core.PerfCounter.*;

public class PerformanceFragment{
    private static final long DETAIL_REFRESH_MS = 250L;

    private static final ObjectMap<PerfCounter, Color> counterToColor = ObjectMap.of(
        buildingUpdate, Pal.items,
        powerUpdate, Pal.powerLight,
        unitUpdate, Color.royal,
        ui, Pal.remove,
        render, Pal.reactorPurple,
        stateUpdate, Color.cyan,
        other, Color.pink,
        entityMisc, Color.sky,
        bulletUpdate, Pal.redDust
    );

    private final StringBuilder detailBuf = new StringBuilder(1024);
    private long lastDetailRefresh = 0L;
    private String cachedStateText = "";
    private String cachedBuildText = "";
    private String cachedRenderText = "";
    private String cachedSummaryText = "";

    private static Color color(PerfCounter counter){
        return counterToColor.get(counter, Color.white);
    }

    public void build(Group parent){
        parent.fill(t -> {
            t.visible(() -> {
                t.toFront();
                return Core.settings.getBool("showperformance");
            });
            t.touchable = Touchable.disabled;
            t.top().left();

            var outer = t.table(Styles.black8, i -> {
                i.margin(6f);
                i.add(new PerfBar()).size(400f, 50f);
            }).padBottom(6f);

            t.row();

            t.table(body -> {
                body.top().left();

                // Left column: classic top-level PerfCounter list
                body.table(Styles.black8, i -> {
                    i.margin(4f);
                    i.left().top();

                    float fscl = 0.9f;
                    i.defaults().left();
                    for(PerfCounter counter : displayedCounters){
                        i.label(() -> counter.name() + ": " + Strings.fixed(counter.valueMs(), 1))
                            .style(Styles.outlineLabel)
                            .color(color(counter))
                            .with(l -> l.setFontScale(fscl))
                            .row();
                    }

                    i.add().height(16f).row();

                    for(PerfCounter counter : all){
                        if(Structs.contains(displayedCounters, counter)) continue;

                        i.label(() -> counter.name() + ": " + Strings.fixed(counter.valueMs(), 1))
                            .style(Styles.outlineLabel)
                            .with(l -> l.setFontScale(fscl))
                            .color(color(counter))
                            .row();
                    }
                }).top().left();

                // Right column: detailed breakdown of stateUpdate, buildingUpdate Top6, render & system summary
                body.table(Styles.black8, d -> {
                    d.margin(5f);
                    d.top().left();
                    d.defaults().left();

                    float detailScale = 0.78f;

                    d.label(() -> {
                        refreshDetailTextsIfDue();
                        return cachedSummaryText;
                    }).style(Styles.outlineLabel).color(Color.lightGray).with(l -> l.setFontScale(detailScale)).padBottom(4f).row();

                    d.label(() -> cachedStateText)
                        .style(Styles.outlineLabel).color(Color.cyan).with(l -> l.setFontScale(detailScale)).padBottom(4f).row();

                    d.label(() -> cachedBuildText)
                        .style(Styles.outlineLabel).color(Pal.items).with(l -> l.setFontScale(detailScale)).padBottom(4f).row();

                    d.label(() -> cachedRenderText)
                        .style(Styles.outlineLabel).color(Pal.reactorPurple).with(l -> l.setFontScale(detailScale)).row();
                }).top().left().padLeft(6f);
            }).left();

            outer.get().toFront();
        });
    }

    private void refreshDetailTextsIfDue(){
        long now = Time.millis();
        if(now - lastDetailRefresh < DETAIL_REFRESH_MS && !cachedStateText.isEmpty()){
            return;
        }
        lastDetailRefresh = now;

        // 1. Live summary
        detailBuf.setLength(0);
        int fps = Core.graphics != null ? Core.graphics.getFramesPerSecond() : 0;
        int builds = Groups.build != null ? Groups.build.size() : 0;
        int units = Groups.unit != null ? Groups.unit.size() : 0;
        int bullets = Groups.bullet != null ? Groups.bullet.size() : 0;
        int draws = Groups.draw != null ? Groups.draw.size() : 0;
        detailBuf.append("[FPS ").append(fps)
            .append("] B:").append(builds)
            .append(" U:").append(units)
            .append(" D:").append(draws)
            .append(" Bul:").append(bullets).append('\n');
        detailBuf.append("Opt R:").append(shortMode(RenderOptimizer.getMode()))
            .append(" L:").append(shortMode(LogicOptimizer.getMode()))
            .append(" Async:").append(ParallelFrameScheduler.getOverlapWorkerCount()).append('t');
        cachedSummaryText = detailBuf.toString();

        // 2. stateUpdate breakdown (mean / 120f peak)
        detailBuf.setLength(0);
        detailBuf.append("-- stateUpdate (均/峰 ms) --\n");
        appendSec(detailBuf, "universe ", PerfDetailProfiler.STATE_UNIVERSE);
        detailBuf.append(" [strat:");
        appendMeanPeakCompact(detailBuf, PerfDetailProfiler.STATE_GLOBAL_STRAT);
        detailBuf.append(" save:");
        appendMeanPeakCompact(detailBuf, PerfDetailProfiler.STATE_UNIV_SAVE);
        detailBuf.append("]\n");
        appendSecLine(detailBuf, "triggers ", PerfDetailProfiler.STATE_TRIGGERS, "fog ", PerfDetailProfiler.STATE_FOG);
        appendSecLine(detailBuf, "teamStat ", PerfDetailProfiler.STATE_TEAM_STATS, "sectInf ", PerfDetailProfiler.STATE_SECTOR_INFO);
        appendSecLine(detailBuf, "teamAi   ", PerfDetailProfiler.STATE_TEAM_AI, "logicOp ", PerfDetailProfiler.STATE_LOGIC_OPT);
        appendSecLine(detailBuf, "parallel ", PerfDetailProfiler.STATE_PARALLEL, "stOther ", PerfDetailProfiler.STATE_OTHER);
        trimTrailingNewline(detailBuf);
        cachedStateText = detailBuf.toString();

        // 3. buildingUpdate per-block-name Top 6
        detailBuf.setLength(0);
        if(LogicOptimizer.isEnabled()){
            int skips = LogicOptimizer.getLastFrameBackoffSkips();
            int skipPct = LogicOptimizationPolicy.computeBackoffSkipPercent(skips, builds);
            detailBuf.append("-- buildingUpdate Top6 (休眠:").append(skips).append('/').append(skipPct).append("%) --");
        }else{
            detailBuf.append("-- buildingUpdate Top6 (采样估算) --");
        }
        int topN = PerfDetailProfiler.topBlockCount();
        if(topN <= 0){
            detailBuf.append("\n(暂无建筑数据)");
        }else{
            for(int i = 0; i < topN; i++){
                detailBuf.append('\n')
                    .append(i + 1).append(". ")
                    .append(PerfDetailProfiler.topBlockName(i))
                    .append(" x").append(PerfDetailProfiler.topBlockEntityCount(i))
                    .append(": ").append(Strings.fixed(PerfDetailProfiler.topBlockMeanMs(i), 2)).append("ms");
            }
        }
        cachedBuildText = detailBuf.toString();

        // 4. render breakdown (mean / 120f peak) + flush dissection + Top-5 sprite submitters
        detailBuf.setLength(0);
        if(RenderOptimizer.isEnabled()){
            detailBuf.append("-- render (均/峰ms 减批:").append(RenderOptimizer.getLastFrameSavedDraws()).append(") --\n");
        }else{
            detailBuf.append("-- render (均/峰 ms) --\n");
        }
        appendSecLine(detailBuf, "blkCull  ", PerfDetailProfiler.RENDER_BLOCK_CULL, "blkDraw ", PerfDetailProfiler.RENDER_BLOCK_DRAW);
        appendSecLine(detailBuf, "entities ", PerfDetailProfiler.RENDER_ENTITIES, "flush   ", PerfDetailProfiler.RENDER_FLUSH);
        appendSecLine(detailBuf, " -pure   ", PerfDetailProfiler.RENDER_BATCH_PURE, " -bloom ", PerfDetailProfiler.RENDER_BLOOM);
        appendSecLine(detailBuf, " -floor  ", PerfDetailProfiler.RENDER_FLOOR, " -light ", PerfDetailProfiler.RENDER_LIGHTS);
        appendSecLine(detailBuf, " -shadow ", PerfDetailProfiler.RENDER_SHADOW, " -cache ", PerfDetailProfiler.RENDER_BLK_CACHE);
        appendSecLine(detailBuf, " -cReb   ", PerfDetailProfiler.RENDER_BLK_CACHE_REBUILD, " -post  ", PerfDetailProfiler.RENDER_POST_OVL);
        if(PerfDetailProfiler.hasDrawCallSample()){
            detailBuf.append("Spr:").append(PerfDetailProfiler.lastTotalDrawCalls())
                .append(" B:").append(PerfDetailProfiler.lastBlockDrawCalls())
                .append(" St:").append(PerfDetailProfiler.lastStatusDrawCalls())
                .append(" E:").append(PerfDetailProfiler.lastEntityDrawCalls());
            int topSpr = PerfDetailProfiler.topDrawBlockCount();
            for(int i = 0; i < topSpr; i++){
                detailBuf.append('\n')
                    .append(i + 1).append(". ")
                    .append(PerfDetailProfiler.topDrawBlockName(i))
                    .append(" x").append(PerfDetailProfiler.topDrawBlockInstances(i))
                    .append(": ").append(PerfDetailProfiler.topDrawBlockCalls(i));
            }
        }
        trimTrailingNewline(detailBuf);
        cachedRenderText = detailBuf.toString();
    }

    private static void trimTrailingNewline(StringBuilder sb){
        if(sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n'){
            sb.setLength(sb.length() - 1);
        }
    }

    private static void appendSec(StringBuilder sb, String label, int sectionId){
        sb.append(label);
        appendMeanPeakCompact(sb, sectionId);
    }

    private static void appendMeanPeakCompact(StringBuilder sb, int sectionId){
        sb.append(Strings.fixed(PerfDetailProfiler.meanMs(sectionId), 1))
            .append('/')
            .append(Strings.fixed(PerfDetailProfiler.peakMs(sectionId), 1));
    }

    private static void appendSecLine(StringBuilder sb, String labelA, int secA, String labelB, int secB){
        appendSec(sb, labelA, secA);
        sb.append(" | ");
        appendSec(sb, labelB, secB);
        sb.append('\n');
    }

    private static String shortMode(int mode){
        if(mode <= 0) return "关";
        if(mode == 1) return "普";
        return "激";
    }

    static class PerfBar extends Element{

        @Override
        public void draw(){
            Vec2 mouse = screenToLocalCoordinates(Core.input.mouse()).add(x, y);
            float sum = 0;
            for(var counter : displayedCounters) sum += counter.valueMs();
            float total = Math.max(sum, frame.valueMs());
            float accumulator = 0f;
            PerfCounter hoveredCounter = null;

            Draw.color(Color.darkGray);
            Fill.crect(x, y, width, height);

            for(var counter : PerfCounter.displayedCounters){
                float value = counter.valueMs();
                Draw.color(color(counter));

                float rx = x + accumulator / total * width, ry = y, rw = width * value/total, rh = height;

                Fill.crect(rx, ry, rw, rh);
                if(Rect.contains(rx, ry, rw, rh, mouse.x, mouse.y)){
                    hoveredCounter = counter;
                }
                accumulator += value;
            }
            Draw.color();

            if(hoveredCounter != null){
                float offset = Scl.scl(30f);
                String text = Strings.insertSpaces(Strings.capitalize(hoveredCounter.name())) + ": " + Strings.fixed(hoveredCounter.valueMs(), 1);
                GlyphLayout layout = Pools.obtain(GlyphLayout.class, GlyphLayout::new);
                layout.setText(Fonts.outline, text);
                Draw.color(0f, 0f, 0f, 0.5f);
                float pad = Scl.scl(4f);
                Fill.crect(mouse.x + offset - pad, mouse.y - offset - layout.height - pad, layout.width + pad*2f, layout.height + pad*2f);
                Draw.color();
                Fonts.outline.draw(text, mouse.x + offset, mouse.y - offset);
                Pools.free(layout);
            }
        }
    }
}
