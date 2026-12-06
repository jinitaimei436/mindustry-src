# AI 交接文档（Mindustry 魔改分支 v4.1+ 完整整合版）

> 本文档已整合原 `AI交接文档_v3.2.md` 与后续截至 `v4.1+` 的全部改动，作为本仓库**唯一权威交接文档**，供新对话中的 AI 直接从仓库读取并快速接手。接手后请先通读本文档，再按需查阅对应源码，响应用户的新需求。

---

## 1. 项目概况与工作区环境

- **项目性质**：Anuken/Mindustry 的大战略魔改分支，当前分支版本号为 **`v4.1`**（定义于 `core/src/mindustry/core/Version.java` 的 `forkVersion = "v4.1"`，显示名为 `"jinitaimei " + forkVersion`）。
- **工作区限制（极重要）**：
  - 当前工作区为纯代码快照（仅包含 `core/src/`、`tests/` 及根目录文档），**没有 Gradle 构建配置与 Arc/Mindustry/JUnit 依赖 JAR**，因此无法在本环境中直接编译或运行 `./gradlew core:compileJava tests:test`。
  - **每次提交代码修改后，必须向用户明确标注“未编译验证”**，并严格依靠静态代码审读与脚本校验（括号配对、导入、符号、API 兼容性、数值验证）保证零语法/类型/导入错误。
- **禁改范围**：除非用户明确要求，不要修改 `.github/`、`android/`、`build.gradle`、`gradle/`、`public/`、`README.md` 或根目录 `VERSION`。不要重新创建已被用户删除的 `_DEV_ONLY_DELETE_BEFORE_RELEASE/` 内调试脚本。
- **配套文档资产**：根目录保留 **`v3.2版本速率一览图表.md`**（含 v1.6~v3.2 完整数值/倍率速查表），涉及数值查询或后续平衡调整可直接参考并按需同步更新。

---

## 2. 下游 Android 编译硬性红线（写 Java 必看）

用户的下游实际构建面向 Android 平台（**`minSdk = 21`**，**未开启 core library desugaring**）。编写任何 Java 代码必须严格遵守：

1. **禁止 Java 8 接口静态方法与 Java 9+ 集合工厂**：严禁使用 `Comparator.comparing*`、`Comparator.naturalOrder()`、`Comparator.reverseOrder()`、`List.of(...)`、`Map.of(...)`、`Set.of(...)`、`Map.entry(...)` 等方法；排序请使用显式匿名 `Comparator`、显式 lambda 或手写静态比较方法（例如 `(a, b) -> comparePorts(a, b)`）。
2. **禁止 API 24+ 标准库方法**：例如严禁使用 `Math.floorMod`、`Map.getOrDefault(...)`。
3. **禁止对 `Table` 直接调用 `.pad(...)`**：Arc 中 `pad(...)` 定义在 `Cell` 上，直接调用在 `Table` 实例上会导致编译失败。
4. **`short` ID 装箱显式强转**：Mindustry 中 `Content.id`、`Block.id`、`Item.id` 为 `short`，放进 `Integer` 泛型容器（如 `Map<Integer, ...>`、`Set<Integer>`）前必须显式强转为 `(int)`。
5. **集合命名冲突处理**：在导入了 `arc.struct.*` 的文件（尤其是 `PlanetDialog.java`）中，使用 JDK 集合时必须写全限定名（`java.util.Map`、`java.util.List`、`java.util.ArrayList`、`java.util.LinkedHashMap`、`java.util.Collection` 等）。
6. **编辑前先读磁盘**：用户可能会在对话间隙手动微调代码（例如曾手动在 `SurgeSectorPowerHub.java` 添加 `import mindustry.type.*;`），改动既有文件前务必先读取当前最新版本。

---

## 3. 已落地核心系统总览（v1.6 ~ v4.1+）

