package mindustry.game.strategy.core;

import java.util.*;

/**
 * Pure-Java isolated shadow-engine runner for offloading {@link StrategySimulationEngine#step(float)}
 * onto a Render-Overlap background worker thread without sharing any mutable maps, lists, or
 * {@link SectorStrategyProfile} instances with the main thread.
 *
 * <p>Because UI dialogs ({@code PlanetDialog}) and power queries ({@code SectorPowerGridManager})
 * read the live engine's {@code sectors} map during {@code UI.update()} while Render-Overlap is active,
 * this solver snapshots all inputs into a private shadow {@link StrategySimulationEngine}, steps it
 * off-thread, and commits solved storage/rates/shipments/dispatches back into the live engine on the
 * main thread strictly after {@code awaitOverlapWave()}.
 *
 * <p>Strictly compatible with Android minSdk = 21 (no API 24+ collection or concurrency helpers).
 */
public final class StrategyAsyncSolver{
    private StrategySimulationEngine shadowEngine;
    private LogisticsPolicy cachedPolicy;
    private final HashMap<Integer, SectorStrategyProfile> profilePool = new HashMap<Integer, SectorStrategyProfile>();

    private float stagedDtSeconds = 0f;
    private boolean staged = false;
    private volatile boolean completed = false;

    /**
     * Main-thread stage step: deep-copies {@code liveEngine} into the isolated shadow engine.
     * Reuses pooled {@link SectorStrategyProfile} and {@link ProductionNode} instances per sectorId
     * to minimize allocations across 1-second ticks.
     */
    public boolean prepareAsyncStep(StrategySimulationEngine liveEngine, float dtSeconds){
        if(liveEngine == null || staged) return false;
        if(Float.isNaN(dtSeconds) || Float.isInfinite(dtSeconds) || dtSeconds <= 0f) return false;
        // Never run arbitrary mod StrategicAIController callbacks off the main thread.
        if(liveEngine.getAIController() != null) return false;

        LogisticsPolicy policy = liveEngine.getPolicy();
        if(shadowEngine == null || cachedPolicy != policy){
            shadowEngine = new StrategySimulationEngine(policy);
            cachedPolicy = policy;
        }

        // Sync engine configuration and solver tuning
        shadowEngine.setAIController(null);
        shadowEngine.maxRealtimeSubSteps = liveEngine.maxRealtimeSubSteps;
        shadowEngine.minRealtimeSubStep = liveEngine.minRealtimeSubStep;
        shadowEngine.maxBatchSubSteps = liveEngine.maxBatchSubSteps;
        shadowEngine.setElapsedSeconds(liveEngine.getElapsedSeconds());

        PlanetNetworkSolver liveSolver = liveEngine.getSolver();
        PlanetNetworkSolver shadowSolver = shadowEngine.getSolver();
        shadowSolver.maxGlobalIterations = liveSolver.maxGlobalIterations;
        shadowSolver.maxLocalIterations = liveSolver.maxLocalIterations;
        shadowSolver.convergenceEpsilon = liveSolver.convergenceEpsilon;

        // Deep-copy sectors using pooled shadow profiles
        shadowEngine.sectors.clear();
        for(Map.Entry<Integer, SectorStrategyProfile> entry : liveEngine.sectors.entrySet()){
            Integer id = entry.getKey();
            SectorStrategyProfile liveProfile = entry.getValue();
            if(id == null || liveProfile == null) continue;

            SectorStrategyProfile shadowProfile = profilePool.get(id);
            if(shadowProfile == null){
                shadowProfile = new SectorStrategyProfile(liveProfile.sectorId);
                profilePool.put(id, shadowProfile);
            }
            copyProfileInputs(liveProfile, shadowProfile);
            shadowEngine.sectors.put(id, shadowProfile);
        }

        // Prune stale pooled profiles from abandoned sectors to prevent unbounded growth.
        if(profilePool.size() > liveEngine.sectors.size() + 64){
            Iterator<Map.Entry<Integer, SectorStrategyProfile>> pit = profilePool.entrySet().iterator();
            while(pit.hasNext()){
                if(!liveEngine.sectors.containsKey(pit.next().getKey())){
                    pit.remove();
                }
            }
        }

        // Deep-copy routes in exact index order
        shadowEngine.routes.clear();
        for(int i = 0, n = liveEngine.routes.size(); i < n; i++){
            LogisticsRoute lr = liveEngine.routes.get(i);
            if(lr == null) continue;
            shadowEngine.routes.add(copyRoute(lr));
        }

        // Deep-copy in-transit shipments
        shadowEngine.inTransitShipments.clear();
        for(int i = 0, n = liveEngine.inTransitShipments.size(); i < n; i++){
            LogisticsRoute.InTransitShipment s = liveEngine.inTransitShipments.get(i);
            if(s == null) continue;
            shadowEngine.inTransitShipments.add(new LogisticsRoute.InTransitShipment(
                s.fromSectorId, s.toSectorId, s.itemName, s.amount, s.remainingSeconds
            ));
        }

        // Deep-copy troop dispatches
        shadowEngine.activeDispatches.clear();
        for(int i = 0, n = liveEngine.activeDispatches.size(); i < n; i++){
            TroopDispatchOrder o = liveEngine.activeDispatches.get(i);
            if(o == null) continue;
            shadowEngine.activeDispatches.add(copyDispatchOrder(o));
        }
        shadowEngine.arrivedDispatches.clear();
        for(int i = 0, n = liveEngine.arrivedDispatches.size(); i < n; i++){
            TroopDispatchOrder o = liveEngine.arrivedDispatches.get(i);
            if(o == null) continue;
            shadowEngine.arrivedDispatches.add(copyDispatchOrder(o));
        }

        stagedDtSeconds = dtSeconds;
        completed = false;
        staged = true;
        return true;
    }

