package mindustry.core.parallel;

import java.util.Arrays;

/**
 * Pure-Java flat-array turret and repair-turret batch target solver backed by a zero-GC
 * 32x32-tile uniform spatial hash grid (counting-sort CSR layout).
 *
 * <p>Guarantees:
 * <ul>
 *   <li>100% deterministic parity with brute-force vanilla targeting across all 8 standard
 *       {@code UnitSorts} modes, air/ground/missile/building/under-bullet filtering, derelict
 *       exclusion, and ascending entity-ID tie-breaking.</li>
 *   <li>Hitbox-aware grid cell expansion using observed {@code maxUnitHalfHitSize} and
 *       {@code maxBuildingHalfHitSize} so large boss units and multi-tile blocks never suffer
 *       cell-boundary misses.</li>
 *   <li>Conservative negative-cache safety margin ({@link #NEGATIVE_SAFE_MARGIN}) so
 *       {@link #RESULT_EMPTY_SAFE} is emitted only when no valid candidate is even near the
 *       range perimeter.</li>
 *   <li>Zero Arc/Mindustry dependencies and strictly Android minSdk 21 compatible.</li>
 * </ul>
 */
public final class ParallelTargetSolverCore{

    /** 32 tiles per spatial cell = 256 world units per cell. */
    public static final int CELL_TILE_SHIFT = 5;
    public static final float CELL_WORLD_SIZE = 32f * 8f;
    public static final float INV_CELL_WORLD_SIZE = 1f / CELL_WORLD_SIZE;

    /** Safety expansion (4 tiles) required before marking a query as guaranteed empty. */
    public static final float NEGATIVE_SAFE_MARGIN = 32f;

    // ---- Sort codes (matching vanilla UnitSorts) ----
    public static final byte SORT_CLOSEST = 0;
    public static final byte SORT_FARTHEST = 1;
    public static final byte SORT_STRONGEST = 2;
    public static final byte SORT_WEAKEST = 3;
    public static final byte SORT_MOST_ARMOR = 4;
    public static final byte SORT_LEAST_ARMOR = 5;
    public static final byte SORT_MOST_SHIELD = 6;
    public static final byte SORT_LEAST_SHIELD = 7;

    // ---- Query kinds ----
    public static final byte QUERY_TURRET = 0;
    public static final byte QUERY_REPAIR_UNIT = 1;

    // ---- Query bit flags ----
    public static final byte QFLAG_TARGET_AIR = 1 << 0;
    public static final byte QFLAG_TARGET_GROUND = 1 << 1;
    public static final byte QFLAG_TARGET_BLOCKS = 1 << 2;
    public static final byte QFLAG_TARGET_UNDER_BLOCKS = 1 << 3;
    public static final byte QFLAG_TARGET_MISSILES = 1 << 4;
    public static final byte QFLAG_CAN_HEAL = 1 << 5;

    // ---- Result kinds ----
    /** Ambiguous or not resolved (caller falls back to live targeting). */
    public static final byte RESULT_UNCERTAIN = 0;
    /** Resolved to a unit at {@code resultIndex[q]} in snapshot. */
    public static final byte RESULT_UNIT = 1;
    /** Resolved to a building at {@code resultIndex[q]} in snapshot. */
    public static final byte RESULT_BUILDING = 2;
    /** Guaranteed no valid target even within {@code maxRange + NEGATIVE_SAFE_MARGIN}. */
    public static final byte RESULT_EMPTY_SAFE = 3;

    // ---- Result priority tiers (enables main-thread tier-aware validation without priority inversion) ----
    public static final byte TIER_NONE = 0;
    public static final byte TIER_PRIMARY_UNIT = 1;
    public static final byte TIER_PRIMARY_BUILDING = 2;
    public static final byte TIER_TRACKING_UNIT = 3;
    public static final byte TIER_TRACKING_BUILDING = 4;
    public static final byte TIER_ALLY_HEAL = 5;

    private static final int INITIAL_QUERY_CAPACITY = 128;
    private static final int SHRINK_QUERY_THRESHOLD = 4096;

    /**
     * Returns whether capturing a full-world snapshot for turret/repair pre-solving is worthwhile.
     * On cleared mega-bases (only 1 active non-derelict team and no recent damage), skipping
     * snapshot capture avoids per-frame full-map building scans and memory bandwidth overhead
     * while leaving vanilla live targeting 100% intact for any edge cases.
     */
    public static boolean shouldRequestSnapshot(int activeCombatTeams, boolean hasRecentDamage){
        return activeCombatTeams >= 2 || hasRecentDamage;
    }

    // ---- Pending Query SoA ----
    public int queryCount = 0;
    public int[] querySelfBuildingIndex = new int[INITIAL_QUERY_CAPACITY];
    public int[] querySelfEntityId = new int[INITIAL_QUERY_CAPACITY];
    public short[] queryTeam = new short[INITIAL_QUERY_CAPACITY];
    public float[] queryX = new float[INITIAL_QUERY_CAPACITY];
    public float[] queryY = new float[INITIAL_QUERY_CAPACITY];
    public float[] queryRange = new float[INITIAL_QUERY_CAPACITY];
    public float[] queryTrackingRange = new float[INITIAL_QUERY_CAPACITY];
    public byte[] queryKind = new byte[INITIAL_QUERY_CAPACITY];
    public byte[] querySort = new byte[INITIAL_QUERY_CAPACITY];
    public byte[] queryFlags = new byte[INITIAL_QUERY_CAPACITY];

