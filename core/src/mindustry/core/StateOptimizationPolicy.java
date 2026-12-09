package mindustry.core;

import java.util.HashMap;

/**
 * Pure-Java policy, active-slot tracker, and multiplayer max-mode arbiter
 * for tiered state-update (cyan bar / stateUpdate) optimization.
 *
 * <p>Three user-selectable modes:
 * <ul>
 *   <li>{@link #MODE_OFF} (0, default): 100% vanilla state update logic.</li>
 *   <li>{@link #MODE_STANDARD} (1): Strictly behavior-preserving internal optimizations
 *       (active-team tracking instead of 256-team scans, merged enemy unit counting,
 *       lock-hoisted fog scanning, zero-GC path cleanup, lossless active-sector filtering
 *       preserving exact 1-second real-time global sync, staggered macro AI with rotated
 *       schematic caching, and 4-frame chunked coarse building-grid rebuilds).</li>
 *   <li>{@link #MODE_AGGRESSIVE} (2): Stronger cyan-bar reduction for low-end devices
 *       (slightly relaxed ~0.12-0.15s war fog refresh & 1/12 building fog slicing,
 *       220ms pathfinder target-refresh debounce, and 8-frame chunked coarse building-grid
 *       rebuilds, while still preserving exact 1-second real-time global resource sync
 *       and exact vanilla macro AI cadence).</li>
 * </ul>
 *
 * <p>Intentionally free of Arc/Mindustry runtime dependencies and Java 8+ API 24 methods
 * so it remains Android minSdk 21 compatible and directly unit-testable on the JVM.
 */
public final class StateOptimizationPolicy{

    public static final int MODE_OFF = 0;
    public static final int MODE_STANDARD = 1;
    public static final int MODE_AGGRESSIVE = 2;

    /** War fog building visibility chunk count (fraction = 1 / chunkCount per frame). */
    public static final int VANILLA_FOG_BUILD_CHUNKS = 5;
    public static final int STANDARD_FOG_BUILD_CHUNKS = 5;
    public static final int AGGRESSIVE_FOG_BUILD_CHUNKS = 12;

    /** War fog dynamic visibility push interval in milliseconds. */
    public static final int VANILLA_FOG_DYNAMIC_INTERVAL_MS = 40; // 1000 / 25
    public static final int STANDARD_FOG_DYNAMIC_INTERVAL_MS = 40;
    public static final int AGGRESSIVE_FOG_DYNAMIC_INTERVAL_MS = 120;

    /** Pathfinder flowfield target refresh debounce in milliseconds. */
    public static final long VANILLA_PATH_REFRESH_INTERVAL_MS = 100L;
    public static final long STANDARD_PATH_REFRESH_INTERVAL_MS = 100L;
    public static final long AGGRESSIVE_PATH_REFRESH_INTERVAL_MS = 220L;

    /** Chunk count for double-buffered coarse building-grid rebuilds inside stateUpdate. */
    public static final int STANDARD_BUILDING_GRID_CHUNKS = 4;
    public static final int AGGRESSIVE_BUILDING_GRID_CHUNKS = 8;

    private StateOptimizationPolicy(){
    }

    public static int clampMode(int mode){
        if(mode <= MODE_OFF) return MODE_OFF;
        if(mode >= MODE_AGGRESSIVE) return MODE_AGGRESSIVE;
        return MODE_STANDARD;
    }

    public static boolean isEnabled(int mode){
        return clampMode(mode) != MODE_OFF;
    }

    public static int parseMode(String raw, int fallback){
        if(raw == null) return clampMode(fallback);
        String trimmed = raw.trim();
        if(trimmed.isEmpty()) return clampMode(fallback);
        try{
            return clampMode(Integer.parseInt(trimmed));
        }catch(NumberFormatException ignored){
            return clampMode(fallback);
        }
    }

    public static boolean shouldOptimizeTeamStats(int mode){
        return isEnabled(mode);
    }

    public static boolean shouldOptimizeFogLocks(int mode){
        return isEnabled(mode);
    }

    public static int getFogBuildVisibilityChunks(int mode){
        int m = clampMode(mode);
        if(m == MODE_AGGRESSIVE) return AGGRESSIVE_FOG_BUILD_CHUNKS;
        if(m == MODE_STANDARD) return STANDARD_FOG_BUILD_CHUNKS;
        return VANILLA_FOG_BUILD_CHUNKS;
    }

