# AI 交接文档（Mindustry 魔改分支 v5.1 · 精准减负与热点攻坚版）

> 本文档为当前仓库**唯一权威 AI 交接文档**（已替代并删除旧版 `AI交接文档_v5.0_多核任务交接版.md`）。  
> **接手 AI 必读顺序**：先读根目录 `AGENTS.md` → 再读本文档 → 只打开与当前任务相关的源文件（严禁整份打开大文件清单中的文件）。

---

## 1. v5.1 核心变更总览（已完成并交下游编译验证）

`v5.1` 基于真机 14,827 建筑极限基地实测数据（剔除 DEV 调试模组后原版 47.9 ms/帧，而旧版全开多核反而倒扣至 54.8~59.5 ms/帧），分四个阶段完成了**负收益清理 + 真实热点攻坚**，且每阶段均已完成独立 Bug 检测与修复：

### 阶段一 · 负收益清理与设置/监控瘦身
- **移除负收益多核模块**：彻底下线每帧全量世界快照与高同步开销多核模块（`ParallelWorldSnapshot`、`ParallelTargetSolver`、`ParallelBlockCullPlanner`、`ParallelDrawCuller`、`ParallelLightBatchCore`、`TeamTreeParallelPlanner`、`ThreadScratch`），还原 `Teams`、`BlockRenderer`、`LightRenderer`、`Renderer` 等模块为简洁低开销路径。
- **保留极简后台异步底座**：`core/src/mindustry/core/parallel/` 仅保留 3 个核心类（`ParallelConfigPolicy`、`ParallelExecutorEngine`、`ParallelFrameScheduler`），提供 0~2 线程、零每帧快照、带自动熔断保护的轻量后台执行池，仅透明服务于 **1 秒全球战略求解（`GlobalStrategyManager`）** 与 **实验性战术 AI（`TacticalAI`）**。
- **移除独立状态优化体系**：因非并行 `stateUpdate` 实测仅占 ~0.4 ms，删除 `StateOptimizationPolicy`、`StateOptimizer`、独立开关与联机同步包；仅保留零副作用微优化直接内化进主流程。
- **设置项精简为双轨**：
  - **图形设置 → 渲染优化模式（`renderoptmode`，默认 `1 = 普通（保真）`）**
  - **游戏设置 → 逻辑优化模式（`logicoptmode`，默认 `0 = 关闭（原版）`，联机维持最高档仲裁并显示房间当前档位）**
- **Dev 性能面板（`PerformanceFragment` + `PerfDetailProfiler`）**：
  - 概览行精简为 `Opt R:<档> L:<档> Async:<线程数>t`（删除已废弃的 `S:`、`P:`、`Snap:`）。
  - 保留 `stateUpdate`、`buildingUpdate Top6`、`render` 细分均值/120 帧峰值统计，并新增逻辑休眠统计与渲染减批统计。

### 阶段二 · 建筑更新默认零副作用算法修复（全档常开，含“关闭”档）
- **新增纯 Java 辅助类**：`world/blocks/BuildingHotspotHelper.java`（含独立单测 `BuildingHotspotHelperTests.java`）。
- **液体炮台（海啸等）灭火扫描重构**（`world/Tiles.java`、`entities/Fires.java`、`world/blocks/defense/turrets/LiquidTurret.java`）：全图零火时 `O(1)` 直接短路跳过 47×47 格查表；少量火焰时直接遍历活跃火焰集合而非全范围扫格。
- **传送桥/相位桥连接校验缓存**（`world/blocks/distribution/ItemBridge.java`）：基于世界建筑变更版本号缓存有效连接解析，避免数千座桥每帧重复查表校验。
- **卸载器快速短路**（`world/blocks/storage/Unloader.java`）：相邻容器数量 `<= 2` 或无有效搬运目标时跳过昂贵排序，源空/下游满时提前退出。
- **建筑基类与模块热路径瘦身**（`entities/comp/BuildingComp.java`、`world/modules/ItemModule.java`、`LiquidModule.java`、`world/consumers/Consume*Filter.java`）：为海量无消耗器纯物流/静态建筑跳过无效消耗与过滤分支。

