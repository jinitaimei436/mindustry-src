# ⚠️ [DEV ONLY — 正式发布前请按本清单清理] 赛普罗开发者测试模组

> **内置预装说明**：本模组已通过轻量内置释放器打包进 APK / JAR 中。安装游戏并首次启动后，模组会自动出现在游戏主界面的 **「模组」预览列表**中，默认处于 **未启用（已禁用）** 状态；开发者按需点击 **启用 → 重载** 即可生效，无需手动导入文件。

---

## 正式发布前删除清单（共 3 处，全部带有 `[DEV_ONLY - DELETE BEFORE RELEASE]` 标记）

当游戏开发与测试全部完成、准备打正式发布包前，只需删除以下 **3 处**即可彻底无痕清除：

1. **删除整个目录**：`_DEV_ONLY_DELETE_BEFORE_RELEASE/`
   - `serpulo-devtools-mod.zip`（独立单文件模组备份包）
   - `serpulo-devtools-mod-src/mod.json`（展开源码元数据）
   - `serpulo-devtools-mod-src/scripts/main.js`（展开 Rhino JS 源码）
   - `rebuild_zip.py`（一键同步打包与重新生成内置类脚本）
   - `DELETE_BEFORE_RELEASE.md`（本清理清单）
2. **删除内置释放类**：`core/src/mindustry/mod/DevToolsModBundler.java`
3. **删除 1 行调用钩子**：打开 `core/src/mindustry/mod/Mods.java`，搜索 `[DEV_ONLY - DELETE BEFORE RELEASE]`，删除 `DevToolsModBundler.ensureInstalledDisabled(modDirectory);` 及其上方注释行。

---

## 开发者使用方式（APK 安装后开箱即用）

1. 将项目打包成 APK 并安装到手机后直接打开游戏。
2. 进入主界面 → 点击 **「模组」**，即可看到 `[DEV ONLY] 赛普罗开发者测试模组` 已静静躺在列表中（状态为 **已禁用/未启用**，不会对普通启动产生任何影响）。
3. 需要调试时点击启用并重启游戏：
   - 自动解锁全部科技树与内容；
   - 自动解锁并占领赛普罗全部区块（首次进入未建档区块时自动洁净生成并落盘，无存档损坏提示）；
   - 屏幕右上角出现悬浮按钮 **`DEV`**（主界面、星图、局内均可随时呼出）。
4. 若不再需要，在模组界面直接关闭或删除即可（手动删除后不会在同版本 APK 中反复复活）。

---

## 修改模组源码并同步到 APK 内置包

直接编辑 `_DEV_ONLY_DELETE_BEFORE_RELEASE/serpulo-devtools-mod-src/scripts/main.js` 或 `mod.json` 后，在仓库根目录执行：

```bash
python3 _DEV_ONLY_DELETE_BEFORE_RELEASE/rebuild_zip.py
```

该脚本会自动完成两件事：
1. 重新生成 `_DEV_ONLY_DELETE_BEFORE_RELEASE/serpulo-devtools-mod.zip`；
2. 同步刷新 `core/src/mindustry/mod/DevToolsModBundler.java` 中的内置数据包（若修改了 `mod.json` 中的 `version` 字段，重新安装 APK 时还会自动覆盖更新设备上的旧版开发模组）。
