package mindustry.ui.fragments;

import arc.*;
import arc.scene.*;
import arc.scene.event.*;
import arc.scene.ui.*;
import arc.util.*;
import mindustry.ai.tactical.*;
import mindustry.ui.*;

import static mindustry.Vars.*;

/**
 * Compact, unobtrusive developer HUD overlay summarizing Experimental Tactical AI macro decisions.
 * Toggled by the "可视化敌方实验性ai逻辑" switch under Settings -> Dev.
 */
public class TacticalAIDebugFragment{
    private final StringBuilder summaryBuf = new StringBuilder(192);
    private String cachedSummary = "";
    private float refreshTimer = 0f;

    public void build(Group parent){
        parent.fill(t -> {
            t.visible(() -> Core.settings.getBool(TacticalAIControllerHub.SETTING_DEBUG_VISUALIZE, false)
                && state != null && state.isGame()
                && (ui == null || ui.hudfrag == null || ui.hudfrag.shown()));
            t.touchable = Touchable.disabled;
            t.bottom().left();

            t.table(Styles.black6, card -> {
                card.margin(6f);
                card.left();

                Label label = card.label(() -> cachedSummary)
                    .style(Styles.outlineLabel)
                    .left()
                    .get();
                label.setFontScale(0.85f);
                label.setAlignment(Align.left);

                card.update(() -> {
                    refreshTimer += Time.delta;
                    if(refreshTimer >= 15f || cachedSummary.isEmpty()){
                        refreshTimer = 0f;
                        TacticalAIDebugRenderer.buildHudSummary(summaryBuf);
                        cachedSummary = summaryBuf.toString();
                    }
                });
            }).padLeft(8f).padBottom(mobile ? 76f : 10f).left();
        });
    }
}
