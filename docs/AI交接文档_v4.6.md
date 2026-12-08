# AI 交接文档（Mindustry 魔改分支 v4.6 完整整合版）

> 本文档为截至 **`v4.6`** 的本仓库**唯一权威 AI 交接文档**（已替代并删除旧版 `AI交接文档_v4.5.md`）。新对话中的 AI 应先阅读仓库根目录的 `AGENTS.md` 与本文档，再按需打开具体源码响应用户需求。

---

## 1. 项目概况与工作区环境

- **项目性质**：Anuken/Mindustry 的大战略魔改分支，当前分支版本号为 **`v4.6`**（定义于 `core/src/mindustry/core/Version.java` 的 `forkVersion = "v4.6"`，主菜单显示为 `"jinitaimei " + forkVersion`）。
- **工作区限制（极重要）**：
  - 当前工作区为纯 Java 源码快照（仅包含 `core/src/`、`tests/src/` 与 `docs/`，`core/src` 约 879 个 `.java` 文件，`tests/src` 共 12 个单测文件），**没有 Gradle 构建配置、无美术资源、无 Arc/Mindustry/JUnit 依赖 JAR，也没有根目录 `VERSION` 文件（切勿创建）**。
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

## 3. 已落地核心系统总览（v1.6 ~ v4.6）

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
| **v4.5** | **赛普罗实验性战术敌方 AI（M1~M4 + 10 项加固修复）** | `ai/tactical/` 13 个核心类 + 引擎钩子 | 四层零 GC 战术 AI 架构：双缓冲 4×4 战场感知、多阵营隔离分帧加权 A*、1Hz 战区司令部与多核攻防、3Hz 编队集火与 88% 风筝/2.5x 防 AOE 散阵、战局驱动 4 作战学说、防开关墙反制与待机线同秒总攻。 |
| **v4.6** | **实验性 AI 性能优化、数字区块载入卡顿修复、策略提示归位、Dev 可视化与建造配置防覆写** | `core/World.java`、`ai/tactical/*`、`ui/dialogs/CampaignRulesDialog.java`、`ui/fragments/TacticalAIDebugFragment.java`、`world/blocks/ConstructBlock.java` | 见第 6.4 节：消除实验性 AI 高频热点与数字区块进入 6~7 秒卡顿；将“敌方变换战术提示”迁至星球难度界面并仅开启实验性 AI 时显示；设置→Dev 新增精简“可视化敌方实验性ai逻辑”；加固多机建造同帧配置保留。 |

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
- **游戏规则开关**：`Rules.experimentalTacticalAi` 与 `CampaignRules.experimentalTacticalAI`（默认 `false`，在赛普罗星球难度界面 `CampaignRulesDialog` 勾选开启，开启时互斥关闭 RTS AI）。仅作用于非玩家敌方 AI 阵营，玩家单位与非白名单特殊单位（如逻辑控制、导弹、Boss 自定义控制器等）完全不受影响。
- **敌方变换战术提示开关（v4.6 归位）**：`Rules.enemyTacticalShiftNotice` 与 `CampaignRules.enemyTacticalShiftNotice`（默认 `false`），位于赛普罗星球难度界面“实验性AI”正下方，**仅勾选“实验性AI”时通过 `collapser` 展开显示**；开启后敌方指挥官切换全局学说时在 HUD 顶部弹出 **`敌方似乎制订了新战术，请保持警惕`**（最短 6 秒防抖）。
- **Dev 可视化开关（v4.6 新增）**：`SettingsMenuDialog.dev` 新增 **「可视化敌方实验性ai逻辑」**（配置键 `TacticalAIControllerHub.SETTING_DEBUG_VISUALIZE = "enemyaitacticdebug"`，默认 `false`），关闭时零渲染开销；开启后通过 `TacticalAIDebugRenderer` + `TacticalAIDebugFragment` 以精简样式绘制编队状态/路线/破墙点/集火目标/高危陷阱与左下角 3~4 行摘要。
- **零存档污染**：`TacticalUnitAI.keepState()` 固定返回 `false`，并包装原版控制器作为未入队回退，关闭开关或切换回旧版不会损坏 `.msav` 存档。

