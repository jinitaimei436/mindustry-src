package mindustry.ai.tactical;

import java.util.*;

/**
 * Layer 1: Pure-Java 4x4 downsampled tactical battlefield perception grid.
 *
 * Uses preallocated front/back primitive buffers so world scanning can be sliced across
 * multiple frames without exposing half-built heatmaps or allocating per-frame garbage.
 *
 * Strictly compatible with Android minSdk = 21 (no API 24+ collection or math helpers).
 */
public class TacticalFieldGrid{
    /** Number of Mindustry tiles per coarse tactical cell side (4x4 tiles = 32x32 world units). */
    public static final int CELL_TILES = 4;
    /** World units per tile in Mindustry (Vars.tilesize = 8). */
    public static final float TILE_SIZE = 8f;
    /** World units per coarse tactical cell side. */
    public static final float CELL_WORLD_SIZE = CELL_TILES * TILE_SIZE;

    /** Strategic high-value target weights (shared with world scanner & M2 commander). */
    public static final float VALUE_CONSTRUCTING_CORE = 160f;
    public static final float VALUE_POWER_HUB = 130f;
    public static final float VALUE_CORE = 130f;
    public static final float VALUE_REACTOR = 105f;
    public static final float VALUE_GENERATOR = 85f;
    public static final float VALUE_TROOP_LAUNCH_PAD = 90f;
    public static final float VALUE_ADVANCED_CONVEYOR_PORT = 88f;
    public static final float VALUE_LAUNCH_PAD = 80f;
    public static final float VALUE_SUPPORT_DEFENSE = 70f;
    public static final float VALUE_BASIC_CONVEYOR_PORT = 65f;
    public static final float VALUE_UNIT_FACTORY = 55f;

    /** Splash radius threshold (world units) above which a turret flags AOE spread hazard. */
    public static final float AOE_SPLASH_RADIUS_THRESHOLD = 16f;

    private int tileWidth;
    private int tileHeight;
    private int gridWidth;
    private int gridHeight;
    private int cellCount;

    // Front (read-only snapshot for pathfinder, commander, and unit micro)
    private float[] frontGroundThreat = new float[0];
    private float[] frontAirThreat = new float[0];
    private float[] frontMobileHostileThreat = new float[0];
    private float[] frontFriendlyDefense = new float[0];
    private float[] frontTargetValue = new float[0];
    private float[] frontBreachCost = new float[0];
    private float[] frontBaitSuspicion = new float[0];
    private byte[] frontAoeHazard = new byte[0];
    private byte[] frontCellFlags = new byte[0];

    // Back (incrementally written during time-sliced refresh, swapped on commit)
    private float[] backGroundThreat = new float[0];
    private float[] backAirThreat = new float[0];
    private float[] backMobileHostileThreat = new float[0];
    private float[] backFriendlyDefense = new float[0];
    private float[] backTargetValue = new float[0];
    private float[] backBreachCost = new float[0];
    private float[] backBaitSuspicion = new float[0];
    private byte[] backAoeHazard = new byte[0];
    private byte[] backCellFlags = new byte[0];

    /** Persistent meat-grinder casualty memory grid (exponentially decayed over time). */
    private float[] casualtyMemory = new float[0];
    /** Persistent recent hostile damage heat on AI's own cores/frontline buildings (fast decay). */
    private float[] friendlyDamageHeat = new float[0];
    /** Persistent player wall/building churn heat for detecting wall-juggling & bait funnels (M4). */
    private float[] buildChurnHeat = new float[0];
    /** Per-cell bitmask tracking recent placement (bit 1) vs break (bit 2) to detect true oscillation. */
    private byte[] buildChurnFlags = new byte[0];

    private int revision = 0;
    private boolean hasCommittedSnapshot = false;
    private boolean hasAnyCasualty = false;
    private boolean hasAnyFriendlyDamage = false;
    private boolean hasAnyBuildChurn = false;

    /**
     * Ensures all buffers match the given map tile dimensions.
     * Reuses existing arrays when capacity is sufficient to avoid GC churn.
     */
    public void resize(int mapTileWidth, int mapTileHeight){
        int safeW = Math.max(1, mapTileWidth);
        int safeH = Math.max(1, mapTileHeight);
        int gw = (safeW + CELL_TILES - 1) / CELL_TILES;
        int gh = (safeH + CELL_TILES - 1) / CELL_TILES;
        int needed = gw * gh;

        this.tileWidth = safeW;
        this.tileHeight = safeH;
        this.gridWidth = gw;
        this.gridHeight = gh;
        this.cellCount = needed;

        if(frontGroundThreat.length < needed){
            frontGroundThreat = new float[needed];
            frontAirThreat = new float[needed];
            frontMobileHostileThreat = new float[needed];
            frontFriendlyDefense = new float[needed];
            frontTargetValue = new float[needed];
            frontBreachCost = new float[needed];
            frontBaitSuspicion = new float[needed];
            frontAoeHazard = new byte[needed];
            frontCellFlags = new byte[needed];

            backGroundThreat = new float[needed];
            backAirThreat = new float[needed];
            backMobileHostileThreat = new float[needed];
            backFriendlyDefense = new float[needed];
            backTargetValue = new float[needed];
            backBreachCost = new float[needed];
            backBaitSuspicion = new float[needed];
            backAoeHazard = new byte[needed];
            backCellFlags = new byte[needed];

            casualtyMemory = new float[needed];
            friendlyDamageHeat = new float[needed];
            buildChurnHeat = new float[needed];
            buildChurnFlags = new byte[needed];
        }

        clearAll();
    }