    // ---- Solved Result SoA (written to disjoint slots per query index) ----
    public byte[] resultKind = new byte[INITIAL_QUERY_CAPACITY];
    public byte[] resultTier = new byte[INITIAL_QUERY_CAPACITY];
    public int[] resultIndex = new int[INITIAL_QUERY_CAPACITY];
    public int[] resultEntityId = new int[INITIAL_QUERY_CAPACITY];

    // ---- Counting-sort 32x32 uniform spatial hash grid ----
    private int gridW = 0;
    private int gridH = 0;
    private int cellCount = 0;
    private int indexedUnitCount = 0;
    private int indexedBuildingCount = 0;
    private float maxUnitHalfHitSize = 0f;
    private float maxBuildingHalfHitSize = 0f;

    private int[] unitCellOffsets = new int[65];
    private int[] unitCellCursor = new int[64];
    private int[] sortedUnitIndices = new int[256];

    private int[] buildCellOffsets = new int[65];
    private int[] buildCellCursor = new int[64];
    private int[] sortedBuildIndices = new int[512];

    private ParallelWorldSnapshotData activeSnapshot = null;

    public void beginQueries(){
        queryCount = 0;
    }

    public void ensureQueryCapacity(int required){
        if(querySelfBuildingIndex.length >= required) return;
        int newCap = Math.max(required, querySelfBuildingIndex.length * 2);
        querySelfBuildingIndex = copyInt(querySelfBuildingIndex, queryCount, newCap);
        querySelfEntityId = copyInt(querySelfEntityId, queryCount, newCap);
        queryTeam = copyShort(queryTeam, queryCount, newCap);
        queryX = copyFloat(queryX, queryCount, newCap);
        queryY = copyFloat(queryY, queryCount, newCap);
        queryRange = copyFloat(queryRange, queryCount, newCap);
        queryTrackingRange = copyFloat(queryTrackingRange, queryCount, newCap);
        queryKind = copyByte(queryKind, queryCount, newCap);
        querySort = copyByte(querySort, queryCount, newCap);
        queryFlags = copyByte(queryFlags, queryCount, newCap);
        resultKind = new byte[newCap];
        resultTier = new byte[newCap];
        resultIndex = new int[newCap];
        resultEntityId = new int[newCap];
    }

    public int addQuery(
        int selfBuildingIndex,
        int selfEntityId,
        int teamId,
        float x,
        float y,
        float range,
        float trackingRange,
        byte kind,
        byte sort,
        byte flags
    ){
        int q = queryCount;
        if(q >= querySelfBuildingIndex.length){
            ensureQueryCapacity(q + 1);
        }
        querySelfBuildingIndex[q] = selfBuildingIndex;
        querySelfEntityId[q] = selfEntityId;
        queryTeam[q] = (short)teamId;
        queryX[q] = x;
        queryY[q] = y;
        queryRange[q] = range;
        queryTrackingRange[q] = trackingRange;
        queryKind[q] = kind;
        querySort[q] = sort;
        queryFlags[q] = flags;
        resultKind[q] = RESULT_UNCERTAIN;
        resultTier[q] = TIER_NONE;
        resultIndex[q] = -1;
        resultEntityId[q] = -1;
        queryCount = q + 1;
        return q;
    }

    /**
     * Builds the flat CSR 32x32-tile spatial hash grids for units and targetable/damaged buildings
     * from {@code snapshot}. Must complete before {@link #solveQueryRange(int, int)} runs.
     */
    public void buildSpatialIndex(ParallelWorldSnapshotData snapshot){
        activeSnapshot = snapshot;
        if(snapshot == null || snapshot.worldTilesW <= 0 || snapshot.worldTilesH <= 0){
            gridW = 0;
            gridH = 0;
            cellCount = 0;
            indexedUnitCount = 0;
            indexedBuildingCount = 0;
            maxUnitHalfHitSize = 0f;
            maxBuildingHalfHitSize = 0f;
            return;
        }

        int gw = Math.max(1, (snapshot.worldTilesW + (1 << CELL_TILE_SHIFT) - 1) >> CELL_TILE_SHIFT);
        int gh = Math.max(1, (snapshot.worldTilesH + (1 << CELL_TILE_SHIFT) - 1) >> CELL_TILE_SHIFT);
        int cells = gw * gh;
        gridW = gw;
        gridH = gh;
        cellCount = cells;

        if(unitCellOffsets.length < cells + 1){
            unitCellOffsets = new int[cells + 1];
            unitCellCursor = new int[cells];
            buildCellOffsets = new int[cells + 1];
            buildCellCursor = new int[cells];
        }

        // ---- 1. Index units ----
        int uCount = snapshot.hasUnits ? snapshot.unitCount : 0;
        indexedUnitCount = uCount;
        Arrays.fill(unitCellOffsets, 0, cells + 1, 0);
        float maxUHalf = 0f;
        if(uCount > 0){
            if(sortedUnitIndices.length < uCount){
                sortedUnitIndices = new int[Math.max(uCount, sortedUnitIndices.length * 2)];
            }
            float[] ux = snapshot.unitX;
            float[] uy = snapshot.unitY;
            float[] uHit = snapshot.unitHitSize;
            for(int i = 0; i < uCount; i++){
                int cell = toCellIndex(ux[i], uy[i], gw, gh);
                unitCellOffsets[cell + 1]++;
                float half = uHit[i] * 0.5f;
                if(half > maxUHalf) maxUHalf = half;
            }
            for(int c = 0; c < cells; c++){
                unitCellOffsets[c + 1] += unitCellOffsets[c];
                unitCellCursor[c] = unitCellOffsets[c];
            }
            for(int i = 0; i < uCount; i++){
                int cell = toCellIndex(ux[i], uy[i], gw, gh);
                int pos = unitCellCursor[cell]++;
                sortedUnitIndices[pos] = i;
            }
        }
        maxUnitHalfHitSize = maxUHalf;

        // ---- 2. Index relevant buildings (targetable or damaged) ----
        int bCount = snapshot.hasBuildings ? snapshot.buildingCount : 0;
        Arrays.fill(buildCellOffsets, 0, cells + 1, 0);
        float maxBHalf = 0f;
        int relevantBuildings = 0;
        if(bCount > 0){
            float[] bx = snapshot.buildingX;
            float[] by = snapshot.buildingY;
            float[] bHit = snapshot.buildingHitSize;
            byte[] bFlags = snapshot.buildingFlags;
            byte relevantMask = (byte)(ParallelWorldSnapshotData.FLAG_BUILD_TARGETABLE
                | ParallelWorldSnapshotData.FLAG_BUILD_DAMAGED);
            for(int i = 0; i < bCount; i++){
                if((bFlags[i] & relevantMask) == 0) continue;
                int cell = toCellIndex(bx[i], by[i], gw, gh);
                buildCellOffsets[cell + 1]++;
                float half = bHit[i] * 0.5f;
                if(half > maxBHalf) maxBHalf = half;
                relevantBuildings++;
            }
            if(relevantBuildings > 0){
                if(sortedBuildIndices.length < relevantBuildings){
                    sortedBuildIndices = new int[Math.max(relevantBuildings, sortedBuildIndices.length * 2)];
                }
                for(int c = 0; c < cells; c++){
                    buildCellOffsets[c + 1] += buildCellOffsets[c];
                    buildCellCursor[c] = buildCellOffsets[c];
                }
                for(int i = 0; i < bCount; i++){
                    if((bFlags[i] & relevantMask) == 0) continue;
                    int cell = toCellIndex(bx[i], by[i], gw, gh);
                    int pos = buildCellCursor[cell]++;
                    sortedBuildIndices[pos] = i;
                }
            }
        }
        indexedBuildingCount = relevantBuildings;
        maxBuildingHalfHitSize = maxBHalf;
    }