### 6.2 文件清单（14 个核心类 + 引擎接入点）

**`core/src/mindustry/ai/tactical/`（14 个类）**：
1. `TacticalDomain.java`：5 种通行域位掩码（`GROUND`、`LEGS`、`NAVAL`、`HOVER`、`AIR`）与 AOE 危险标志。
2. `TacticalFieldGrid.java`：4×4 格双缓冲战场感知网格（地面/对空火力场、移动敌军威胁、AOE 溅射区、己方防线权重、伤亡记忆与衰减、破墙代价、双向开关墙振荡检测 `recordBuildChurnEvent` + 几何口袋阵识别、防炮火安全待机点搜索 `findSafeStagingPoint`、活跃稀疏脏标志跳过空衰减遍历）。
3. `TacticalWorldScanner.java`：分帧零 GC 扫描器，带行列连通位掩码 + 37.5% 通行阈值防薄山脊漏穿；地形静态缓存仅在首帧或 `TileChangeEvent` 脏区域时重扫，大幅降低常规帧 CPU 占用。
4. `TacticalPathSolver.java`：粗网格加权 A* 寻路器（支持威胁权重、伤亡权重、破墙权重、诱饵规避权重与节点上限部分路径兜底），全局限制每帧最多求解 1 条请求。
5. `TacticalAIControllerHub.java`：单例总控枢纽，按敌方阵营维护独立 `TeamTacticalContext`，跨阵营轮询共享每帧 1 次 A* 预算，监听单位死亡/受伤/建拆/地形变化事件，提供只读调试查询接口与白名单包装入口。
6. `TacticalUnitProfile.java`：按 `UnitType` 静态缓存不可变兵种能力画像与特征（阶数/DPS/辅助标记），零热路径重复解析。
7. `TacticalStrategyPolicy.java`：纯 Java 宏观策略算法（地图强度、自适应编队规模与防龟缩计时、己方多核心重要度与换家判定、敌方多核心脆弱度评分、45% 撤退止损、无核心清剿跨城兵种匹配）。
8. `EnemySquad.java`：编队数据结构，维护聚合战力、最慢成员同步速度、6 状态机、共享集火目标槽、M4 协同状态、破墙锁定与 40% 重算迟滞、多核心不可达切换计数。
9. `EnemyTheaterCommander.java`：每阵营 `1 Hz` 战区司令部，负责多核心与工业缓存评估、编队征召与合流、6 状态任务分配、不可达核心轮换、战局驱动学说评估、以及声东击西与待机线同秒总攻编排。
10. `TacticalMicroPolicy.java`：纯 Java 微操策略（分兵种攻城集火顺位、140 单位近身自卫高额加权、远程 88% 射程风筝与 65% 后撤、AOE 区 `2.5x` 散阵、弹性同步行军调速）。
11. `TacticalFocusFireSelector.java`：约 `3 Hz` 编队共享 `Teamc` 集火筛选器，零 GC 复用草稿对象，支持破墙集火加权与辅助护航锚点选择。
12. `TacticalUnitAI.java`：Layer 4 单兵微操控制器，接入 M2 编队与 M3/M4 微操（含轻量 O(1) 侧移避障与受阻回退，替代每帧高频 `ControlPathfinder` 寻路开销）。
13. `TacticalDoctrinePolicy.java`：M4 不可预见性与人类化反制纯 Java 策略——4 大作战学说与 3 类死因战损法医驱动切换，含 `DOCTRINE_SHIFT_ALERT_ZH = "敌方似乎制订了新战术，请保持警惕"`。
14. `TacticalAIDebugRenderer.java`（v4.6 新增）：配合 `ui/fragments/TacticalAIDebugFragment.java`，按 Dev 开关在 `Layer.overlayUI` 与 HUD 左下角渲染精简 AI 逻辑视图。

### 6.3 v4.5 交付前 10 项审计加固
已完成绿系/Quad 辅助误判修复、待机线安全与 `FEINT_LEAD` 清理、破墙直推与城墙集火、多阵营寻路隔离、薄山脊行列连通防漏、守家出击半径放宽、不可达核心轮换、双向振荡开关墙检测、DPS 加权有效射程与近身自卫集火加权共 10 项加固。

