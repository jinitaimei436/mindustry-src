package mindustry.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;

/**
 * Lightweight, zero-overhead-when-disabled detailed frame profiler powering the
 * in-game Dev {@code showperformance} overlay.
 *
 * <p>Breaks down the three dominant main-thread hotspots ({@code stateUpdate},
 * {@code buildingUpdate} by block name, and {@code render}) with both 120-frame
 * rolling mean and 120-frame peak latency so periodic 1s/10s spikes cannot hide
 * behind averages.
 *
 * <p>Pure Java (zero Arc/Mindustry dependencies) and Android minSdk 21 compatible.
 */
public final class PerfDetailProfiler{

    public static final int WINDOW = 120;
    public static final int BUILDING_SAMPLE_STRIDE = 8;
    public static final int BUILDING_SAMPLE_MASK = BUILDING_SAMPLE_STRIDE - 1;
    public static final int TOP_BLOCK_SLOTS = 6;
    private static final float BLOCK_EMA_ALPHA = 0.08f;
    private static final float NANOS_PER_MS = 1_000_000f;

    // ---- stateUpdate sub-sections ----
    public static final int STATE_TRIGGERS = 0;
    public static final int STATE_TEAM_STATS = 1;
    public static final int STATE_FOG = 2;
    public static final int STATE_SECTOR_INFO = 3;
    public static final int STATE_UNIVERSE = 4;
    public static final int STATE_GLOBAL_STRAT = 5;
    public static final int STATE_UNIV_SAVE = 6;
    public static final int STATE_TEAM_AI = 7;
    public static final int STATE_LOGIC_OPT = 8;
    public static final int STATE_PARALLEL = 9;
    public static final int STATE_OTHER = 10;

    // ---- render sub-sections ----
    public static final int RENDER_BLOCK_CULL = 11;
    public static final int RENDER_BLOCK_DRAW = 12;
    public static final int RENDER_ENTITIES = 13;
    public static final int RENDER_FLUSH = 14;
    public static final int RENDER_FLOOR = 15;
    public static final int RENDER_LIGHTS = 16;

    public static final int SECTION_COUNT = 17;

    private static final float[][] sectionSamples = new float[SECTION_COUNT][WINDOW];
    private static final float[] sectionSums = new float[SECTION_COUNT];
    private static final long[] frameSectionNanos = new long[SECTION_COUNT];
    private static final float[] cachedMeanMs = new float[SECTION_COUNT];
    private static final float[] cachedPeakMs = new float[SECTION_COUNT];

    private static final int[] snapshotWindow = new int[WINDOW];
    private static int snapshotWindowSum = 0;
    private static int frameSnapshotCaptures = 0;

    private static int windowCursor = 0;
    private static int windowFilled = 0;
    private static long frameCounter = 0L;

    // ---- Per-block-name buildingUpdate sampled breakdown ----
    private static final HashMap<String, BlockStat> blockStats = new HashMap<String, BlockStat>(128);
    private static final ArrayList<BlockStat> blockStatList = new ArrayList<BlockStat>(128);
    private static int buildingSamplePhase = 0;
    private static int buildingIterIndex = 0;
    private static int lastTotalBuildings = 0;
    private static boolean buildingFrameRecorded = false;

    private static final String[] topBlockNames = new String[TOP_BLOCK_SLOTS];
    private static final int[] topBlockCounts = new int[TOP_BLOCK_SLOTS];
    private static final float[] topBlockMs = new float[TOP_BLOCK_SLOTS];
    private static int topBlockCount = 0;

    private static boolean enabled = false;

    private static final class BlockStat{
        final String name;
        long frameScaledNanos;
        int frameCount;
        float emaMs;
        int lastCount;

        BlockStat(String name){
            this.name = name;
        }
    }

    private PerfDetailProfiler(){
    }

    public static boolean isEnabled(){
        return enabled;
    }

    public static void setEnabled(boolean active){
        if(enabled == active) return;
        enabled = active;
        if(!active){
            reset();
        }
    }

