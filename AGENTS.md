# AGENTS.md — Gemini Space Development Guide

Concise reference for developing, testing, and maintaining **Gemini Space** (MCP server + Web Console) and **Gemini Trace** (Browser Extension, Userscript, and Android companion).

## Architecture

- **MCP & AGY Tool Engine (`src/`)**
  - `src/agy-tool-schemas.ts`, `src/agy-file-tools.ts`, `src/agy-command-runner.ts`, `src/agy-bridge.ts`: Deterministic Node.js implementation of Antigravity (`agy`) tools (`read_file`, `write_file`, `edit_file`, `run_command`, `manage_task`) with per-`Mcp-Session-Id` isolation and a 45s smart hold.
  - `src/fast-tools/`: Vendored high-throughput batch tools (`batch_search`, `quick_outline`, `read_slices`, `apply_edits`, `run_checks`) tuned to a 45s budget for Gemini Web.
  - `src/code-mode.ts`: Async JavaScript batch execution (`execute`, `poll_execution`, `cancel_execution`).
  - `src/skills.ts`: Auto-discovers `SKILL.md` files and injects them into MCP `instructions`.
  - `src/schema-clean.ts`: Strips JSON Schema keywords rejected by Gemini Web Connectors (`$schema`, `additionalProperties`, `$defs`, `const`, >32-bit bounds).
  - `src/server.ts`, `src/stdio-server.ts`: HTTP+OAuth and local stdio MCP entrypoints.
- **Auth, Persistence & Web Console (`src/`)**
  - `src/oauth-provider.ts`, `src/oauth-store.ts`: Single-owner OAuth 2.1 with SHA-256 SQLite token storage and 300s refresh-token rotation grace.
  - `src/device-auth.ts`: ECDSA P-256 challenge-response device authentication (`~/.gemini-space/authorized_devices.json`, auto-reloaded by `mtimeMs`).
  - `src/activity-store.ts`: SQLite (`node:sqlite`) call history, throughput metrics, and retention pruning (`pruneOlderThanDays` + `VACUUM`).
  - `src/activity-web.ts`: Zero-build `/web/` console and Trace API (gzip `/api/calls`, `/api/kill-all`, `/api/mcp/inspect`, `/api/devices`, `/api/prune`).
- **Gemini Trace Clients**
  - `extensions/` & `userscripts/`: Browser overlay clients for `gemini.google.com`.
  - `android/gemini-trace/`: Kotlin Android app using `AccessibilityService` overlay, Shizuku auto-enable, Android Keystore ECDSA P-256 auth, and dual-stack HTTP.
  - `packages/i18n/locales/`: Shared i18n strings (keep in sync with `android/gemini-trace/app/src/main/assets/i18n/`).

## Build, Test & Verification

```bash
# Server (Node.js >= 22.19, pnpm)
pnpm install
pnpm typecheck
pnpm build
pnpm test                     # node:test + node:sqlite

# Android APK
cd android/gemini-trace && ./gradlew assembleDebug

# Secret scanning (required before every commit)
gitleaks detect --source . --no-git --redact
```

## Development Conventions & Gotchas

- **Keep `agy` tool schemas stable**: Avoid renaming or restructuring core `agy` tool parameters unless necessary; their exact shape matches Gemini's post-training distribution.
- **Gemini Web RPC constraints**: Keep blocking tool calls under `45s` (below Gemini Web's ~60s hard deadline) and never emit unsupported JSON Schema keywords.
- **Runtime state isolation**: All runtime configs, SQLite DBs, OAuth tokens, and authorized device keys live in `~/.gemini-space/` (`0600` for key/auth files). Never commit `.env`, secrets, host-specific IPs, or device serials.
- **Restarting the service from an active MCP session**: Schedule restarts asynchronously (e.g., `systemd-run --user --on-active=1s -- systemctl --user restart gemini-space.service`) so the current tool response returns cleanly before the process exits.
- **Git hygiene**: Run `gitleaks` and tests before committing; keep commits scoped and atomic.
- **Versioning (synced server + APK)**: Keep `package.json` `version` and Android `versionName` in sync (starting at `1.1.0`, `versionCode` = `major*100 + minor*10 + patch`, e.g. `110` for `1.1.0`). Use patch bumps (`1.1.1`, `1.1.2`, …) for non-breaking fixes/enhancements and minor bumps (`1.2.0`) for breaking changes.

## User Documentation

For installation, Gemini Web / Trace usage, FAQ, and design philosophy, see [README.md](README.md) ([简体中文](README.zh-CN.md)).
