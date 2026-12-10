package mindustry.graphics;

import arc.*;
import arc.graphics.*;
import arc.graphics.Texture.*;
import arc.graphics.g2d.*;
import arc.graphics.gl.*;
import arc.math.*;
import arc.math.geom.*;
import arc.struct.*;
import arc.util.*;
import mindustry.*;
import mindustry.content.*;
import mindustry.core.parallel.*;
import mindustry.game.EventType.*;
import mindustry.game.*;
import mindustry.game.Teams.*;
import mindustry.gen.*;
import mindustry.world.*;
import mindustry.world.blocks.environment.*;
import mindustry.world.blocks.environment.Floor.*;
import mindustry.world.blocks.power.*;

import java.util.*;

import static arc.Core.*;
import static mindustry.Vars.*;

public class BlockRenderer{
    //TODO cracks take up far to much space, so I had to limit it to 7. this means larger blocks won't have cracks - draw tiling mirrored stuff instead?
    public static final int crackRegions = 8, maxCrackSize = 7, chunkSize = 30, maxSpritesPerCacheTile = 6;
    public static final boolean drawQuadtreeDebug = false;
    public static final boolean blockDrawCountDebug = false;
    public static final Color shadowColor = new Color(0, 0, 0, 0.71f), blendShadowColor = Color.white.cpy().lerp(Color.black, shadowColor.a);

    private static final int initialRequests = 32 * 32;

    public final FloorRenderer floor = new FloorRenderer();
    public TextureRegion[][] cracks;

    private IntSeq chunksToDraw = new IntSeq();
    private IntSet chunksToDrawSet = new IntSet();
    private Seq<Tile> tileview = new Seq<>(false, initialRequests, Tile.class);
    private Seq<Building> tileExtraCachedView = new Seq<>(false, initialRequests, Building.class);
    private Seq<Building> tileWithConsumerView = new Seq<>(false, initialRequests, Building.class);
    private Seq<Tile> lightview = new Seq<>(false, initialRequests, Tile.class);
    //TODO I don't like this system
    private Seq<UpdateRenderState> updateFloors = new Seq<>(UpdateRenderState.class);

    private boolean hadMapLimit;
    private int lastCamX, lastCamY, lastRangeX, lastRangeY;
    private boolean pendingViewRebuild = false;
    private long lastViewRebuildFrame = -100L;
    private Team lastTeam;
    private float brokenFade = 0f;
    private FrameBuffer shadows = new FrameBuffer();
    private FrameBuffer dark = new FrameBuffer();
    private Seq<Building> outArray2 = new Seq<>();
    private Seq<Tile> shadowEvents = new Seq<>();
    private IntSet darkEvents = new IntSet();
    private IntSet procLinks = new IntSet(), procLights = new IntSet();

    private BlockQuadtree blockTree = new BlockQuadtree(new Rect(0, 0, 1, 1));
    private BlockQuadtree blockCachedTree = new BlockQuadtree(new Rect(0, 0, 1, 1));
    private BlockLightQuadtree blockLightTree = new BlockLightQuadtree(new Rect(0, 0, 1, 1));
    private OverlayQuadtree overlayTree = new OverlayQuadtree(new Rect(0, 0, 1, 1));
    private FloorQuadtree floorTree = new FloorQuadtree(new Rect(0, 0, 1, 1));

    private CacheChunk[][] cacheChunks;
    private CacheBatch cbatch = new CacheBatch(null);

    private Seq<SpriteCache>[] caches = new Seq[BuildingCacheLayer.amount];
    private Seq<IntSeq>[] queuedCacheDraws = new Seq[BuildingCacheLayer.amount];
    private IntSeq[] queuedCacheIndices = new IntSeq[BuildingCacheLayer.amount];
    private IntSet dirtyChunks = new IntSet();
    private final IntSeq dirtyChunksBatch = new IntSeq();

    //only used when blockDrawCountDebug = true
    private ObjectIntMap<Block> blockDrawSprites = new ObjectIntMap<>();
    private ObjectIntMap<Block> blockDrawTotal = new ObjectIntMap<>();

    // Phase 7: pre-allocated disjoint buffers for 4-quadtree parallel culling (zero steady-state GC)
    private final Seq<Tile> parallelFloorOverlayLightBuf = new Seq<>(false, 256, Tile.class);
    private final Seq<Tile> parallelBlockLightBuf = new Seq<>(false, 256, Tile.class);
    private IntSet parallelProcLights = new IntSet(256);
    private final Rect parallelCullBoundsRect = new Rect();
    private final int[] parallelLaneTasks = new int[ParallelBlockCullPlanner.MAX_LANES];
    private float parallelCullMinX, parallelCullMinY, parallelCullMaxX, parallelCullMaxY;
    private Team parallelCullPlayerTeam;
    private Rect parallelCullBounds;
    private boolean parallelCullUsedFallback;

    private final ParallelExecutorEngine.IntSliceTask parallelCullSliceTask = new ParallelExecutorEngine.IntSliceTask(){
        @Override
        public void run(int workerIndex, int startInclusive, int endExclusive){
            float minX = parallelCullMinX;
            float minY = parallelCullMinY;
            float maxX = parallelCullMaxX;
            float maxY = parallelCullMaxY;
            for(int lane = startInclusive; lane < endExclusive; lane++){
                int mask = parallelLaneTasks[lane];
                if((mask & ParallelBlockCullPlanner.TASK_BLOCK_TREE) != 0){
                    cullBlockTreeMainThread(parallelCullBounds, parallelCullPlayerTeam);
                }
                if((mask & ParallelBlockCullPlanner.TASK_FLOOR_OVERLAY_TREES) != 0){
                    cullFloorTreeReadOnly(floorTree, minX, minY, maxX, maxY, parallelFloorOverlayLightBuf);
                    cullOverlayTreeReadOnly(overlayTree, minX, minY, maxX, maxY, parallelFloorOverlayLightBuf);
                }
                if((mask & ParallelBlockCullPlanner.TASK_BLOCK_LIGHT_TREE) != 0){
                    cullBlockLightTreeReadOnly(blockLightTree, minX, minY, maxX, maxY, parallelProcLights, parallelBlockLightBuf);
                }
            }
        }
    };

