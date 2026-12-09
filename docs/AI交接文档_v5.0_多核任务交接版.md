# AI 交接文档（Mindustry 魔改分支 v5.0 · 多核并行架构任务交接版）

> 本文档为当前仓库**唯一权威 AI 交接文档**（已替代并移除旧版 `AI交接文档_v5.0.md`）。  
> **接手 AI 必读顺序**：先读根目录 `AGENTS.md` → 再读本文档 → 随后直接进入 **`core/src/multicore_plan/README.md`** 按阶段执行多核并行重构大任务。

---

## 1. 当前核心待办大任务（下一任 AI 首要职责）

- **任务背景**：`v5.0` 已将紫（`render`）、绿（`buildingUpdate`）、青（`stateUpdate`）三项单核算法级优化基本做到上限，真机性能监视器实测最长的仍为紫/青/绿三条，且手机呈现**“1 核满载，其余 7 核与 GPU 闲置”**的典型单线程架构瓶颈。
- **规划总目录（已通过源码级可行性审计）**：**`core/src/multicore_plan/`**
  - `README.md` — 总览、4 项源码审计避坑结论、手机端 4~5 核异构流水线总图、里程碑与执行纪律
  - `01_核心调度框架与安全红线.md` — 专用有界帧工作池 `ParallelFrameScheduler`（严禁复用被 I/O 占用的 `Vars.mainExecutor`）、`ParallelConfigPolicy`、`ThreadScratch`、生命周期屏障与 8 条红线
  - `02_阶段一_青条全异步与绿条并发索敌.md` — **首个施工阶段**：`Teams` 并行建四叉树 + 粗网格/战术 AI/1 秒全球战略求解后台异步化 + 炮塔/修复器多核批量预索敌（`ParallelTargetSolver`）
  - `03_阶段二_紫条多核渲染准备与逻辑渲染重叠.md` — **第二施工阶段**：`Post-Logic Render-Overlap` 黄金窗口编排 + `BlockRenderer` 4 棵只读四叉树并行裁剪 + `Groups.draw` 并行视口预剔除 + `LightRenderer` 预计算（及可选并行排序 `SpriteBatch` 前置核验说明）
  - `04_阶段三_绿条进阶并行与远期双线程评估.md` — **第三施工阶段（按真机数据推进）**：`LogicBlock` 纯算术指令白名单沙盒并行、独立本地 `PowerGraph` 并行（避开跨区电力枢纽）、直连无分支传送带内部纯浮点段推进、以及远期 Stage 4 评估备忘
  - `05_联机确定性_测试矩阵与回滚方案.md` — 联机一致性规范、纯 Java 单测矩阵、真机 5 场景验收门禁、独立子模块开关与自动熔断回滚机制
- **执行纪律**：
  1. **严格分阶段交付**：先完成 **底座（01）+ 阶段一（02）** 并跑通全部纯 Java 单测 + 交由用户装包侧真机实测，确认零闪退、零不同步且青/绿条收益达标后，再推进阶段二（03），切勿跨阶段一次性改几十个文件。
  2. **开工前先核实两个底层细节**：① 检查 `HitboxComp.java` 的 `hitbox(Rect)` 是否触碰全局 `Tmp`（关系到模块 1.1 四叉树并行建树）；② 推进到模块 2.3/2.4 前核实 `EntityGroup.java` 只读下标接口及（如需并行排序）装包侧 Arc `SpriteBatch` 可见性。

---

## 2. 项目概况与工作区环境

- **项目性质**：Anuken/Mindustry 的大战略魔改分支，当前代码版本号为 **`v5.0`**（定义于 `core/src/mindustry/core/Version.java` 的 `forkVersion = "v5.0"`，主菜单显示为 `"jinitaimei " + forkVersion`；**未经用户明确要求，不要擅自改动 `Version.forkVersion`**）。
- **工作区限制（极重要）**：
  - 当前工作区为纯 Java 源码镜像（包含 `core/src/`、`tests/src/` 与 `docs/`，`core/src` 约 885 个 `.java` 文件 + `core/src/multicore_plan/` 规划目录，`tests/src` 共 15 个单测文件），**没有 Gradle 构建配置、无美术资源、无 Arc/Mindustry/JUnit 依赖 JAR，也没有根目录 `VERSION` 文件（切勿创建）**。
  - **每次提交代码修改后，必须向用户明确标注“完整工程需在装包侧 Gradle 编译与实机验证”**；所有纯 Java 策略/调度/算法类必须用独立 `javac` + JVM 运行器实测通过，其余引擎集成文件须做好括号、导入、符号、`minSdk 21` 与无类型 `Seq.items[i]` 静态扫描。