    public static int getFogDynamicUpdateIntervalMs(int mode){
        int m = clampMode(mode);
        if(m == MODE_AGGRESSIVE) return AGGRESSIVE_FOG_DYNAMIC_INTERVAL_MS;
        if(m == MODE_STANDARD) return STANDARD_FOG_DYNAMIC_INTERVAL_MS;
        return VANILLA_FOG_DYNAMIC_INTERVAL_MS;
    }

    public static boolean shouldUseZeroGcPathCleanup(int mode){
        return isEnabled(mode);
    }

    public static long getPathfinderRefreshIntervalMs(int mode){
        int m = clampMode(mode);
        if(m == MODE_AGGRESSIVE) return AGGRESSIVE_PATH_REFRESH_INTERVAL_MS;
        if(m == MODE_STANDARD) return STANDARD_PATH_REFRESH_INTERVAL_MS;
        return VANILLA_PATH_REFRESH_INTERVAL_MS;
    }

    /** Lossless active-sector & LandingPad indexing speedup; NEVER weakens 1-second global sync. */
    public static boolean shouldOptimizeGlobalSyncInternals(int mode){
        return isEnabled(mode);
    }

    /** Stagger multi-team macro AI phase and cache rotated schematics; NEVER slows vanilla cadence. */
    public static boolean shouldOptimizeMacroAiInternals(int mode){
        return isEnabled(mode);
    }

    public static boolean shouldSkipIdleEnvAttrs(int mode){
        return isEnabled(mode);
    }

    /**
     * Number of frames over which coarse building-grid rebuilds are chunked (1 = single-frame vanilla).
     */
    public static int getBuildingGridRebuildChunks(int mode){
        int m = clampMode(mode);
        if(m == MODE_AGGRESSIVE) return AGGRESSIVE_BUILDING_GRID_CHUNKS;
        if(m == MODE_STANDARD) return STANDARD_BUILDING_GRID_CHUNKS;
        return 1;
    }

    /**
     * Computes a deterministic phase stagger offset in [0, periodTicks) for team IDs so multiple
     * AI teams do not execute heavy macro AI ticks on the exact same frame, while keeping exact
     * vanilla tick frequency.
     */
    public static float computeTeamPhaseOffset(int teamId, float periodTicks){
        if(periodTicks <= 1f) return 0f;
        int positiveId = teamId < 0 ? -teamId : teamId;
        // Golden-ratio-like coprime step across 256 team IDs for even phase spread.
        int slot = (positiveId * 37) & 63;
        return (slot / 64f) * periodTicks;
    }

    /**
     * Zero-GC compact active-ID tracker for small fixed ID domains (e.g. 256 teams).
     * Avoids scanning all 256 entries every frame when only a handful are ever used.
     */
    public static final class CompactIdSet{
        private final boolean[] present;
        private final int[] dense;
        private int size = 0;

        public CompactIdSet(int capacity){
            int cap = capacity < 1 ? 1 : capacity;
            this.present = new boolean[cap];
            this.dense = new int[cap];
        }

        public boolean add(int id){
            if(id < 0 || id >= present.length) return false;
            if(present[id]) return false;
            present[id] = true;
            dense[size++] = id;
            return true;
        }

        public boolean contains(int id){
            return id >= 0 && id < present.length && present[id];
        }

        public int size(){
            return size;
        }

        public int get(int index){
            return dense[index];
        }

        public void clear(){
            for(int i = 0; i < size; i++){
                present[dense[i]] = false;
            }
            size = 0;
        }
    }

    /**
     * Host-side multiplayer session arbiter: effective simulation state-optimization mode
     * is the maximum (most aggressive) mode requested by the host or any connected peer.
     */
    public static final class MultiplayerModeArbiter{
        private int hostMode = MODE_OFF;
        private final HashMap<String, Integer> peerModes = new HashMap<String, Integer>();

        public int reset(int newHostMode){
            peerModes.clear();
            hostMode = clampMode(newHostMode);
            return getEffectiveMode();
        }

        public int setHostMode(int newHostMode){
            hostMode = clampMode(newHostMode);
            return getEffectiveMode();
        }

        public int setPeerMode(String peerKey, int mode){
            if(peerKey == null || peerKey.isEmpty()){
                return getEffectiveMode();
            }
            peerModes.put(peerKey, clampMode(mode));
            return getEffectiveMode();
        }

        public int removePeer(String peerKey){
            if(peerKey != null){
                peerModes.remove(peerKey);
            }
            return getEffectiveMode();
        }

        public int getPeerCount(){
            return peerModes.size();
        }

        public int getEffectiveMode(){
            int max = hostMode;
            for(Integer v : peerModes.values()){
                if(v != null && v.intValue() > max){
                    max = v.intValue();
                }
            }
            return clampMode(max);
        }
    }
}