    private final Runnable parallelCullFallbackTask = new Runnable(){
        @Override
        public void run(){
            parallelCullUsedFallback = true;
            Rect bounds = parallelCullBounds;
            Team pteam = parallelCullPlayerTeam;
            chunksToDraw.clear();
            chunksToDrawSet.clear();
            tileview.clear();
            tileExtraCachedView.clear();
            tileWithConsumerView.clear();
            lightview.clear();
            procLinks.clear();
            procLights.clear();
            parallelFloorOverlayLightBuf.clear();
            parallelBlockLightBuf.clear();
            parallelProcLights.clear();
            if(bounds != null){
                cullAllTreesSerial(bounds, pteam);
            }
        }
    };

    public BlockRenderer(){
        for(int i = 0; i < BuildingCacheLayer.amount; i++){
            caches[i] = new Seq<>();
            queuedCacheDraws[i] = new Seq<>();
            queuedCacheIndices[i] = new IntSeq();
        }

        ParallelFrameScheduler.registerDrainHook(new Runnable(){
            @Override
            public void run(){
                clearParallelCullBuffers();
            }
        });

        Events.on(ClientLoadEvent.class, e -> {
            cracks = new TextureRegion[maxCrackSize][crackRegions];
            for(int size = 1; size <= maxCrackSize; size++){
                for(int i = 0; i < crackRegions; i++){
                    cracks[size - 1][i] = Core.atlas.find("cracks-" + size + "-" + i);
                }
            }
        });

        Events.on(WorldLoadEvent.class, event -> {
            reload();
        });

        //sometimes darkness gets disabled.
        Events.run(Trigger.newGame, () -> {
            if(hadMapLimit && !state.rules.limitMapArea){
                updateDarkness();
                renderer.minimap.updateAll();
            }
        });

        Events.on(TilePreChangeEvent.class, event -> {
            if(blockTree == null || floorTree == null || overlayTree == null) return;

            if(event.tile.block().drawCached){
                recacheBuilding(event.tile.block().buildingCacheLayer, event.tile);
            }

            if(indexBlock(event.tile)){
                blockTree.remove(event.tile);
                blockLightTree.remove(event.tile);
            }
            if(indexBlockCached(event.tile)){
                blockCachedTree.remove(event.tile);
            }
            if(indexFloor(event.tile)) floorTree.remove(event.tile);
            if(indexOverlay(event.tile)) overlayTree.remove(event.tile);
        });

        Events.on(TileChangeEvent.class, event -> {
            boolean visible = event.tile.build == null || !event.tile.build.inFogTo(Vars.player.team());
            if(event.tile.build != null){
                event.tile.build.wasVisible = visible;
            }

            if(event.tile.block().drawCached){
                recacheBuilding(event.tile.block().buildingCacheLayer, event.tile);
            }

            if(visible){
                shadowEvents.add(event.tile);
            }

            int avgx = (int)(camera.position.x / tilesize);
            int avgy = (int)(camera.position.y / tilesize);
            int rangex = (int)(camera.width / tilesize / 2) + 2;
            int rangey = (int)(camera.height / tilesize / 2) + 2;

            if(Math.abs(avgx - event.tile.x) <= rangex && Math.abs(avgy - event.tile.y) <= rangey){
                pendingViewRebuild = true;
            }

            invalidateTile(event.tile);
            recordIndex(event.tile);
        });
    }

    public void recacheBuilding(BuildingCacheLayer layer, Tile tile){
        if(cacheChunks == null) return;

        int cx = tile.x / chunkSize, cy = tile.y / chunkSize;

        if(cx < 0 || cy < 0 || cx >= cacheChunks.length || cy >= cacheChunks[0].length) return;

        CacheChunk chunk = cacheChunks[cx][cy];

        if(chunk == null) return;

        chunk.dirty[layer.ordinal()] = true;
        int packed = Point2.pack(cx, cy);
        //don't re-cache the chunk unless it was in view
        if(chunksToDrawSet.contains(packed)){
            dirtyChunks.add(packed);
        }
    }

    public void cacheChunk(int layer, int cx, int cy){
        int required = chunkSize * chunkSize * maxSpritesPerCacheTile;

        CacheChunk chunk = cacheChunks[cx][cy];
        if(chunk == null){
            chunk = cacheChunks[cx][cy] = new CacheChunk();
        }

        SpriteCache cache = chunk.caches[layer];
        if(cache == null){
            var cacheArr = caches[layer];
            if(cacheArr.isEmpty() || cacheArr.peek().getSpritesUsed() + required > cacheArr.peek().getSpriteCapacity()){
                //there's no sense adding leftover space, since it will never be used
                cacheArr.add(new SpriteCache(16382 - (16382 % required), true));
                queuedCacheDraws[layer].add(new IntSeq());
            }
            cache = chunk.caches[layer] = cacheArr.peek();
            chunk.spriteCacheIndices[layer] = cacheArr.size - 1;
            cache.beginCache();
        }else{
            cache = chunk.caches[layer];
            cache.beginCache(chunk.cacheIds[layer]);
        }

        cbatch.cache = cache;
        Batch lastBatch = Core.batch;
        try{
            Draw.flush();
            batch = cbatch;
            Team pteam = player.team();
            chunk.lastSeenTeam = pteam;
            int x1 = cx * chunkSize, y1 = cy * chunkSize, x2 = x1 + chunkSize, y2 = y1 + chunkSize;

            blockCachedTree.intersect(cx * chunkSize * tilesize, cy * chunkSize * tilesize, chunkSize * tilesize, chunkSize * tilesize, tile -> {
                //only draw blocks strictly inside the chunk
                if(!(tile.x >= x1 && tile.x < x2 && tile.y >= y1 && tile.y < y2) || !tile.block().drawCached || tile.block().buildingCacheLayer.ordinal() != layer) return;

                Block block = tile.block();
                Building build = tile.build;

                boolean visible = (build == null || !build.inFogTo(pteam));

                if(visible || build.wasVisible){
                    block.drawBaseCached(tile);
                    Draw.reset();
                    Draw.z(Layer.block);

                    if(build != null && build.team != pteam && build.block.drawTeamOverlay){
                        build.drawTeam();
                        Draw.z(Layer.block);
                    }
                    Draw.reset();
                }
            });
        }finally{
            Draw.flush();
            batch = lastBatch;
        }

        chunk.dirty[layer] = false;
        cache.reserve(required);
        chunk.cacheIds[layer] = cache.endCache();
    }

