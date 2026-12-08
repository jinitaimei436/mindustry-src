package mindustry.world.blocks;

import arc.*;
import arc.math.*;
import arc.util.*;
import mindustry.*;
import mindustry.ai.*;
import mindustry.content.*;
import mindustry.core.*;
import mindustry.entities.units.*;
import mindustry.game.*;
import mindustry.gen.*;
import mindustry.net.*;
import mindustry.type.*;
import mindustry.world.*;
import mindustry.world.blocks.ConstructBlock.*;
import mindustry.world.blocks.environment.*;
import mindustry.world.blocks.storage.*;
import mindustry.world.blocks.storage.CoreBlock.*;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for global square-root diminishing returns on construction and deconstruction:
 * - Formula accuracy at reference checkpoints (0.5, 1.0, 4.2, 15.6, 62.4)
 * - Single-frame order independence (Poly + Mega vs Mega + Poly)
 * - Regular blocks (duo, mechanical-drill) and core blocks (core-shard), including core timeScale shielding
 * - Material shortage, deconstruct refund parity, and BuilderComp stuck-detection compatibility
 * - Sandbox / infiniteResources instant build & deconstruct compatibility
 */
public class ConstructBlockDiminishingReturnsTests{
    private ContentLoader prevContent;
    private GameState prevState;
    private World prevWorld;
    private Net prevNet;
    private BlockIndexer prevIndexer;
    private FogControl prevFogControl;
    private Pathfinder prevPathfinder;
    private I18NBundle prevBundle;
    private boolean prevHeadless;
    private float prevDelta;
    private Block prevAir;
    private Block prevCoreZone;

    private Item copper;
    private Item lead;
    private Floor stoneFloor;
    private Floor coreZoneFloor;
    private Block duoBlock;
    private Block mechanicalDrillBlock;
    private CoreBlock coreShardBlock;

    @BeforeEach
    void setUp(){
        prevContent = Vars.content;
        prevState = Vars.state;
        prevWorld = Vars.world;
        prevNet = Vars.net;
        prevIndexer = Vars.indexer;
        prevFogControl = Vars.fogControl;
        prevPathfinder = Vars.pathfinder;
        prevBundle = Core.bundle;
        prevHeadless = Vars.headless;
        prevDelta = Time.delta;
        prevAir = Blocks.air;
        prevCoreZone = Blocks.coreZone;

        Vars.headless = true;
        Time.delta = 1f;
        if(Core.bundle == null){
            Core.bundle = I18NBundle.createEmptyBundle();
        }
        if(Groups.build == null){
            Groups.init();
        }

        Vars.content = new ContentLoader();
        Vars.state = new GameState();
        Vars.state.rules = new Rules();
        Vars.net = new Net(null);
        Vars.indexer = new BlockIndexer();
        Vars.fogControl = new FogControl();
        Vars.pathfinder = new Pathfinder(){
            @Override
            public void updateTile(Tile tile){
                // No-op in isolated unit tests to avoid spinning up pathfinder threads.
            }
        };

        Blocks.air = new AirBlock("air");
        stoneFloor = new Floor("test-stone");
        coreZoneFloor = new Floor("core-zone"){{
            allowCorePlacement = true;
        }};
        Blocks.coreZone = coreZoneFloor;

        for(int s = 1; s <= 4; s++){
            if(ConstructBlock.get(s) == null){
                new ConstructBlock(s);
            }
        }

        copper = new Item("test-copper"){{
            alwaysUnlocked = true;
        }};
        lead = new Item("test-lead"){{
            alwaysUnlocked = true;
        }};

        duoBlock = new Block("duo"){{
            size = 1;
            update = false;
            solid = true;
            buildTime = 100f;
            requirements = ItemStack.with(copper, 35);
        }};
        mechanicalDrillBlock = new Block("mechanical-drill"){{
            size = 2;
            update = false;
            solid = true;
            buildTime = 100f;
            requirements = ItemStack.with(copper, 12);
        }};
        coreShardBlock = new CoreBlock("core-shard"){{
            size = 3;
            itemCapacity = 4000;
            buildTime = 200f;
            requirements = ItemStack.with(copper, 1000, lead, 800);
        }};

        Vars.world = new World();
        Tiles tiles = Vars.world.resize(16, 16);
        for(int x = 0; x < 16; x++){
            for(int y = 0; y < 16; y++){
                Tile t = new Tile(x, y);
                t.setFloor(stoneFloor);
                tiles.set(x, y, t);
            }
        }
    }

