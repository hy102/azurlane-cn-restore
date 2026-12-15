# REQ-6：登录页 UI 精简与经典旧版 Logo

- **实现位置**：`native/azurlane_fix.cpp`（`hide_login_bottom_nodes` / `c_hook_LoginScene_didEnter`）。
- **调整内容**：
  - 隐藏底部无实际功能的遮挡节点：`background/info`、`adapt/age`、`adapt/filingBtn`、`adapt/criware`。
  - 调整功能按钮底色透明度：`adapt/current_server`（`0.35`）、`opBtn` / `private_btn` / `Licence_btn` / `repair_button`（`0.42`），保留文字与图标清晰度。
  - 替换 `clutter/logo` 为经典蓝白舰娘剪影 + 飞机旧版 Logo。
