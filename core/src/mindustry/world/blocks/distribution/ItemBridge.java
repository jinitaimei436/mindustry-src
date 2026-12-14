package mindustry.world.blocks.distribution;

import arc.func.*;
import arc.graphics.*;
import arc.graphics.g2d.*;
import arc.math.*;
import arc.math.geom.*;
import arc.struct.*;
import arc.util.*;
import arc.util.io.*;
import mindustry.annotations.Annotations.*;
import mindustry.core.*;
import mindustry.entities.*;
import mindustry.entities.units.*;
import mindustry.game.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.input.*;
import mindustry.type.*;
import mindustry.world.*;
import mindustry.world.meta.*;

import static mindustry.Vars.*;

public class ItemBridge extends Block{
    public final int timerCheckMoved = timers ++;

    public int range;
    public float transportTime;
    public @Load("@-end") TextureRegion endRegion;
    public @Load("@-bridge") TextureRegion bridgeRegion;
    public @Load("@-arrow") TextureRegion arrowRegion;

    public boolean fadeIn = true;
    public boolean moveArrows = true;
    public boolean pulse = false;
    /** If true, only allows this bridge to link with the same block type. Otherwise this can link with any ItemBridge. */
    public boolean linkSameType = true;
    public float arrowSpacing = 4f, arrowOffset = 2f, arrowPeriod = 0.4f;
    public float arrowTimeScl = 6.2f;
    public float bridgeWidth = 6.5f;
    /** If true, this bridge will not accept items or liquids when disabled. */
    public boolean noAcceptDisabled = false;

    //for autolink
    public @Nullable ItemBridgeBuild lastBuild;

    public ItemBridge(String name){
        super(name);
        update = true;
        solid = true;
        underBullets = true;
        hasPower = true;
        itemCapacity = 10;
        configurable = true;
        hasItems = true;
        unloadable = false;
        group = BlockGroup.transportation;
        noUpdateDisabled = true;
        allowDiagonal = false;
        copyConfig = false;
        ignoreResizeConfig = true;
        diagonalConfigInventory = true;
        priority = TargetPriority.transport;
        delayLandingConfig = true;
        drawCached = true;

        //point2 config is relative
        config(Point2.class, (ItemBridgeBuild tile, Point2 i) -> tile.link = Point2.pack(i.x + tile.tileX(), i.y + tile.tileY()));
        //integer is not
        config(Integer.class, (ItemBridgeBuild tile, Integer i) -> tile.link = i);
    }

    @Override
    public void setStats(){
        super.setStats();
        if(transportTime != 0f){
            stats.add(Stat.itemsMoved, 60f / transportTime, StatUnit.itemsSecond);
        }
    }

    private static int currentFindX, currentFindY;
    private static BuildPlan currentPlan;
    private static final Boolf<BuildPlan> planFinder = other -> other.block == currentPlan.block && currentPlan != other && currentFindX == other.x && currentFindY == other.y;

    @Override
    public void drawPlanConfigTop(BuildPlan plan, Eachable<BuildPlan> list){
        if(plan.config instanceof Point2 p && (Math.abs(p.x) <= range && Math.abs(p.y) <= range && (p.x == 0 || p.y == 0))){
            currentFindX = plan.x + p.x;
            currentFindY = plan.y + p.y;
            currentPlan = plan;
            var otherReq = findPlan(list, currentFindX, currentFindY, planFinder);

            if(otherReq != null){
                drawBridge(plan, otherReq.drawx(), otherReq.drawy(), 0);
            }
        }
    }

