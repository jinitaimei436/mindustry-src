# AI 交接文档（Mindustry 魔改分支 v5.0 完整整合版）

> 本文档为截至 **`v5.0`** 的本仓库**唯一权威 AI 交接文档**（已替代并删除旧版 `AI交接文档_v4.6.md`）。新对话中的 AI 应先阅读仓库根目录的 `AGENTS.md` 与本文档，再按需打开具体源码响应用户需求。

---

## 1. 项目概况与工作区环境

- **项目性质**：Anuken/Mindustry 的大战略魔改分支，当前分支版本号为 **`v5.0`**（定义于 `core/src/mindustry/core/Version.java` 的 `forkVersion = "v5.0"`，主菜单显示为 `"jinitaimei " + forkVersion`）。
- **工作区限制（极重要）**：
  - 当前工作区为纯 Java 源码快照（仅包含 `core/src/`、`tests/src/` 与 `docs/`，`core/src` 约 885 个 `.java` 文件，`tests/src` 共 15 个单测文件），**没有 Gradle 构建配置、无美术资源、无 Arc/Mindustry/JUnit 依赖 JAR，也没有根目录 `VERSION` 文件（切勿创建）**。
  - **每次提交代码修改后，必须向用户明确标注“完整工程未编译验证”**；涉及纯 Java 算法模块可独立使用 `javac` + JVM 跑测，其余文件须依靠静态检查（括号配对、导入、符号、Android API 21 兼容）保证零语法与类型错误。
- **禁改范围**：除非用户明确要求，不要修改构建脚本（`build.gradle` 等）、`README.md`、美术/图集、`VERSION`，也不要改动 `_DEV_ONLY_DELETE_BEFORE_RELEASE/` 与 `DevToolsModBundler.java`（开发期保留，发布前由用户统一删除）。
- **历史参考资产**：`docs/archive/v3.2版本速率一览图表.md` 保留作早期数值倍率参考（部分参数已被后续版本微调，具体以源码为准）。

---

## 2. 下游 Android 编译硬性红线（写 Java 必看）

下游实际构建面向 Android 平台（**`minSdk = 21`**，未开启 core library desugaring）。编写任何 Java 代码必须严格遵守：

1. **禁止 Java 8 接口静态方法与 Java 9+ 集合工厂**：严禁使用 `Comparator.comparing*`、`Comparator.naturalOrder()`、`Comparator.reverseOrder()`、`List.of(...)`、`Map.of(...)`、`Set.of(...)`、`Map.entry(...)` 等（R8 后运行期会报 `NoClassDefFoundError: Comparator$-CC`）；排序请使用显式 lambda、匿名 `Comparator` 或手写排序。
2. **禁止 API 24+ 标准库方法**：严禁使用 `Math.floorMod`、`Map.getOrDefault`、`computeIfAbsent`、`putIfAbsent`、`removeIf`、`merge`、`Objects.requireNonNullElse`、`.stream()`。
3. **禁止对 `Table` 直接调用 `.pad(...)`**：Arc 中 `pad(...)` 定义在 `Cell` 上，`Table` 内边距请使用 `margin(...)`。
4. **`short` ID 装箱显式强转**：`Content.id`、`Block.id`、`Item.id` 为 `short`，放进 `Integer` 泛型容器前必须显式强转为 `(int)`。
5. **集合命名冲突处理**：在导入了 `arc.struct.*` 或 `mindustry.maps.*` 的文件中，使用 JDK 集合与 `Map.Entry` 必须写全限定名（如 `java.util.Map.Entry`、`java.util.ArrayList`）。
6. **编辑前先读磁盘**：用户可能在对话间隙手动调整源码，修改既有文件前务必先读取当前最新版本。

---

## 3. 已落地核心系统总览（v1.6 ~ v5.0）

