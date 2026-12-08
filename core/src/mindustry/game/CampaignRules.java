package mindustry.game;

import mindustry.*;
import mindustry.content.*;
import mindustry.gen.*;
import mindustry.type.*;

public class CampaignRules{
    public Difficulty difficulty = Difficulty.normal;
    public boolean fog;
    public boolean hideSpawns;
    public boolean sectorInvasion;
    public boolean randomWaveAI;
    public boolean legacyLaunchPads;
    public boolean rtsAI;
    /** Serpulo-only experimental tactical enemy AI; enabling forces rtsAI off. */
    public boolean experimentalTacticalAI;
    /** Show HUD warning when the experimental AI commander switches global tactical doctrine. */
    public boolean enemyTacticalShiftNotice;
    public boolean clearSectorOnLose;
    public boolean pauseDisabled;
    /** Retained for save JSON backward compatibility; real-time global settlement is always active. */
    public boolean globalLogistics = true;
    public boolean slowCombatPace = true;

    public void apply(Planet planet, Rules rules){
        rules.staticFog = rules.fog = fog;
        rules.hideSpawns = hideSpawns;
        rules.randomWaveAI = randomWaveAI;
        rules.pauseDisabled = pauseDisabled;
        rules.objectiveTimerMultiplier = difficulty.waveTimeMultiplier;
        rules.slowCombatPace = slowCombatPace;
        rules.applyCombatPace();

        boolean isSerpulo = planet != null && planet == Planets.serpulo;
        if(isSerpulo && experimentalTacticalAI){
            rtsAI = false;
        }
        boolean expEnabled = isSerpulo && experimentalTacticalAI;
        boolean expSwapped = rules.experimentalTacticalAi != expEnabled;
        rules.experimentalTacticalAi = expEnabled;
        rules.enemyTacticalShiftNotice = expEnabled && enemyTacticalShiftNotice;

        boolean rtsSwapped = false;
        if(planet != null && planet.showRtsAIRule){
            boolean enabled = !expEnabled && rtsAI && rules.attackMode; //if attackMode becomes false (waves enabled) or experimental AI is enabled, turn off RTS AI
            rtsSwapped = rules.teams.get(rules.waveTeam).rtsAi != enabled;

            rules.teams.get(rules.waveTeam).rtsAi = enabled;
            rules.teams.get(rules.waveTeam).rtsMaxSquad = 15;
        }else if(expEnabled){
            rules.teams.get(rules.waveTeam).rtsAi = false;
        }

        if((rtsSwapped || expSwapped) && Vars.state != null && Vars.state.isGame()){
            Groups.unit.each(u -> {
                if(u.team != rules.defaultTeam && u.team != Team.derelict && !u.isPlayer()){
                    u.resetController();
                }
            });
        }
        rules.teams.get(rules.waveTeam).blockHealthMultiplier = difficulty.enemyHealthMultiplier;
        rules.teams.get(rules.waveTeam).unitHealthMultiplier = difficulty.enemyHealthMultiplier;
        rules.teams.get(rules.waveTeam).unitCostMultiplier = 1f / difficulty.enemySpawnMultiplier;
        rules.teams.get(rules.waveTeam).unitBuildSpeedMultiplier = difficulty.enemySpawnMultiplier;
    }
}