    /** Convenience helper for single-threaded or test execution. */
    public void solveAll(){
        solveQueryRange(0, queryCount);
    }

    /**
     * Solves queries in {@code [startInclusive, endExclusive)}. Safe to call concurrently
     * from multiple worker threads on disjoint index ranges after {@link #buildSpatialIndex}.
     */
    public void solveQueryRange(int startInclusive, int endExclusive){
        ParallelWorldSnapshotData snap = activeSnapshot;
        if(snap == null || cellCount <= 0) return;

        int start = Math.max(0, startInclusive);
        int end = Math.min(queryCount, endExclusive);
        for(int q = start; q < end; q++){
            if(queryKind[q] == QUERY_REPAIR_UNIT){
                solveRepairUnitQuery(snap, q);
            }else{
                solveTurretQuery(snap, q);
            }
        }
    }

    private void solveTurretQuery(ParallelWorldSnapshotData snap, int q){
        int team = queryTeam[q];
        if(team == snap.derelictTeamId){
            resultKind[q] = RESULT_EMPTY_SAFE;
            resultTier[q] = TIER_NONE;
            resultIndex[q] = -1;
            resultEntityId[q] = -1;
            return;
        }

        float x = queryX[q];
        float y = queryY[q];
        float range = queryRange[q];
        float trackRange = queryTrackingRange[q];
        if(Float.isNaN(x) || Float.isInfinite(x)
            || Float.isNaN(y) || Float.isInfinite(y)
            || Float.isNaN(range) || Float.isInfinite(range) || range <= 0f
            || Float.isNaN(trackRange) || Float.isInfinite(trackRange)){
            resultKind[q] = RESULT_UNCERTAIN;
            resultTier[q] = TIER_NONE;
            resultIndex[q] = -1;
            resultEntityId[q] = -1;
            return;
        }

        byte sort = querySort[q];
        byte flags = queryFlags[q];

        boolean targetAir = (flags & QFLAG_TARGET_AIR) != 0;
        boolean targetGround = (flags & QFLAG_TARGET_GROUND) != 0;
        boolean targetBlocks = (flags & QFLAG_TARGET_BLOCKS) != 0;
        boolean targetUnder = (flags & QFLAG_TARGET_UNDER_BLOCKS) != 0;
        boolean targetMissiles = (flags & QFLAG_TARGET_MISSILES) != 0;
        boolean canHeal = (flags & QFLAG_CAN_HEAL) != 0;

        // 1A. Primary range enemy unit (highest priority)
        int unitIdx = findBestEnemyUnit(snap, team, x, y, range, targetAir, targetGround, targetMissiles, sort);
        if(unitIdx >= 0){
            resultKind[q] = RESULT_UNIT;
            resultTier[q] = TIER_PRIMARY_UNIT;
            resultIndex[q] = unitIdx;
            resultEntityId[q] = snap.unitIds[unitIdx];
            return;
        }

        // 1B. Primary range enemy building (guard against an enemy unit stepping into primary range next tick)
        boolean allowBuildings = targetGround && targetBlocks;
        if(allowBuildings){
            int buildIdx = findBestEnemyBuilding(snap, team, x, y, range, targetUnder);
            if(buildIdx >= 0){
                if(hasAnyEnemyUnit(snap, team, x, y, range + NEGATIVE_SAFE_MARGIN, targetAir, targetGround, targetMissiles)){
                    resultKind[q] = RESULT_UNCERTAIN;
                    resultTier[q] = TIER_NONE;
                    resultIndex[q] = -1;
                    resultEntityId[q] = -1;
                }else{
                    resultKind[q] = RESULT_BUILDING;
                    resultTier[q] = TIER_PRIMARY_BUILDING;
                    resultIndex[q] = buildIdx;
                    resultEntityId[q] = snap.buildingIds[buildIdx];
                }
                return;
            }
        }

        // 2. Extended trackingRange retry if trackingRange > range
        float effectiveMaxRange = range;
        if(trackRange > range + 1e-3f){
            effectiveMaxRange = trackRange;
            boolean nearPrimaryEnemy = hasAnyEnemyUnit(snap, team, x, y, range + NEGATIVE_SAFE_MARGIN, targetAir, targetGround, targetMissiles)
                || (allowBuildings && hasAnyEnemyBuilding(snap, team, x, y, range + NEGATIVE_SAFE_MARGIN, targetUnder));

            unitIdx = findBestEnemyUnit(snap, team, x, y, trackRange, targetAir, targetGround, targetMissiles, sort);
            if(unitIdx >= 0){
                if(nearPrimaryEnemy){
                    resultKind[q] = RESULT_UNCERTAIN;
                    resultTier[q] = TIER_NONE;
                    resultIndex[q] = -1;
                    resultEntityId[q] = -1;
                }else{
                    resultKind[q] = RESULT_UNIT;
                    resultTier[q] = TIER_TRACKING_UNIT;
                    resultIndex[q] = unitIdx;
                    resultEntityId[q] = snap.unitIds[unitIdx];
                }
                return;
            }
            if(allowBuildings){
                int buildIdx = findBestEnemyBuilding(snap, team, x, y, trackRange, targetUnder);
                if(buildIdx >= 0){
                    if(nearPrimaryEnemy
                        || hasAnyEnemyUnit(snap, team, x, y, trackRange + NEGATIVE_SAFE_MARGIN, targetAir, targetGround, targetMissiles)){
                        resultKind[q] = RESULT_UNCERTAIN;
                        resultTier[q] = TIER_NONE;
                        resultIndex[q] = -1;
                        resultEntityId[q] = -1;
                    }else{
                        resultKind[q] = RESULT_BUILDING;
                        resultTier[q] = TIER_TRACKING_BUILDING;
                        resultIndex[q] = buildIdx;
                        resultEntityId[q] = snap.buildingIds[buildIdx];
                    }
                    return;
                }
            }
        }

        // 3. Ally healing target if canHeal (only if no enemy is near effectiveMaxRange border)
        float marginRange = effectiveMaxRange + NEGATIVE_SAFE_MARGIN;
        boolean nearEnemyUnit = hasAnyEnemyUnit(snap, team, x, y, marginRange, targetAir, targetGround, targetMissiles);
        boolean nearEnemyBuild = !nearEnemyUnit && allowBuildings && hasAnyEnemyBuilding(snap, team, x, y, marginRange, targetUnder);

        if(canHeal){
            int allyIdx = findClosestDamagedAllyBuilding(snap, team, querySelfEntityId[q], x, y, range);
            if(allyIdx >= 0){
                if(nearEnemyUnit || nearEnemyBuild){
                    resultKind[q] = RESULT_UNCERTAIN;
                    resultTier[q] = TIER_NONE;
                    resultIndex[q] = -1;
                    resultEntityId[q] = -1;
                }else{
                    resultKind[q] = RESULT_BUILDING;
                    resultTier[q] = TIER_ALLY_HEAL;
                    resultIndex[q] = allyIdx;
                    resultEntityId[q] = snap.buildingIds[allyIdx];
                }
                return;
            }
        }

        // 4. Negative-cache safety check: only emit RESULT_EMPTY_SAFE if nothing valid is near the perimeter
        boolean nearDamagedAlly = !nearEnemyUnit && !nearEnemyBuild && canHeal
            && hasAnyDamagedAllyBuilding(snap, team, querySelfEntityId[q], x, y, range + NEGATIVE_SAFE_MARGIN);

        if(!nearEnemyUnit && !nearEnemyBuild && !nearDamagedAlly){
            resultKind[q] = RESULT_EMPTY_SAFE;
        }else{
            resultKind[q] = RESULT_UNCERTAIN;
        }
        resultTier[q] = TIER_NONE;
        resultIndex[q] = -1;
        resultEntityId[q] = -1;
    }

