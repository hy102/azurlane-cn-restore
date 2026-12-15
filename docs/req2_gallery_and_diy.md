# REQ-2：画廊与自选过场图补齐、排序修复与高清插图优选

- **目标**：
  1. 补全 CN 缺失的 20 条 `pg.gallery_config` 配置（`61 → 81` 张，完整包含日服 78 张 + 国服活动新增 3 张 `2001..2003`）。
  2. 克隆 9.8.x 模板字段（如 `lock_type=1`、`gain_by=1`），使画廊与自选过场图（`AttireLoadingPicPanel`）均完整显示 81 张插图。
  3. 在 C++ 侧排序后通过 `lua_rawseti` 写回 `pg.gallery_config.all`，绕过只读元表，彻底修复新增插图排在末尾的顺序错乱问题。
  4. 逐一比对国服与日服全部 81 张画廊插图，优选替换被和谐的 3 组插图（`bg_1`、`bg_8`、`bg_10` 及对应缩略图）。
- **实现位置**：`native/azurlane_fix.cpp`（`patch_gallery_config`）。