    @AfterEach
    void tearDown(){
        Vars.content = prevContent;
        Vars.state = prevState;
        Vars.world = prevWorld;
        Vars.net = prevNet;
        Vars.indexer = prevIndexer;
        Vars.fogControl = prevFogControl;
        Vars.pathfinder = prevPathfinder;
        Core.bundle = prevBundle;
        Vars.headless = prevHeadless;
        Time.delta = prevDelta;
        Blocks.air = prevAir;
        Blocks.coreZone = prevCoreZone;
    }

    private CoreBuild placeCore(int x, int y, int copperAmount, int leadAmount){
        Tile tile = Vars.world.tile(x, y);
        tile.setBlock(coreShardBlock, Team.sharded, 0);
        CoreBuild core = (CoreBuild)tile.build;
        core.storageCapacity = 4000;
        if(copperAmount > 0) core.items.add(copper, copperAmount);
        if(leadAmount > 0) core.items.add(lead, leadAmount);
        return core;
    }

    private ConstructBuild placeConstruct(int x, int y, Block target, boolean deconstruct){
        Tile tile = Vars.world.tile(x, y);
        tile.setBlock(ConstructBlock.get(target.size), Team.sharded, 0);
        ConstructBuild cb = (ConstructBuild)tile.build;
        if(deconstruct){
            cb.setDeconstruct(target);
        }else{
            cb.setConstruct(Blocks.air, target);
        }
        return cb;
    }

    /** Matches BuilderComp.java line 211 exact per-unit amount formula. */
    private float amountForUnit(ConstructBuild cb, float unitBuildSpeed){
        return 1f / cb.buildCost * unitBuildSpeed * Vars.state.rules.buildSpeed(Team.sharded);
    }

    /** Mirrors BuilderComp stuck check after construct/deconstruct call. */
    private boolean evaluateBuilderStuck(BuildPlan plan, ConstructBuild entity, boolean justInitialized, boolean infinite){
        boolean stuck;
        if(infinite){
            stuck = Mathf.equal(plan.progress, entity.progress);
        }else if(justInitialized || !entity.hasSettledFrame){
            stuck = false;
        }else{
            stuck = entity.lastFrameProgressDelta <= 0f && Mathf.equal(plan.progress, entity.progress);
        }
        plan.stuck = stuck;
        plan.progress = entity.progress;
        return stuck;
    }

    @Test
    void formulaAccuracyAtReferenceCheckpoints(){
        assertEquals(0f, ConstructBlock.calcEffectiveBuildSpeed(0f), 1e-6f);
        assertEquals(0f, ConstructBlock.calcEffectiveBuildSpeed(-2f), 1e-6f);
        assertEquals(0f, ConstructBlock.calcEffectiveBuildSpeed(Float.NaN), 1e-6f);

        // Single Alpha (S = 0.5) -> 0.50x
        assertEquals(0.50f, ConstructBlock.calcEffectiveBuildSpeed(0.5f), 0.001f);
        assertEquals(0.50f, ConstructBuild.calcEffectiveBuildSpeed(0.5f), 0.001f);

        // Single Gamma (S = 1.0) -> 1.00x
        assertEquals(1.00f, ConstructBlock.calcEffectiveBuildSpeed(1.0f), 0.001f);

        // Gamma + 8 Poly (S = 4.2) -> 1 + 0.6 * sqrt(3.2) ≈ 2.0733x
        assertEquals(2.0733f, ConstructBlock.calcEffectiveBuildSpeed(4.2f), 0.001f);

        // 6 Mega (S = 15.6) -> 1 + 0.6 * sqrt(14.6) ≈ 3.2926x
        assertEquals(3.2926f, ConstructBlock.calcEffectiveBuildSpeed(15.6f), 0.001f);

        // 24 Mega (S = 62.4) -> 1 + 0.6 * sqrt(61.4) ≈ 5.7015x
        assertEquals(5.7015f, ConstructBlock.calcEffectiveBuildSpeed(62.4f), 0.001f);
    }