    private void solveRepairUnitQuery(ParallelWorldSnapshotData snap, int q){
        int team = queryTeam[q];
        float x = queryX[q];
        float y = queryY[q];
        float range = queryRange[q];
        if(Float.isNaN(x) || Float.isInfinite(x)
            || Float.isNaN(y) || Float.isInfinite(y)
            || Float.isNaN(range) || Float.isInfinite(range) || range <= 0f){
            resultKind[q] = RESULT_UNCERTAIN;
            resultTier[q] = TIER_NONE;
            resultIndex[q] = -1;
            resultEntityId[q] = -1;
            return;
        }

        int bestIdx = -1;
        float bestDst2 = Float.POSITIVE_INFINITY;
        int bestId = Integer.MAX_VALUE;

        if(indexedUnitCount > 0){
            int gw = gridW;
            int gh = gridH;
            float pad = range + maxUnitHalfHitSize;
            int minCx = clampCell((int)Math.floor((x - pad) * INV_CELL_WORLD_SIZE), gw);
            int maxCx = clampCell((int)Math.floor((x + pad) * INV_CELL_WORLD_SIZE), gw);
            int minCy = clampCell((int)Math.floor((y - pad) * INV_CELL_WORLD_SIZE), gh);
            int maxCy = clampCell((int)Math.floor((y + pad) * INV_CELL_WORLD_SIZE), gh);

            short[] uTeams = snap.unitTeams;
            byte[] uFlags = snap.unitFlags;
            float[] ux = snap.unitX;
            float[] uy = snap.unitY;
            float[] uHit = snap.unitHitSize;
            int[] uIds = snap.unitIds;

            for(int cy = minCy; cy <= maxCy; cy++){
                int rowOff = cy * gw;
                for(int cx = minCx; cx <= maxCx; cx++){
                    int cell = rowOff + cx;
                    int from = unitCellOffsets[cell];
                    int to = unitCellOffsets[cell + 1];
                    for(int k = from; k < to; k++){
                        int idx = sortedUnitIndices[k];
                        if(uTeams[idx] != team) continue;
                        if((uFlags[idx] & ParallelWorldSnapshotData.FLAG_UNIT_DAMAGED) == 0) continue;

                        float dx = ux[idx] - x;
                        float dy = uy[idx] - y;
                        float maxR = range + uHit[idx] * 0.5f;
                        float dst2 = dx * dx + dy * dy;
                        if(!(dst2 < maxR * maxR)) continue;

                        int id = uIds[idx];
                        if(bestIdx < 0 || dst2 < bestDst2 || (dst2 == bestDst2 && id < bestId)){
                            bestIdx = idx;
                            bestDst2 = dst2;
                            bestId = id;
                        }
                    }
                }
            }
        }

        if(bestIdx >= 0){
            resultKind[q] = RESULT_UNIT;
            resultTier[q] = TIER_PRIMARY_UNIT;
            resultIndex[q] = bestIdx;
            resultEntityId[q] = snap.unitIds[bestIdx];
            return;
        }

        // Negative safety check: ANY ally unit (even currently undamaged) within range + margin could take
        // damage next tick before Groups.build.update(), so emit RESULT_EMPTY_SAFE only when no ally is nearby.
        boolean nearAnyAllyUnit = hasAnyAllyUnit(snap, team, x, y, range + NEGATIVE_SAFE_MARGIN);
        resultKind[q] = nearAnyAllyUnit ? RESULT_UNCERTAIN : RESULT_EMPTY_SAFE;
        resultTier[q] = TIER_NONE;
        resultIndex[q] = -1;
        resultEntityId[q] = -1;
    }