    /** Clears both front/back buffers, casualty memory, damage heat, and bait churn (used on map load / reset). */
    public void clearAll(){
        if(cellCount <= 0) return;
        Arrays.fill(frontGroundThreat, 0, cellCount, 0f);
        Arrays.fill(frontAirThreat, 0, cellCount, 0f);
        Arrays.fill(frontMobileHostileThreat, 0, cellCount, 0f);
        Arrays.fill(frontFriendlyDefense, 0, cellCount, 0f);
        Arrays.fill(frontTargetValue, 0, cellCount, 0f);
        Arrays.fill(frontBreachCost, 0, cellCount, 0f);
        Arrays.fill(frontBaitSuspicion, 0, cellCount, 0f);
        Arrays.fill(frontAoeHazard, 0, cellCount, TacticalDomain.AOE_NONE);
        Arrays.fill(frontCellFlags, 0, cellCount, (byte)TacticalDomain.PASS_AIR);

        Arrays.fill(backGroundThreat, 0, cellCount, 0f);
        Arrays.fill(backAirThreat, 0, cellCount, 0f);
        Arrays.fill(backMobileHostileThreat, 0, cellCount, 0f);
        Arrays.fill(backFriendlyDefense, 0, cellCount, 0f);
        Arrays.fill(backTargetValue, 0, cellCount, 0f);
        Arrays.fill(backBreachCost, 0, cellCount, 0f);
        Arrays.fill(backBaitSuspicion, 0, cellCount, 0f);
        Arrays.fill(backAoeHazard, 0, cellCount, TacticalDomain.AOE_NONE);
        Arrays.fill(backCellFlags, 0, cellCount, (byte)TacticalDomain.PASS_AIR);

        Arrays.fill(casualtyMemory, 0, cellCount, 0f);
        Arrays.fill(friendlyDamageHeat, 0, cellCount, 0f);
        Arrays.fill(buildChurnHeat, 0, cellCount, 0f);
        Arrays.fill(buildChurnFlags, 0, cellCount, (byte)0);
        revision = 0;
        hasCommittedSnapshot = false;
        hasAnyCasualty = false;
        hasAnyFriendlyDamage = false;
        hasAnyBuildChurn = false;
    }

    /** Prepares the back buffer for a fresh full time-sliced world scan. */
    public void beginBackBufferWrite(){
        beginBackBufferWrite(false, false);
    }

    /**
     * Prepares the back buffer for a fresh scan, optionally preserving committed terrain flags/breach costs
     * (for dirty-cell incremental updates) and/or committed friendly defense coverage.
     */
    public void beginBackBufferWrite(boolean preserveTerrain, boolean preserveFriendlyDefense){
        if(cellCount <= 0) return;
        Arrays.fill(backGroundThreat, 0, cellCount, 0f);
        Arrays.fill(backAirThreat, 0, cellCount, 0f);
        Arrays.fill(backMobileHostileThreat, 0, cellCount, 0f);
        Arrays.fill(backTargetValue, 0, cellCount, 0f);
        Arrays.fill(backBaitSuspicion, 0, cellCount, 0f);
        Arrays.fill(backAoeHazard, 0, cellCount, TacticalDomain.AOE_NONE);

        if(preserveFriendlyDefense && hasCommittedSnapshot){
            System.arraycopy(frontFriendlyDefense, 0, backFriendlyDefense, 0, cellCount);
        }else{
            Arrays.fill(backFriendlyDefense, 0, cellCount, 0f);
        }

        if(preserveTerrain && hasCommittedSnapshot){
            System.arraycopy(frontCellFlags, 0, backCellFlags, 0, cellCount);
            System.arraycopy(frontBreachCost, 0, backBreachCost, 0, cellCount);
        }else{
            Arrays.fill(backBreachCost, 0, cellCount, 0f);
            Arrays.fill(backCellFlags, 0, cellCount, (byte)TacticalDomain.PASS_AIR);
        }
    }

    /**
     * Re-zeroes only the dynamic back-buffer layers (threat, mobile threat, target value,
     * bait suspicion, AOE hazard, and optionally friendly defense) while preserving
     * {@code backCellFlags} and {@code backBreachCost} already populated during the terrain phase.
     */
    public void resetBackDynamicLayers(boolean preserveFriendlyDefense){
        if(cellCount <= 0) return;
        Arrays.fill(backGroundThreat, 0, cellCount, 0f);
        Arrays.fill(backAirThreat, 0, cellCount, 0f);
        Arrays.fill(backMobileHostileThreat, 0, cellCount, 0f);
        Arrays.fill(backTargetValue, 0, cellCount, 0f);
        Arrays.fill(backBaitSuspicion, 0, cellCount, 0f);
        Arrays.fill(backAoeHazard, 0, cellCount, TacticalDomain.AOE_NONE);

        if(preserveFriendlyDefense && hasCommittedSnapshot){
            System.arraycopy(frontFriendlyDefense, 0, backFriendlyDefense, 0, cellCount);
        }else{
            Arrays.fill(backFriendlyDefense, 0, cellCount, 0f);
        }
    }

    /** Swaps front and back buffers in O(1) after computing M4 bait/pocket suspicion scores. */
    public void commitBackBuffer(){
        prepareBackBaitSuspicion(true);
        swapBuffers();
    }

    /** Computes M4 bait suspicion and swaps buffers, optionally reusing previous bait scores on alternating cycles. */
    public void commitBackBuffer(boolean recomputeBait){
        prepareBackBaitSuspicion(recomputeBait);
        swapBuffers();
    }

    /**
     * Populates {@code backBaitSuspicion} without swapping front/back buffers.
     * Safe to invoke from a Render-Overlap worker thread when no concurrent resize/clear occurs.
     */
    public void prepareBackBaitSuspicion(boolean recomputeBait){
        if(cellCount <= 0) return;
        if(recomputeBait || !hasCommittedSnapshot){
            computeBackBaitSuspicion();
        }else{
            System.arraycopy(frontBaitSuspicion, 0, backBaitSuspicion, 0, cellCount);
        }
    }