| 版本 | 模块 | 核心源码路径 | 关键设计摘要 |
| :--- | :--- | :--- | :--- |
| **v1.6** | 慢战斗节奏平衡 | `content/CombatPaceBalancer.java`<br>`game/Rules.java` | 默认 `slowCombatPace = true`；规则层伤害 `0.70x`、造兵速度 `0.75x`（耗材 `1.0x`）、波次间隔 `1.80x`；内容层装填 `1.40x`、移速 `0.75x`、护甲 `0.70x`、修理/治疗约 `0.55x`、DoT `0.50x`；采矿与传送带保持 `1.0x` 原版节奏。 |
| **v2.0** | 多区块战役联机协同 | `game/coop/`（`MultiSectorCoordinator`、`CampaignPermissions`、`SectorOccupancy`、`CampaignChunkTransport`、`RemoteSectorBridge`、`ClientSectorMode`） | 支持多玩家分区块独立经营、房主权威权限与单持有者租约、分片 `.msav` 传输、跨区聊天、共享科技树与多人强制反暂停。 |
| **v2.1** | 持久战术编队 | `ai/formation/`（`FormationMath`、`FormationManager`、`TacticalFormation`） | 跨兵种同队按最慢存活成员移速巡航同步；超前平滑刹车；落后最高 `1.30x` 追赶。 |
| **v2.5** | 跨区块电网 | `world/blocks/power/SurgeSectorPowerHub.java`<br>`game/power/` | 4×4 巨浪区块电力枢纽，每区限 1 座，局部半径 20 格，跨区无限吞吐、零线损、共享电池池；星球地图“电力视野”连线。 |
| **v2.8** | 跨区块传送带 | `world/blocks/distribution/SectorConveyorPort.java`<br>`game/logistics/` | 初级 3×3（2/s、容 20、不耗电）与高级 4×4（4/s、容 40、起始耗电 240/s）；起始端每区合计限 4 座；相邻区块 1 对 1 FIFO 无损背压；星球地图“资源视野”管理。 |
| **v2.8.1** | 超速与发射台调优 | `OverdriveProjector.java`、`Blocks.java`、`StatusEffects.java` | 超速投影仪/穹顶与 `overdrive`/`overclock` 额外增益砍半；普通/高级发射台改为 `50 秒/次`。 |
| **v3.0 ~ v3.1** | 全球实时战略结算 | `game/Universe.java`<br>`game/strategy/`（`GlobalStrategyManager`、`CrossSectorExtension`、`StrategySimulationEngine`、`PlanetNetworkSolver` 等） | 彻底取消原版 2 分钟 `runTurn()` 资源结算，改为每 `1 秒` 全局实时结算，统一调度电网、传送带、调兵等跨区扩展。 |
| **v3.2** | 272 区块大后期优化 | 见第 4 节 | 跨区电网/传送带缓存与脏标记刷盘、战略模拟子步上限、后台每 10s 分批刷盘 30 脏区块、星球地图背面剔除与弧线降段。 |
| **v3.9 ~ v4.2** | 跨区空投调兵、新手教程开关、交战区重定义、建造边际递减 | 见第 5 节 | 三阶调兵发射台与可点击航线小三角自毁弹窗、首次战役教程开关与房主同步、核心+兵员全灭判定与交战区、全建筑建造/拆除平方根边际递减。 |
| **v4.5 ~ v4.6** | **赛普罗实验性战术敌方 AI（M1~M4 + 性能优化 + Dev 可视化）** | `ai/tactical/` 14 个核心类 + `core/World.java`、`CampaignRulesDialog.java`、`TacticalAIDebugFragment.java`、`ConstructBlock.java` | 四层零 GC 战术 AI 架构、数字区块进入卡顿修复、星球难度界面条件展开战术提示、Dev 可视化与同帧建造配置防覆写。 |
| **v5.0** | **紫/绿/青三项独立三档性能优化体系** | `graphics/RenderOptimizationPolicy.java` + `RenderOptimizer.java`<br>`core/LogicOptimizationPolicy.java` + `LogicOptimizer.java`<br>`core/StateOptimizationPolicy.java` + `StateOptimizer.java` | 见第 7 节：图形设置新增「渲染优化模式」（默认普通），游戏设置独立新增「逻辑优化模式」（默认关闭）与「状态优化模式」（默认关闭），后两者联机按全房间最高档自动仲裁同步（兼容多区块独立客机）并在设置项下方实时标注房间全局档位；严格保留 1 秒实时全球物资同步与宏观 AI 原版频率。 |

