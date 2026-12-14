package mindustry.world.blocks.defense;

import arc.*;
import arc.graphics.*;
import arc.graphics.g2d.*;
import arc.math.*;
import arc.math.geom.*;
import arc.util.*;
import arc.util.io.*;
import mindustry.annotations.Annotations.*;
import mindustry.core.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.logic.*;
import mindustry.ui.*;
import mindustry.world.*;
import mindustry.world.consumers.*;
import mindustry.world.meta.*;

import static mindustry.Vars.*;

public class OverdriveProjector extends Block{
    public @Load("@-top") TextureRegion topRegion;
    public float reload = 60f;
    public float range = 80f;
    public float speedBoost = 1.25f;
    public float speedBoostPhase = 0.375f;
    public float useTime = 400f;
    public float phaseRangeBoost = 20f;
    public boolean hasBoost = true;
    public Color baseColor = Color.valueOf("feb380");
    public Color phaseColor = Color.valueOf("ffd59e");

    public OverdriveProjector(String name){
        super(name);
        solid = true;
        update = true;
        group = BlockGroup.projectors;
        hasPower = true;
        hasItems = true;
        canOverdrive = false;
        emitLight = true;
        lightRadius = 50f;
        envEnabled |= Env.space;
        ambientSound = Sounds.loopCircuit;
        ambientSoundVolume = 0.13f;
        drawCached = true;
    }

    @Override
    public boolean outputsItems(){
        return false;
    }

    @Override
    public void drawPlace(int x, int y, int rotation, boolean valid){
        super.drawPlace(x, y, rotation, valid);

        Drawf.dashCircle(x * tilesize + offset, y * tilesize + offset, range, baseColor);

        indexer.eachBlock(player.team(), x * tilesize + offset, y * tilesize + offset, range, other -> other.block.canOverdrive, other -> Drawf.selected(other, Tmp.c1.set(baseColor).a(Mathf.absin(4f, 1f))));
    }

    @Override
    public void setStats(){
        stats.timePeriod = useTime;
        super.setStats();

        stats.add(Stat.speedIncrease, "+" + (int)(speedBoost * 100f - 100) + "%");
        stats.add(Stat.range, range / tilesize, StatUnit.blocks);
        stats.add(Stat.productionTime, useTime / 60f, StatUnit.seconds);

        if(hasBoost && findConsumer(f -> f instanceof ConsumeItems) instanceof ConsumeItems items){
            stats.remove(Stat.booster);
            stats.add(Stat.booster, StatValues.itemBoosters("+{0}%", stats.timePeriod, speedBoostPhase * 100f, phaseRangeBoost, items.items));
        }
    }

    @Override
    public void setBars(){
        super.setBars();
        addBar("boost", (OverdriveBuild entity) -> new Bar(() -> Core.bundle.format("bar.boost", Mathf.round(Math.max((entity.realBoost() * 100 - 100), 0))), () -> Pal.accent, () -> entity.realBoost() / (hasBoost ? speedBoost + speedBoostPhase : speedBoost)));
    }

    public class OverdriveBuild extends Building implements Ranged{
        public float heat, charge = Mathf.random(reload), phaseHeat, smoothEfficiency, useProgress;
        private transient int overdriveBackoff;
        private transient float lastOverdriveEff = -1f;

        @Override
        public float range(){
            return range;
        }

        @Override
        public void drawLight(){
            Drawf.light(x, y, lightRadius * smoothEfficiency, baseColor, 0.7f * smoothEfficiency);
        }

        @Override
        public boolean tryFastBackoffTick(){
            if(overdriveBackoff <= 0) return false;
            boolean optionalStable = block.optionalConsumers.length == 0
                || (block.optionalConsumers.length == 1
                    && block.optionalConsumers[0] instanceof ConsumeItems ci
                    && ci.multiplier == Consume.defaultMultiplier
                    && !consumeTriggerValid()
                    && (items == null || items.total() == 0));
            if(LogicOptimizer.isEnabled()
                && enabled
                && !cheating()
                && block.updateConsumers.length == 0
                && block.nonOptionalConsumers.length == 1
                && block.nonOptionalConsumers[0] == block.consPower
                && optionalStable
                && power != null
                && power.status == lastOverdriveEff
                && efficiency == lastOverdriveEff
                && optionalEfficiency <= 0f){
                float nextCharge = charge + heat * Time.delta;
                float nextUseProgress = efficiency > 0f ? useProgress + delta() : useProgress;
                if(nextCharge < reload && nextUseProgress < useTime){
                    charge = nextCharge;
                    useProgress = nextUseProgress;
                    overdriveBackoff--;
                    LogicOptimizer.recordBackoffSkip();
                    return true;
                }
            }
            overdriveBackoff = 0;
            return false;
        }