    @Test
    void orderIndependenceForConstructAndDeconstruct(){
        CoreBuild core = placeCore(12, 12, 2000, 2000);

        // Construct: Poly (0.4, null config) then Mega (2.6, copper config) vs reverse order
        ConstructBuild cbPolyFirst = placeConstruct(2, 2, duoBlock, false);
        cbPolyFirst.construct(null, core, amountForUnit(cbPolyFirst, 0.4f), null);
        cbPolyFirst.construct(null, core, amountForUnit(cbPolyFirst, 2.6f), copper);
        assertEquals(copper, cbPolyFirst.pendingConfig, "Non-null config must be preserved when arriving second");
        cbPolyFirst.updateTile();

        ConstructBuild cbMegaFirst = placeConstruct(5, 2, duoBlock, false);
        cbMegaFirst.construct(null, core, amountForUnit(cbMegaFirst, 2.6f), copper);
        cbMegaFirst.construct(null, core, amountForUnit(cbMegaFirst, 0.4f), null);
        assertEquals(copper, cbMegaFirst.pendingConfig, "Non-null config must not be overwritten by null from assisting builder");
        cbMegaFirst.updateTile();

        float expectedConstructDelta = ConstructBlock.calcEffectiveBuildSpeed(3.0f) / duoBlock.buildTime;
        assertEquals(expectedConstructDelta, cbPolyFirst.progress, 1e-5f);
        assertEquals(cbPolyFirst.progress, cbMegaFirst.progress, 1e-6f);
        assertEquals(copper, cbPolyFirst.lastConfig);
        assertEquals(copper, cbMegaFirst.lastConfig);

        // Deconstruct: Poly (0.4) then Mega (2.6) vs Mega (2.6) then Poly (0.4)
        ConstructBuild dbPolyFirst = placeConstruct(2, 6, duoBlock, true);
        dbPolyFirst.deconstruct(null, core, amountForUnit(dbPolyFirst, 0.4f));
        dbPolyFirst.deconstruct(null, core, amountForUnit(dbPolyFirst, 2.6f));
        dbPolyFirst.updateTile();

        ConstructBuild dbMegaFirst = placeConstruct(5, 6, duoBlock, true);
        dbMegaFirst.deconstruct(null, core, amountForUnit(dbMegaFirst, 2.6f));
        dbMegaFirst.deconstruct(null, core, amountForUnit(dbMegaFirst, 0.4f));
        dbMegaFirst.updateTile();

        float expectedRemaining = 1f - expectedConstructDelta;
        assertEquals(expectedRemaining, dbPolyFirst.progress, 1e-5f);
        assertEquals(dbPolyFirst.progress, dbMegaFirst.progress, 1e-6f);
    }