    /**
     * Main-thread O(1) commit for a back buffer already finalized by {@link #prepareBackBaitSuspicion(boolean)}.
     */
    public void commitPreparedBackBuffer(){
        if(cellCount <= 0) return;
        swapBuffers();
    }

    private void swapBuffers(){
        float[] tmpF;
        byte[] tmpB;

        tmpF = frontGroundThreat; frontGroundThreat = backGroundThreat; backGroundThreat = tmpF;
        tmpF = frontAirThreat; frontAirThreat = backAirThreat; backAirThreat = tmpF;
        tmpF = frontMobileHostileThreat; frontMobileHostileThreat = backMobileHostileThreat; backMobileHostileThreat = tmpF;
        tmpF = frontFriendlyDefense; frontFriendlyDefense = backFriendlyDefense; backFriendlyDefense = tmpF;
        tmpF = frontTargetValue; frontTargetValue = backTargetValue; backTargetValue = tmpF;
        tmpF = frontBreachCost; frontBreachCost = backBreachCost; backBreachCost = tmpF;
        tmpF = frontBaitSuspicion; frontBaitSuspicion = backBaitSuspicion; backBaitSuspicion = tmpF;
        tmpB = frontAoeHazard; frontAoeHazard = backAoeHazard; backAoeHazard = tmpB;
        tmpB = frontCellFlags; frontCellFlags = backCellFlags; backCellFlags = tmpB;

        revision++;
        hasCommittedSnapshot = true;
    }

    /**
     * Combines persistent player wall-juggling churn heat with geometric killbox/pocket topology
     * (open low-wall corridor flanked by hostile walls and intense crossfire/AOE) into backBaitSuspicion.
     */
    private void computeBackBaitSuspicion(){
        if(cellCount <= 0) return;
        for(int cy = 0; cy < gridHeight; cy++){
            int rowBase = cy * gridWidth;
            for(int cx = 0; cx < gridWidth; cx++){
                int i = rowBase + cx;
                float suspicion = buildChurnHeat[i];

                // Geometric pocket-trap signature: open passable corridor inside heavy crossfire flanked by walls
                byte flags = backCellFlags[i];
                boolean openGround = (flags & TacticalDomain.PASS_GROUND) != 0
                    && (flags & TacticalDomain.FLAG_HOSTILE_WALL) == 0;
                if(openGround){
                    float localFire = backGroundThreat[i];
                    if(localFire >= 70f){
                        int adjacentWallSides = 0;
                        if(cx > 0 && (backCellFlags[i - 1] & TacticalDomain.FLAG_HOSTILE_WALL) != 0) adjacentWallSides++;
                        if(cx + 1 < gridWidth && (backCellFlags[i + 1] & TacticalDomain.FLAG_HOSTILE_WALL) != 0) adjacentWallSides++;
                        if(cy > 0 && (backCellFlags[i - gridWidth] & TacticalDomain.FLAG_HOSTILE_WALL) != 0) adjacentWallSides++;
                        if(cy + 1 < gridHeight && (backCellFlags[i + gridWidth] & TacticalDomain.FLAG_HOSTILE_WALL) != 0) adjacentWallSides++;

                        if(adjacentWallSides >= 2){
                            float pocket = Math.min(55f, (localFire - 50f) * 0.22f + adjacentWallSides * 8f);
                            if((backAoeHazard[i] & TacticalDomain.AOE_GROUND) != 0){
                                pocket += 18f;
                            }
                            suspicion += pocket;
                        }
                    }
                }
                backBaitSuspicion[i] = Math.min(250f, suspicion);
            }
        }
    }

    // ==================== BACK-BUFFER WRITE APIS ====================

    /** Sets coarse cell passability & wall flags directly in the back buffer. */
    public void setBackCellFlags(int cx, int cy, int flags){
        if(!inBounds(cx, cy)) return;
        backCellFlags[idx(cx, cy)] = (byte)(flags | TacticalDomain.PASS_AIR);
    }

    /** Sets breach cost (scaled from hostile building HP) for a coarse cell in the back buffer. */
    public void setBackBreachCost(int cx, int cy, float cost){
        if(!inBounds(cx, cy)) return;
        backBreachCost[idx(cx, cy)] = Math.max(0f, cost);
    }

    /** Adds breach cost to a coarse cell and marks the hostile wall bit in the back buffer. */
    public void addBackBreachWall(int cx, int cy, float extraCost){
        if(!inBounds(cx, cy) || extraCost <= 0f) return;
        int i = idx(cx, cy);
        backBreachCost[i] += extraCost;
        backCellFlags[i] = (byte)((backCellFlags[i] & 0xFF) | TacticalDomain.FLAG_HOSTILE_WALL);
    }