- **禁改范围**：除非用户明确要求，绝不修改构建脚本（`build.gradle` 等）、`README.md`、美术/图集、`VERSION`，也不要改动 `_DEV_ONLY_DELETE_BEFORE_RELEASE/` 与 `DevToolsModBundler.java`（开发期保留，发布前由用户统一删除）。

---

## 3. 下游 Android / Arc 硬性红线（写 Java 必看，已踩过真机闪退坑）

下游实际构建面向 Android 平台（**`minSdk = 21`**，未开启 core library desugaring）。编写任何 Java 代码必须严格遵守：

1. **禁止对未传 `Class<T>` 构造的 Arc `Seq<T>` 直接访问 `.items[i]`**（**v5.0 真机进图闪退踩坑！**）：`new Seq<>()` / `new Seq<>(false)` 底层数组是 `Object[]`，在 Java 中写 `seq.items[i]` 会编译为 `CHECKCAST [L...;`，进图运行期必抛 `ClassCastException`。一律改用 `.get(i)`，除非明确看到该 `Seq` 是用 `new Seq<>(Foo.class)` 构造的（或原始类型 `IntSeq`/`LongSeq`/`FloatSeq`）。
2. **禁止 API 24+ 并发与集合 API**：**严禁使用 `CompletableFuture`（API 24+）**、`Math.floorMod`、`Map.getOrDefault`、`computeIfAbsent`、`putIfAbsent`、`removeIf`、`merge`、`Objects.requireNonNullElse`、`.stream()`。多线程只能使用 API 1 起就内置的 `ThreadPoolExecutor`、`Executors`、`CountDownLatch`、`AtomicInteger`、`AtomicReference`、`volatile`、`synchronized`。
3. **禁止 Java 8 接口静态方法与 Java 9+ 集合工厂**：严禁使用 `Comparator.comparing*`、`Comparator.naturalOrder()`、`Comparator.reverseOrder()`、`List.of(...)`、`Map.of(...)`、`Set.of(...)`、`Map.entry(...)`（R8 后运行期报 `NoClassDefFoundError: Comparator$-CC`）。
4. **禁止在 `NetClient`/`NetServer` 构造函数中隐式读 `Vars.netClient`/`Vars.netServer`**（**v5.0 已踩坑修复！**）：构造器执行时尚未赋值给 `Vars` 静态字段，注册自定义包处理器必须显式传入 `this`。
5. **禁止对 `Table` 直接调用 `.pad(...)`**：Arc 中 `pad(...)` 定义在 `Cell` 上，`Table` 内边距请使用 `margin(...)`。
6. **`short` ID 装箱显式强转**：`Content.id`、`Block.id`、`Item.id` 为 `short`，放进 `Integer` 容器前必须强转为 `(int)`。
7. **集合命名冲突处理**：导入了 `arc.struct.*` 或 `mindustry.maps.*` 的文件中，使用 JDK 集合与 `Map.Entry` 必须写全限定名（如 `java.util.Map.Entry`、`java.util.ArrayList`）。
8. **编辑前先读磁盘**：用户可能在对话间隙手动调整源码，修改既有文件前务必先读取当前最新版本。

---

## 4. 已落地核心系统总览（v1.6 ~ v5.0）