    public void drawBridge(BuildPlan req, float ox, float oy, float flip){
        if(Mathf.zero(Renderer.bridgeOpacity)) return;
        Draw.alpha(Renderer.bridgeOpacity);

        Lines.stroke(bridgeWidth);

        Tmp.v1.set(ox, oy).sub(req.drawx(), req.drawy()).setLength(tilesize/2f);

        Lines.line(
        bridgeRegion,
        req.drawx() + Tmp.v1.x,
        req.drawy() + Tmp.v1.y,
        ox - Tmp.v1.x,
        oy - Tmp.v1.y, false
        );

        Draw.rect(arrowRegion, (req.drawx() + ox) / 2f, (req.drawy() + oy) / 2f,
        Angles.angle(req.drawx(), req.drawy(), ox, oy) + flip);

        Draw.reset();
    }

    @Override
    public void drawPlace(int x, int y, int rotation, boolean valid){
        super.drawPlace(x, y, rotation, valid);

        Tile link = findLink(x, y);

        for(int i = 0; i < 4; i++){
            Drawf.dashLine(Pal.placing,
            x * tilesize + Geometry.d4[i].x * (tilesize / 2f + 2),
            y * tilesize + Geometry.d4[i].y * (tilesize / 2f + 2),
            x * tilesize + Geometry.d4[i].x * (range) * tilesize,
            y * tilesize + Geometry.d4[i].y * (range) * tilesize);
        }

        Draw.reset();
        Draw.color(Pal.placing);
        Lines.stroke(1f);
        if(link != null && Math.abs(link.x - x) + Math.abs(link.y - y) > 1){
            int rot = link.absoluteRelativeTo(x, y);
            float w = (link.x == x ? tilesize : Math.abs(link.x - x) * tilesize - tilesize);
            float h = (link.y == y ? tilesize : Math.abs(link.y - y) * tilesize - tilesize);
            Lines.rect((x + link.x) / 2f * tilesize - w / 2f, (y + link.y) / 2f * tilesize - h / 2f, w, h);

            Draw.rect("bridge-arrow", link.x * tilesize + Geometry.d4(rot).x * tilesize, link.y * tilesize + Geometry.d4(rot).y * tilesize, link.absoluteRelativeTo(x, y) * 90);
        }
        Draw.reset();
    }

    public boolean linkValid(Tile tile, Tile other){
        return linkValid(tile, other, true);
    }

    public boolean linkValid(Tile tile, Tile other, boolean checkDouble){
        if(other == null || tile == null || !positionsValid(tile.x, tile.y, other.x, other.y, linkSameType ? range
            : Math.max(tile.block() instanceof ItemBridge bt ? bt.range : range, other.block() instanceof ItemBridge bo ? bo.range : range))) return false;
        if(!linkSameType){
            //false if at least 1 module isn't  shared
            if(!(tile.block().hasItems && other.block().hasItems) && !(tile.block().hasLiquids && other.block().hasLiquids)) return false;
        }

        return ((linkSameType ? other.block() == tile.block() && tile.block() == this : (other.block() instanceof ItemBridge && tile.block() instanceof ItemBridge))
            || (!(tile.block() instanceof ItemBridge) && other.block() == this))
            && (other.team() == tile.team() || tile.block() != this)
            && (!checkDouble || ((ItemBridgeBuild)other.build).link != tile.pos());
    }

    public boolean positionsValid(int x1, int y1, int x2, int y2){
        return positionsValid(x1, y1, x2, y2, range);
    }

    public boolean positionsValid(int x1, int y1, int x2, int y2, int baseRange){
        if(x1 == x2){
            return Math.abs(y1 - y2) <= baseRange;
        }else if(y1 == y2){
            return Math.abs(x1 - x2) <= baseRange;
        }else{
            return false;
        }
    }

    public Tile findLink(int x, int y){
        Tile tile = world.tile(x, y);
        if(tile != null && lastBuild != null && linkValid(tile, lastBuild.tile) && lastBuild.tile != tile && lastBuild.link == -1){
            return lastBuild.tile;
        }
        return null;
    }

    @Override
    public void init(){
        super.init();
        updateClipRadius((range + 0.5f) * tilesize);
    }

