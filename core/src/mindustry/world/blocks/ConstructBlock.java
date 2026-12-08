package mindustry.world.blocks;

import arc.*;
import arc.Graphics.*;
import arc.Graphics.Cursor.*;
import arc.graphics.g2d.*;
import arc.math.*;
import arc.struct.*;
import arc.util.*;
import arc.util.io.*;
import mindustry.*;
import mindustry.annotations.Annotations.*;
import mindustry.content.*;
import mindustry.entities.*;
import mindustry.entities.units.*;
import mindustry.game.EventType.*;
import mindustry.game.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.logic.*;
import mindustry.type.*;
import mindustry.world.*;
import mindustry.world.blocks.environment.*;
import mindustry.world.blocks.storage.*;
import mindustry.world.blocks.storage.CoreBlock.*;
import mindustry.world.modules.*;

import java.util.*;

import static mindustry.Vars.*;

/** A block in the process of construction. */
public class ConstructBlock extends Block{
    private static final ConstructBlock[] consBlocks = new ConstructBlock[maxBlockSize];

    private static long lastTime = 0;
    private static int pitchSeq = 0;
    private static long lastPlayed;

    public ConstructBlock(int size){
        super("build" + size);
        this.size = size;
        update = true;
        health = 10;
        consumesTap = true;
        solidifes = true;
        generateIcons = false;
        inEditor = false;
        consBlocks[size - 1] = this;
        sync = true;
    }

    /** Returns a ConstructBlock by size. */
    public static ConstructBlock get(int size){
        if(size > maxBlockSize) throw new IllegalArgumentException("No. Don't place ConstructBlocks of size greater than " + maxBlockSize);
        return consBlocks[size - 1];
    }

    /**
     * Piecewise square-root diminishing returns for aggregated single-frame build/deconstruct speed.
     * Baseline S = 1.0 corresponds to a single Gamma (buildSpeed = 1.0):
     * - S <= 1.0: S_eff = S (zero penalty for single/slow builders)
     * - S > 1.0:  S_eff = 1.0 + 0.6 * sqrt(S - 1.0)
     */
    public static float calcEffectiveBuildSpeed(float rawSpeed){
        if(rawSpeed <= 0f || Float.isNaN(rawSpeed)) return 0f;
        if(rawSpeed <= 1f) return rawSpeed;
        return 1f + 0.6f * (float)Math.sqrt(rawSpeed - 1.0);
    }

    @Remote(called = Loc.server)
    public static void deconstructFinish(Tile tile, Block block, Unit builder){
        if(tile == null) return;

        Team team = tile.team();
        if(!headless && fogControl.isVisibleTile(Vars.player.team(), tile.x, tile.y)){
            block.breakEffect.at(tile.drawx(), tile.drawy(), block.size, block.mapColor);
            if(shouldPlay()) block.breakSound.at(tile, block.breakPitchChange ? calcPitch(false) : 1f);
        }
        Events.fire(new BlockBuildEndEvent(tile, builder, team, true, null));
        tile.remove();
    }

    @Remote(called = Loc.server)
    public static void constructFinish(Tile tile, Block block, @Nullable Unit builder, byte rotation, Team team, Object config){
        if(tile == null) return;

        float healthf = tile.build == null ? 1f : tile.build.healthf();
        Seq<Building> prev = tile.build instanceof ConstructBuild co ? co.prevBuild : null;

        if(block instanceof OverlayFloor overlay){
            tile.setOverlay(overlay);
        }else if(block instanceof Floor floor){
            tile.setFloor(floor);
            if(!(tile.overlay() instanceof OverlayFloor) && !floor.supportsOverlay){
                tile.setOverlay(Blocks.air);
            }
        }else{
            tile.setBlock(block, team, rotation);
        }

        if(tile.build != null && tile.build.block == block){
            tile.build.health = block.health * healthf;

            if(config != null){
                tile.build.configured(builder, config);
            }

            if(prev != null && prev.size > 0){
                tile.build.overwrote(prev);
            }

            if(builder != null && builder.getControllerName() != null){
                tile.build.lastAccessed = builder.getControllerName();
            }

            //make sure block indexer knows it's damaged
            indexer.notifyHealthChanged(tile.build);

            //last builder was this local client player, call placed()
            if(!headless && builder == player.unit()){
                tile.build.playerPlaced(config);
            }
        }

        if(fogControl.isVisibleTile(team, tile.x, tile.y)){
            block.placeEffect.at(tile.drawx(), tile.drawy(), block.size);
            if(shouldPlay()) block.placeSound.at(tile, block.placePitchChange ? calcPitch(true) : 1f);
        }

        block.placeEnded(tile, builder, rotation, config);

        Events.fire(new BlockBuildEndEvent(tile, builder, team, false, config));
    }

