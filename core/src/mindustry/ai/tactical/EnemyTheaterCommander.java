package mindustry.ai.tactical;

import arc.*;
import arc.struct.*;
import arc.util.*;
import mindustry.ai.tactical.TacticalDoctrinePolicy.*;
import mindustry.ai.tactical.TacticalStrategyPolicy.*;
import mindustry.ai.types.*;
import mindustry.content.*;
import mindustry.game.*;
import mindustry.game.Teams.*;
import mindustry.game.troops.*;
import mindustry.gen.*;
import mindustry.world.*;
import mindustry.world.blocks.*;
import mindustry.world.blocks.campaign.*;
import mindustry.world.blocks.defense.turrets.*;
import mindustry.world.blocks.power.*;
import mindustry.world.blocks.storage.*;
import mindustry.world.blocks.storage.CoreBlock.*;
import mindustry.world.blocks.units.*;

import static mindustry.Vars.*;

/**
 * Layer 3 Theater Commander (1 Hz evaluation per enemy AI team).
 *
 * Orchestrates human-like macro strategy on top of M1 perception & pathfinding:
 * - Adaptive squad sizing & anti-turtle rally timers scaled by map difficulty and unit tier.
 * - Multi-core own-base importance evaluation (CRITICAL / PRIMARY / OUTPOST):
 *   defends vital cores behind friendly turret lines while base-trading disposable outposts.
 * - Multi-core player pressure split: concentrates ASSAULT + ARTILLERY on the weakest player core,
 *   while dispatching AIR_RAIDER + INFILTRATOR to harass secondary cores and high-value backlines.
 * - Tactical 45% loss stop (RETREAT) with safe core regrouping and squad merging.
 * - Coreless survivor hunt (HUNT_SURVIVORS) with counter-domain matching.
 *
 * Strictly compatible with Android minSdk = 21.
 */
public class EnemyTheaterCommander{
    /** Full strategic re-evaluation period in game ticks (~1.0s at 60 FPS). */
    public static final float EVAL_INTERVAL_TICKS = 60f;
    private static final int MAX_TRACKED_CORES = 16;
    private static final int MAX_SQUADS = 24;
    private static final float OWN_CORE_INDUSTRY_RADIUS = 224f;
    private static final float FRONTLINE_SEARCH_RADIUS = 224f;

    private static final class OwnCoreRecord{
        float x, y;
        int footprintSize;
        int nearbyIndustrialCount;
        float nearbyFriendlyDefense;
        float mobileThreat;
        float damageHeat;
        float localDefenderPower;
        float urgencyScore;
        float frontlineX, frontlineY;
        CoreImportance importance = CoreImportance.OUTPOST;
        DefenseResponse response = DefenseResponse.NONE;
    }

    private static final class HostileCoreRecord{
        float x, y;
        float healthRatio;
        float strategicValue;
        float areaThreat;
        float groundAreaThreat;
        float airAreaThreat;
        float vulnerabilityScore;
        boolean constructing;
    }

    private static final class SurvivorCluster{
        TacticalDomain domain;
        int count;
        float sampleX, sampleY;
    }

    private final Team aiTeam;
    private final TacticalFieldGrid grid;
    private final TacticalPathSolver pathSolver;

    private final Seq<EnemySquad> squads = new Seq<>(false, 16);
    private int nextSquadId = 1;
    private float evalAccumulatorTicks = 0f;

    // Observable telemetry state
    private float mapIntensity = 0.25f;
    private SquadState theaterPosture = SquadState.RALLY;
    private boolean playerCorelessHuntActive = false;

    // M4 situation-driven doctrine, 3-cause casualty forensics, and coordination timers
    private final CasualtyForensics forensics = new CasualtyForensics();
    private TheaterDoctrine activeDoctrine = TheaterDoctrine.BLITZ;
    private ShiftReason lastShiftReason = ShiftReason.EARLY_PRESSURE;
    private float timeInDoctrineSec = 0f;
    private float theaterClockSec = 0f;
    private float lastNoticeTimeSec = -60f;
    private int nextCoordGroupId = 1;

    // Preallocated zero-GC scratch structures
    private final OwnCoreRecord[] ownCores = new OwnCoreRecord[MAX_TRACKED_CORES];
    private int ownCoreCount = 0;
    private final int[] cachedOwnCoreIndustrialCounts = new int[MAX_TRACKED_CORES];
    private float lastOwnIndustryScanSec = -60f;
    private int lastOwnBuildingCount = -1;
    private int lastOwnCoreCount = -1;
    private final HostileCoreRecord[] hostileCores = new HostileCoreRecord[MAX_TRACKED_CORES];
    private int hostileCoreCount = 0;

    // 3 survivor buckets: 0=AIR, 1=NAVAL, 2=GROUND/LAND
    private final SurvivorCluster[] survivorClusters = new SurvivorCluster[3];
    private int totalHostileSurvivors = 0;

    private boolean hasSecondaryBacklineTarget = false;
    private float secondaryBacklineX = 0f;
    private float secondaryBacklineY = 0f;

    private final int[] scratchCell = new int[2];
    private final SquadBudget scratchBudget = new SquadBudget();
    private final TheaterSituation scratchSituation = new TheaterSituation();
    private final DoctrineDecision scratchDecision = new DoctrineDecision();
    private final RetreatContext scratchRetreatCtx = new RetreatContext();
    private final float[] scratchStagingXY = new float[2];
    private final float[] scratchSupportXY = new float[2];
    private final float[] scratchAnchorXY = new float[2];

    // v2 outgoing player thrust & counter-strike telemetry
    private boolean counterStrikeWindowActive = false;

    public EnemyTheaterCommander(Team aiTeam, TacticalFieldGrid grid, TacticalPathSolver pathSolver){
        this.aiTeam = aiTeam;
        this.grid = grid;
        this.pathSolver = pathSolver;

        for(int i = 0; i < MAX_TRACKED_CORES; i++){
            ownCores[i] = new OwnCoreRecord();
            hostileCores[i] = new HostileCoreRecord();
        }
        survivorClusters[0] = new SurvivorCluster();
        survivorClusters[0].domain = TacticalDomain.AIR;
        survivorClusters[1] = new SurvivorCluster();
        survivorClusters[1].domain = TacticalDomain.NAVAL;
        survivorClusters[2] = new SurvivorCluster();
        survivorClusters[2].domain = TacticalDomain.GROUND;
    }

    public Seq<EnemySquad> getSquads(){
        return squads;
    }

    public float getMapIntensity(){
        return mapIntensity;
    }

    public SquadState getTheaterPosture(){
        return theaterPosture;
    }

    public boolean isPlayerCorelessHuntActive(){
        return playerCorelessHuntActive;
    }

    public TheaterDoctrine getActiveDoctrine(){
        return activeDoctrine;
    }

    public CasualtyForensics getCasualtyForensics(){
        return forensics;
    }

    public ShiftReason getLastShiftReason(){
        return lastShiftReason;
    }

    public Team getAiTeam(){
        return aiTeam;
    }

    public boolean isCounterStrikeWindowActive(){
        return counterStrikeWindowActive;
    }

    public int getConfirmedThrustCount(){
        return grid.getConfirmedThrustClusterCount();
    }