    @Test
    void allBlocksConstructAndDeconstructDiminishingAndCoreTimeScaleShield(){
        CoreBuild core = placeCore(12, 12, 3000, 3000);

        // 1. Single Alpha (S = 0.5 <= 1.0) on duo construct & single Gamma (S = 1.0) on duo deconstruct: zero speed loss
        ConstructBuild duoSingle = placeConstruct(1, 1, duoBlock, false);
        duoSingle.construct(null, core, amountForUnit(duoSingle, 0.5f), null);
        duoSingle.updateTile();
        assertEquals(0.5f / duoBlock.buildTime, duoSingle.progress, 1e-5f);

        ConstructBuild duoSingleDecon = placeConstruct(1, 2, duoBlock, true);
        duoSingleDecon.deconstruct(null, core, amountForUnit(duoSingleDecon, 1.0f));
        duoSingleDecon.updateTile();
        assertEquals(1f - 1.0f / duoBlock.buildTime, duoSingleDecon.progress, 1e-5f);

        // 2. Gamma (1.0) + 8 Poly (8 * 0.4 = 3.2) -> S = 4.2 on mechanical-drill construct
        ConstructBuild drillSwarm = placeConstruct(4, 2, mechanicalDrillBlock, false);
        drillSwarm.construct(null, core, amountForUnit(drillSwarm, 1.0f), null);
        for(int i = 0; i < 8; i++){
            drillSwarm.construct(null, core, amountForUnit(drillSwarm, 0.4f), null);
        }
        drillSwarm.updateTile();
        assertEquals(ConstructBlock.calcEffectiveBuildSpeed(4.2f) / mechanicalDrillBlock.buildTime, drillSwarm.progress, 1e-5f);

        // 3. 6 Mega (S = 15.6) on mechanical-drill deconstruct
        ConstructBuild drillDecon = placeConstruct(8, 2, mechanicalDrillBlock, true);
        for(int i = 0; i < 6; i++){
            drillDecon.deconstruct(null, core, amountForUnit(drillDecon, 2.6f));
        }
        drillDecon.updateTile();
        assertEquals(1f - ConstructBlock.calcEffectiveBuildSpeed(15.6f) / mechanicalDrillBlock.buildTime, drillDecon.progress, 1e-5f);

        // 4. 24 Mega (S = 62.4) on core-shard construct & deconstruct, WITH overdrive boost attempted
        ConstructBuild coreConstruct = placeConstruct(3, 8, coreShardBlock, false);
        coreConstruct.applyBoost(2.5f, 120f); // Must be ignored for CoreBlock
        for(int i = 0; i < 24; i++){
            coreConstruct.construct(null, core, amountForUnit(coreConstruct, 2.6f), null);
        }
        coreConstruct.updateTile();
        assertEquals(1f, coreConstruct.timeScale(), 1e-5f, "Core construction must shield timeScale overdrive");
        assertEquals(ConstructBlock.calcEffectiveBuildSpeed(62.4f) / coreShardBlock.buildTime, coreConstruct.progress, 1e-5f);

        ConstructBuild coreDecon = placeConstruct(8, 8, coreShardBlock, true);
        coreDecon.applyBoost(2.5f, 120f); // Must be ignored for CoreBlock deconstruct too
        for(int i = 0; i < 24; i++){
            coreDecon.deconstruct(null, core, amountForUnit(coreDecon, 2.6f));
        }
        coreDecon.updateTile();
        assertEquals(1f, coreDecon.timeScale(), 1e-5f, "Core deconstruction must shield timeScale overdrive");
        assertEquals(1f - ConstructBlock.calcEffectiveBuildSpeed(62.4f) / coreShardBlock.buildTime, coreDecon.progress, 1e-5f);

        // 5. Core zone floor also shields timeScale even for a non-core block
        Vars.world.tile(1, 13).setFloor(coreZoneFloor);
        ConstructBuild onCoreZone = placeConstruct(1, 13, duoBlock, false);
        onCoreZone.applyBoost(2.5f, 120f);
        onCoreZone.construct(null, core, amountForUnit(onCoreZone, 1.0f), null);
        onCoreZone.updateTile();
        assertEquals(1f / duoBlock.buildTime, onCoreZone.progress, 1e-5f, "Core zone floor must shield timeScale overdrive");
    }

