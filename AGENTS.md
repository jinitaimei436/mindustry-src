# AGENTS.md · 仓库导航（接手 AI 必读）

> 本仓库唯一入口。读完这里再决定打开哪个源文件，不要先扫一遍仓库。

## 1. 是什么

Mindustry（Java）fork 的**纯代码镜像**：只有 `core/src` 和 `tests/src`，**无美术资源、无构建配置**
（美术、AGP/Gradle、版本号由"装包侧"负责，不在本仓库；也**没有 VERSION 文件，不要创建**）。
907 个 `.java`，约 7.2 MB。默认分支 `main`，上游直接推送，不走 PR。

## 2. 包结构（文件数）

`world`261 · `entities`139 · `ui`84 · `game`49 · `graphics`40 · `logic`36 · `maps`34 · `type`34 ·
`ai`33 · `editor`28 · `io`28 · `mod`25 · `net`17 · `content`16 · `core`13 · `input`6 · `audio`5 ·
`async`4 · `ctype`4 · `service`3

## 3. 本 fork 独有功能 → 文件

改这些才需要打开；改上游通用逻辑不用看。

| 功能 | 文件 | 说明 |
|---|---|---|
| 渲染/逻辑双轨性能优化与热路径重构（v5.1） | `graphics/RenderOptimizationPolicy`+`RenderOptimizer`、`core/LogicOptimizationPolicy`+`LogicOptimizer`、`world/blocks/BuildingHotspotHelper`、`core/PerfDetailProfiler`+`ui/fragments/PerformanceFragment` | 图形设渲染优化（默认普通：拉远隐藏桥箭头/简化桥线电线，激进进一步减批），游戏设逻辑优化（默认关闭：确定性退避休眠、联机最高档仲裁）；海啸零火短路/桥校验缓存/卸载器免排序默认生效；已移除负收益多核快照与独立 `StateOptimizer` |
| 轻量后台异步池（v5.1） | `core/parallel/`（`ParallelConfigPolicy`、`ParallelExecutorEngine`、`ParallelFrameScheduler`） | 0~2 线程无快照后台异步池（带自动熔断），仅透明服务于 1 秒全球战略求解与实验性战术 AI；原 `core/src/multicore_plan/` 为历史规划，切勿重引入每帧快照多核 |
| 战术 AI（v2.0 升级版，全 4 层 + 五职能/动态重组/敌情预判/Dev 可视化） | `ai/tactical/` 下 14 个类：`TacticalAIControllerHub`、`TacticalFieldGrid`+`TacticalWorldScanner`、`TacticalPathSolver`、`EnemyTheaterCommander`+`EnemySquad`+`TacticalStrategyPolicy`、`TacticalUnitAI`+`TacticalUnitProfile`+`TacticalMicroPolicy`+`TacticalFocusFireSelector`+`TacticalDomain`、`TacticalDoctrinePolicy`、`TacticalAIDebugRenderer`（配套 `ui/fragments/TacticalAIDebugFragment`） | 规则开关 `Rules.experimentalTacticalAi` 默认关闭；在 v1 底座上融合 4 学说强差异化、五类编队职能（主力/拉扯/斩首/骚扰/救护）、交战锁动态重组、2 秒延迟出击预判与拦截、热破口共享与智能撤退、T3~T5 残血轮换与炮台白嫖；设置→Dev 含极简升级版“可视化敌方实验性ai逻辑” |
| 区块传送带 | `game/logistics/SectorConveyorManager`、`SectorConveyorMath`、`world/blocks/distribution/SectorConveyorPort`、`game/strategy/CrossSectorConveyorExtension` | 跨区块物流 |
| 全局战略 | `game/strategy/GlobalStrategyManager` | 远程档案、跨行星 |
| 电力枢纽 | `world/blocks/power/SurgeSectorPowerHub` | 注意在 `world/blocks/power/`，不是 `power/` |
| 兵员发射台 | `world/blocks/campaign/TroopLaunchPad` | 空投/增援 |
| 对应测试 | `tests/src/test/java/mindustry/core/LogicOptimizationPolicyTests`、`graphics/RenderOptimizationPolicyTests`、`world/blocks/BuildingHotspotHelperTests`、`core/parallel/ParallelConfigPolicyTests`、`ai/tactical/TacticalAIM1~M4Tests`+`TacticalAIV2Stage1Tests` 等共 21 个单测 | 改动后优先跑 |

## 4. 进行中的工作与状态说明（不是 bug，别顺手"修好"）

- **v5.1 性能优化（四阶段全部完工，待真机测速验收）**：负收益多核与独立状态优化已移除；建筑默认零副作用修复、逻辑确定性退避、渲染 `Draw.flush()` 分级减批与光源抗闪烁/小荧光渐进淡出均已完工并通过纯 Java 单测与下游编译修复，当前待真机（禁用 DEV 模组）验收。
- **战术 AI（v5.5 · v2.0 全部 5 阶段 + 陆海防卡墙与性能精修完工，待真机对战验收）**：在 v1 四层框架上无缝融合了五类编队职能、交战锁动态重组与热补员、四维智能撤退与破口冲核豁免、2 秒延迟玩家出击预判与拦截、T3~T5 残血轮换/炮台射程白嫖/背火智能维修、四连通粗地形与陆海三级强脱困寻路，以及简洁升级版 Dev 调试可视化；纯 Java 核心单测（M2/M3/M4/V2 共 30 项）已全部通过。改它之前先确认自己在哪一层，不要跨层重写。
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
| `docs/AI交接文档_v5.5.md` | **当前权威**（对应 `v5.5` 完整现状、战术 AI v2.0 与性能优化交接事项，接手必读） |
| `core/src/multicore_plan/README.md` | **历史规划**（v5.1 已实测验证并下线负收益多核模块，仅留档参考） |
| `docs/archive/v3.2版本速率一览图表.md` | 已过时，仅数值参考 |
| `docs/archive/INDEX.md` | 归档说明 |

## 9. 纪律

先读本文件 → 只开相关文件 → 大文件取片段；不确定的 API 先问，不要猜；输出完整文件而非 diff；
只写 Java，不碰美术/构建/版本号。
