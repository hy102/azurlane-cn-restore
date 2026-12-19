# AzurLane CN Restore & Patch (9.8.3+)

面向《碧蓝航线》国服（CN）客户端的功能还原与视觉体验修复工程，仅包含本地功能/资源还原与必要的签名兼容处理，**不包含任何悬浮窗、倍率修改或数值作弊功能**。

---

## 📢 作者声明（请务必先看）

- **纯 AI 驱动产物**：本仓库中的所有代码、补丁与修改均由本人提出需求、交由 AI 产出。**本人的代码知识和安克雷奇持平，只会使唤 AI 干活。**
- **风险自负**：**不能保证不会被官方封禁。** 唯一内置的反检测/签名兼容手段也是从 [JMBQ01/azurlan](https://github.com/JMBQ01/azurlan) 的 Mod 里拆下来让 AI 缝进去的，本人无法对其安全性做任何背书。
- **不常看 GitHub**：本人平时很少登录 GitHub，如果大家提交了 Bug 反馈、Issue 或有大佬不吝指教，可能很难及时看到与回复，敬请谅解。
- **合规说明**：本项目仅供个人学习与折腾记录，**不托管**任何官方完整安装包（APK）或商业资源本体。请在遵守相关法规与游戏服务条款的前提下使用，一切风险由使用者自行承担。

---

## ✨ 分项还原与修复内容

| 模块编号 | 还原/修复项 | 说明 |
| :--- | :--- | :--- |
| **REQ-1** | **动态登录背景（JP 同期同步）** | 恢复动态登录视频与循环背景（`effect/loginbgjp_261119` + CRI `.cpk`），支持官方热更新后设备端动态修补 `dependencies` 清单，兼顾资源完整性校验与热更新兼容。 |
| **REQ-2** | **画廊与自选过场图补齐与排序修复** | 运行时补全 CN 缺失的 20 条 `pg.gallery_config` 配置（`61 → 81` 张，完整包含日服 78 张 + 国服活动新增 3 张），修复隐藏插图排在末尾的顺序错乱问题；同时对国/日服画廊插图逐一比对，优选替换为未和谐高清版本（`bg_1` / `bg_8` / `bg_10`）。 |
| **REQ-3** | **随机背景范围恢复** | 运行时将 `_G.BG_RANDOM_RANGE` 由 `10` 恢复为 `12`。 |
| **REQ-4** | **新版加载过场图补全（支持热更新自愈）** | 补齐 `newloading/{loading_data, loading_06, loading_07, loading_09}`（9 项完整），官方热更新覆盖 `dependencies` 后自动在设备端重新注入清单条目，不再失效。 |
| **REQ-5** | **反和谐 LoadingBG 通用动态映射修复** | 检测到反和谐生效（`not HXSet.isHx()`）时，除 21 张既有 `loadingbg/*` 外，自动动态探测任意新增活动登录图（如 `loadingbg/login_261216` 及后续新图，兼容 `loadingbg_hx/` 与 2/3 参调用）的 `FanHX` 资源，无则安全回退；同时修复开启 `localization.txt = true` 后切图卡顿、无法切换加载图的问题。 |
| **REQ-6** | **登录页 UI 精简、经典旧版 Logo 与 ALAS 兼容** | 隐藏登录页底部无实际功能的遮挡元素（适龄提示、四排提示文本、备案号）；**保留右下角 `CRIWARE` 标识**以兼容 ALAS 自动重启登录检测（`LOGIN_CHECK`）；将服务器选择栏及右上角功能按钮黑底调为轻度半透明；将左上角 Logo 替换为经典蓝白舰娘剪影旧版 Logo。 |
| **REQ-7** | **2020 愚人节特殊誓约动画还原与 Bug 修复** | 复用客户端现存原生资源（`ui/proposehand_101`～`105`），还原 2020 年愚人节 85 位普通舰娘原立绘的特殊誓约/回看动画（胸口 + 4 款足部），**仅在每年 4 月 1 日自动生效**；并修复官方 `ProposeUI.lua` 在等待玩家拖动前会提前闪现一次缠丝带动画的原生 Bug，以及对象池复用时的透明度重置问题。 |
| **REQ-8** | **养成界面皮肤预览、誓约图标还原与自动反和谐** | 1）恢复角色养成界面下架皮肤预览（`ShipSkinProxy.InForbiddenSkinListAndHide`，仅功能还原版生效）；2）还原仓库/背包/商店「永恒礼盒 / 誓约之戒」（`props/ring`）与双戒礼盒（`chargeicon/ringbox`）原版图标（日服原生完整 `Sprite` 网格与无损贴图，完整铺满图框）；3）差异包内置 `localization.txt`，写入时自动同步开启反和谐。 |

---

## 📦 仓库包含的版本与工具

本仓库仅提供**功能还原版**相关源码、差异包与换包助手（不包含完整 Mod / 修改器版本）：

- **功能还原版构建脚本与源码**：包含上述全部还原/修复功能（`REQ-1`～`REQ-8`），以及从 JMBQ 拆出的签名兼容层（`PmsHook`），无悬浮窗与任何修改器功能。
- **版本化差异包与补丁载荷（Releases）**：最新为 [overlay-9.8.3-r4](https://github.com/hy102/azurlane-cn-restore/releases/tag/overlay-9.8.3-r4)（含 16 个最小化覆盖资源 + `localization.txt` 及功能还原版补丁 `patch.zip`），通过 [releases/index.json](releases/index.json) 进行索引与 SHA-256 校验。
- **免重下换包助手（Swap Helper v2.0.5）**：轻量化 Android 辅助应用，可在 [Releases (v2.0.5)](https://github.com/hy102/azurlane-cn-restore/releases/tag/v2.0.5) 直接下载 `AzurLane_CN_SwapHelper_v2.0.5.apk`：
  - 支持连接本仓库自动拉取/切换差异包与补丁版本，并支持检测与自动更新助手自身；
  - 内置多组国内加速镜像自动轮询，同时保留离线内置差异包兜底；
  - 支持读取本机已装官方原版 / 修改版 `base.apk` 或手动选 APK，在手机端流式重打包与 v1/v2/v3 签名（兼容 Android 8–16）；
  - 支持 Root 与 Shizuku（含 Android 14–16 非 Root Shizuku 的目录属主防护与 `shell` 属主文件 `0666` 权限自动补齐，避免资源下载 `Permission denied` 或新增图标白块）。

---

## 🗂️ 仓库目录结构

```text
azurlane-cn-restore/
├── README.md                                          # 本说明文档
├── .gitignore                                         # 忽略 *.apk、*.cpk、游戏原数据与临时文件
├── releases/
│   └── index.json                                     # 仓库版本索引（差异包、补丁载荷与换包助手更新元数据）
├── docs/                                              # 各功能分项说明与修复记录
│   ├── req1_dynamic_login.md                          # 动态登录背景
│   ├── req2_gallery_and_diy.md                        # 画廊 81 张补全、排序与高清插图比对
│   ├── req5_fanhx_loadingbg.md                        # 反和谐 LoadingBG 修复
│   ├── req6_login_ui_cleanup.md                       # 登录页 UI 精简与旧版 Logo
│   ├── req7_april_fools_oath.md                       # 愚人节特殊誓约还原与闪现 Bug 修复
│   ├── req8_skin_preview_and_ring_icons.md            # 皮肤预览、誓约之戒/礼盒图标还原与自动反和谐
│   └── hotfix_20261216_dynamic_manifest_and_fanhx.md  # 2026-12-16 热更新自愈与通用动态反和谐修复
├── native/                                            # 原生注入源码（arm64-v8a / x86_64 / x86）
│   └── azurlane_fix.cpp                               # 核心 C++17 源码（REQ-1~REQ-8）
├── scripts/                                           # 自动化构建与发布脚本（仅功能还原版）
│   ├── build_apk_clean.py                             # 功能还原版 APK 组装与签名脚本
│   └── publish_overlay.py                             # 差异包 / 补丁载荷自动打包、校验与 Release 发布脚本
└── swap_helper/                                       # 免重下换包助手 Android 源码（v2.0.5）
    ├── AndroidManifest.xml
    ├── build_helper_apk.py                            # 助手 APK 自动化编译与签名脚本
    └── src/com/al/swaphelper/
        ├── MainActivity.java                          # 主界面与换包/本地打包/更新流程编排
        ├── ApkRepacker.java                           # 手机端流式 APK 重打包与 v1/v2/v3 签名
        ├── ApkInstaller.java                          # Root/Shizuku 流式安装（兼容 Android 14-16 SELinux）
        ├── ApkFileProvider.java                       # APK 文件共享 Provider
        ├── GameDataManager.java                       # 游戏数据校验、差异包暂存、属主修复与诊断报告
        ├── PrivShell.java                             # Root / Shizuku 特权 Shell 封装
        ├── RepoManager.java                           # 仓库索引同步、镜像轮询、SHA-256 校验与自更新
        ├── SmaliAssembler.java                        # 本地 Smali 汇编模块
        ├── IoUtils.java                               # IO / Shell 转义工具类
        └── UiKit.java                                 # 轻量原生 UI 组件工具
```

---

## 📝 更新日志

### 2026-12-19 — `overlay-9.8.3-r4` & 换包助手 `v2.0.5`
- **修复誓约之戒/双戒礼盒图标裁切留白（`overlay-9.8.3-r4`）**：`props/ring` 与 `chargeicon/ringbox` 改为采用日服原生完整 `Sprite` 网格与无损贴图，解决仅替换贴图时被国服小尺寸多边形裁切、四周留白的问题。
- **修复 Android 14–16 未 Root Shizuku 写入新增文件白块（换包助手 `v2.0.5`）**：写入差异文件改用 `cp -rf` 并自动为 `shell(2000)` 属主的新增文件补齐 `0666` 权限，解决游戏进程因 `EACCES` 无法打开 `props/ring` 等新增资源导致白块的问题；「修复目录属主/嵌套」同步支持一键修复历史遗留权限。

### 2026-12-19 — `overlay-9.8.3-r3` & 换包助手 `v2.0.4`
- **新增 REQ-8**：恢复角色养成界面下架皮肤预览（仅功能还原版生效），新增仓库/商店誓约之戒（`props/ring`）与双戒礼盒（`chargeicon/ringbox`）原版图标还原，差异包内置 `localization.txt` 自动开启反和谐。
- **换包助手 `v2.0.2`～`v2.0.4`**：修复 Shizuku 13.1.5 `process hasn't exited` 异常、增加助手检测仓库自动更新、增加 Android 14–16 非 Root 下防止预先创建 `shell` 属主 `AssetBundles` 目录的安全拦截、支持自动同步写入 `files/localization.txt`。

### 2026-12-19 — `overlay-9.8.3-r2`
- **兼容 ALAS 自动重启登录**：调整 REQ-6，保留登录页右下角 `CRIWARE` 标识以匹配 ALAS `LOGIN_CHECK` 识别（其余底部黑条、四排提示文本、适龄提示与备案按钮仍保持隐藏）。

### 2026-12-16 — `overlay-9.8.3-r1` & 换包助手 `v2.0.0`～`v2.0.1`
- **动态 `dependencies` 清单修补（REQ-1/4）**：修复官方热更新覆盖 `AssetBundles/dependencies` 后导致新增载入图（`newloading/loading_06/07/09`）失效的问题，改为启动时在设备端按最新官方清单自动动态修补并缓存至 `dependencies_patched`。
- **通用动态 FanHX 探测（REQ-5）**：修复新增活动登录图（如 `loadingbg/login_261216`）未走反和谐的问题，统一支持 2/3 参调用与 `loadingbg_hx/` 归一化，自动探测并缓存任意新活动图的 `FanHX` 资源（详述见 [docs/hotfix_20261216_dynamic_manifest_and_fanhx.md](docs/hotfix_20261216_dynamic_manifest_and_fanhx.md)）。
- **换包助手 v2.0 架构重构**：模块化拆分为 10 个组件，新增手机端本地流式重打包与全版本 Android 兼容的 PKCS#8 + X.509 v1/v2/v3 签名、仓库版本同步与镜像加速。

---

## 🔧 构建依赖

- **Android NDK r27c**（`clang++` / `ld.lld`）
- **Python 3.11+** + `UnityPy`
- **JDK 17+**、`apktool`、`uber-apk-signer`
- 需自行准备官方正版 CN 9.8.3 安装包

---

## 🙏 致谢

- [JMBQ01/azurlan](https://github.com/JMBQ01/azurlan) — 签名反检测层来源
- [liusj5257/azurlane_anti_name](https://github.com/liusj5257/azurlane_anti_name) — 皮肤预览与誓约反和谐思路参考
- [AzurLaneTools/AzurLaneLuaScripts](https://github.com/AzurLaneTools/AzurLaneLuaScripts) — Lua 脚本结构参考
- 碧蓝航线 BWIKI（海事局）— 2020 愚人节誓约彩蛋舰船清单参考