    /**
     * Rasterizes a turret or combat unit's effective threat disc into the back buffer.
     * Adds a 1-cell safety buffer beyond {@code worldRange} so pathfinding naturally hugs
     * outside real firing range, with smooth sqrt-free center-weighted falloff.
     */
    public void stampBackThreatCircle(
        float worldX,
        float worldY,
        float worldRange,
        float groundDps,
        float airDps,
        boolean groundAoe,
        boolean airAoe
    ){
        if(cellCount <= 0) return;
        if(groundDps <= 0.001f && airDps <= 0.001f) return;

        float effectiveRange = Math.max(CELL_WORLD_SIZE, worldRange + CELL_WORLD_SIZE);
        int centerCx = worldToCellX(worldX);
        int centerCy = worldToCellY(worldY);
        int span = (int)Math.ceil(effectiveRange / CELL_WORLD_SIZE);

        int minX = Math.max(0, centerCx - span);
        int maxX = Math.min(gridWidth - 1, centerCx + span);
        int minY = Math.max(0, centerCy - span);
        int maxY = Math.min(gridHeight - 1, centerCy + span);

        float rangeSq = effectiveRange * effectiveRange;
        float invRangeSq = 1f / rangeSq;
        float strictRange = worldRange + CELL_WORLD_SIZE * 0.5f;
        float strictRangeSq = Math.max(CELL_WORLD_SIZE * CELL_WORLD_SIZE, strictRange * strictRange);
        byte aoeBits = (byte)((groundAoe ? TacticalDomain.AOE_GROUND : 0) | (airAoe ? TacticalDomain.AOE_AIR : 0));
        boolean hasGround = groundDps > 0.001f;
        boolean hasAir = airDps > 0.001f;

        for(int cy = minY; cy <= maxY; cy++){
            float dy = cellToWorldY(cy) - worldY;
            float dySq = dy * dy;
            int rowBase = cy * gridWidth;

            for(int cx = minX; cx <= maxX; cx++){
                float dx = cellToWorldX(cx) - worldX;
                float dSq = dx * dx + dySq;
                if(dSq > rangeSq) continue;

                // Smooth sqrt-free falloff: 1.0 at center -> 0.55 at range edge
                float weight = 1.0f - 0.45f * (dSq * invRangeSq);
                int i = rowBase + cx;

                if(hasGround){
                    backGroundThreat[i] += groundDps * weight;
                }
                if(hasAir){
                    backAirThreat[i] += airDps * weight;
                }
                if(aoeBits != 0 && dSq <= strictRangeSq){
                    backAoeHazard[i] = (byte)((backAoeHazard[i] & 0xFF) | (aoeBits & 0xFF));
                }
            }
        }
    }

    /**
     * Single-pass rasterization of a living hostile combat unit's threat disc into both
     * domain threat maps and {@code mobileHostileThreat} without redundant nested loops or sqrt.
     */
    public void stampBackMobileThreatCircle(
        float worldX,
        float worldY,
        float worldRange,
        float groundDps,
        float airDps
    ){
        if(cellCount <= 0) return;
        float peakDps = Math.max(groundDps, airDps);
        if(peakDps <= 0.001f) return;

        float effectiveRange = Math.max(CELL_WORLD_SIZE, worldRange + CELL_WORLD_SIZE);
        float mobileRange = Math.max(CELL_WORLD_SIZE, worldRange + CELL_WORLD_SIZE * 0.5f);
        int centerCx = worldToCellX(worldX);
        int centerCy = worldToCellY(worldY);
        int span = (int)Math.ceil(effectiveRange / CELL_WORLD_SIZE);

        int minX = Math.max(0, centerCx - span);
        int maxX = Math.min(gridWidth - 1, centerCx + span);
        int minY = Math.max(0, centerCy - span);
        int maxY = Math.min(gridHeight - 1, centerCy + span);

        float rangeSq = effectiveRange * effectiveRange;
        float invRangeSq = 1f / rangeSq;
        float mobileRangeSq = mobileRange * mobileRange;
        float invMobileRangeSq = 1f / mobileRangeSq;
        boolean hasGround = groundDps > 0.001f;
        boolean hasAir = airDps > 0.001f;

        for(int cy = minY; cy <= maxY; cy++){
            float dy = cellToWorldY(cy) - worldY;
            float dySq = dy * dy;
            int rowBase = cy * gridWidth;

            for(int cx = minX; cx <= maxX; cx++){
                float dx = cellToWorldX(cx) - worldX;
                float dSq = dx * dx + dySq;
                if(dSq > rangeSq) continue;

                int i = rowBase + cx;
                float weight = 1.0f - 0.45f * (dSq * invRangeSq);
                if(hasGround){
                    backGroundThreat[i] += groundDps * weight;
                }
                if(hasAir){
                    backAirThreat[i] += airDps * weight;
                }
                if(dSq <= mobileRangeSq){
                    float mWeight = 1.0f - 0.45f * (dSq * invMobileRangeSq);
                    backMobileHostileThreat[i] += peakDps * mWeight;
                }
            }
        }
    }

    /**
     * Rasterizes the AI team's own active turret fire coverage into the back {@code friendlyDefense}
     * heatmap so defending squads know where intact fortified lines stand around each AI core.
     */
    public void stampBackFriendlyDefenseCircle(float worldX, float worldY, float worldRange, float dps){
        if(cellCount <= 0 || dps <= 0.001f) return;

        float effectiveRange = Math.max(CELL_WORLD_SIZE, worldRange);
        int centerCx = worldToCellX(worldX);
        int centerCy = worldToCellY(worldY);
        int span = (int)Math.ceil(effectiveRange / CELL_WORLD_SIZE);

        int minX = Math.max(0, centerCx - span);
        int maxX = Math.min(gridWidth - 1, centerCx + span);
        int minY = Math.max(0, centerCy - span);
        int maxY = Math.min(gridHeight - 1, centerCy + span);

        float rangeSq = effectiveRange * effectiveRange;
        float invRangeSq = 1f / rangeSq;

        for(int cy = minY; cy <= maxY; cy++){
            float dy = cellToWorldY(cy) - worldY;
            float dySq = dy * dy;
            int rowBase = cy * gridWidth;

            for(int cx = minX; cx <= maxX; cx++){
                float dx = cellToWorldX(cx) - worldX;
                float dSq = dx * dx + dySq;
                if(dSq > rangeSq) continue;

                float weight = 1.0f - 0.5f * (dSq * invRangeSq);
                backFriendlyDefense[rowBase + cx] += dps * weight;
            }
        }
    }

    /** Adds strategic high-value target weight at the given world coordinate in the back buffer. */
    public void addBackTargetValue(float worldX, float worldY, float value){
        if(cellCount <= 0 || value <= 0f) return;
        int cx = worldToCellX(worldX);
        int cy = worldToCellY(worldY);
        if(inBounds(cx, cy)){
            backTargetValue[idx(cx, cy)] += value;
        }
    }

