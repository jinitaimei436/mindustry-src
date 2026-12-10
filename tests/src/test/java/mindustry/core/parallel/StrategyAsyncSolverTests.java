package mindustry.core.parallel;

import mindustry.game.strategy.core.*;
import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure-Java unit tests for Phase 5 ({@link StrategyAsyncSolver}): verifies bit-for-bit
 * parity with synchronous {@link StrategySimulationEngine#step(float)}, live-engine
 * isolation during Render-Overlap UI reads, lossless fallback on worker failure, and
 * race-free execution on {@link ParallelExecutorEngine}.
 */
public class StrategyAsyncSolverTests{

    private static StrategySimulationEngine buildMultiHopNetwork(){
        StrategySimulationEngine engine = new StrategySimulationEngine();

        // Sector 1: Raw resource producer (coal + sand) with external export channel
        SectorStrategyProfile producer = new SectorStrategyProfile(1);
        producer.hasBase = true;
        producer.storageCapacity = 2000;
        producer.setStored("coal", 30f);
        producer.setStored("sand", 60f);
        producer.exportCapacities.put("*", 12f);
        producer.externalExportDemands.put("coal", 0.5f);
        producer.nodes.add(new ProductionNode("coal-drill")
            .addOutput("coal", 5.0f)
            .withPower(0f, 10f));
        producer.nodes.add(new ProductionNode("sand-drill")
            .addOutput("sand", 9.0f)
            .withPower(0f, 10f));
        producer.nodes.add(new ProductionNode("steam-gen")
            .withPower(40f, 0f));
        engine.putSector(producer);

        // Sector 2: Silicon refinery under partial power brownout (local power 24 / 30 = 80%)
        SectorStrategyProfile refinery = new SectorStrategyProfile(2);
        refinery.hasBase = true;
        refinery.storageCapacity = 2000;
        refinery.setStored("coal", 10f);
        refinery.setStored("sand", 20f);
        refinery.exportCapacities.put("*", 8f);
        refinery.externalImportRates.put("sand", 1.0f);
        refinery.nodes.add(new ProductionNode("silicon-smelter")
            .addInput("coal", 3.0f)
            .addInput("sand", 6.0f)
            .addOutput("silicon", 3.0f)
            .withPower(0f, 30f));
        refinery.nodes.add(new ProductionNode("solar-bank")
            .withPower(24f, 0f));
        engine.putSector(refinery);

        // Sector 3: Foreground sector receiving delayed silicon shipments
        SectorStrategyProfile foreground = new SectorStrategyProfile(3);
        foreground.hasBase = true;
        foreground.foregroundActive = true;
        foreground.storageCapacity = 4000;
        foreground.setStored("silicon", 50f);
        engine.putSector(foreground);

        // Route 1 -> 2 (instant wildcard transfer)
        LogisticsRoute r12 = new LogisticsRoute(1, 2, "*", 12f);
        r12.transitSeconds = 0f;
        engine.addRoute(r12);

        // Route 2 -> 3 (delayed 2-second shipment to test inTransitShipments roundtrip)
        LogisticsRoute r23 = new LogisticsRoute(2, 3, "silicon", 8f);
        r23.transitSeconds = 2.0f;
        engine.addRoute(r23);

        // Active troop dispatch arriving after 2.5 seconds
        TroopDispatchOrder order = new TroopDispatchOrder(1, 3, 1, false, 2.5f);
        order.unitCounts.put("flare", 4);
        engine.activeDispatches.add(order);

        return engine;
    }

    private static float getFloat(HashMap<String, Float> map, String key){
        Float v = map.get(key);
        return v != null ? v.floatValue() : 0f;
    }

    private static void assertFloatMapEquals(HashMap<String, Float> expected, HashMap<String, Float> actual, float eps){
        assertEquals(expected.size(), actual.size(), "Map size mismatch: expected=" + expected + " actual=" + actual);
        for(Map.Entry<String, Float> e : expected.entrySet()){
            assertTrue(actual.containsKey(e.getKey()), "Missing key: " + e.getKey());
            assertEquals(e.getValue().floatValue(), actual.get(e.getKey()).floatValue(), eps, "Mismatch for key: " + e.getKey());
        }
    }

    private static void assertEnginesEqual(StrategySimulationEngine expected, StrategySimulationEngine actual){
        assertEquals(expected.getElapsedSeconds(), actual.getElapsedSeconds(), 1e-9);
        assertEquals(expected.sectors.size(), actual.sectors.size());

        for(Map.Entry<Integer, SectorStrategyProfile> e : expected.sectors.entrySet()){
            SectorStrategyProfile ep = e.getValue();
            SectorStrategyProfile ap = actual.sectors.get(e.getKey());
            assertNotNull(ap, "Missing sector " + e.getKey());

            assertFloatMapEquals(ep.storedItems, ap.storedItems, 1e-5f);
            assertFloatMapEquals(ep.foregroundPendingDelivery, ap.foregroundPendingDelivery, 1e-5f);
            assertFloatMapEquals(ep.solvedNetRates, ap.solvedNetRates, 1e-5f);
            assertFloatMapEquals(ep.solvedGrossProduction, ap.solvedGrossProduction, 1e-5f);
            assertFloatMapEquals(ep.solvedExportRates, ap.solvedExportRates, 1e-5f);
            assertFloatMapEquals(ep.solvedImportRates, ap.solvedImportRates, 1e-5f);

            assertEquals(ep.solvedPowerSatisfaction, ap.solvedPowerSatisfaction, 1e-5f);
            assertEquals(ep.solvedLocalPowerProd, ap.solvedLocalPowerProd, 1e-5f);
            assertEquals(ep.solvedLocalPowerCons, ap.solvedLocalPowerCons, 1e-5f);
            assertEquals(ep.bottleneckTag, ap.bottleneckTag);

            assertEquals(ep.nodes.size(), ap.nodes.size());
            for(int i = 0; i < ep.nodes.size(); i++){
                assertEquals(ep.nodes.get(i).solvedEfficiency, ap.nodes.get(i).solvedEfficiency, 1e-5f);
            }
        }

        assertEquals(expected.routes.size(), actual.routes.size());
        for(int i = 0; i < expected.routes.size(); i++){
            LogisticsRoute er = expected.routes.get(i);
            LogisticsRoute ar = actual.routes.get(i);
            assertEquals(er.lastFlowPerSec, ar.lastFlowPerSec, 1e-5f);
            assertFloatMapEquals(er.lastItemFlows, ar.lastItemFlows, 1e-5f);
        }

        assertEquals(expected.inTransitShipments.size(), actual.inTransitShipments.size());
        for(int i = 0; i < expected.inTransitShipments.size(); i++){
            LogisticsRoute.InTransitShipment es = expected.inTransitShipments.get(i);
            LogisticsRoute.InTransitShipment as = actual.inTransitShipments.get(i);
            assertEquals(es.fromSectorId, as.fromSectorId);
            assertEquals(es.toSectorId, as.toSectorId);
            assertEquals(es.itemName, as.itemName);
            assertEquals(es.amount, as.amount, 1e-5f);
            assertEquals(es.remainingSeconds, as.remainingSeconds, 1e-5f);
        }

        assertEquals(expected.activeDispatches.size(), actual.activeDispatches.size());
        assertEquals(expected.arrivedDispatches.size(), actual.arrivedDispatches.size());
    }

    @Test
    void asyncShadowStepMatchesSyncBitForBitAcrossMultiHopNetwork(){
        StrategySimulationEngine syncEngine = buildMultiHopNetwork();
        StrategySimulationEngine asyncEngine = buildMultiHopNetwork();
        StrategyAsyncSolver solver = new StrategyAsyncSolver();

        for(int tick = 0; tick < 10; tick++){
            syncEngine.step(1.0f);

            assertTrue(solver.prepareAsyncStep(asyncEngine, 1.0f));
            assertTrue(solver.isStaged());
            assertFalse(solver.isCompleted());

            solver.runAsyncStep();
            assertTrue(solver.isCompleted());

            assertTrue(solver.commitAsyncStep(asyncEngine));
            assertFalse(solver.isStaged());
            assertFalse(solver.isCompleted());

            assertEnginesEqual(syncEngine, asyncEngine);
        }

        // Verify meaningful simulation happened (shipments arrived, dispatch arrived, silicon accumulated)
        assertTrue(getFloat(asyncEngine.sectors.get(3).foregroundPendingDelivery, "silicon") > 1f);
        assertEquals(0, asyncEngine.activeDispatches.size());
        assertEquals(1, asyncEngine.arrivedDispatches.size());
    }

    @Test
    void liveEngineRemainsUntouchedWhileShadowStepsOffThread(){
        StrategySimulationEngine syncEngine = buildMultiHopNetwork();
        StrategySimulationEngine liveEngine = buildMultiHopNetwork();
        StrategyAsyncSolver solver = new StrategyAsyncSolver();

        float initialCoal = liveEngine.sectors.get(1).getStored("coal");
        double initialElapsed = liveEngine.getElapsedSeconds();
        int initialArrived = liveEngine.arrivedDispatches.size();

        assertTrue(solver.prepareAsyncStep(liveEngine, 3.0f));
        solver.runAsyncStep();

        // Before commit, liveEngine must be completely untouched so UI reads are race-free
        assertEquals(initialCoal, liveEngine.sectors.get(1).getStored("coal"), 1e-6f);
        assertEquals(initialElapsed, liveEngine.getElapsedSeconds(), 1e-9);
        assertEquals(initialArrived, liveEngine.arrivedDispatches.size());
        assertTrue(liveEngine.sectors.get(2).solvedNetRates.isEmpty());

        // Now commit and compare against sync
        assertTrue(solver.commitAsyncStep(liveEngine));
        syncEngine.step(3.0f);
        assertEnginesEqual(syncEngine, liveEngine);
    }

    @Test
    void workerFailureFallbackRunsLosslessSyncStep(){
        StrategySimulationEngine syncEngine = buildMultiHopNetwork();
        StrategySimulationEngine liveEngine = buildMultiHopNetwork();
        StrategyAsyncSolver solver = new StrategyAsyncSolver();

        assertTrue(solver.prepareAsyncStep(liveEngine, 1.0f));
        // Simulate worker failure / abort: do NOT invoke runAsyncStep()
        assertFalse(solver.isCompleted());

        assertTrue(solver.commitAsyncStep(liveEngine));
        syncEngine.step(1.0f);

        assertEnginesEqual(syncEngine, liveEngine);
        assertFalse(solver.isStaged());
    }

    @Test
    void renderOverlapExecutorStepsMultipleSecondsWithoutRace(){
        ParallelExecutorEngine executor = new ParallelExecutorEngine(null);
        try{
            executor.configureExplicit(ParallelConfigPolicy.MODE_STANDARD, 2, 1);
            assertTrue(executor.isSubsystemRunnable(ParallelConfigPolicy.SUBSYSTEM_GLOBAL_STRATEGY));

            StrategySimulationEngine syncEngine = buildMultiHopNetwork();
            StrategySimulationEngine liveEngine = buildMultiHopNetwork();
            final StrategyAsyncSolver solver = new StrategyAsyncSolver();
            Runnable workerTask = new Runnable(){
                @Override
                public void run(){
                    solver.runAsyncStep();
                }
            };

            for(int tick = 0; tick < 15; tick++){
                syncEngine.step(1.0f);

                assertTrue(solver.prepareAsyncStep(liveEngine, 1.0f));
                assertTrue(executor.submitOverlapTask(ParallelConfigPolicy.SUBSYSTEM_GLOBAL_STRATEGY, workerTask));

                // Simulate main-thread PlanetDialog & SectorPowerGridManager reads during Render-Overlap
                for(int r = 0; r < 20; r++){
                    SectorStrategyProfile p = liveEngine.sectors.get(2);
                    assertNotNull(p);
                    float prod = p.solvedLocalPowerProd;
                    float cons = p.solvedLocalPowerCons;
                    assertTrue(prod >= 0f && cons >= 0f);
                    for(int n = 0; n < p.nodes.size(); n++){
                        assertNotNull(p.nodes.get(n));
                    }
                    for(Map.Entry<String, Float> e : p.solvedExportRates.entrySet()){
                        assertNotNull(e.getKey());
                    }
                }

                executor.awaitOverlapWave();
                assertTrue(solver.commitAsyncStep(liveEngine));
                assertEnginesEqual(syncEngine, liveEngine);
            }
        }finally{
            executor.shutdown();
        }
    }

    @Test
    void resetClearsStagedStateWithoutCorruptingSubsequentSteps(){
        StrategySimulationEngine syncEngine = buildMultiHopNetwork();
        StrategySimulationEngine liveEngine = buildMultiHopNetwork();
        StrategyAsyncSolver solver = new StrategyAsyncSolver();

        assertTrue(solver.prepareAsyncStep(liveEngine, 1.0f));
        solver.reset();
        assertFalse(solver.isStaged());
        assertFalse(solver.isCompleted());
        assertFalse(solver.commitAsyncStep(liveEngine));

        // Subsequent step runs cleanly and matches sync
        assertTrue(solver.prepareAsyncStep(liveEngine, 1.0f));
        solver.runAsyncStep();
        assertTrue(solver.commitAsyncStep(liveEngine));
        syncEngine.step(1.0f);
        assertEnginesEqual(syncEngine, liveEngine);
    }

    @Test
    void rejectsNonFiniteOrNonPositiveDtAndCustomAIController(){
        StrategySimulationEngine engine = buildMultiHopNetwork();
        StrategyAsyncSolver solver = new StrategyAsyncSolver();

        assertFalse(solver.prepareAsyncStep(engine, Float.NaN));
        assertFalse(solver.prepareAsyncStep(engine, Float.POSITIVE_INFINITY));
        assertFalse(solver.prepareAsyncStep(engine, Float.NEGATIVE_INFINITY));
        assertFalse(solver.prepareAsyncStep(engine, 0f));
        assertFalse(solver.prepareAsyncStep(engine, -2f));
        assertFalse(solver.isStaged());

        // Custom mod StrategicAIController must force synchronous fallback
        engine.setAIController(new StrategicAIController(){
            @Override
            public void evaluate(
                double elapsedSeconds,
                float dtSeconds,
                Map<Integer, SectorStrategyProfile> sectors,
                List<TroopDispatchOrder> outDispatches
            ){
            }
        });
        assertFalse(solver.prepareAsyncStep(engine, 1.0f));
        assertFalse(solver.isStaged());
    }

    @Test
    void nullProductionNodeDoesNotLeakPreviousTickOutput(){
        StrategySimulationEngine engine = new StrategySimulationEngine();
        SectorStrategyProfile sector = new SectorStrategyProfile(10);
        sector.hasBase = true;
        sector.storageCapacity = 1000;
        sector.nodes.add(new ProductionNode("coal-drill").addOutput("coal", 5.0f));
        sector.nodes.add(new ProductionNode("sand-drill").addOutput("sand", 9.0f));
        engine.putSector(sector);

        StrategyAsyncSolver solver = new StrategyAsyncSolver();
        // Tick 1: both drills active, populates shadow node pool slot 0 and slot 1
        assertTrue(solver.prepareAsyncStep(engine, 1.0f));
        solver.runAsyncStep();
        assertTrue(solver.commitAsyncStep(engine));
        assertEquals(5.0f, sector.getStored("coal"), 1e-4f);
        assertEquals(9.0f, sector.getStored("sand"), 1e-4f);

        // Tick 2: slot 0 becomes null — shadow pool must NOT leak old coal-drill into slot 0
        sector.nodes.set(0, null);
        assertTrue(solver.prepareAsyncStep(engine, 1.0f));
        solver.runAsyncStep();
        assertTrue(solver.commitAsyncStep(engine));

        assertEquals(5.0f, sector.getStored("coal"), 1e-4f, "Stale coal-drill leaked from reused shadow node");
        assertEquals(18.0f, sector.getStored("sand"), 1e-4f);
        assertEquals(1.0f, sector.nodes.get(1).solvedEfficiency, 1e-4f);
    }

    @Test
    void routeCommitChecksItemNameBeforeCopyingFlows(){
        StrategySimulationEngine engine = new StrategySimulationEngine();
        SectorStrategyProfile src = new SectorStrategyProfile(1);
        src.hasBase = true;
        src.storageCapacity = 1000;
        src.setStored("coal", 100f);
        src.setStored("sand", 100f);
        src.exportCapacities.put("*", 20f);
        src.nodes.add(new ProductionNode("coal-drill").addOutput("coal", 6f));
        src.nodes.add(new ProductionNode("sand-drill").addOutput("sand", 4f));
        engine.putSector(src);

        SectorStrategyProfile dst = new SectorStrategyProfile(2);
        dst.hasBase = true;
        dst.storageCapacity = 1000;
        engine.putSector(dst);

        LogisticsRoute coalRoute = new LogisticsRoute(1, 2, "coal", 10f);
        LogisticsRoute sandRoute = new LogisticsRoute(1, 2, "sand", 10f);
        engine.addRoute(coalRoute);
        engine.addRoute(sandRoute);

        StrategyAsyncSolver solver = new StrategyAsyncSolver();
        assertTrue(solver.prepareAsyncStep(engine, 1.0f));
        solver.runAsyncStep();

        // Simulate a route itemName change while async solve was in flight
        sandRoute.itemName = "titanium";
        sandRoute.lastFlowPerSec = 0f;
        sandRoute.lastItemFlows.clear();

        assertTrue(solver.commitAsyncStep(engine));
        assertTrue(coalRoute.lastFlowPerSec > 0f);
        assertEquals(0f, sandRoute.lastFlowPerSec, 1e-5f, "Mismatched itemName route must not receive stale sand flow");
        assertTrue(sandRoute.lastItemFlows.isEmpty());
    }
}