### 阶段三 · 逻辑优化档确定性休眠与退避（`LogicOptimizationPolicy` + `LogicOptimizer`）
- **严格联机确定性**：全部退避均基于纯整数帧计数与确定性事件唤醒，联机按房主与全端最高档位仲裁生效，确保单人与联机 100% 同步。
- **覆盖高频建筑**：
  - `Unloader`（堵死/空载退避 + 收发变化即时唤醒）
  - `ItemBridge` / `BufferedItemBridge` / `LiquidBridge`（含无电相位桥退避、目标失效 O(1) 校验、新来向注册即时唤醒）
  - `MendProjector`（空闲且冷却稳态退避）
  - `Turret` / `LiquidTurret` / `ItemTurret` / `PayloadAmmoTurret`（空闲索敌退避，按 `targetSearchInterval` 限幅兼容改版快扫炮塔；入液/入载荷即时唤醒；灭火液体炮塔与超速投影仪不削弱核心响应）
- **监控统计**：`PerformanceFragment` 开启逻辑优化时在 `buildingUpdate Top6` 标题显示 `(休眠:X/Y%)`。

### 阶段四 · 渲染 `Draw.flush()` 分级批次攻坚（`RenderOptimizationPolicy` + `RenderOptimizer`）
- **普通档（拉近 100% 原版，拉远智能简化）**：
  - `ItemBridge` / `DirectionBridge` / `DirectionLiquidBridge`：拉远至中远景阈值下隐藏桥上动态箭头，并将桥连线简化为单段轻量化绘制（省去端帽与脉动变色），同时对视口外线段做 AABB 裁剪。
  - `PowerNode` / `BeamNode`：拉远省去激光两端端帽，将 3 图元激光折叠为 1 段连续直线（单条减少 66% 提交），并裁剪视口外线段；**保留 `useLod = false` 的巨型高压电塔（`surgeTower`）拉远可见性**。
  - `MendProjector` / `OverdriveProjector`：拉远省去脉冲线框，开启渲染优化时跳过 `heat <= 0.001f` 的零透明叠加层。
- **激进档（低端机 / 超大基地）**：
  - 提前触发全部缩放简化阈值；在远景或高密度场景（可见动态建筑 `>= 800`）下进一步隐藏远距桥段、普通电力激光、建筑状态指示点（`BlockRenderer.drawStatus`）与裂纹，并将非炮台的多图层建筑（`DrawMulti`）折叠为单 `fullIcon` 绘制，同时始终保留炮台炮管、弹幕、护盾与大型爆炸。
- **稳定性修复**：修复 `Renderer.takeMapScreenshot()` 设置 `Lod.disable = true` 后未及时刷新 `Lod.update()` 导致拉远截全图丢细节的问题；补齐所有简化线段的 `Lines.stroke(1f)` 复位；在 `PerformanceFragment` 显示 `(均/峰ms 减批:X)`。

---

## 2. 当前待办与后续建议

1. **v5.1 真机性能验收（最高优先级）**：
   - 在下游装包侧编译 APK 后，**禁用/卸载内嵌 DEV 调试模组**，在 14,827 建筑极限档上分别实测 `全关` / `普通` / `激进` 三组帧率与 Dev 性能面板的 `buildingUpdate`、`render.flush`、`休眠`、`减批` 数据。
2. **可选小修（UI 文案同步）**：
   - `SettingsMenuDialog.java` 中“渲染优化模式”和“逻辑优化模式”的滑块说明文案仍为旧版描述（功能本身已全部按 v5.1 生效），如需让设置页文字与 v5.1 新机制完全一致，可按需更新这两段描述字符串。
3. **历史规划目录提醒**：
   - `core/src/multicore_plan/` 为 v5.0 时代遗留的多核规划文档（顶部已标注 v5.1 实测负收益并下线），**仅供历史参考，切勿再按其中方案重新引入每帧世界快照或多核剔除/预索敌**。
