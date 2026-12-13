package mindustry.world.blocks;

import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

public class BuildingHotspotHelperTests{

    private static final class MockStat{
        final int id;
        final boolean notStorage;
        final boolean canUnload;
        final boolean canLoad;
        final float loadFactor;
        final int lastUsed;

        MockStat(int id, boolean notStorage, boolean canUnload, boolean canLoad, float loadFactor, int lastUsed){
            this.id = id;
            this.notStorage = notStorage;
            this.canUnload = canUnload;
            this.canLoad = canLoad;
            this.loadFactor = loadFactor;
            this.lastUsed = lastUsed;
        }
    }

    @Test
    public void sparseFireScanThresholdMatchesTsunamiGridBounds(){
        // Tsunami: range=190, tilesize=8 -> tr=23 -> side=47 -> 2209 cells.
        assertTrue(BuildingHotspotHelper.shouldUseSparseFireScan(0, 23));
        assertTrue(BuildingHotspotHelper.shouldUseSparseFireScan(1, 23));
        assertTrue(BuildingHotspotHelper.shouldUseSparseFireScan(1104, 23));
        assertFalse(BuildingHotspotHelper.shouldUseSparseFireScan(1105, 23));
        assertFalse(BuildingHotspotHelper.shouldUseSparseFireScan(5000, 23));

        // Radius 0 -> 1 cell: 0 fires still uses sparse (short-circuited), 1 fire uses grid.
        assertTrue(BuildingHotspotHelper.shouldUseSparseFireScan(0, 0));
        assertFalse(BuildingHotspotHelper.shouldUseSparseFireScan(1, 0));
    }

    @Test
    public void sparseFireCandidateSelectionMatchesVanillaGridTieBreaking(){
        Random rng = new Random(20261212L);
        int tx = 50, ty = 50, tr = 8;
        float range2 = (tr * 8f) * (tr * 8f);

        for(int trial = 0; trial < 200; trial++){
            int count = 1 + rng.nextInt(15);
            boolean[][] hasFire = new boolean[100][100];
            int[] fxArr = new int[count];
            int[] fyArr = new int[count];
            int actualCount = 0;

            for(int i = 0; i < count; i++){
                int x = tx - tr - 2 + rng.nextInt(tr * 2 + 5);
                int y = ty - tr - 2 + rng.nextInt(tr * 2 + 5);
                if(!hasFire[x][y]){
                    hasFire[x][y] = true;
                    fxArr[actualCount] = x;
                    fyArr[actualCount] = y;
                    actualCount++;
                }
            }

            // Reference: vanilla ascending (x, y) grid scan.
            boolean refFound = false;
            float refBestDst = 0f;
            int refX = -1, refY = -1;
            for(int dx = -tr; dx <= tr; dx++){
                for(int dy = -tr; dy <= tr; dy++){
                    int gx = tx + dx, gy = ty + dy;
                    if(!hasFire[gx][gy]) continue;
                    float d2 = (dx * 8f) * (dx * 8f) + (dy * 8f) * (dy * 8f);
                    if(d2 <= range2 && (!refFound || d2 < refBestDst)){
                        refFound = true;
                        refBestDst = d2;
                        refX = gx;
                        refY = gy;
                    }
                }
            }

            // Sparse scan iterating active fire list in arbitrary (reverse/shuffled) order.
            boolean sparseFound = false;
            float sparseBestDst = 0f;
            int sparseX = -1, sparseY = -1;
            for(int i = actualCount - 1; i >= 0; i--){
                int gx = fxArr[i], gy = fyArr[i];
                if(Math.abs(gx - tx) > tr || Math.abs(gy - ty) > tr) continue;
                float dx = (gx - tx) * 8f, dy = (gy - ty) * 8f;
                float d2 = dx * dx + dy * dy;
                if(d2 <= range2 && BuildingHotspotHelper.isBetterFireCandidate(d2, gx, gy, sparseFound, sparseBestDst, sparseX, sparseY)){
                    sparseFound = true;
                    sparseBestDst = d2;
                    sparseX = gx;
                    sparseY = gy;
                }
            }

            assertEquals(refFound, sparseFound);
            assertEquals(refX, sparseX);
            assertEquals(refY, sparseY);
        }
    }