    static boolean shouldPlay(){
        if(Time.timeSinceMillis(lastPlayed) >= 32){
            lastPlayed = Time.millis();
            return true;
        }else{
            return false;
        }
    }

    static float calcPitch(boolean up){
        if(Time.timeSinceMillis(lastTime) < 16 * 30){
            lastTime = Time.millis();
            pitchSeq ++;
            if(pitchSeq > 30){
                pitchSeq = 0;
            }
            return 1f + Mathf.clamp(pitchSeq / 30f) * (up ? 1.9f : -0.4f);
        }else{
            pitchSeq = 0;
            lastTime = Time.millis();
            return Mathf.random(0.7f, 1.3f);
        }
    }

    public static void playRepairSound(Team team, Tile tile){
        if(!headless && shouldPlay() && fogControl.isVisibleTile(team, tile.x, tile.y)) Sounds.blockRepair.at(tile, calcPitch(true));
    }

    public static void constructed(Tile tile, Block block, Unit builder, byte rotation, Team team, Object config){
        Call.constructFinish(tile, block, builder, rotation, team, config);
        if(tile.build != null){
            tile.build.placed();
        }
    }

    @Override
    public boolean isHidden(){
        return true;
    }

    public class ConstructBuild extends Building{
        /** The recipe of the block that is being (de)constructed. Never null. */
        public Block current = Blocks.air;
        /** The block that used to be here. Never null. */
        public Block previous = Blocks.air;
        /** Buildings that previously occupied this location. */
        public @Nullable Seq<Building> prevBuild;

        public float progress = 0;
        public float buildCost;
        public @Nullable Object lastConfig;
        public @Nullable Unit lastBuilder;
        public boolean wasConstructing, activeDeconstruct;
        public float constructColor;

        private @Nullable float[] accumulator;
        private @Nullable float[] totalAccumulator;
        private @Nullable int[] itemsLeft;

        private static final int maxSubTicks = 10;

        /** Transient single-frame accumulation state for order-independent diminishing returns (never serialized). */
        public transient float pendingConstructAmount = 0f;
        public transient float pendingDeconstructAmount = 0f;
        private transient @Nullable float[] pendingConstructBuckets;
        private transient @Nullable float[] pendingDeconstructBuckets;
        private transient int maxConstructBucket = -1;
        private transient int maxDeconstructBucket = -1;
        public transient @Nullable Unit pendingBuilder;
        public transient @Nullable Building pendingCore;
        public transient @Nullable Object pendingConfig;
        /** Absolute progress delta from the most recently settled frame, used by BuilderComp for stuck detection. */
        public transient float lastFrameProgressDelta = 0f;
        /** True once at least one deferred construct/deconstruct frame has been settled on this ConstructBuild. */
        public transient boolean hasSettledFrame = false;
        private transient boolean lastSettledWasConstructing = true;

        /** Delegating pure helper for callers referencing ConstructBuild.calcEffectiveBuildSpeed directly. */
        public static float calcEffectiveBuildSpeed(float rawSpeed){
            return ConstructBlock.calcEffectiveBuildSpeed(rawSpeed);
        }

        private boolean isCoreOrCoreZone(){
            if(current instanceof CoreBlock || previous instanceof CoreBlock) return true;
            return tile != null && tile.floor() != null && (tile.floor().allowCorePlacement || tile.floor() == Blocks.coreZone);
        }

        @Override
        public void applyBoost(float intensity, float duration){
            if(isCoreOrCoreZone()) return;
            super.applyBoost(intensity, duration);
        }

        private void clearPending(){
            pendingConstructAmount = 0f;
            pendingDeconstructAmount = 0f;
            if(pendingConstructBuckets != null && maxConstructBucket >= 0){
                Arrays.fill(pendingConstructBuckets, 0, maxConstructBucket + 1, 0f);
            }
            if(pendingDeconstructBuckets != null && maxDeconstructBucket >= 0){
                Arrays.fill(pendingDeconstructBuckets, 0, maxDeconstructBucket + 1, 0f);
            }
            maxConstructBucket = -1;
            maxDeconstructBucket = -1;
            pendingBuilder = null;
            pendingCore = null;
            pendingConfig = null;
        }