    /**
     * Background worker step: executes {@link StrategySimulationEngine#step(float)} exclusively on
     * the isolated shadow engine. Touches zero Arc/Mindustry or live engine state.
     */
    public void runAsyncStep(){
        if(!staged || shadowEngine == null) return;
        shadowEngine.step(stagedDtSeconds);
        completed = true;
    }

    /**
     * Main-thread commit step called strictly after {@code awaitOverlapWave()}.
     * Copies solved storage, rates, efficiencies, routes, shipments, and dispatches back into
     * {@code liveEngine}. If the worker failed or was aborted before completing, runs a lossless
     * synchronous fallback on {@code liveEngine} so no 1-second settlement tick is ever lost.
     *
     * @return {@code true} if a staged solve was committed (either async result or sync fallback).
     */
    public boolean commitAsyncStep(StrategySimulationEngine liveEngine){
        if(!staged) return false;

        boolean ok = completed;
        float dt = stagedDtSeconds;
        staged = false;
        completed = false;
        stagedDtSeconds = 0f;

        if(liveEngine == null) return false;

        if(!ok || shadowEngine == null){
            // Worker threw or was aborted before completion: execute lossless synchronous fallback.
            liveEngine.step(dt);
            return true;
        }

        liveEngine.setElapsedSeconds(shadowEngine.getElapsedSeconds());

        // Copy solved profile outputs & updated storage back into liveEngine
        for(Map.Entry<Integer, SectorStrategyProfile> entry : shadowEngine.sectors.entrySet()){
            SectorStrategyProfile shadowProfile = entry.getValue();
            SectorStrategyProfile liveProfile = liveEngine.sectors.get(entry.getKey());
            if(shadowProfile == null || liveProfile == null) continue;
            copyProfileSolvedState(shadowProfile, liveProfile);
        }

        // Copy solved route flow readouts back in matching order
        int routeCount = Math.min(liveEngine.routes.size(), shadowEngine.routes.size());
        for(int i = 0; i < routeCount; i++){
            LogisticsRoute liveRoute = liveEngine.routes.get(i);
            LogisticsRoute shadowRoute = shadowEngine.routes.get(i);
            if(liveRoute == null || shadowRoute == null) continue;
            if(liveRoute.fromSectorId == shadowRoute.fromSectorId
                && liveRoute.toSectorId == shadowRoute.toSectorId
                && sameString(liveRoute.itemName, shadowRoute.itemName)){
                liveRoute.lastFlowPerSec = shadowRoute.lastFlowPerSec;
                copyFloatMap(shadowRoute.lastItemFlows, liveRoute.lastItemFlows);
            }
        }

        // Copy updated in-transit shipments
        liveEngine.inTransitShipments.clear();
        for(int i = 0, n = shadowEngine.inTransitShipments.size(); i < n; i++){
            LogisticsRoute.InTransitShipment s = shadowEngine.inTransitShipments.get(i);
            if(s == null) continue;
            liveEngine.inTransitShipments.add(new LogisticsRoute.InTransitShipment(
                s.fromSectorId, s.toSectorId, s.itemName, s.amount, s.remainingSeconds
            ));
        }

        // Copy updated troop dispatches
        liveEngine.activeDispatches.clear();
        for(int i = 0, n = shadowEngine.activeDispatches.size(); i < n; i++){
            TroopDispatchOrder o = shadowEngine.activeDispatches.get(i);
            if(o == null) continue;
            liveEngine.activeDispatches.add(copyDispatchOrder(o));
        }
        liveEngine.arrivedDispatches.clear();
        for(int i = 0, n = shadowEngine.arrivedDispatches.size(); i < n; i++){
            TroopDispatchOrder o = shadowEngine.arrivedDispatches.get(i);
            if(o == null) continue;
            liveEngine.arrivedDispatches.add(copyDispatchOrder(o));
        }

        return true;
    }