    @Override
    public void handlePlacementLine(Seq<BuildPlan> plans){
        for(int i = 0; i < plans.size - 1; i++){
            var cur = plans.get(i);
            var next = plans.get(i + 1);
            if(positionsValid(cur.x, cur.y, next.x, next.y)){
                cur.config = new Point2(next.x - cur.x, next.y - cur.y);
            }
        }
    }

    @Override
    public void changePlacementPath(Seq<Point2> points, int rotation){
        Placement.calculateNodes(points, this, rotation, (point, other) -> Math.max(Math.abs(point.x - other.x), Math.abs(point.y - other.y)) <= range);
    }

    public class ItemBridgeBuild extends Building{
        public int link = -1;
        public IntSeq incoming = new IntSeq(false, 4);
        public float warmup;
        public float time = -8f, timeSpeed;
        public boolean wasMoved, moved, hadValidLink;
        public float transportCounter;
        private transient int cachedLinkPos = Integer.MIN_VALUE;
        private transient @Nullable Tile cachedSelfTile;
        private transient @Nullable Team cachedSelfTeam;
        private transient @Nullable Tile cachedLinkTile;
        private transient @Nullable ItemBridgeBuild cachedLinkBuild;
        private transient boolean cachedLinkValid;
        private transient @Nullable Building cachedInvalidBuild;
        private transient @Nullable Team cachedInvalidTeam;
        private transient int cachedInvalidOtherLink = Integer.MIN_VALUE;
        private transient boolean linkRegisteredInTarget;
        private transient int cachedTargetIncomingVersion = -1;
        private transient int incomingVersion;
        private transient @Nullable ItemBridgeBuild[] incomingCache;
        private transient int incomingCacheSize = -1;
        private transient @Nullable Tile cachedIncomingTile;
        private transient @Nullable Team cachedIncomingTeam;
        protected transient int bridgeBackoff;
        protected transient boolean transportBlockedThisTick;
        protected transient float lastBackoffEfficiency = -1f;
        protected transient float lastBackoffPowerStatus = -1f;

        public void wakeBridge(){
            bridgeBackoff = 0;
        }

        protected void wakeUpstreamBridges(){
            if(incomingCache != null && incomingCacheSize > 0){
                for(int i = 0; i < incomingCacheSize; i++){
                    ItemBridgeBuild src = incomingCache[i];
                    if(src != null){
                        src.bridgeBackoff = 0;
                    }
                }
            }
        }

        protected void invalidateLinkCache(){
            cachedLinkPos = Integer.MIN_VALUE;
            cachedSelfTile = null;
            cachedSelfTeam = null;
            cachedLinkTile = null;
            cachedLinkBuild = null;
            cachedLinkValid = false;
            cachedInvalidBuild = null;
            cachedInvalidTeam = null;
            cachedInvalidOtherLink = Integer.MIN_VALUE;
            linkRegisteredInTarget = false;
            cachedTargetIncomingVersion = -1;
            incomingVersion++;
            incomingCacheSize = -1;
            cachedIncomingTile = null;
            cachedIncomingTeam = null;
            bridgeBackoff = 0;
            lastBackoffPowerStatus = -1f;
        }

