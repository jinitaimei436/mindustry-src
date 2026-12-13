# Mindustry 移动端多核异构并行引擎架构规划（v5.0 后续大任务总纲 · v5.1 已按实测裁撤负收益模块）

> **v5.1 实测复盘结论（2026-12）**：在 vivo V2417A（8 核移动端，14,827 建筑超大基地）实测表明：每帧全图 SoA 快照捕获（`ParallelWorldSnapshot`）耗时 6.5~8.5 ms，而被并行的剔除/光照/炮塔索敌总占比不足 1 ms，整体呈明显负收益（47.9 ms → 54.8~59.5 ms）。因此在 **v5.1 阶段一** 已下线 `ParallelWorldSnapshot`、`ParallelTargetSolver`、`ParallelBlockCullPlanner`、`ParallelDrawCuller`、`ParallelLightBatchCore`、`TeamTreeParallelPlanner`、`ThreadScratch` 与独立 `StateOptimizer`，仅保留面向 **战术 AI（`TacticalAI`）** 与 **1 秒全球战略求解（`GlobalStrategy`）** 的轻量后台异步池（`ParallelFrameScheduler` 0~2 线程，零每帧快照开销），并将后续优化重心转向建筑热路径算法修复与 `Draw.flush()` 渲染合批降负。
> **原档说明**：下方内容保留为历史设计归档，供后续架构复盘参考。

---

## 1. 源码级复核结论（为什么必须修正初版直觉方案）

在正式定稿前，我们对照本仓库真实源码（`ClientLauncher.java`、`AsyncCore.java`、`PhysicsProcess.java`、`Logic.java`、`Renderer.java`、`BlockRenderer.java`、`LogicBlock.java`、`LExecutor.java`、`TacticalAIControllerHub.java`、`GlobalStrategyManager.java`）做了完整可行性审计，识别出 **4 个必须规避的架构陷阱** 并完成了方案修正：

| # | 初版直觉设想 | 源码审计发现的致命陷阱 | 修正后的 100% 可执行方案 |
| :--- | :--- | :--- | :--- |
| **1** | 直接复用 `Vars.mainExecutor`（`Core.executor`）提交每帧任务 | `Vars.mainExecutor` 同时承载 `Saves` 存档压缩、`Maps.loadPreviews`、`ModBrowserDialog`、`MapGenerateDialog`、`NetServer` 等阻塞/慢 I/O 任务；帧同步屏障 `future.get()` 一旦撞上 I/O 会导致主线程卡死数百毫秒 | 新建**专用有界帧工作线程池 `ParallelFrameScheduler`**，严禁任何磁盘/网络/阻塞 I/O 进入该池，线程数按 `clamp(性能核估算, 1, 3)` 动态设定 |
| **2** | 第二阶段直接把 `Logic.update()` 和 `Renderer.draw()` 拆成两个并行线程（真双线程 Logic/Render） | `ClientLauncher` 下 `blocks.drawBlocks()` 与 `Groups.draw.draw(Drawc::draw)` 直接回调 **250+ 个可变建筑/单位/子弹/Mod 子类的 `draw()`**，且沿途直接读写实时字段、全局 `Tmp.v1/v2/r1/c1` 与 `Core.batch`；直接并行必炸竞态崩溃并毁掉所有 Mod 兼容 | 改为 **两招组合拳**：① 充分利用 `ClientLauncher` 主循环内 **`Logic.update()` 结束 → `Renderer.update()`（100% 只读模拟状态）** 的 8~20ms 黄金窗口，在主核画紫条的同时由工作核并发跑**下一帧的青+绿只读预计算（Render-Overlap Wave）**；② 紫条内部实施**多核并行四叉树裁剪 + 并行视口预剔除（Frustum Cull）+ 光源顶点预计算**。真双线程 Logic/Render 降级为远期 Stage 4 评估项 |
| **3** | 第三阶段把 `Conveyor/GenericCrafter/Drill.updateTile()` 整函数放进“四色棋盘格”多线程跑 | Mindustry 建筑的 `updateTile()` 内部隐式触碰大量全局可变态：`Groups.effect.add()`、`Tmp.v1/r1`、跨全图共享的 `PowerGraph`、`Mathf.random` 全局种子、`Groups.build` 休眠链表、`indexer`；整函数并行必现随机崩溃与联机不同步 | 严格采用 **两阶段拆分（Phase-Split：`precomputeParallel()` 只读算 → `commitMainThread()` 主核按 ID 顺序提交）**：只把**纯数学/纯查询无副作用**段落卸载到多核（炮塔/修复器批量索敌、逻辑处理器纯算术指令白名单沙盒、独立连通 `PowerGraph` 并行结算、直连无分支传送带内部 `ys[]` 纯浮点推进） |
| **4** | `Draw.sort(true)` 替换成自定义的 `SortedSpriteBatch` 并行排序子类 | `ClientLauncher.java:90` 直接使用 `new SpriteBatch()`，`Draw.sort(true)` 走 Arc `SpriteBatch` 内部实现，且本纯代码镜像仓库中无 Arc 源码/JAR 无法核验包级私有字段可见性 | 紫条主路径优先落地**不依赖 Arc 内部私有字段**的并行四叉树裁剪、并行 `Groups.draw` 视口剔除与 `LightRenderer` 批量预计算；并行排序 `SpriteBatch` 列为需在装包侧先核验 Arc `SpriteBatch` 源码后再接入的可选增强项 |

