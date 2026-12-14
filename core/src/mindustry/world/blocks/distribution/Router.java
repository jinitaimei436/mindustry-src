package mindustry.world.blocks.distribution;

import arc.math.*;
import arc.util.*;
import arc.util.io.*;
import mindustry.*;
import mindustry.content.*;
import mindustry.core.*;
import mindustry.gen.*;
import mindustry.type.*;
import mindustry.world.*;
import mindustry.world.blocks.*;
import mindustry.world.meta.*;

public class Router extends Block{
    public float speed = 8f;

    public Router(String name){
        super(name);
        solid = false;
        underBullets = true;
        update = true;
        hasItems = true;
        itemCapacity = 1;
        group = BlockGroup.transportation;
        unloadable = false;
        noUpdateDisabled = true;
        drawCached = true;
        drawDynamic = false;
    }

    public class RouterBuild extends Building implements ControlBlock{
        protected byte[] cycles = new byte[Vars.content.items().size];
        public Item lastItem;
        public Tile lastInput;
        public float time;
        public @Nullable BlockUnitc unit;
        private transient int jammedBackoff;

        @Override
        public Unit unit(){
            if(unit == null){
                unit = (BlockUnitc)UnitTypes.block.create(team);
                unit.tile(this);
            }
            return (Unit)unit;
        }

        @Override
        public boolean canControl(){
            return size == 1;
        }

        @Override
        public boolean shouldAutoTarget(){
            return false;
        }

        @Override
        public void onProximityUpdate(){
            super.onProximityUpdate();
            jammedBackoff = 0;
            noSleep();
        }

        @Override
        public boolean tryFastBackoffTick(){
            if(jammedBackoff <= 0) return false;
            if(LogicOptimizer.isEnabled() && enabled && !cheating() && !block.hasConsumers && efficiency == 1f && lastItem != null && (unit == null || !isControlled())){
                jammedBackoff--;
                LogicOptimizer.recordBackoffSkip();
                return true;
            }
            jammedBackoff = 0;
            return false;
        }

        @Override
        public void updateTile(){
            if(lastItem == null && items.any()){
                lastItem = items.first();
            }

            if(lastItem != null){
                time += 1f / speed * delta();
                Building target = getTileTarget(lastItem, lastInput, false);

                if(target != null && (time >= 1f || !(target.block instanceof Router || target.block.instantTransfer))){
                    getTileTarget(lastItem, lastInput, true);
                    target.handleItem(this, lastItem);
                    items.remove(lastItem, 1);
                    lastItem = null;
                }else if(target == null && time >= 1f && (unit == null || !isControlled())){
                    int backoff = LogicOptimizer.getJammedJunctionBackoffFrames();
                    if(backoff > 0){
                        jammedBackoff = backoff;
                    }
                }
            }else if(LogicOptimizer.isEnabled() && Mathf.equal(timeScale, 1f) && timeScaleDuration <= 0f){
                sleep();
            }
        }

        @Override
        public int acceptStack(Item item, int amount, Teamc source){
            return 0;
        }

        @Override
        public boolean acceptItem(Building source, Item item){
            return team == source.team && lastItem == null && items.total() == 0;
        }

        @Override
        public void handleItem(Building source, Item item){
            jammedBackoff = 0;
            noSleep();
            items.add(item, 1);
            lastItem = item;
            time = 0f;
            lastInput = source.tile;
        }

        @Override
        public int removeStack(Item item, int amount){
            jammedBackoff = 0;
            int result = super.removeStack(item, amount);
            if(result != 0 && item == lastItem){
                lastItem = null;
            }
            return result;
        }

        @Override
        public void read(Reads read, byte revision){
            super.read(read, revision);
            jammedBackoff = 0;
            noSleep();
        }

        public Building getTileTarget(Item item, Tile from, boolean set){
            if(unit != null && isControlled()){
                unit.health(health);
                unit.ammo((items.total() > 0 ? 1f : 0f));
                unit.team(team);
                unit.set(x, y);

                int angle = Mathf.mod((int)((angleTo(unit.aimX(), unit.aimY()) + 45) / 90), 4);

                if(unit.isShooting()){
                    Building other = nearby(angle);
                    if(other != null && other.acceptItem(this, item)){
                        return other;
                    }
                }

                return null;
            }

            //keep track of target offsets per-item to fix https://github.com/Anuken/Mindustry/issues/12471
            int id = item.id;
            int counter = cycles[id];
            for(int i = 0; i < proximity.size; i++){
                Building other = proximity.get((i + counter) % proximity.size);
                if(set) cycles[id] = ((byte)((cycles[id] + 1) % proximity.size));
                if(other.tile == from && from.block() == Blocks.overflowGate) continue;
                if(other.acceptItem(this, item)){
                    return other;
                }
            }
            return null;
        }
    }
}