| 版本 | 模块 | 核心源码路径 | 关键设计摘要 |
| :--- | :--- | :--- | :--- |
| **v1.6** | 慢战斗节奏平衡 | `core/src/mindustry/content/CombatPaceBalancer.java`<br>`core/src/mindustry/game/Rules.java` | 默认 `slowCombatPace = true`；规则层伤害 `0.70x`、造兵速度 `0.75x`（耗材 `1.0x`）、波次间隔 `1.80x`；内容层装填 `1.40x`、移速 `0.75x`、护甲 `0.70x`、修理/治疗约 `0.55x`、DoT `0.50x`；**保留采矿、传送带为 `1.0x` 原版节奏**（建造已在近期新增多机平方根递减，见第 5.4 节，单机 `S <= 1.0` 仍保持 `1.0x`）。 |
| **v2.0** | 多区块战役联机协同 | `core/src/mindustry/game/coop/`（`MultiSectorCoordinator`、`CampaignPermissions`、`SectorOccupancy`、`CampaignChunkTransport`、`RemoteSectorBridge`、`ClientSectorMode`） | 支持多玩家同时在不同战役区块活动、房主权威权限与单持有者租约防冲突、分块存档传输与跨区桥接。 |
| **v2.1** | 持久战术编队 | `core/src/mindustry/ai/formation/`（`FormationMath`、`FormationManager`、`TacticalFormation`） | 跨兵种同队按最慢存活成员移速巡航同步；超前平滑刹车；落后最高 `1.30x` 追赶。 |
| **v2.5** | 跨区块电网 | `core/src/mindustry/world/blocks/power/SurgeSectorPowerHub.java`<br>`core/src/mindustry/game/power/` | 4×4 巨浪区块电力枢纽，每区限 1 座，局部连接半径 20 格，跨区无限吞吐、零线损、共享电池池；星球地图“电力视野”点击连线。 |
| **v2.8** | 跨区块传送带 | `core/src/mindustry/world/blocks/distribution/SectorConveyorPort.java`<br>`core/src/mindustry/game/logistics/` | 初级 3×3（2/s、容 20、不耗电）与高级 4×4（4/s、容 40、起始耗电 240/s）；每区初+高起始端合计限 4 座；相邻区块 1 对 1 FIFO 无损背压；星球地图“资源视野”管理配对。 |
| **v2.8.1** | 超速与发射台调优 | `OverdriveProjector.java`、`Blocks.java`、`StatusEffects.java` | 超速投影仪（`1.25x` / 相控布 `1.625x`）、超速穹顶（`1.75x`）及 `overdrive`/`overclock` 状态额外增益全面砍半；发射台/高级发射台改为 `50 秒/次`。 |
| **v3.0 ~ v3.1** | 全球实时战略结算 | `core/src/mindustry/game/Universe.java`<br>`core/src/mindustry/game/strategy/`（`GlobalStrategyManager`、`CrossSectorExtension`、`CrossSectorPowerExtension`、`CrossSectorConveyorExtension`、`CrossSectorTroopExtension`、`SectorProfileCompiler`、`core/StrategySimulationEngine`、`core/PlanetNetworkSolver` 等） | **已彻底删去原版 2 分钟 `runTurn()` 多区块资源结算**（`runTurn()` 仅保留敌军入侵判定与回合计数）。改为每 `1 秒` 全局实时结算，通过 `CrossSectorExtension` 扩展点统一调度跨区电网、跨区传送带、跨区调兵及未来新增跨区装置。 |
| **v3.2** | 272 区块大后期性能优化 | 见第 4 节 | 针对赛普罗 272 区块全占领极端场景完成兼容安全型 CPU/GC/IO/渲染优化。 |
| **v3.9 ~ v4.1+** | 跨区空投调兵、新手教程开关、交战区重定义、建造边际递减 | 见第 5 节 | 包含三阶调兵发射台、调兵视野可点击小三角与自毁弹窗、首次战役教程选择与房主同步、核心+兵员全灭判定与交战区、全建筑建造/拆除平方根边际递减。 |