    public void reload(){
        blockTree = new BlockQuadtree(new Rect(0, 0, world.unitWidth(), world.unitHeight()));
        blockCachedTree = new BlockQuadtree(new Rect(0, 0, world.unitWidth(), world.unitHeight()));
        blockLightTree = new BlockLightQuadtree(new Rect(0, 0, world.unitWidth(), world.unitHeight()));
        overlayTree = new OverlayQuadtree(new Rect(0, 0, world.unitWidth(), world.unitHeight()));
        floorTree = new FloorQuadtree(new Rect(0, 0, world.unitWidth(), world.unitHeight()));

        for(var arr : caches){
            for(SpriteCache cache : arr){
                cache.dispose();
            }
            arr.clear();
        }
        int chunksx = Mathf.ceil((float)(world.width()) / chunkSize), chunksy = Mathf.ceil((float)(world.height()) / chunkSize);
        cacheChunks = new CacheChunk[chunksx][chunksy];

        shadowEvents.clear();
        updateFloors.clear();
        dirtyChunks.clear();
        dirtyChunksBatch.clear();
        lastCamY = lastCamX = -99; //invalidate camera position so blocks get updated
        pendingViewRebuild = false;
        lastViewRebuildFrame = -100L;
        clearParallelCullBuffers();
        parallelProcLights = new IntSet(256);
        RenderOptimizer.resetWorldState();
        hadMapLimit = state.rules.limitMapArea;

        shadows.getTexture().setFilter(TextureFilter.linear, TextureFilter.linear);
        shadows.resize(world.width(), world.height());
        shadows.begin(Color.white);
        Draw.proj().setOrtho(0, 0, shadows.getWidth(), shadows.getHeight());

        Draw.color(blendShadowColor);

        for(Tile tile : world.tiles){
            recordIndex(tile);

            if(tile.floor().updateRender(tile)){
                updateFloors.add(new UpdateRenderState(tile, tile.floor()));
            }

            if(tile.overlay().updateRender(tile)){
                updateFloors.add(new UpdateRenderState(tile, tile.overlay()));
            }

            if(tile.build != null && (tile.team() == player.team() || !state.rules.fog || (tile.build.visibleFlags & (1L << player.team().id)) != 0)){
                tile.build.wasVisible = true;
            }

            if(tile.block().displayShadow(tile) && (tile.build == null || tile.build.wasVisible)){
                Fill.rect(tile.x + 0.5f, tile.y + 0.5f, 1, 1);
            }
        }

        Draw.flush();
        Draw.color();
        shadows.end();

        updateDarkness();
    }

    public void updateShadows(boolean ignoreBuildings, boolean ignoreTerrain){
        shadows.getTexture().setFilter(TextureFilter.linear, TextureFilter.linear);
        shadows.resize(world.width(), world.height());
        shadows.begin(Color.white);
        Draw.proj().setOrtho(0, 0, shadows.getWidth(), shadows.getHeight());

        Draw.color(blendShadowColor);

        for(Tile tile : world.tiles){
            if(tile.block().displayShadow(tile) && (tile.build == null || tile.build.wasVisible) && !(ignoreBuildings && !tile.block().isStatic()) && !(ignoreTerrain && tile.block().isStatic())){
                Fill.rect(tile.x + 0.5f, tile.y + 0.5f, 1, 1);
            }
        }

        Draw.flush();
        Draw.color();
        shadows.end();
    }

    public void updateDarkness(){
        darkEvents.clear();
        dark.getTexture().setFilter(TextureFilter.linear);
        dark.resize(world.width(), world.height());
        //fill darkness with black when map area is limited
        dark.begin(state.rules.limitMapArea ? Color.black : Color.white);

        Draw.proj().setOrtho(0, 0, dark.getWidth(), dark.getHeight());

        //clear out initial starting area
        if(state.rules.limitMapArea){
            Draw.color(Color.white);
            Fill.crect(state.rules.limitX, state.rules.limitY, state.rules.limitWidth, state.rules.limitHeight);
        }

        for(Tile tile : world.tiles){
            //skip lighting outside rect
            if(state.rules.limitMapArea && !Rect.contains(state.rules.limitX, state.rules.limitY, state.rules.limitWidth - 1, state.rules.limitHeight - 1, tile.x, tile.y)){
                continue;
            }

            float darkness = world.getDarkness(tile.x, tile.y);

            if(darkness > 0){
                float dark = 1f - Math.min((darkness + 0.5f) / 4f, 1f);
                Draw.colorl(dark);
                Fill.rect(tile.x + 0.5f, tile.y + 0.5f, 1, 1);
            }
        }

        Draw.flush();
        Draw.color();
        dark.end();
    }

    public void invalidateTile(Tile tile){
        int avgx = (int)(camera.position.x / tilesize);
        int avgy = (int)(camera.position.y / tilesize);
        int rangex = (int)(camera.width / tilesize / 2) + 3;
        int rangey = (int)(camera.height / tilesize / 2) + 3;

        if(Math.abs(avgx - tile.x) <= rangex && Math.abs(avgy - tile.y) <= rangey){
            lastCamY = lastCamX = -99; //invalidate camera position so blocks get updated
        }
    }

    public FrameBuffer getShadowBuffer(){
        return shadows;
    }

    public void removeFloorIndex(Tile tile){
        if(indexFloor(tile)) floorTree.remove(tile);
    }

    public void addFloorIndex(Tile tile){
        if(indexFloor(tile)) floorTree.insert(tile);
    }