---

## 4. v3.2 性能优化与刻意保留的兼容性约束

### 已落盘优化
1. **跨区电网**（`SectorPowerGridMath`、`SectorPowerGridManager`）：版本号驱动的 `componentCache`/`aggregateCache`、脏标记 + `saveIfDirty(boolean)`。
2. **跨区传送带**（`SectorConveyorMath`、`SectorConveyorManager`、`CrossSectorConveyorExtension`）：按区块分桶 `portsBySector`、`O(1)` `hasAnyPort`、低开销 `uiRevision` 与脏刷盘。
3. **战略引擎与求解器**（`StrategySimulationEngine`、`PlanetNetworkSolver`）：实时步进上限 `4`（最小子步 `0.25f`）、离线追赶上限 `64`、复用临时集合。
4. **后台分批刷盘**（`GlobalStrategyManager`、`Universe`）：`dirtySectors` FIFO 队列每 `10s` 刷盘 `30` 个脏区块，`SaveWriteEvent`/`DisposeEvent` 全量刷盘。
5. **星球渲染裁剪**（`PlanetDialog`）：`tmpCamDir` 半球背面剔除与高密度弧线降段（14 段）。

### 刻意暂缓未改（为保障存档兼容，请勿擅自修改）
1. `SectorStrategyProfile` 的 JSON 序列化结构；
2. 将 `lastSyncedStorage` 替换为定长 `int[]`；
3. `ExportStat` 低速率阈值过滤。

---

## 5. v3.9 ~ v4.2 核心系统摘要

- **跨区块空投调兵与调兵视野**（`game/troops/TroopAirliftMath.java`、`SectorTroopAirliftManager.java`、`TroopLaunchPad.java`、`PlanetDialog.java`）：
  - 多核心累加指挥点数（无递减）、三阶调兵发射台、安全/快速 BFS 航道、沿途防空判定、双向超上限淘汰。
  - **点击在途动态小三角为唯一入口**打开 `showInFlightMissionDialog(...)` 查看编队详情与二次确认「自毁编队」（已移除区块驻军详情中重复的在途列表）。
- **新手教程开关与房主联机同步**（`PlanetDialog.java`、`HintsFragment.java`、`Control.java`、`MultiSectorCoordinator.java`）：首次进入战役选择是否显示教程，联机由房主端权威同步。
- **交战区重定义**（`SectorTroopAirliftManager.hasLivingTroops(Team)`、`Logic.java`、`Sector.java`、`HudFragment.java`、`PlanetDialog.java`）：己方核心与己方兵员全灭才算丢失，敌方核心与敌方兵员全灭才算攻占，否则维持“交战区”。
- **全建筑建造/拆除平方根边际递减**（`ConstructBlock.java`、`BuilderComp.java`）：
  - `S <= 1.0` 时 `S_eff = S`；`S > 1.0` 时 `S_eff = 1.0 + 0.6 * sqrt(S - 1.0)`；单帧 subTick 分桶累加消除进场顺序与低帧率依赖，不改动序列化格式；核心与核心基座屏蔽 `timeScale` 超速；无限资源模式保留瞬时建造/拆除；v4.6 加固同帧辅助建造机 `config == null` 不覆写已有非空 `lastConfig`/`pendingConfig`。

---

## 6. v4.5 ~ v4.6 核心系统：赛普罗实验性战术敌方 AI

