# REQ-8：养成界面皮肤预览、誓约之戒/礼盒图标还原与自动反和谐

## 1. 角色养成界面下架皮肤预览（仅功能还原版生效）

- **背景**：国服在 `ShipSkinProxy.InForbiddenSkinListAndHide` 中会对下架/受限皮肤返回 `true`，导致舰船详情 → 换装页无法预览对应皮肤。
- **实现方式**：在 `native/azurlane_fix.cpp` 的 Lua 运行时补丁中包装 `_G.ShipSkinProxy.InForbiddenSkinListAndHide`，对非隐藏展示逻辑返回 `false`，恢复养成界面下架皮肤预览能力。
- **冲突避让**：运行时启动阶段会检测安装包内是否存在外部 Mod 目录（`assets/arch/*`）；若已集成外部 Mod（其自带皮肤预览），自动跳过该钩子，避免重复 Hook 或行为冲突。

## 2. 仓库 / 背包 / 商店誓约之戒与双戒礼盒图标还原

- **还原资源**：
  - `AssetBundles/props/ring`：仓库、背包、商店「功能道具」中的「永恒礼盒 / 誓约之戒」图标；
  - `AssetBundles/chargeicon/ringbox`：商店「优惠礼包」中的双戒礼盒图标。
- **Sprite 网格处理（`overlay-9.8.3-r4` 修复）**：
  - 早期仅替换 `Texture2D` 时，因保留了国服原图的 `Sprite Tight Mesh` 多边形边界（`101.9×95.9`），导致日服原版戒盒图案四周被裁切留白；
  - 现改为直接使用日服原生完整 `Sprite` 网格与无损贴图（`props/ring` 完整 `119.8×128.0`，`chargeicon/ringbox` 完整 `220×220`），图标完整铺满图框且无二次压缩画质损失。

## 3. 自动反和谐（`files/localization.txt`）

- 差异文件包（`overlay-9.8.3-r3` 起）与换包助手内置包均已包含已将 `false` 改为 `true` 的 `localization.txt`；
- 通过换包助手写入差异文件时会自动同步到游戏目录 `files/localization.txt`，免去手动修改，并与 `REQ-5` 通用动态 LoadingBG 反和谐协同生效。
