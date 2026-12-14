package mindustry.world.blocks.storage;

import arc.graphics.*;
import arc.graphics.g2d.*;
import arc.scene.ui.layout.*;
import arc.struct.*;
import arc.util.*;
import arc.util.io.*;
import arc.util.pooling.*;
import arc.util.pooling.Pool.*;
import mindustry.annotations.Annotations.*;
import mindustry.core.*;
import mindustry.entities.units.*;
import mindustry.gen.*;
import mindustry.type.*;
import mindustry.world.*;
import mindustry.world.blocks.*;
import mindustry.world.blocks.storage.CoreBlock.*;
import mindustry.world.blocks.storage.StorageBlock.*;
import mindustry.world.meta.*;
import mindustry.world.modules.*;

import java.util.*;

import static mindustry.Vars.*;

public class Unloader extends Block{
    public @Load(value = "@-center", fallback = "unloader-center") TextureRegion centerRegion;

    public float speed = 1f;
    public boolean allowCoreUnload = true;

    /** Cached result of content.items() */
    static Item[] allItems;

    public Unloader(String name){
        super(name);
        update = true;
        solid = true;
        health = 70;
        hasItems = true;
        configurable = true;
        saveConfig = true;
        itemCapacity = 0;
        noUpdateDisabled = true;
        clearOnDoubleTap = true;
        unloadable = false;
        drawCached = true;
        drawDynamic = false;

        config(Item.class, (UnloaderBuild tile, Item item) -> tile.sortItem = item);
        configClear((UnloaderBuild tile) -> tile.sortItem = null);
    }

    @Override
    public void init(){
        super.init();

        allItems = content.items().toArray(Item.class);
    }

    @Override
    public void setStats(){
        super.setStats();
        stats.add(Stat.speed, 60f / speed, StatUnit.itemsSecond);
    }

    @Override
    public void drawPlanConfig(BuildPlan plan, Eachable<BuildPlan> list){
        drawPlanConfigCenter(plan, plan.config, "unloader-center");
    }

    @Override
    public void setBars(){
        super.setBars();
        removeBar("items");
    }

    public static class ContainerStat implements Poolable{
        Building building;
        float loadFactor;
        boolean canLoad;
        boolean canUnload;
        /** Cached !(building instanceof StorageBuild) */
        boolean notStorage;
        int lastUsed;

        @Override
        public void reset(){
            building = null;
        }
    }

    private static void sortPossibleBlocks(ContainerStat[] items, int size){
        for(int i = 1; i < size; i++){
            ContainerStat key = items[i];
            int j = i - 1;
            while(j >= 0 && BuildingHotspotHelper.compareUnloaderStats(
                items[j].notStorage, items[j].canUnload, items[j].canLoad, items[j].loadFactor, items[j].lastUsed,
                key.notStorage, key.canUnload, key.canLoad, key.loadFactor, key.lastUsed
            ) > 0){
                items[j + 1] = items[j];
                j--;
            }
            items[j + 1] = key;
        }
    }

    public class UnloaderBuild extends Building{
        public float unloadTimer = 0f;
        public int rotations = 0;
        public Item sortItem = null;
        public ContainerStat dumpingFrom, dumpingTo;
        public final Seq<ContainerStat> possibleBlocks = new Seq<>(ContainerStat.class);
        private transient int lastProviders, lastReceivers, lastProviderIdx, lastReceiverIdx;
        private transient int idleBackoff;

        protected final Comparator<ContainerStat> comparator = (x, y) -> BuildingHotspotHelper.compareUnloaderStats(
            x.notStorage, x.canUnload, x.canLoad, x.loadFactor, x.lastUsed,
            y.notStorage, y.canUnload, y.canLoad, y.loadFactor, y.lastUsed
        );

        private boolean isPossibleItem(Item item){
            int providers = 0, receivers = 0;
            int providerIdx = -1, receiverIdx = -1;

            var pbi = possibleBlocks.items;
            int l = possibleBlocks.size;

            //Check providers first via cheap ItemModule lookup; skip acceptItem() virtual calls if nobody holds the item.
            for(int i = 0; i < l; i++){
                var pb = pbi[i];
                var other = pb.building;
                boolean canUnload = other.canUnload() && other.items != null && other.items.has(item);
                pb.canUnload = canUnload;
                if(canUnload){
                    providers++;
                    providerIdx = i;
                }
            }

            if(providers == 0){
                lastProviders = 0;
                lastReceivers = 0;
                lastProviderIdx = -1;
                lastReceiverIdx = -1;
                return false;
            }

            for(int i = 0; i < l; i++){
                var pb = pbi[i];
                boolean canLoad = pb.notStorage && pb.building.acceptItem(this, item);
                pb.canLoad = canLoad;
                if(canLoad){
                    receivers++;
                    receiverIdx = i;
                }
            }

            lastProviders = providers;
            lastReceivers = receivers;
            lastProviderIdx = providerIdx;
            lastReceiverIdx = receiverIdx;
            return BuildingHotspotHelper.hasDistinctProviderAndReceiver(providers, receivers, providerIdx, receiverIdx);
        }

