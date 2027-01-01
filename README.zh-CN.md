# Gemini Space

**[English](./README.md) · [简体中文](./README.zh-CN.md)**

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](./LICENSE)
[![Node.js >= 22.19](https://img.shields.io/badge/node-%3E%3D22.19-339933.svg)](https://nodejs.org)

自托管的本地 MCP 服务端与实时追踪套件（**Web 控制台 / 浏览器扩展 / 油猴脚本 / Android 悬浮窗**），让 Google Gemini 直接安全地操作你的本机环境。

## 设计思路

- **保留原生 Antigravity（`agy`）工具面以匹配模型训练语料**：与其发明一套全新工具协议，Gemini Space 刻意保留 Antigravity 的原生工具 Schema（`read_file`、`write_file`、`edit_file`、`run_command`、`manage_task`），使用绝对路径、免去 `open_workspace` 仪式，与 Gemini 模型后训练分布高度一致。
- **高吞吐批处理与 Code Mode**：补充并行批处理工具（`batch_search`、`quick_outline`、`read_slices`、`apply_edits`、`run_checks`）与异步 JS `execute` 执行环境，将多步代码检索与校验压缩到单次工具调用。
- **针对 Gemini Web Connector 限制深度适配**：
  - **严格 JSON Schema 清洗**：自动剔除 Gemini Web Connector 不支持的 Schema 关键字。
  - **45 秒智能 Hold**：规避约 60 秒的 RPC 硬超时，短命令一次返回，长任务无缝转交 `manage_task` 续轮询。
  - **多子代理隔离与 OAuth 宽限期**：按 `Mcp-Session-Id` 软隔离并发 Gemini Task 子代理队列，并提供 300 秒 Refresh Token 轮换宽限期，防止并发刷新触发 `401`。
- **ECDSA P-256 无密码设备鉴权与安全控制**：`/web/` 与各端 Trace 客户端统一使用 ECDSA P-256 公钥鉴权（`~/.gemini-space/authorized_devices.json`），支持 **6 位一次性临时配对码**（3 分钟有效、私钥所有权签名校验、防爆破自动销毁）；内置服务端 `tok/s` 统计、MCP Schema/Instructions 实时预览、双向 `config.jsonc` 配置编辑、设备撤销、历史清理以及二次确认的**紧急终止**按钮。

## 使用 Gemini Space

### 1. 安装与初始化

需要 **Node.js `>= 22.19`**（内置 `node:sqlite`）、`pnpm` 以及指向本机 `7676` 端口的 HTTPS 隧道（如 Cloudflare Tunnel 或 Tailscale Funnel）。

```bash
git clone https://github.com/AClon314/gemini-workspace.git
cd gemini-workspace
pnpm install && pnpm build

./bin/gemini-space.js init --public-url https://your-domain.example
./bin/gemini-space.js doctor
./bin/gemini-space.js serve
```

> 建议在 Linux 使用 `systemd --user`、在 macOS 使用 `launchd` 将 `gemini-space serve` 作为后台服务运行。

### 2. 连接到 Gemini

- **Gemini Web**：打开 [gemini.google.com/customize/connectors](https://gemini.google.com/customize/connectors) → 点击 **+ Custom** → 填写 `https://your-domain.example/mcp`（Client ID / Secret 留空）→ 使用 `~/.gemini-space/auth.json` 中的 Owner Password 完成授权。
- **Gemini 桌面端（本地 stdio，无需隧道与 OAuth）**：在 Local MCP 中配置 `/绝对路径/node /绝对路径/gemini-workspace/bin/mcp-stdio.js`。

> [!WARNING]
> **需要同时控制多台 Gemini Space 主机？** 请在创建连接器时就为每台主机起不同的名字（不要全部保留默认的 `Gemini Space`）。Gemini App 目前**不支持修改已有连接器的名称**，创建后只能删除重加。

## 使用 Gemini Trace

### Web 控制台（`/web/`）
1. 浏览器访问 `https://your-domain.example/web/`。
2. 在登录页将浏览器生成的 ECDSA P-256 公钥 PEM 加入本机 `~/.gemini-space/authorized_devices.json`，或直接输入已有 Web 控制台生成的 **6 位临时配对码**完成配对登录。
3. 登录后即可实时查看工具调用、双向编辑 `config.jsonc`、预览 MCP Schema/Instructions、生成新设备配对码、撤销设备、清理历史数据或触发**紧急终止**。

### 浏览器扩展与油猴脚本
- 加载 `extensions/`（Chrome/Firefox）或安装 `userscripts/` 中的脚本，即可在 `gemini.google.com` 页面直接显示实时追踪面板。

### Android 客户端（`android/gemini-trace`）
1. 从 [GitHub Releases](https://github.com/AClon314/gemini-workspace/releases) 下载 APK，或自行编译 `android/gemini-trace/`。
2. 填写 `https://` 服务端地址并点击**一键启动**（出于安全保护，非本地地址默认禁止明文 `http://`；仅限隔离内网调试时可在高级设置「危险区域」中显式开启）：
   - 若 **Shizuku** 正在运行但尚未授权，会优先弹出安卓原生 Shizuku 权限申请弹窗（拒绝则直接停止）；授权后自动开启无障碍并拉起 Gemini。
   - 若 Shizuku 未运行，则优先拉起 Shizuku（若已安装）或跳转系统无障碍设置并高亮 **Gemini Trace**。
   - 若当前设备尚未在服务端授权，会自动弹出**配对授权弹窗**：输入 Web 控制台（**Devices & Data Maintenance → Generate Pairing Code**）生成的 **6 位一次性配对码**即可完成配对并自动重试，也支持复制公钥 PEM 手动添加。

## 常见问题

**重启服务端后连接器断联了怎么办？**
在下一条发给 Gemini 的消息中 `@连接器名称`（默认为 `@Gemini Space`）即可重新激活连接器。

**添加自定义连接器时提示「We had trouble connecting」？**
请确认 HTTPS 隧道已正确转发至 `7676`、`gemini-space doctor` 检查通过，且不要在同一个域名下绑定两个不同的自定义连接器（Google 按域名绑定 OAuth 账号状态）。

**Android 端打开 Gemini 后没有出现右上角悬浮窗？**
请确认系统无障碍设置中已开启 **Gemini Trace**，且该设备的 ECDSA 公钥已加入本机 `~/.gemini-space/authorized_devices.json`。

**如何紧急停止卡住或误执行的本机命令？**
在 `/web/` 控制台或 Android 追踪抽屉中连续点击两次**紧急终止**按钮，即可立刻终止所有正在运行的 Shell 任务。

**如何清理历史记录或撤销某台设备的授权？**
在 `/web/` 控制台展开 **Devices & Data Maintenance** 面板，可按天数清理旧数据（填 `0` 清空全部并执行 `VACUUM`）或撤销指定 ECDSA 设备密钥（立即失效其活跃会话）。

## 开发与贡献

项目架构、构建与测试命令、Android 编译方式及开发规范请参阅 [AGENTS.md](AGENTS.md)。

## 许可与致谢

基于 [MIT License](./LICENSE) 开源。OAuth 2.1 SQLite 基础参考自 [devspace](https://github.com/Waishnav/devspace)，批处理工具适配自 [INK-Q/agy-fast](https://github.com/INK-Q/agy-fast)。