    public void removeOverlayIndex(Tile tile){
        if(indexOverlay(tile)) overlayTree.remove(tile);
    }

    public void addOverlayIndex(Tile tile){
        if(indexOverlay(tile)) overlayTree.insert(tile);
    }

    boolean indexBlock(Tile tile){
        var block = tile.block();
        return tile.isCenter() && block != Blocks.air && block.cacheLayer == CacheLayer.normal;
    }

    boolean indexBlockCached(Tile tile){
        return tile.isCenter() && tile.block().drawCached;
    }

    boolean indexOverlay(Tile tile){
        return !tile.block().obstructsLight && tile.overlay().emitLight && world.getDarkness(tile.x, tile.y) < 3;
    }

    boolean indexFloor(Tile tile){
        return !tile.block().obstructsLight && tile.floor().emitLight && world.getDarkness(tile.x, tile.y) < 3;
    }

    void recordIndex(Tile tile){
        if(indexBlock(tile)){
            blockTree.insert(tile);
            blockLightTree.insert(tile);
        }

        if(indexBlockCached(tile)) blockCachedTree.insert(tile);
        if(indexOverlay(tile)) overlayTree.insert(tile);
        if(indexFloor(tile)) floorTree.insert(tile);
    }

    public void recacheWall(Tile tile){
        for(int cx = tile.x - darkRadius; cx <= tile.x + darkRadius; cx++){
            for(int cy = tile.y - darkRadius; cy <= tile.y + darkRadius; cy++){
                Tile other = world.tile(cx, cy);
                if(other != null){
                    darkEvents.add(other.pos());
                    floor.recacheTile(other);
                    renderer.minimap.updatePixel(other);
                }
            }
        }
    }

    public void checkChanges(){
        darkEvents.each(pos -> {
            var tile = world.tile(pos);
            if(tile != null && tile.block().fillsTile){
                tile.data = world.getWallDarkness(tile);
            }
        });
    }

    public void drawDarkness(){
        if(!darkEvents.isEmpty()){
            Draw.flush();

            dark.begin();
            Draw.proj().setOrtho(0, 0, dark.getWidth(), dark.getHeight());

            darkEvents.each(pos -> {
                var tile = world.tile(pos);
                if(tile == null) return;
                float darkness = world.getDarkness(tile.x, tile.y);
                //then draw the shadow
                Draw.colorl(darkness <= 0f ? 1f : 1f - Math.min((darkness + 0.5f) / 4f, 1f));
                Fill.rect(tile.x + 0.5f, tile.y + 0.5f, 1, 1);
            });

            Draw.flush();
            Draw.color();
            dark.end();
            darkEvents.clear();

            Draw.proj(camera);
        }

        Draw.shader(Shaders.darkness);
        Draw.fbo(dark.getTexture(), world.width(), world.height(), tilesize, tilesize/2f);
        Draw.shader();
    }

    public void drawDestroyed(){
        if(!Core.settings.getBool("destroyedblocks")) return;

        if(control.input.isPlacing() || control.input.isBreaking() || (control.input.isRebuildSelecting() && !scene.hasKeyboard())){
            brokenFade = Mathf.lerpDelta(brokenFade, 1f, 0.1f);
        }else{
            brokenFade = Mathf.lerpDelta(brokenFade, 0f, 0.1f);
        }

        if(brokenFade > 0.001f){
            for(BlockPlan plan : player.team().data().plans){
                Block b = plan.block;
                if(!camera.bounds(Tmp.r1).grow(tilesize * 2f).overlaps(Tmp.r2.setSize(b.size * tilesize).setCenter(plan.x * tilesize + b.offset, plan.y * tilesize + b.offset))) continue;

                Draw.alpha(0.33f * brokenFade);
                Draw.mixcol(Color.white, 0.2f + Mathf.absin(Time.globalTime, 6f, 0.2f));
                Draw.rect(b.fullIcon, plan.x * tilesize + b.offset, plan.y * tilesize + b.offset, b.rotate ? plan.rotation * 90 + plan.block.visualRotationOffset : 0f);
            }
            Draw.reset();
        }
    }

    public void processShadows(){
        processShadows(false, false);
    }

    public void processShadows(boolean ignoreBuildings, boolean ignoreTerrain){
        if(!shadowEvents.isEmpty()){
            Draw.flush();

            shadows.begin();
            Draw.proj().setOrtho(0, 0, shadows.getWidth(), shadows.getHeight());

            for(Tile tile : shadowEvents){
                if(tile == null) continue;
                //draw white/shadow color depending on blend
                Draw.color((!tile.block().displayShadow(tile) || (state.rules.fog && tile.build != null && !tile.build.wasVisible) || (ignoreBuildings && !tile.block().isStatic()) || (ignoreTerrain && tile.block().isStatic())) ? Color.white : blendShadowColor);
                Fill.rect(tile.x + 0.5f, tile.y + 0.5f, 1, 1);
            }

            Draw.flush();
            Draw.color();
            shadows.end();
            shadowEvents.clear();

            Draw.proj(camera);
        }
    }

    public void drawShadows(){
        processShadows();

        float ww = world.width() * tilesize, wh = world.height() * tilesize;
        float x = camera.position.x + tilesize / 2f, y = camera.position.y + tilesize / 2f;
        float u = (x - camera.width / 2f) / ww,
        v = (y - camera.height / 2f) / wh,
        u2 = (x + camera.width / 2f) / ww,
        v2 = (y + camera.height / 2f) / wh;

        Tmp.tr1.set(shadows.getTexture());
        Tmp.tr1.set(u, v2, u2, v);

        Draw.shader(Shaders.darkness);
        Draw.rect(Tmp.tr1, camera.position.x, camera.position.y, camera.width, camera.height);
        Draw.shader();
    }

