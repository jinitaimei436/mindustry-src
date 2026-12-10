package mindustry.core.parallel;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

public class TeamTreeParallelPlannerTests{

    @Test
    public void thresholdsKeepSmallOrSingleTeamWorkSerial(){
        assertFalse(TeamTreeParallelPlanner.shouldDeferBuild(0, 2));
        assertFalse(TeamTreeParallelPlanner.shouldDeferBuild(127, 2));
        assertFalse(TeamTreeParallelPlanner.shouldDeferBuild(500, 0));
        assertTrue(TeamTreeParallelPlanner.shouldDeferBuild(128, 1));

        TeamTreeParallelPlanner planner = new TeamTreeParallelPlanner();

        assertEquals(0, planner.plan(new int[0], 0, 3));
        // Only 1 team even with 500 units -> cannot split a single QuadTree across threads -> 1 lane.
        assertEquals(1, planner.plan(new int[]{500}, 1, 3));
        assertEquals(0, planner.laneStart(0));
        assertEquals(1, planner.laneEnd(0));
        assertEquals(0, planner.teamIndexAt(0));

        // 2 teams but total units < 128 -> stays 1 lane.
        assertEquals(1, planner.plan(new int[]{60, 67}, 2, 3));
        assertEquals(2, planner.laneEnd(0) - planner.laneStart(0));

        // Skewed battle (1 player vs 400 enemies): offloadedUnits = 1 < MIN_OFFLOADED_UNITS (48) -> stays serial!
        assertEquals(1, planner.plan(new int[]{1, 400}, 2, 3));
        assertEquals(1, planner.plan(new int[]{400, 30, 17}, 3, 3));

        // Once offloaded units reach 48 (and total >= 128), activates parallel lanes.
        assertEquals(2, planner.plan(new int[]{400, 48}, 2, 3));

        // Zero-count teams do not inflate active lane count (2 non-empty teams -> 2 lanes, not 3).
        assertEquals(2, planner.plan(new int[]{100, 100, 0}, 3, 3));

        // 2 teams reaching 128 total units and 64 offloaded -> activates 2 lanes.
        assertEquals(2, planner.plan(new int[]{64, 64}, 2, 3));
    }

    @Test
    public void lptBalancesLargestTeamsAcrossDisjointLanesAndCoversAllTeams(){
        TeamTreeParallelPlanner planner = new TeamTreeParallelPlanner();
        int[] counts = new int[]{500, 200, 50, 2};
        int lanes = planner.plan(counts, counts.length, 3);

        assertEquals(3, lanes);
        // LPT must put 500 on lane 0, 200 on lane 1, and 50 + 2 = 52 on lane 2.
        assertEquals(500, planner.laneLoad(0));
        assertEquals(200, planner.laneLoad(1));
        assertEquals(52, planner.laneLoad(2));

        // Exhaustive coverage check across varying team counts and lane counts (including growth beyond 16).
        for(int teamCount = 2; teamCount <= 24; teamCount++){
            int[] dynamicCounts = new int[teamCount];
            for(int i = 0; i < teamCount; i++){
                dynamicCounts[i] = 20 + (i * 17) % 130;
            }
            for(int maxLanes = 1; maxLanes <= 5; maxLanes++){
                int active = planner.plan(dynamicCounts, teamCount, maxLanes);
                assertTrue(active >= 1 && active <= Math.min(teamCount, maxLanes));
                int[] seen = new int[teamCount];
                int totalSeen = 0;
                for(int l = 0; l < active; l++){
                    for(int k = planner.laneStart(l); k < planner.laneEnd(l); k++){
                        int idx = planner.teamIndexAt(k);
                        seen[idx]++;
                        totalSeen++;
                    }
                }
                assertEquals(teamCount, totalSeen);
                for(int i = 0; i < teamCount; i++){
                    assertEquals(1, seen[i], "Team " + i + " must be assigned exactly once");
                }
            }
        }
    }

    @Test
    public void integratesWithParallelExecutorAndPreservesPerTeamInsertionOrder(){
        ParallelExecutorEngine engine = new ParallelExecutorEngine(null);
        TeamTreeParallelPlanner planner = new TeamTreeParallelPlanner();
        try{
            engine.configureExplicit(ParallelConfigPolicy.MODE_STANDARD, 2, 1);

            final int teamCount = 5;
            final int[] counts = new int[]{180, 95, 60, 40, 25};
            final int[][] teamInputs = new int[teamCount][];
            @SuppressWarnings("unchecked")
            final List<Integer>[] teamTrees = new List[teamCount];
            for(int t = 0; t < teamCount; t++){
                teamInputs[t] = new int[counts[t]];
                teamTrees[t] = new ArrayList<Integer>(counts[t]);
                for(int j = 0; j < counts[t]; j++){
                    teamInputs[t][j] = t * 10000 + j;
                }
            }

            int activeLanes = planner.plan(counts, teamCount, 1 + engine.getBarrierWorkerCount());
            assertEquals(3, activeLanes);

            boolean ok = engine.dispatchAndAwait(
                ParallelConfigPolicy.SUBSYSTEM_TEAM_TREES,
                activeLanes,
                1,
                (workerIdx, startLane, endLane) -> {
                    for(int lane = startLane; lane < endLane; lane++){
                        for(int k = planner.laneStart(lane); k < planner.laneEnd(lane); k++){
                            int teamIdx = planner.teamIndexAt(k);
                            List<Integer> out = teamTrees[teamIdx];
                            int[] src = teamInputs[teamIdx];
                            for(int j = 0; j < src.length; j++){
                                out.add(Integer.valueOf(src[j]));
                            }
                        }
                    }
                }
            );
            assertTrue(ok);

            // Verify every team's tree received exact elements in exact original order.
            for(int t = 0; t < teamCount; t++){
                assertEquals(counts[t], teamTrees[t].size());
                for(int j = 0; j < counts[t]; j++){
                    assertEquals(teamInputs[t][j], teamTrees[t].get(j).intValue());
                }
            }

            // Simulate worker failure -> serial fallback clears partial trees and rebuilds cleanly with no duplicates.
            final AtomicInteger fallbackCount = new AtomicInteger(0);
            for(int t = 0; t < teamCount; t++){
                teamTrees[t].clear();
            }
            boolean failed = engine.dispatchAndAwait(
                ParallelConfigPolicy.SUBSYSTEM_TEAM_TREES,
                activeLanes,
                1,
                (workerIdx, startLane, endLane) -> {
                    for(int lane = startLane; lane < endLane; lane++){
                        for(int k = planner.laneStart(lane); k < planner.laneEnd(lane); k++){
                            int teamIdx = planner.teamIndexAt(k);
                            teamTrees[teamIdx].add(Integer.valueOf(-1));
                            if(workerIdx == 1){
                                throw new RuntimeException("Simulated tree insert error");
                            }
                        }
                    }
                },
                () -> {
                    fallbackCount.incrementAndGet();
                    for(int t = 0; t < teamCount; t++){
                        teamTrees[t].clear();
                        for(int j = 0; j < teamInputs[t].length; j++){
                            teamTrees[t].add(Integer.valueOf(teamInputs[t][j]));
                        }
                    }
                }
            );
            assertFalse(failed);
            assertEquals(1, fallbackCount.get());
            for(int t = 0; t < teamCount; t++){
                assertEquals(counts[t], teamTrees[t].size());
                assertEquals(teamInputs[t][0], teamTrees[t].get(0).intValue());
            }
        }finally{
            engine.shutdown();
        }
    }
}