    private int findBestEnemyUnit(
        ParallelWorldSnapshotData snap,
        int team,
        float x,
        float y,
        float range,
        boolean targetAir,
        boolean targetGround,
        boolean targetMissiles,
        byte sort
    ){
        if(indexedUnitCount <= 0 || (!targetAir && !targetGround)) return -1;

        int gw = gridW;
        int gh = gridH;
        int derelict = snap.derelictTeamId;
        float pad = range + maxUnitHalfHitSize;
        int minCx = clampCell((int)Math.floor((x - pad) * INV_CELL_WORLD_SIZE), gw);
        int maxCx = clampCell((int)Math.floor((x + pad) * INV_CELL_WORLD_SIZE), gw);
        int minCy = clampCell((int)Math.floor((y - pad) * INV_CELL_WORLD_SIZE), gh);
        int maxCy = clampCell((int)Math.floor((y + pad) * INV_CELL_WORLD_SIZE), gh);

        short[] uTeams = snap.unitTeams;
        byte[] uFlags = snap.unitFlags;
        float[] ux = snap.unitX;
        float[] uy = snap.unitY;
        float[] uHit = snap.unitHitSize;
        float[] uPrio = snap.unitTargetPriority;
        int[] uIds = snap.unitIds;

        int bestIdx = -1;
        float bestCost = 0f;
        float bestPrio = -99999f;
        int bestId = Integer.MAX_VALUE;

        for(int cy = minCy; cy <= maxCy; cy++){
            int rowOff = cy * gw;
            for(int cx = minCx; cx <= maxCx; cx++){
                int cell = rowOff + cx;
                int from = unitCellOffsets[cell];
                int to = unitCellOffsets[cell + 1];
                for(int k = from; k < to; k++){
                    int idx = sortedUnitIndices[k];
                    int ut = uTeams[idx];
                    if(ut == team || ut == derelict) continue;

                    byte f = uFlags[idx];
                    boolean grounded = (f & ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED) != 0;
                    if(grounded){
                        if(!targetGround || (f & ParallelWorldSnapshotData.FLAG_UNIT_TARGETABLE_GROUND) == 0) continue;
                    }else{
                        if(!targetAir || (f & ParallelWorldSnapshotData.FLAG_UNIT_TARGETABLE_AIR) == 0) continue;
                    }
                    if(!targetMissiles && (f & ParallelWorldSnapshotData.FLAG_UNIT_TIMED_KILL) != 0) continue;

                    float dx = ux[idx] - x;
                    float dy = uy[idx] - y;
                    float maxR = range + uHit[idx] * 0.5f;
                    float dst2 = dx * dx + dy * dy;
                    if(!(dst2 < maxR * maxR)) continue;

                    float prio = uPrio[idx];
                    if(bestIdx >= 0 && prio < bestPrio) continue;

                    float cost = computeUnitSortCost(snap, idx, dst2, sort);
                    int id = uIds[idx];
                    if(bestIdx < 0
                        || prio > bestPrio
                        || cost < bestCost
                        || (cost == bestCost && id < bestId)){
                        bestIdx = idx;
                        bestCost = cost;
                        bestPrio = prio;
                        bestId = id;
                    }
                }
            }
        }
        return bestIdx;
    }