    /** Process all blocks to draw. */
    public void processBlocks(){
        int avgx = (int)(camera.position.x / tilesize);
        int avgy = (int)(camera.position.y / tilesize);

        int rangex = (int)(camera.width / tilesize / 2);
        int rangey = (int)(camera.height / tilesize / 2);

        if(!state.isPaused()){
            int updates = updateFloors.size;
            var uitems = updateFloors.items;
            for(int i = 0; i < updates; i++){
                var tile = uitems[i];
                tile.floor.renderUpdate(tile);
            }
        }


        boolean cameraMoved = avgx != lastCamX || avgy != lastCamY || lastRangeX != rangex || lastRangeY != rangey || lastTeam != player.team();
        if(!cameraMoved){
            if(!pendingViewRebuild){
                return;
            }
            int throttle = RenderOptimizer.getStaticInvalidationThrottleFrames();
            if(throttle > 0 && (graphics.getFrameId() - lastViewRebuildFrame) < throttle){
                return;
            }
        }
        pendingViewRebuild = false;
        lastViewRebuildFrame = graphics.getFrameId();

        chunksToDraw.clear();
        chunksToDrawSet.clear();
        lastTeam = player.team();
        tileview.clear();
        tileExtraCachedView.clear();
        tileWithConsumerView.clear();
        lightview.clear();
        procLinks.clear();
        procLights.clear();
        dirtyChunks.clear();

        var bounds = camera.bounds(parallelCullBoundsRect).grow(tilesize * 2f);
        Team pteam = player.team();

        float minX = bounds.x;
        float minY = bounds.y;
        float maxX = bounds.x + bounds.width;
        float maxY = bounds.y + bounds.height;

        boolean useParallel = ParallelFrameScheduler.isSubsystemActive(ParallelConfigPolicy.SUBSYSTEM_BLOCK_CULL);
        int activeLanes = 1;
        if(useParallel){
            int barrierWorkers = ParallelFrameScheduler.getBarrierWorkerCount();
            boolean hasBlocks = hasTreeEntries(blockTree);
            boolean hasBlockLights = hasTreeEntries(blockLightTree);
            boolean hasFloorOrOverlay = hasTreeEntries(floorTree) || hasTreeEntries(overlayTree);
            boolean anySubdivided = (blockTree != null && !blockTree.leaf)
                || (blockLightTree != null && !blockLightTree.leaf)
                || (floorTree != null && !floorTree.leaf)
                || (overlayTree != null && !overlayTree.leaf);
            activeLanes = ParallelBlockCullPlanner.planLanes(
                hasBlocks,
                hasBlockLights,
                hasFloorOrOverlay,
                anySubdivided,
                barrierWorkers,
                parallelLaneTasks
            );
        }

        if(useParallel && activeLanes > 1){
            parallelFloorOverlayLightBuf.clear();
            parallelBlockLightBuf.clear();
            parallelProcLights.clear();
            parallelCullMinX = minX;
            parallelCullMinY = minY;
            parallelCullMaxX = maxX;
            parallelCullMaxY = maxY;
            parallelCullPlayerTeam = pteam;
            parallelCullBounds = bounds;
            parallelCullUsedFallback = false;

            try{
                boolean dispatched = ParallelFrameScheduler.dispatchAndAwait(
                    ParallelConfigPolicy.SUBSYSTEM_BLOCK_CULL,
                    activeLanes,
                    1,
                    parallelCullSliceTask,
                    parallelCullFallbackTask
                );

                if(dispatched && !parallelCullUsedFallback){
                    // Deterministic merge matching vanilla order: floorTree -> overlayTree -> blockLightTree.
                    if(parallelFloorOverlayLightBuf.size > 0){
                        lightview.addAll(parallelFloorOverlayLightBuf);
                    }
                    if(parallelBlockLightBuf.size > 0){
                        lightview.addAll(parallelBlockLightBuf);
                    }
                }
            }finally{
                clearParallelCullBuffers();
            }
        }else{
            cullAllTreesSerial(bounds, pteam);
        }

        RenderOptimizer.setVisibleDynamicBlockCount(tileview.size);

        for(var seq : queuedCacheIndices){
            seq.clear();
        }

        for(var arr : queuedCacheDraws){
            for(var seq : arr){
                seq.clear();
            }
        }

        //begin by checking any stale/uncached chunks, and caching them if necessary
        int maxDirty = RenderOptimizer.getMaxDirtyChunksPerFrame();
        int rebuiltDirty = 0;
        for(int idx = 0; idx < chunksToDraw.size; idx++){
            int xy = chunksToDraw.items[idx];
            int cx = Point2.x(xy);
            int cy = Point2.y(xy);
            CacheChunk chunk = cacheChunks[cx][cy];
            if(chunk == null || chunk.lastSeenTeam != pteam){
                for(int i = 0; i < BuildingCacheLayer.amount; i++){
                    cacheChunk(i, cx, cy);
                }
            }else{
                boolean hasDirty = false;
                for(int i = 0; i < BuildingCacheLayer.amount; i++){
                    if(chunk.dirty[i]){
                        hasDirty = true;
                        break;
                    }
                }
                if(hasDirty){
                    if(maxDirty <= 0 || rebuiltDirty < maxDirty){
                        for(int i = 0; i < BuildingCacheLayer.amount; i++){
                            if(chunk.dirty[i]){
                                cacheChunk(i, cx, cy);
                            }
                        }
                        rebuiltDirty++;
                    }else{
                        dirtyChunks.add(xy);
                    }
                }
            }
            //in case it was null (it can never be null after caching)
            chunk = cacheChunks[cx][cy];

            for(int layer = 0; layer < BuildingCacheLayer.amount; layer++){
                //record the sprite cache IDs that will be drawn in queuedCacheIndices, and record the actual cache IDs of the respective sprite caches in queuedCacheDraws
                IntSeq cacheIDsToDraw = queuedCacheDraws[layer].get(chunk.spriteCacheIndices[layer]);
                if(cacheIDsToDraw.isEmpty()){
                    queuedCacheIndices[layer].add(chunk.spriteCacheIndices[layer]);
                }
                cacheIDsToDraw.add(chunk.cacheIds[layer]);
            }
        }

        lastCamX = avgx;
        lastCamY = avgy;
        lastRangeX = rangex;
        lastRangeY = rangey;
    }

