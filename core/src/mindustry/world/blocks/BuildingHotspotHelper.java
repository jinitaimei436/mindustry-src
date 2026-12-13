package mindustry.world.blocks;

/**
 * Pure-Java zero-side-effect algorithm helpers for default-ON building hotspot optimizations.
 * Keep free of Arc/Mindustry entity dependencies so core algorithms stay directly unit-testable.
 */
public final class BuildingHotspotHelper{

    private BuildingHotspotHelper(){
    }

    /**
     * Decides whether scanning the active fire index list is cheaper than scanning the
     * {@code (2 * tileRadius + 1)^2} square tile neighborhood around a liquid turret.
     */
    public static boolean shouldUseSparseFireScan(int activeFireCount, int tileRadius){
        if(activeFireCount <= 0) return true;
        int side = Math.max(0, tileRadius) * 2 + 1;
        long gridCells = (long)side * (long)side;
        return (long)activeFireCount * 2L < gridCells;
    }

    /**
     * Exact tie-breaking rule matching vanilla LiquidTurret's ascending (x, y) grid scan.
     */
    public static boolean isBetterFireCandidate(
        float dst2, int fx, int fy,
        boolean hasResult, float bestDst2, int bestX, int bestY
    ){
        if(!hasResult) return true;
        if(dst2 < bestDst2) return true;
        return dst2 == bestDst2 && (fx < bestX || (fx == bestX && fy < bestY));
    }

    /**
     * Exact vanilla Unloader container ordering without Comparator interface dispatch.
     * Lowest = unload to, highest = unload from.
     */
    public static int compareUnloaderStats(
        boolean xNotStorage, boolean xCanUnload, boolean xCanLoad, float xLoadFactor, int xLastUsed,
        boolean yNotStorage, boolean yCanUnload, boolean yCanLoad, float yLoadFactor, int yLastUsed
    ){
        int unloadCore = Boolean.compare(!xNotStorage, !yNotStorage);
        if(unloadCore != 0) return unloadCore;
        int unloadPriority = Boolean.compare(xCanUnload && !xCanLoad, yCanUnload && !yCanLoad);
        if(unloadPriority != 0) return unloadPriority;
        int loadPriority = Boolean.compare(xCanUnload || !xCanLoad, yCanUnload || !yCanLoad);
        if(loadPriority != 0) return loadPriority;
        int loadFactor = Float.compare(xLoadFactor, yLoadFactor);
        if(loadFactor != 0) return loadFactor;
        return Integer.compare(yLastUsed, xLastUsed);
    }

    /**
     * Returns whether at least one provider and one distinct receiver exist among possibleBlocks.
     */
    public static boolean hasDistinctProviderAndReceiver(int providers, int receivers, int lastProviderIdx, int lastReceiverIdx){
        return providers > 0 && receivers > 0 && !(providers == 1 && receivers == 1 && lastProviderIdx == lastReceiverIdx);
    }
}