---

## 2. 目标架构：手机端 4~5 核异构流水线（而非盲目铺满 8 核）

现代 Android 8 核 SoC 多为 **`1 超大核 + 3 性能大核 + 4 能效小核`**（或 `2+6`）架构。若每帧强行派发 8 个带同步屏障的任务，只要有一个任务被调度到低频小核，其余核心就必须停在 Barrier 等待最慢的小核（**尾延迟木桶效应**），反而掉帧并触发温控降频。

因此本计划采用**确定性主核 + 2~3 个无锁帧工作核（总活跃重线程 3~4 个，精准压满大/中核、留出小核给系统/音频/迷雾/寻路）**的异构流水线：

```text
主核 (GL / Logic Main Thread)                后台帧工作核池 (ParallelFrameScheduler, 2~3 线程)
──────────────────────────────────────────   ──────────────────────────────────────────────────
[帧 N 开始]
  ├─ 等待上一帧 Render-Overlap 异步任务完成 (通常已提前结束，0ms 等待)
  ├─ 原子提交上一帧预计算结果 (青条场图/粗网格/战略解 + 绿条炮塔预索敌)
  ├─ Logic.update()
  │    ├─ 青条: Teams.updateTeamStats() ──▶  [短屏障并行] 按阵营并行构建 TeamData.unitTree 四叉树
  │    ├─ 绿条: Groups.build.update()   ──▶  (炮塔 O(1) 验证并消费预索敌；阶段三可并行纯计算段落)
  │    └─ 蓝/红/黄条: 单位/子弹/电网更新
  ├─ 【黄金切换点】Logic.update() 结束，模拟世界进入只读静止期
  │    └─ 打包紧凑扁平只读快照 (SoA 原始数组，耗时 < 0.3~0.8ms)
  │    └─ 派发 Render-Overlap 异步波次 ───▶  [全程与紫条+UI 并行!]
  │                                            • Worker A: 绿条下一帧全图炮塔/修复器批量索敌
  │                                            • Worker B: 青条粗网格 + 战术AI扫描/A* + 1s全球战略求解
  │                                            • Worker C: 阶段三逻辑处理器纯算术沙盒 / 独立任务
  ├─ Control.update()
  ├─ Renderer.update() (紫条)
  │    ├─ BlockRenderer.processBlocks() ──▶  [短屏障并行] 4 棵只读四叉树并行视口裁剪
  │    ├─ Groups.draw 视口预剔除        ──▶  [短屏障并行] 并行过滤可见实体紧凑数组
  │    └─ GL 绘制提交 (单线程 OpenGL ES)
  └─ UI.update() + SwapBuffers (期间 Render-Overlap 异步波次继续收尾)
```

---

## 3. 分阶段实施里程碑与文件导航

| 文档 | 覆盖内容 | 预计改动量 | 预期收益 |
| :--- | :--- | :--- | :--- |
| **`01_核心调度框架与安全红线.md`** | `ParallelFrameScheduler`、纯 Java 策略与联机开关、`ThreadScratch` 线程本地缓冲、生命周期屏障、8 条 Android/Arc 红线 | 新增 4~6 个基础设施类 | 零 GC、零锁争抢、零闪退底座 |
| **`02_阶段一_青条全异步与绿条并发索敌.md`** | 青条四叉树并行建树 + 粗网格/战术AI/全球战略异步化 + 绿条炮塔/修复器多核批量预索敌 | 改动约 15~22 个文件 + 3 个纯 Java 单测 | **青条主核耗时下降 40%~70%**；交战/大基地**绿条炮塔索敌下降 30%~60%** |
| **`03_阶段二_紫条多核渲染准备与逻辑渲染重叠.md`** | `Post-Logic Render-Overlap` 黄金窗口编排 + `BlockRenderer` 四叉树并行裁剪 + `Groups.draw` 并行视口预剔除 + `LightRenderer` 批量预计算 | 改动约 12~18 个文件 + 2 个纯 Java 单测 | **紫条 CPU 裁剪/遍历下降 25%~45%**；且把青+绿预计算藏进紫条时间窗内并发吃掉 |
| **`04_阶段三_绿条进阶并行与远期双线程评估.md`** | `LogicBlock` 纯指令白名单沙盒并行 + 独立 `PowerGraph` 评估 + 无分支传送带段两阶段推进 + Stage 4 远期评估 | 改动约 15~25 个文件 + 2 个纯 Java 单测 | 针对超大逻辑图、超大规模活跃基地进一步压低单核绿条极限 |
| **`05_联机确定性_测试矩阵与回滚方案.md`** | 联机同步与确定性归并规则、多区块客机兼容、纯 Java 单测矩阵、性能监视器验收指标与一键回滚开关 | 测试与验收规范 | 保证联机不炸同步、Mod 兼容、出问题可一键降级回单核 |