    @Test
    void materialShortageRefundAndStuckDetection(){
        // Part A: Multi-builder continuous construct & deconstruct never triggers false stuck
        CoreBuild richCore = placeCore(12, 12, 2000, 2000);
        ConstructBuild cb = placeConstruct(2, 2, duoBlock, false);
        BuildPlan buildPlan = new BuildPlan(2, 2, 0, duoBlock);
        buildPlan.progress = cb.progress;

        for(int frame = 0; frame < 5; frame++){
            cb.construct(null, richCore, amountForUnit(cb, 1.0f), null);
            cb.construct(null, richCore, amountForUnit(cb, 0.4f), null);
            boolean stuck = evaluateBuilderStuck(buildPlan, cb, frame == 0, false);
            assertFalse(stuck, "Continuous funded multi-builder construction must not falsely mark stuck on frame " + frame);
            cb.updateTile();
            assertTrue(cb.lastFrameProgressDelta > 0f);
        }

        // Part B: Empty core stalls cleanly without free progress, and triggers stuck after first settled frame
        CoreBuild emptyCore = placeCore(12, 12, 0, 0);
        ConstructBuild stalled = placeConstruct(5, 2, duoBlock, false);
        BuildPlan stalledPlan = new BuildPlan(5, 2, 0, duoBlock);
        stalledPlan.progress = stalled.progress;

        // Frame 0: grace frame before settlement
        stalled.construct(null, emptyCore, amountForUnit(stalled, 2.6f), null);
        assertFalse(evaluateBuilderStuck(stalledPlan, stalled, true, false));
        stalled.updateTile();
        assertEquals(0f, stalled.progress, 1e-6f, "Empty core must grant zero free progress");
        assertEquals(0f, stalled.lastFrameProgressDelta, 1e-6f);
        assertTrue(stalled.hasSettledFrame);

        // Frame 1: BuilderComp now detects genuine stall
        stalled.construct(null, emptyCore, amountForUnit(stalled, 2.6f), null);
        assertTrue(evaluateBuilderStuck(stalledPlan, stalled, false, false), "Empty core must mark plan stuck after settled 0-delta frame");
        stalled.updateTile();
        assertEquals(0f, stalled.progress, 1e-6f);

        // Part C: Multi-builder continuous deconstruct never falsely marks stuck & refunds exact vanilla multiplier
        CoreBuild refundCore = placeCore(12, 12, 0, 0);
        Vars.state.rules.deconstructRefundMultiplier = 0.5f;
        ConstructBuild decon = placeConstruct(8, 2, duoBlock, true);
        BuildPlan breakPlan = new BuildPlan(8, 2);
        breakPlan.progress = decon.progress;

        int safetyTicks = 0;
        while(Vars.world.tile(8, 2).build == decon && safetyTicks < 500){
            decon.deconstruct(null, refundCore, amountForUnit(decon, 2.6f));
            decon.deconstruct(null, refundCore, amountForUnit(decon, 2.6f));
            boolean stuck = evaluateBuilderStuck(breakPlan, decon, safetyTicks == 0, false);
            assertFalse(stuck, "Continuous multi-builder deconstruction must not falsely mark stuck on tick " + safetyTicks);
            decon.updateTile();
            safetyTicks++;
        }

        assertEquals(Blocks.air, Vars.world.tile(8, 2).block(), "Deconstruct must complete cleanly");
        int expectedRefund = Mathf.round(35 * Vars.state.rules.buildCostMultiplier * Vars.state.rules.deconstructRefundMultiplier);
        assertEquals(expectedRefund, refundCore.items.get(copper), "Deconstruct refund must match vanilla multiplier");
    }

    @Test
    void infiniteResourcesInstantConstructAndDeconstruct(){
        CoreBuild core = placeCore(12, 12, 0, 0);

        // 1. Global state.rules.infiniteResources = true
        Vars.state.rules.infiniteResources = true;
        ConstructBuild instantBuild = placeConstruct(2, 2, duoBlock, false);
        instantBuild.construct(null, core, amountForUnit(instantBuild, 0.5f), null);
        assertEquals(duoBlock, Vars.world.tile(2, 2).block(), "state.rules.infiniteResources must finish construction instantly");

        ConstructBuild instantDecon = placeConstruct(5, 2, duoBlock, true);
        instantDecon.deconstruct(null, core, amountForUnit(instantDecon, 0.5f));
        assertEquals(Blocks.air, Vars.world.tile(5, 2).block(), "state.rules.infiniteResources must finish deconstruction instantly");

        // 2. Team-level team.rules().infiniteResources = true
        Vars.state.rules.infiniteResources = false;
        Team.sharded.rules().infiniteResources = true;
        ConstructBuild teamBuild = placeConstruct(2, 5, mechanicalDrillBlock, false);
        teamBuild.construct(null, core, amountForUnit(teamBuild, 0.5f), null);
        assertEquals(mechanicalDrillBlock, Vars.world.tile(2, 5).block(), "team.rules().infiniteResources must finish construction instantly");

        ConstructBuild teamDecon = placeConstruct(5, 5, mechanicalDrillBlock, true);
        teamDecon.deconstruct(null, core, amountForUnit(teamDecon, 0.5f));
        assertEquals(Blocks.air, Vars.world.tile(5, 5).block(), "team.rules().infiniteResources must finish deconstruction instantly");
    }
}
