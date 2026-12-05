/* ============================================================================
 * [DEV_ONLY - DELETE BEFORE RELEASE]
 * 赛普罗开发者测试模组 (Serpulo DevTools Mod)
 * ----------------------------------------------------------------------------
 * 标记说明：本文件属于临时开发与测试辅助模组，未侵入任何游戏本体源码。
 * 当游戏开发与测试全部完成后，请直接删除仓库根目录的
 * `_DEV_ONLY_DELETE_BEFORE_RELEASE/` 文件夹即可彻底清除。
 *
 * 兼容说明：严格采用 Rhino ES5 语法（仅 var / function），支持 Android 与 PC 双端直接导入。
 * ============================================================================
 */

(function(){
    // 显式绑定全部 Arc / Mindustry 类，避免依赖 global.js 导致 Rhino 报 ReferenceError
    var Core = Packages.arc.Core;
    var Events = Packages.arc.Events;
    var Log = Packages.arc.util.Log;
    var Time = Packages.arc.util.Time;
    var Mathf = Packages.arc.math.Mathf;
    var Seq = Packages.arc.struct.Seq;
    var Table = Packages.arc.scene.ui.layout.Table;
    var ScrollPane = Packages.arc.scene.ui.ScrollPane;
    var Label = Packages.arc.scene.ui.Label;
    var Image = Packages.arc.scene.ui.Image;
    var Touchable = Packages.arc.scene.event.Touchable;
    var Scl = Packages.arc.scene.ui.layout.Scl;
    var Runnable = java.lang.Runnable;
    var Cons = Packages.arc.func.Cons;
    var Floatp = Packages.arc.func.Floatp;
    var Vars = Packages.mindustry.Vars;
    var EventType = Packages.mindustry.game.EventType;
    var Groups = Packages.mindustry.gen.Groups;
    var Tex = Packages.mindustry.gen.Tex;
    var Icon = Packages.mindustry.gen.Icon;
    var Styles = Packages.mindustry.ui.Styles;
    var BaseDialog = Packages.mindustry.ui.dialogs.BaseDialog;
    var Planets = Packages.mindustry.content.Planets;
    var Blocks = Packages.mindustry.content.Blocks;
    var Items = Packages.mindustry.content.Items;
    var UnitTypes = Packages.mindustry.content.UnitTypes;
    var Fx = Packages.mindustry.content.Fx;
    var TechTree = Packages.mindustry.content.TechTree;

    var TAG = "[DevTools]";
    var PREF_PREFIX = "devmod-v39-";

    // ==================== 持久化配置状态 ====================
    var cfg = {
        autoUnlockTech: Core.settings.getBool(PREF_PREFIX + "autoUnlockTech", true),
        autoCaptureSerpulo: Core.settings.getBool(PREF_PREFIX + "autoCaptureSerpulo", true),
        freeBuild: Core.settings.getBool(PREF_PREFIX + "freeBuild", false),
        instantBuild: Core.settings.getBool(PREF_PREFIX + "instantBuild", false),
        unlimitedCap: Core.settings.getBool(PREF_PREFIX + "unlimitedCap", false),
        sandboxVisible: Core.settings.getBool(PREF_PREFIX + "sandboxVisible", false),
        autoRefillCore: Core.settings.getBool(PREF_PREFIX + "autoRefillCore", false),
        infinitePower: Core.settings.getBool(PREF_PREFIX + "infinitePower", false),
        godMode: Core.settings.getBool(PREF_PREFIX + "godMode", false),
        timeScale: Core.settings.getFloat(PREF_PREFIX + "timeScale", 1.0)
    };

    function saveBool(key, val){
        cfg[key] = !!val;
        Core.settings.put(PREF_PREFIX + key, !!val);
    }

    function saveFloat(key, val){
        cfg[key] = val;
        Core.settings.put(PREF_PREFIX + key, java.lang.Float.valueOf(val));
    }

    // ==================== 运行时状态 ====================
    // 记录尚未真实落盘的“虚拟占领”赛普罗区块 ID，首次进入时自动洁净生成真实存档
    var virtualCapturedIds = {};
    // 记录开发者主动设为“敌占区（测抢滩）”的区块 ID，避免被自动占领覆盖
    var enemyTestOverrideIds = {};
    var pendingCleanCaptureSectorId = -1;
    var serpuloAllCapturedSynced = false;

    var devDialog = null;
    var hudDevOverlay = null;
    var hudDevBtn = null;
    var planetDevOverlay = null;
    var planetDevBtn = null;
    var lastDevBtnTag = "";
    var currentTab = "build";
    var refillTickCounter = 0;

    // 原始规则快照（用于关闭开关后恢复）
    var origRulesSaved = false;
    var origInfiniteResources = false;
    var origBuildCostMult = 1.0;
    var origInstantBuild = false;
    var origBuildSpeedMult = 1.0;
    var origDisableUnitCap = false;

    function toast(msg){
        try{
            if(Vars.ui != null){
                Vars.ui.showInfoFade("[accent][DEV][] " + msg);
            }
        }catch(e){
            Log.info(TAG + " " + msg);
        }
    }

    function safeLogErr(where, err){
        try{
            Log.err(TAG + " " + where + ": " + err);
        }catch(ignore){}
    }

    // 显式封装 Java 函数式接口，彻底消除 Rhino 下的重载方法歧义与未捕获异常闪退
    function run(fn){
        return new Runnable({
            run: function(){
                try{
                    fn();
                }catch(e){
                    safeLogErr("run", e);
                    toast("[scarlet]DEV 操作异常: " + e);
                }
            }
        });
    }

    function runSilent(fn){
        return new Runnable({
            run: function(){
                try{
                    fn();
                }catch(e){
                    safeLogErr("runSilent", e);
                }
            }
        });
    }

    function cons(fn){
        return new Cons({
            get: function(arg){
                try{
                    fn(arg);
                }catch(e){
                    safeLogErr("cons", e);
                }
            }
        });
    }

    function makeLabel(text, wrap){
        var lbl = new Label(String(text), Styles.defaultLabel);
        if(wrap){
            lbl.setWrap(true);
        }
        return lbl;
    }

    // ==================== 1. 科技树全解锁 ====================
    function unlockAllTechTree(silent){
        try{
            var unlockedCount = 0;
            // 解锁全部 TechTree 节点
            var nodes = TechTree.all;
            for(var i = 0; i < nodes.size; i++){
                var node = nodes.get(i);
                if(node != null && node.content != null && !node.content.unlocked()){
                    node.content.unlock();
                    unlockedCount++;
                }
            }
            // 解锁全部可解锁内容（建筑、单位、物资、液体、区块预设）
            var allTypes = [
                Vars.content.items(),
                Vars.content.liquids(),
                Vars.content.blocks(),
                Vars.content.units(),
                Vars.content.sectors()
            ];
            for(var t = 0; t < allTypes.length; t++){
                var seq = allTypes[t];
                for(var j = 0; j < seq.size; j++){
                    var c = seq.get(j);
                    if(c != null && !c.unlocked()){
                        c.unlock();
                        unlockedCount++;
                    }
                }
            }
            if(!silent){
                toast("科技树与全部内容已解锁（本次新增 " + unlockedCount + " 项）");
            }
        }catch(e){
            safeLogErr("unlockAllTechTree", e);
            if(!silent) toast("[scarlet]科技树解锁失败: " + e);
        }
    }

    // ==================== 2. 赛普罗全区占领（零损坏懒落盘机制） ====================
    var cachedSaveSlotCtor = null;
    function createVirtualSaveSlot(sector){
        try{
            if(cachedSaveSlotCtor == null){
                var cls = java.lang.Class.forName("mindustry.game.Saves$SaveSlot");
                var ctors = cls.getDeclaredConstructors();
                for(var i = 0; i < ctors.length; i++){
                    if(ctors[i].getParameterTypes().length === 2){
                        cachedSaveSlotCtor = ctors[i];
                        cachedSaveSlotCtor.setAccessible(true);
                        break;
                    }
                }
            }
            if(cachedSaveSlotCtor == null) return null;

            var file = Vars.control.saves.getSectorFile(sector);
            var slot = cachedSaveSlotCtor.newInstance(Vars.control.saves, file);

            // 必须初始化非空 SaveMeta，避免 PlanetDialog.rebuildList / getPlayTime 空指针
            var rules = new Packages.mindustry.game.Rules();
            rules.sector = sector;
            var tags = new Packages.arc.struct.StringMap();
            tags.put("mods", "[]");
            slot.meta = new Packages.mindustry.io.SaveMeta(
                1,
                java.lang.System.currentTimeMillis(),
                0,
                Packages.mindustry.core.Version.build,
                sector.name(),
                1,
                rules,
                tags
            );
            return slot;
        }catch(e){
            safeLogErr("createVirtualSaveSlot", e);
            return null;
        }
    }

    function captureAllSerpuloSectors(silent, forceAll){
        try{
            var planet = Planets.serpulo;
            if(planet == null || planet.sectors == null) return;
            var capturedNow = 0;
            var changedCount = 0;
            var total = planet.sectors.size;

            for(var i = 0; i < total; i++){
                var sec = planet.sectors.get(i);
                if(sec == null) continue;
                if(enemyTestOverrideIds[sec.id]) continue;

                var dirty = !!forceAll;

                if(sec.preset != null && !sec.preset.unlocked()){
                    sec.preset.unlock();
                }

                var hasRealFile = (sec.save != null && sec.save.file != null && sec.save.file.exists());
                if(!hasRealFile){
                    if(sec.save == null){
                        var slot = createVirtualSaveSlot(sec);
                        if(slot != null){
                            sec.save = slot;
                            virtualCapturedIds[sec.id] = true;
                        }
                    }else{
                        virtualCapturedIds[sec.id] = true;
                    }
                    if(sec.info.bestCoreType == null || sec.info.bestCoreType == Blocks.air){
                        sec.info.bestCoreType = Blocks.coreNucleus;
                        dirty = true;
                    }
                    if(sec.info.storageCapacity < 13000){
                        sec.info.storageCapacity = 13000;
                        dirty = true;
                    }
                }

                if(!sec.info.shown){
                    sec.info.shown = true;
                    dirty = true;
                }
                if(!sec.info.hasCore){
                    sec.info.hasCore = true;
                    dirty = true;
                }
                if(!sec.info.wasCaptured){
                    sec.info.wasCaptured = true;
                    dirty = true;
                }
                if(sec.info.waves){
                    sec.info.waves = false;
                    dirty = true;
                }
                if(sec.info.attack){
                    sec.info.attack = false;
                    dirty = true;
                }
                if(dirty){
                    sec.saveInfo();
                    changedCount++;
                }
                capturedNow++;
            }

            serpuloAllCapturedSynced = true;

            if(changedCount > 0 && Vars.ui != null && Vars.ui.planet != null && Vars.ui.planet.isShown()){
                try{ Vars.ui.planet.selectSector(Vars.ui.planet.selected); }catch(ignore){}
            }

            if(!silent){
                toast("赛普罗全部 " + capturedNow + " 个区块已解锁并占领");
            }
        }catch(e){
            safeLogErr("captureAllSerpuloSectors", e);
            if(!silent) toast("[scarlet]赛普罗全区占领失败: " + e);
        }
    }

    function unlockAllErekirPresets(){
        try{
            var planet = Planets.erekir;
            if(planet == null || planet.sectors == null) return;
            var cnt = 0;
            for(var i = 0; i < planet.sectors.size; i++){
                var sec = planet.sectors.get(i);
                if(sec != null && sec.preset != null){
                    sec.preset.unlock();
                    sec.info.shown = true;
                    sec.saveInfo();
                    cnt++;
                }
            }
            toast("已解锁埃里克尔全部 " + cnt + " 个主线预设区块");
        }catch(e){
            safeLogErr("unlockAllErekirPresets", e);
            toast("[scarlet]埃里克尔解锁失败: " + e);
        }
    }

    /** 将指定区块恢复为无核敌占区，方便随时测试 v3.9 抢滩登陆与防空火力 */
    function markSectorAsEnemyForBeachheadTest(sec){
        if(sec == null){
            toast("[scarlet]未找到目标区块，请先在星图选中或进入某区块");
            return;
        }
        if(sec.isBeingPlayed()){
            toast("[scarlet]无法直接重置当前正在游玩的区块，请切换到邻区后在星图选中它操作");
            return;
        }
        try{
            enemyTestOverrideIds[sec.id] = true;
            delete virtualCapturedIds[sec.id];

            if(sec.save != null){
                try{
                    if(sec.save.file != null && sec.save.file.exists()){
                        sec.save.delete();
                    }
                }catch(ignore){}
                sec.save = null;
            }
            sec.info.hasCore = false;
            sec.info.wasCaptured = false;
            sec.info.waves = true;
            sec.info.attack = true;
            sec.info.items.clear();
            sec.saveInfo();

            try{
                Packages.mindustry.game.troops.SectorTroopAirliftManager.get().onSectorLost(sec);
            }catch(ignore){}

            if(Vars.ui != null && Vars.ui.planet != null && Vars.ui.planet.isShown()){
                try{ Vars.ui.planet.selectSector(Vars.ui.planet.selected); }catch(ignore){}
            }
            toast("区块「" + sec.name() + "」已重置为无核敌占区（可用于测试抢滩登陆/防空）");
        }catch(e){
            safeLogErr("markSectorAsEnemyForBeachheadTest", e);
            toast("[scarlet]重置敌占区失败: " + e);
        }
    }

    function captureCurrentSectorNow(){
        try{
            if(!Vars.state.isGame()){
                toast("[scarlet]请先进入一个区块");
                return;
            }
            // 清空敌方单位与敌方核心
            destroyAllEnemyUnits(true);
            destroyAllEnemyCores(true);

            Vars.state.rules.waves = false;
            Vars.state.rules.attackMode = false;

            if(Vars.state.isCampaign() && Vars.state.hasSector()){
                var sec = Vars.state.getSector();
                delete enemyTestOverrideIds[sec.id];
                delete virtualCapturedIds[sec.id];
                sec.info.waves = false;
                sec.info.attack = false;
                sec.info.hasCore = true;
                sec.info.wasCaptured = true;
                sec.saveInfo();
                Events.fire(new EventType.SectorCaptureEvent(sec, false));
                Vars.control.saves.saveSector(sec);
                toast("当前区块「" + sec.name() + "」已立即胜利占领并存盘");
            }else{
                toast("已清空敌方目标并关闭波次");
            }
        }catch(e){
            safeLogErr("captureCurrentSectorNow", e);
            toast("[scarlet]立即占领失败: " + e);
        }
    }

    /** 首次进入“虚拟占领”区块时的洁净生成与自动落盘逻辑 */
    function finalizeCleanCaptureOnWorldLoad(){
        try{
            if(pendingCleanCaptureSectorId < 0) return;
            if(!Vars.state.isCampaign() || !Vars.state.hasSector()) return;
            var sec = Vars.state.getSector();
            if(sec == null || sec.planet != Planets.serpulo || sec.id !== pendingCleanCaptureSectorId) return;

            pendingCleanCaptureSectorId = -1;
            delete virtualCapturedIds[sec.id];

            // 清除敌核与敌军，关闭波次与进攻模式
            destroyAllEnemyCores(true);
            destroyAllEnemyUnits(true);
            Vars.state.rules.waves = false;
            Vars.state.rules.attackMode = false;

            sec.info.waves = false;
            sec.info.attack = false;
            sec.info.hasCore = true;
            sec.info.wasCaptured = true;
            sec.saveInfo();

            Core.app.post(runSilent(function(){
                try{
                    if(Vars.state.isGame() && Vars.state.hasSector() && Vars.state.getSector() == sec){
                        Vars.control.saves.saveSector(sec);
                        toast("已为「" + sec.name() + "」生成洁净占领存档");
                    }
                }catch(err){
                    safeLogErr("finalizeCleanCapture.save", err);
                }
            }));
        }catch(e){
            safeLogErr("finalizeCleanCaptureOnWorldLoad", e);
        }
    }

    // ==================== 3. 全局游戏变速 ====================
    function applyTimeScale(scale){
        var clamped = Mathf.clamp(scale, 0.25, 16.0);
        saveFloat("timeScale", clamped);
        try{
            Time.setDeltaProvider(new Floatp({
                get: function(){
                    var result = Core.graphics.getDeltaTime() * 60.0;
                    if(java.lang.Float.isNaN(result) || java.lang.Float.isInfinite(result)){
                        result = 1.0;
                    }
                    var base = Mathf.clamp(result, 0.0001, Vars.maxDeltaClient);
                    return base * cfg.timeScale;
                }
            }));
        }catch(e){
            safeLogErr("applyTimeScale", e);
        }
    }

    // ==================== 4. 建造规则 / 无限电力 / 无敌 / 核心满仓 ====================
    function snapshotOriginalRules(){
        if(!Vars.state.isGame() || Vars.state.rules == null) return;
        origRulesSaved = true;
        origInfiniteResources = Vars.state.rules.infiniteResources;
        origBuildCostMult = Vars.state.rules.buildCostMultiplier;
        origInstantBuild = Vars.state.rules.instantBuild;
        origBuildSpeedMult = Vars.state.rules.buildSpeedMultiplier;
        origDisableUnitCap = Vars.state.rules.disableUnitCap;
    }

    function applyRulesLive(){
        try{
            Packages.mindustry.ui.dialogs.PlanetDialog.debugSelect = cfg.sandboxVisible;
        }catch(ignore){}

        if(!Vars.state.isGame() || Vars.state.rules == null) return;
        if(!origRulesSaved) snapshotOriginalRules();

        var r = Vars.state.rules;
        if(cfg.freeBuild){
            r.infiniteResources = true;
            r.buildCostMultiplier = 0.0;
        }else{
            r.infiniteResources = origInfiniteResources;
            r.buildCostMultiplier = origBuildCostMult;
        }

        if(cfg.instantBuild){
            r.instantBuild = true;
            r.buildSpeedMultiplier = 25.0;
        }else{
            r.instantBuild = origInstantBuild;
            r.buildSpeedMultiplier = origBuildSpeedMult;
        }

        if(cfg.unlimitedCap){
            r.disableUnitCap = true;
        }else{
            r.disableUnitCap = origDisableUnitCap;
        }
    }

    function refillCoreResources(silent){
        try{
            if(!Vars.state.isGame() || Vars.player == null) return;
            var team = Vars.player.team();
            var core = team.core();
            if(core == null){
                if(!silent) toast("[scarlet]当前区块无己方核心");
                return;
            }
            var planet = Vars.state.getPlanet();
            var items = Vars.content.items();
            var filled = 0;
            for(var i = 0; i < items.size; i++){
                var item = items.get(i);
                if(item == null || item.isHidden()) continue;
                if(planet != null && !item.isOnPlanet(planet)) continue;
                var cap = core.getMaximumAccepted(item);
                if(cap > 0){
                    core.items.set(item, cap);
                    filled++;
                }
            }
            if(!silent){
                toast("已补满核心全部 " + filled + " 种物资");
            }
        }catch(e){
            safeLogErr("refillCoreResources", e);
            if(!silent) toast("[scarlet]补满核心失败: " + e);
        }
    }

    function tickInfinitePower(){
        try{
            var team = Vars.player.team();
            if(team == null) return;
            var builds = team.data().buildings;
            if(builds == null) return;
            for(var i = 0; i < builds.size; i++){
                var b = builds.get(i);
                if(b != null && b.power != null){
                    b.power.status = 1.0;
                    if(b.power.graph != null){
                        var cap = b.power.graph.getTotalBatteryCapacity();
                        if(cap > 0){
                            b.power.graph.chargeBatteries(cap);
                        }
                    }
                }
            }
        }catch(ignore){}
    }

    function tickGodMode(){
        try{
            var team = Vars.player.team();
            if(team == null) return;
            // 己方建筑瞬间回满血
            var builds = team.data().buildings;
            if(builds != null){
                for(var i = 0; i < builds.size; i++){
                    var b = builds.get(i);
                    if(b != null && b.health < b.maxHealth){
                        b.health = b.maxHealth;
                    }
                }
            }
            // 己方单位瞬间回满血
            Groups.unit.each(cons(function(u){
                if(u != null && u.team == team && u.health < u.maxHealth){
                    u.health = u.maxHealth;
                }
            }));
        }catch(ignore){}
    }

    function destroyAllEnemyUnits(silent){
        try{
            if(!Vars.state.isGame()) return;
            var pTeam = Vars.player.team();
            var toKill = new Seq();
            Groups.unit.each(cons(function(u){
                if(u != null && u.team != pTeam){
                    toKill.add(u);
                }
            }));
            for(var i = 0; i < toKill.size; i++){
                toKill.get(i).kill();
            }
            if(!silent) toast("已清除场上 " + toKill.size + " 台敌方单位");
        }catch(e){
            safeLogErr("destroyAllEnemyUnits", e);
        }
    }

    function destroyAllEnemyCores(silent){
        try{
            if(!Vars.state.isGame()) return;
            var pTeam = Vars.player.team();
            var toKill = new Seq();
            var activeTeams = Vars.state.teams.present;
            for(var i = 0; i < activeTeams.size; i++){
                var td = activeTeams.get(i);
                if(td != null && td.team != pTeam && td.cores != null){
                    for(var j = 0; j < td.cores.size; j++){
                        toKill.add(td.cores.get(j));
                    }
                }
            }
            for(var k = 0; k < toKill.size; k++){
                toKill.get(k).kill();
            }
            if(!silent) toast("已摧毁场上 " + toKill.size + " 座敌方核心");
        }catch(e){
            safeLogErr("destroyAllEnemyCores", e);
        }
    }

    // ==================== 5. V3.9 跨区块调兵专属调试工具 ====================
    function readyAllTroopLaunchPads(){
        try{
            if(!Vars.state.isGame() || Vars.player == null){
                toast("[scarlet]请先进入一个区块");
                return;
            }
            var PadClass = Packages.mindustry.world.blocks.campaign.TroopLaunchPad;
            var team = Vars.player.team();
            var builds = team.data().buildings;
            var padCount = 0;

            var fallbackItems = [
                Items.silicon,
                Items.graphite,
                Items.titanium,
                Items.plastanium,
                Items.surgeAlloy,
                Items.phaseFabric
            ];

            for(var i = 0; i < builds.size; i++){
                var b = builds.get(i);
                if(b == null || !(b.block instanceof PadClass)) continue;

                // 1. 清零发射冷却并拉满蓄能
                var tier = b.padTier();
                b.cooldownTicks = 0.0;
                b.chargeTicks = tier.chargeSeconds * 60.0;

                // 2. 已锁线且已登舱（或特种固定消耗）时按精确需求补足，否则按发射台可接收材料预填 2000 份
                if(b.hasLockedRoute() && (b.boardedCp() > 0 || tier.fixedLaunchCost)){
                    var req = b.currentRequiredItems();
                    var it = req.entrySet().iterator();
                    while(it.hasNext()){
                        var entry = it.next();
                        var item = Vars.content.item(entry.getKey());
                        var need = entry.getValue().intValue();
                        if(item != null && need > 0){
                            var targetAmt = Math.max(need, b.items.get(item));
                            b.items.set(item, targetAmt);
                        }
                    }
                }else{
                    for(var k = 0; k < fallbackItems.length; k++){
                        var fItem = fallbackItems[k];
                        if(fItem != null && tier.acceptsItemName(fItem.name)){
                            b.items.set(fItem, Math.min(2000, b.getMaximumAccepted(fItem)));
                        }
                    }
                }
                padCount++;
            }

            if(padCount === 0){
                toast("[lightgray]当前区块未发现己方兵员发射台");
            }else{
                toast("已为 " + padCount + " 座兵员发射台补满供料、100% 蓄能并清零冷却");
            }
        }catch(e){
            safeLogErr("readyAllTroopLaunchPads", e);
            toast("[scarlet]发射台就绪操作失败: " + e);
        }
    }

    function instantArriveAllAirliftMissions(){
        try{
            var mgr = Packages.mindustry.game.troops.SectorTroopAirliftManager.get();
            var planet = (Vars.state.isCampaign() && Vars.state.hasSector())
                ? Vars.state.getSector().planet
                : Planets.serpulo;
            var active = mgr.getActiveMissions(planet);
            if(active == null || active.isEmpty()){
                toast("[lightgray]当前星球无在途跨区块调兵任务");
                return;
            }
            var initialCount = active.size();
            var maxSteps = 2000;
            var steps = 0;
            while(steps < maxSteps){
                var cur = mgr.getActiveMissions(planet);
                if(cur == null || cur.isEmpty()) break;
                // 按 1 秒粒度步进，保证防空扣血、60s 提示与落地入库全部按真实逻辑执行
                mgr.stepPlanet(planet, 1.0);
                steps++;
            }
            if(Vars.ui != null && Vars.ui.planet != null && Vars.ui.planet.isShown()){
                try{ Vars.ui.planet.selectSector(Vars.ui.planet.selected); }catch(ignore){}
            }
            toast("已令 " + initialCount + " 批在途调兵任务瞬间抵达（快进 " + steps + " 秒）");
        }catch(e){
            safeLogErr("instantArriveAllAirliftMissions", e);
            toast("[scarlet]调兵瞬间抵达失败: " + e);
        }
    }

    function spawnUnitsNearPlayer(unitType, count, asFormation){
        try{
            if(!Vars.state.isGame() || Vars.player == null){
                toast("[scarlet]请先进入一个区块");
                return;
            }
            if(unitType == null){
                toast("[scarlet]无效兵种");
                return;
            }
            var team = Vars.player.team();
            var px = Vars.player.x;
            var py = Vars.player.y;
            if(px <= 1 && py <= 1 && team.core() != null){
                px = team.core().x;
                py = team.core().y;
            }
            var spawned = new Seq();
            for(var i = 0; i < count; i++){
                var ang = (i * (360.0 / Math.max(1, count))) * Mathf.degreesToRadians;
                var rad = 28.0 + (i % 3) * 14.0;
                var sx = Mathf.clamp(px + Math.cos(ang) * rad, 24.0, Vars.world.unitWidth() - 24.0);
                var sy = Mathf.clamp(py + Math.sin(ang) * rad, 24.0, Vars.world.unitHeight() - 24.0);
                var u = unitType.create(team);
                u.set(sx, sy);
                u.add();
                Fx.spawn.at(sx, sy);
                spawned.add(u);
            }
            if(asFormation && spawned.size >= 2){
                try{
                    Packages.mindustry.ai.formation.FormationManager.get().createFormationFromUnits(team, spawned, false);
                    toast("已刷出 " + spawned.size + " 台 " + unitType.localizedName + " 并组成战术编队");
                    return;
                }catch(fe){
                    safeLogErr("createFormationFromUnits", fe);
                }
            }
            toast("已刷出 " + spawned.size + " 台 " + unitType.localizedName);
        }catch(e){
            safeLogErr("spawnUnitsNearPlayer", e);
            toast("[scarlet]刷兵失败: " + e);
        }
    }

    // ==================== 6. 开发者面板 UI 构建 ====================
    function addToggleRow(table, labelText, key, onChanged){
        var row = new Table();
        row.setBackground(Tex.button);
        row.left().margin(6);
        row.add(makeLabel(labelText, true)).growX().left().padRight(8);
        var toggleBtn = row.button(
            cfg[key] ? "[#84f491]已开启[]" : "[lightgray]已关闭[]",
            Styles.togglet,
            run(function(){
                var next = !cfg[key];
                saveBool(key, next);
                toggleBtn.setText(next ? "[#84f491]已开启[]" : "[lightgray]已关闭[]");
                toggleBtn.setChecked(next);
                if(onChanged) onChanged(next);
            })
        ).size(110, 42).get();
        toggleBtn.setChecked(!!cfg[key]);
        table.add(row).growX().padBottom(4).row();
    }

    function addActionButton(table, labelText, icon, colorTag, onClick){
        var title = (colorTag ? colorTag : "") + labelText;
        var cb = run(onClick);
        var cell = (icon != null)
            ? table.button(title, icon, Styles.defaultt, cb)
            : table.button(title, Styles.defaultt, cb);
        cell.growX().height(46).padBottom(5).row();
    }

    var dialogBodyRef = null;

    function rebuildDevDialogBody(){
        if(dialogBodyRef == null) return;
        try{
            var body = dialogBodyRef;
            body.clear();
            body.top().left().defaults().growX().left();

            if(currentTab === "build"){
                body.add(makeLabel("[accent]── 建造与科技作弊 ──", false)).padBottom(6).row();
                addToggleRow(body, "建造不消耗资源（免费建造）", "freeBuild", function(){
                    applyRulesLive();
                    toast(cfg.freeBuild ? "免费建造已开启" : "免费建造已关闭");
                });
                addToggleRow(body, "无限瞬建（瞬间完工 + 25× 建造速度）", "instantBuild", function(){
                    applyRulesLive();
                    toast(cfg.instantBuild ? "无限瞬建已开启" : "无限瞬建已关闭");
                });
                addToggleRow(body, "无视指挥点数 / 单位上限", "unlimitedCap", function(){
                    applyRulesLive();
                    toast(cfg.unlimitedCap ? "已关闭指挥点数/单位上限限制" : "已恢复正常指挥点数限制");
                });
                addToggleRow(body, "解锁星图调试选择（debugSelect）", "sandboxVisible", function(){
                    applyRulesLive();
                    toast(cfg.sandboxVisible ? "星图 debugSelect 已开启" : "星图 debugSelect 已关闭");
                });
                addToggleRow(body, "启动时自动解锁全科技树", "autoUnlockTech", function(on){
                    if(on) unlockAllTechTree(false);
                });
                addActionButton(body, "立即解锁全部科技树与内容", Icon.tree, "[accent]", function(){
                    unlockAllTechTree(false);
                });
            }else if(currentTab === "campaign"){
                body.add(makeLabel("[accent]── 战役星图与占领控制 ──", false)).padBottom(6).row();
                addToggleRow(body, "自动解锁并占领赛普罗全部区块", "autoCaptureSerpulo", function(on){
                    if(on){
                        serpuloAllCapturedSynced = false;
                        captureAllSerpuloSectors(false, false);
                    }
                });
                addActionButton(body, "立即全占领赛普罗全部区块", Icon.planet, "[#84f491]", function(){
                    serpuloAllCapturedSynced = false;
                    captureAllSerpuloSectors(false, true);
                });
                addActionButton(body, "立即赢得并占领当前所在区块", Icon.ok, "[#84f491]", function(){
                    captureCurrentSectorNow();
                });
                addActionButton(body, "将星图当前选中区块设为敌占区（测抢滩/防空）", Icon.warning, "[scarlet]", function(){
                    var target = (Vars.ui != null && Vars.ui.planet != null) ? Vars.ui.planet.selected : null;
                    if(target == null && Vars.state.isCampaign() && Vars.state.hasSector()){
                        var near = Vars.state.getSector().near();
                        if(near != null && near.size > 0){
                            target = near.first();
                        }
                    }
                    markSectorAsEnemyForBeachheadTest(target);
                });
                addActionButton(body, "清除敌占区测试排除并恢复赛普罗全占领", Icon.refresh, "[accent]", function(){
                    enemyTestOverrideIds = {};
                    serpuloAllCapturedSynced = false;
                    captureAllSerpuloSectors(false, true);
                });
                addActionButton(body, "解锁埃里克尔全部主线区块", Icon.planet, "[lightgray]", function(){
                    unlockAllErekirPresets();
                });
            }else if(currentTab === "airlift"){
                body.add(makeLabel("[accent]── 全局游戏加速倍率 ──", false)).padBottom(4).row();
                var scaleRow = new Table();
                scaleRow.setBackground(Tex.button);
                scaleRow.margin(6);
                var scales = [0.5, 1.0, 2.0, 4.0, 8.0];
                var scaleBtns = [];
                for(var i = 0; i < scales.length; i++){
                    (function(sc){
                        var active = Math.abs(cfg.timeScale - sc) < 0.05;
                        var sBtn = scaleRow.button((active ? "[accent]" : "") + sc + "x", Styles.togglet, run(function(){
                            applyTimeScale(sc);
                            toast("全局游戏倍率已切换为 " + sc + "x");
                            for(var k = 0; k < scaleBtns.length; k++){
                                var entry = scaleBtns[k];
                                var isOn = Math.abs(cfg.timeScale - entry.sc) < 0.05;
                                entry.btn.setText((isOn ? "[accent]" : "") + entry.sc + "x");
                                entry.btn.setChecked(isOn);
                            }
                        })).height(42).growX().pad(2).get();
                        sBtn.setChecked(active);
                        scaleBtns.push({sc: sc, btn: sBtn});
                    })(scales[i]);
                }
                body.add(scaleRow).growX().padBottom(8).row();

                body.add(makeLabel("[accent]── V3.9 跨区块调兵快捷调试 ──", false)).padBottom(4).row();
                addActionButton(body, "全部在途调兵瞬间抵达（保留真实防空结算）", Icon.upOpen, "[#84f491]", function(){
                    instantArriveAllAirliftMissions();
                });
                addActionButton(body, "本区全部兵员发射台：满供料 + 满蓄能 + 清冷却", Icon.power, "[accent]", function(){
                    readyAllTroopLaunchPads();
                });

                body.add(makeLabel("[accent]── T1–T5 单位与编队刷出（玩家位置） ──", false)).padTop(6).padBottom(4).row();
                var unitPresets = [
                    {tier: "T1(1点)", unit: UnitTypes.dagger, name: "尖刀"},
                    {tier: "T1空(1点)", unit: UnitTypes.flare, name: "星辉"},
                    {tier: "T2(2点)", unit: UnitTypes.mace, name: "战锤"},
                    {tier: "T2空(2点)", unit: UnitTypes.horizon, name: "天际"},
                    {tier: "T3(4点)", unit: UnitTypes.fortress, name: "堡垒"},
                    {tier: "T3空(4点)", unit: UnitTypes.zenith, name: "苍穹"},
                    {tier: "T4(10点)", unit: UnitTypes.scepter, name: "权杖"},
                    {tier: "T4空(10点)", unit: UnitTypes.antumbra, name: "死神"},
                    {tier: "T5(20点)", unit: UnitTypes.reign, name: "帝君"},
                    {tier: "T5爬(20点)", unit: UnitTypes.toxopid, name: "天蝎"},
                    {tier: "T5空(20点)", unit: UnitTypes.eclipse, name: "日蚀"}
                ];
                for(var u = 0; u < unitPresets.length; u++){
                    (function(item){
                        var row = new Table();
                        row.setBackground(Tex.button);
                        row.left().margin(5);
                        if(item.unit != null && item.unit.uiIcon != null){
                            row.add(new Image(item.unit.uiIcon)).size(26).padRight(6);
                        }
                        row.add(makeLabel(item.tier + " " + item.name, false)).growX().left();
                        row.button("刷1台", Styles.defaultt, run(function(){
                            spawnUnitsNearPlayer(item.unit, 1, false);
                        })).size(78, 40).padRight(4);
                        row.button("4台编队", Styles.defaultt, run(function(){
                            spawnUnitsNearPlayer(item.unit, 4, true);
                        })).size(92, 40);
                        body.add(row).growX().padBottom(4).row();
                    })(unitPresets[u]);
                }
            }else if(currentTab === "combat"){
                body.add(makeLabel("[accent]── 核心、电力与战斗辅助 ──", false)).padBottom(6).row();
                addActionButton(body, "核心全部资源一键满仓", Icon.box, "[accent]", function(){
                    refillCoreResources(false);
                });
                addToggleRow(body, "核心资源持续自动满仓", "autoRefillCore", function(on){
                    if(on) refillCoreResources(true);
                });
                addToggleRow(body, "无限电力模式（全建筑满电 + 电池满蓄）", "infinitePower", function(on){
                    toast(on ? "无限电力已开启" : "无限电力已关闭");
                });
                addToggleRow(body, "己方无敌模式（单位与建筑持续满血）", "godMode", function(on){
                    toast(on ? "己方无敌已开启" : "己方无敌已关闭");
                });
                addActionButton(body, "立即跳至下一波次", Icon.play, "[accent]", function(){
                    if(Vars.state.isGame()){
                        Vars.logic.skipWave();
                        toast("已跳过当前波次");
                    }
                });
                addActionButton(body, "一键清空场上所有敌方单位", Icon.trash, "[scarlet]", function(){
                    destroyAllEnemyUnits(false);
                });
                addActionButton(body, "一键摧毁场上所有敌方核心", Icon.warning, "[scarlet]", function(){
                    destroyAllEnemyCores(false);
                });
                addActionButton(body, "切换波次开关（暂停/恢复刷怪）", Icon.pause, "[lightgray]", function(){
                    if(Vars.state.isGame() && Vars.state.rules != null){
                        Vars.state.rules.waves = !Vars.state.rules.waves;
                        toast(Vars.state.rules.waves ? "波次刷怪已开启" : "波次刷怪已暂停");
                    }
                });
            }
        }catch(e){
            safeLogErr("rebuildDevDialogBody", e);
            toast("[scarlet]DEV 面板内容构建失败: " + e);
        }
    }

    function openDevDialog(){
        try{
            if(devDialog == null){
                var scl = Scl.scl(1.0);
                if(!scl || scl <= 0) scl = 1.0;
                var screenW = Core.graphics.getWidth() / scl;
                var panelW = Math.round(Math.min(480, Math.max(280, screenW - 28)));

                var dlg = new BaseDialog("[accent][DEV ONLY] 开发者测试面板[]", Styles.defaultDialog);
                dlg.addCloseButton();

                // 顶部页签栏（避免使用 table(fn) 与 cell.update(fn) 引发 Rhino 重载歧义崩溃）
                var tabBar = new Table();
                tabBar.defaults().height(44).growX().pad(2);
                var defs = [
                    {id: "build", label: "建造/科技"},
                    {id: "campaign", label: "战役/星图"},
                    {id: "airlift", label: "调兵/加速"},
                    {id: "combat", label: "基地/战斗"}
                ];
                for(var i = 0; i < defs.length; i++){
                    (function(d){
                        var tabBtn = tabBar.button(d.label, Styles.togglet, run(function(){
                            currentTab = d.id;
                            rebuildDevDialogBody();
                        })).get();
                        tabBtn.setChecked(currentTab === d.id);
                        tabBtn.update(runSilent(function(){
                            tabBtn.setChecked(currentTab === d.id);
                        }));
                    })(defs[i]);
                }
                dlg.cont.add(tabBar).width(panelW).padBottom(6).row();

                var bodyTable = new Table();
                var pane = new ScrollPane(bodyTable, Styles.defaultPane);
                pane.setFadeScrollBars(false);
                dlg.cont.add(pane).width(panelW).growY();

                dialogBodyRef = bodyTable;
                devDialog = dlg;
            }
            rebuildDevDialogBody();
            devDialog.show();
        }catch(e){
            safeLogErr("openDevDialog", e);
            toast("[scarlet]DEV 面板打开失败: " + e);
        }
    }

    function createFloatingDevOverlay(topPad){
        var overlay = new Table();
        overlay.setFillParent(true);
        overlay.top().right();
        overlay.touchable = Touchable.childrenOnly;

        var btn = overlay.button("[accent]DEV[]", Styles.defaultt, run(function(){
            openDevDialog();
        })).size(92, 46).padRight(10).padTop(topPad).get();

        overlay.visible = false;
        return {overlay: overlay, btn: btn};
    }

    function buildFloatingDevButton(){
        if(hudDevOverlay == null){
            var hudBuilt = createFloatingDevOverlay(164);
            hudDevOverlay = hudBuilt.overlay;
            hudDevBtn = hudBuilt.btn;
            if(Vars.ui != null && Vars.ui.hudGroup != null){
                Vars.ui.hudGroup.addChild(hudDevOverlay);
                hudDevOverlay.invalidateHierarchy();
            }
        }
        if(planetDevOverlay == null){
            var planetBuilt = createFloatingDevOverlay(76);
            planetDevOverlay = planetBuilt.overlay;
            planetDevBtn = planetBuilt.btn;
        }
    }

    function syncDevOverlays(){
        try{
            if(Vars.ui == null) return;
            if(hudDevOverlay == null || planetDevOverlay == null){
                buildFloatingDevButton();
            }

            var tag = Math.abs(cfg.timeScale - 1.0) > 0.05 ? ("DEV " + cfg.timeScale + "x") : "DEV";
            if(tag !== lastDevBtnTag){
                lastDevBtnTag = tag;
                var label = "[accent]" + tag + "[]";
                if(hudDevBtn != null) hudDevBtn.setText(label);
                if(planetDevBtn != null) planetDevBtn.setText(label);
            }

            var loadingShown = (Vars.ui.loadfrag != null && Vars.ui.loadfrag.shown());
            var devShown = (devDialog != null && devDialog.isShown());
            var planetShown = (Vars.ui.planet != null && Vars.ui.planet.isShown());
            var topDlg = Core.scene.getDialog();

            // 1. 战役星图界面（直接挂载到 PlanetDialog 内部，避免与星图 Dialog 层级或悬停判定冲突）
            if(planetDevOverlay != null){
                if(planetShown){
                    if(planetDevOverlay.parent != Vars.ui.planet){
                        Vars.ui.planet.addChild(planetDevOverlay);
                        planetDevOverlay.invalidateHierarchy();
                    }
                    var showPlanet = !devShown && !loadingShown && (topDlg == null || topDlg == Vars.ui.planet);
                    planetDevOverlay.visible = showPlanet;
                }else{
                    planetDevOverlay.visible = false;
                }
            }

            // 2. 战役区块内 HUD（仅在战役对局内显示，主界面完全隐藏）
            if(hudDevOverlay != null){
                if(Vars.ui.hudGroup != null && hudDevOverlay.parent != Vars.ui.hudGroup){
                    Vars.ui.hudGroup.addChild(hudDevOverlay);
                    hudDevOverlay.invalidateHierarchy();
                }
                var inCampaignSector = (Vars.state.isGame() && Vars.state.isCampaign() && !planetShown);
                var showHud = inCampaignSector && !devShown && !loadingShown && topDlg == null;
                hudDevOverlay.visible = showHud;
                if(showHud && Vars.ui.hudGroup != null){
                    var hudChildren = Vars.ui.hudGroup.getChildren();
                    if(hudChildren.size > 0 && hudChildren.peek() != hudDevOverlay){
                        hudDevOverlay.toFront();
                    }
                }
            }
        }catch(e){
            safeLogErr("syncDevOverlays", e);
        }
    }

    // ==================== 7. 事件生命周期绑定 ====================
    Events.on(EventType.ClientLoadEvent, cons(function(){
        try{
            buildFloatingDevButton();

            try{
                Packages.mindustry.ui.dialogs.PlanetDialog.debugSelect = cfg.sandboxVisible;
            }catch(ignore){}

            if(Math.abs(cfg.timeScale - 1.0) > 0.05){
                applyTimeScale(cfg.timeScale);
            }

            // 绑定星图显示/隐藏监听：仅在尚未同步时补齐占领；首次进入虚拟占领区块时移除空占位避免 @save.corrupted
            if(Vars.ui != null && Vars.ui.planet != null){
                Vars.ui.planet.shown(runSilent(function(){
                    if(cfg.autoCaptureSerpulo && !serpuloAllCapturedSynced){
                        captureAllSerpuloSectors(true, false);
                    }
                    Core.app.post(runSilent(syncDevOverlays));
                }));
                Vars.ui.planet.hidden(runSilent(function(){
                    try{
                        var sel = Vars.ui.planet.selected;
                        var isEntering = (Vars.ui.loadfrag != null && Vars.ui.loadfrag.shown());
                        if(isEntering && sel != null && sel.planet == Planets.serpulo){
                            var isVirtual = virtualCapturedIds[sel.id] || (sel.save != null && (sel.save.file == null || !sel.save.file.exists()));
                            if(isVirtual){
                                sel.save = null;
                                pendingCleanCaptureSectorId = sel.id;
                            }
                        }
                    }catch(err){
                        safeLogErr("planet.hidden", err);
                    }
                    Core.app.post(runSilent(syncDevOverlays));
                }));
            }

            // 延迟一帧自动执行科技全解锁与赛普罗全区占领
            Core.app.post(runSilent(function(){
                if(cfg.autoUnlockTech){
                    unlockAllTechTree(true);
                }
                if(cfg.autoCaptureSerpulo){
                    captureAllSerpuloSectors(true, false);
                }
                toast("开发者测试模组已就绪（进入战役星图或战役区块后，点击右上角「DEV」悬浮窗开启功能）");
            }));
        }catch(e){
            safeLogErr("ClientLoadEvent", e);
        }
    }));

    Events.on(EventType.WorldLoadEvent, cons(function(){
        origRulesSaved = false;
        snapshotOriginalRules();
        applyRulesLive();
        finalizeCleanCaptureOnWorldLoad();
        syncDevOverlays();
    }));

    Events.run(EventType.Trigger.update, runSilent(function(){
        // 每帧同步悬浮窗显示与挂载状态（即便处于暂停或星图界面，也绝不会因 visible=false 卡死）
        syncDevOverlays();

        if(!Vars.state.isGame() || Vars.state.isPaused()) return;
        applyRulesLive();
        if(cfg.infinitePower){
            tickInfinitePower();
        }
        if(cfg.godMode){
            tickGodMode();
        }
        if(cfg.autoRefillCore){
            refillTickCounter++;
            if(refillTickCounter >= 60){
                refillTickCounter = 0;
                refillCoreResources(true);
            }
        }
    }));
})();