    /** Pure helper mapping unit tier (T0..T5) to strategic target value for survivor hunting. */
    public static float unitTierTargetValue(int tier){
        switch(tier){
            case 1: return 15f;
            case 2: return 25f;
            case 3: return 40f;
            case 4: return 65f;
            case 5: return 90f;
            default: return tier > 5 ? 90f : 0f;
        }
    }

    // ==================== CASUALTY MEMORY (LIVE PERSISTENT) ====================

    /**
     * Records a friendly-to-AI unit death at world coordinates into the casualty memory grid.
     * Stamps 100% into the death cell and 35% into its 8 neighbors to mark kill zones.
     */
    public void recordCasualty(float worldX, float worldY, float penalty){
        if(cellCount <= 0 || penalty <= 0f) return;
        int cx = worldToCellX(worldX);
        int cy = worldToCellY(worldY);
        if(!inBounds(cx, cy)) return;

        hasAnyCasualty = true;
        int centerIdx = idx(cx, cy);
        casualtyMemory[centerIdx] = Math.min(2000f, casualtyMemory[centerIdx] + penalty);

        float neighborPenalty = penalty * 0.35f;
        for(int dy = -1; dy <= 1; dy++){
            int ny = cy + dy;
            if(ny < 0 || ny >= gridHeight) continue;
            int rowBase = ny * gridWidth;
            for(int dx = -1; dx <= 1; dx++){
                if(dx == 0 && dy == 0) continue;
                int nx = cx + dx;
                if(nx < 0 || nx >= gridWidth) continue;
                int ni = rowBase + nx;
                casualtyMemory[ni] = Math.min(2000f, casualtyMemory[ni] + neighborPenalty);
            }
        }
    }

    /** Exponentially decays casualty memory across the map (e.g. factor = 0.965f every 0.5s). */
    public void decayCasualties(float factor){
        if(cellCount <= 0 || !hasAnyCasualty) return;
        float clamped = Math.max(0f, Math.min(1f, factor));
        boolean anyLeft = false;
        for(int i = 0; i < cellCount; i++){
            float cur = casualtyMemory[i];
            if(cur == 0f) continue;
            float v = cur * clamped;
            if(v < 0.1f){
                casualtyMemory[i] = 0f;
            }else{
                casualtyMemory[i] = v;
                anyLeft = true;
            }
        }
        hasAnyCasualty = anyLeft;
    }

    /**
     * Records recent hostile weapon damage inflicted on an AI-owned core, turret, wall, or base
     * structure. Stamps 100% into the hit cell and 35% into its 8 neighbors for multi-core alerts.
     */
    public void recordFriendlyDamage(float worldX, float worldY, float heat){
        if(cellCount <= 0 || heat <= 0f) return;
        int cx = worldToCellX(worldX);
        int cy = worldToCellY(worldY);
        if(!inBounds(cx, cy)) return;

        hasAnyFriendlyDamage = true;
        int centerIdx = idx(cx, cy);
        friendlyDamageHeat[centerIdx] = Math.min(3000f, friendlyDamageHeat[centerIdx] + heat);

        float neighborHeat = heat * 0.35f;
        for(int dy = -1; dy <= 1; dy++){
            int ny = cy + dy;
            if(ny < 0 || ny >= gridHeight) continue;
            int rowBase = ny * gridWidth;
            for(int dx = -1; dx <= 1; dx++){
                if(dx == 0 && dy == 0) continue;
                int nx = cx + dx;
                if(nx < 0 || nx >= gridWidth) continue;
                int ni = rowBase + nx;
                friendlyDamageHeat[ni] = Math.min(3000f, friendlyDamageHeat[ni] + neighborHeat);
            }
        }
    }

    /** Exponentially decays recent friendly-building damage heat across the map. */
    public void decayFriendlyDamage(float factor){
        if(cellCount <= 0 || !hasAnyFriendlyDamage) return;
        float clamped = Math.max(0f, Math.min(1f, factor));
        boolean anyLeft = false;
        for(int i = 0; i < cellCount; i++){
            float cur = friendlyDamageHeat[i];
            if(cur == 0f) continue;
            float v = cur * clamped;
            if(v < 0.25f){
                friendlyDamageHeat[i] = 0f;
            }else{
                friendlyDamageHeat[i] = v;
                anyLeft = true;
            }
        }
        hasAnyFriendlyDamage = anyLeft;
    }

    /**
     * Records a hostile player building placement or deconstruction event with oscillation detection.
     * A single normal build only leaves mild baseline heat (~22%), whereas toggling between build
     * and break in the same cell (true wall-juggling) spikes churn heat strongly (~2.2x).
     */
    public void recordBuildChurnEvent(float worldX, float worldY, boolean breaking, float baseHeat){
        if(cellCount <= 0 || baseHeat <= 0f) return;
        int cx = worldToCellX(worldX);
        int cy = worldToCellY(worldY);
        if(!inBounds(cx, cy)) return;

        int centerIdx = idx(cx, cy);
        byte actionBit = (byte)(breaking ? 2 : 1);
        byte oppositeBit = (byte)(breaking ? 1 : 2);
        boolean oscillated = ((buildChurnFlags[centerIdx] & oppositeBit) != 0) && buildChurnHeat[centerIdx] >= 1.5f;

        // Also check immediate 4-neighbors so toggling two adjacent tiles still registers as wall juggling
        if(!oscillated){
            if(cx > 0 && (buildChurnFlags[centerIdx - 1] & oppositeBit) != 0 && buildChurnHeat[centerIdx - 1] >= 1.5f) oscillated = true;
            else if(cx + 1 < gridWidth && (buildChurnFlags[centerIdx + 1] & oppositeBit) != 0 && buildChurnHeat[centerIdx + 1] >= 1.5f) oscillated = true;
            else if(cy > 0 && (buildChurnFlags[centerIdx - gridWidth] & oppositeBit) != 0 && buildChurnHeat[centerIdx - gridWidth] >= 1.5f) oscillated = true;
            else if(cy + 1 < gridHeight && (buildChurnFlags[centerIdx + gridWidth] & oppositeBit) != 0 && buildChurnHeat[centerIdx + gridWidth] >= 1.5f) oscillated = true;
        }

        buildChurnFlags[centerIdx] = (byte)(buildChurnFlags[centerIdx] | actionBit);
        float applied = oscillated ? (baseHeat * 2.2f) : (baseHeat * 0.22f);
        recordBuildChurn(worldX, worldY, applied);
    }

