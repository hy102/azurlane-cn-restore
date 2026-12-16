# 2026-12-16 官方热更新后载入图失效与新登录图未反和谐：根因分析与修复方案

## 1. 问题现象

2026-12-16 官方推送热更新资源包后，在已安装修改版客户端并保留 `localization.txt = true` 的设备上出现两个问题：

1. **新增载入图失效**：补全的 `newloading/loading_06`、`loading_07`、`loading_09` 不再出现，Unity 日志报：
   `cound not found assetbundle at manifest: newloading/loading_06`（`07` / `09` 同理）。
2. **新活动登录图显示为和谐版**：热更新后登录页切换为新活动背景 `loadingbg/login_261216`，即使已开启反和谐仍显示和谐版立绘。

---

## 2. 根因分析

### 问题一：官方热更新覆盖 `AssetBundles/dependencies`
- 此前方案是在打包阶段预先生成静态的 `dependencies_patched`，运行时比对官方 `AssetBundles/dependencies` 文件大小是否与预构建基线一致；一旦官方热更新导致 `dependencies` 变化（本次由 `6,671,735 B` 更新为 `6,717,426 B`），新鲜度保护会跳过 `dependencies_patched` 以防旧清单覆盖新活动资源。
- 结果：新活动资源能正常加载，但原官方清单中不包含自定义补全的 `newloading/loading_06/07/09` 与 `effect/loginbgjp_261119`，导致这些扩展资源全部无法被 `ResourceMgr` 识别。

### 问题二：新登录图未命中静态映射且 3 参调用未走动态探测
- 本次热更新新增了活动登录图 `AssetBundles/loadingbg/login_261216`，该路径不在原有的 21 条静态 `FanHX` 映射表中。
- 实机日志进一步确认，`LoginScene` 加载登录图时实际采用 **3 参调用** `LoadSpriteAsync("loadingbg/login_261216", "", cb)`（部分低等级账号还会走 `loadingbg_hx/` 前缀），而此前 `LoadSpriteAsync` Hook 的 3 参分支仅查询静态映射表，未进入动态探测逻辑。

---

## 3. 根因修复方案（`native/azurlane_fix.cpp`）

两项问题均从机制层面彻底解决，后续官方再推送资源热更新与新活动登录图时无需手动重打包：

### 修复一：设备端动态 `dependencies` 清单自动修补（REQ-1/4）
- 在 `libunity.so` PLT/GOT 拦截层首次访问 `AssetBundles/dependencies` 时，检查官方文件尺寸是否与缓存标记 `dependencies_patched.meta` 一致：
  - **尺寸一致**：直接复用现有 `dependencies_patched`（零额外开销）。
  - **尺寸变化（官方热更新后）**：在设备端原位执行 `dynamic_patch_dependencies()`：
    1. 读取官方最新 `AssetBundles/dependencies`，按 UnityFS v8 规范解析块信息表并执行 LZ4 解压（兼容 `flags & 0x200` 16 字节对齐）。
    2. 定位内部 `SerializedFile v22` 中的 `MonoBehaviour("dependencies")`，扫描现有 `m_Keys` 与 `m_Values`。
    3. 检查本地磁盘上实际存在且清单缺失的自定义资源（`effect/loginbgjp_261119`、`newloading/loading_06`、`07`、`09`），动态追加至键值表并同步更新对象长度、后续对象偏移与文件总长。
    4. 以无压缩 UnityFS v8 封装写出新的 `dependencies_patched` 并更新 `.meta`（Android 16 FUSE 下直接 `fopen("wb")` 避免跨属主 `rename` 权限问题）。
- **安全性**：全程**不修改**官方原始 `AssetBundles/dependencies`，C# 层完整性校验仍读取原文件，零重复下载。

### 修复二：通用动态 `FanHX` 登录图探测（REQ-5）
- 在 `normalize_loadingbg_path()` 中将 `loadingbg_hx/` 统一归一化为 `loadingbg/`。
- 在 `c_hook_LoadSpriteAsync()` 中统一合并 2 参 `(path, cb)` 与 3 参 `(path, name, cb)`（当 `name` 未显式指向 `FanHX` 时）的处理逻辑：
  1. 优先命中会话缓存 `g_fanhx_cache` 与既有 21 条静态映射表。
  2. 未命中时，自动构造候选路径 `Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/<key>.jpg`，通过探测回调 `c_fanhx_probe_cb` 异步验证资源是否存在（`IsNil(sprite)` 判空）。
  3. 验证存在即缓存并直接交付原回调渲染；若该图无 `FanHX` 版本则缓存空值并安全回退原始调用，避免卡顿或黑屏。

---

## 4. 实机验证结果

在已接收 2026-12-16 官方热更新的 Android 16 真机上实测通过：
- `REQ-1/4: Dynamically patched dependencies (6717426 B -> 18897179 B, +4 entries)`，零 `cound not found assetbundle at manifest` 告警，新增载入图（`loading_06` 等）正常轮播显示。
- `REQ-5: Dynamic FanHX verified: loadingbg/login_261216 -> Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/login_261216.jpg`，登录页正常显示反和谐版本。