        protected @Nullable Tile resolveValidLink(){
            if(tile == null) return null;
            int curLink = link;
            if(curLink == -1){
                if(cachedLinkPos != -1){
                    cachedLinkPos = -1;
                    cachedSelfTile = tile;
                    cachedSelfTeam = team;
                    cachedLinkTile = null;
                    cachedLinkBuild = null;
                    cachedLinkValid = false;
                    cachedInvalidBuild = null;
                    cachedInvalidTeam = null;
                    cachedInvalidOtherLink = Integer.MIN_VALUE;
                    linkRegisteredInTarget = false;
                }
                return null;
            }

            if(curLink == cachedLinkPos && tile == cachedSelfTile && team == cachedSelfTeam){
                if(cachedLinkValid){
                    Tile other = cachedLinkTile;
                    ItemBridgeBuild otherBuild = cachedLinkBuild;
                    if(other != null && otherBuild != null && other.build == otherBuild && otherBuild.team == team && otherBuild.link != tile.pos()){
                        return other;
                    }
                }else{
                    Tile other = cachedLinkTile;
                    if(other == null){
                        return null;
                    }
                    Building ob = other.build;
                    if(ob == cachedInvalidBuild && other.team() == cachedInvalidTeam &&
                        (!(ob instanceof ItemBridgeBuild b) || b.link == cachedInvalidOtherLink)){
                        return null;
                    }
                }
            }

            Tile other = world.tile(curLink);
            boolean valid = linkValid(tile, other);
            cachedLinkPos = curLink;
            cachedSelfTile = tile;
            cachedSelfTeam = team;
            cachedLinkTile = other;
            cachedLinkValid = valid;
            linkRegisteredInTarget = false;

            if(valid){
                cachedLinkBuild = (ItemBridgeBuild)other.build;
                cachedInvalidBuild = null;
                cachedInvalidTeam = null;
                cachedInvalidOtherLink = Integer.MIN_VALUE;
                return other;
            }else{
                cachedLinkBuild = null;
                cachedInvalidBuild = other == null ? null : other.build;
                cachedInvalidTeam = other == null ? null : other.team();
                cachedInvalidOtherLink = other != null && other.build instanceof ItemBridgeBuild b ? b.link : Integer.MIN_VALUE;
                return null;
            }
        }

        @Override
        public void pickedUp(){
            link = -1;
            invalidateLinkCache();
        }

        @Override
        public void playerPlaced(Object config){
            super.playerPlaced(config);

            Tile link = findLink(tile.x, tile.y);
            if(linkValid(tile, link) && this.link != link.pos() && !proximity.contains(link.build)){
                link.build.configure(tile.pos());
            }

            lastBuild = this;
        }

        @Override
        public void drawSelect(){
            if(linkValid(tile, world.tile(link))){
                drawInput(world.tile(link));
            }

            incoming.each(pos -> drawInput(world.tile(pos)));

            Draw.reset();
        }

        private void drawInput(Tile other){
            if(!linkValid(tile, other, false)) return;
            boolean linked = other.pos() == link;

            Tmp.v2.trns(tile.angleTo(other), 2f);
            float tx = tile.drawx(), ty = tile.drawy();
            float ox = other.drawx(), oy = other.drawy();
            float alpha = Math.abs((linked ? 100 : 0)-(Time.time * 2f) % 100f) / 100f;
            float x = Mathf.lerp(ox, tx, alpha);
            float y = Mathf.lerp(oy, ty, alpha);

            Tile otherLink = linked ? other : tile;
            int rel = (linked ? tile : other).absoluteRelativeTo(otherLink.x, otherLink.y);

            //draw "background"
            Draw.color(Pal.gray);
            Lines.stroke(2.5f);
            Lines.square(ox, oy, 2f, 45f);
            Lines.stroke(2.5f);
            Lines.line(tx + Tmp.v2.x, ty + Tmp.v2.y, ox - Tmp.v2.x, oy - Tmp.v2.y);

            float color = (linked ? Pal.place : Pal.accent).toFloatBits();

            //draw foreground colors
            Draw.color(color);
            Lines.stroke(1f);
            Lines.line(tx + Tmp.v2.x, ty + Tmp.v2.y, ox - Tmp.v2.x, oy - Tmp.v2.y);

            Lines.square(ox, oy, 2f, 45f);
            Draw.mixcol(color);
            Draw.color();
            Draw.rect(arrowRegion, x, y, rel * 90);
            Draw.mixcol();
        }