    /**
     * Records direct churn heat into persistent bait memory (used by oscillation tracker & tests).
     */
    public void recordBuildChurn(float worldX, float worldY, float heat){
        if(cellCount <= 0 || heat <= 0f) return;
        int cx = worldToCellX(worldX);
        int cy = worldToCellY(worldY);
        if(!inBounds(cx, cy)) return;

        hasAnyBuildChurn = true;
        int centerIdx = idx(cx, cy);
        buildChurnHeat[centerIdx] = Math.min(250f, buildChurnHeat[centerIdx] + heat);

        float neighborHeat = heat * 0.40f;
        for(int dy = -1; dy <= 1; dy++){
            int ny = cy + dy;
            if(ny < 0 || ny >= gridHeight) continue;
            int rowBase = ny * gridWidth;
            for(int dx = -1; dx <= 1; dx++){
                if(dx == 0 && dy == 0) continue;
                int nx = cx + dx;
                if(nx < 0 || nx >= gridWidth) continue;
                int ni = rowBase + nx;
                buildChurnHeat[ni] = Math.min(250f, buildChurnHeat[ni] + neighborHeat);
            }
        }
    }

    /** Exponentially decays wall-juggling build churn heat across the map. */
    public void decayBuildChurn(float factor){
        if(cellCount <= 0 || !hasAnyBuildChurn) return;
        float clamped = Math.max(0f, Math.min(1f, factor));
        boolean anyLeft = false;
        for(int i = 0; i < cellCount; i++){
            float cur = buildChurnHeat[i];
            if(cur == 0f){
                buildChurnFlags[i] = 0;
                continue;
            }
            float v = cur * clamped;
            if(v < 0.2f){
                buildChurnHeat[i] = 0f;
                buildChurnFlags[i] = 0;
            }else{
                buildChurnHeat[i] = v;
                anyLeft = true;
            }
        }
        hasAnyBuildChurn = anyLeft;
    }

    // ==================== FRONT-BUFFER READ APIS ====================

    public int getTileWidth(){
        return tileWidth;
    }

    public int getTileHeight(){
        return tileHeight;
    }

    public int getGridWidth(){
        return gridWidth;
    }

    public int getGridHeight(){
        return gridHeight;
    }

    public int getCellCount(){
        return cellCount;
    }

    public int getRevision(){
        return revision;
    }

    public boolean hasCommittedSnapshot(){
        return hasCommittedSnapshot;
    }

    public boolean inBounds(int cx, int cy){
        return cx >= 0 && cy >= 0 && cx < gridWidth && cy < gridHeight;
    }

    public int idx(int cx, int cy){
        return cy * gridWidth + cx;
    }

    public int worldToCellX(float worldX){
        if(gridWidth <= 0) return 0;
        int cx = (int)(worldX / CELL_WORLD_SIZE);
        return cx < 0 ? 0 : (cx >= gridWidth ? gridWidth - 1 : cx);
    }

    public int worldToCellY(float worldY){
        if(gridHeight <= 0) return 0;
        int cy = (int)(worldY / CELL_WORLD_SIZE);
        return cy < 0 ? 0 : (cy >= gridHeight ? gridHeight - 1 : cy);
    }

    public float cellToWorldX(int cx){
        return (cx + 0.5f) * CELL_WORLD_SIZE;
    }

    public float cellToWorldY(int cy){
        return (cy + 0.5f) * CELL_WORLD_SIZE;
    }

    public float getGroundThreat(int cx, int cy){
        return inBounds(cx, cy) ? frontGroundThreat[idx(cx, cy)] : 0f;
    }

    public float getAirThreat(int cx, int cy){
        return inBounds(cx, cy) ? frontAirThreat[idx(cx, cy)] : 0f;
    }

    public float getThreatForDomain(TacticalDomain domain, int cx, int cy){
        if(!inBounds(cx, cy)) return 0f;
        int i = idx(cx, cy);
        return domain.usesAirThreat ? frontAirThreat[i] : frontGroundThreat[i];
    }

    public float getTargetValue(int cx, int cy){
        return inBounds(cx, cy) ? frontTargetValue[idx(cx, cy)] : 0f;
    }

    public float getCasualty(int cx, int cy){
        return inBounds(cx, cy) ? casualtyMemory[idx(cx, cy)] : 0f;
    }

    public float getFriendlyDefense(int cx, int cy){
        return inBounds(cx, cy) ? frontFriendlyDefense[idx(cx, cy)] : 0f;
    }

    public float getMobileHostileThreat(int cx, int cy){
        return inBounds(cx, cy) ? frontMobileHostileThreat[idx(cx, cy)] : 0f;
    }

    public float getFriendlyDamageHeat(int cx, int cy){
        return inBounds(cx, cy) ? friendlyDamageHeat[idx(cx, cy)] : 0f;
    }

    public float getBreachCost(int cx, int cy){
        return inBounds(cx, cy) ? frontBreachCost[idx(cx, cy)] : 0f;
    }

    public float getBaitSuspicion(int cx, int cy){
        if(!inBounds(cx, cy)) return 0f;
        int i = idx(cx, cy);
        return Math.max(frontBaitSuspicion[i], buildChurnHeat[i]);
    }

    public float getBaitSuspicionAtWorld(float worldX, float worldY){
        if(cellCount <= 0) return 0f;
        int i = idx(worldToCellX(worldX), worldToCellY(worldY));
        return Math.max(frontBaitSuspicion[i], buildChurnHeat[i]);
    }

