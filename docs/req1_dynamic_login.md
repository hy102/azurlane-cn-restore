# REQ-1：动态登录背景（JP 同期同步）

- **目标**：在国服客户端中恢复同期日服动态登录背景（`effect/loginbgjp_261119` + `loginmv20261119.cpk` / `loginloop20261119.cpk`）。
- **实现位置**：`native/azurlane_fix.cpp`（`patch_login_config` / `maybe_redirect_dependencies`）。
- **关键保护机制**：
  - 仅在 `libunity.so` 实际读取清单时定向至 `dependencies_patched`。
  - 通过 `dependencies_patched.meta` 记录基准大小，一旦官方热更新导致原始清单变化，自动跳过过期清单并安全回退静态登录图，防止游戏卡死。