        private float resolvePendingEffectiveAmount(float totalPending, @Nullable float[] buckets, int maxBucket){
            if(totalPending <= 0f || Float.isNaN(totalPending)) return 0f;
            if(buckets == null || maxBucket < 0){
                return convertPendingAmountToEffective(totalPending);
            }
            float totalEffective = 0f;
            for(int i = 0; i <= maxBucket; i++){
                float bucketAmount = buckets[i];
                if(bucketAmount > 0f){
                    totalEffective += convertPendingAmountToEffective(bucketAmount);
                }
            }
            return totalEffective;
        }

        private float convertPendingAmountToEffective(float pendingAmount){
            if(pendingAmount <= 0f || Float.isNaN(pendingAmount)) return 0f;
            if(!Float.isFinite(pendingAmount) || buildCost <= 0f) return 1f;

            float ruleSpeed = state != null && state.rules != null ? state.rules.buildSpeed(team) : 1f;
            if(ruleSpeed <= 0f) return 0f;

            float perUnitAmount = ruleSpeed / buildCost;
            if(perUnitAmount <= 0f || !Float.isFinite(perUnitAmount)) return pendingAmount;

            float rawSpeed = pendingAmount / perUnitAmount;
            float effSpeed = ConstructBlock.calcEffectiveBuildSpeed(rawSpeed);
            float ts = isCoreOrCoreZone() ? 1f : Math.max(0f, timeScale());
            return effSpeed * perUnitAmount * ts;
        }

        @Override
        public String getDisplayName(){
            return Core.bundle.format("block.constructing", current.localizedName);
        }

        @Override
        public TextureRegion getDisplayIcon(){
            return current.fullIcon;
        }

        @Override
        public boolean checkSolid(){
            return current.solid || previous.solid;
        }

        @Override
        public Cursor getCursor(){
            return interactable(player.team()) ? SystemCursor.hand : SystemCursor.arrow;
        }

        @Override
        public void tapped(){
            //if the target is constructable, begin constructing
            if(current.isPlaceable() && player.isBuilder()){
                if(control.input.buildWasAutoPaused && !control.input.isBuilding){
                    control.input.isBuilding = true;
                }
                player.unit().addBuild(new BuildPlan(tile.x, tile.y, rotation, current, lastConfig), false);
            }
        }

        @Override
        public double sense(LAccess sensor){
            return switch(sensor){
                case progress -> Mathf.clamp(progress);
                case breaking -> activeDeconstruct ? 1 : 0;
                default -> super.sense(sensor);
            };
        }

        @Override
        public Object senseObject(LAccess sensor){
            return switch(sensor){
                case building -> current;
                default -> super.senseObject(sensor);
            };
        }

        @Override
        public void onDestroyed(){
            Fx.blockExplosionSmoke.at(tile);

            if(!tile.floor().solid && tile.floor().hasSurface()){
                Effect.rubble(x, y, size);
            }
        }

        @Override
        public void updateTile(){
            //auto-remove air blocks
            if(current == Blocks.air){
                remove();
                return;
            }

            float prevProgress = progress;
            boolean settled = false;

            if(pendingConstructAmount > 0f && pendingConstructAmount >= pendingDeconstructAmount){
                float effAmount = resolvePendingEffectiveAmount(pendingConstructAmount, pendingConstructBuckets, maxConstructBucket);
                applyConstructProgress(pendingBuilder, pendingCore, effAmount, pendingConfig, false);
                lastSettledWasConstructing = true;
                settled = true;
            }else if(pendingDeconstructAmount > 0f){
                float effAmount = resolvePendingEffectiveAmount(pendingDeconstructAmount, pendingDeconstructBuckets, maxDeconstructBucket);
                applyDeconstructProgress(pendingBuilder, pendingCore, effAmount, false);
                lastSettledWasConstructing = false;
                settled = true;
            }

            if(settled){
                lastFrameProgressDelta = Math.abs(progress - prevProgress);
                hasSettledFrame = true;
            }
            clearPending();

            constructColor = Mathf.lerpDelta(constructColor, activeDeconstruct ? 1f : 0f, 0.2f);
            activeDeconstruct = false;
        }