        @Override
        public void onProximityUpdate(){
            //filter all blocks in the proximity that will never be able to trade items

            super.onProximityUpdate();
            idleBackoff = 0;
            noSleep();
            Pools.freeAll(possibleBlocks, true);
            possibleBlocks.clear();

            //check item length for data patches - this method is called upon world load; keep it out of the update loop
            if(allItems.length != content.items().size) allItems = content.items().toArray(Item.class);

            for(int i = 0; i < proximity.size; i++){
                var other = proximity.get(i);
                if(!other.interactable(team)) continue; //avoid blocks of the wrong team

                //partial check
                boolean canLoad = !(other instanceof CoreBuild || other instanceof StorageBuild);
                boolean canUnload = other.canUnload() && (allowCoreUnload || canLoad || (other instanceof StorageBuild b && b.linkedCore == null)) && other.items != null;

                if(canLoad || canUnload){ //avoid blocks that can neither give nor receive items
                    var pb = Pools.obtain(ContainerStat.class, ContainerStat::new);
                    pb.building = other;
                    pb.notStorage = canLoad;
                    //TODO store the partial canLoad/canUnload?
                    possibleBlocks.add(pb);
                }
            }
        }

        @Override
        public boolean tryFastBackoffTick(){
            if(!LogicOptimizer.isEnabled() || !enabled || cheating() || block.hasConsumers || efficiency != 1f){
                if(idleBackoff > 0 && !LogicOptimizer.isEnabled()){
                    idleBackoff = 0;
                }
                return false;
            }
            if(possibleBlocks.size < 2){
                idleBackoff = 0;
                return false;
            }
            if(idleBackoff > 0){
                unloadTimer = Math.min(unloadTimer + delta(), speed);
                idleBackoff--;
                LogicOptimizer.recordBackoffSkip();
                return true;
            }
            float nextTimer = unloadTimer + delta();
            if(nextTimer < speed){
                unloadTimer = nextTimer;
                return true;
            }
            return false;
        }

        @Override
        public void updateTile(){
            int pbs = possibleBlocks.size;
            if(pbs < 2){
                unloadTimer += delta();
                idleBackoff = 0;
                if(LogicOptimizer.isEnabled() && Math.abs(timeScale - 1f) <= 0.000001f && timeScaleDuration <= 0f){
                    sleep();
                }
                return;
            }
            if((unloadTimer += delta()) < speed) return;
            var pbi = possibleBlocks.items;
            Item item = null;

            if(sortItem != null){
                if(isPossibleItem(sortItem)) item = sortItem;
            }else{
                //Pre-check adjacent blocks before scanning allItems: skip immediately when no provider has items or no receiver exists.
                int nonEmptyProviders = 0;
                int singleProviderIdx = -1;
                boolean hasAnyReceiverCandidate = false;
                for(int i = 0; i < pbs; i++){
                    var pb = pbi[i];
                    if(pb.notStorage) hasAnyReceiverCandidate = true;
                    var other = pb.building;
                    if(other.canUnload() && other.items != null && other.items.total() > 0){
                        nonEmptyProviders++;
                        singleProviderIdx = i;
                    }
                }

                if(nonEmptyProviders > 0 && hasAnyReceiverCandidate){
                    ItemModule singleProviderItems = nonEmptyProviders == 1 ? pbi[singleProviderIdx].building.items : null;
                    //selects the next item for nulloaders
                    //inspired of nextIndex() but for all "proximity" (possibleBlocks) at once, and also way more powerful
                    for(int i = 0, l = allItems.length; i < l; i++){
                        int id = (rotations + i + 1) % l;
                        var possibleItem = allItems[id];
                        if(singleProviderItems != null && !singleProviderItems.has(possibleItem)) continue;

                        if(isPossibleItem(possibleItem)){
                            item = possibleItem;
                            break;
                        }
                    }
                }
            }

            if(item != null){
                rotations = item.id; //next rotation for nulloaders //TODO maybe if(sortItem == null)

                if(lastProviders == 1 && lastReceivers == 1){
                    //Unique distinct provider and receiver: skip loadFactor calculation and sorting completely.
                    for(int i = 0; i < pbs; i++){
                        var pb = pbi[i];
                        pb.lastUsed = (pb.lastUsed + 1) % Integer.MAX_VALUE;
                    }
                    unloadSinglePair(item, pbi[lastProviderIdx], pbi[lastReceiverIdx]);
                }else{
                    for(int i = 0; i < pbs; i++){
                        var pb = pbi[i];
                        var other = pb.building;
                        int maxAccepted = other.getMaximumAccepted(item);
                        pb.loadFactor = maxAccepted == 0 || other.items == null ? 0f : other.items.get(item) / (float)maxAccepted;
                        pb.lastUsed = (pb.lastUsed + 1) % Integer.MAX_VALUE; //increment the priority if not used
                    }

                    if(pbs <= 8){
                        sortPossibleBlocks(pbi, pbs);
                    }else{
                        possibleBlocks.sort(comparator);
                    }
                    unloadAccumulate(item, true);
                }
            }else{
                unloadTimer = Math.min(unloadTimer, speed);
                int backoff = LogicOptimizer.getIdleUnloaderBackoffFrames();
                if(backoff > 0){
                    idleBackoff = backoff;
                }
            }
        }

