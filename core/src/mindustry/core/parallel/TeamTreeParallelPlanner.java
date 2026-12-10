package mindustry.core.parallel;

import java.util.Arrays;

/**
 * Pure-Java, zero-GC deterministic Longest-Processing-Time (LPT) work planner for
 * parallel per-team unit QuadTree construction in {@code Teams.updateTeamStats()}.
 *
 * <p>Assigns teams with non-empty unit lists across {@code activeLanes} disjoint worker
 * lanes so the largest teams never stack onto the same worker thread, and gates parallel
 * dispatch on actual offloaded work ({@code totalUnits - maxTeamUnits >= MIN_OFFLOADED_UNITS})
 * so skewed single-player-vs-wave battles (e.g. 1 player unit vs 400 wave enemies) never
 * wake background worker threads needlessly.
 *
 * <p>Strictly Android minSdk 21 compatible (no {@code Comparator.comparing*} or streams).
 */
public final class TeamTreeParallelPlanner{

    /** Minimum total units across active teams before parallel tree building activates. */
    public static final int MIN_TOTAL_UNITS = 128;
    /** Minimum teams with units required before parallel tree building activates. */
    public static final int MIN_TEAMS = 2;
    /**
     * Minimum units on non-largest teams (i.e. actual work offloadable to background lanes)
     * so skewed 1-vs-400 battles stay on the main thread without thread wake-up overhead.
     */
    public static final int MIN_OFFLOADED_UNITS = 48;

    private int[] sortedTeamIndices = new int[16];
    private int[] assignedLane = new int[16];
    private int[] laneLoads = new int[8];
    private int[] laneCounts = new int[8];
    private int[] laneOffsets = new int[9];
    private int[] laneWritePos = new int[8];
    private int[] orderedTeamIndices = new int[16];
    private int activeLanes = 0;

    /**
     * Fast pre-check before iterating {@code Groups.unit}: returns whether deferring
     * {@code QuadTree.insert()} into a post-bucketing parallel step is worthwhile.
     */
    public static boolean shouldDeferBuild(int estimatedTotalUnits, int barrierWorkerCount){
        return barrierWorkerCount > 0 && estimatedTotalUnits >= MIN_TOTAL_UNITS;
    }

    /**
     * Computes a deterministic LPT lane plan for {@code teamCount} teams whose unit
     * counts are given in {@code teamUnitCounts[0 .. teamCount - 1]}.
     *
     * @return number of active lanes ({@code 0} if no teams, {@code 1} if below parallel
     *         or offloaded-work thresholds, or {@code 2..min(nonEmptyTeams, maxLanes)} for
     *         parallel dispatch).
     */
    public int plan(int[] teamUnitCounts, int teamCount, int maxLanes){
        if(teamCount <= 0 || teamUnitCounts == null || teamUnitCounts.length < teamCount){
            activeLanes = 0;
            return 0;
        }

        ensureTeamCapacity(teamCount);

        int totalUnits = 0;
        int maxTeamUnits = 0;
        int nonEmptyTeams = 0;
        for(int i = 0; i < teamCount; i++){
            int c = teamUnitCounts[i];
            if(c > 0){
                totalUnits += c;
                nonEmptyTeams++;
                if(c > maxTeamUnits){
                    maxTeamUnits = c;
                }
            }
            sortedTeamIndices[i] = i;
        }

        int offloadedUnits = totalUnits - maxTeamUnits;
        int lanes = Math.max(1, maxLanes);
        if(lanes <= 1 || nonEmptyTeams < MIN_TEAMS || totalUnits < MIN_TOTAL_UNITS || offloadedUnits < MIN_OFFLOADED_UNITS){
            ensureLaneCapacity(1);
            laneOffsets[0] = 0;
            laneOffsets[1] = teamCount;
            for(int i = 0; i < teamCount; i++){
                orderedTeamIndices[i] = i;
            }
            activeLanes = 1;
            return 1;
        }

        int effectiveLanes = Math.min(nonEmptyTeams, lanes);
        ensureLaneCapacity(effectiveLanes);

        // Deterministic insertion sort descending by unit count (tie-break: lower original index first).
        for(int i = 1; i < teamCount; i++){
            int idx = sortedTeamIndices[i];
            int count = teamUnitCounts[idx];
            int j = i - 1;
            while(j >= 0){
                int prevIdx = sortedTeamIndices[j];
                int prevCount = teamUnitCounts[prevIdx];
                if(prevCount < count || (prevCount == count && prevIdx > idx)){
                    sortedTeamIndices[j + 1] = prevIdx;
                    j--;
                }else{
                    break;
                }
            }
            sortedTeamIndices[j + 1] = idx;
        }

        Arrays.fill(laneLoads, 0, effectiveLanes, 0);
        Arrays.fill(laneCounts, 0, effectiveLanes, 0);

        // Greedy LPT assignment: assign each team to the currently lightest lane (tie-break: lowest lane).
        for(int i = 0; i < teamCount; i++){
            int teamIdx = sortedTeamIndices[i];
            int bestLane = 0;
            int bestLoad = laneLoads[0];
            for(int l = 1; l < effectiveLanes; l++){
                if(laneLoads[l] < bestLoad){
                    bestLoad = laneLoads[l];
                    bestLane = l;
                }
            }
            assignedLane[i] = bestLane;
            laneLoads[bestLane] += Math.max(0, teamUnitCounts[teamIdx]);
            laneCounts[bestLane]++;
        }

        // Prefix-sum into flat CSR layout for O(1) zero-GC worker traversal.
        int cursor = 0;
        for(int l = 0; l < effectiveLanes; l++){
            laneOffsets[l] = cursor;
            laneWritePos[l] = cursor;
            cursor += laneCounts[l];
        }
        laneOffsets[effectiveLanes] = cursor;

        for(int i = 0; i < teamCount; i++){
            int lane = assignedLane[i];
            int pos = laneWritePos[lane]++;
            orderedTeamIndices[pos] = sortedTeamIndices[i];
        }

        activeLanes = effectiveLanes;
        return effectiveLanes;
    }

    public int getActiveLanes(){
        return activeLanes;
    }

    public int laneStart(int lane){
        return laneOffsets[lane];
    }

    public int laneEnd(int lane){
        return laneOffsets[lane + 1];
    }

    public int teamIndexAt(int offset){
        return orderedTeamIndices[offset];
    }

    public int laneLoad(int lane){
        return laneLoads[lane];
    }

    private void ensureTeamCapacity(int required){
        if(sortedTeamIndices.length < required){
            int cap = Math.max(required, sortedTeamIndices.length * 2);
            sortedTeamIndices = new int[cap];
            assignedLane = new int[cap];
            orderedTeamIndices = new int[cap];
        }
    }

    private void ensureLaneCapacity(int requiredLanes){
        if(laneLoads.length < requiredLanes){
            int cap = Math.max(requiredLanes, laneLoads.length * 2);
            laneLoads = new int[cap];
            laneCounts = new int[cap];
            laneWritePos = new int[cap];
            laneOffsets = new int[cap + 1];
        }
    }
}