    public boolean canPass(TacticalDomain domain, int cx, int cy){
        if(!inBounds(cx, cy)) return false;
        if(domain == TacticalDomain.AIR) return true;
        return (frontCellFlags[idx(cx, cy)] & domain.passMask) != 0;
    }

    public boolean hasHostileWall(int cx, int cy){
        if(!inBounds(cx, cy)) return false;
        return (frontCellFlags[idx(cx, cy)] & TacticalDomain.FLAG_HOSTILE_WALL) != 0;
    }

    /** O(1) lookup for Layer 4 micro: whether world position is inside an active AOE turret zone. */
    public boolean isAoeHazardAtWorld(float worldX, float worldY, boolean isAirUnit){
        if(cellCount <= 0) return false;
        int cx = worldToCellX(worldX);
        int cy = worldToCellY(worldY);
        byte mask = frontAoeHazard[idx(cx, cy)];
        return isAirUnit
            ? (mask & TacticalDomain.AOE_AIR) != 0
            : (mask & TacticalDomain.AOE_GROUND) != 0;
    }

    /**
     * Computes average domain threat within a square neighborhood around {@code (centerCx, centerCy)}.
     * Useful for evaluating defensive density around each player core in multi-core maps.
     */
    public float sampleAreaThreat(TacticalDomain domain, int centerCx, int centerCy, int radiusCells){
        if(cellCount <= 0) return 0f;
        int r = Math.max(0, radiusCells);
        int minX = Math.max(0, centerCx - r);
        int maxX = Math.min(gridWidth - 1, centerCx + r);
        int minY = Math.max(0, centerCy - r);
        int maxY = Math.min(gridHeight - 1, centerCy + r);
        if(minX > maxX || minY > maxY) return 0f;

        float[] arr = domain.usesAirThreat ? frontAirThreat : frontGroundThreat;
        float sum = 0f;
        int count = 0;
        for(int cy = minY; cy <= maxY; cy++){
            int rowBase = cy * gridWidth;
            for(int cx = minX; cx <= maxX; cx++){
                sum += arr[rowBase + cx];
                count++;
            }
        }
        return count > 0 ? sum / count : 0f;
    }

    /**
     * Sums incoming living hostile mobile army DPS within {@code radiusCells} of an AI core/base cell.
     * Distinguishes a player assault wave from static turrets so multi-core defense alerts trigger accurately.
     */
    public float sampleAreaMobileThreat(int centerCx, int centerCy, int radiusCells){
        if(cellCount <= 0) return 0f;
        int r = Math.max(0, radiusCells);
        int minX = Math.max(0, centerCx - r);
        int maxX = Math.min(gridWidth - 1, centerCx + r);
        int minY = Math.max(0, centerCy - r);
        int maxY = Math.min(gridHeight - 1, centerCy + r);
        if(minX > maxX || minY > maxY) return 0f;

        float sum = 0f;
        for(int cy = minY; cy <= maxY; cy++){
            int rowBase = cy * gridWidth;
            for(int cx = minX; cx <= maxX; cx++){
                sum += frontMobileHostileThreat[rowBase + cx];
            }
        }
        return sum;
    }

    /**
     * Sums recent friendly-building damage heat within {@code radiusCells} of an AI core/base cell.
     */
    public float sampleAreaFriendlyDamage(int centerCx, int centerCy, int radiusCells){
        if(cellCount <= 0) return 0f;
        int r = Math.max(0, radiusCells);
        int minX = Math.max(0, centerCx - r);
        int maxX = Math.min(gridWidth - 1, centerCx + r);
        int minY = Math.max(0, centerCy - r);
        int maxY = Math.min(gridHeight - 1, centerCy + r);
        if(minX > maxX || minY > maxY) return 0f;

        float sum = 0f;
        for(int cy = minY; cy <= maxY; cy++){
            int rowBase = cy * gridWidth;
            for(int cx = minX; cx <= maxX; cx++){
                sum += friendlyDamageHeat[rowBase + cx];
            }
        }
        return sum;
    }