| 版本 | 模块 | 核心源码路径 | 关键设计摘要 |
| :--- | :--- | :--- | :--- |
| **v1.6** | 慢战斗节奏平衡 | `content/CombatPaceBalancer.java`<br>`game/Rules.java` | 默认 `slowCombatPace = true`；规则层伤害 `0.70x`、造兵速度 `0.75x`（耗材 `1.0x`）、波次间隔 `1.80x`；内容层装填 `1.40x`、移速 `0.75x`、护甲 `0.70x`、修理/治疗约 `0.55x`、DoT `0.50x`；采矿与传送带保持 `1.0x`。 |
| **v2.0** | 多区块战役联机协同 | `game/coop/`（`MultiSectorCoordinator`、`CampaignPermissions`、`SectorOccupancy`、`CampaignChunkTransport`、`RemoteSectorBridge`、`ClientSectorMode`） | 多玩家分区块独立经营、房主权威权限与单持有者租约、分片 `.msav` 传输、跨区聊天、共享科技树与多人强制反暂停。 |
| **v2.1** | 持久战术编队 | `ai/formation/`（`FormationMath`、`FormationManager`、`TacticalFormation`） | 跨兵种同队按最慢存活成员移速巡航同步；超前刹车、落后最高 `1.30x` 追赶。 |
| **v2.5** | 跨区块电网 | `world/blocks/power/SurgeSectorPowerHub.java`<br>`game/power/` | 4×4 巨浪区块电力枢纽，每区限 1 座，局部半径 20 格，跨区无限吞吐、零线损、共享电池池；星球地图“电力视野”连线。**注意：多核改造 `PowerGraph` 时必须排除含该枢纽的跨区电网！** |
| **v2.8** | 跨区块传送带 | `world/blocks/distribution/SectorConveyorPort.java`<br>`game/logistics/` | 初级 3×3（2/s、容 20、不耗电）与高级 4×4（4/s、容 40、起始耗电 240/s）；起始端每区限 4 座；相邻区块 1 对 1 FIFO 无损背压；星球地图“资源视野”管理。 |
| **v2.8.1** | 超速与发射台调优 | `OverdriveProjector.java`、`Blocks.java`、`StatusEffects.java` | 超速投影仪/穹顶与 `overdrive`/`overclock` 额外增益砍半；普通/高级发射台改为 `50 秒/次`。 |
| **v3.0 ~ v3.2** | 全球实时战略结算与 272 区后期优化 | `game/Universe.java`<br>`game/strategy/`（`GlobalStrategyManager`、`StrategySimulationEngine`、`PlanetNetworkSolver` 等） | 每 **1 秒** 全球实时结算（**跨区块传送带的根本，绝不可削弱或拉长周期**）；每 10 秒 FIFO 刷盘 30 脏区块；保留 `SectorStrategyProfile` JSON 结构、`lastSyncedStorage` 与 `ExportStat` 存档兼容。 |
| **v3.9 ~ v4.2** | 跨区空投调兵、新手教程开关、交战区重定义、建造边际递减 | `game/troops/`、`TroopLaunchPad.java`、`ConstructBlock.java`、`BuilderComp.java` | 三阶调兵发射台（点击在途小三角为唯一自毁入口）、首次战役教程开关、核心+兵员全灭才算攻占/丢失、全建筑建造/拆除平方根边际递减。 |
| **v4.5 ~ v4.6** | 赛普罗实验性战术敌方 AI | `ai/tactical/` 14 个类 + `TacticalAIDebugFragment.java` | 4×4 双缓冲感知场 + 分阵营粗网格 A* + 宏观指挥 + 单兵微操与 4 学说；由 `Rules.experimentalTacticalAi` 控制（默认关）；含条件展开战术提示与 Dev 可视化开关。 |
| **v5.0** | 紫/绿/青三项独立三档单核性能优化 + 进图闪退热修复 | `graphics/RenderOptimizationPolicy` + `RenderOptimizer`<br>`core/LogicOptimizationPolicy` + `LogicOptimizer`<br>`core/StateOptimizationPolicy` + `StateOptimizer` | 见第 5 节：三档独立开关、联机最高档仲裁与“当前房间全局档位”实时标注；**最新已修复全部 5 文件 11 处无类型 `Seq.items[i]` 进图闪退，以及 `NetClient(this)`/`NetServer(this)` 构造器包注册时序 bug**。 |

---

## 5. v5.0 单核优化与最近一次热修复摘要（供多核集成衔接）

