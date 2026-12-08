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
    private final float[] scratchStagingXY = new float[2];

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

        // 5. Draft unassigned whitelisted units into role/domain/tier-compatible local squads
        draftUnassignedUnits(ownData);

        // 6. Merge small compatible RALLY/RETREAT squads staged near the same core
        mergeCompatibleSquads();

        // 7. Assign macro states & objectives (6-state FSM + M4 doctrine/forensics)
        assignSquadMissions(topThreatenedOwnIdx);

        // 7.5. M4 progressive multi-squad coordination (feint + staging-line sync) & breach commitment
        orchestrateMultiSquadCoordination(dtSec, topThreatenedOwnIdx);

        // 8. Submit staggered path requests into Layer 2's 1-A*-per-frame queue (with M4 bait/breach weights)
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
            int cx = grid.worldToCellX(hc.x);
            int cy = grid.worldToCellY(hc.y);
            sumGroundThreat += hc.areaThreat;
            sumAirThreat += grid.sampleAreaThreat(TacticalDomain.AIR, cx, cy, 3);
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
            Groups.unit.each(u -> {
                if(u == null || u.dead || u.team == aiTeam || u.team == Team.derelict) return;
                if(u.controller() instanceof MissileAI) return;
                TacticalDomain d = TacticalUnitProfile.classifyDomain(u.type);
                int bucket = (d == TacticalDomain.AIR) ? 0 : (d == TacticalDomain.NAVAL ? 1 : 2);
                SurvivorCluster cl = survivorClusters[bucket];
                if(cl.count == 0){
                    cl.sampleX = u.x;
                    cl.sampleY = u.y;
                }
                cl.count++;
                totalHostileSurvivors++;
            });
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
        rec.areaThreat = grid.sampleAreaThreat(TacticalDomain.GROUND, cx, cy, 3);
        float cas = grid.getCasualty(cx, cy);
        float dx = x - refX;
        float dy = y - refY;
        float dist = (float)Math.sqrt(dx * dx + dy * dy);
        rec.vulnerabilityScore = TacticalStrategyPolicy.scorePlayerCoreVulnerability(
            strategicValue, rec.areaThreat, cas, dist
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

            // Try matching an existing RALLY squad near this unit's local staging zone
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
                        rallyX = core.x;
                        rallyY = core.y;
                    }
                }

                chosen = new EnemySquad(
                    nextSquadId++, role, p.domain, bracket, stageX, stageY, rallyX, rallyY
                );
                squads.add(chosen);
            }else if(chosen == null && squads.size > 0){
                // At MAX_SQUADS cap: fold into nearest same-domain squad
                chosen = findNearestCompatibleFallbackSquad(p.domain, u.x, u.y);
            }

            if(chosen != null){
                chosen.addMember(u, ai);
            }
        }
    }

    /** Merges small compatible RALLY squads near the same staging core to avoid fragmentation. */
    private void mergeCompatibleSquads(){
        boolean slowPace = state.rules.slowCombatPace;
        for(int i = squads.size - 1; i >= 0; i--){
            EnemySquad donor = squads.get(i);
            if(donor.state != SquadState.RALLY || donor.members.size == 0) continue;

            TacticalStrategyPolicy.computeSquadBudget(
                mapIntensity, donor.tierBracket, slowPace, playerCorelessHuntActive, scratchBudget
            );
            TacticalDoctrinePolicy.applyDoctrineToBudget(
                activeDoctrine, donor.role, playerCorelessHuntActive, scratchBudget
            );
            if(donor.members.size >= scratchBudget.minUnits) continue;

            for(int j = 0; j < i; j++){
                EnemySquad host = squads.get(j);
                if(host.state != SquadState.RALLY) continue;
                if(host.role != donor.role || host.domain != donor.domain || host.tierBracket != donor.tierBracket){
                    continue;
                }
                if(host.members.size + donor.members.size > scratchBudget.maxUnits) continue;

                float dx = host.stagingCoreX - donor.stagingCoreX;
                float dy = host.stagingCoreY - donor.stagingCoreY;
                if(dx * dx + dy * dy <= 280f * 280f){
                    host.absorbMembersFrom(donor);
                    donor.disband(pathSolver);
                    squads.remove(i);
                    break;
                }
            }
        }
    }

    /** Executes the 6-state macro state machine across all active squads. */
    private void assignSquadMissions(int topThreatenedOwnIdx){
        boolean slowPace = state.rules.slowCombatPace;
        theaterPosture = SquadState.RALLY;

        // First: handle threatened own core defense mobilization (importance-driven)
        int defendingSquadCount = 0;
        if(topThreatenedOwnIdx >= 0){
            OwnCoreRecord threatened = ownCores[topThreatenedOwnIdx];
            DefenseResponse resp = threatened.response;

            if(resp == DefenseResponse.ALL_HANDS_DEFEND){
                theaterPosture = SquadState.DEFEND_BASE;
                for(int i = 0; i < squads.size; i++){
                    EnemySquad sq = squads.get(i);
                    if(isFinishingPlayerCore(sq)) continue;
                    sq.assignedCoreSlot = topThreatenedOwnIdx;
                    sq.stagingCoreX = threatened.x;
                    sq.stagingCoreY = threatened.y;
                    sq.transitionState(SquadState.DEFEND_BASE, threatened.frontlineX, threatened.frontlineY);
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
                        if(isFinishingPlayerCore(sq)) continue;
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
                            sq.transitionState(SquadState.DEFEND_BASE, threatened.frontlineX, threatened.frontlineY);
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
                        sq.transitionState(SquadState.DEFEND_BASE, threatened.frontlineX, threatened.frontlineY);
                        defendingSquadCount++;
                        break;
                    }
                }
            }
        }

        // Release squads that were defending a core that is no longer under credible threat
        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            if(sq.state == SquadState.DEFEND_BASE){
                boolean stillNeeded = (topThreatenedOwnIdx >= 0 && sq.assignedCoreSlot == topThreatenedOwnIdx
                    && ownCores[topThreatenedOwnIdx].response != DefenseResponse.NONE);
                if(!stillNeeded){
                    sq.assignedCoreSlot = -1;
                    sq.transitionState(SquadState.RALLY, sq.rallyX, sq.rallyY);
                }
            }
        }

        // Identify an active ASSAULT vanguard for ARTILLERY pairing
        EnemySquad primaryVanguard = null;
        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            if(sq.role == SquadRole.ASSAULT && sq.state == SquadState.FOCUSED_PUSH){
                if(primaryVanguard == null || sq.currentCombatPower > primaryVanguard.currentCombatPower){
                    primaryVanguard = sq;
                }
            }
        }

        // Second: drive RALLY, RETREAT, HUNT_SURVIVORS, FOCUSED_PUSH, and FLANK_RAID
        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            if(sq.state == SquadState.DEFEND_BASE) continue;

            TacticalStrategyPolicy.computeSquadBudget(
                mapIntensity, sq.tierBracket, slowPace, playerCorelessHuntActive, scratchBudget
            );
            TacticalDoctrinePolicy.applyDoctrineToBudget(
                activeDoctrine, sq.role, playerCorelessHuntActive, scratchBudget
            );

            // Handle retreating squads returning to safe core
            if(sq.state == SquadState.RETREAT){
                float rdx = sq.rallyX - sq.centroidX;
                float rdy = sq.rallyY - sq.centroidY;
                if(rdx * rdx + rdy * rdy <= 140f * 140f || sq.stalledSec >= 8f){
                    sq.transitionState(SquadState.RALLY, sq.rallyX, sq.rallyY);
                }
                continue;
            }

            // Check doctrine-aware tactical loss stop on active offensive squads (45% normal, 68% ALL_IN)
            if(TacticalDoctrinePolicy.shouldSquadRetreatWithDoctrine(
                activeDoctrine, sq.state, sq.currentCombatPower, sq.peakCombatPower, sq.stalledSec, isFinishingPlayerCore(sq)
            )){
                forensics.recordSetback(sq.role);
                updateSafeRetreatPoint(sq);
                sq.transitionState(SquadState.RETREAT, sq.rallyX, sq.rallyY);
                continue;
            }

            // Check RALLY launch readiness (power/count ready OR anti-turtle timer expired)
            if(sq.state == SquadState.RALLY){
                boolean ready = sq.currentCombatPower >= scratchBudget.minPower
                    || sq.members.size >= scratchBudget.minUnits
                    || sq.rallyElapsedSec >= scratchBudget.maxRallySeconds;

                // After-action AA counterplay: if AA repeatedly shredded air raids, briefly hold solo
                // AIR_RAIDER until a ground vanguard is pushing (capped by anti-turtle timer)
                if(ready && sq.role == SquadRole.AIR_RAIDER && !playerCorelessHuntActive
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

            // Normal multi-core offense: main force pushes weakest core, raiders harass secondary cores/backline
            if(sq.role == SquadRole.AIR_RAIDER || sq.role == SquadRole.INFILTRATOR){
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
     * Orchestrates M4 progressive multi-squad timing coordination (mid/late-game Feint + Main Blow
     * and Staging-Line Synchronized Assault) plus ASSAULT/ARTILLERY breach commitment locking.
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
            boolean offensive = (sq.state == SquadState.FOCUSED_PUSH || sq.state == SquadState.FLANK_RAID);
            if(!offensive){
                sq.clearCoordination();
                sq.breachCommitmentLocked = false;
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

                if(TacticalDoctrinePolicy.shouldReleaseHoldEarly(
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

        // 2. Assign new progressive mid/late-game coordination pairs (never stalls early maps)
        if(playerCorelessHuntActive || ownCrisis || anyPlayerCoreLowHp) return;
        if(!TacticalDoctrinePolicy.shouldEnableMultiSquadCoordination(mapIntensity, activeDoctrine, offensiveReadyCount)){
            return;
        }

        // 2A. Feint + Main Blow: pair an uncoordinated FLANK_RAID with a distant FOCUSED_PUSH
        EnemySquad feintRaider = null;
        EnemySquad mainHoldCandidate = null;
        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            if(sq.coordMode != CoordMode.NONE) continue;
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
            if(sq.coordMode != CoordMode.NONE || sq.state != SquadState.FOCUSED_PUSH) continue;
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

    private void assignFocusedPushTarget(EnemySquad sq, @Nullable EnemySquad vanguard){
        float tx, ty;
        if(hostileCoreCount > 0){
            // Cycle to next player core if a non-air squad stalled on an unreachable island/cliff core
            if(hostileCoreCount >= 2 && sq.domain != TacticalDomain.AIR && sq.isUnreachableStalled()){
                sq.targetCoreFallbackIndex = (sq.targetCoreFallbackIndex + 1) % hostileCoreCount;
                sq.stalledSec = 0f;
            }
            int pickIdx = sq.targetCoreFallbackIndex % hostileCoreCount;
            tx = hostileCores[pickIdx].x;
            ty = hostileCores[pickIdx].y;
        }else if(grid.findBestWeakpointCell(sq.domain, sq.role.threatWeight, sq.role.casualtyWeight, scratchCell) > 0f){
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
        // Multi-core split: harass secondary player core (index 1+) or exposed backline power/launch infrastructure
        if(hostileCoreCount >= 2){
            if(sq.domain != TacticalDomain.AIR && sq.isUnreachableStalled()){
                sq.targetCoreFallbackIndex = (sq.targetCoreFallbackIndex + 1) % hostileCoreCount;
                sq.stalledSec = 0f;
            }
            int pickIdx = (1 + (sq.id % (hostileCoreCount - 1)) + sq.targetCoreFallbackIndex) % hostileCoreCount;
            tx = hostileCores[pickIdx].x;
            ty = hostileCores[pickIdx].y;
        }else if(hasSecondaryBacklineTarget){
            tx = secondaryBacklineX;
            ty = secondaryBacklineY;
        }else if(grid.findBestWeakpointCell(sq.domain, sq.role.threatWeight, sq.role.casualtyWeight, scratchCell) > 0f){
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
        int coreIdx = findNearestOwnCore(sq.centroidX, sq.centroidY);
        if(coreIdx >= 0){
            OwnCoreRecord core = ownCores[coreIdx];
            sq.stagingCoreX = core.x;
            sq.stagingCoreY = core.y;
            sq.rallyX = core.frontlineX;
            sq.rallyY = core.frontlineY;
        }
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

    private @Nullable EnemySquad findNearestCompatibleFallbackSquad(TacticalDomain domain, float x, float y){
        EnemySquad best = null;
        float bestDistSq = Float.MAX_VALUE;
        for(int i = 0; i < squads.size; i++){
            EnemySquad sq = squads.get(i);
            if(sq.domain != domain) continue;
            float dx = sq.centroidX - x;
            float dy = sq.centroidY - y;
            float dSq = dx * dx + dy * dy;
            if(dSq < bestDistSq){
                bestDistSq = dSq;
                best = sq;
            }
        }
        return best != null ? best : (squads.size > 0 ? squads.first() : null);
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