        @Override
        public void drawConfigure(){
            Drawf.select(x, y, tile.block().size * tilesize / 2f + 2f, Pal.accent);

            for(int i = 1; i <= range; i++){
                for(int j = 0; j < 4; j++){
                    Tile other = tile.nearby(Geometry.d4[j].x * i, Geometry.d4[j].y * i);
                    if(linkValid(tile, other)){
                        boolean linked = other.pos() == link;

                        Drawf.select(other.drawx(), other.drawy(),
                            other.block().size * tilesize / 2f + 2f + (linked ? 0f : Mathf.absin(Time.time, 4f, 1f)), linked ? Pal.place : Pal.breakInvalid);
                    }
                }
            }
        }

        @Override
        public boolean onConfigureBuildTapped(Building other){
            //reverse connection
            if(other instanceof ItemBridgeBuild b && b.link == pos()){
                configure(other.pos());
                other.configure(-1);
                return true;
            }

            if(linkValid(tile, other.tile)){
                if(link == other.pos()){
                    configure(-1);
                }else{
                    configure(other.pos());
                }
                return false;
            }
            return true;
        }

        public void checkIncoming(){
            int size = incoming.size;
            if(size == 0){
                incomingCacheSize = 0;
                cachedIncomingTile = tile;
                cachedIncomingTeam = team;
                return;
            }

            if(size == incomingCacheSize && cachedIncomingTile == tile && cachedIncomingTeam == team && incomingCache != null && tile != null){
                int selfPos = tile.pos();
                boolean allValid = true;
                for(int i = 0; i < size; i++){
                    ItemBridgeBuild src = incomingCache[i];
                    if(src == null || src.tile == null || src.tile.build != src || src.link != selfPos || src.team != team || src.tile.pos() != incoming.items[i]){
                        allValid = false;
                        break;
                    }
                }
                if(allValid) return;
            }

            boolean removed = false;
            int idx = 0;
            while(idx < incoming.size){
                int i = incoming.items[idx];
                Tile other = world.tile(i);
                if(!linkValid(tile, other, false) || ((ItemBridgeBuild)other.build).link != tile.pos()){
                    incoming.removeIndex(idx);
                    idx --;
                    removed = true;
                }
                idx ++;
            }

            if(removed){
                incomingVersion++;
            }

            int finalSize = incoming.size;
            incomingCacheSize = finalSize;
            cachedIncomingTile = tile;
            cachedIncomingTeam = team;
            if(finalSize > 0){
                if(incomingCache == null || incomingCache.length < finalSize){
                    incomingCache = new ItemBridgeBuild[Math.max(4, finalSize)];
                }
                for(int i = 0; i < finalSize; i++){
                    Tile other = world.tile(incoming.items[i]);
                    incomingCache[i] = other != null && other.build instanceof ItemBridgeBuild b ? b : null;
                }
            }
        }

        @Override
        public void onProximityUpdate(){
            super.onProximityUpdate();
            bridgeBackoff = 0;
        }

        @Override
        public void handleItem(Building source, Item item){
            bridgeBackoff = 0;
            super.handleItem(source, item);
        }

        @Override
        public void handleStack(Item item, int amount, @Nullable Teamc source){
            bridgeBackoff = 0;
            super.handleStack(item, amount, source);
        }

        @Override
        public int removeStack(Item item, int amount){
            int removed = super.removeStack(item, amount);
            if(removed > 0){
                bridgeBackoff = 0;
                wakeUpstreamBridges();
            }
            return removed;
        }

        @Override
        public void handleLiquid(Building source, Liquid liquid, float amount){
            bridgeBackoff = 0;
            super.handleLiquid(source, liquid, amount);
        }

        protected boolean isBridgeSteadyForBackoff(){
            return !wasMoved && !moved && timeSpeed == 0f && (!hadValidLink || warmup == efficiency);
        }

        protected boolean isBridgeEmptyForBackoff(int afterItems, float afterLiquid){
            return hasItems && afterItems == 0;
        }

