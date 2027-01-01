# Gemini Space

**[English](./README.md) · [简体中文](./README.zh-CN.md)**

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](./LICENSE)
[![Node.js >= 22.19](https://img.shields.io/badge/node-%3E%3D22.19-339933.svg)](https://nodejs.org)

Self-hosted MCP server and real-time Trace companion (**Web Console / Browser Extension / Userscript / Android**) that connects Google Gemini directly to your local machine.

## Design Philosophy

- **Native Antigravity (`agy`) Tool Surface**: Instead of inventing another custom tool vocabulary, Gemini Space intentionally preserves the Antigravity (`agy`) tool schemas (`read_file`, `write_file`, `edit_file`, `run_command`, `manage_task`) with absolute paths and zero `open_workspace` ceremony—aligning directly with the tool distribution Gemini models are trained on.
- **High-Throughput Batching & Code Mode**: Adds parallel batch tools (`batch_search`, `quick_outline`, `read_slices`, `apply_edits`, `run_checks`) and an async JavaScript `execute` sandbox so multi-step local inspection collapses into a single round trip.
- **Built for Gemini Web Connector Realities**:
  - **Strict JSON Schema sanitization**: Automatically strips keywords rejected by Gemini Web Connectors.
  - **45-Second Smart Hold**: Bridges Gemini Web's ~60s RPC timeout by holding short commands inline and seamlessly handing off long jobs to `manage_task`.
  - **Subagent Isolation & OAuth Grace**: Soft `Mcp-Session-Id` queues isolate parallel Gemini Task subagents, while a 300s refresh-token rotation grace window prevents concurrent `401` races.
- **Passwordless ECDSA Device Auth & Safety Controls**: `/web/` and all Trace clients authenticate via ECDSA P-256 public keys (`~/.gemini-space/authorized_devices.json`) with optional **6-digit one-time pairing codes** (3-minute TTL, ECDSA proof-of-possession, brute-force auto-burn). Includes live throughput metrics (`tok/s`), MCP schema/instructions inspection, bidirectional `config.jsonc` editor, device revocation, history pruning, and a two-tap **Emergency Kill** switch.

## Using Gemini Space

### 1. Install & Initialize

Requires **Node.js `>= 22.19`** (built-in `node:sqlite`), `pnpm`, and an HTTPS tunnel to port `7676` (e.g., Cloudflare Tunnel or Tailscale Funnel).

```bash
git clone https://github.com/AClon314/gemini-workspace.git
cd gemini-workspace
pnpm install && pnpm build

./bin/gemini-space.js init --public-url https://your-domain.example
./bin/gemini-space.js doctor
./bin/gemini-space.js serve
```

> For production use, run `gemini-space serve` under `systemd --user` (Linux) or `launchd` (macOS).

### 2. Connect to Gemini

- **Gemini Web**: Open [gemini.google.com/customize/connectors](https://gemini.google.com/customize/connectors) → **+ Custom** → enter `https://your-domain.example/mcp` (leave Client ID/Secret blank) → approve using the Owner Password from `~/.gemini-space/auth.json`.
- **Gemini Desktop (Local stdio, no tunnel/OAuth)**: Add a Local MCP command pointing to `/abs/path/to/node /abs/path/to/gemini-workspace/bin/mcp-stdio.js`.

> [!WARNING]
> **Controlling multiple Gemini Space hosts?** Choose a distinct name for each connector when creating it (instead of keeping the default `Gemini Space`). The Gemini app does not support renaming a custom connector after creation—you would have to delete and re-add it.

## Using Gemini Trace

### Web Console (`/web/`)
1. Open `https://your-domain.example/web/` in your browser.
2. On the login screen, either add the browser's ECDSA P-256 public key PEM to `~/.gemini-space/authorized_devices.json` on the host, or enter a **6-digit pairing code** generated from an already-authorized Web Console.
3. Click **Sign in** to inspect live tool calls, edit `config.jsonc`, preview MCP schema/instructions, generate pairing codes, revoke devices, prune history, or trigger **Emergency Kill**.

### Browser Extension & Userscript
- Load `extensions/` as an unpacked extension (Chrome/Firefox) or install the script from `userscripts/` to show a real-time floating trace panel directly on `gemini.google.com`.

### Android App (`android/gemini-trace`)
1. Download the APK from [GitHub Releases](https://github.com/AClon314/gemini-workspace/releases) or build from `android/gemini-trace/`.
2. Enter your `https://` server URL and tap **Start** (non-local `http://` is blocked by default for security; an explicit Danger Zone override is available in Advanced Settings for isolated LAN debugging):
   - If **Shizuku** is running but not yet authorized, the app requests Android's native Shizuku permission dialog first (stopping cleanly if denied) before enabling Accessibility automatically and launching Gemini.
   - If Shizuku is not running, the app launches Shizuku (if installed) or opens Android Accessibility Settings with **Gemini Trace** highlighted.
   - If the device is not yet authorized on the server, a **Pairing Dialog** pops up automatically: enter a **6-digit one-time pairing code** from the Web Console (**Devices & Data Maintenance → Generate Pairing Code**) to pair and retry immediately, or copy the Public Key PEM for manual setup.

## FAQ

**The connector disconnected after a server restart—how do I reconnect?**
Mention your connector's `@name` (by default `@Gemini Space`) in your next Gemini message to re-activate it.

**Connector registration fails with "We had trouble connecting".**
Verify your HTTPS tunnel reaches local port `7676`, `doctor` passes, and you haven't registered two different custom connectors on the same hostname (Google binds OAuth state per hostname).

**The Android floating overlay doesn't appear over Gemini.**
Check that **Gemini Trace** is enabled in Android Accessibility Settings and that the device's ECDSA public key is listed in `~/.gemini-space/authorized_devices.json`.

**How do I stop a stuck or runaway local command?**
Use the two-tap **Emergency Kill** button in the `/web/` console or the Android Trace drawer to immediately terminate all running shell tasks.

**How do I clean up old logs or remove a lost device?**
Open the **Devices & Data Maintenance** panel in `/web/` to prune records older than *X* days (`0` clears all + `VACUUM`) or revoke any ECDSA device key (immediately invalidating its active sessions).

## Development & Contributing

For repository architecture, build/test commands, Android build steps, and contributor guidelines, see [AGENTS.md](AGENTS.md).

## License & Acknowledgements

Licensed under the [MIT License](./LICENSE). Built with foundations from [devspace](https://github.com/Waishnav/devspace) and batch tools adapted from [INK-Q/agy-fast](https://github.com/INK-Q/agy-fast).
