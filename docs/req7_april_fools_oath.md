# REQ-7：2020 愚人节特殊誓约动画还原与提前闪现 Bug 修复

- **实现位置**：`native/azurlane_fix.cpp`（`patch_special_propose` / `c_hook_ProposeUI_showPainting` / `c_hook_ProposeUI_ringOn`）。
- **功能还原**：
  - 客户端原生仍完整保留 `ui/proposehand_101`～`105` 五套特殊誓约资源，无需任何外部 AssetBundle。
  - 运行时通过 `pg.TimeMgr.GetInstance():CurrentSTimeDesc("%Y", true)` 动态拼接 `<YYYY>0401`，写入 `_G.SPECIAL_PROPOSE`（完整 85 位普通舰娘原立绘映射），实现**每年 4 月 1 日自动生效**。
- **官方原生 Bug 修复**：
  - 官方 `ProposeUI.lua` 在启用 `ringAnim` 之前会对 `ringCG` 执行 0→1 淡入（原本面向普通戒指），导致 `ProposeHand_101`～`105` 在等待玩家拖动前会提前闪现一次缠丝带状态。
  - 通过 Hook `ProposeUI.showPainting` 与 `ProposeUI.ringOn`，在 `wear` 动画开始前禁用 `ring` 的 `Image` 组件并在拖动瞬间重新启用，同时为 `101` 重置对象池复用后的 `hand` 透明度，彻底消除闪现。