        protected boolean canEnterBridgeBackoff(int beforeItems, int afterItems, float beforeLiquid, float afterLiquid){
            if(!isBridgeSteadyForBackoff()) return false;
            if(!hasItems) return false;
            if(afterItems == 0) return true;
            if(!hadValidLink) return afterItems == beforeItems;
            if(efficiency <= 0f) return true;
            return transportBlockedThisTick && afterItems == beforeItems;
        }

        @Override
        public boolean tryFastBackoffTick(){
            if(bridgeBackoff <= 0) return false;
            boolean linkStillIntact;
            if(hadValidLink){
                linkStillIntact = cachedLinkTile != null && cachedLinkBuild != null
                    && cachedLinkTile.build == cachedLinkBuild
                    && cachedLinkBuild.team == team
                    && tile != null && cachedLinkBuild.link != tile.pos();
            }else if(link != -1){
                Tile other = world.tile(link);
                linkStillIntact = other == null || other.build == null || other.build.block != block || other.build.team != team;
            }else{
                linkStillIntact = true;
            }
            boolean consumersStable = !block.hasConsumers || (
                block.updateConsumers.length == 0
                && block.optionalConsumers.length == 0
                && block.nonOptionalConsumers.length == 1
                && block.nonOptionalConsumers[0] == block.consPower
                && power != null
                && power.status == lastBackoffPowerStatus
            );
            if(LogicOptimizer.isEnabled()
                && enabled
                && !cheating()
                && consumersStable
                && link == cachedLinkPos
                && tile == cachedSelfTile
                && team == cachedSelfTeam
                && efficiency == lastBackoffEfficiency
                && linkStillIntact){
                if(hadValidLink && hasItems && items != null && items.total() > 0 && transportTime > 0f){
                    transportCounter = Math.min(transportCounter + edelta(), transportTime);
                }
                bridgeBackoff--;
                LogicOptimizer.recordBackoffSkip();
                return true;
            }
            bridgeBackoff = 0;
            return false;
        }

        @Override
        public void updateTile(){
            if(timer(timerCheckMoved, 30f)){
                wasMoved = moved;
                moved = false;
            }

            //smooth out animation, so it doesn't stop/start immediately
            if(wasMoved){
                timeSpeed = Mathf.approachDelta(timeSpeed, 1f, 1f / 60f);
                time += timeSpeed * delta();
            }else if(timeSpeed != 0f){
                timeSpeed = Mathf.approachDelta(timeSpeed, 0f, 1f / 60f);
                time += timeSpeed * delta();
            }

            checkIncoming();

            Tile other = resolveValidLink();
            hadValidLink = other != null;

            int beforeItems = hasItems && items != null ? items.total() : 0;
            float beforeLiquid = hasLiquids && liquids != null ? liquids.currentAmount() : 0f;
            transportBlockedThisTick = false;

            if(!hadValidLink){
                doDump();
                warmup = 0f;
            }else{
                ItemBridgeBuild otherBuild = cachedLinkBuild;
                if(!linkRegisteredInTarget || cachedTargetIncomingVersion != otherBuild.incomingVersion){
                    var inc = otherBuild.incoming;
                    int pos = tile.pos();
                    if(!inc.contains(pos)){
                        inc.add(pos);
                        otherBuild.wakeBridge();
                    }
                    linkRegisteredInTarget = true;
                    cachedTargetIncomingVersion = otherBuild.incomingVersion;
                }

                if(warmup != efficiency){
                    warmup = Mathf.approachDelta(warmup, efficiency, 1f / 30f);
                }
                updateTransport(otherBuild);
            }

            int afterItems = hasItems && items != null ? items.total() : 0;
            float afterLiquid = hasLiquids && liquids != null ? liquids.currentAmount() : 0f;
            if(afterItems < beforeItems || beforeLiquid - afterLiquid > 0.0001f){
                wakeUpstreamBridges();
            }

            if(canEnterBridgeBackoff(beforeItems, afterItems, beforeLiquid, afterLiquid)){
                int backoff = isBridgeEmptyForBackoff(afterItems, afterLiquid)
                    ? LogicOptimizer.getEmptyBridgeBackoffFrames()
                    : LogicOptimizer.getIdleBridgeBackoffFrames();
                if(backoff > 0){
                    bridgeBackoff = backoff;
                    lastBackoffEfficiency = efficiency;
                    lastBackoffPowerStatus = power != null ? power.status : 1f;
                }
            }
        }