### 6.4 v4.6 新增优化与功能汇总
1. **实验性 AI 帧率优化**：静态缓存 `UnitType` 画像与特征、地形格脏标记增量重扫、稀疏活跃衰减快路径、高频微操轻量 O(1) 避障与护航锚点节流、司令部工业扫描缓存，显著降低大军团帧耗时且保持原战术行为一致。
2. **数字区块进入卡顿（6~7 秒）修复**（`core/src/mindustry/core/World.java`）：`World.getDarkness` 改为懒加载按需计算并缓存，同时跳过 `setSectorRules` 在地图生成前的冗余全图扫描。
3. **「敌方变换战术提示」归位**：移出全局游戏设置，迁入赛普罗星球难度界面（仅开启实验性 AI 时可见），弹窗改为「敌方似乎制订了新战术，请保持警惕」。
4. **Dev 可视化调试**：设置 → Dev 新增「可视化敌方实验性ai逻辑」开关，精简呈现全局学说、切因、编队路线、破墙点、集火线与战损归因。
5. **建造配置防覆写加固**：`ConstructBlock` 同帧多机施工时保留非空 `config`，避免辅助建造机传入 `null` 覆盖玩家/蓝图配置。

---

## 7. 单元测试清单（`tests/src/test/java/`，共 12 个）

本地 Gradle 环境可执行 `./gradlew core:compileJava tests:test` 运行（注：`tests:test` 历史上有少量上游/环境无关旧用例失败属已知情况，请重点关注以下 12 个本分支单测）：
1. `mindustry/ai/formation/TacticalFormationTests.java`（含 `Version.forkVersion == "v4.6"` 断言）
2. `mindustry/ai/tactical/TacticalAIM1Tests.java`（感知网格、A* 避险与破墙、每帧 1 次节流、白名单包装）
3. `mindustry/ai/tactical/TacticalAIM2Tests.java`（自适应编队、多核守家/换家、45% 撤退、无核心清剿匹配）
4. `mindustry/ai/tactical/TacticalAIM3Tests.java`（空陆分角色攻城集火、近身敌军自卫集火、88% 风筝、2.5x AOE 散阵、弹性行军速度）
5. `mindustry/ai/tactical/TacticalAIM4Tests.java`（战局驱动学说切换、3 类死因法医、双向开关墙振荡检测、威胁感知安全待机点、重装破墙迟滞 vs 渗透绕道、递进同秒总攻安全锁）
6. `mindustry/content/CombatPaceBalancerTests.java`
7. `mindustry/game/coop/MultiSectorCoopTests.java`（含 `"v4.6"` 断言）
8. `mindustry/game/logistics/SectorConveyorTests.java`（含 `"v4.6"` 断言）
9. `mindustry/game/power/SectorPowerGridTests.java`（含 `"v4.6"` 断言）
10. `mindustry/game/strategy/RealTimeSettlementTests.java`（含 `"v4.6"` 断言）
11. `mindustry/game/troops/TroopAirliftTests.java`（含 `"v4.6"` 断言）
12. `mindustry/world/blocks/ConstructBlockDiminishingReturnsTests.java`（含公式精度、顺序无关与配置保留、全建筑/核心屏蔽、缺料退料防误判卡死、无限资源直通）

---

## 8. 用户协作习惯与待办事项

1. **UI 极简与“单一入口”原则**：同一功能绝不在多个弹窗重复放入口，保持界面克制清晰。
2. **先方案后动工**：大型功能或架构改动先沟通方案、权衡与影响面，确认后再落地。
3. **版本号管理**：当前统一为 **`v4.6`**；未经用户明确要求不要擅自更改 `Version.forkVersion`，升级时需同步 `Version.java` 与上述 6 个单测的版本断言。
4. **待用户本地验证项**：v4.6 全部改动已完成源码落地与静态/纯 Java 核心验证，但**完整工程尚未在真实 Gradle 与 Android/桌面客户端中编译和实机游玩验证**；后续若用户反馈编译报错、联机同步或实战手感微调，请直接定位对应分层文件精准修改。