        @Override
        public void draw(){
            //do not draw air
            if(current == Blocks.air) return;

            if(previous != current && previous != Blocks.air && previous.fullIcon.found()){
                Draw.rect(previous.fullIcon, x, y, previous.rotate ? rotdeg() : 0);
            }

            Draw.draw(Layer.blockBuilding, () -> {
                Draw.color(Pal.accent, Pal.remove, constructColor);
                boolean noOverrides = current.regionRotated1 == -1 && current.regionRotated2 == -1;
                int i = 0;

                for(TextureRegion region : current.getGeneratedIcons()){
                    Shaders.blockbuild.region = region;
                    Shaders.blockbuild.time = Time.time;
                    Shaders.blockbuild.progress = progress;

                    Draw.rect(region, x, y, current.rotate && (noOverrides || current.regionRotated2 == i || current.regionRotated1 == i) ? rotdeg() + current.visualRotationOffset : 0);
                    Draw.flush();
                    i ++;
                }

                Draw.color();
            });
        }

        public void construct(Unit builder, @Nullable Building core, float amount, Object config){
            constructSubTick(builder, core, amount, config, 0);
        }

        public void constructSubTick(Unit builder, @Nullable Building core, float amount, Object config, int subTick){
            if(accumulator == null || totalAccumulator == null) return;

            wasConstructing = true;
            activeDeconstruct = false;

            if(builder != null && builder.isPlayer()){
                lastBuilder = builder;
            }

            if(config != null || lastConfig == null){
                lastConfig = config;
            }

            boolean infinite = team.rules().infiniteResources || state.rules.infiniteResources;
            if(infinite){
                applyConstructProgress(builder, core, amount, config, true);
                lastFrameProgressDelta = 1f;
                hasSettledFrame = true;
                lastSettledWasConstructing = true;
                return;
            }

            if(amount > 0f && !Float.isNaN(amount)){
                pendingConstructAmount += amount;
                int idx = Mathf.clamp(subTick, 0, maxSubTicks - 1);
                if(pendingConstructBuckets == null){
                    pendingConstructBuckets = new float[maxSubTicks];
                }
                pendingConstructBuckets[idx] += amount;
                if(idx > maxConstructBucket){
                    maxConstructBucket = idx;
                }
            }
            if(core != null || pendingCore == null){
                pendingCore = core;
            }
            if(config != null || pendingConfig == null){
                pendingConfig = config;
            }
            if(pendingBuilder == null || (builder != null && builder.isPlayer())){
                pendingBuilder = builder;
            }
        }

        private void applyConstructProgress(@Nullable Unit builder, @Nullable Building core, float amount, @Nullable Object config, boolean infinite){
            if(accumulator == null || totalAccumulator == null) return;

            if(builder != null && builder.isPlayer()){
                lastBuilder = builder;
            }

            if(current.requirements.length != accumulator.length || totalAccumulator.length != current.requirements.length){
                setConstruct(previous, current);
            }

            float maxProgress = core == null || infinite ? amount : checkRequired(core.items, amount, false);

            for(int i = 0; i < current.requirements.length; i++){
                int reqamount = Math.round(state.rules.buildCostMultiplier * current.requirements[i].amount);
                accumulator[i] += Math.min(reqamount * maxProgress, reqamount - totalAccumulator[i]); //add min amount progressed to the accumulator
                totalAccumulator[i] = Math.min(totalAccumulator[i] + reqamount * maxProgress, reqamount);
            }

            maxProgress = core == null || infinite ? maxProgress : checkRequired(core.items, maxProgress, true);

            progress = Mathf.clamp(progress + maxProgress);

            if(progress >= 1f || infinite){
                boolean canFinish = !current.isOverPlacementLimit(team);

                //look at leftover resources to consume, get them from the core if necessary, delay building if not
                if(!infinite){
                    for(int i = 0; i < itemsLeft.length; i++){
                        if(itemsLeft[i] > 0){
                            if(core != null && core.items.has(current.requirements[i].item, itemsLeft[i])){
                                core.items.remove(current.requirements[i].item, itemsLeft[i]);
                                itemsLeft[i] = 0;
                            }else{
                                canFinish = false;
                                break;
                            }
                        }
                    }
                }

                if(canFinish){
                    if(lastBuilder == null) lastBuilder = builder;
                    if(!net.client()){
                        Team buildTeam = builder != null ? builder.team : team;
                        constructed(tile, current, lastBuilder, (byte)rotation, buildTeam, config != null ? config : lastConfig);
                    }
                }
            }
        }