    private void cullAllTreesSerial(Rect bounds, Team pteam){
        //draw floor lights
        if(floorTree != null) floorTree.intersect(bounds, lightview::add);
        if(overlayTree != null) overlayTree.intersect(bounds, lightview::add);

        if(blockLightTree != null){
            blockLightTree.intersect(bounds, tile -> {
                if(tile.block().emitLight && (tile.build == null || procLights.add(tile.build.pos()))){
                    lightview.add(tile);
                }
            });
        }

        cullBlockTreeMainThread(bounds, pteam);
    }

    private void cullBlockTreeMainThread(Rect bounds, Team pteam){
        if(blockTree == null) return;
        blockTree.intersect(bounds, tile -> {
            var build = tile.build;
            var block = tile.block();

            if(block.drawCached){
                int coords = Point2.pack(tile.x / chunkSize, tile.y / chunkSize);
                if(chunksToDrawSet.add(coords)){
                    chunksToDraw.add(coords);
                }
            }

            if(build != null && block.hasConsumers && build.team == pteam){
                tileWithConsumerView.add(build);
            }

            if(!block.drawDynamic){
                if(build != null) tileExtraCachedView.add(build);
                return;
            }

            if(build == null || procLinks.add(build.id)){
                tileview.add(tile);
            }

            if(build != null && build.power != null && build.power.links.size > 0){
                for(Building other : build.getPowerConnections(outArray2)){
                    if(other.block instanceof PowerNode && procLinks.add(other.id)){ //TODO need a generic way to render connections!
                        tileview.add(other.tile);
                    }
                }
            }
        });
    }

    private static boolean hasTreeEntries(QuadTree<Tile> tree){
        if(tree == null) return false;
        return !tree.leaf || (tree.objects != null && !tree.objects.isEmpty());
    }

    private static boolean overlapsNode(QuadTree<Tile> child, float minX, float minY, float maxX, float maxY){
        if(child == null) return false;
        Rect nb = child.bounds;
        return nb != null && ParallelBlockCullPlanner.overlapsBounds(nb.x, nb.y, nb.width, nb.height, minX, minY, maxX, maxY);
    }

    private static void cullFloorTreeReadOnly(
        QuadTree<Tile> node,
        float minX,
        float minY,
        float maxX,
        float maxY,
        Seq<Tile> out
    ){
        if(node == null) return;
        // Match Arc QuadTree.intersect 1:1: prune children by child.bounds, never prune root.objects by root.bounds.
        if(!node.leaf){
            if(overlapsNode(node.topLeft, minX, minY, maxX, maxY)) cullFloorTreeReadOnly(node.topLeft, minX, minY, maxX, maxY, out);
            if(overlapsNode(node.topRight, minX, minY, maxX, maxY)) cullFloorTreeReadOnly(node.topRight, minX, minY, maxX, maxY, out);
            if(overlapsNode(node.botLeft, minX, minY, maxX, maxY)) cullFloorTreeReadOnly(node.botLeft, minX, minY, maxX, maxY, out);
            if(overlapsNode(node.botRight, minX, minY, maxX, maxY)) cullFloorTreeReadOnly(node.botRight, minX, minY, maxX, maxY, out);
        }
        Seq<Tile> objs = node.objects;
        if(objs != null){
            for(int i = 0, n = objs.size; i < n; i++){
                Tile tile = objs.get(i);
                if(tile == null) continue;
                Floor fl = tile.floor();
                if(fl != null && ParallelBlockCullPlanner.overlapsCentered(tile.worldx(), tile.worldy(), fl.lightClipSize, minX, minY, maxX, maxY)){
                    out.add(tile);
                }
            }
        }
    }

    private static void cullOverlayTreeReadOnly(
        QuadTree<Tile> node,
        float minX,
        float minY,
        float maxX,
        float maxY,
        Seq<Tile> out
    ){
        if(node == null) return;
        if(!node.leaf){
            if(overlapsNode(node.topLeft, minX, minY, maxX, maxY)) cullOverlayTreeReadOnly(node.topLeft, minX, minY, maxX, maxY, out);
            if(overlapsNode(node.topRight, minX, minY, maxX, maxY)) cullOverlayTreeReadOnly(node.topRight, minX, minY, maxX, maxY, out);
            if(overlapsNode(node.botLeft, minX, minY, maxX, maxY)) cullOverlayTreeReadOnly(node.botLeft, minX, minY, maxX, maxY, out);
            if(overlapsNode(node.botRight, minX, minY, maxX, maxY)) cullOverlayTreeReadOnly(node.botRight, minX, minY, maxX, maxY, out);
        }
        Seq<Tile> objs = node.objects;
        if(objs != null){
            for(int i = 0, n = objs.size; i < n; i++){
                Tile tile = objs.get(i);
                if(tile == null) continue;
                Floor ov = tile.overlay();
                if(ov != null && ParallelBlockCullPlanner.overlapsCentered(tile.worldx(), tile.worldy(), ov.lightClipSize, minX, minY, maxX, maxY)){
                    out.add(tile);
                }
            }
        }
    }

    private static void cullBlockLightTreeReadOnly(
        QuadTree<Tile> node,
        float minX,
        float minY,
        float maxX,
        float maxY,
        IntSet procLightsSet,
        Seq<Tile> out
    ){
        if(node == null) return;
        if(!node.leaf){
            if(overlapsNode(node.topLeft, minX, minY, maxX, maxY)) cullBlockLightTreeReadOnly(node.topLeft, minX, minY, maxX, maxY, procLightsSet, out);
            if(overlapsNode(node.topRight, minX, minY, maxX, maxY)) cullBlockLightTreeReadOnly(node.topRight, minX, minY, maxX, maxY, procLightsSet, out);
            if(overlapsNode(node.botLeft, minX, minY, maxX, maxY)) cullBlockLightTreeReadOnly(node.botLeft, minX, minY, maxX, maxY, procLightsSet, out);
            if(overlapsNode(node.botRight, minX, minY, maxX, maxY)) cullBlockLightTreeReadOnly(node.botRight, minX, minY, maxX, maxY, procLightsSet, out);
        }
        Seq<Tile> objs = node.objects;
        if(objs != null){
            for(int i = 0, n = objs.size; i < n; i++){
                Tile tile = objs.get(i);
                if(tile == null) continue;
                Block block = tile.block();
                if(block == null || !block.emitLight) continue;
                if(ParallelBlockCullPlanner.overlapsCentered(
                    tile.worldx() + block.offset, tile.worldy() + block.offset, block.lightClipSize, minX, minY, maxX, maxY)){
                    Building b = tile.build;
                    if(b == null || procLightsSet.add(b.pos())){
                        out.add(tile);
                    }
                }
            }
        }
    }