### 6.1 开关与存档兼容
- **游戏规则开关**：`Rules.experimentalTacticalAi` 与 `CampaignRules.experimentalTacticalAI`（默认 `false`，在赛普罗星球难度界面 `CampaignRulesDialog` 勾选开启，开启时互斥关闭 RTS AI）。仅作用于非玩家敌方 AI 阵营，玩家单位与非白名单特殊单位完全不受影响。
- **敌方变换战术提示开关**：`Rules.enemyTacticalShiftNotice` 与 `CampaignRules.enemyTacticalShiftNotice`（默认 `false`），位于赛普罗星球难度界面“实验性AI”正下方，**仅勾选“实验性AI”时通过 `collapser` 展开显示**；开启后敌方指挥官切换全局学说时在 HUD 顶部弹出 **`敌方似乎制订了新战术，请保持警惕`**（最短 6 秒防抖）。
- **Dev 可视化开关**：`SettingsMenuDialog.dev` 的 **「可视化敌方实验性ai逻辑」**（配置键 `TacticalAIControllerHub.SETTING_DEBUG_VISUALIZE = "enemyaitacticdebug"`，默认 `false`），关闭时零渲染开销。
- **零存档污染**：`TacticalUnitAI.keepState()` 固定返回 `false`，并包装原版控制器作为未入队回退。

### 6.2 文件清单（`core/src/mindustry/ai/tactical/` 共 14 个类）
`TacticalDomain`、`TacticalFieldGrid`、`TacticalWorldScanner`、`TacticalPathSolver`、`TacticalAIControllerHub`、`TacticalUnitProfile`、`TacticalStrategyPolicy`、`EnemySquad`、`EnemyTheaterCommander`、`TacticalMicroPolicy`、`TacticalFocusFireSelector`、`TacticalUnitAI`、`TacticalDoctrinePolicy`、`TacticalAIDebugRenderer`（配套 `ui/fragments/TacticalAIDebugFragment.java`）。

---

## 7. v5.0 核心系统：紫 / 绿 / 青三项独立三档性能优化

三套优化均遵循「关闭（原版）/ 普通（无感或保真）/ 激进（低端机）」三档设计，策略纯 Java 与引擎运行时分离，且所有新增代码严格遵守 Android `minSdk = 21` 约束：

1. **紫条（渲染优化 · `render`）**：
   - **配置键**：`RenderOptimizer.SETTING_MODE = "renderoptmode"`（位于设置 → 图形，默认 `1 = 普通（保真）`，客户端本地独立生效）。
   - **核心类**：`graphics/RenderOptimizationPolicy.java`、`graphics/RenderOptimizer.java`。
   - **机制**：空闲护盾/建造光束 FBO 跳过、视口光源裁剪与分级预算、`BlockRenderer` 脏区块每帧上限与静态失效节流、局部火花粒子空间去重与分级 LOD（激进档在高密度拉远镜头下简化传送带物品/动画、电网激光、裂纹与多层绘制）。
2. **绿条（建筑逻辑优化 · `buildingUpdate`）**：
   - **配置键**：`LogicOptimizer.SETTING_MODE = "logicoptmode"`（位于设置 → 游戏，默认 `0 = 关闭（原版）`）。
   - **核心类**：`core/LogicOptimizationPolicy.java`、`core/LogicOptimizer.java`。
   - **机制**：彻底堵死传送带/满压管道的退避与 4 方向实时事件唤醒（含 `Conduit.read()` 读档兜底）、满载工厂/钻头出料退避、零 GC 16×16 粗空间存在网格（`CoarsePresenceGrid`，遍历 `state.teams.present` 覆盖无核心敌方阵营并支持双缓冲写穿与 `BlockIndexer` swap-remove 补标）对炮塔索敌与修复器无目标短路；激进档拉长普通空闲炮塔索敌周期至 2x，**灭火液体炮塔与超速投影仪保持原速**。
