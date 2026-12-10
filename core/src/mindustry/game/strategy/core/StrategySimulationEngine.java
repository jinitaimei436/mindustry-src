package mindustry.game.strategy.core;

import java.util.*;

/**
 * Real-time event-driven and continuous-step simulation engine for a planet's
 * global logistics network and strategic troop dispatches.
 */
public class StrategySimulationEngine{
    public final HashMap<Integer, SectorStrategyProfile> sectors = new HashMap<>();
    public final ArrayList<LogisticsRoute> routes = new ArrayList<>();
    public final ArrayList<LogisticsRoute.InTransitShipment> inTransitShipments = new ArrayList<>();
    public final ArrayList<TroopDispatchOrder> activeDispatches = new ArrayList<>();
    public final ArrayList<TroopDispatchOrder> arrivedDispatches = new ArrayList<>();

    private final LogisticsPolicy policy;
    private final PlanetNetworkSolver solver;
    private StrategicAIController aiController;

    /** V3.2: Cap substep subdivision on 1s real-time ticks to prevent 272-sector inflection avalanches. */
    public int maxRealtimeSubSteps = 4;
    public float minRealtimeSubStep = 0.25f;
    public int maxBatchSubSteps = 64;

    private double elapsedSeconds = 0.0;

    public StrategySimulationEngine(){
        this(new DefaultLogisticsPolicy());
    }

    public StrategySimulationEngine(LogisticsPolicy policy){
        this.policy = policy;
        this.solver = new PlanetNetworkSolver(policy);
    }

    public void setAIController(StrategicAIController aiController){
        this.aiController = aiController;
    }

    public StrategicAIController getAIController(){
        return aiController;
    }

    public LogisticsPolicy getPolicy(){
        return policy;
    }

    public PlanetNetworkSolver getSolver(){
        return solver;
    }

    public double getElapsedSeconds(){
        return elapsedSeconds;
    }

    public void setElapsedSeconds(double elapsedSeconds){
        this.elapsedSeconds = elapsedSeconds;
    }

    public void putSector(SectorStrategyProfile profile){
        sectors.put(profile.sectorId, profile);
    }

    public void removeSector(int sectorId){
        sectors.remove(sectorId);
        Iterator<LogisticsRoute> it = routes.iterator();
        while(it.hasNext()){
            LogisticsRoute r = it.next();
            if(r.fromSectorId == sectorId || r.toSectorId == sectorId){
                it.remove();
            }
        }
    }

    public void addRoute(LogisticsRoute route){
        routes.add(route);
    }

    public void clearRoutesFrom(int fromSectorId){
        Iterator<LogisticsRoute> it = routes.iterator();
        while(it.hasNext()){
            if(it.next().fromSectorId == fromSectorId){
                it.remove();
            }
        }
    }

    public void enqueueTroopDispatch(TroopDispatchOrder order){
        if(order != null && order.totalUnits() > 0){
            activeDispatches.add(order);
        }
    }