        public void doDump(){
            //allow dumping multiple times per frame
            dumpAccumulate();
        }

        public void updateTransport(Building other){
            transportCounter += edelta();
            if(items.total() == 0){
                if(transportCounter >= transportTime && transportTime > 0f){
                    transportCounter %= transportTime;
                }
                return;
            }
            while(transportCounter >= transportTime){
                Item item = items.take();
                if(item != null && other.acceptItem(this, item)){
                    other.handleItem(this, item);
                    moved = true;
                }else if(item != null){
                    items.add(item, 1);
                    items.undoFlow(item);
                    transportBlockedThisTick = true;
                }
                transportCounter -= transportTime;
            }
        }

        @Override
        public void drawCached(){
            super.draw();
        }

        @Override
        public void draw(){
            if(Mathf.zero(Renderer.bridgeOpacity)) return;

            Tile other = resolveValidLink();
            if(other == null) return;

            if(!RenderOptimizer.shouldDrawBridgeSpan()){
                RenderOptimizer.recordSavedDraws(3);
                return;
            }

            if(!RenderOptimizer.isSegmentInViewport(x, y, other.worldx(), other.worldy(), Math.max(bridgeWidth, tilesize))){
                RenderOptimizer.recordSavedDraws(3);
                return;
            }

            Draw.z(Layer.power);

            int i = relativeTo(other.x, other.y);
            float warmup = hasPower ? this.warmup : 1f;
            float alpha = (fadeIn ? Math.max(warmup, 0.25f) : 1f) * Renderer.bridgeOpacity;

            if(!RenderOptimizer.shouldDrawBridgeEndCaps()){
                Draw.alpha(alpha);
                Lines.stroke(bridgeWidth);
                Lines.line(bridgeRegion, x, y, other.worldx(), other.worldy(), false);
                Lines.stroke(1f);
                Draw.reset();
                int skippedArrows = 0;
                if(Lod.l1){
                    int dist = Math.max(Math.abs(other.x - tile.x), Math.abs(other.y - tile.y)) - 1;
                    skippedArrows = Math.max(0, (int)(dist * tilesize / arrowSpacing));
                }
                RenderOptimizer.recordSavedDraws(2 + skippedArrows);
                return;
            }

            if(pulse){
                Draw.color(Color.white, Color.black, Mathf.absin(Time.time, 6f, 0.07f));
            }

            Draw.alpha(alpha);

            Draw.rect(endRegion, x, y, i * 90 + 90);
            Draw.rect(endRegion, other.drawx(), other.drawy(), i * 90 + 270);

            Lines.stroke(bridgeWidth);

            Tmp.v1.set(x, y).sub(other.worldx(), other.worldy()).setLength(tilesize/2f).scl(-1f);

            Lines.line(bridgeRegion,
            x + Tmp.v1.x,
            y + Tmp.v1.y,
            other.worldx() - Tmp.v1.x,
            other.worldy() - Tmp.v1.y, false);
            Lines.stroke(1f);

            int dist = Math.max(Math.abs(other.x - tile.x), Math.abs(other.y - tile.y)) - 1;

            Draw.color();

            float arrowAlpha = RenderOptimizer.getBridgeArrowAlpha();
            if(arrowAlpha >= 1f / 255f){
                int arrows = (int)(dist * tilesize / arrowSpacing), dx = Geometry.d4x(i), dy = Geometry.d4y(i);

                for(int a = 0; a < arrows; a++){
                    Draw.alpha(Mathf.absin(a - time / arrowTimeScl, arrowPeriod, 1f) * warmup * Renderer.bridgeOpacity * arrowAlpha);
                    Draw.rect(arrowRegion,
                    x + dx * (tilesize / 2f + a * arrowSpacing + arrowOffset),
                    y + dy * (tilesize / 2f + a * arrowSpacing + arrowOffset),
                    i * 90f);
                }
            }else if(Lod.l1){
                int skippedArrows = (int)(dist * tilesize / arrowSpacing);
                if(skippedArrows > 0) RenderOptimizer.recordSavedDraws(skippedArrows);
            }

            Draw.reset();
        }

