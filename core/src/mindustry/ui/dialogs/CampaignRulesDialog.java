package mindustry.ui.dialogs;

import arc.*;
import arc.func.*;
import arc.scene.ui.*;
import arc.scene.ui.layout.*;
import mindustry.*;
import mindustry.content.*;
import mindustry.game.*;
import mindustry.game.coop.*;
import mindustry.gen.*;
import mindustry.type.*;
import mindustry.ui.*;

public class CampaignRulesDialog extends BaseDialog{
    Planet planet;
    Table current;

    public CampaignRulesDialog(){
        super("@campaign.difficulty");

        addCloseButton();

        hidden(() -> {
            if(planet != null && !Vars.net.isConnectedClient()){
                planet.saveRules();

                if(Vars.state.isGame() && Vars.state.isCampaign() && Vars.state.getPlanet() == planet){
                    planet.campaignRules.apply(planet, Vars.state.rules);
                    Call.setRules(Vars.state.rules);
                }
                if(Vars.net.server()){
                    MultiSectorCoordinator.get().broadcastPermissions();
                }
            }
        });

        onResize(() -> {
            rebuild();
        });
    }

    void rebuild(){
        CampaignRules rules = planet.campaignRules;
        cont.clear();

        cont.top().pane(inner -> {
            inner.top().left().defaults().fillX().left().pad(5);
            current = inner;

            current.table(Tex.button, t -> {
                t.margin(10f);
                var group = new ButtonGroup<>();
                var style = Styles.flatTogglet;

                t.defaults().size(140f, 50f);

                for(Difficulty diff : Difficulty.all){
                    t.button(diff.localized(), style, () -> {
                        rules.difficulty = diff;
                    }).group(group).checked(b -> rules.difficulty == diff)
                    .tooltip(diff.info());

                    if(Core.graphics.isPortrait() && diff.ordinal() % 2 == 1){
                        t.row();
                    }
                }
            }).left().fill(false).expand(false, false).row();

            if(planet.allowSectorInvasion){
                check("@rules.invasions", b -> rules.sectorInvasion = b, () -> rules.sectorInvasion);
            }

            check("@rules.fog", b -> rules.fog = b, () -> rules.fog);
            check("@rules.hidespawns", b -> rules.hideSpawns = b, () -> rules.hideSpawns);
            check("@rules.randomwaveai", b -> rules.randomWaveAI = b, () -> rules.randomWaveAI);
            check("@rules.pauseDisabled", b -> rules.pauseDisabled = b, () -> rules.pauseDisabled);

            if(planet.showRtsAIRule){
                check("@rules.rtsai.campaign", b -> {
                    rules.rtsAI = b;
                    if(b){
                        rules.experimentalTacticalAI = false;
                    }
                }, () -> rules.rtsAI);
            }

            if(planet == Planets.serpulo){
                check("实验性AI", "仅限赛普罗：启用类人战术敌军AI（动态态势感知、编队加权绕后、集火与残局围猎）。开启时强制关闭 RTS AI。", b -> {
                    rules.experimentalTacticalAI = b;
                    if(b){
                        rules.rtsAI = false;
                    }
                }, () -> rules.experimentalTacticalAI);

                current.collapser(c -> {
                    c.left().defaults().fillX().left();
                    var cell = c.check("敌方变换战术提示", b -> rules.enemyTacticalShiftNotice = b)
                        .checked(rules.enemyTacticalShiftNotice)
                        .update(a -> a.setChecked(rules.enemyTacticalShiftNotice))
                        .tooltip("开启后，每当敌方指挥官变换全局战术，游戏内会弹出预警提示。")
                        .padTop(5f).padBottom(5f).padLeft(28f).padRight(5f);
                    cell.get().left();
                }, () -> rules.experimentalTacticalAI).left().fillX().pad(0f).row();
            }

            if(!planet.clearSectorOnLose){
                check("@rules.clearsectoronloss", b -> rules.clearSectorOnLose = b, () -> rules.clearSectorOnLose);
            }

            if(!Vars.net.isConnectedClient()){
                var perms = MultiSectorCoordinator.get().permissions;
                current.image().color(mindustry.graphics.Pal.accent).growX().height(3f).padTop(8f).padBottom(4f).row();
                current.add("[accent]战役联机房客权限 (V2)").left().row();
                current.check("允许房客切换已有区块", perms.allowGuestSectorSwitch, b -> {
                    perms.allowGuestSectorSwitch = b;
                    MultiSectorCoordinator.get().broadcastPermissions();
                }).left().row();
                current.check("允许房客发射核心到新区块", perms.allowGuestCoreLaunch, b -> {
                    perms.allowGuestCoreLaunch = b;
                    MultiSectorCoordinator.get().broadcastPermissions();
                }).left().row();
                current.check("允许房客研究共享科技树", perms.allowGuestResearch, b -> {
                    perms.allowGuestResearch = b;
                    MultiSectorCoordinator.get().broadcastPermissions();
                }).left().row();
                current.check("允许房客放弃区块", perms.allowGuestAbandon, b -> {
                    perms.allowGuestAbandon = b;
                    MultiSectorCoordinator.get().broadcastPermissions();
                }).left().row();
            }
        }).growY();
    }

    public void show(Planet planet){
        this.planet = planet;

        rebuild();
        show();
    }

    void check(String text, Boolc cons, Boolp prov){
        check(text, null, cons, prov, () -> true);
    }

    void check(String text, String tooltipText, Boolc cons, Boolp prov){
        check(text, tooltipText, cons, prov, () -> true);
    }

    void check(String text, Boolc cons, Boolp prov, Boolp condition){
        check(text, null, cons, prov, condition);
    }

    void check(String text, String tooltipText, Boolc cons, Boolp prov, Boolp condition){
        var cell = current.check(text, cons).checked(prov.get()).update(a -> {
            a.setDisabled(!condition.get());
            a.setChecked(prov.get());
        });
        if(tooltipText != null && !tooltipText.isEmpty()){
            cell.tooltip(tooltipText);
        }else if(text != null && text.startsWith("@")){
            String infoText = text.substring(1) + ".info";
            if(Core.bundle.has(infoText)){
                cell.tooltip(text + ".info");
            }
        }
        cell.get().left();
        current.row();
    }

}