    /**
     * Advances the entire planet simulation by dtSeconds.
     * Automatically subdivides across storage full/empty inflection points or shipment
     * arrivals so state transitions remain accurate even for larger time steps.
     */
    public void step(float dtSeconds){
        float remaining = dtSeconds;
        boolean realtimeStep = dtSeconds <= 2.5f;
        int maxSteps = realtimeStep ? Math.max(1, maxRealtimeSubSteps) : Math.max(1, maxBatchSubSteps);
        float minStep = realtimeStep ? Math.max(1e-3f, minRealtimeSubStep) : 1e-3f;
        int safetyGuard = 0;
        boolean solvedAtLeastOnce = false;
        boolean boundaryChangedOnLastStep = false;

        while(remaining > 1e-4f && safetyGuard < maxSteps){
            safetyGuard++;
            // 1. Solve instantaneous rates
            solver.solve(sectors, routes, remaining);
            solvedAtLeastOnce = true;

            // 2. Find earliest inflection event within remaining window
            float subStep;
            if(safetyGuard >= maxSteps){
                // Final allowed substep consumes whatever window remains so elapsedSeconds stays exact
                subStep = remaining;
            }else{
                subStep = Math.min(remaining, findNextInflectionTime(remaining));
                if(subStep < minStep){
                    subStep = Math.min(remaining, minStep);
                }
            }

            // 3. Emit delayed shipments at the start of subStep for routes with transitSeconds > 0
            // Uses per-item solved flows so both specific-item and wildcard "*" routes work accurately.
            for(LogisticsRoute r : routes){
                if(!r.enabled || r.transitSeconds <= 1e-4f || r.lastItemFlows.isEmpty()) continue;
                for(Map.Entry<String, Float> e : r.lastItemFlows.entrySet()){
                    float flow = e.getValue();
                    if(flow > 1e-5f){
                        inTransitShipments.add(new LogisticsRoute.InTransitShipment(
                            r.fromSectorId, r.toSectorId, e.getKey(), flow * subStep, r.transitSeconds
                        ));
                    }
                }
            }

            // 4. Advance all in-transit shipments by subStep
            boolean shipmentArrived = advanceShipments(subStep);

            // 5. Apply solved net rates to background sectors' storage buffers, and accumulate
            // direct deliveries for foreground sectors when legacy core delivery is active.
            boolean storageBoundaryTouched = shipmentArrived;
            for(SectorStrategyProfile s : sectors.values()){
                if(!s.hasBase || (policy.freezeUnderAttack() && s.underAttack)) continue;
                if(s.foregroundActive){
                    if(!s.requireExplicitImportDemand){
                        for(Map.Entry<String, Float> e : s.solvedImportRates.entrySet()){
                            float delta = e.getValue() * subStep;
                            if(delta > 1e-6f){
                                Float prev = s.foregroundPendingDelivery.get(e.getKey());
                                s.foregroundPendingDelivery.put(e.getKey(), (prev != null ? prev : 0f) + delta);
                            }
                        }
                    }
                    continue;
                }
                for(Map.Entry<String, Float> e : s.solvedNetRates.entrySet()){
                    float delta = e.getValue() * subStep;
                    if(Math.abs(delta) > 1e-6f){
                        String itemKey = e.getKey();
                        float before = s.getStored(itemKey);
                        s.addStored(itemKey, delta);
                        float after = s.getStored(itemKey);
                        boolean hitEmpty = before > 1e-4f && after <= 1e-4f;
                        boolean hitFull = s.storageCapacity > 0 && before < s.storageCapacity - 1e-4f && after >= s.storageCapacity - 1e-4f;
                        if(hitEmpty || hitFull){
                            storageBoundaryTouched = true;
                        }
                    }
                }
            }

            // 6. Advance troop dispatches
            advanceTroopDispatches(subStep);

            // 7. Tick strategic AI hook if registered
            elapsedSeconds += subStep;
            if(aiController != null){
                ArrayList<TroopDispatchOrder> newOrders = new ArrayList<>();
                aiController.evaluate(elapsedSeconds, subStep, Collections.unmodifiableMap(sectors), newOrders);
                for(TroopDispatchOrder order : newOrders){
                    enqueueTroopDispatch(order);
                }
            }

            boundaryChangedOnLastStep = storageBoundaryTouched;
            remaining -= subStep;
        }

        // Refresh readouts only if nothing was solved yet or the final substep crossed a full/empty/arrival boundary
        if(!solvedAtLeastOnce || boundaryChangedOnLastStep){
            solver.solve(sectors, routes, 1f);
        }
    }

    private float findNextInflectionTime(float maxStep){
        float earliest = maxStep;

        for(LogisticsRoute.InTransitShipment ship : inTransitShipments){
            if(ship.remainingSeconds > 1e-4f && ship.remainingSeconds < earliest){
                earliest = ship.remainingSeconds;
            }
        }

        for(TroopDispatchOrder order : activeDispatches){
            if(order.remainingSeconds > 1e-4f && order.remainingSeconds < earliest){
                earliest = order.remainingSeconds;
            }
        }

        for(SectorStrategyProfile s : sectors.values()){
            if(!s.hasBase || s.foregroundActive || (policy.freezeUnderAttack() && s.underAttack)) continue;
            for(Map.Entry<String, Float> e : s.solvedNetRates.entrySet()){
                float rate = e.getValue();
                float stored = s.getStored(e.getKey());
                if(rate < -1e-4f && stored > 1e-4f){
                    float tEmpty = stored / (-rate);
                    if(tEmpty < earliest) earliest = tEmpty;
                }else if(rate > 1e-4f && stored < s.storageCapacity - 1e-4f){
                    float tFull = (s.storageCapacity - stored) / rate;
                    if(tFull < earliest) earliest = tFull;
                }
            }
        }

        return earliest;
    }

    private boolean advanceShipments(float dt){
        boolean arrived = false;
        Iterator<LogisticsRoute.InTransitShipment> it = inTransitShipments.iterator();
        while(it.hasNext()){
            LogisticsRoute.InTransitShipment ship = it.next();
            ship.remainingSeconds -= dt;
            if(ship.remainingSeconds <= 1e-4f){
                SectorStrategyProfile dst = sectors.get(ship.toSectorId);
                if(dst != null && dst.hasBase){
                    if(!dst.foregroundActive){
                        dst.addStored(ship.itemName, ship.amount);
                    }else if(!dst.requireExplicitImportDemand){
                        Float prev = dst.foregroundPendingDelivery.get(ship.itemName);
                        dst.foregroundPendingDelivery.put(ship.itemName, (prev != null ? prev : 0f) + ship.amount);
                    }
                }
                it.remove();
                arrived = true;
            }
        }
        return arrived;
    }

    private void advanceTroopDispatches(float dt){
        Iterator<TroopDispatchOrder> it = activeDispatches.iterator();
        while(it.hasNext()){
            TroopDispatchOrder order = it.next();
            order.remainingSeconds -= dt;
            if(order.remainingSeconds <= 1e-4f){
                arrivedDispatches.add(order);
                it.remove();
            }
        }
    }
}