    /** Clears all rolling windows and per-block EMA stats (e.g. on world reset or disable). */
    public static void reset(){
        for(int s = 0; s < SECTION_COUNT; s++){
            Arrays.fill(sectionSamples[s], 0f);
            sectionSums[s] = 0f;
            frameSectionNanos[s] = 0L;
            cachedMeanMs[s] = 0f;
            cachedPeakMs[s] = 0f;
        }
        Arrays.fill(snapshotWindow, 0);
        snapshotWindowSum = 0;
        frameSnapshotCaptures = 0;
        windowCursor = 0;
        windowFilled = 0;
        buildingIterIndex = 0;
        lastTotalBuildings = 0;
        buildingFrameRecorded = false;
        blockStats.clear();
        blockStatList.clear();
        topBlockCount = 0;
        for(int i = 0; i < TOP_BLOCK_SLOTS; i++){
            topBlockNames[i] = null;
            topBlockCounts[i] = 0;
            topBlockMs[i] = 0f;
        }
    }

    /** Adds elapsed nanoseconds to a section bucket for the current frame. */
    public static void addNanos(int sectionId, long nanos){
        if(!enabled || nanos <= 0L || sectionId < 0 || sectionId >= SECTION_COUNT) return;
        frameSectionNanos[sectionId] += nanos;
    }

    /** Records that {@code ParallelWorldSnapshot.capture} executed during the current frame. */
    public static void recordSnapshotCapture(){
        if(!enabled) return;
        frameSnapshotCaptures++;
    }

    /**
     * Computes the unattributed remainder of {@code stateUpdate} so every millisecond
     * inside {@code Logic.update()} is accounted for (note: {@code STATE_GLOBAL_STRAT}
     * and {@code STATE_UNIV_SAVE} are nested inside {@code STATE_UNIVERSE} and excluded
     * from the subtracted sum).
     */
    public static void recordStateTotalNanos(long stateTotalNanos){
        if(!enabled) return;
        long accounted = frameSectionNanos[STATE_TRIGGERS]
            + frameSectionNanos[STATE_TEAM_STATS]
            + frameSectionNanos[STATE_FOG]
            + frameSectionNanos[STATE_SECTOR_INFO]
            + frameSectionNanos[STATE_UNIVERSE]
            + frameSectionNanos[STATE_TEAM_AI]
            + frameSectionNanos[STATE_LOGIC_OPT]
            + frameSectionNanos[STATE_PARALLEL];
        long rem = stateTotalNanos - accounted;
        frameSectionNanos[STATE_OTHER] = rem > 0L ? rem : 0L;
    }

    /** Prepares rotated 1/8 sampling before iterating {@code Groups.build} for the current frame. */
    public static void beginBuildingFrame(){
        if(!enabled) return;
        buildingFrameRecorded = true;
        buildingSamplePhase = (int)(frameCounter & BUILDING_SAMPLE_MASK);
        buildingIterIndex = 0;
        for(int i = 0, n = blockStatList.size(); i < n; i++){
            BlockStat stat = blockStatList.get(i);
            stat.frameScaledNanos = 0L;
            stat.frameCount = 0;
        }
    }

    /**
     * Returns whether the current building iteration slot should be timed with {@code System.nanoTime()},
     * advancing the per-frame iteration counter.
     */
    public static boolean shouldSampleNextBuilding(){
        int idx = buildingIterIndex++;
        return ((idx + buildingSamplePhase) & BUILDING_SAMPLE_MASK) == 0;
    }

    /** Records an exact building count increment and (when sampled) scaled update duration. */
    public static void recordBuildingUpdate(String blockName, long measuredNanos, boolean sampled){
        if(!enabled) return;
        String key = blockName != null ? blockName : "unknown";
        BlockStat stat = blockStats.get(key);
        if(stat == null){
            stat = new BlockStat(key);
            blockStats.put(key, stat);
            blockStatList.add(stat);
        }
        stat.frameCount++;
        if(sampled && measuredNanos > 0L){
            stat.frameScaledNanos += measuredNanos * BUILDING_SAMPLE_STRIDE;
        }
    }