4. **发布前清理提醒**：
   - `mod/DevToolsModBundler.java`（含 `Mods.load()` 内 `[DEV_ONLY]` 调用）与根目录 `_DEV_ONLY_DELETE_BEFORE_RELEASE/` 属于开发期调试工具，**开发期不要动，正式出包前由用户统一按文件头清单删除**（测试真机帧率时需在游戏内禁用该模组，以免干扰测速）。

---

## 3. 项目概况与工作区环境

- **项目性质**：Anuken/Mindustry 的大战略魔改分支，当前代码版本号为 **`v5.1`**（定义于 `core/src/mindustry/core/Version.java` 的 `forkVersion = "v5.1"`，主菜单显示为 `"jinitaimei " + forkVersion`；**未经用户明确要求，不要擅自改动 `Version.forkVersion`**）。
- **工作区限制（极重要）**：
  - 当前工作区为纯 Java 源码镜像（包含 `core/src/`、`tests/src/` 与 `docs/`，共约 907 个 `.java` 文件，其中 `tests/src` 含 20 个单测文件），**没有 Gradle 构建配置、无美术资源、无 Arc/Mindustry/JUnit 依赖 JAR，也没有根目录 `VERSION` 文件（切勿创建）**。
  - **每次提交代码修改后，必须向用户明确标注“完整工程需在装包侧 Gradle 编译与实机验证”**；所有纯 Java 策略/调度/算法类必须用独立 `javac` + JVM 运行器实测通过，其余引擎集成文件须重点核查新增类的 `import`（包括 `import static mindustry.Vars.*;` 与 `mindustry.core.World` 等）、括号配对、跨文件符号、`minSdk 21` 与无类型 `Seq.items[i]` 静态扫描。
- **禁改范围**：除非用户明确要求，绝不修改构建脚本（`build.gradle` 等）、`README.md`、美术/图集、`VERSION`，也不要改动 `_DEV_ONLY_DELETE_BEFORE_RELEASE/` 与 `DevToolsModBundler.java`。

---

## 4. 下游 Android / Arc 硬性红线（写 Java 必看，均踩过实坑）

下游实际构建面向 Android 平台（**`minSdk = 21`**，未开启 core library desugaring）。编写任何 Java 代码必须严格遵守：

1. **禁止对未传 `Class<T>` 构造的 Arc `Seq<T>` 直接访问 `.items[i]`**（真机进图闪退坑）：`new Seq<>()` / `new Seq<>(false)` 底层数组是 `Object[]`，写 `seq.items[i]` 会在运行期抛 `ClassCastException`。一律改用 `.get(i)`，除非明确看到是用 `new Seq<>(Foo.class)` 构造或原始类型 `IntSeq`/`LongSeq`/`FloatSeq`。
2. **禁止 API 24+ 并发、数学与集合 API**：**严禁使用 `CompletableFuture`**、`Math.floorMod`、`Float.isFinite`/`Double.isFinite`、`Map.getOrDefault`、`computeIfAbsent`、`putIfAbsent`、`removeIf`、`merge`、`Objects.requireNonNullElse`、`.stream()`。多线程仅可使用 `ThreadPoolExecutor`、`Executors`、`CountDownLatch`、`AtomicInteger`、`AtomicReference`、`volatile`、`synchronized`。
3. **禁止 Java 8 接口静态方法与 Java 9+ 集合工厂**：严禁 `Comparator.comparing*`、`Comparator.naturalOrder()`、`Comparator.reverseOrder()`、`List.of(...)`、`Map.of(...)`、`Set.of(...)`、`Map.entry(...)`（R8 后运行期报 `NoClassDefFoundError: Comparator$-CC`）。
4. **禁止在 `NetClient`/`NetServer` 构造函数中隐式读 `Vars.netClient`/`Vars.netServer`**：构造器执行时尚未赋值给 `Vars` 静态字段，注册自定义包处理器必须显式传入 `this`。
5. **禁止对 `Table` 直接调用 `.pad(...)`**：Arc 中 `pad(...)` 在 `Cell` 上，`Table` 内边距请使用 `margin(...)`。
6. **严查新增代码与删除 import 后的符号完整性**（v5.1 下游编译踩坑）：删除未用通配符 import（如 `mindustry.core.*`）时必须核查文件中是否残留 `World.toTile` 等同包引用；新增 `tilesize`/`world`/`state` 等全局常量使用时必须确认该文件已有 `import static mindustry.Vars.*;`。
7. **`short` ID 装箱显式强转**：`Content.id`、`Block.id`、`Item.id` 为 `short`，放进 `Integer` 容器前必须强转为 `(int)`。
8. **集合命名冲突处理**：导入了 `arc.struct.*` 或 `mindustry.maps.*` 的文件中，使用 JDK 集合与 `Map.Entry` 必须写全限定名（如 `java.util.Map.Entry`、`java.util.ArrayList`）。
9. **渲染状态复位纪律**：修改 `Lines.stroke(...)` 后必须显式复位 `Lines.stroke(1f);`（`Draw.reset()` 不重置线宽）。