    @Test
    public void unloaderComparatorAndStableInsertionSortMatchVanillaExactly(){
        Random rng = new Random(943001L);
        Comparator<MockStat> vanilla = (x, y) -> {
            int unloadCore = Boolean.compare(!x.notStorage, !y.notStorage);
            if(unloadCore != 0) return unloadCore;
            int unloadPriority = Boolean.compare(x.canUnload && !x.canLoad, y.canUnload && !y.canLoad);
            if(unloadPriority != 0) return unloadPriority;
            int loadPriority = Boolean.compare(x.canUnload || !x.canLoad, y.canUnload || !y.canLoad);
            if(loadPriority != 0) return loadPriority;
            int loadFactor = Float.compare(x.loadFactor, y.loadFactor);
            if(loadFactor != 0) return loadFactor;
            return Integer.compare(y.lastUsed, x.lastUsed);
        };

        float[] factors = {0f, 0.25f, 0.5f, 0.5f, 1f};
        for(int trial = 0; trial < 500; trial++){
            int size = 2 + rng.nextInt(3); // 2..4 neighbors
            MockStat[] expected = new MockStat[size];
            MockStat[] actual = new MockStat[size];

            for(int i = 0; i < size; i++){
                boolean notStorage = rng.nextBoolean();
                boolean canUnload = rng.nextBoolean();
                boolean canLoad = notStorage && rng.nextBoolean();
                float lf = factors[rng.nextInt(factors.length)];
                int lu = rng.nextInt(4);
                MockStat s = new MockStat(i, notStorage, canUnload, canLoad, lf, lu);
                expected[i] = s;
                actual[i] = s;
            }

            Arrays.sort(expected, vanilla);

            // Inline stable insertion sort identical to Unloader.sortPossibleBlocks.
            for(int i = 1; i < size; i++){
                MockStat key = actual[i];
                int j = i - 1;
                while(j >= 0 && BuildingHotspotHelper.compareUnloaderStats(
                    actual[j].notStorage, actual[j].canUnload, actual[j].canLoad, actual[j].loadFactor, actual[j].lastUsed,
                    key.notStorage, key.canUnload, key.canLoad, key.loadFactor, key.lastUsed
                ) > 0){
                    actual[j + 1] = actual[j];
                    j--;
                }
                actual[j + 1] = key;
            }

            for(int i = 0; i < size; i++){
                assertEquals(expected[i].id, actual[i].id, "Mismatch at index " + i + " on trial " + trial);
            }
        }
    }

    @Test
    public void distinctProviderAndReceiverMatchesVanillaTruthTable(){
        // Exhaustively verify all 2^(2*n) combinations for n = 2, 3, 4 neighbors.
        for(int n = 2; n <= 4; n++){
            int totalMasks = 1 << (2 * n);
            for(int mask = 0; mask < totalMasks; mask++){
                boolean hasProvider = false, hasReceiver = false, vanillaDistinct = false;
                int providers = 0, receivers = 0, lastProv = -1, lastRecv = -1;

                for(int i = 0; i < n; i++){
                    boolean canUnload = ((mask >> (2 * i)) & 1) != 0;
                    boolean canLoad = ((mask >> (2 * i + 1)) & 1) != 0;

                    vanillaDistinct |= (hasProvider && canLoad) || (hasReceiver && canUnload);
                    hasProvider |= canUnload;
                    hasReceiver |= canLoad;

                    if(canUnload){
                        providers++;
                        lastProv = i;
                    }
                    if(canLoad){
                        receivers++;
                        lastRecv = i;
                    }
                }

                boolean fastDistinct = BuildingHotspotHelper.hasDistinctProviderAndReceiver(providers, receivers, lastProv, lastRecv);
                assertEquals(vanillaDistinct, fastDistinct, "Mismatch for n=" + n + " mask=" + mask);
            }
        }
    }
}