        @Override
        public void updateTile(){
            smoothEfficiency = Mathf.lerpDelta(smoothEfficiency, efficiency, 0.08f);
            heat = Mathf.lerpDelta(heat, efficiency > 0 ? 1f : 0f, 0.08f);
            charge += heat * Time.delta;

            if(hasBoost){
                phaseHeat = Mathf.lerpDelta(phaseHeat, optionalEfficiency, 0.1f);
            }

            if(charge >= reload){
                float realRange = range + phaseHeat * phaseRangeBoost;

                charge = 0f;
                indexer.eachBlock(this, realRange, other -> other.block.canOverdrive, other -> other.applyBoost(realBoost(), reload + 1f));
            }

            if(efficiency > 0){
                useProgress += delta();
            }

            if(useProgress >= useTime){
                consume();
                useProgress %= useTime;
            }

            int backoff = LogicOptimizer.getSteadyProjectorBackoffFrames();
            if(backoff > 0 && optionalEfficiency <= 0f && (!hasBoost || phaseHeat <= 0.001f) && charge < reload && useProgress < useTime){
                float targetHeat = efficiency > 0f ? 1f : 0f;
                if(Math.abs(smoothEfficiency - efficiency) <= 0.001f && Math.abs(heat - targetHeat) <= 0.001f){
                    overdriveBackoff = backoff;
                    lastOverdriveEff = efficiency;
                }
            }
        }

        public float realBoost(){
            return (speedBoost + phaseHeat * speedBoostPhase) * efficiency;
        }

        @Override
        public void drawSelect(){
            float realRange = range + phaseHeat * phaseRangeBoost;

            indexer.eachBlock(this, realRange, other -> other.block.canOverdrive, other -> Drawf.selected(other, Tmp.c1.set(baseColor).a(Mathf.absin(4f, 1f))));

            Drawf.dashCircle(x, y, realRange, baseColor);
        }

        @Override
        public void drawCached(){
            super.draw();
        }

        @Override
        public void draw(){
            if(!RenderOptimizer.shouldDrawProjectorOverlay()){
                if(Lod.l2) RenderOptimizer.recordSavedDraws(5);
                return;
            }
            if(RenderOptimizer.isEnabled() && heat <= 0.001f){
                RenderOptimizer.recordSavedDraws(5);
                return;
            }

            Draw.color(baseColor, phaseColor, phaseHeat);
            Draw.alpha(heat * Mathf.absin(Time.time, 50f / Mathf.PI2, 1f) * 0.5f * Lod.alpha2);
            Draw.rect(topRegion, x, y);

            float lineAlpha = RenderOptimizer.getProjectorLineAlpha();
            if(lineAlpha >= 1f / 255f){
                float f = 1f - (Time.time / 100f) % 1f;
                Draw.alpha(lineAlpha);
                Lines.stroke((2f * f + 0.1f) * heat);

                float r = Math.max(0f, Mathf.clamp(2f - f * 2f) * size * tilesize / 2f - f - 0.2f), w = Mathf.clamp(0.5f - f) * size * tilesize;
                Lines.beginLine();
                for(int i = 0; i < 4; i++){
                    Lines.linePoint(x + Geometry.d4(i).x * r + Geometry.d4(i).y * w, y + Geometry.d4(i).y * r - Geometry.d4(i).x * w);
                    if(f < 0.5f) Lines.linePoint(x + Geometry.d4(i).x * r - Geometry.d4(i).y * w, y + Geometry.d4(i).y * r + Geometry.d4(i).x * w);
                }
                Lines.endLine(true);
                Lines.stroke(1f);
            }else{
                RenderOptimizer.recordSavedDraws(4);
            }

            Draw.reset();
        }

        @Override
        public void write(Writes write){
            super.write(write);
            write.f(heat);
            write.f(phaseHeat);
        }

        @Override
        public void read(Reads read, byte revision){
            super.read(read, revision);
            heat = read.f();
            phaseHeat = read.f();
            overdriveBackoff = 0;
            lastOverdriveEff = -1f;
        }
    }
}