---

## 5. 已落地核心系统总览（v1.6 ~ v5.1）

| 版本 | 模块 | 核心源码路径 | 关键设计摘要 |
| :--- | :--- | :--- | :--- |
| **v1.6** | 慢战斗节奏平衡 | `content/CombatPaceBalancer.java`<br>`game/Rules.java` | 默认 `slowCombatPace = true`；规则层伤害 `0.70x`、造兵速度 `0.75x`（耗材 `1.0x`）、波次间隔 `1.80x`；内容层装填 `1.40x`、移速 `0.75x`、护甲 `0.70x`、修理/治疗约 `0.55x`、DoT `0.50x`；采矿与传送带保持 `1.0x`。 |
| **v2.0** | 多区块战役联机协同 | `game/coop/`（`MultiSectorCoordinator`、`CampaignPermissions`、`SectorOccupancy`、`CampaignChunkTransport`、`RemoteSectorBridge`、`ClientSectorMode`） | 多玩家分区块独立经营、房主权威权限与单持有者租约、分片 `.msav` 传输、跨区聊天、共享科技树与多人强制反暂停。 |
| **v2.1** | 持久战术编队 | `ai/formation/`（`FormationMath`、`FormationManager`、`TacticalFormation`） | 跨兵种同队按最慢存活成员移速巡航同步；超前刹车、落后最高 `1.30x` 追赶。 |
| **v2.5** | 跨区块电网 | `world/blocks/power/SurgeSectorPowerHub.java`<br>`game/power/` | 4×4 巨浪区块电力枢纽，每区限 1 座，局部半径 20 格，跨区无限吞吐、零线损、共享电池池；星球地图“电力视野”连线。 |
| **v2.8** | 跨区块传送带 | `world/blocks/distribution/SectorConveyorPort.java`<br>`game/logistics/` | 初级 3×3（2/s、容 20、不耗电）与高级 4×4（4/s、容 40、起始耗电 240/s）；起始端每区限 4 座；相邻区块 1 对 1 FIFO 无损背压；星球地图“资源视野”管理。 |
| **v2.8.1** | 超速与发射台调优 | `OverdriveProjector.java`、`Blocks.java`、`StatusEffects.java` | 超速投影仪/穹顶与 `overdrive`/`overclock` 额外增益砍半；普通/高级发射台改为 `50 秒/次`。 |
| **v3.0 ~ v3.2** | 全球实时战略结算与 272 区后期优化 | `game/Universe.java`<br>`game/strategy/`（`GlobalStrategyManager`、`StrategySimulationEngine`、`PlanetNetworkSolver` 等） | 每 **1 秒** 全球实时结算（**跨区块传送带的根本，绝不可削弱或拉长周期**）；每 10 秒 FIFO 刷盘 30 脏区块；保留 `SectorStrategyProfile` JSON 结构、`lastSyncedStorage` 与 `ExportStat` 存档兼容。 |
| **v3.9 ~ v4.2** | 跨区空投调兵、新手教程开关、交战区重定义、建造边际递减 | `game/troops/`、`TroopLaunchPad.java`、`ConstructBlock.java`、`BuilderComp.java` | 三阶调兵发射台（点击在途小三角为唯一自毁入口）、首次战役教程开关、核心+兵员全灭才算攻占/丢失、全建筑建造/拆除平方根边际递减。 |
| **v4.5 ~ v4.6** | 赛普罗实验性战术敌方 AI | `ai/tactical/` 14 个类 + `TacticalAIDebugFragment.java` | 4×4 双缓冲感知场 + 分阵营粗网格 A* + 宏观指挥 + 单兵微操与 4 学说；由 `Rules.experimentalTacticalAi` 控制（默认关）；含条件展开战术提示与 Dev 可视化开关。 |
| **v5.0** | 三档单核性能优化基础框架 | `graphics/RenderOptimizationPolicy` + `RenderOptimizer`<br>`core/LogicOptimizationPolicy` + `LogicOptimizer` | 建立渲染与逻辑分级优化框架、粗空间存在网格 `CoarsePresenceGrid`、联机最高档仲裁与进图闪退/包注册时序修复。 |
| **v5.1** | 精准减负与两大真实热点攻坚 | `core/parallel/`（精简 3 类）<br>`world/blocks/BuildingHotspotHelper.java`<br>`core/PerfDetailProfiler.java` + `ui/fragments/PerformanceFragment.java`<br>桥/电力/投影仪/卸载器/海啸等核心建筑 | 彻底清理负收益多核快照与独立状态优化，设置精简为双轨（渲染+逻辑）；落地默认零副作用建筑算法修复、逻辑优化确定性退避休眠、以及面向 `Draw.flush()` 的普通/激进分级减批。 |