    private boolean hasAnyEnemyUnit(
        ParallelWorldSnapshotData snap,
        int team,
        float x,
        float y,
        float range,
        boolean targetAir,
        boolean targetGround,
        boolean targetMissiles
    ){
        if(indexedUnitCount <= 0 || (!targetAir && !targetGround)) return false;

        int gw = gridW;
        int gh = gridH;
        int derelict = snap.derelictTeamId;
        float pad = range + maxUnitHalfHitSize;
        int minCx = clampCell((int)Math.floor((x - pad) * INV_CELL_WORLD_SIZE), gw);
        int maxCx = clampCell((int)Math.floor((x + pad) * INV_CELL_WORLD_SIZE), gw);
        int minCy = clampCell((int)Math.floor((y - pad) * INV_CELL_WORLD_SIZE), gh);
        int maxCy = clampCell((int)Math.floor((y + pad) * INV_CELL_WORLD_SIZE), gh);

        short[] uTeams = snap.unitTeams;
        byte[] uFlags = snap.unitFlags;
        float[] ux = snap.unitX;
        float[] uy = snap.unitY;
        float[] uHit = snap.unitHitSize;

        for(int cy = minCy; cy <= maxCy; cy++){
            int rowOff = cy * gw;
            for(int cx = minCx; cx <= maxCx; cx++){
                int cell = rowOff + cx;
                int from = unitCellOffsets[cell];
                int to = unitCellOffsets[cell + 1];
                for(int k = from; k < to; k++){
                    int idx = sortedUnitIndices[k];
                    int ut = uTeams[idx];
                    if(ut == team || ut == derelict) continue;

                    byte f = uFlags[idx];
                    boolean grounded = (f & ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED) != 0;
                    if(grounded){
                        if(!targetGround || (f & ParallelWorldSnapshotData.FLAG_UNIT_TARGETABLE_GROUND) == 0) continue;
                    }else{
                        if(!targetAir || (f & ParallelWorldSnapshotData.FLAG_UNIT_TARGETABLE_AIR) == 0) continue;
                    }
                    if(!targetMissiles && (f & ParallelWorldSnapshotData.FLAG_UNIT_TIMED_KILL) != 0) continue;

                    float dx = ux[idx] - x;
                    float dy = uy[idx] - y;
                    float maxR = range + uHit[idx] * 0.5f;
                    if(dx * dx + dy * dy < maxR * maxR){
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private boolean hasAnyAllyUnit(ParallelWorldSnapshotData snap, int team, float x, float y, float range){
        if(indexedUnitCount <= 0) return false;
        int gw = gridW;
        int gh = gridH;
        float pad = range + maxUnitHalfHitSize;
        int minCx = clampCell((int)Math.floor((x - pad) * INV_CELL_WORLD_SIZE), gw);
        int maxCx = clampCell((int)Math.floor((x + pad) * INV_CELL_WORLD_SIZE), gw);
        int minCy = clampCell((int)Math.floor((y - pad) * INV_CELL_WORLD_SIZE), gh);
        int maxCy = clampCell((int)Math.floor((y + pad) * INV_CELL_WORLD_SIZE), gh);

        short[] uTeams = snap.unitTeams;
        float[] ux = snap.unitX;
        float[] uy = snap.unitY;
        float[] uHit = snap.unitHitSize;

        for(int cy = minCy; cy <= maxCy; cy++){
            int rowOff = cy * gw;
            for(int cx = minCx; cx <= maxCx; cx++){
                int cell = rowOff + cx;
                int from = unitCellOffsets[cell];
                int to = unitCellOffsets[cell + 1];
                for(int k = from; k < to; k++){
                    int idx = sortedUnitIndices[k];
                    if(uTeams[idx] != team) continue;

                    float dx = ux[idx] - x;
                    float dy = uy[idx] - y;
                    float maxR = range + uHit[idx] * 0.5f;
                    if(dx * dx + dy * dy < maxR * maxR){
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private int findBestEnemyBuilding(
        ParallelWorldSnapshotData snap,
        int team,
        float x,
        float y,
        float range,
        boolean targetUnderBlocks
    ){
        if(indexedBuildingCount <= 0) return -1;

        int gw = gridW;
        int gh = gridH;
        int derelict = snap.derelictTeamId;
        boolean coreCapture = snap.coreCapture;
        float pad = range + maxBuildingHalfHitSize;
        int minCx = clampCell((int)Math.floor((x - pad) * INV_CELL_WORLD_SIZE), gw);
        int maxCx = clampCell((int)Math.floor((x + pad) * INV_CELL_WORLD_SIZE), gw);
        int minCy = clampCell((int)Math.floor((y - pad) * INV_CELL_WORLD_SIZE), gh);
        int maxCy = clampCell((int)Math.floor((y + pad) * INV_CELL_WORLD_SIZE), gh);

        short[] bTeams = snap.buildingTeams;
        byte[] bFlags = snap.buildingFlags;
        float[] bx = snap.buildingX;
        float[] by = snap.buildingY;
        float[] bHit = snap.buildingHitSize;
        float[] bPrio = snap.buildingPriority;
        int[] bIds = snap.buildingIds;

        int bestIdx = -1;
        float bestDist = Float.POSITIVE_INFINITY;
        float bestPrio = Float.NEGATIVE_INFINITY;
        int bestId = Integer.MAX_VALUE;

        for(int cy = minCy; cy <= maxCy; cy++){
            int rowOff = cy * gw;
            for(int cx = minCx; cx <= maxCx; cx++){
                int cell = rowOff + cx;
                int from = buildCellOffsets[cell];
                int to = buildCellOffsets[cell + 1];
                for(int k = from; k < to; k++){
                    int idx = sortedBuildIndices[k];
                    int bt = bTeams[idx];
                    if(bt == team) continue;
                    if(bt == derelict && !coreCapture) continue;

                    byte f = bFlags[idx];
                    if((f & ParallelWorldSnapshotData.FLAG_BUILD_TARGETABLE) == 0) continue;
                    if(!targetUnderBlocks && (f & ParallelWorldSnapshotData.FLAG_BUILD_UNDER_BULLETS) != 0) continue;

                    float dx = bx[idx] - x;
                    float dy = by[idx] - y;
                    float bdst = (float)Math.sqrt(dx * dx + dy * dy) - bHit[idx] * 0.5f;
                    if(!(bdst < range)) continue;

                    float prio = bPrio[idx];
                    if(bestIdx >= 0 && prio < bestPrio) continue;

                    int id = bIds[idx];
                    if(bestIdx < 0
                        || prio > bestPrio
                        || bdst < bestDist
                        || (bdst == bestDist && id < bestId)){
                        bestIdx = idx;
                        bestDist = bdst;
                        bestPrio = prio;
                        bestId = id;
                    }
                }
            }
        }
        return bestIdx;
    }

    private boolean hasAnyEnemyBuilding(
        ParallelWorldSnapshotData snap,
        int team,
        float x,
        float y,
        float range,
        boolean targetUnderBlocks
    ){
        if(indexedBuildingCount <= 0) return false;

        int gw = gridW;
        int gh = gridH;
        int derelict = snap.derelictTeamId;
        boolean coreCapture = snap.coreCapture;
        float pad = range + maxBuildingHalfHitSize;
        int minCx = clampCell((int)Math.floor((x - pad) * INV_CELL_WORLD_SIZE), gw);
        int maxCx = clampCell((int)Math.floor((x + pad) * INV_CELL_WORLD_SIZE), gw);
        int minCy = clampCell((int)Math.floor((y - pad) * INV_CELL_WORLD_SIZE), gh);
        int maxCy = clampCell((int)Math.floor((y + pad) * INV_CELL_WORLD_SIZE), gh);

        short[] bTeams = snap.buildingTeams;
        byte[] bFlags = snap.buildingFlags;
        float[] bx = snap.buildingX;
        float[] by = snap.buildingY;
        float[] bHit = snap.buildingHitSize;

        for(int cy = minCy; cy <= maxCy; cy++){
            int rowOff = cy * gw;
            for(int cx = minCx; cx <= maxCx; cx++){
                int cell = rowOff + cx;
                int from = buildCellOffsets[cell];
                int to = buildCellOffsets[cell + 1];
                for(int k = from; k < to; k++){
                    int idx = sortedBuildIndices[k];
                    int bt = bTeams[idx];
                    if(bt == team) continue;
                    if(bt == derelict && !coreCapture) continue;

                    byte f = bFlags[idx];
                    if((f & ParallelWorldSnapshotData.FLAG_BUILD_TARGETABLE) == 0) continue;
                    if(!targetUnderBlocks && (f & ParallelWorldSnapshotData.FLAG_BUILD_UNDER_BULLETS) != 0) continue;

                    float dx = bx[idx] - x;
                    float dy = by[idx] - y;
                    float bdst = (float)Math.sqrt(dx * dx + dy * dy) - bHit[idx] * 0.5f;
                    if(bdst < range){
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private int findClosestDamagedAllyBuilding(
        ParallelWorldSnapshotData snap,
        int team,
        int selfEntityId,
        float x,
        float y,
        float range
    ){
        if(indexedBuildingCount <= 0) return -1;

        int gw = gridW;
        int gh = gridH;
        float pad = range + maxBuildingHalfHitSize;
        int minCx = clampCell((int)Math.floor((x - pad) * INV_CELL_WORLD_SIZE), gw);
        int maxCx = clampCell((int)Math.floor((x + pad) * INV_CELL_WORLD_SIZE), gw);
        int minCy = clampCell((int)Math.floor((y - pad) * INV_CELL_WORLD_SIZE), gh);
        int maxCy = clampCell((int)Math.floor((y + pad) * INV_CELL_WORLD_SIZE), gh);

        short[] bTeams = snap.buildingTeams;
        byte[] bFlags = snap.buildingFlags;
        float[] bx = snap.buildingX;
        float[] by = snap.buildingY;
        float[] bHit = snap.buildingHitSize;
        int[] bIds = snap.buildingIds;

        int bestIdx = -1;
        float bestDist = Float.POSITIVE_INFINITY;
        int bestId = Integer.MAX_VALUE;

        for(int cy = minCy; cy <= maxCy; cy++){
            int rowOff = cy * gw;
            for(int cx = minCx; cx <= maxCx; cx++){
                int cell = rowOff + cx;
                int from = buildCellOffsets[cell];
                int to = buildCellOffsets[cell + 1];
                for(int k = from; k < to; k++){
                    int idx = sortedBuildIndices[k];
                    if(bTeams[idx] != team) continue;
                    byte f = bFlags[idx];
                    if((f & ParallelWorldSnapshotData.FLAG_BUILD_DAMAGED) == 0) continue;
                    if((f & ParallelWorldSnapshotData.FLAG_BUILD_TARGETABLE) == 0) continue;

                    int id = bIds[idx];
                    if(id == selfEntityId) continue;

                    float dx = bx[idx] - x;
                    float dy = by[idx] - y;
                    float bdst = (float)Math.sqrt(dx * dx + dy * dy) - bHit[idx] * 0.5f;
                    if(!(bdst < range)) continue;

                    if(bestIdx < 0 || bdst < bestDist || (bdst == bestDist && id < bestId)){
                        bestIdx = idx;
                        bestDist = bdst;
                        bestId = id;
                    }
                }
            }
        }
        return bestIdx;
    }

    private boolean hasAnyDamagedAllyBuilding(
        ParallelWorldSnapshotData snap,
        int team,
        int selfEntityId,
        float x,
        float y,
        float range
    ){
        if(indexedBuildingCount <= 0) return false;

        int gw = gridW;
        int gh = gridH;
        float pad = range + maxBuildingHalfHitSize;
        int minCx = clampCell((int)Math.floor((x - pad) * INV_CELL_WORLD_SIZE), gw);
        int maxCx = clampCell((int)Math.floor((x + pad) * INV_CELL_WORLD_SIZE), gw);
        int minCy = clampCell((int)Math.floor((y - pad) * INV_CELL_WORLD_SIZE), gh);
        int maxCy = clampCell((int)Math.floor((y + pad) * INV_CELL_WORLD_SIZE), gh);

        short[] bTeams = snap.buildingTeams;
        byte[] bFlags = snap.buildingFlags;
        float[] bx = snap.buildingX;
        float[] by = snap.buildingY;
        float[] bHit = snap.buildingHitSize;
        int[] bIds = snap.buildingIds;

        for(int cy = minCy; cy <= maxCy; cy++){
            int rowOff = cy * gw;
            for(int cx = minCx; cx <= maxCx; cx++){
                int cell = rowOff + cx;
                int from = buildCellOffsets[cell];
                int to = buildCellOffsets[cell + 1];
                for(int k = from; k < to; k++){
                    int idx = sortedBuildIndices[k];
                    if(bTeams[idx] != team) continue;
                    byte f = bFlags[idx];
                    if((f & ParallelWorldSnapshotData.FLAG_BUILD_DAMAGED) == 0) continue;
                    if((f & ParallelWorldSnapshotData.FLAG_BUILD_TARGETABLE) == 0) continue;
                    if(bIds[idx] == selfEntityId) continue;

                    float dx = bx[idx] - x;
                    float dy = by[idx] - y;
                    float bdst = (float)Math.sqrt(dx * dx + dy * dy) - bHit[idx] * 0.5f;
                    if(bdst < range){
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public static float computeUnitSortCost(ParallelWorldSnapshotData snap, int unitIdx, float dst2, byte sort){
        switch(sort){
            case SORT_FARTHEST:
                return -dst2;
            case SORT_STRONGEST:
                return -snap.unitMaxHealth[unitIdx] + dst2 / 6400f;
            case SORT_WEAKEST:
                return snap.unitMaxHealth[unitIdx] + dst2 / 6400f;
            case SORT_MOST_ARMOR:
                return -snap.unitArmor[unitIdx] + dst2 / 6400f;
            case SORT_LEAST_ARMOR:
                return snap.unitArmor[unitIdx] + dst2 / 6400f;
            case SORT_MOST_SHIELD:
                return -snap.unitShield[unitIdx] + dst2 / 6400f;
            case SORT_LEAST_SHIELD:
                return snap.unitShield[unitIdx] + dst2 / 6400f;
            case SORT_CLOSEST:
            default:
                return dst2;
        }
    }

    private static int toCellIndex(float worldX, float worldY, int gw, int gh){
        int cx = clampCell((int)Math.floor(worldX * INV_CELL_WORLD_SIZE), gw);
        int cy = clampCell((int)Math.floor(worldY * INV_CELL_WORLD_SIZE), gh);
        return cy * gw + cx;
    }

    private static int clampCell(int c, int maxExclusive){
        if(c < 0) return 0;
        if(c >= maxExclusive) return maxExclusive - 1;
        return c;
    }

    public void reset(){
        queryCount = 0;
        gridW = 0;
        gridH = 0;
        cellCount = 0;
        indexedUnitCount = 0;
        indexedBuildingCount = 0;
        maxUnitHalfHitSize = 0f;
        maxBuildingHalfHitSize = 0f;
        activeSnapshot = null;

        if(querySelfBuildingIndex.length > SHRINK_QUERY_THRESHOLD){
            querySelfBuildingIndex = new int[INITIAL_QUERY_CAPACITY];
            querySelfEntityId = new int[INITIAL_QUERY_CAPACITY];
            queryTeam = new short[INITIAL_QUERY_CAPACITY];
            queryX = new float[INITIAL_QUERY_CAPACITY];
            queryY = new float[INITIAL_QUERY_CAPACITY];
            queryRange = new float[INITIAL_QUERY_CAPACITY];
            queryTrackingRange = new float[INITIAL_QUERY_CAPACITY];
            queryKind = new byte[INITIAL_QUERY_CAPACITY];
            querySort = new byte[INITIAL_QUERY_CAPACITY];
            queryFlags = new byte[INITIAL_QUERY_CAPACITY];
            resultKind = new byte[INITIAL_QUERY_CAPACITY];
            resultTier = new byte[INITIAL_QUERY_CAPACITY];
            resultIndex = new int[INITIAL_QUERY_CAPACITY];
            resultEntityId = new int[INITIAL_QUERY_CAPACITY];
        }
    }

    private static int[] copyInt(int[] src, int len, int newCap){
        int[] out = new int[newCap];
        if(len > 0) System.arraycopy(src, 0, out, 0, len);
        return out;
    }

    private static short[] copyShort(short[] src, int len, int newCap){
        short[] out = new short[newCap];
        if(len > 0) System.arraycopy(src, 0, out, 0, len);
        return out;
    }

    private static float[] copyFloat(float[] src, int len, int newCap){
        float[] out = new float[newCap];
        if(len > 0) System.arraycopy(src, 0, out, 0, len);
        return out;
    }

    private static byte[] copyByte(byte[] src, int len, int newCap){
        byte[] out = new byte[newCap];
        if(len > 0) System.arraycopy(src, 0, out, 0, len);
        return out;
    }
}