        private void unloadSinglePair(Item item, ContainerStat fromStat, ContainerStat toStat){
            dumpingFrom = fromStat;
            dumpingTo = toStat;
            var from = fromStat.building;
            var to = toStat.building;

            //First iteration is already verified by isPossibleItem(), and fromStat.canLoad is guaranteed false.
            to.handleItem(this, item);
            from.removeStack(item, 1);
            toStat.lastUsed = fromStat.lastUsed = 0;
            unloadTimer -= speed;

            while(unloadTimer >= speed){
                if(!to.acceptItem(this, item) || !from.canUnload() || from.items == null || !from.items.has(item)){
                    break;
                }
                to.handleItem(this, item);
                from.removeStack(item, 1);
                toStat.lastUsed = fromStat.lastUsed = 0;
                unloadTimer -= speed;
            }
        }

        //allow dumping regardless of framerate. The expensive checks such as isPossibleItem() are still dependant on update()
        public void unloadAccumulate(Item item){
            unloadAccumulate(item, false);
        }

        private void unloadAccumulate(Item item, boolean freshStats){
            if(item == null) return;

            boolean any = false;
            var pbi = possibleBlocks.items;
            int pbs = possibleBlocks.size;
            boolean firstIter = freshStats;

            while(unloadTimer >= speed){
                dumpingTo = null;
                dumpingFrom = null;

                //choose the building to accept the item
                for(int i = 0; i < pbs; i++){
                    var pb = pbi[i];
                    if(pb.canLoad && (firstIter || pb.building.acceptItem(this, item))){
                        dumpingTo = pb;
                        break;
                    }
                }

                //choose the building to take the item from
                for(int i = pbs - 1; i >= 0; i--){
                    var pb = pbi[i];
                    if(pb.canUnload && (firstIter || (pb.building.canUnload() && pb.building.items != null && pb.building.items.has(item)))){
                        dumpingFrom = pb;
                        break;
                    }
                }

                if(dumpingFrom == null || dumpingTo == null) break;

                var from = dumpingFrom.building;
                var to = dumpingTo.building;

                if(!firstIter){
                    int fromMax = from.getMaximumAccepted(item);
                    int toMax = to.getMaximumAccepted(item);
                    dumpingFrom.loadFactor = fromMax == 0 || from.items == null ? 0f : from.items.get(item) / (float)fromMax;
                    dumpingTo.loadFactor = toMax == 0 || to.items == null ? 0f : to.items.get(item) / (float)toMax;
                }
                firstIter = false;

                //trade the items
                if(dumpingFrom.loadFactor != dumpingTo.loadFactor || !dumpingFrom.canLoad){
                    to.handleItem(this, item);
                    from.removeStack(item, 1);
                    dumpingTo.lastUsed = dumpingFrom.lastUsed = 0;
                    unloadTimer -= speed;
                    any = true;
                }else{
                    break;
                }
            }

            if(!any){
                unloadTimer = Math.min(unloadTimer, speed);
                if(freshStats){
                    int backoff = LogicOptimizer.getIdleUnloaderBackoffFrames();
                    if(backoff > 0){
                        idleBackoff = backoff;
                    }
                }
            }
        }

        @Override
        public void draw(){
            super.draw();

            Draw.color(sortItem == null ? Color.clear : sortItem.color);
            Draw.rect(centerRegion, x, y);
            Draw.color();
        }

        @Override
        public void drawSelect(){
            super.drawSelect();
            drawItemSelection(sortItem);
        }

        @Override
        public void configured(Unit builder, Object value){
            super.configured(builder, value);
            idleBackoff = 0;

            if(!headless) recache();
        }

        @Override
        public void buildConfiguration(Table table){
            ItemSelection.buildTable(Unloader.this, table, content.items(), () -> sortItem, this::configure, selectionRows, selectionColumns);
        }

        @Override
        public Item config(){
            return sortItem;
        }

        @Override
        public byte version(){
            return 1;
        }

        @Override
        public void write(Writes write){
            super.write(write);
            write.s(sortItem == null ? -1 : sortItem.id);
        }

        @Override
        public void read(Reads read, byte revision){
            super.read(read, revision);
            int id = revision == 1 ? read.s() : read.b();
            sortItem = id == -1 ? null : content.item(id);
            idleBackoff = 0;
            noSleep();
        }
    }
}
