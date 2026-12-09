# AGENTS.md · 仓库导航（接手 AI 必读）

> 本仓库唯一入口。读完这里再决定打开哪个源文件，不要先扫一遍仓库。

## 1. 是什么

Mindustry（Java）fork 的**纯代码镜像**：只有 `core/src` 和 `tests/src`，**无美术资源、无构建配置**
（美术、AGP/Gradle、版本号由"装包侧"负责，不在本仓库；也**没有 VERSION 文件，不要创建**）。
877 个 `.java`，约 7.0 MB。默认分支 `main`，上游直接推送，不走 PR。

## 2. 包结构（文件数）

`world`261 · `entities`139 · `ui`84 · `game`49 · `graphics`40 · `logic`36 · `maps`34 · `type`34 ·
`ai`33 · `editor`28 · `io`28 · `mod`25 · `net`17 · `content`16 · `core`13 · `input`6 · `audio`5 ·
`async`4 · `ctype`4 · `service`3

## 3. 本 fork 独有功能 → 文件

改这些才需要打开；改上游通用逻辑不用看。

| 功能 | 文件 | 说明 |
|---|---|---|
| 紫/绿/青三档性能优化（v5.0） | `graphics/RenderOptimizationPolicy`+`RenderOptimizer`、`core/LogicOptimizationPolicy`+`LogicOptimizer`、`core/StateOptimizationPolicy`+`StateOptimizer` | 图形设渲染优化（默认普通），游戏设逻辑/状态优化（默认关闭，联机最高档仲裁并显示当前房间全局档位），保留 1 秒全球同步与宏观 AI 原版频率；已修复 11 处无类型 `Seq.items[i]` 进图闪退与联机包注册时序 |
| 多核并行架构规划（待实施大任务） | `core/src/multicore_plan/`（`README.md` + `01~05` 详设文档） | 经源码级审计的 4~5 核异构流水线分阶段施工计划（底座 → 阶段一青全异步+绿并发索敌 → 阶段二紫多核裁剪+Render-Overlap → 阶段三绿进阶并行），由下一任 AI 按阶段执行 |
| 战术 AI（v4.6，M1~M4 + 性能优化 + Dev 可视化） | `ai/tactical/` 下 14 个类：`TacticalAIControllerHub`、`TacticalFieldGrid`+`TacticalWorldScanner`、`TacticalPathSolver`、`EnemyTheaterCommander`+`EnemySquad`+`TacticalStrategyPolicy`、`TacticalUnitAI`+`TacticalUnitProfile`+`TacticalMicroPolicy`+`TacticalFocusFireSelector`+`TacticalDomain`、`TacticalDoctrinePolicy`、`TacticalAIDebugRenderer`（配套 `ui/fragments/TacticalAIDebugFragment`） | 规则开关 `Rules.experimentalTacticalAi` 默认关闭；星球难度界面含条件展开的“敌方变换战术提示”；设置→Dev 含“可视化敌方实验性ai逻辑” |
| 区块传送带 | `game/logistics/SectorConveyorManager`、`SectorConveyorMath`、`world/blocks/distribution/SectorConveyorPort`、`game/strategy/CrossSectorConveyorExtension` | 跨区块物流 |
| 全局战略 | `game/strategy/GlobalStrategyManager` | 远程档案、跨行星 |
| 电力枢纽 | `world/blocks/power/SurgeSectorPowerHub` | 注意在 `world/blocks/power/`，不是 `power/` |
| 兵员发射台 | `world/blocks/campaign/TroopLaunchPad` | 空投/增援 |
| 对应测试 | `tests/src/test/java/mindustry/core/{Logic,State}OptimizationPolicyTests`、`graphics/RenderOptimizationPolicyTests`、`game/logistics/SectorConveyorTests`、`ai/tactical/TacticalAIM1~M4Tests` 等共 15 个单测 | 改动后优先跑 |

## 4. 进行中的工作与状态说明（不是 bug，别顺手"修好"）

- **多核并行架构大任务（已定稿规划，待分阶段施工）**：完整审计版施工蓝图存放在 `core/src/multicore_plan/`（从 `README.md` 读起），请严格按“底座(01) + 阶段一(02) → 真机验收 → 阶段二(03) → 阶段三(04)”推进，切勿跨阶段一次性铺开。
- **战术 AI（v4.6，M1~M4 + 性能/可视化完善）**：全部 4 层（感知、寻路、战区司令部、单兵微操与反可预见性学说）均已完成并默认由 `Rules.experimentalTacticalAi` 开关控制，纯 Java 核心单测（M2/M3/M4 共 18 项）已实测通过，但**完整工程尚未在 Gradle/客户端编译和实机验证**。改它之前先确认自己在哪一层，不要跨层重写。
- **开发工具**：`mod/DevToolsModBundler.java` 把调试模组以 Base64 内嵌，首启释放到 mods 目录，
  `Mods.load()` 里有一处 `[DEV_ONLY]` 调用。该文件头列了发布前删除清单（连根目录
  `_DEV_ONLY_DELETE_BEFORE_RELEASE/`）。**开发期不要动，发布前才删**。
- `tests:test` 长期有少量历史失败用例，属已知状态，不阻塞出包。

## 5. 禁止整份读取的大文件

要查其中的 API，先说清查什么、只读相关片段；整份打开会吃掉大半上下文。

```
Blocks.java 258K · PlanetDialog.java 164K · UnitTypes.java 153K · InputHandler.java 98K
Fx.java 97K · LStatements.java 87K · LExecutor.java 85K · UnitType.java 78K
BuildingComp.java 75K · ControlPathfinder.java 68K
```

## 6. 编译约束（踩过坑，必须遵守）

1. **禁用** `Comparator.comparingInt/comparing`：R8 后运行期 `NoClassDefFoundError: Comparator$-CC`，改显式 lambda。
2. lambda 内不要捕获会被重新赋值的局部变量，先取 `final` 快照。
3. `mindustry.maps.Map` 与 `java.util.Map` 冲突，写 `Map.Entry` 用全限定名。
4. `Table` 没有 `pad(float)`，内边距用 `margin(...)`。
5. 新增 import 必须确认该类在本仓库存在，别凭上游版本想象（曾漏 `world.Block`）。
6. 兼容 minSdk 21，不用 API 24+ 的集合/数学/并发方法（**禁用 `CompletableFuture`**）。
7. **禁用**对未传 `Class<T>` 构造的 Arc `Seq<T>`（如 `new Seq<>()`、`new Seq<>(false)`）直接访问 `.items[i]`：底层数组为 `Object[]`，运行期必抛 `ClassCastException`，一律改用 `.get(i)`。

## 7. 不要碰

`core/build.gradle` 等构建脚本（别加依赖）· `README.md`（约定禁改）· `_DEV_ONLY_DELETE_BEFORE_RELEASE/` ·
美术资源与图集（不在此库）· 包结构 · 不存在的 `VERSION`。

## 8. 文档

| 文档 | 状态 |
|---|---|
| `docs/AI交接文档_v5.0_多核任务交接版.md` | **当前权威**（对应 `v5.0` 完整现状 + 多核任务交接，接手必读） |
| `core/src/multicore_plan/README.md` | **多核大任务施工总纲**（分阶段详设入口，01~05 全套计划） |
| `docs/archive/v3.2版本速率一览图表.md` | 已过时，仅数值参考 |
| `docs/archive/INDEX.md` | 归档说明 |

## 9. 纪律

先读本文件 → 只开相关文件 → 大文件取片段；不确定的 API 先问，不要猜；输出完整文件而非 diff；
只写 Java，不碰美术/构建/版本号。
