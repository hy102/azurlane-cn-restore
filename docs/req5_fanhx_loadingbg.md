# REQ-5：反和谐 LoadingBG 映射与切图卡顿修复

- **现象**：在 `localization.txt` 中将配置改为 `true` 开启反和谐后，加载页点击切图无法正常切换，且可能卡顿或卡在更新页。
- **实现位置**：`native/azurlane_fix.cpp`（`c_hook_LoadSpriteAsync` / `c_hook_LoadSprite` / `c_hook_PoolMgr_LoadAsset`）。
- **核心逻辑**：
  - 检测到 `not HXSet.isHx()` 时激活 21 张 `loadingbg/* → Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/*.jpg` 静态映射表。
  - 使用 `lua_call(L, nargs, LUA_MULTRET)` 透明转发，完整保留原函数异常传播语义。