    private void clearParallelCullBuffers(){
        parallelFloorOverlayLightBuf.clear();
        parallelBlockLightBuf.clear();
        parallelProcLights.clear();
        parallelCullPlayerTeam = null;
        parallelCullBounds = null;
    }

    //debug method for drawing block bounds
    void drawTree(QuadTree<Tile> tree){
        Draw.color(Color.blue);
        Lines.rect(tree.bounds);

        Draw.color(Color.green);
        for(var tile : tree.objects){
            var block = tile.block();
            Tmp.r1.setCentered(tile.worldx() + block.offset, tile.worldy() + block.offset, block.clipSize, block.clipSize);
            Lines.rect(Tmp.r1);
        }

        if(!tree.leaf){
            drawTree(tree.botLeft);
            drawTree(tree.botRight);
            drawTree(tree.topLeft);
            drawTree(tree.topRight);
        }
        Draw.reset();
    }

    public void drawBlocks(){
        Team pteam = player.team();
        RenderOptimizer.setVisibleDynamicBlockCount(tileview.size);
        boolean drawCracks = RenderOptimizer.shouldDrawBlockCracks();

        drawDestroyed();

        if(chunksToDraw.size > 0){

            for(int mlayer = 0; mlayer < BuildingCacheLayer.amount; mlayer++){
                int layer = mlayer;
                float z = BuildingCacheLayer.layers[layer];

                Draw.draw(z, () -> {
                    if(layer == 0){
                        if(!dirtyChunks.isEmpty()){
                            int maxDirty = RenderOptimizer.getMaxDirtyChunksPerFrame();
                            if(maxDirty <= 0 || dirtyChunks.size <= maxDirty){
                                dirtyChunks.each(c -> {
                                    int cx = Point2.x(c), cy = Point2.y(c);
                                    var chunk = cacheChunks[cx][cy];

                                    for(int l = 0; l < BuildingCacheLayer.amount; l++){
                                        if(chunk == null || chunk.dirty[l]){
                                            cacheChunk(l, cx, cy);
                                        }
                                    }
                                });
                                dirtyChunks.clear();
                            }else{
                                dirtyChunksBatch.clear();
                                var it = dirtyChunks.iterator();
                                while(it.hasNext && dirtyChunksBatch.size < maxDirty){
                                    dirtyChunksBatch.add(it.next());
                                }
                                for(int bi = 0; bi < dirtyChunksBatch.size; bi++){
                                    int c = dirtyChunksBatch.items[bi];
                                    dirtyChunks.remove(c);
                                    int cx = Point2.x(c), cy = Point2.y(c);
                                    var chunk = cacheChunks[cx][cy];

                                    for(int l = 0; l < BuildingCacheLayer.amount; l++){
                                        if(chunk == null || chunk.dirty[l]){
                                            cacheChunk(l, cx, cy);
                                        }
                                    }
                                }
                            }
                        }

                        //minor optimization: don't transfer the matrix every time
                        SpriteCache.getDefaultShader().bind();
                        SpriteCache.getDefaultShader().setUniformMatrix4("u_projectionViewMatrix", camera.mat);
                    }

                    queuedCacheIndices[layer].each(spriteCacheIndex -> {
                        Draw.flush();
                        SpriteCache sprites = caches[layer].get(spriteCacheIndex);
                        IntSeq cachesToDraw = queuedCacheDraws[layer].get(spriteCacheIndex);
                        sprites.begin(false);
                        cachesToDraw.each(sprites::draw);
                        sprites.end();
                    });
                });
            }
        }

        if(blockDrawCountDebug){
            blockDrawTotal.clear();
            blockDrawSprites.clear();
        }

        //draw most tile stuff
        for(int i = 0; i < tileview.size; i++){
            Tile tile = tileview.items[i];
            Block block = tile.block();

            Building build = tile.build;

            Draw.z(Layer.block);

            boolean visible = (build == null || !build.inFogTo(pteam));

            if(block != Blocks.air && (visible || build.wasVisible)){
                SpriteBatch.totalDrawCalls = 0;
                block.drawBase(tile);
                Draw.reset();
                Draw.z(Layer.block);

                if(block.customShadow){
                    Draw.z(Layer.block - 1);
                    block.drawShadow(tile);
                    Draw.z(Layer.block);
                }

                if(build != null){
                    if(visible){
                        build.visibleFlags |= (1L << pteam.id);
                        if(!build.wasVisible){
                            build.wasVisible = true;
                            updateShadow(build);
                            renderer.minimap.update(tile);
                            if(block.drawCached) build.recache();
                        }
                    }

                    if(drawCracks && build.damaged()){
                        Draw.z(Layer.blockCracks);
                        build.drawCracks();
                        Draw.z(Layer.block);
                    }

                    if(build.team != pteam){
                        if(build.block.drawTeamOverlay){
                            build.drawTeam();
                            Draw.z(Layer.block);
                        }
                    }
                }
                Draw.reset();

                if(blockDrawCountDebug){
                    blockDrawTotal.increment(block, 1);
                    if(SpriteBatch.totalDrawCalls > 0) blockDrawSprites.increment(block, (int)SpriteBatch.totalDrawCalls);
                }
            }
        }

        if(blockDrawCountDebug && graphics.getFrameId() % 30 == 0){
            class Entry implements Comparable<Entry>{
                Block block;
                int amount;

                public Entry(Block block, int amount){
                    this.block = block;
                    this.amount = amount;
                }

                @Override
                public String toString(){
                    return block + ": " + amount + " (average: " + Strings.autoFixed((float)amount/blockDrawTotal.get(block), 1) + ")";
                }

                @Override
                public int compareTo(Entry entry){
                    return Integer.compare(amount, entry.amount);
                }
            }
            int total = 0;

            Seq<Entry> entries = new Seq<>();
            for(var v : blockDrawSprites){
                entries.add(new Entry(v.key, v.value));
                total += v.value;
            }
            entries.sort().reverse();
            Log.info("Draw calls:\n" + entries.toString("\n") + "\nTOTAL: " + total + "\n");
        }

        //draw overlay of extra cached tiles (they otherwise wouldn't draw cracks / status overlays)
        for(int i = 0; i < tileExtraCachedView.size; i++){
            Building build = tileExtraCachedView.items[i];
            if(!build.isAdded() || build.tile == null || build.tile.build != build) continue;

            boolean visible = !build.inFogTo(pteam);

            if(visible || build.wasVisible){
                if(visible){
                    build.visibleFlags |= (1L << pteam.id);
                    if(!build.wasVisible){
                        build.wasVisible = true;
                        updateShadow(build);
                        renderer.minimap.update(build.tile);
                        recacheBuilding(build.block.buildingCacheLayer, build.tile);
                    }
                }

                if(drawCracks && build.damaged()){
                    Draw.z(Layer.blockCracks);
                    build.drawCracks();
                }
            }
        }

        if(renderer.drawStatus && Lod.l2){
            for(int i = 0; i < tileWithConsumerView.size; i++){
                Building build = tileWithConsumerView.items[i];
                if(!build.isAdded() || build.tile == null || build.tile.build != build) continue;
                if(build.wasVisible){
                    //always guaranteed to be player team
                    build.drawStatus();
                }
            }
        }

        if(renderer.lights.enabled()){
            //draw lights (bracketed so static block lights cannot exhaust dynamic unit/bullet light headroom)
            RenderOptimizer.setBlockLightPass(true);
            try{
                for(int i = 0; i < lightview.size; i++){
                    Tile tile = lightview.items[i];
                    Building entity = tile.build;

                    if(entity != null){
                        entity.drawLight();
                    }else if(tile.block().emitLight){
                        tile.block().drawEnvironmentLight(tile);
                    }

                    if(!tile.block().obstructsLight){
                        Floor floor = tile.floor();
                        Floor overlay = tile.overlay();

                        if(!floor.obstructsLight && overlay.emitLight){
                            overlay.drawEnvironmentLight(tile);
                        }
                        if(floor.forceDrawLight || (!overlay.obstructsLight && floor.emitLight)){
                            floor.drawEnvironmentLight(tile);
                        }
                    }
                }
            }finally{
                RenderOptimizer.setBlockLightPass(false);
            }
        }

        if(drawQuadtreeDebug){
            Draw.z(Layer.overlayUI);
            Lines.stroke(1f, Color.green);

            blockTree.intersect(camera.bounds(Tmp.r1), tile -> {
                Lines.rect(tile.getHitbox(Tmp.r2));
            });

            Draw.reset();
        }
    }