    /**
     * Commits the current frame's accumulated section timings and per-block EMA stats
     * into the 120-frame sliding windows and recomputes the Top-6 building table.
     */
    public static void endFrame(){
        if(!enabled) return;

        int slot = windowCursor;
        int nextFilled = windowFilled < WINDOW ? (windowFilled + 1) : WINDOW;

        for(int s = 0; s < SECTION_COUNT; s++){
            float ms = frameSectionNanos[s] / NANOS_PER_MS;
            frameSectionNanos[s] = 0L;

            float[] ring = sectionSamples[s];
            float old = ring[slot];
            ring[slot] = ms;
            float sum = sectionSums[s] - old + ms;
            if(sum < 0f) sum = 0f;
            sectionSums[s] = sum;

            cachedMeanMs[s] = sum / nextFilled;

            float peak = 0f;
            for(int i = 0; i < nextFilled; i++){
                float v = ring[i];
                if(v > peak) peak = v;
            }
            cachedPeakMs[s] = peak;
        }

        int oldSnap = snapshotWindow[slot];
        snapshotWindow[slot] = frameSnapshotCaptures;
        snapshotWindowSum = snapshotWindowSum - oldSnap + frameSnapshotCaptures;
        if(snapshotWindowSum < 0) snapshotWindowSum = 0;
        frameSnapshotCaptures = 0;

        windowCursor = (slot + 1) % WINDOW;
        windowFilled = nextFilled;
        frameCounter++;

        if(buildingFrameRecorded){
            buildingFrameRecorded = false;
            updateTopBlocks();
        }
    }

    private static void updateTopBlocks(){
        topBlockCount = 0;
        int totalBuilds = 0;

        for(int i = 0, n = blockStatList.size(); i < n; i++){
            BlockStat stat = blockStatList.get(i);
            totalBuilds += stat.frameCount;
            stat.lastCount = stat.frameCount;
            float frameMs = stat.frameScaledNanos / NANOS_PER_MS;
            if(stat.frameCount == 0 && stat.emaMs < 0.005f){
                stat.emaMs = 0f;
                continue;
            }
            stat.emaMs = stat.emaMs + (frameMs - stat.emaMs) * BLOCK_EMA_ALPHA;
            if(stat.lastCount <= 0 && stat.emaMs < 0.01f){
                continue;
            }

            // Insertion into fixed Top-6 descending by emaMs (zero allocations, zero Comparator.comparing).
            int insertPos = -1;
            int limit = topBlockCount < TOP_BLOCK_SLOTS ? topBlockCount : TOP_BLOCK_SLOTS;
            for(int k = 0; k < limit; k++){
                if(stat.emaMs > topBlockMs[k]){
                    insertPos = k;
                    break;
                }
            }
            if(insertPos == -1){
                if(topBlockCount < TOP_BLOCK_SLOTS){
                    insertPos = topBlockCount;
                }else{
                    continue;
                }
            }

            int last = Math.min(topBlockCount, TOP_BLOCK_SLOTS - 1);
            for(int k = last; k > insertPos; k--){
                topBlockNames[k] = topBlockNames[k - 1];
                topBlockCounts[k] = topBlockCounts[k - 1];
                topBlockMs[k] = topBlockMs[k - 1];
            }
            topBlockNames[insertPos] = stat.name;
            topBlockCounts[insertPos] = stat.lastCount;
            topBlockMs[insertPos] = stat.emaMs;
            if(topBlockCount < TOP_BLOCK_SLOTS){
                topBlockCount++;
            }
        }

        lastTotalBuildings = totalBuilds;
    }

    public static float meanMs(int sectionId){
        if(sectionId < 0 || sectionId >= SECTION_COUNT) return 0f;
        return cachedMeanMs[sectionId];
    }

    public static float peakMs(int sectionId){
        if(sectionId < 0 || sectionId >= SECTION_COUNT) return 0f;
        return cachedPeakMs[sectionId];
    }

    public static int snapshotCapturesInWindow(){
        return snapshotWindowSum;
    }

    public static int windowSampleCount(){
        return windowFilled;
    }

    public static int lastTotalBuildings(){
        return lastTotalBuildings;
    }

    public static int topBlockCount(){
        return topBlockCount;
    }

    public static String topBlockName(int rank){
        if(rank < 0 || rank >= topBlockCount) return "";
        return topBlockNames[rank];
    }

    public static int topBlockEntityCount(int rank){
        if(rank < 0 || rank >= topBlockCount) return 0;
        return topBlockCounts[rank];
    }

    public static float topBlockMeanMs(int rank){
        if(rank < 0 || rank >= topBlockCount) return 0f;
        return topBlockMs[rank];
    }
}