---

## 4. v3.2 性能优化已完成项 & 刻意跳过项（保留历史约束）

### 已完成优化（已落盘）
1. **跨区电网缓存与降频刷盘**（`SectorPowerGridMath.java`、`SectorPowerGridManager.java`）：
   - 版本号驱动的 `componentCache`（`topologyVersion`）与 `aggregateCache`（`telemetryVersion`）；新增 `stepBackgroundComponentsTracked(...)`。
   - 移除 `updateGlobalSecond()` 中的每秒全量序列化，改为脏标记 + `saveIfDirty(boolean)`，并去重 `SaveWriteEvent`。
2. **跨区传送带分桶索引与低开销刷新**（`SectorConveyorMath.java`、`SectorConveyorManager.java`、`CrossSectorConveyorExtension.java`）：
   - 按区块有序桶 `portsBySector`、`O(1)` `hasAnyPort`、`getAllSectorPortsReadOnly`、`advanceRateWindowTracked`、`stepBackgroundLinksTracked`。
   - 仅在真实活动或清理时递增 `uiRevision`；改为 `saveIfDirty(boolean)`；扩展层复用草稿容器。
3. **战略模拟引擎与求解器优化**（`StrategySimulationEngine.java`、`PlanetNetworkSolver.java`）：
   - 实时步进上限 `maxRealtimeSubSteps = 4`（最小子步 `0.25f`），离线追赶上限 `maxBatchSubSteps = 64`。
   - 全局不动点收敛时跳过多余收尾 `solveLocalSector`；复用求解器临时集合/数组。
4. **后台脏区块分批刷盘**（`GlobalStrategyManager.java`、`Universe.java`）：
   - `dirtySectors` 改为 `LinkedHashSet`（FIFO），每 `10 秒` 分批刷盘 `30` 个脏区块（`DEFAULT_FLUSH_BATCH_SIZE = 30`）；`SaveWriteEvent` 与 `DisposeEvent` 触发全量刷盘。
   - 移除 `runTurn()` 中对 272 个区块无条件全量 `saveInfo()` 的卡顿风暴。
5. **星球地图渲染裁剪**（`PlanetDialog.java`）：
   - 新增 `tmpCamDir` 半球背面剔除（弧线阈值 `-0.30f`、点位阈值 `-0.25f`），连接数 `> 120` 或 `zoom > 1.6f` 时动态降至 `14` 段弧线。

### 刻意暂缓未改的项目（用户明确要求保留兼容性，请勿擅自修改）
因后续持续加入大量新内容，以下 3 项容易引发存档格式或扩展兼容问题的改动**有意未做**：
1. **`SectorStrategyProfile` 的 JSON 序列化结构改动**；
2. **将 `lastSyncedStorage` 替换为定长 `int[]` 数组**；
3. **`ExportStat` 低速率阈值过滤**。

---

## 5. v3.9 ~ v4.1+ 近期核心改动详述

### 5.1 跨区块空投调兵系统与调兵视野精修
- **核心文件**：
  - `core/src/mindustry/game/troops/TroopAirliftMath.java`（多核累加指挥点数、低/高/特三阶发射台规格、安全/快速 BFS 航道、沿途防空判定、双向超上限淘汰、二进制序列化）
  - `core/src/mindustry/game/troops/SectorTroopAirliftManager.java`（任务推进、前台抵达自动 flush、抢滩驻军、新增 `findActiveMission(planet, missionId)` 与 `selfDestructMission(planet, missionId)`）
  - `core/src/mindustry/game/strategy/CrossSectorTroopExtension.java`（接入 1 秒全局结算）
  - `core/src/mindustry/world/blocks/campaign/TroopLaunchPad.java`
  - `core/src/mindustry/ui/dialogs/PlanetDialog.java`（“调兵视野”，与普通/电力/资源视野严格互斥）