    public boolean isStaged(){
        return staged;
    }

    public boolean isCompleted(){
        return completed;
    }

    public void reset(){
        staged = false;
        completed = false;
        stagedDtSeconds = 0f;
        if(shadowEngine != null){
            shadowEngine.sectors.clear();
            shadowEngine.routes.clear();
            shadowEngine.inTransitShipments.clear();
            shadowEngine.activeDispatches.clear();
            shadowEngine.arrivedDispatches.clear();
        }
        profilePool.clear();
    }

    private static void copyProfileInputs(SectorStrategyProfile src, SectorStrategyProfile dst){
        dst.sectorId = src.sectorId;
        dst.hasBase = src.hasBase;
        dst.enemyBase = src.enemyBase;
        dst.underAttack = src.underAttack;
        dst.foregroundActive = src.foregroundActive;
        dst.requireExplicitImportDemand = src.requireExplicitImportDemand;
        dst.storageCapacity = src.storageCapacity;
        dst.defaultDestinationSectorId = src.defaultDestinationSectorId;
        dst.externalPowerSatisfaction = src.externalPowerSatisfaction;

        copyFloatMap(src.storedItems, dst.storedItems);
        copyFloatMap(src.exportCapacities, dst.exportCapacities);
        copyFloatMap(src.importDemands, dst.importDemands);
        copyFloatMap(src.foregroundExportRates, dst.foregroundExportRates);
        copyFloatMap(src.foregroundPendingDelivery, dst.foregroundPendingDelivery);
        copyFloatMap(src.externalExportDemands, dst.externalExportDemands);
        copyFloatMap(src.externalImportRates, dst.externalImportRates);

        dst.adjacentSectorIds.clear();
        for(int i = 0, n = src.adjacentSectorIds.size(); i < n; i++){
            dst.adjacentSectorIds.add(src.adjacentSectorIds.get(i));
        }

        copyIntMap(src.garrisonUnits, dst.garrisonUnits);

        // Reuse existing shadow ProductionNode slots where possible, skipping any null entries cleanly
        int outIndex = 0;
        int srcNodes = src.nodes.size();
        for(int i = 0; i < srcNodes; i++){
            ProductionNode sn = src.nodes.get(i);
            if(sn == null) continue;
            ProductionNode dn;
            if(outIndex < dst.nodes.size()){
                dn = dst.nodes.get(outIndex);
            }else{
                dn = new ProductionNode();
                dst.nodes.add(dn);
            }
            outIndex++;
            dn.blockName = sn.blockName;
            dn.count = sn.count;
            dn.powerProducePerSec = sn.powerProducePerSec;
            dn.powerConsumePerSec = sn.powerConsumePerSec;
            dn.measuredEfficiency = sn.measuredEfficiency;
            dn.stopWhenOutputsFull = sn.stopWhenOutputsFull;
            dn.solvedEfficiency = sn.solvedEfficiency;
            copyFloatMap(sn.inputsPerSec, dn.inputsPerSec);
            copyFloatMap(sn.outputsPerSec, dn.outputsPerSec);
        }
        while(dst.nodes.size() > outIndex){
            dst.nodes.remove(dst.nodes.size() - 1);
        }
    }