---

## 4. 给下一任 AI 的硬性执行指令

1. **严格按阶段交付**：先完整落地 **基础设施（01）+ 阶段一（02）** 并通过纯 Java 单测 + 用户真机装包实测，再推进阶段二（03），最后根据真机性能监视器数据决定阶段三（04）的取舍。**禁止跨阶段一次性铺开 50+ 文件导致无法排查回归。**
2. **禁止破坏 v5.0 既有承诺**：
   - **绝不削弱 1 秒实时全球物资同步机制**（跨区块传送带的根基）；
   - **绝不改慢原版宏观 AI 频率**；
   - **绝不触碰 `build.gradle`、`README.md`、`_DEV_ONLY_DELETE_BEFORE_RELEASE/`、`DevToolsModBundler.java`，也不要创建 `VERSION` 文件**。
3. **版本纪律**：代码版本目前保持 `v5.0`；在用户明确要求更新版本号前，不要擅自改动 `Version.forkVersion`。
4. **每次改动后必须自检**：纯 Java 策略/算法/快照类必须用独立 `javac` + JVM 跑完新增与既有全部单测；所有修改的引擎代码必须做静态符号、括号、`minSdk 21` 与 **禁止无类型 `Seq.items[i]`** 扫描，并在回复中明确告知用户完整工程需在装包侧编译。

---

## 5. 短周期 10 期施工追踪表（每期 ≤ 20 分钟 + 每期专项找 Bug）

为降低单次改动回归面，用户已确认将上述总纲拆细为 **8 个核心微阶段 + 2 个按需进阶阶段**，每期完成后固定执行一轮用户触发的找 Bug 审查：

| 期次 | 内容 | 对应原详设 | 状态 |
| :--- | :--- | :--- | :--- |
| **第 1 期** | 多核调度底座（双工作池 + 策略 + `ThreadScratch` + 生命周期屏障 + 3 次熔断）与设置页开关 | `01` | ✅ 已完成（已通过第 1 轮找 Bug 与加固） |
| **第 2 期** | 青条：`Teams` 阵营单位四叉树并行构建 | `02` 模块 1.1 | ✅ 已完成（已通过第 2 轮找 Bug 与加固） |
| **第 3 期** | 帧末零 GC 只读快照 + 青条 `LogicOptimizer` 粗网格全异步化 | `01`/`02` 模块 1.2 | ✅ 已完成（已通过第 3 轮找 Bug 与加固） |
| **第 4 期** | 青条：实验性战术 AI 扫描与粗网格 A* 后台异步化 | `02` 模块 1.3 | ✅ 已完成（已通过第 4 轮找 Bug 与加固） |
| **第 5 期** | 青条：`GlobalStrategyManager` 1 秒全球网络求解异步化 | `02` 模块 1.4 | ✅ 已完成（已通过第 5 轮找 Bug 与加固） |
| **第 6 期** | 绿条：`ParallelTargetSolver` 炮塔/修复器多核批量预索敌 | `02` 模块 1.5 | ✅ 已完成（已通过第 6 轮找 Bug 与加固） |
| **第 7 期** | 紫条 I：`BlockRenderer` 四棵只读四叉树并行裁剪 | `03` 模块 2.2 | ✅ 已完成（已通过第 7 轮找 Bug 与加固） |
| **第 8 期** | 紫条 II：`Groups.draw` 并行视口预剔除 + `LightRenderer` 预处理 | `03` 模块 2.3/2.4.1 | ✅ 已完成（已通过第 8 轮找 Bug 与加固） |
| **第 9 期** *(按需)* | 绿条进阶 I：`LogicBlock` / `LExecutor` 纯指令白名单沙盒并行 | `04` 模块 3.1 | ⏳ 按需 |
| **第 10 期** *(按需)* | 绿/黄条进阶 II：独立本地 `PowerGraph` 并行结算（排除跨区枢纽） | `04` 模块 3.2 | ⏳ 按需 |