1. **紫条（`renderoptmode`，设置 → 图形，默认 `1 = 普通（保真）`）**：空闲护盾/建造光束 FBO 跳过、视口光源裁剪与分级预算、`BlockRenderer` 脏区块每帧上限与静态失效节流、局部火花粒子空间去重与激进档分级 LOD。
2. **绿条（`logicoptmode`，设置 → 游戏，默认 `0 = 关闭（原版）`）**：堵死传送带/满压导管退避与 4 向实时唤醒、满载工厂/钻头出料退避、零 GC 16×16 粗空间存在网格（`CoarsePresenceGrid`，遍历 `state.teams.present` 并支持双缓冲写穿与 `BlockIndexer` swap-remove 补标）短路空扫炮塔/修复器。
3. **青条（`stateoptmode`，设置 → 游戏，默认 `0 = 关闭（原版）`）**：`Teams` 紧凑 `usedTeams` 遍历与敌军计数合并、`FogControl` 锁提升与已显建筑跳过（激进档微放宽至 120ms/12 分片）、`ControlPathfinder` 零 GC 清理、`Pathfinder` 激进档 220ms 防抖、`GlobalStrategyManager` 无损内部加速（保 1 秒实时同步）、`BaseBuilderAI`/`RtsAI` 错峰与非池化深拷贝旋转蓝图缓存、建筑粗网格 4/8 帧分片刷新。
4. **近期关键修复（已落地代码，16/16 纯 Java 优化单测通过）**：
   - 修复 `LogicOptimizer.java`（5 处）、`Teams.java`（1 处）、`ControlPathfinder.java`（3 处）、`GlobalStrategyManager.java`（1 处）、`BaseBuilderAI.java`（1 处）对无类型 `Seq` 使用 `.items[i]` 导致的进图首帧 `ClassCastException` 闪退；
   - 修复 `NetClient` / `NetServer` 构造函数调用 `registerClientNet(this)` / `registerServerNet(this)` 时原先 `Vars.netClient`/`Vars.netServer` 仍为 `null` 导致联机同步包未注册的隐患。

---

## 6. 现有单元测试清单（`tests/src/test/java/`，共 15 个）

本地 Gradle 环境可跑 `./gradlew core:compileJava tests:test`；在当前纯代码环境可随时用独立 `javac` + JVM 跑其中的纯 Java 单测（标 ★）：
1. `mindustry/ai/formation/TacticalFormationTests.java`（含 `v5.0` 断言）
2. `mindustry/ai/tactical/TacticalAIM1Tests.java`
3. `mindustry/ai/tactical/TacticalAIM2Tests.java` ★
4. `mindustry/ai/tactical/TacticalAIM3Tests.java` ★
5. `mindustry/ai/tactical/TacticalAIM4Tests.java` ★
6. `mindustry/content/CombatPaceBalancerTests.java`
7. `mindustry/core/LogicOptimizationPolicyTests.java` ★
8. `mindustry/core/StateOptimizationPolicyTests.java` ★
9. `mindustry/game/coop/MultiSectorCoopTests.java`（含 `v5.0` 断言）
10. `mindustry/game/logistics/SectorConveyorTests.java`（含 `v5.0` 断言）
11. `mindustry/game/power/SectorPowerGridTests.java`（含 `v5.0` 断言）
12. `mindustry/game/strategy/RealTimeSettlementTests.java`（含 `v5.0` 断言）
13. `mindustry/game/troops/TroopAirliftTests.java`（含 `v5.0` 断言）
14. `mindustry/graphics/RenderOptimizationPolicyTests.java` ★
15. `mindustry/world/blocks/ConstructBlockDiminishingReturnsTests.java`

---

## 7. 用户协作习惯提醒

1. **UI 极简与单一入口**：不要在多个弹窗重复放同一功能入口。
2. **重视真机实测与分期验收**：大工程按阶段推进，每阶段把改动范围、测试结果与需真机观察的色条讲清楚，避免一次改动过大导致定位困难。
3. **绝对底线**：保护 **1 秒实时全球物资同步**、**原版宏观 AI 频率**、**联机同步**与**存档兼容**；不碰构建脚本、`README.md`、`_DEV_ONLY_DELETE_BEFORE_RELEASE/`、`VERSION`。