        @Override
        public boolean acceptItem(Building source, Item item){
            return hasItems && team == source.team && items.total() < itemCapacity && checkAccept(source, resolveValidLink()) && (!noAcceptDisabled || enabled);
        }

        @Override
        public boolean canDumpLiquid(Building to, Liquid liquid){
            return checkDump(to);
        }

        @Override
        public boolean acceptLiquid(Building source, Liquid liquid){
            return
                hasLiquids && team == source.team && (!noAcceptDisabled || enabled) &&
                (liquids.current() == liquid || liquids.get(liquids.current()) < 0.2f) &&
                checkAccept(source, resolveValidLink());
        }

        protected boolean checkAccept(Building source, Tile link){
            if(tile == null || linked(source)) return true;

            if(link != null && ((link == cachedLinkTile && cachedLinkValid && cachedLinkPos == this.link && cachedLinkBuild != null && link.build == cachedLinkBuild && cachedLinkBuild.team == team && cachedLinkBuild.link != tile.pos()) || linkValid(tile, link))){
                int rel = relativeTo(link);
                var facing = Edges.getFacingEdge(source, this);
                int rel2 = facing == null ? -1 : relativeTo(facing);

                //this is a bug, but it is kept for compatibility, see: https://github.com/Anuken/Mindustry/issues/9257#issuecomment-1801998747
                /*
                for(int j = 0; j < incoming.size; j++){
                    int v = incoming.items[j];
                    if(relativeTo(Point2.x(v), Point2.y(v)) == rel2){
                        return false;
                    }
                }*/

                return rel != rel2;
            }

            return false;
        }

        protected boolean linked(Building source){
            return source instanceof ItemBridgeBuild b && b.link == pos() && linkValid(source.tile, tile);
        }

        @Override
        public boolean canDump(Building to, Item item){
            return checkDump(to);
        }

        protected boolean checkDump(Building to){
            Tile other = resolveValidLink();
            if(other == null){
                Tile edge = Edges.getFacingEdge(to.tile, tile);
                int i = relativeTo(edge.x, edge.y);

                for(int j = 0; j < incoming.size; j++){
                    int v = incoming.items[j];
                    if(relativeTo(Point2.x(v), Point2.y(v)) == i){
                        return false;
                    }
                }
                return true;
            }

            int rel = relativeTo(other.x, other.y);
            int rel2 = relativeTo(to.tileX(), to.tileY());

            return rel != rel2;
        }

        @Override
        public boolean shouldConsume(){
            return hadValidLink && enabled;
        }

        @Override
        public Point2 config(){
            return Point2.unpack(link).sub(tile.x, tile.y);
        }

        @Override
        public byte version(){
            return 1;
        }

        @Override
        public void write(Writes write){
            super.write(write);
            write.i(link);
            write.f(warmup);
            write.b(incoming.size);

            for(int i = 0; i < incoming.size; i++){
                write.i(incoming.items[i]);
            }

            write.bool(wasMoved || moved);
        }

        @Override
        public void read(Reads read, byte revision){
            super.read(read, revision);
            link = read.i();
            warmup = read.f();
            byte links = read.b();
            for(int i = 0; i < links; i++){
                incoming.add(read.i());
            }

            if(revision >= 1){
                wasMoved = moved = read.bool();
            }
            invalidateLinkCache();
        }
    }
}