---

## 6. 现有单元测试清单（`tests/src/test/java/`，共 20 个）

本地 Gradle 环境可跑 `./gradlew core:compileJava tests:test`；在当前纯代码环境可随时用独立 `javac` + JVM 跑其中的纯 Java 单测（标 ★）：

1. `mindustry/ai/formation/TacticalFormationTests.java`（含 `v5.1` 断言）
2. `mindustry/ai/tactical/TacticalAIM1Tests.java`
3. `mindustry/ai/tactical/TacticalAIM2Tests.java` ★
4. `mindustry/ai/tactical/TacticalAIM3Tests.java` ★
5. `mindustry/ai/tactical/TacticalAIM4Tests.java` ★
6. `mindustry/content/CombatPaceBalancerTests.java`
7. `mindustry/core/LogicOptimizationPolicyTests.java` ★
8. `mindustry/core/PerfDetailProfilerTests.java` ★
9. `mindustry/core/parallel/ParallelConfigPolicyTests.java` ★
10. `mindustry/core/parallel/ParallelFrameSchedulerTests.java`
11. `mindustry/core/parallel/StrategyAsyncSolverTests.java`
12. `mindustry/core/parallel/TacticalAIAsyncTests.java`
13. `mindustry/game/coop/MultiSectorCoopTests.java`（含 `v5.1` 断言）
14. `mindustry/game/logistics/SectorConveyorTests.java`（含 `v5.1` 断言）
15. `mindustry/game/power/SectorPowerGridTests.java`（含 `v5.1` 断言）
16. `mindustry/game/strategy/RealTimeSettlementTests.java`（含 `v5.1` 断言）
17. `mindustry/game/troops/TroopAirliftTests.java`（含 `v5.1` 断言）
18. `mindustry/graphics/RenderOptimizationPolicyTests.java` ★
19. `mindustry/world/blocks/BuildingHotspotHelperTests.java` ★
20. `mindustry/world/blocks/ConstructBlockDiminishingReturnsTests.java`

---

## 7. 用户协作习惯提醒

1. **以真机实测数据驱动优化**：优先砍掉负收益/低收益复杂度，把改动集中在性能面板明确暴露的大头耗时上。
2. **UI 极简与单一入口**：不要在多个弹窗重复放同一功能入口，不留无实际收益的开关。
3. **分期实施 + 逐轮自检**：大任务按阶段推进，每阶段完成后做一轮专门的 Bug 检测与修复，再交给装包侧验证。
4. **绝对底线**：保护 **1 秒实时全球物资同步**、**原版宏观 AI 频率**、**联机同步**与**存档兼容**；不碰构建脚本、`README.md`、`_DEV_ONLY_DELETE_BEFORE_RELEASE/`、`VERSION`。