    private static void copyProfileSolvedState(SectorStrategyProfile src, SectorStrategyProfile dst){
        copyFloatMap(src.storedItems, dst.storedItems);
        copyFloatMap(src.foregroundPendingDelivery, dst.foregroundPendingDelivery);

        dst.solvedPowerSatisfaction = src.solvedPowerSatisfaction;
        dst.solvedLocalPowerProd = src.solvedLocalPowerProd;
        dst.solvedLocalPowerCons = src.solvedLocalPowerCons;
        dst.bottleneckTag = src.bottleneckTag;

        copyFloatMap(src.solvedNetRates, dst.solvedNetRates);
        copyFloatMap(src.solvedGrossProduction, dst.solvedGrossProduction);
        copyFloatMap(src.solvedExportRates, dst.solvedExportRates);
        copyFloatMap(src.solvedImportRates, dst.solvedImportRates);

        int srcIdx = 0;
        int srcSize = src.nodes.size();
        int dstSize = dst.nodes.size();
        for(int i = 0; i < dstSize && srcIdx < srcSize; i++){
            ProductionNode dn = dst.nodes.get(i);
            if(dn == null) continue;
            ProductionNode sn = src.nodes.get(srcIdx++);
            if(sn != null){
                dn.solvedEfficiency = sn.solvedEfficiency;
            }
        }
    }

    private static boolean sameString(String a, String b){
        return a == null ? b == null : a.equals(b);
    }

    private static LogisticsRoute copyRoute(LogisticsRoute src){
        LogisticsRoute dst = new LogisticsRoute(src.fromSectorId, src.toSectorId, src.itemName, src.maxItemsPerSec);
        dst.transitSeconds = src.transitSeconds;
        dst.priority = src.priority;
        dst.powerCostPerItem = src.powerCostPerItem;
        dst.enabled = src.enabled;
        dst.lastFlowPerSec = src.lastFlowPerSec;
        copyFloatMap(src.lastItemFlows, dst.lastItemFlows);
        return dst;
    }

    private static TroopDispatchOrder copyDispatchOrder(TroopDispatchOrder src){
        TroopDispatchOrder dst = new TroopDispatchOrder(
            src.fromSectorId, src.toSectorId, src.teamId, src.hostile, src.remainingSeconds
        );
        copyIntMap(src.unitCounts, dst.unitCounts);
        return dst;
    }

    private static void copyFloatMap(HashMap<String, Float> src, HashMap<String, Float> dst){
        dst.clear();
        if(src == null || src.isEmpty()) return;
        for(Map.Entry<String, Float> e : src.entrySet()){
            if(e.getKey() != null && e.getValue() != null){
                dst.put(e.getKey(), e.getValue());
            }
        }
    }

    private static void copyIntMap(HashMap<String, Integer> src, HashMap<String, Integer> dst){
        dst.clear();
        if(src == null || src.isEmpty()) return;
        for(Map.Entry<String, Integer> e : src.entrySet()){
            if(e.getKey() != null && e.getValue() != null){
                dst.put(e.getKey(), e.getValue());
            }
        }
    }
}