        public void deconstruct(Unit builder, @Nullable CoreBuild core, float amount){
            deconstruct(builder, (Building)core, amount);
        }

        public void deconstruct(Unit builder, @Nullable Building core, float amount){
            deconstructSubTick(builder, core, amount, 0);
        }

        public void deconstructSubTick(Unit builder, @Nullable Building core, float amount, int subTick){
            if(accumulator == null || totalAccumulator == null) return;

            wasConstructing = false;
            activeDeconstruct = true;

            if(builder != null && builder.isPlayer()){
                lastBuilder = builder;
            }

            boolean infinite = team.rules().infiniteResources || state.rules.infiniteResources;
            if(infinite){
                applyDeconstructProgress(builder, core, amount, true);
                lastFrameProgressDelta = 1f;
                hasSettledFrame = true;
                lastSettledWasConstructing = false;
                return;
            }

            if(amount > 0f && !Float.isNaN(amount)){
                pendingDeconstructAmount += amount;
                int idx = Mathf.clamp(subTick, 0, maxSubTicks - 1);
                if(pendingDeconstructBuckets == null){
                    pendingDeconstructBuckets = new float[maxSubTicks];
                }
                pendingDeconstructBuckets[idx] += amount;
                if(idx > maxDeconstructBucket){
                    maxDeconstructBucket = idx;
                }
            }
            if(core != null || pendingCore == null){
                pendingCore = core;
            }
            if(pendingBuilder == null || (builder != null && builder.isPlayer())){
                pendingBuilder = builder;
            }
        }

        private void applyDeconstructProgress(@Nullable Unit builder, @Nullable Building core, float amount, boolean infinite){
            if(accumulator == null || totalAccumulator == null) return;

            //reset accumulated resources when switching modes from construct to deconstruct
            if(lastSettledWasConstructing){
                Arrays.fill(accumulator, 0);
                Arrays.fill(totalAccumulator, 0);
            }

            float deconstructMultiplier = state.rules.deconstructRefundMultiplier;

            if(builder != null && builder.isPlayer()){
                lastBuilder = builder;
            }

            ItemStack[] requirements = current.requirements;
            if(requirements.length != accumulator.length || totalAccumulator.length != requirements.length){
                setDeconstruct(current);
            }

            int coreCap = core instanceof CoreBuild cb ? cb.storageCapacity : (core != null && core.block != null ? core.block.itemCapacity : 0);

            //make sure you take into account that you can't deconstruct more than there is deconstructed
            float clampedAmount = Math.min(amount, progress);

            for(int i = 0; i < requirements.length; i++){
                int reqamount = Math.round(state.rules.buildCostMultiplier * requirements[i].amount);
                accumulator[i] += Math.min(clampedAmount * deconstructMultiplier * reqamount, deconstructMultiplier * reqamount - totalAccumulator[i]); //add scaled amount progressed to the accumulator
                totalAccumulator[i] = Math.min(totalAccumulator[i] + reqamount * clampedAmount * deconstructMultiplier, reqamount);

                int accumulated = (int)(accumulator[i]); //get amount

                if(clampedAmount > 0 && accumulated > 0){ //if it's positive, add it to the core
                    if(core != null && core.items != null && requirements[i].item.unlockedNowHost()){ //only accept items that are unlocked
                        int accepting = Math.min(accumulated, Math.max(0, coreCap - core.items.get(requirements[i].item)));
                        //transfer items directly, as this is not production.
                        if(!infinite) core.items.add(requirements[i].item, accepting);
                        itemsLeft[i] += accepting;
                        accumulator[i] -= accepting;
                    }else{
                        accumulator[i] -= accumulated;
                    }
                }
            }

            progress = Mathf.clamp(progress - amount);

            if(progress <= current.deconstructThreshold || infinite){
                //add any leftover items that weren't obtained due to rounding errors
                if(core != null && core.items != null && !infinite){
                    for(int i = 0; i < itemsLeft.length; i++){
                        int target = Mathf.round(requirements[i].amount * state.rules.buildCostMultiplier * state.rules.deconstructRefundMultiplier);
                        int remaining = target - itemsLeft[i];

                        if(requirements[i].item.unlockedNowHost()){
                            core.items.add(requirements[i].item, Mathf.clamp(remaining, 0, Math.max(0, coreCap - core.items.get(requirements[i].item))));
                        }
                        itemsLeft[i] = target;
                    }
                }

                if(lastBuilder == null) lastBuilder = builder;
                Call.deconstructFinish(tile, this.current, lastBuilder);
            }
        }

