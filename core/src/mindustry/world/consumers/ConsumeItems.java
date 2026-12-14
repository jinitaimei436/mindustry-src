package mindustry.world.consumers;

import arc.scene.ui.layout.*;
import mindustry.gen.*;
import mindustry.type.*;
import mindustry.ui.*;
import mindustry.world.*;
import mindustry.world.meta.*;

public class ConsumeItems extends Consume{
    public final ItemStack[] items;
    private final boolean requiresPositiveItem;

    public ConsumeItems(ItemStack[] items){
        this.items = items;
        boolean positive = false;
        if(items != null){
            for(var stack : items){
                if(stack != null && stack.amount > 0){
                    positive = true;
                    break;
                }
            }
        }
        this.requiresPositiveItem = positive;
    }

    /** Mods.*/
    protected ConsumeItems(){
        this(ItemStack.empty);
    }

    @Override
    public void apply(Block block){
        block.hasItems = true;
        block.acceptsItems = true;
        for(var stack : items){
            if(stack.item.id < block.itemFilter.length) block.itemFilter[stack.item.id] = true;
        }
    }

    @Override
    public void build(Building build, Table table){
        table.table(c -> {
            int i = 0;
            for(var stack : items){
                c.add(new ReqImage(StatValues.stack(stack.item, Math.round(stack.amount * multiplier.get(build))),
                () -> build.items.has(stack.item, Math.round(stack.amount * multiplier.get(build))))).padRight(8);
                if(++i % 4 == 0) c.row();
            }
        }).left();
    }

    @Override
    public void trigger(Building build){
        for(var stack : items){
            build.items.remove(stack.item, Math.round(stack.amount * multiplier.get(build)));
        }
    }

    @Override
    public float efficiency(Building build){
        if(build.consumeTriggerValid()) return 1f;
        if(multiplier == defaultMultiplier){
            if(requiresPositiveItem && build.items.total() == 0) return 0f;
            return build.items.has(items) ? 1f : 0f;
        }
        return build.items.has(items, multiplier.get(build)) ? 1f : 0f;
    }

    @Override
    public void display(Stats stats){
        stats.add(booster ? Stat.booster : Stat.input, stats.timePeriod < 0 ? StatValues.items(items) : StatValues.items(stats.timePeriod, items));
    }
}