3. **青条（状态与系统更新优化 · `stateUpdate`）**：
   - **配置键**：`StateOptimizer.SETTING_MODE = "stateoptmode"`（位于设置 → 游戏，默认 `0 = 关闭（原版）`）。
   - **核心类**：`core/StateOptimizationPolicy.java`、`core/StateOptimizer.java`。
   - **机制**：`Teams` 自动登记 `usedTeams` 紧凑遍历与敌军计数合并、`FogControl` 锁提升与已显建筑跳过（激进档微放宽迷雾刷新至 120ms / 12 分片）、`ControlPathfinder` 零 GC 过期清理与实例安全捕获、`Pathfinder` 请求流场跟踪与激进档 220ms 防抖、`GlobalStrategyManager` 内部无损加速（空区块跳过冗余清理 + `buildingTypes` 直查降落台，**严格保留 1 秒实时全球物资同步与跨区传送带**）、`BaseBuilderAI`/`RtsAI` 保持原版频率仅做错峰与深拷贝非池化旋转蓝图缓存、以及建筑粗网格 4/8 帧双缓冲分片刷新。
4. **联机仲裁与 UI 标注**：
   - 绿条与青条使用可靠自定义包（`mindustry_logicopt_*` / `mindustry_stateopt_*`）按「房主与所有已连接客机中的最高档」统一仲裁，兼容多区块独立模拟客机（`net.isConnectedClient()`）且在联机切图/换区触发 `ResetEvent` 时保留房间同步状态。
   - `SettingsMenuDialog` 中 `MultiplayerOptSliderSetting` 在联机状态下自动于「逻辑优化模式」与「状态优化模式」滑块下方展开实时状态行，标注「当前房间全局档位」。

---

## 8. 单元测试清单（`tests/src/test/java/`，共 15 个）

本地 Gradle 环境可执行 `./gradlew core:compileJava tests:test` 运行（注：`tests:test` 历史上有少量上游/环境无关旧用例失败属已知情况，请重点关注以下 15 个本分支单测）：
1. `mindustry/ai/formation/TacticalFormationTests.java`（含 `Version.forkVersion == "v5.0"` 断言）
2. `mindustry/ai/tactical/TacticalAIM1Tests.java`
3. `mindustry/ai/tactical/TacticalAIM2Tests.java`
4. `mindustry/ai/tactical/TacticalAIM3Tests.java`
5. `mindustry/ai/tactical/TacticalAIM4Tests.java`
6. `mindustry/content/CombatPaceBalancerTests.java`
7. `mindustry/core/LogicOptimizationPolicyTests.java`（纯 Java，绿条策略、粗网格双缓冲写穿与联机仲裁）
8. `mindustry/core/StateOptimizationPolicyTests.java`（纯 Java，青条三档参数、活跃阵营紧凑集合、错峰与联机仲裁）
9. `mindustry/game/coop/MultiSectorCoopTests.java`（含 `"v5.0"` 断言）
10. `mindustry/game/logistics/SectorConveyorTests.java`（含 `"v5.0"` 断言）
11. `mindustry/game/power/SectorPowerGridTests.java`（含 `"v5.0"` 断言）
12. `mindustry/game/strategy/RealTimeSettlementTests.java`（含 `"v5.0"` 断言）
13. `mindustry/game/troops/TroopAirliftTests.java`（含 `"v5.0"` 断言）
14. `mindustry/graphics/RenderOptimizationPolicyTests.java`（纯 Java，紫条三档、光源裁剪与粒子去重）
15. `mindustry/world/blocks/ConstructBlockDiminishingReturnsTests.java`

---

## 9. 用户协作习惯与待办事项

1. **UI 极简与“单一入口”原则**：同一功能绝不在多个弹窗重复放入口，保持界面克制清晰。
2. **先方案后动工**：大型功能或架构改动先沟通方案、权衡与影响面，确认后再落地。
3. **版本号管理**：当前统一为 **`v5.0`**；未经用户明确要求不要擅自更改 `Version.forkVersion`，升级时需同步 `Version.java` 与上述 6 个单测的版本断言。
4. **待用户本地验证项**：v5.0 全部改动已完成源码落地与纯 Java 单元测试验证，但**完整工程尚未在真实 Gradle 与 Android/桌面客户端中编译和实机游玩验证**；后续若用户反馈编译报错、联机同步或实战手感微调，请直接定位对应分层文件精准修改。