- **最新调兵视野交互与视觉**：
  - **实时倒计时修复**：单人打开星球地图暂停战斗时，`PlanetDialog.act(delta)` 自动每帧推进 `SectorTroopAirliftManager.stepPlanet(...)`；多人/未暂停时通过 `troopSubSec` 实现平滑插值；`stepPlanet` 仅在剩余整数秒变化或关键事件时触发 `markChanged()`，避免 60fps 重复重建面板。
  - **缩小指挥点数数字**：区块上方 `usedCp/capCp` 文本缩放已下调至 `0.16f`（y 偏移 `-5.5f`）。
  - **可点击的动态小三角（唯一入口）**：每支在途编队沿精确 3D 二次贝塞尔航线移动，绘制朝向飞行方向的三层立体战术小三角（按抢滩/安全/快速配色；已移除跟随悬浮秒数；绘制包裹 `Gl.disable/enable(Gl.cullFace)` 避免星球地平线边缘被背面剔除；桌面端悬停时轻微放大高亮）。
  - **飞行中编队详情与自毁**：**点击航线小三角作为唯一入口**打开 `showInFlightMissionDialog(...)`，展示起终点、航道方式、实时倒计时与进度百分比、按兵种汇总的兵员详情（图标/阶数/数量/点数/受损血量/防空击落数），底部提供「自毁编队」按钮并经 `ui.showConfirm` 二次确认后执行 `selfDestructMission` 并立即落盘。同时已移除区块“驻军详情”（`showTroopSectorDetails`）中重复的在途航线列表，保证入口唯一、逻辑分离。

### 5.2 首次进入战役新手教程开关 & 房主联机同步（v4.1）
- **核心文件**：`PlanetDialog.java`（`showTutorialChoiceDialog`）、`HintsFragment.java`、`SectorPresets.java`、`FileMapGenerator.java`、`Control.java`、`MultiSectorCoordinator.java`、`Version.java`。
- **机制**：首次点进战役弹出选择是否显示新手教程；选“是”按原版正常教程，选“否”关闭零号地区与后续地区新手教程；联机时由房主端权威决定并同步给客户端。`Version.forkVersion` 已升级至 `"v4.1"`（全部单测版本断言同步更新）。

### 5.3 区块丢失 / 敌方攻占 / “交战区”重定义
- **核心文件**：`SectorTroopAirliftManager.java`（`hasLivingTroops(Team)`）、`Logic.java`、`SectorInfo.java`、`Sector.java`、`Control.java`、`HudFragment.java`、`PlanetDialog.java`、`MultiSectorCoordinator.java`。
- **规则**：
  - **己方丢失**：仅当己方核心**且**所有己方兵员全部死亡时区块才算丢失；核心损毁但仍有存活兵员时进入**交战区**。
  - **敌方攻占**：仅当敌方核心**且**所有敌方兵员全部清除时我方才算攻占；否则同样维持**交战区**。
  - HUD 与星球地图均有清晰“交战区”状态提示与进入按钮。

### 5.4 全建筑建造与拆除“建造机平方根边际递减加速”
- **核心文件**：
  - `core/src/mindustry/world/blocks/ConstructBlock.java`（`ConstructBlock` 与 `ConstructBuild`）
  - `core/src/mindustry/entities/comp/BuilderComp.java`
  - `tests/src/test/java/mindustry/world/blocks/ConstructBlockDiminishingReturnsTests.java`