    /**
     * Notifies nearby active offensive/intercept squads that a hostile building or unit was just destroyed,
     * refreshing breakthrough kill momentum so squads don't abort right after tearing open a defense line.
     */
    public void notifyHostileDestroyedNear(float x, float y, float momentumSec){
        if(momentumSec <= 0f || squads.size == 0) return;
        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            if(sq.state != SquadState.FOCUSED_PUSH
                && sq.state != SquadState.FLANK_RAID
                && sq.state != SquadState.INTERCEPT){
                continue;
            }
            float radius = Math.max(sq.maxMemberRange + 160f, 260f);
            float dx = sq.centroidX - x;
            float dy = sq.centroidY - y;
            if(dx * dx + dy * dy <= radius * radius){
                sq.recordKillMomentum(momentumSec);
            }
        }
    }

    /** Records an AI unit death into the M4 3-cause casualty forensics ledger. */
    public void recordUnitDeathForensics(@Nullable Unit dead){
        if(dead == null || grid.getCellCount() <= 0) return;
        int tier = dead.type != null ? Math.max(1, TacticalUnitProfile.getCachedUnitTier(dead.type)) : 1;
        float power = TacticalStrategyPolicy.computeUnitCombatPower(tier);
        int cx = grid.worldToCellX(dead.x);
        int cy = grid.worldToCellY(dead.y);
        forensics.recordDeath(
            power,
            dead.isFlying(),
            grid.getGroundThreat(cx, cy),
            grid.getAirThreat(cx, cy),
            grid.getMobileHostileThreat(cx, cy)
        );
    }

    public void reset(){
        for(int i = 0; i < squads.size; i++){
            squads.get(i).disband(pathSolver);
        }
        squads.clear();
        nextSquadId = 1;
        evalAccumulatorTicks = 0f;
        ownCoreCount = 0;
        lastOwnIndustryScanSec = -60f;
        lastOwnBuildingCount = -1;
        lastOwnCoreCount = -1;
        hostileCoreCount = 0;
        totalHostileSurvivors = 0;
        playerCorelessHuntActive = false;
        counterStrikeWindowActive = false;
        theaterPosture = SquadState.RALLY;
        forensics.reset();
        activeDoctrine = TheaterDoctrine.BLITZ;
        lastShiftReason = ShiftReason.EARLY_PRESSURE;
        timeInDoctrineSec = 0f;
        theaterClockSec = 0f;
        lastNoticeTimeSec = -60f;
        nextCoordGroupId = 1;
    }

    public void onUnitRemoved(@Nullable TacticalUnitAI controller, @Nullable Unit unit){
        if(controller == null) return;
        if(controller.squad != null){
            controller.squad.removeMember(unit);
            controller.squad = null;
        }
        controller.squadId = -1;
    }

    /** Called every tick by TacticalAIControllerHub; executes full strategic evaluation at 1 Hz. */
    public void update(float deltaTicks){
        if(!grid.hasCommittedSnapshot()) return;

        evalAccumulatorTicks += Math.max(0f, deltaTicks);
        if(evalAccumulatorTicks < EVAL_INTERVAL_TICKS) return;

        float dtSec = evalAccumulatorTicks / 60f;
        evalAccumulatorTicks = 0f;
        evaluateTheater(dtSec);
    }

    private void evaluateTheater(float dtSec){
        TeamData ownData = state.teams.getOrNull(aiTeam);
        if(ownData == null) return;

        // 1. Maintain live squads & determine highest active enemy unit tier
        int highestTier = 1;
        for(int i = squads.size - 1; i >= 0; i--){
            EnemySquad sq = squads.get(i);
            int alive = sq.pruneAndRecalculate(dtSec);
            if(alive <= 0){
                sq.disband(pathSolver);
                squads.remove(i);
            }
        }
        if(ownData.units != null){
            for(int i = 0; i < ownData.units.size; i++){
                Unit u = ownData.units.get(i);
                if(u != null && !u.dead && u.controller() instanceof TacticalUnitAI){
                    int t = ((TacticalUnitAI)u.controller()).profile.unitTier;
                    if(t > highestTier) highestTier = t;
                }
            }
        }

        // 2. Refresh map intensity from campaign threat, wave, tier, and base count
        float sectorThreat = (state.rules.sector != null) ? state.rules.sector.threat : 0f;
        int ownCoresNum = ownData.cores != null ? ownData.cores.size : 0;
        mapIntensity = TacticalStrategyPolicy.computeMapIntensity(
            sectorThreat, state.wave, highestTier, ownCoresNum, state.rules.attackMode
        );

        theaterClockSec += dtSec;
        timeInDoctrineSec += dtSec;
        forensics.decay(dtSec);

        // 3. Evaluate all surviving AI-owned cores (importance + live attack urgency + frontline cell)
        int topThreatenedOwnIdx = scanOwnCores(ownData);

        // 4. Evaluate all player cores, constructing cores, high-value backlines, and coreless survivors
        scanHostileTargets();

        // 4.5. M4 situation-driven strategic doctrine evaluation & optional HUD notice
        evaluateAndShiftDoctrine(topThreatenedOwnIdx);

        // 5. Draft unassigned whitelisted units into local rally squads or one-way hot-reinforce nearby active squads
        draftUnassignedUnits(ownData);

        // 6. Combat-locked dynamic reorganization: merge unlocked RALLY/RETREAT squads & fold tiny reserves forward
        mergeCompatibleSquads();

        // 6.5. Refresh v2 five-role TacticalArchetype ONLY on unlocked squads (zero mid-fight tempo disruption)
        refreshUnlockedSquadArchetypes();

        // 7. Assign macro states & objectives (7-state FSM + 2s thrust intercept + multi-factor retreat & hot-breach push)
        assignSquadMissions(topThreatenedOwnIdx);

        // 7.5. M4/v2 doctrine-driven multi-squad coordination (feint + staging-line sync) & breach commitment
        orchestrateMultiSquadCoordination(dtSec, topThreatenedOwnIdx);

        // 8. Submit staggered path requests into Layer 2's 1-A*-per-frame queue (with v2 doctrine/archetype weights)
        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            sq.activeDoctrine = activeDoctrine;
            sq.submitPathIfDue(pathSolver, grid, dtSec);
        }
    }

    /** Evaluates live battlefield telemetry & casualty forensics to switch doctrine only when warranted. */
    private void evaluateAndShiftDoctrine(int topThreatenedOwnIdx){
        float sumGroundThreat = 0f;
        float sumAirThreat = 0f;
        float lowestCoreHp = 1f;
        for(int i = 0; i < hostileCoreCount; i++){
            HostileCoreRecord hc = hostileCores[i];
            sumGroundThreat += hc.areaThreat;
            sumAirThreat += hc.airAreaThreat;
            if(hc.healthRatio < lowestCoreHp){
                lowestCoreHp = hc.healthRatio;
            }
        }

        boolean hasBaseTrade = false;
        for(int c = 0; c < ownCoreCount; c++){
            if(ownCores[c].response == DefenseResponse.LOCAL_GARRISON_BASE_TRADE){
                hasBaseTrade = true;
                break;
            }
        }
        boolean hasCriticalThreat = topThreatenedOwnIdx >= 0
            && (ownCores[topThreatenedOwnIdx].response == DefenseResponse.ALL_HANDS_DEFEND
                || ownCores[topThreatenedOwnIdx].response == DefenseResponse.PROPORTIONAL_DEFENSE);

        int airCount = 0;
        int mainGroundCount = 0;
        for(int i = 0; i < squads.size; i++){
            SquadRole r = squads.get(i).role;
            if(r == SquadRole.AIR_RAIDER){
                airCount++;
            }else if(r == SquadRole.ASSAULT || r == SquadRole.ARTILLERY){
                mainGroundCount++;
            }
        }

        scratchSituation.mapIntensity = mapIntensity;
        scratchSituation.avgPlayerGroundThreat = hostileCoreCount > 0 ? (sumGroundThreat / hostileCoreCount) : 0f;
        scratchSituation.avgPlayerAirThreat = hostileCoreCount > 0 ? (sumAirThreat / hostileCoreCount) : 0f;
        scratchSituation.lowestPlayerCoreHealthRatio = lowestCoreHp;
        scratchSituation.playerCoreCount = hostileCoreCount;
        scratchSituation.hasExposedBacklineEconomy = hasSecondaryBacklineTarget;
        scratchSituation.hasOutpostBaseTrade = hasBaseTrade;
        scratchSituation.hasCriticalOwnCoreThreat = hasCriticalThreat;
        scratchSituation.airRaiderSquadCount = airCount;
        scratchSituation.groundMainSquadCount = mainGroundCount;
        scratchSituation.timeInCurrentDoctrineSec = timeInDoctrineSec;
        scratchSituation.forensics = forensics;

        TacticalDoctrinePolicy.evaluateDoctrine(activeDoctrine, scratchSituation, scratchDecision);
        forensics.freshSetbackFlag = false;

        if(scratchDecision.switched){
            activeDoctrine = scratchDecision.doctrine;
            lastShiftReason = scratchDecision.reason;
            timeInDoctrineSec = 0f;
            maybeNotifyDoctrineShift(activeDoctrine, lastShiftReason);
        }
    }

    /** Displays an in-game HUD alert when "敌方变换战术提示" is enabled in Campaign Difficulty rules. */
    private void maybeNotifyDoctrineShift(TheaterDoctrine doctrine, ShiftReason reason){
        if(headless || ui == null || ui.hudfrag == null || state == null || state.rules == null) return;
        if(!state.rules.enemyTacticalShiftNotice) return;
        if(theaterClockSec - lastNoticeTimeSec < 6f) return;

        lastNoticeTimeSec = theaterClockSec;
        ui.hudfrag.showToast(Icon.warning, TacticalDoctrinePolicy.DOCTRINE_SHIFT_ALERT_ZH);
    }

    /** Evaluates every AI-owned core and returns index of highest-urgency threatened core (or -1). */
    private int scanOwnCores(TeamData ownData){
        ownCoreCount = 0;
        if(ownData.cores == null || ownData.cores.size == 0) return -1;

        int limit = Math.min(MAX_TRACKED_CORES, ownData.cores.size);
        for(int i = 0; i < limit; i++){
            CoreBuild core = ownData.cores.get(i);
            if(core == null || !core.isValid()) continue;

            OwnCoreRecord rec = ownCores[ownCoreCount++];
            rec.x = core.x;
            rec.y = core.y;
            rec.footprintSize = core.block != null ? core.block.size : 3;
            rec.nearbyIndustrialCount = 0;
            rec.localDefenderPower = 0f;

            int cx = grid.worldToCellX(core.x);
            int cy = grid.worldToCellY(core.y);
            rec.mobileThreat = grid.sampleAreaMobileThreat(cx, cy, 6);
            rec.damageHeat = grid.sampleAreaFriendlyDamage(cx, cy, 5);
            rec.nearbyFriendlyDefense = grid.getFriendlyDefense(cx, cy)
                + grid.getFriendlyDefense(cx + 2, cy) + grid.getFriendlyDefense(cx - 2, cy)
                + grid.getFriendlyDefense(cx, cy + 2) + grid.getFriendlyDefense(cx, cy - 2);
            rec.frontlineX = core.x;
            rec.frontlineY = core.y;
        }

        if(ownCoreCount == 0) return -1;

        // Measure industrial hub weight around each core via pre-indexed buildingTypes (recounted on change or every 8s)
        int curBuildCount = ownData.buildings != null ? ownData.buildings.size : 0;
        boolean needIndustryScan = (ownCoreCount != lastOwnCoreCount)
            || (curBuildCount != lastOwnBuildingCount)
            || (theaterClockSec - lastOwnIndustryScanSec >= 8f);
        if(needIndustryScan){
            lastOwnCoreCount = ownCoreCount;
            lastOwnBuildingCount = curBuildCount;
            lastOwnIndustryScanSec = theaterClockSec;
            for(int c = 0; c < ownCoreCount; c++){
                cachedOwnCoreIndustrialCounts[c] = 0;
            }
            if(ownData.buildingTypes != null){
                float rSq = OWN_CORE_INDUSTRY_RADIUS * OWN_CORE_INDUSTRY_RADIUS;
                for(ObjectMap.Entry<Block, Seq<Building>> entry : ownData.buildingTypes.entries()){
                    Block blk = entry.key;
                    if(!(blk instanceof UnitFactory || blk instanceof Reconstructor
                        || blk instanceof PowerGenerator || blk instanceof BaseTurret)){
                        continue;
                    }
                    Seq<Building> list = entry.value;
                    if(list == null) continue;
                    for(int i = 0; i < list.size; i++){
                        Building b = list.get(i);
                        if(b == null || !b.isValid()) continue;
                        for(int c = 0; c < ownCoreCount; c++){
                            OwnCoreRecord rec = ownCores[c];
                            float dx = b.x - rec.x;
                            float dy = b.y - rec.y;
                            if(dx * dx + dy * dy <= rSq){
                                cachedOwnCoreIndustrialCounts[c]++;
                            }
                        }
                    }
                }
            }
        }
        for(int c = 0; c < ownCoreCount; c++){
            ownCores[c].nearbyIndustrialCount = cachedOwnCoreIndustrialCounts[c];
        }

        // Measure local friendly combat power already near each own core
        float defRSq = 260f * 260f;
        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            for(int c = 0; c < ownCoreCount; c++){
                OwnCoreRecord rec = ownCores[c];
                float dx = sq.centroidX - rec.x;
                float dy = sq.centroidY - rec.y;
                if(dx * dx + dy * dy <= defRSq){
                    rec.localDefenderPower += sq.currentCombatPower;
                }
            }
        }

        int bestIdx = -1;
        int bestSeverity = 0;
        float bestUrgency = 0f;

        for(int c = 0; c < ownCoreCount; c++){
            OwnCoreRecord rec = ownCores[c];
            rec.importance = TacticalStrategyPolicy.classifyCoreImportance(
                ownCoreCount, rec.footprintSize, rec.nearbyIndustrialCount, rec.nearbyFriendlyDefense
            );
            rec.response = TacticalStrategyPolicy.evaluateDefenseResponse(
                rec.importance, rec.mobileThreat, rec.damageHeat, rec.localDefenderPower
            );
            rec.urgencyScore = rec.mobileThreat * 0.65f + rec.damageHeat * 0.85f;

            if(rec.response != DefenseResponse.NONE){
                // Locate attacker bearing near this core and compute fortified frontline rally anchor
                findThreatDirectionNear(rec.x, rec.y, scratchCell);
                float attX = grid.cellToWorldX(scratchCell[0]);
                float attY = grid.cellToWorldY(scratchCell[1]);
                if(grid.findBestFrontlineCell(
                    TacticalDomain.GROUND, rec.x, rec.y, attX, attY, FRONTLINE_SEARCH_RADIUS, scratchCell
                )){
                    rec.frontlineX = grid.cellToWorldX(scratchCell[0]);
                    rec.frontlineY = grid.cellToWorldY(scratchCell[1]);
                }

                int sev = defenseSeverityRank(rec.response);
                if(sev > bestSeverity || (sev == bestSeverity && rec.urgencyScore > bestUrgency)){
                    bestSeverity = sev;
                    bestUrgency = rec.urgencyScore;
                    bestIdx = c;
                }
            }
        }

        return bestIdx;
    }

    private void findThreatDirectionNear(float coreX, float coreY, int[] outCell){
        int coreCx = grid.worldToCellX(coreX);
        int coreCy = grid.worldToCellY(coreY);
        int r = 8;
        int minX = Math.max(0, coreCx - r);
        int maxX = Math.min(grid.getGridWidth() - 1, coreCx + r);
        int minY = Math.max(0, coreCy - r);
        int maxY = Math.min(grid.getGridHeight() - 1, coreCy + r);

        float bestHeat = 0f;
        int bestX = coreCx;
        int bestY = coreCy;

        for(int cy = minY; cy <= maxY; cy++){
            for(int cx = minX; cx <= maxX; cx++){
                float heat = grid.getMobileHostileThreat(cx, cy) + grid.getFriendlyDamageHeat(cx, cy);
                if(heat > bestHeat){
                    bestHeat = heat;
                    bestX = cx;
                    bestY = cy;
                }
            }
        }
        outCell[0] = bestX;
        outCell[1] = bestY;
    }

    /** Scans player cores, constructing cores, high-value backlines, and coreless survivors. */
    private void scanHostileTargets(){
        hostileCoreCount = 0;
        hasSecondaryBacklineTarget = false;
        totalHostileSurvivors = 0;
        for(int i = 0; i < 3; i++){
            survivorClusters[i].count = 0;
        }

        // Reference anchor for mild distance tie-breaking
        float refX = ownCoreCount > 0 ? ownCores[0].x : world.unitWidth() * 0.5f;
        float refY = ownCoreCount > 0 ? ownCores[0].y : world.unitHeight() * 0.5f;

        TeamData playerData = state.teams.get(state.rules.defaultTeam);
        if(playerData != null && playerData.team != aiTeam){
            if(playerData.cores != null){
                for(int i = 0; i < playerData.cores.size && hostileCoreCount < MAX_TRACKED_CORES; i++){
                    CoreBuild c = playerData.cores.get(i);
                    if(c == null || !c.isValid()) continue;
                    addHostileCoreRecord(c.x, c.y, c.healthf(), TacticalFieldGrid.VALUE_CORE, false, refX, refY);
                }
            }

            // Detect constructing cores and prime high-value backline targets via pre-indexed buildingTypes
            float bestBacklineScore = 0f;
            if(playerData.buildingTypes != null){
                for(ObjectMap.Entry<Block, Seq<Building>> entry : playerData.buildingTypes.entries()){
                    Block blk = entry.key;
                    Seq<Building> list = entry.value;
                    if(blk == null || list == null || list.size == 0) continue;

                    if(blk instanceof ConstructBlock){
                        for(int i = 0; i < list.size; i++){
                            Building b = list.get(i);
                            if(b == null || !b.isValid()) continue;
                            float cv = TacticalWorldScanner.evaluateBuildingTargetValue(b);
                            if(cv >= TacticalFieldGrid.VALUE_CONSTRUCTING_CORE && hostileCoreCount < MAX_TRACKED_CORES){
                                addHostileCoreRecord(b.x, b.y, b.healthf(), cv, true, refX, refY);
                            }
                        }
                        continue;
                    }

                    if(blk instanceof SurgeSectorPowerHub || blk instanceof NuclearReactor
                        || blk instanceof ImpactReactor || blk instanceof TroopLaunchPad){
                        for(int i = 0; i < list.size; i++){
                            Building b = list.get(i);
                            if(b == null || !b.isValid()) continue;
                            int cx = grid.worldToCellX(b.x);
                            int cy = grid.worldToCellY(b.y);
                            float airThreat = grid.sampleAreaThreat(TacticalDomain.AIR, cx, cy, 2);
                            float val = TacticalWorldScanner.evaluateBuildingTargetValue(b);
                            float score = val / (1f + airThreat * 0.06f);
                            if(score > bestBacklineScore){
                                bestBacklineScore = score;
                                hasSecondaryBacklineTarget = true;
                                secondaryBacklineX = b.x;
                                secondaryBacklineY = b.y;
                            }
                        }
                    }
                }
            }
        }

        // Sort hostile cores descending by vulnerability (manual insertion sort: minSdk 21 safe, zero GC)
        for(int i = 1; i < hostileCoreCount; i++){
            HostileCoreRecord key = hostileCores[i];
            int j = i - 1;
            while(j >= 0 && hostileCores[j].vulnerabilityScore < key.vulnerabilityScore){
                hostileCores[j + 1] = hostileCores[j];
                j--;
            }
            hostileCores[j + 1] = key;
        }

        // Check coreless survivor hunt mode
        if(hostileCoreCount == 0){
            if(Groups.unit != null){
                for(int i = 0, n = Groups.unit.size(); i < n; i++){
                    Unit u = Groups.unit.index(i);
                    if(u == null || u.dead || u.team == null || u.team == aiTeam || u.team == Team.derelict) continue;
                    if(u.controller() instanceof MissileAI) continue;
                    TacticalDomain d = TacticalUnitProfile.classifyDomain(u.type);
                    int bucket = (d == TacticalDomain.AIR) ? 0 : (d == TacticalDomain.NAVAL ? 1 : 2);
                    SurvivorCluster cl = survivorClusters[bucket];
                    if(cl.count == 0){
                        cl.sampleX = u.x;
                        cl.sampleY = u.y;
                    }
                    cl.count++;
                    totalHostileSurvivors++;
                }
            }
            playerCorelessHuntActive = totalHostileSurvivors > 0;
        }else{
            playerCorelessHuntActive = false;
        }
    }

    private void addHostileCoreRecord(
        float x, float y, float healthRatio, float strategicValue,
        boolean constructing, float refX, float refY
    ){
        HostileCoreRecord rec = hostileCores[hostileCoreCount++];
        rec.x = x;
        rec.y = y;
        rec.healthRatio = healthRatio;
        rec.strategicValue = strategicValue;
        rec.constructing = constructing;

        int cx = grid.worldToCellX(x);
        int cy = grid.worldToCellY(y);
        rec.groundAreaThreat = grid.sampleAreaThreat(TacticalDomain.GROUND, cx, cy, 3);
        rec.airAreaThreat = grid.sampleAreaThreat(TacticalDomain.AIR, cx, cy, 3);
        rec.areaThreat = rec.groundAreaThreat;
        float cas = grid.getCasualty(cx, cy);
        float dx = x - refX;
        float dy = y - refY;
        float dist = (float)Math.sqrt(dx * dx + dy * dy);
        rec.vulnerabilityScore = TacticalStrategyPolicy.scorePlayerCoreVulnerability(
            strategicValue, rec.groundAreaThreat, cas, dist
        );
    }

    /** Drafts unassigned whitelisted units into local squads staged near their nearest safe own core. */
    private void draftUnassignedUnits(TeamData ownData){
        if(ownData.units == null) return;
        boolean slowPace = state.rules.slowCombatPace;

        for(int i = 0; i < ownData.units.size; i++){
            Unit u = ownData.units.get(i);
            if(u == null || u.dead || !(u.controller() instanceof TacticalUnitAI)) continue;
            TacticalUnitAI ai = (TacticalUnitAI)u.controller();
            if(ai.squadId != -1 && ai.squad != null) continue;

            TacticalUnitProfile p = ai.profile;
            SquadRole role = TacticalStrategyPolicy.classifySquadRole(
                p.domain, p.isSupportEscort, p.isCircleBomber, p.effectiveRange
            );
            TierBracket bracket = TacticalStrategyPolicy.classifyTierBracket(p.unitTier);
            TacticalStrategyPolicy.computeSquadBudget(
                mapIntensity, bracket, slowPace, playerCorelessHuntActive, scratchBudget
            );
            TacticalDoctrinePolicy.applyDoctrineToBudget(
                activeDoctrine, role, playerCorelessHuntActive, scratchBudget
            );

            // 1. Try matching an existing RALLY squad near this unit's local staging zone
            EnemySquad chosen = null;
            float bestDistSq = Float.MAX_VALUE;
            float maxStagingDist = 420f;

            for(int s = 0; s < squads.size; s++){
                EnemySquad sq = squads.get(s);
                if(!sq.canAccept(p, role, bracket, scratchBudget, u.x, u.y, maxStagingDist)) continue;
                float dx = sq.centroidX - u.x;
                float dy = sq.centroidY - u.y;
                float dSq = dx * dx + dy * dy;
                if(dSq < bestDistSq){
                    bestDistSq = dSq;
                    chosen = sq;
                }
            }

            // 2. v2 One-way hot-reinforcement: fold fresh units into a nearby healthy under-strength offensive squad
            if(chosen == null){
                float bestHotDistSq = Float.MAX_VALUE;
                for(int s = 0; s < squads.size; s++){
                    EnemySquad sq = squads.get(s);
                    if(!sq.canHotReinforceAccept(p, role, bracket, scratchBudget, u.x, u.y)) continue;
                    float dx = sq.centroidX - u.x;
                    float dy = sq.centroidY - u.y;
                    float dSq = dx * dx + dy * dy;
                    if(dSq < bestHotDistSq){
                        bestHotDistSq = dSq;
                        chosen = sq;
                    }
                }
            }

            if(chosen == null && squads.size < MAX_SQUADS){
                float stageX = u.x;
                float stageY = u.y;
                float rallyX = u.x;
                float rallyY = u.y;

                int nearestCore = findNearestOwnCore(u.x, u.y);
                if(nearestCore >= 0){
                    OwnCoreRecord core = ownCores[nearestCore];
                    stageX = core.x;
                    stageY = core.y;
                    float targetRefX = hostileCoreCount > 0 ? hostileCores[0].x : world.unitWidth() * 0.5f;
                    float targetRefY = hostileCoreCount > 0 ? hostileCores[0].y : world.unitHeight() * 0.5f;
                    if(grid.findBestFrontlineCell(
                        p.domain, core.x, core.y, targetRefX, targetRefY, FRONTLINE_SEARCH_RADIUS, scratchCell
                    )){
                        rallyX = grid.cellToWorldX(scratchCell[0]);
                        rallyY = grid.cellToWorldY(scratchCell[1]);
                    }else{
                        resolveDomainSafeAnchor(p.domain, core.x, core.y, u.x, u.y, scratchAnchorXY);
                        rallyX = scratchAnchorXY[0];
                        rallyY = scratchAnchorXY[1];
                    }
                }

                chosen = new EnemySquad(
                    nextSquadId++, role, p.domain, bracket, stageX, stageY, rallyX, rallyY
                );
                chosen.archetype = classifyArchetypeForSquad(role, p.domain, bracket, p.isSupportEscort);
                squads.add(chosen);
            }else if(chosen == null && squads.size > 0){
                // At MAX_SQUADS cap: fold into nearest same-domain squad (avoid trapping combat units in FIELD_REPAIR)
                chosen = findNearestCompatibleFallbackSquad(p.domain, p.isSupportEscort, u.x, u.y);
            }

            if(chosen != null){
                chosen.addMember(u, ai);
            }
        }
    }

    /**
     * Combat-locked dynamic reorganization:
     * 1. Merges small unlocked RALLY or disengaged RETREAT squads near the same staging core.
     * 2. Allows tiny RALLY reserve squads (<= 3 units) to one-way hot-reinforce a nearby healthy
     *    active offensive squad of the same domain without ever disrupting combat-locked units.
     */
    private void mergeCompatibleSquads(){
        boolean slowPace = state.rules.slowCombatPace;
        for(int i = squads.size - 1; i >= 0; i--){
            EnemySquad donor = squads.get(i);
            if(donor.members.size == 0) continue;
            if(!TacticalStrategyPolicy.canRegroupOrReassign(
                donor.state, donor.combatLocked, donor.secondsSinceLastDamage
            )){
                continue;
            }

            TacticalStrategyPolicy.computeSquadBudget(
                mapIntensity, donor.tierBracket, slowPace, playerCorelessHuntActive, scratchBudget
            );
            TacticalDoctrinePolicy.applyDoctrineToBudget(
                activeDoctrine, donor.role, playerCorelessHuntActive, scratchBudget
            );

            boolean merged = false;
            if(donor.members.size < scratchBudget.minUnits || donor.state == SquadState.RETREAT){
                for(int j = 0; j < i; j++){
                    EnemySquad host = squads.get(j);
                    if(!TacticalStrategyPolicy.canRegroupOrReassign(
                        host.state, host.combatLocked, host.secondsSinceLastDamage
                    )){
                        continue;
                    }
                    if(host.role != donor.role || host.domain != donor.domain || host.tierBracket != donor.tierBracket){
                        continue;
                    }
                    if(host.archetype == TacticalArchetype.FIELD_REPAIR != (donor.archetype == TacticalArchetype.FIELD_REPAIR)){
                        continue;
                    }
                    if(host.members.size + donor.members.size > scratchBudget.maxUnits) continue;

                    float dx = host.stagingCoreX - donor.stagingCoreX;
                    float dy = host.stagingCoreY - donor.stagingCoreY;
                    if(dx * dx + dy * dy <= 280f * 280f){
                        host.absorbMembersFrom(donor);
                        donor.disband(pathSolver);
                        squads.remove(i);
                        merged = true;
                        break;
                    }
                }
            }

            // One-way hot-reinforcement from small RALLY reserves into nearby active offensive squads
            if(!merged && donor.state == SquadState.RALLY && donor.members.size <= 3
                && donor.archetype != TacticalArchetype.FIELD_REPAIR){
                for(int j = 0; j < squads.size; j++){
                    if(j == i) continue;
                    EnemySquad host = squads.get(j);
                    if(host.archetype == TacticalArchetype.FIELD_REPAIR) continue;
                    if(host.members.size + donor.members.size > scratchBudget.maxUnits) continue;
                    float dx = host.centroidX - donor.centroidX;
                    float dy = host.centroidY - donor.centroidY;
                    float dist = (float)Math.sqrt(dx * dx + dy * dy);
                    boolean sameDomain = (host.domain == donor.domain);
                    boolean compat = (host.role == donor.role && host.tierBracket == donor.tierBracket)
                        || (donor.isPureSupportSquad() && (host.archetype == TacticalArchetype.MAIN_PUSH || host.archetype == TacticalArchetype.DECAPITATE));
                    if(TacticalStrategyPolicy.canHotReinforceSquad(
                        host.state, sameDomain, compat, host.members.size, scratchBudget.maxUnits, dist, host.getEffectiveHpRatio()
                    )){
                        host.absorbMembersFrom(donor);
                        donor.disband(pathSolver);
                        squads.remove(i);
                        break;
                    }
                }
            }
        }
    }

    /** Re-evaluates v2 TacticalArchetype ONLY on unlocked RALLY/disengaged squads to adapt composition smoothly. */
    private void refreshUnlockedSquadArchetypes(){
        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            if(!TacticalStrategyPolicy.canRegroupOrReassign(sq.state, sq.combatLocked, sq.secondsSinceLastDamage)){
                continue;
            }
            sq.archetype = classifyArchetypeForSquad(sq.role, sq.domain, sq.tierBracket, sq.isPureSupportSquad());
        }
    }

    private TacticalArchetype classifyArchetypeForSquad(
        SquadRole role, TacticalDomain domain, TierBracket bracket, boolean pureSupport
    ){
        int mainCount = 0;
        int decapCount = 0;
        int harassCount = 0;
        int repairCount = 0;
        boolean hasHighTierFrontline = false;
        for(int i = 0; i < squads.size; i++){
            EnemySquad s = squads.get(i);
            if(s.archetype == TacticalArchetype.MAIN_PUSH) mainCount++;
            else if(s.archetype == TacticalArchetype.DECAPITATE) decapCount++;
            else if(s.archetype == TacticalArchetype.HARASS) harassCount++;
            else if(s.archetype == TacticalArchetype.FIELD_REPAIR) repairCount++;
            if(!s.isPureSupportSquad() && (s.tierBracket == TierBracket.HEAVY || s.tierBracket == TierBracket.STRIKE)){
                hasHighTierFrontline = true;
            }
        }
        boolean hasHotBreachOrExposed = grid.getActiveHotBreachCount() > 0
            || (hostileCoreCount > 0 && hostileCores[0].healthRatio < 0.60f);

        return TacticalStrategyPolicy.classifyTacticalArchetype(
            role,
            domain,
            bracket,
            pureSupport,
            hasHighTierFrontline,
            hasHotBreachOrExposed,
            activeDoctrine.coreRushBias,
            activeDoctrine.economyFocusBias,
            activeDoctrine.skirmishKiteBias,
            mainCount,
            decapCount,
            harassCount,
            repairCount
        );
    }

    /** Executes the v2 7-state macro state machine across all active squads. */
    private void assignSquadMissions(int topThreatenedOwnIdx){
        boolean slowPace = state.rules.slowCombatPace;
        theaterPosture = SquadState.RALLY;
        counterStrikeWindowActive = false;

        // 1. Handle threatened own core defense mobilization (live impact, importance-driven)
        int defendingSquadCount = 0;
        if(topThreatenedOwnIdx >= 0){
            OwnCoreRecord threatened = ownCores[topThreatenedOwnIdx];
            DefenseResponse resp = threatened.response;

            if(resp == DefenseResponse.ALL_HANDS_DEFEND){
                theaterPosture = SquadState.DEFEND_BASE;
                for(int i = 0; i < squads.size; i++){
                    EnemySquad sq = squads.get(i);
                    if(sq.committingCoreRush && hostileCoreCount <= 0){
                        sq.committingCoreRush = false;
                    }
                    if(isFinishingPlayerCore(sq) || sq.committingCoreRush) continue;
                    sq.assignedCoreSlot = topThreatenedOwnIdx;
                    sq.stagingCoreX = threatened.x;
                    sq.stagingCoreY = threatened.y;
                    resolveDomainSafeAnchor(sq.domain, threatened.frontlineX, threatened.frontlineY, sq.rallyX, sq.rallyY, scratchAnchorXY);
                    sq.transitionState(SquadState.DEFEND_BASE, scratchAnchorXY[0], scratchAnchorXY[1]);
                    defendingSquadCount++;
                }
                return;
            }else if(resp == DefenseResponse.PROPORTIONAL_DEFENSE){
                theaterPosture = SquadState.DEFEND_BASE;
                float neededPower = Math.max(12f, threatened.mobileThreat / 16f);
                float assignedPower = 0f;

                // Mobilize nearest squads to the threatened primary core's fortified frontline
                for(int pass = 0; pass < 2 && assignedPower < neededPower; pass++){
                    for(int i = 0; i < squads.size && assignedPower < neededPower; i++){
                        EnemySquad sq = squads.get(i);
                        if(isFinishingPlayerCore(sq) || sq.committingCoreRush) continue;
                        if(sq.state == SquadState.DEFEND_BASE && sq.assignedCoreSlot == topThreatenedOwnIdx){
                            sq.stagingCoreX = threatened.x;
                            sq.stagingCoreY = threatened.y;
                            assignedPower += sq.currentCombatPower;
                            defendingSquadCount++;
                            continue;
                        }
                        float dx = sq.centroidX - threatened.x;
                        float dy = sq.centroidY - threatened.y;
                        // Pass 0: local/rally squads within 380 units; Pass 1: mid-field squads within 760 units
                        float rangeCap = pass == 0 ? 380f : 760f;
                        if(dx * dx + dy * dy <= rangeCap * rangeCap){
                            sq.assignedCoreSlot = topThreatenedOwnIdx;
                            sq.stagingCoreX = threatened.x;
                            sq.stagingCoreY = threatened.y;
                            resolveDomainSafeAnchor(sq.domain, threatened.frontlineX, threatened.frontlineY, sq.rallyX, sq.rallyY, scratchAnchorXY);
                            sq.transitionState(SquadState.DEFEND_BASE, scratchAnchorXY[0], scratchAnchorXY[1]);
                            assignedPower += sq.currentCombatPower;
                            defendingSquadCount++;
                        }
                    }
                }
            }else if(resp == DefenseResponse.LOCAL_GARRISON_BASE_TRADE){
                // Expendable outpost: only 1 nearby local squad defends; main army presses base-trade!
                for(int i = 0; i < squads.size; i++){
                    EnemySquad sq = squads.get(i);
                    float dx = sq.centroidX - threatened.x;
                    float dy = sq.centroidY - threatened.y;
                    if(dx * dx + dy * dy <= 260f * 260f && sq.state == SquadState.RALLY){
                        sq.assignedCoreSlot = topThreatenedOwnIdx;
                        sq.stagingCoreX = threatened.x;
                        sq.stagingCoreY = threatened.y;
                        resolveDomainSafeAnchor(sq.domain, threatened.frontlineX, threatened.frontlineY, sq.rallyX, sq.rallyY, scratchAnchorXY);
                        sq.transitionState(SquadState.DEFEND_BASE, scratchAnchorXY[0], scratchAnchorXY[1]);
                        defendingSquadCount++;
                        break;
                    }
                }
            }
        }

        // 1.5. v2 Confirmed (>= 2.0s) outgoing player thrust intelligence: early recall / mid-route intercept / counter-strike
        int earlyRecallCoreMask = evaluateOutgoingPlayerThrusts();

        // Release squads defending a core that is no longer under live threat OR confirmed incoming thrust
        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            if(sq.state == SquadState.DEFEND_BASE){
                int slot = sq.assignedCoreSlot;
                boolean liveThreat = (slot >= 0 && slot < ownCoreCount && ownCores[slot].response != DefenseResponse.NONE);
                boolean earlyWarning = (slot >= 0 && slot < 30 && (earlyRecallCoreMask & (1 << slot)) != 0);
                if(!liveThreat && !earlyWarning){
                    sq.assignedCoreSlot = -1;
                    sq.transitionState(SquadState.RALLY, sq.rallyX, sq.rallyY);
                }else{
                    defendingSquadCount++;
                }
            }
        }

        // Release INTERCEPT squads whose target thrust cluster dispersed or retreated back home
        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            if(sq.state == SquadState.INTERCEPT){
                if(!hasConfirmedThrustNear(sq.interceptTargetX, sq.interceptTargetY, 440f)){
                    sq.transitionState(SquadState.RALLY, sq.rallyX, sq.rallyY);
                }else if(theaterPosture == SquadState.RALLY){
                    theaterPosture = SquadState.INTERCEPT;
                }
            }
        }

        // Identify an active ASSAULT/MAIN_PUSH vanguard for ARTILLERY & FIELD_REPAIR pairing
        EnemySquad primaryVanguard = null;
        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            if((sq.role == SquadRole.ASSAULT || sq.archetype == TacticalArchetype.MAIN_PUSH)
                && sq.state == SquadState.FOCUSED_PUSH && !sq.isPureSupportSquad()){
                if(primaryVanguard == null || sq.currentCombatPower > primaryVanguard.currentCombatPower){
                    primaryVanguard = sq;
                }
            }
        }

        // 2. Drive FIELD_REPAIR, RALLY, RETREAT, INTERCEPT, HUNT_SURVIVORS, FOCUSED_PUSH, and FLANK_RAID
        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            if(sq.state == SquadState.DEFEND_BASE) continue;

            // Handle retreating squads returning to safe core or mobile triage station (including FIELD_REPAIR)
            if(sq.state == SquadState.RETREAT){
                float rdx = sq.rallyX - sq.centroidX;
                float rdy = sq.rallyY - sq.centroidY;
                if(rdx * rdx + rdy * rdy <= 140f * 140f || sq.stalledSec >= 8f){
                    sq.transitionState(SquadState.RALLY, sq.rallyX, sq.rallyY);
                }
                continue;
            }

            // Dedicated mobile FIELD_REPAIR triage station shadows high-tier frontline from safe rear
            if(sq.archetype == TacticalArchetype.FIELD_REPAIR){
                assignFieldRepairMission(sq);
                continue;
            }

            TacticalStrategyPolicy.computeSquadBudget(
                mapIntensity, sq.tierBracket, slowPace, playerCorelessHuntActive, scratchBudget
            );
            TacticalDoctrinePolicy.applyDoctrineToBudget(
                activeDoctrine, sq.role, playerCorelessHuntActive, scratchBudget
            );

            // v2 multi-factor intelligent retreat & open-breach naked-core rush evaluation
            if(sq.state == SquadState.FOCUSED_PUSH
                || sq.state == SquadState.FLANK_RAID
                || sq.state == SquadState.INTERCEPT){
                int nearestCoreIdx = findNearestHostileCore(sq.centroidX, sq.centroidY);
                float distToCore = Float.MAX_VALUE;
                float corridorThreat = Float.MAX_VALUE;
                if(nearestCoreIdx >= 0){
                    HostileCoreRecord nearCore = hostileCores[nearestCoreIdx];
                    float cdx = nearCore.x - sq.centroidX;
                    float cdy = nearCore.y - sq.centroidY;
                    distToCore = (float)Math.sqrt(cdx * cdx + cdy * cdy);
                    corridorThreat = grid.sampleCorridorThreat(
                        sq.domain, sq.centroidX, sq.centroidY, nearCore.x, nearCore.y
                    );
                }

                scratchRetreatCtx.reset();
                scratchRetreatCtx.doctrine = activeDoctrine;
                scratchRetreatCtx.archetype = sq.archetype;
                scratchRetreatCtx.state = sq.state;
                scratchRetreatCtx.currentCombatPower = sq.currentCombatPower;
                scratchRetreatCtx.peakCombatPower = sq.peakCombatPower;
                scratchRetreatCtx.currentEffectiveHp = sq.currentEffectiveHp;
                scratchRetreatCtx.peakEffectiveHp = sq.peakEffectiveHp;
                scratchRetreatCtx.stalledSec = sq.stalledSec;
                scratchRetreatCtx.recentKillMomentumSec = sq.recentKillMomentumSec;
                scratchRetreatCtx.finishingLowHpCore = isFinishingPlayerCore(sq);
                scratchRetreatCtx.distToNearestPlayerCore = distToCore;
                scratchRetreatCtx.corridorThreatToCore = corridorThreat;
                scratchRetreatCtx.nearHotBreach = grid.hasNearbyHotBreach(sq.domain, sq.centroidX, sq.centroidY, 320f);

                RetreatVerdict verdict = TacticalDoctrinePolicy.evaluateRetreatDecision(scratchRetreatCtx);
                if(verdict == RetreatVerdict.RETREAT){
                    forensics.recordSetback(sq.role);
                    updateSafeRetreatPoint(sq);
                    sq.transitionState(SquadState.RETREAT, sq.rallyX, sq.rallyY);
                    continue;
                }
                if(verdict == RetreatVerdict.COMMIT_CORE_RUSH && nearestCoreIdx >= 0 && sq.canHitGround){
                    sq.committingCoreRush = true;
                    sq.clearCoordination();
                    HostileCoreRecord rushCore = hostileCores[nearestCoreIdx];
                    sq.transitionState(SquadState.FOCUSED_PUSH, rushCore.x, rushCore.y);
                    theaterPosture = SquadState.FOCUSED_PUSH;
                    continue;
                }
                sq.committingCoreRush = false;

                // Keep active INTERCEPT squads on their ambush trajectory
                if(sq.state == SquadState.INTERCEPT){
                    continue;
                }
            }

            // Check RALLY launch readiness (with early launch on hot-breach exploitation or counter-strike window)
            if(sq.state == SquadState.RALLY){
                float breachRadius = 640f * activeDoctrine.breachExploitRadiusMult;
                float launchMult = 1.0f;
                if(counterStrikeWindowActive
                    && (sq.archetype == TacticalArchetype.HARASS || sq.archetype == TacticalArchetype.DECAPITATE)){
                    launchMult = 0.65f;
                }else if((sq.archetype == TacticalArchetype.DECAPITATE || sq.role == SquadRole.AIR_RAIDER)
                    && grid.findBestHotBreach(sq.domain, sq.centroidX, sq.centroidY, breachRadius) != null){
                    launchMult = 0.70f;
                }

                float reqPower = Math.max(2f, scratchBudget.minPower * launchMult);
                int reqUnits = Math.max(1, Math.round(scratchBudget.minUnits * launchMult));

                boolean ready = sq.currentCombatPower >= reqPower
                    || sq.members.size >= reqUnits
                    || sq.rallyElapsedSec >= scratchBudget.maxRallySeconds;

                // After-action AA counterplay: hold solo AIR_RAIDER briefly unless a hot air breach just opened
                boolean hasAirBreach = sq.domain.usesAirThreat
                    && grid.findBestHotBreach(sq.domain, sq.centroidX, sq.centroidY, breachRadius) != null;
                if(ready && sq.role == SquadRole.AIR_RAIDER && !playerCorelessHuntActive && !hasAirBreach
                    && forensics.shouldSuppressSoloAirRaid() && primaryVanguard == null
                    && sq.rallyElapsedSec < scratchBudget.maxRallySeconds){
                    ready = false;
                }

                if(!ready){
                    sq.setGoal(sq.rallyX, sq.rallyY);
                    continue;
                }
            }

            // Coreless survivor hunt (counter-domain matching)
            if(playerCorelessHuntActive){
                theaterPosture = SquadState.HUNT_SURVIVORS;
                assignSurvivorHuntTarget(sq);
                continue;
            }

            // v2 Archetype-driven offense: DECAPITATE exploits breaches/soft cores, HARASS hits economy/secondary,
            // SKIRMISH_KITE & MAIN_PUSH drive dual-domain concentrated pushes
            if(sq.archetype == TacticalArchetype.DECAPITATE){
                assignDecapitateTarget(sq);
                theaterPosture = SquadState.FOCUSED_PUSH;
            }else if(sq.archetype == TacticalArchetype.HARASS){
                assignFlankRaidTarget(sq);
                if(theaterPosture == SquadState.RALLY) theaterPosture = SquadState.FLANK_RAID;
            }else{
                assignFocusedPushTarget(sq, primaryVanguard);
                theaterPosture = SquadState.FOCUSED_PUSH;
            }
        }

        if(defendingSquadCount > 0 && theaterPosture == SquadState.RALLY){
            theaterPosture = SquadState.DEFEND_BASE;
        }
    }

    /**
     * Evaluates confirmed (>= 2.0s) outgoing player strike clusters to pre-position defense on threatened
     * own cores, dispatch mid-route intercept squads, or open a counter-strike window when player commits far away.
     *
     * @return bitmask of own-core indices currently under confirmed early-recall warning.
     */
    private int evaluateOutgoingPlayerThrusts(){
        int earlyRecallMask = 0;
        int confirmedCount = grid.getConfirmedThrustClusterCount();
        if(confirmedCount <= 0) return 0;

        int interceptsDispatched = 0;
        for(int i = 0; i < squads.size; i++){
            if(squads.get(i).state == SquadState.INTERCEPT){
                interceptsDispatched++;
            }
        }

        for(int ci = 0; ci < TacticalFieldGrid.MAX_THRUST_CLUSTERS; ci++){
            TacticalFieldGrid.HostileThrustCluster cl = grid.getThrustCluster(ci);
            if(!cl.isConfirmed()) continue;

            // Determine nearest AI core to the player cluster's predicted destination
            int targetOwnIdx = findNearestOwnCore(cl.predTargetX, cl.predTargetY);
            boolean headingTowardOwn = false;
            float distToOwnCore = Float.MAX_VALUE;
            CoreImportance coreImp = CoreImportance.OUTPOST;
            float localDefPower = 0f;

            if(targetOwnIdx >= 0){
                OwnCoreRecord core = ownCores[targetOwnIdx];
                coreImp = core.importance;
                localDefPower = core.localDefenderPower;
                float curDx = cl.centroidX - core.x;
                float curDy = cl.centroidY - core.y;
                float curDist = (float)Math.sqrt(curDx * curDx + curDy * curDy);
                float predDx = cl.predTargetX - core.x;
                float predDy = cl.predTargetY - core.y;
                float predDist = (float)Math.sqrt(predDx * predDx + predDy * predDy);
                distToOwnCore = curDist;
                headingTowardOwn = (predDist <= 380f) || (predDist + 110f < curDist && predDist <= 720f);
            }
            cl.predictedOwnCoreIdx = headingTowardOwn ? targetOwnIdx : -1;

            float distFromPlayerCore = 450f;
            int nearPlayerCore = findNearestHostileCore(cl.centroidX, cl.centroidY);
            if(nearPlayerCore >= 0){
                float pdx = cl.centroidX - hostileCores[nearPlayerCore].x;
                float pdy = cl.centroidY - hostileCores[nearPlayerCore].y;
                distFromPlayerCore = (float)Math.sqrt(pdx * pdx + pdy * pdy);
            }

            InterceptDecision decision = TacticalStrategyPolicy.evaluateInterceptOpportunity(
                true,
                cl.totalDps,
                headingTowardOwn,
                coreImp,
                distToOwnCore,
                distFromPlayerCore,
                localDefPower
            );

            if(decision == InterceptDecision.EARLY_RECALL_DEFENSE && targetOwnIdx >= 0){
                if(targetOwnIdx < 30){
                    earlyRecallMask |= (1 << targetOwnIdx);
                }
                OwnCoreRecord core = ownCores[targetOwnIdx];
                float frontX = core.frontlineX;
                float frontY = core.frontlineY;
                if(grid.findBestFrontlineCell(
                    TacticalDomain.GROUND, core.x, core.y, cl.centroidX, cl.centroidY, FRONTLINE_SEARCH_RADIUS, scratchCell
                )){
                    frontX = grid.cellToWorldX(scratchCell[0]);
                    frontY = grid.cellToWorldY(scratchCell[1]);
                }

                // Refresh already-assigned defenders on this core and recall up to 2 best-matching nearest squads
                int recalled = 0;
                boolean mostlyAir = cl.isAirDominant();
                for(int s = 0; s < squads.size; s++){
                    EnemySquad sq = squads.get(s);
                    if(sq.state == SquadState.DEFEND_BASE && sq.assignedCoreSlot == targetOwnIdx){
                        resolveDomainSafeAnchor(sq.domain, frontX, frontY, sq.rallyX, sq.rallyY, scratchAnchorXY);
                        sq.setGoal(scratchAnchorXY[0], scratchAnchorXY[1]);
                        recalled++;
                    }
                }
                while(recalled < 2){
                    EnemySquad bestDef = null;
                    float bestDefScore = Float.NEGATIVE_INFINITY;
                    for(int s = 0; s < squads.size; s++){
                        EnemySquad sq = squads.get(s);
                        if(sq.archetype == TacticalArchetype.FIELD_REPAIR || sq.isPureSupportSquad()) continue;
                        if(sq.state == SquadState.DEFEND_BASE || sq.state == SquadState.RETREAT) continue;
                        if(isFinishingPlayerCore(sq) || sq.committingCoreRush || sq.combatLocked) continue;
                        float dx = sq.centroidX - core.x;
                        float dy = sq.centroidY - core.y;
                        float dist = (float)Math.sqrt(dx * dx + dy * dy);
                        if(dist > 760f) continue;

                        boolean canCounter = mostlyAir ? sq.canHitAir : sq.canHitGround;
                        float score = (canCounter ? 120f : -60f) + sq.currentCombatPower * 2.5f - dist * 0.15f;
                        if(score > bestDefScore){
                            bestDefScore = score;
                            bestDef = sq;
                        }
                    }
                    if(bestDef == null) break;
                    bestDef.assignedCoreSlot = targetOwnIdx;
                    bestDef.stagingCoreX = core.x;
                    bestDef.stagingCoreY = core.y;
                    resolveDomainSafeAnchor(bestDef.domain, frontX, frontY, bestDef.rallyX, bestDef.rallyY, scratchAnchorXY);
                    bestDef.transitionState(SquadState.DEFEND_BASE, scratchAnchorXY[0], scratchAnchorXY[1]);
                    recalled++;
                }
            }else if(decision == InterceptDecision.COUNTER_STRIKE_WINDOW){
                counterStrikeWindowActive = true;
            }else if(decision == InterceptDecision.MID_ROUTE_INTERCEPT){
                float meetX = cl.centroidX * 0.48f + cl.predTargetX * 0.52f;
                float meetY = cl.centroidY * 0.48f + cl.predTargetY * 0.52f;
                boolean mostlyAir = cl.isAirDominant();

                // 1. Always refresh an existing INTERCEPT squad already tracking this cluster (even at cap)
                EnemySquad existingTracker = null;
                float bestTrackDistSq = 520f * 520f;
                for(int s = 0; s < squads.size; s++){
                    EnemySquad sq = squads.get(s);
                    if(sq.state != SquadState.INTERCEPT) continue;
                    if(mostlyAir && !sq.canHitAir) continue;
                    if(!mostlyAir && !sq.canHitGround) continue;
                    float dx = sq.interceptTargetX - meetX;
                    float dy = sq.interceptTargetY - meetY;
                    float dSq = dx * dx + dy * dy;
                    if(dSq <= bestTrackDistSq){
                        bestTrackDistSq = dSq;
                        existingTracker = sq;
                    }
                }
                if(existingTracker != null){
                    resolveDomainSafeAnchor(existingTracker.domain, meetX, meetY, existingTracker.centroidX, existingTracker.centroidY, scratchAnchorXY);
                    existingTracker.interceptTargetX = scratchAnchorXY[0];
                    existingTracker.interceptTargetY = scratchAnchorXY[1];
                    existingTracker.setGoal(scratchAnchorXY[0], scratchAnchorXY[1]);
                }else if(interceptsDispatched < 2){
                    // 2. Draft a fresh counter-domain squad if below the 2-squad intercept cap
                    EnemySquad bestIntercepter = null;
                    float bestScore = Float.NEGATIVE_INFINITY;
                    boolean navalCanReachMeet = grid.findNearestPassableCell(TacticalDomain.NAVAL, meetX, meetY, 10, scratchCell);
                    for(int s = 0; s < squads.size; s++){
                        EnemySquad sq = squads.get(s);
                        if(sq.archetype == TacticalArchetype.FIELD_REPAIR || sq.isPureSupportSquad()) continue;
                        if(sq.state == SquadState.DEFEND_BASE || sq.state == SquadState.RETREAT
                            || sq.state == SquadState.INTERCEPT) continue;
                        if(sq.committingCoreRush || isFinishingPlayerCore(sq)) continue;
                        if(sq.state != SquadState.RALLY && sq.combatLocked) continue;
                        if(sq.domain == TacticalDomain.NAVAL && !navalCanReachMeet) continue;
                        if(mostlyAir && !sq.canHitAir) continue;
                        if(!mostlyAir && !sq.canHitGround) continue;
                        if(sq.currentCombatPower < 4f) continue;

                        float dx = sq.centroidX - meetX;
                        float dy = sq.centroidY - meetY;
                        float dist = (float)Math.sqrt(dx * dx + dy * dy);
                        if(dist > 780f) continue;

                        float score = sq.currentCombatPower * 3f - dist * 0.12f;
                        if(sq.archetype == TacticalArchetype.SKIRMISH_KITE || sq.archetype == TacticalArchetype.DECAPITATE){
                            score += 25f;
                        }
                        if(score > bestScore){
                            bestScore = score;
                            bestIntercepter = sq;
                        }
                    }
                    if(bestIntercepter != null){
                        resolveDomainSafeAnchor(bestIntercepter.domain, meetX, meetY, bestIntercepter.centroidX, bestIntercepter.centroidY, scratchAnchorXY);
                        bestIntercepter.interceptTargetX = scratchAnchorXY[0];
                        bestIntercepter.interceptTargetY = scratchAnchorXY[1];
                        bestIntercepter.transitionState(SquadState.INTERCEPT, scratchAnchorXY[0], scratchAnchorXY[1]);
                        interceptsDispatched++;
                    }
                }
            }
        }
        return earlyRecallMask;
    }

    private boolean hasConfirmedThrustNear(float x, float y, float radiusWorld){
        float rSq = radiusWorld * radiusWorld;
        for(int ci = 0; ci < TacticalFieldGrid.MAX_THRUST_CLUSTERS; ci++){
            TacticalFieldGrid.HostileThrustCluster cl = grid.getThrustCluster(ci);
            if(!cl.isConfirmed()) continue;
            float dx = cl.centroidX - x;
            float dy = cl.centroidY - y;
            if(dx * dx + dy * dy <= rSq) return true;
            float mdx = (cl.centroidX * 0.5f + cl.predTargetX * 0.5f) - x;
            float mdy = (cl.centroidY * 0.5f + cl.predTargetY * 0.5f) - y;
            if(mdx * mdx + mdy * mdy <= rSq) return true;
        }
        return false;
    }

    /**
     * Positions a dedicated FIELD_REPAIR mobile triage squad safely behind the highest-priority active
     * frontline squad (preferring T3-T5 heavy packs or squads with rotating/wounded units).
     */
    private void assignFieldRepairMission(EnemySquad repairSq){
        // Preserve mobile triage station if ambushed and taking heavy losses
        if(repairSq.getEffectiveHpRatio() < 0.45f && repairSq.secondsSinceLastDamage < 3.0f){
            repairSq.assignedRepairSquadId = -1;
            updateSafeRetreatPoint(repairSq);
            repairSq.transitionState(SquadState.RETREAT, repairSq.rallyX, repairSq.rallyY);
            return;
        }

        EnemySquad bestFront = null;
        float bestScore = Float.NEGATIVE_INFINITY;
        for(int i = 0; i < squads.size; i++){
            EnemySquad cand = squads.get(i);
            if(cand == repairSq || cand.isPureSupportSquad()) continue;
            if(cand.state != SquadState.FOCUSED_PUSH
                && cand.state != SquadState.FLANK_RAID
                && cand.state != SquadState.INTERCEPT
                && cand.state != SquadState.DEFEND_BASE
                && cand.state != SquadState.RETREAT){
                continue;
            }
            float dx = cand.centroidX - repairSq.centroidX;
            float dy = cand.centroidY - repairSq.centroidY;
            float dist = (float)Math.sqrt(dx * dx + dy * dy);
            float score = cand.currentCombatPower * 2.5f
                + (cand.tierBracket == TierBracket.HEAVY ? 65f : (cand.tierBracket == TierBracket.STRIKE ? 30f : 0f))
                + cand.woundedRotatingCount * 40f
                + (1f - cand.getEffectiveHpRatio()) * 90f
                - dist * 0.08f;
            if(cand.id == repairSq.assignedRepairSquadId){
                score += 25f;
            }
            if(score > bestScore){
                bestScore = score;
                bestFront = cand;
            }
        }

        if(bestFront != null){
            repairSq.assignedRepairSquadId = bestFront.id;
            float threatX = bestFront.sharedFocusTarget != null ? bestFront.sharedFocusTarget.getX() : bestFront.targetX;
            float threatY = bestFront.sharedFocusTarget != null ? bestFront.sharedFocusTarget.getY() : bestFront.targetY;
            TacticalMicroPolicy.computeSupportSafePosition(
                bestFront.centroidX, bestFront.centroidY, threatX, threatY, 155f, scratchSupportXY
            );
            float safeX = Math.max(32f, Math.min(world.unitWidth() - 32f, scratchSupportXY[0]));
            float safeY = Math.max(32f, Math.min(world.unitHeight() - 32f, scratchSupportXY[1]));
            // Refuse to park the mobile repair station inside lethal enemy turret coverage
            int safeCx = grid.worldToCellX(safeX);
            int safeCy = grid.worldToCellY(safeY);
            if(grid.getThreatForDomain(repairSq.domain, safeCx, safeCy) > 65f){
                safeX = repairSq.rallyX;
                safeY = repairSq.rallyY;
            }
            repairSq.transitionState(SquadState.FOCUSED_PUSH, safeX, safeY);
        }else{
            repairSq.assignedRepairSquadId = -1;
            repairSq.transitionState(SquadState.RALLY, repairSq.rallyX, repairSq.rallyY);
        }
    }

    /**
     * Orchestrates doctrine-driven multi-squad timing coordination (Feint + Main Blow and Staging-Line
     * Synchronized Assault) plus ASSAULT/ARTILLERY breach commitment locking.
     */
    private void orchestrateMultiSquadCoordination(float dtSec, int topThreatenedOwnIdx){
        boolean ownCrisis = topThreatenedOwnIdx >= 0
            && (ownCores[topThreatenedOwnIdx].response == DefenseResponse.ALL_HANDS_DEFEND
                || ownCores[topThreatenedOwnIdx].response == DefenseResponse.PROPORTIONAL_DEFENSE);
        boolean anyPlayerCoreLowHp = hostileCoreCount > 0 && hostileCores[0].healthRatio < 0.35f;

        // 1. Update breach commitment lock & active holds (with hard timeout + damage instant unlock)
        int offensiveReadyCount = 0;
        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            boolean offensive = (sq.state == SquadState.FOCUSED_PUSH || sq.state == SquadState.FLANK_RAID)
                && sq.archetype != TacticalArchetype.FIELD_REPAIR;
            if(!offensive || sq.committingCoreRush){
                sq.clearCoordination();
                if(!offensive){
                    sq.breachCommitmentLocked = false;
                }
                continue;
            }
            offensiveReadyCount++;

            float gdx = sq.targetX - sq.centroidX;
            float gdy = sq.targetY - sq.centroidY;
            float distToGoalSq = gdx * gdx + gdy * gdy;
            if((sq.role == SquadRole.ASSAULT || sq.role == SquadRole.ARTILLERY)
                && sq.state == SquadState.FOCUSED_PUSH && !sq.isHoldingForCoordination()){
                float breachRange = TacticalDoctrinePolicy.BREACH_COMMIT_RANGE_WORLD;
                if(distToGoalSq <= breachRange * breachRange){
                    sq.breachCommitmentLocked = true;
                }
            }else{
                sq.breachCommitmentLocked = false;
            }

            if(sq.coordMode == CoordMode.FEINT_LEAD){
                sq.holdElapsedSec += dtSec;
                if(sq.holdElapsedSec >= 12f || !hasActiveCoordPartner(sq.coordGroupId, sq.id)){
                    sq.clearCoordination();
                }
            }else if(sq.coordMode == CoordMode.FEINT_HOLD || sq.coordMode == CoordMode.STAGING_SYNC){
                float sdx = sq.stagingX - sq.centroidX;
                float sdy = sq.stagingY - sq.centroidY;
                if(!sq.arrivedAtStaging && sdx * sdx + sdy * sdy <= 96f * 96f){
                    sq.arrivedAtStaging = true;
                    sq.holdStartPower = Math.max(1f, sq.currentCombatPower);
                }
                if(sq.arrivedAtStaging){
                    sq.holdElapsedSec += dtSec;
                }

                float lostRatio = sq.holdStartPower > 0.1f
                    ? Math.max(0f, 1f - (sq.currentCombatPower / sq.holdStartPower))
                    : 0f;
                boolean allPartnersArrived = (sq.coordMode == CoordMode.STAGING_SYNC)
                    && areAllSyncPartnersArrived(sq.coordGroupId);

                if(!activeDoctrine.usesStagingHold || TacticalDoctrinePolicy.shouldReleaseHoldEarly(
                    sq.coordMode, sq.holdElapsedSec, sq.holdMaxSec, lostRatio,
                    anyPlayerCoreLowHp, ownCrisis, allPartnersArrived
                )){
                    int grp = sq.coordGroupId;
                    if(grp > 0){
                        releaseCoordinationGroup(grp);
                    }else{
                        sq.clearCoordination();
                        sq.pathDirty = true;
                    }
                }
            }
        }

        // 2. Assign doctrine-driven coordination pairs (BLITZ & ALL_IN_GAMBLE never hold at staging lines)
        if(playerCorelessHuntActive || ownCrisis || anyPlayerCoreLowHp || !activeDoctrine.usesStagingHold) return;
        if(!TacticalDoctrinePolicy.shouldEnableMultiSquadCoordination(mapIntensity, activeDoctrine, offensiveReadyCount)){
            return;
        }

        // 2A. Feint + Main Blow: pair an uncoordinated FLANK_RAID with a distant FOCUSED_PUSH
        EnemySquad feintRaider = null;
        EnemySquad mainHoldCandidate = null;
        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            if(sq.coordMode != CoordMode.NONE || sq.committingCoreRush
                || sq.archetype == TacticalArchetype.FIELD_REPAIR) continue;
            float dx = sq.targetX - sq.centroidX;
            float dy = sq.targetY - sq.centroidY;
            if(dx * dx + dy * dy < 260f * 260f) continue;

            if(feintRaider == null && sq.state == SquadState.FLANK_RAID){
                feintRaider = sq;
            }else if(mainHoldCandidate == null && sq.state == SquadState.FOCUSED_PUSH){
                mainHoldCandidate = sq;
            }
        }
        if(feintRaider != null && mainHoldCandidate != null){
            int groupId = nextCoordGroupId++;
            feintRaider.coordMode = CoordMode.FEINT_LEAD;
            feintRaider.coordGroupId = groupId;
            feintRaider.holdElapsedSec = 0f;

            grid.findSafeStagingPoint(
                mainHoldCandidate.domain,
                mainHoldCandidate.centroidX, mainHoldCandidate.centroidY,
                mainHoldCandidate.targetX, mainHoldCandidate.targetY,
                TacticalDoctrinePolicy.STAGING_STANDOFF_WORLD, scratchStagingXY
            );
            mainHoldCandidate.coordMode = CoordMode.FEINT_HOLD;
            mainHoldCandidate.coordGroupId = groupId;
            mainHoldCandidate.stagingX = scratchStagingXY[0];
            mainHoldCandidate.stagingY = scratchStagingXY[1];
            mainHoldCandidate.holdElapsedSec = 0f;
            mainHoldCandidate.holdMaxSec = TacticalDoctrinePolicy.computeFeintHoldDurationSec(mapIntensity);
            mainHoldCandidate.holdStartPower = Math.max(1f, mainHoldCandidate.currentCombatPower);
            mainHoldCandidate.arrivedAtStaging = false;
            mainHoldCandidate.pathDirty = true;
        }

        // 2B. Staging-Line Sync: synchronize >=2 uncoordinated FOCUSED_PUSH squads to strike the same second
        EnemySquad firstPush = null;
        EnemySquad secondPush = null;
        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            if(sq.coordMode != CoordMode.NONE || sq.state != SquadState.FOCUSED_PUSH
                || sq.committingCoreRush || sq.archetype == TacticalArchetype.FIELD_REPAIR) continue;
            float dx = sq.targetX - sq.centroidX;
            float dy = sq.targetY - sq.centroidY;
            if(dx * dx + dy * dy < 260f * 260f) continue;
            if(firstPush == null){
                firstPush = sq;
            }else{
                secondPush = sq;
                break;
            }
        }
        if(firstPush != null && secondPush != null){
            int groupId = nextCoordGroupId++;
            float syncCap = TacticalDoctrinePolicy.computeStagingSyncMaxWaitSec(mapIntensity, activeDoctrine);
            setupStagingSyncMember(firstPush, groupId, syncCap);
            setupStagingSyncMember(secondPush, groupId, syncCap);
        }
    }

    private void setupStagingSyncMember(EnemySquad sq, int groupId, float syncCapSec){
        grid.findSafeStagingPoint(
            sq.domain, sq.centroidX, sq.centroidY, sq.targetX, sq.targetY,
            TacticalDoctrinePolicy.STAGING_STANDOFF_WORLD, scratchStagingXY
        );
        sq.coordMode = CoordMode.STAGING_SYNC;
        sq.coordGroupId = groupId;
        sq.stagingX = scratchStagingXY[0];
        sq.stagingY = scratchStagingXY[1];
        sq.holdElapsedSec = 0f;
        sq.holdMaxSec = syncCapSec;
        sq.holdStartPower = Math.max(1f, sq.currentCombatPower);
        sq.arrivedAtStaging = false;
        sq.pathDirty = true;
    }

    private boolean hasActiveCoordPartner(int groupId, int selfSquadId){
        if(groupId <= 0) return false;
        for(int i = 0; i < squads.size; i++){
            EnemySquad other = squads.get(i);
            if(other.id != selfSquadId && other.coordGroupId == groupId && other.coordMode != CoordMode.NONE){
                return true;
            }
        }
        return false;
    }

    private boolean areAllSyncPartnersArrived(int groupId){
        if(groupId <= 0) return true;
        int count = 0;
        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            if(sq.coordMode == CoordMode.STAGING_SYNC && sq.coordGroupId == groupId){
                count++;
                if(!sq.arrivedAtStaging) return false;
            }
        }
        return count >= 2;
    }

    private void releaseCoordinationGroup(int groupId){
        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            if(sq.coordGroupId == groupId){
                sq.clearCoordination();
                sq.pathDirty = true;
            }
        }
    }

    /**
     * Picks the best player core for {@code sq} using dual-domain blind-spot scoring (air vs ground)
     * plus hot-breach convergence bonuses.
     */
    private int pickBestHostileCoreIndexForSquad(EnemySquad sq, boolean preferSecondary){
        if(hostileCoreCount <= 0) return -1;
        if(hostileCoreCount == 1) return 0;

        if(sq.domain != TacticalDomain.AIR && sq.isUnreachableStalled()){
            sq.targetCoreFallbackIndex = (sq.targetCoreFallbackIndex + 1) % hostileCoreCount;
            sq.stalledSec = 0f;
        }
        if(sq.targetCoreFallbackIndex > 0){
            return sq.targetCoreFallbackIndex % hostileCoreCount;
        }

        int bestIdx = 0;
        float bestScore = Float.NEGATIVE_INFINITY;
        for(int i = 0; i < hostileCoreCount; i++){
            HostileCoreRecord hc = hostileCores[i];
            int cx = grid.worldToCellX(hc.x);
            int cy = grid.worldToCellY(hc.y);
            float ownThreat = sq.domain.usesAirThreat ? hc.airAreaThreat : hc.groundAreaThreat;
            float oppThreat = sq.domain.usesAirThreat ? hc.groundAreaThreat : hc.airAreaThreat;
            float cas = grid.getEffectiveCasualty(cx, cy, sq.domain);
            float dx = hc.x - sq.centroidX;
            float dy = hc.y - sq.centroidY;
            float dist = (float)Math.sqrt(dx * dx + dy * dy);
            boolean hotBreach = grid.hasNearbyHotBreach(sq.domain, hc.x, hc.y, 280f);

            float score = TacticalStrategyPolicy.scorePlayerCoreVulnerabilityDualDomain(
                hc.strategicValue, ownThreat, oppThreat, cas, dist, hotBreach
            );
            if(hc.healthRatio < 0.50f){
                score *= 1.35f;
            }
            if(preferSecondary && i == 0 && !hotBreach && hc.healthRatio > 0.45f){
                score *= 0.65f;
            }
            if(score > bestScore){
                bestScore = score;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    /** Assigns DECAPITATE squads to exploit nearby hot breaches or dive the dual-domain softest player core. */
    private void assignDecapitateTarget(EnemySquad sq){
        float breachRadius = 640f * activeDoctrine.breachExploitRadiusMult;
        TacticalFieldGrid.HotBreach breach = grid.findBestHotBreach(sq.domain, sq.centroidX, sq.centroidY, breachRadius);
        if(breach != null && hostileCoreCount > 0){
            int nearCore = findNearestHostileCore(breach.worldX, breach.worldY);
            if(nearCore >= 0){
                HostileCoreRecord hc = hostileCores[nearCore];
                float dx = sq.centroidX - breach.worldX;
                float dy = sq.centroidY - breach.worldY;
                float bDistSq = dx * dx + dy * dy;
                float cdx = hc.x - sq.centroidX;
                float cdy = hc.y - sq.centroidY;
                float sCoreDistSq = cdx * cdx + cdy * cdy;
                float bcdx = hc.x - breach.worldX;
                float bcdy = hc.y - breach.worldY;
                float bCoreDistSq = bcdx * bcdx + bcdy * bcdy;
                // Funnel through breach ONLY when the breach actually lies closer to the core than we do
                if(bDistSq > 130f * 130f && bDistSq < 540f * 540f
                    && bDistSq < sCoreDistSq && bCoreDistSq < sCoreDistSq){
                    sq.transitionState(SquadState.FOCUSED_PUSH, breach.worldX, breach.worldY);
                    return;
                }
                sq.transitionState(SquadState.FOCUSED_PUSH, hc.x, hc.y);
                return;
            }
        }
        int pickIdx = pickBestHostileCoreIndexForSquad(sq, false);
        if(pickIdx >= 0){
            sq.transitionState(SquadState.FOCUSED_PUSH, hostileCores[pickIdx].x, hostileCores[pickIdx].y);
        }else{
            assignFlankRaidTarget(sq);
        }
    }

    private void assignFocusedPushTarget(EnemySquad sq, @Nullable EnemySquad vanguard){
        float tx, ty;
        int pickIdx = pickBestHostileCoreIndexForSquad(sq, false);
        if(pickIdx >= 0){
            tx = hostileCores[pickIdx].x;
            ty = hostileCores[pickIdx].y;
        }else if(grid.findBestWeakpointCell(sq.domain, sq.getActiveThreatWeight(), sq.getActiveCasualtyWeight(), scratchCell) > 0f){
            tx = grid.cellToWorldX(scratchCell[0]);
            ty = grid.cellToWorldY(scratchCell[1]);
        }else{
            tx = world.unitWidth() * 0.5f;
            ty = world.unitHeight() * 0.5f;
        }

        if(sq.role == SquadRole.ARTILLERY && vanguard != null && vanguard.id != sq.id){
            sq.pairedVanguardSquadId = vanguard.id;
        }else{
            sq.pairedVanguardSquadId = -1;
        }
        sq.transitionState(SquadState.FOCUSED_PUSH, tx, ty);
    }

    private void assignFlankRaidTarget(EnemySquad sq){
        float tx, ty;
        // Under ECONOMIC_RAID or active counter-strike window, strongly prefer exposed backline economy hubs first
        if(hasSecondaryBacklineTarget
            && (activeDoctrine == TheaterDoctrine.ECONOMIC_RAID || counterStrikeWindowActive || hostileCoreCount <= 1)){
            tx = secondaryBacklineX;
            ty = secondaryBacklineY;
        }else if(hostileCoreCount >= 2){
            int pickIdx = pickBestHostileCoreIndexForSquad(sq, true);
            tx = hostileCores[pickIdx].x;
            ty = hostileCores[pickIdx].y;
        }else if(hasSecondaryBacklineTarget){
            tx = secondaryBacklineX;
            ty = secondaryBacklineY;
        }else if(grid.findBestWeakpointCell(sq.domain, sq.getActiveThreatWeight(), sq.getActiveCasualtyWeight(), scratchCell) > 0f){
            tx = grid.cellToWorldX(scratchCell[0]);
            ty = grid.cellToWorldY(scratchCell[1]);
        }else if(hostileCoreCount == 1){
            tx = hostileCores[0].x;
            ty = hostileCores[0].y;
        }else{
            tx = world.unitWidth() * 0.5f;
            ty = world.unitHeight() * 0.5f;
        }
        sq.transitionState(SquadState.FLANK_RAID, tx, ty);
    }

    private void assignSurvivorHuntTarget(EnemySquad sq){
        float bestScore = -1f;
        int bestBucket = -1;
        for(int b = 0; b < 3; b++){
            SurvivorCluster cl = survivorClusters[b];
            if(cl.count <= 0) continue;
            float match = TacticalStrategyPolicy.scoreCounterDomainMatch(
                sq.canHitAir, sq.canHitGround, sq.domain, cl.domain
            );
            if(match < 0f) continue;
            float dx = cl.sampleX - sq.centroidX;
            float dy = cl.sampleY - sq.centroidY;
            float dist = (float)Math.sqrt(dx * dx + dy * dy);
            float score = match * 100f + cl.count * 2f - dist * 0.04f;
            if(score > bestScore){
                bestScore = score;
                bestBucket = b;
            }
        }

        if(bestBucket >= 0){
            SurvivorCluster chosen = survivorClusters[bestBucket];
            sq.transitionState(SquadState.HUNT_SURVIVORS, chosen.sampleX, chosen.sampleY);
        }else if(grid.findBestWeakpointCell(sq.domain, 0.1f, 0.1f, scratchCell) > 0f){
            sq.transitionState(
                SquadState.HUNT_SURVIVORS,
                grid.cellToWorldX(scratchCell[0]),
                grid.cellToWorldY(scratchCell[1])
            );
        }
    }

    private void updateSafeRetreatPoint(EnemySquad sq){
        // Prefer a safe nearby FIELD_REPAIR triage station if one is closer than our own core
        float bestDistSq = Float.MAX_VALUE;
        boolean foundTriage = false;
        float triageX = sq.rallyX;
        float triageY = sq.rallyY;

        int coreIdx = findNearestOwnCore(sq.centroidX, sq.centroidY);
        if(coreIdx >= 0){
            OwnCoreRecord core = ownCores[coreIdx];
            sq.stagingCoreX = core.x;
            sq.stagingCoreY = core.y;
            resolveDomainSafeAnchor(sq.domain, core.frontlineX, core.frontlineY, sq.rallyX, sq.rallyY, scratchAnchorXY);
            sq.rallyX = scratchAnchorXY[0];
            sq.rallyY = scratchAnchorXY[1];
            float cdx = sq.rallyX - sq.centroidX;
            float cdy = sq.rallyY - sq.centroidY;
            bestDistSq = cdx * cdx + cdy * cdy;
        }

        for(int i = 0; i < squads.size; i++){
            EnemySquad rep = squads.get(i);
            if(rep == sq || rep.archetype != TacticalArchetype.FIELD_REPAIR || rep.members.size == 0) continue;
            int rcx = grid.worldToCellX(rep.centroidX);
            int rcy = grid.worldToCellY(rep.centroidY);
            if(!grid.canPass(sq.domain, rcx, rcy)) continue;
            if(grid.getThreatForDomain(sq.domain, rcx, rcy) > 35f) continue;
            float dx = rep.centroidX - sq.centroidX;
            float dy = rep.centroidY - sq.centroidY;
            float dSq = dx * dx + dy * dy;
            if(dSq < bestDistSq * 0.72f){
                bestDistSq = dSq;
                triageX = rep.centroidX;
                triageY = rep.centroidY;
                foundTriage = true;
            }
        }
        if(foundTriage){
            sq.rallyX = triageX;
            sq.rallyY = triageY;
        }
    }

    /**
     * Resolves a desired macro rally/defense/retreat/intercept coordinate onto the nearest coarse cell
     * passable by {@code domain}, preventing NAVAL squads from ever receiving inland dry-land goals
     * and keeping GROUND squads off deep water or natural cliffs.
     */
    private void resolveDomainSafeAnchor(
        TacticalDomain domain,
        float desiredX,
        float desiredY,
        float fallbackX,
        float fallbackY,
        float[] outXY
    ){
        if(domain == TacticalDomain.AIR || !grid.hasCommittedSnapshot()){
            outXY[0] = desiredX;
            outXY[1] = desiredY;
            return;
        }
        if(grid.findNearestPassableCell(domain, desiredX, desiredY, 12, scratchCell)){
            outXY[0] = grid.cellToWorldX(scratchCell[0]);
            outXY[1] = grid.cellToWorldY(scratchCell[1]);
        }else{
            outXY[0] = fallbackX;
            outXY[1] = fallbackY;
        }
    }

    private int findNearestHostileCore(float x, float y){
        int best = -1;
        float bestDistSq = Float.MAX_VALUE;
        for(int i = 0; i < hostileCoreCount; i++){
            float dx = hostileCores[i].x - x;
            float dy = hostileCores[i].y - y;
            float dSq = dx * dx + dy * dy;
            if(dSq < bestDistSq){
                bestDistSq = dSq;
                best = i;
            }
        }
        return best;
    }

    private boolean isFinishingPlayerCore(EnemySquad sq){
        for(int i = 0; i < hostileCoreCount; i++){
            HostileCoreRecord hc = hostileCores[i];
            if(hc.healthRatio > 0.45f) continue;
            float dx = hc.x - sq.centroidX;
            float dy = hc.y - sq.centroidY;
            if(dx * dx + dy * dy <= 220f * 220f){
                return true;
            }
        }
        return false;
    }

    private int findNearestOwnCore(float x, float y){
        int best = -1;
        float bestDistSq = Float.MAX_VALUE;
        for(int i = 0; i < ownCoreCount; i++){
            float dx = ownCores[i].x - x;
            float dy = ownCores[i].y - y;
            float dSq = dx * dx + dy * dy;
            if(dSq < bestDistSq){
                bestDistSq = dSq;
                best = i;
            }
        }
        return best;
    }

    private @Nullable EnemySquad findNearestCompatibleFallbackSquad(
        TacticalDomain domain, boolean isSupport, float x, float y
    ){
        EnemySquad best = null;
        float bestDistSq = Float.MAX_VALUE;
        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            if(sq.domain != domain) continue;
            if(!isSupport && sq.archetype == TacticalArchetype.FIELD_REPAIR) continue;
            float dx = sq.centroidX - x;
            float dy = sq.centroidY - y;
            float dSq = dx * dx + dy * dy;
            if(dSq < bestDistSq){
                bestDistSq = dSq;
                best = sq;
            }
        }
        // Never fold a unit into an incompatible domain squad (e.g., naval boat into ground squad);
        // returning null keeps it on its safe native controller until a matching-domain squad opens up.
        return best;
    }

    private static int defenseSeverityRank(DefenseResponse r){
        switch(r){
            case ALL_HANDS_DEFEND: return 3;
            case PROPORTIONAL_DEFENSE: return 2;
            case LOCAL_GARRISON_BASE_TRADE: return 1;
            default: return 0;
        }
    }
}