    /**
     * Finds the strongest fortified frontline rally cell near a threatened AI core {@code (coreX, coreY)}
     * facing an incoming player assault from {@code (threatX, threatY)}.
     *
     * Strongly favors passable cells covered by the AI's own active turrets ({@code frontFriendlyDefense})
     * positioned between the core and the attacker (with a 2-cell standoff from the core tile to avoid
     * splash overlap), while penalizing extreme kill zones.
     *
     * @return {@code true} if a valid rally cell was written into {@code outCellXY[0..1]}.
     */
    public boolean findBestFrontlineCell(
        TacticalDomain domain,
        float coreX,
        float coreY,
        float threatX,
        float threatY,
        float maxRadiusWorld,
        int[] outCellXY
    ){
        if(cellCount <= 0 || domain == null || outCellXY == null || outCellXY.length < 2) return false;

        int coreCx = worldToCellX(coreX);
        int coreCy = worldToCellY(coreY);
        int span = Math.max(2, (int)Math.ceil(Math.max(CELL_WORLD_SIZE * 2f, maxRadiusWorld) / CELL_WORLD_SIZE));

        float dirX = threatX - coreX;
        float dirY = threatY - coreY;
        float dirLen = (float)Math.sqrt(dirX * dirX + dirY * dirY);
        boolean hasDir = dirLen > 1f;
        if(hasDir){
            dirX /= dirLen;
            dirY /= dirLen;
        }

        int minX = Math.max(0, coreCx - span);
        int maxX = Math.min(gridWidth - 1, coreCx + span);
        int minY = Math.max(0, coreCy - span);
        int maxY = Math.min(gridHeight - 1, coreCy + span);

        float maxRadiusSq = Math.max(CELL_WORLD_SIZE * CELL_WORLD_SIZE * 4f, maxRadiusWorld * maxRadiusWorld);
        float bestScore = Float.NEGATIVE_INFINITY;
        int bestX = -1;
        int bestY = -1;

        for(int cy = minY; cy <= maxY; cy++){
            float wy = cellToWorldY(cy);
            float dy = wy - coreY;
            int rowBase = cy * gridWidth;

            for(int cx = minX; cx <= maxX; cx++){
                if(!canPass(domain, cx, cy)) continue;
                if(!domain.usesAirThreat && hasHostileWall(cx, cy)) continue;

                float wx = cellToWorldX(cx);
                float dx = wx - coreX;
                float distSq = dx * dx + dy * dy;
                if(distSq > maxRadiusSq) continue;

                float dist = (float)Math.sqrt(distSq);
                int i = rowBase + cx;

                // Directional alignment: prefer cells standing between the core and the incoming assault
                float forwardDot = 0f;
                if(hasDir && dist > 1f){
                    forwardDot = (dx * dirX + dy * dirY) / dist;
                }

                // Strongly reward friendly turret cover so defenders fight inside their own firing umbrella
                float defenseBonus = frontFriendlyDefense[i] * 1.4f;
                // Prefer forward screening arc (+60) over cowering behind the core (-40)
                float arcBonus = forwardDot >= 0f ? forwardDot * 60f : forwardDot * 45f;
                // Maintain a healthy 2..5 cell standoff from core center so splash doesn't hit both core and army
                float distCells = dist / CELL_WORLD_SIZE;
                float standoffBonus = (distCells >= 2f && distCells <= 6f) ? 25f : -Math.abs(distCells - 3.5f) * 6f;
                // Avoid stacking into an already overwhelmed instant-death meat grinder
                float hazardPenalty = casualtyMemory[i] * 0.25f + frontMobileHostileThreat[i] * 0.15f;

                float score = defenseBonus + arcBonus + standoffBonus - hazardPenalty;
                if(score > bestScore){
                    bestScore = score;
                    bestX = cx;
                    bestY = cy;
                }
            }
        }

        if(bestX >= 0){
            outCellXY[0] = bestX;
            outCellXY[1] = bestY;
            return true;
        }
        return false;
    }

    /**
     * Scans the committed target value grid and writes the highest-scoring weakpoint cell
     * ({@code targetValue / (1 + threat * threatWeight + casualty * casualtyWeight)}) into
     * {@code outCellXY[0..1]}.
     *
     * @return the best score (> 0), or 0f if no target exists.
     */
    public float findBestWeakpointCell(TacticalDomain domain, float threatWeight, float casualtyWeight, int[] outCellXY){
        if(cellCount <= 0 || outCellXY == null || outCellXY.length < 2) return 0f;
        float bestScore = 0f;
        int bestX = -1;
        int bestY = -1;

        float[] threatArr = domain.usesAirThreat ? frontAirThreat : frontGroundThreat;
        for(int cy = 0; cy < gridHeight; cy++){
            int rowBase = cy * gridWidth;
            for(int cx = 0; cx < gridWidth; cx++){
                int i = rowBase + cx;
                float val = frontTargetValue[i];
                if(val <= 0.01f) continue;

                float denom = 1f + threatArr[i] * threatWeight + casualtyMemory[i] * casualtyWeight;
                float score = val / denom;
                if(score > bestScore){
                    bestScore = score;
                    bestX = cx;
                    bestY = cy;
                }
            }
        }

        if(bestX >= 0){
            outCellXY[0] = bestX;
            outCellXY[1] = bestY;
        }
        return bestScore;
    }

    /**
     * Finds a safe staging-line world coordinate outside the player's actual outer turret firing range
     * along the approach vector from {@code (approachFromX, approachFromY)} toward {@code (targetX, targetY)}.
     *
     * Walks outward in coarse-cell increments starting at {@code minStandoffWorld} and stops at the first
     * passable cell with near-zero domain threat (<= 12 DPS) and no hostile wall, preventing synced squads
     * from waiting inside player turret kill zones.
     */
    public void findSafeStagingPoint(
        TacticalDomain domain,
        float approachFromX,
        float approachFromY,
        float targetX,
        float targetY,
        float minStandoffWorld,
        float[] outWorldXY
    ){
        if(outWorldXY == null || outWorldXY.length < 2) return;
        float dx = approachFromX - targetX;
        float dy = approachFromY - targetY;
        float totalDist = (float)Math.sqrt(dx * dx + dy * dy);
        if(totalDist <= minStandoffWorld + 24f || totalDist <= 1f || cellCount <= 0 || domain == null){
            outWorldXY[0] = approachFromX;
            outWorldXY[1] = approachFromY;
            return;
        }

        float ux = dx / totalDist;
        float uy = dy / totalDist;
        float maxSearchDist = Math.min(totalDist - 32f, Math.max(minStandoffWorld + 64f, 480f));

        float bestX = targetX + ux * minStandoffWorld;
        float bestY = targetY + uy * minStandoffWorld;
        float bestThreat = Float.MAX_VALUE;

        for(float d = minStandoffWorld; d <= maxSearchDist; d += CELL_WORLD_SIZE){
            float wx = targetX + ux * d;
            float wy = targetY + uy * d;
            int cx = worldToCellX(wx);
            int cy = worldToCellY(wy);
            if(!canPass(domain, cx, cy)) continue;
            if(!domain.usesAirThreat && hasHostileWall(cx, cy)) continue;

            float threat = getThreatForDomain(domain, cx, cy);
            if(threat <= 12f){
                outWorldXY[0] = cellToWorldX(cx);
                outWorldXY[1] = cellToWorldY(cy);
                return;
            }
            if(threat < bestThreat){
                bestThreat = threat;
                bestX = cellToWorldX(cx);
                bestY = cellToWorldY(cy);
            }
        }

        outWorldXY[0] = bestX;
        outWorldXY[1] = bestY;
    }
}
