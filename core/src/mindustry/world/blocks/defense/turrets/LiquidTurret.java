package mindustry.world.blocks.defense.turrets;

import arc.struct.*;
import arc.util.*;
import mindustry.content.*;
import mindustry.core.*;
import mindustry.ctype.*;
import mindustry.entities.*;
import mindustry.entities.bullet.*;
import mindustry.gen.*;
import mindustry.logic.*;
import mindustry.type.*;
import mindustry.world.*;
import mindustry.world.blocks.*;
import mindustry.world.consumers.*;
import mindustry.world.meta.*;

import static mindustry.Vars.*;

public class LiquidTurret extends Turret{
    public ObjectMap<Liquid, BulletType> ammoTypes = new ObjectMap<>();
    public boolean extinguish = true;

    public LiquidTurret(String name){
        super(name);
        hasLiquids = true;
        loopSound = Sounds.loopSpray;
        shootSound = Sounds.none;
        smokeEffect = Fx.none;
        shootEffect = Fx.none;
    }

    /** Initializes accepted ammo map. Format: [liquid1, bullet1, liquid2, bullet2...] */
    public void ammo(Object... objects){
        ammoTypes = ObjectMap.of(objects);
    }

    @Override
    public void setStats(){
        super.setStats();

        stats.add(Stat.ammo, StatValues.ammo(ammoTypes, name));
    }

    @Override
    public void init(){
        ammoConsumer = consume(new ConsumeLiquidFilter(i -> ammoTypes.containsKey(i), 1f){

            @Override
            public void update(Building build){

            }

            @Override
            public void display(Stats stats){

            }
        });

        if(targetGround){
            ammoTypes.each((item, type) -> placeOverlapRange = Math.max(placeOverlapRange, range + type.rangeChange + placeOverlapMargin));
        }

        super.init();
    }

    public class LiquidTurretBuild extends TurretBuild{

        @Override
        public boolean shouldActiveSound(){
            return wasShooting && enabled;
        }

        @Override
        public UnlockableContent getAmmoContent(){
            return liquids != null && liquids.currentAmount() > 0f ? liquids.current() : null;
        }

        @Override
        public float getAmmoFraction(){
            return liquids.currentAmount() / liquidCapacity;
        }

        @Override
        public Object senseObject(LAccess sensor){
            return switch(sensor){
                case currentAmmoType -> liquids.current();
                default -> super.senseObject(sensor);
            };
        }

        @Override
        protected float computeIdleAmmoEfficiency(){
            if(liquids == null || !liquids.any()) return 0f;
            Liquid cur = liquids.current();
            float amt = liquids.currentAmount();
            if(amt > 0f && ammoTypes.containsKey(cur)){
                float ed = Time.delta * timeScale;
                if(ed <= 0.00000001f) return 0f;
                return Math.min(amt / ed, 1f);
            }
            return -1f;
        }

        @Override
        protected boolean canContinueIdleBackoff(){
            return !(extinguish && liquids != null && liquids.current().canExtinguish() && Fires.any());
        }

        @Override
        protected float targetSearchInterval(){
            if(extinguish && liquids.current().canExtinguish() && Fires.any()){
                return target != null ? newTargetInterval : targetInterval;
            }
            return super.targetSearchInterval();
        }

        @Override
        protected void findTarget(){
            if(extinguish && liquids.current().canExtinguish()){
                int activeFires = Fires.activeCount();
                if(activeFires > 0){
                    int tx = World.toTile(x), ty = World.toTile(y);
                    int tr = (int)(range / tilesize);
                    float range2 = range * range;
                    Fire result = null;
                    float mindst = 0f;
                    int resultX = 0, resultY = 0;
                    Tiles tiles = world.tiles;

                    if(BuildingHotspotHelper.shouldUseSparseFireScan(activeFires, tr)){
                        IntSeq activeIndices = tiles.activeFireIndices();
                        int[] rawIndices = activeIndices.items;
                        for(int i = 0, n = activeIndices.size; i < n; i++){
                            int arrayPos = rawIndices[i];
                            Fire fire = tiles.getFire(arrayPos);
                            if(fire == null || !fire.isAdded() || fire.fin() >= 1f) continue;
                            Tile other = fire.tile;
                            if(other == null || other.build == this) continue;
                            int fx = other.x, fy = other.y;
                            if(Math.abs(fx - tx) > tr || Math.abs(fy - ty) > tr) continue;
                            if(other.array() != arrayPos) continue;
                            if(other.build != null && other.team() != team) continue;

                            float dst = dst2(fire);
                            if(dst <= range2 && BuildingHotspotHelper.isBetterFireCandidate(dst, fx, fy, result != null, mindst, resultX, resultY)){
                                result = fire;
                                mindst = dst;
                                resultX = fx;
                                resultY = fy;
                            }
                        }
                    }else{
                        int width = tiles.width, height = tiles.height;
                        int minX = Math.max(0, tx - tr), maxX = Math.min(width - 1, tx + tr);
                        int minY = Math.max(0, ty - tr), maxY = Math.min(height - 1, ty + tr);
                        for(int gx = minX; gx <= maxX; gx++){
                            for(int gy = minY; gy <= maxY; gy++){
                                int arrayPos = gy * width + gx;
                                Fire fire = tiles.getFire(arrayPos);
                                if(fire == null || !fire.isAdded() || fire.fin() >= 1f) continue;
                                Tile other = fire.tile;
                                if(other == null || other.x != gx || other.y != gy || other.build == this) continue;
                                if(other.build != null && other.team() != team) continue;

                                float dst = dst2(fire);
                                if(dst <= range2 && (result == null || dst < mindst)){
                                    result = fire;
                                    mindst = dst;
                                }
                            }
                        }
                    }

                    if(result != null){
                        target = result;
                        //don't run standard targeting
                        return;
                    }
                }
            }

            super.findTarget();
        }

        @Override
        public BulletType useAmmo(){
            if(cheating()) return ammoTypes.get(liquids.current());
            BulletType type = ammoTypes.get(liquids.current());
            liquids.remove(liquids.current(), 1f / type.ammoMultiplier);
            return type;
        }

        @Override
        public BulletType peekAmmo(){
            return ammoTypes.get(liquids.current());
        }

        @Override
        public boolean hasAmmo(){
            return ammoTypes.get(liquids.current()) != null && liquids.currentAmount() >= 1f / ammoTypes.get(liquids.current()).ammoMultiplier;
        }

        @Override
        public boolean acceptItem(Building source, Item item){
            return false;
        }

        @Override
        public boolean acceptLiquid(Building source, Liquid liquid){
            return ammoTypes.get(liquid) != null &&
                (liquids.current() == liquid ||
                ((!ammoTypes.containsKey(liquids.current()) || liquids.get(liquids.current()) <= 1f / ammoTypes.get(liquids.current()).ammoMultiplier + 0.001f)));
        }
    }
}