    public void updateShadow(Building build){
        if(build.tile == null) return;
        int size = build.block.size, of = build.block.sizeOffset, tx = build.tile.x, ty = build.tile.y;

        for(int x = 0; x < size; x++){
            for(int y = 0; y < size; y++){
                shadowEvents.add(world.tile(x + tx + of, y + ty + of));
            }
        }
    }

    public void updateShadowTile(Tile tile){
        shadowEvents.add(tile);
    }

    static class CacheChunk{
        SpriteCache[] caches = new SpriteCache[BuildingCacheLayer.amount];
        //index of cache variable in list of global sprite caches
        int[] spriteCacheIndices = new int[BuildingCacheLayer.amount];
        int[] cacheIds = new int[BuildingCacheLayer.amount];
        boolean[] dirty = new boolean[BuildingCacheLayer.amount];

        Team lastSeenTeam;

        {
            Arrays.fill(dirty, true);
        }
    }

    static class BlockQuadtree extends QuadTree<Tile>{

        public BlockQuadtree(Rect bounds){
            super(bounds);
        }

        @Override
        public void hitbox(Tile tile){
            var block = tile.block();
            tmp.setCentered(tile.worldx() + block.offset, tile.worldy() + block.offset, block.clipSize, block.clipSize);
        }

        @Override
        protected QuadTree<Tile> newChild(Rect rect){
            return new BlockQuadtree(rect);
        }
    }

    static class BlockLightQuadtree extends QuadTree<Tile>{

        public BlockLightQuadtree(Rect bounds){
            super(bounds);
        }

        @Override
        public void hitbox(Tile tile){
            var block = tile.block();
            tmp.setCentered(tile.worldx() + block.offset, tile.worldy() + block.offset, block.lightClipSize, block.lightClipSize);
        }

        @Override
        protected QuadTree<Tile> newChild(Rect rect){
            return new BlockLightQuadtree(rect);
        }
    }

    static class OverlayQuadtree extends QuadTree<Tile>{
        public OverlayQuadtree(Rect bounds){
            super(bounds);
        }

        @Override
        public void hitbox(Tile tile){
            var overlay = tile.overlay();
            tmp.setCentered(tile.worldx(), tile.worldy(), overlay.lightClipSize, overlay.lightClipSize);
        }

        @Override
        protected QuadTree<Tile> newChild(Rect rect){
            return new OverlayQuadtree(rect);
        }
    }

    static class FloorQuadtree extends QuadTree<Tile>{

        public FloorQuadtree(Rect bounds){
            super(bounds);
        }

        @Override
        public void hitbox(Tile tile){
            var floor = tile.floor();
            tmp.setCentered(tile.worldx(), tile.worldy(), floor.lightClipSize, floor.lightClipSize);
        }

        @Override
        protected QuadTree<Tile> newChild(Rect rect){
            return new FloorQuadtree(rect);
        }
    }

}