        private float checkRequired(ItemModule inventory, float amount, boolean remove){
            float maxProgress = amount;
            boolean infinite = team.rules().infiniteResources || state.rules.infiniteResources;

            for(int i = 0; i < current.requirements.length; i++){
                //there is no need to remove items that have already been fully taken out
                if(itemsLeft[i] == 0){
                    continue;
                }

                int sclamount = Math.round(state.rules.buildCostMultiplier * current.requirements[i].amount);
                int required = (int)(accumulator[i]); //calculate items that are required now

                if(inventory.get(current.requirements[i].item) == 0 && sclamount != 0){
                    maxProgress = 0f;
                }else if(required > 0){ //if this amount is positive...
                    //calculate how many items it can actually use
                    int maxUse = Math.min(required, inventory.get(current.requirements[i].item));
                    //get this as a fraction
                    float fraction = maxUse / (float)required;

                    //move max progress down if this fraction is less than 1
                    maxProgress = Math.min(maxProgress, maxProgress * fraction);

                    accumulator[i] -= maxUse;

                    //remove stuff that is actually used
                    if(remove && !infinite){
                        inventory.remove(current.requirements[i].item, maxUse);
                        itemsLeft[i] -= maxUse;
                    }
                }
                //else, no items are required yet, so just keep going
            }

            return maxProgress;
        }

        @Override
        public float progress(){
            return progress;
        }

        public void setConstruct(Block previous, Block block){
            if(block == null) return;

            this.constructColor = 0f;
            this.wasConstructing = true;
            this.lastSettledWasConstructing = true;
            this.lastFrameProgressDelta = 0f;
            this.hasSettledFrame = false;
            clearPending();
            this.current = block;
            this.previous = previous;
            this.buildCost = block.buildTime * state.rules.buildCostMultiplier;
            this.itemsLeft = new int[block.requirements.length];
            this.accumulator = new float[block.requirements.length];
            this.totalAccumulator = new float[block.requirements.length];

            ItemStack[] requirements = current.requirements;
            for(int i = 0; i < requirements.length; i++){
                this.itemsLeft[i] = Mathf.round(requirements[i].amount * state.rules.buildCostMultiplier);
            }
            pathfinder.updateTile(tile);
        }

        public void setDeconstruct(Block previous){
            if(previous == null) return;

            this.constructColor = 1f;
            this.wasConstructing = false;
            this.lastSettledWasConstructing = false;
            this.lastFrameProgressDelta = 0f;
            this.hasSettledFrame = false;
            clearPending();
            this.previous = previous;
            this.progress = 1f;
            this.current = previous;
            this.buildCost = previous.buildTime * state.rules.buildCostMultiplier;
            this.itemsLeft = new int[previous.requirements.length];
            this.accumulator = new float[previous.requirements.length];
            this.totalAccumulator = new float[previous.requirements.length];
            pathfinder.updateTile(tile);
        }

        @Override
        public byte version(){
            return 1;
        }

        @Override
        public void write(Writes write){
            super.write(write);
            write.f(progress);
            write.s(previous.id);
            write.s(current.id);

            if(accumulator == null){
                write.b(-1);
            }else{
                write.b(accumulator.length);
                for(int i = 0; i < accumulator.length; i++){
                    write.f(accumulator[i]);
                    write.f(totalAccumulator[i]);
                    write.i(itemsLeft[i]);
                }
            }
        }

        @Override
        public void read(Reads read, byte revision){
            super.read(read, revision);
            progress = read.f();
            short pid = read.s();
            short rid = read.s();
            byte acsize = read.b();

            if(acsize != -1){
                accumulator = new float[acsize];
                totalAccumulator = new float[acsize];
                itemsLeft = new int[acsize];
                for(int i = 0; i < acsize; i++){
                    accumulator[i] = read.f();
                    totalAccumulator[i] = read.f();
                    if(revision >= 1){
                        itemsLeft[i] = read.i();
                    }
                }
            }

            if(pid != -1) previous = content.block(pid);
            if(rid != -1) current = content.block(rid);

            if(previous == null) previous = Blocks.air;
            if(current == null) current = Blocks.air;

            buildCost = current.buildTime * state.rules.buildCostMultiplier;
        }
    }
}