- **公式与机制**：
  - 静态纯函数 `calcEffectiveBuildSpeed(float rawSpeed)`（同时提供于 `ConstructBlock` 与 `ConstructBuild`）：
    - `S <= 1.0`：`S_eff = S`（基准 `1.0` = 单台 Gamma，单机无损失）
    - `S > 1.0`：`S_eff = 1.0 + 0.6 * sqrt(S - 1.0)`
    - 校验点：`0.5 -> 0.50x`，`1.0 -> 1.00x`，`4.2 -> 2.073x`，`15.6 -> 3.293x`，`62.4 -> 5.701x`
  - **单帧汇总（消除进场顺序依赖）**：`ConstructBuild` 新增全部 `transient` 单帧累加字段（`pendingConstructAmount`、`pendingDeconstructAmount`、`pendingBuilder`、`pendingCore`、`pendingConfig`、`lastFrameProgressDelta`、`hasSettledFrame`、`lastSettledWasConstructing`），**未修改 `write()`/`read()`/`version()` 序列化结构**，旧存档与联机完全兼容。
  - **全建筑生效 + 核心超速屏蔽**：非无限资源模式下，`construct` 与 `deconstruct` 仅做当帧累加，在 `updateTile()` 中按 `BuilderComp` 第 211 行量纲反算本帧总原始速率 `rawSpeed`，代入 `calcEffectiveBuildSpeed` 还原为 `effAmount` 后走原有扣料/退料与完工流程；核心与核心基座（`CoreBlock` 或 `allowCorePlacement`/`Blocks.coreZone`）屏蔽 `timeScale` 超速加速（重写 `applyBoost` 并在结算时强制 `ts = 1f`）。
  - **沙盒/无限资源例外**：`state.rules.infiniteResources || team.rules().infiniteResources` 保持原版瞬时建造与瞬时拆除。
  - **防卡死误判（`BuilderComp.java`）**：非无限资源模式下结合 `attempted`、首帧宽限（`justInitialized || !entity.hasSettledFrame`，兼容 120Hz 高刷帧间隔）与 `entity.lastFrameProgressDelta <= 0f && Mathf.equal(current.progress, entity.progress)` 判定 `current.stuck`，避免多机协作建造/拆除被误取消，缺料时正常卡住且不白嫖进度。

---

## 6. 单元测试清单（`tests/src/test/java/`）

全部测试均为纯 JUnit 5，可在用户本地执行 `./gradlew core:compileJava tests:test` 运行：
1. `mindustry/ai/formation/TacticalFormationTests.java`
2. `mindustry/content/CombatPaceBalancerTests.java`
3. `mindustry/game/coop/MultiSectorCoopTests.java`
4. `mindustry/game/logistics/SectorConveyorTests.java`
5. `mindustry/game/power/SectorPowerGridTests.java`
6. `mindustry/game/strategy/RealTimeSettlementTests.java`
7. `mindustry/game/troops/TroopAirliftTests.java`
8. `mindustry/world/blocks/ConstructBlockDiminishingReturnsTests.java`（覆盖公式精度、Poly/Mega 顺序无关性、普通建筑与核心的建造/拆除及核心超速屏蔽、缺料/退料与防误判卡死、全局与阵营无限资源）

---

## 7. 用户协作习惯与关键注意事项

1. **UI 设计极简且严格“单一入口”**：用户极度重视 UI 简洁与逻辑清晰，**绝对不要把同一个功能的入口放到多个不同弹窗或面板里**，务必做到“一个入口只放一个最合理的地方”。
2. **大型改造先沟通**：涉及大型架构重构或性能优化时，建议先简明列出方案、收益与潜在风险，待用户确认后再动手。
3. **版本号管理**：当前为 `v4.1`，未经用户明确要求不要擅改 `Version.forkVersion`；若用户要求升级版本号，记得同步更新 `Version.java` 及所有单测中的版本断言；若改动数值倍率，可同步维护 `v3.2版本速率一览图表.md`（或升级对应图表）。
4. **待用户本地实测项**：近期改动（交战区重定义、调兵视野可点击小三角与自毁弹窗、全建筑建造/拆除平方根边际递减及单测）均已完成源码与静态校验，但**均尚未在真实 Gradle 环境编译与实机测试**；若用户反馈编译报错或实机 Bug，请优先排查修复。
5. **当前代码库状态**：干净，所有历史任务均已闭环，随时可承接下一阶段新功能开发。
