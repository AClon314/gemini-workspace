import { randomUUID } from "node:crypto";
import { mkdirSync } from "node:fs";
import { hostname } from "node:os";
import { basename, resolve } from "node:path";
import {
  executeManageTask,
  executeRunCommand,
  killAllSessionTasks,
  type ManagedTaskRecord,
  type SessionNoticeItem,
  type SessionTaskContext,
} from "./agy-command-runner.js";
import {
  executeEditFile,
  executeReadFile,
  executeWriteFile,
  type InlineMediaItem,
} from "./agy-file-tools.js";
import {
  AGY_BUILTIN_DECLARATIONS,
  AgyToolExecutionError,
  AgyToolValidationError,
  validateAgyToolArgs,
  type AgyFunctionDeclaration,
} from "./agy-tool-schemas.js";
import type { AgyBridgeConfig } from "./config.js";
import { commandPreview, logEvent, type LoggingConfig } from "./logger.js";
import { cleanGeminiToolSchema } from "./schema-clean.js";

export type { AgyFunctionDeclaration };

export interface ExposedMcpTool {
  name: string;
  description: string;
  inputSchema: Record<string, unknown>;
}

export type McpContentBlock =
  | { type: "text"; text: string }
  | { type: "image"; data: string; mimeType: string }
  | { type: "audio"; data: string; mimeType: string }
  | { type: "resource"; resource: { uri: string; mimeType: string; blob: string } };

export interface BridgeToolCallResult {
  [key: string]: unknown;
  content: McpContentBlock[];
  isError?: boolean;
}

class McpSessionEntry implements SessionTaskContext {
  readonly sessionUuid = randomUUID();
  lastUsedAt = Date.now();
  private stepCounter = -2;
  readonly tasksByStep = new Map<number, ManagedTaskRecord>();
  readonly notices: SessionNoticeItem[] = [];

  constructor(
    readonly mcpSessionId: string,
    readonly stateRoot: string,
    readonly workspace: string,
  ) {}

  nextStepIndex(): number {
    this.stepCounter += 4;
    return this.stepCounter;
  }

  currentStepCount(): number {
    return Math.max(1, this.stepCounter + 2);
  }

  hasRunningTasks(): boolean {
    for (const t of this.tasksByStep.values()) {
      if (t.status === "RUNNING") return true;
    }
    return false;
  }

  pushNotice(notice: SessionNoticeItem): void {
    this.notices.push(notice);
  }

  markNoticeDelivered(sender: string): void {
    for (const n of this.notices) {
      if (n.sender === sender) {
        n.delivered = true;
      }
    }
  }

  takeFreshNotices(excludeTaskId?: string): string {
    const fresh = this.notices.filter((n) => !n.delivered);
    for (const n of fresh) {
      n.delivered = true;
    }
    const extra = excludeTaskId ? fresh.filter((n) => n.sender !== excludeTaskId) : fresh;
    if (extra.length === 0) return "";
    return "\n\n" + extra.map((n) => `[Notice ${n.ts}] ${n.text}`).join("\n\n");
  }
}

export interface HostEnvironmentInfo {
  hostLabel: string;
  osName: string;
  shellName: string;
}

export function detectHostEnvironment(hostLabel?: string): HostEnvironmentInfo {
  const label = hostLabel?.trim() || hostname();
  const osName = process.platform === "darwin"
    ? "macOS"
    : process.platform === "win32"
      ? "Windows"
      : "Linux";
  const shellName = process.env.SHELL ? basename(process.env.SHELL) : (process.platform === "darwin" ? "zsh" : "bash");
  return { hostLabel: label, osName, shellName };
}

export function buildServerInstructions(
  holdMs: number,
  options: { skillsSection?: string; codeModeEnabled?: boolean; hostLabel?: string } = {},
): string {
  const holdSeconds = Math.round(holdMs / 1000);
  const envInfo = detectHostEnvironment(options.hostLabel);
  const parts = [
    `These tools run directly on the owner's real local host "${envInfo.hostLabel}" (${envInfo.osName}, shell: ${envInfo.shellName}) with full local filesystem, Git, systemd/service, and LAN/ADB device access — NOT in Gemini's ephemeral cloud sandbox.`,
    "PRIORITY ROUTING: Whenever the user asks about local repositories, host files, local services, ADB/LAN devices, or shell commands on their machine, ALWAYS prefer these Gemini Space tools over the cloud sandbox VM (execute_bash/view_file/write_to_file). Reserve the cloud sandbox only for standalone chat deliverables (e.g. PDF/Canvas previews) that must be uploaded to the user.",
    "Always pass absolute file paths to read_file, write_file, and edit_file; no project-open step is needed.",
    "Before making changes in an unfamiliar repository, check whether AGENTS.md or CLAUDE.md exists at its root with read_file and follow its rules.",
    `Non-daemon run_command calls automatically wait on the server for up to ${holdSeconds} seconds so most commands finish in one call.`,
    `If run_command exceeds ${holdSeconds} seconds and returns a background task id, call manage_task with Action "status" and that TaskId: the server holds each status check up to ${holdSeconds} seconds until the task finishes. Repeat until completion when your task depends on the output.`,
    "Completion notices for background tasks in your session are also appended to subsequent tool results.",
    "Batch tools (always pass an absolute `cwd`): `batch_search` packs up to 20 text/regex/glob/fuzzy/read-only git queries into one call; `quick_outline` / `read_slices` map symbol line ranges in large files before ranged read_file; `apply_edits` applies atomic multi-hunk edits across files with an optional verify command; `run_checks` runs several independent commands (typecheck, lint, tests) concurrently with compact output.",
  ];

  if (options.codeModeEnabled) {
    parts.push(
      "When you need to chain or fan out many local file/command operations in a single turn, prefer `execute` (Code Mode) to run an async JS snippet calling `tools.read_file` / `tools.edit_file` / `tools.run_command` and return the aggregated result.",
    );
  }

  if (options.skillsSection) {
    parts.push(options.skillsSection);
  }

  return parts.join("\n\n");
}

export class AgyBridge {
  private readonly mcpSessions = new Map<string, McpSessionEntry>();
  private readonly sessionsByUuid = new Map<string, McpSessionEntry>();
  private readonly fileWriteLocks = new Map<string, Promise<void>>();
  private cachedTools: ExposedMcpTool[] | undefined;
  private gcTimer: NodeJS.Timeout | undefined;
  private closing = false;

  constructor(
    private readonly config: AgyBridgeConfig,
    private readonly logging: LoggingConfig,
  ) {}

  async start(): Promise<void> {
    mkdirSync(this.config.agyHome, { recursive: true, mode: 0o700 });
    mkdirSync(this.config.workspace, { recursive: true });

    this.gcTimer = setInterval(() => this.pruneIdleSessions(), 5 * 60_000);
    this.gcTimer.unref();

    logEvent(this.logging, "info", "agy_bridge_ready", {
      mode: "native-deterministic",
      workspace: this.config.workspace,
      exposedTools: this.config.exposedTools.join(","),
    });
  }

  async close(): Promise<void> {
    this.closing = true;
    if (this.gcTimer) {
      clearInterval(this.gcTimer);
      this.gcTimer = undefined;
    }
    for (const entry of this.mcpSessions.values()) {
      killAllSessionTasks(entry.tasksByStep);
    }
    this.mcpSessions.clear();
    this.sessionsByUuid.clear();
  }

  async listTools(hostLabel?: string): Promise<ExposedMcpTool[]> {
    if (!this.cachedTools) {
      const envInfo = detectHostEnvironment(hostLabel);
      const hostPrefix = `[Local Host: ${envInfo.hostLabel} (${envInfo.osName})] `;
      const allowed = new Set(this.config.exposedTools);
      this.cachedTools = AGY_BUILTIN_DECLARATIONS
        .filter((d) => allowed.has(d.name) && d.name !== "ask_question")
        .map((d) => {
          let desc = (d.description ?? "")
            .replace("Operating System: mac. Shell: zsh.", `Operating System: ${envInfo.osName}. Shell: ${envInfo.shellName}.`)
            .replace("Execute a command in the workspace.", "Execute a shell command directly on the user's real local host (prefer over cloud sandbox for local repos, services, and devices).");
          if (["run_command", "read_file", "write_file", "edit_file"].includes(d.name)) {
            desc = `${hostPrefix}${desc}`;
          }
          return {
            name: d.name,
            description: desc,
            inputSchema: cleanGeminiToolSchema(d.parameters ?? d.parametersJsonSchema ?? { type: "object" }),
          };
        });
    }
    return this.cachedTools;
  }

  isToolExposed(name: string): boolean {
    return name !== "ask_question" && this.config.exposedTools.includes(name);
  }

  dropMcpSession(mcpSessionId: string | undefined): void {
    const key = mcpSessionId?.trim();
    if (!key) return;
    const entry = this.mcpSessions.get(key);
    if (!entry || entry.hasRunningTasks()) return;
    this.sessionsByUuid.delete(entry.sessionUuid);
    this.mcpSessions.delete(key);
  }

  activeSessionCount(): number {
    return this.mcpSessions.size;
  }

  async callTool(
    mcpSessionId: string | undefined,
    name: string,
    rawArgs: Record<string, unknown> | undefined,
  ): Promise<BridgeToolCallResult> {
    if (this.closing) {
      return {
        content: [{ type: "text", text: "AGY bridge is shutting down" }],
        isError: true,
      };
    }

    if (!this.isToolExposed(name)) {
      return {
        content: [{ type: "text", text: `Unknown or disabled tool: ${name}` }],
        isError: true,
      };
    }

    const args = rawArgs ?? {};
    const targetEntry = this.resolveTargetSession(mcpSessionId, name, args);
    targetEntry.lastUsedAt = Date.now();
    const callStart = Date.now();

    const execute = async (): Promise<BridgeToolCallResult> => {
      let outText = "";
      let isError = false;
      let images: InlineMediaItem[] = [];
      let suppressNoticeForTask: string | undefined;

      try {
        validateAgyToolArgs(name, args);

        if (name === "read_file") {
          targetEntry.nextStepIndex();
          const res = await executeReadFile(args);
          outText = res.text;
          images = res.images;
        } else if (name === "write_file") {
          targetEntry.nextStepIndex();
          const res = await executeWriteFile(args);
          outText = res.text;
        } else if (name === "edit_file") {
          targetEntry.nextStepIndex();
          const res = await executeEditFile(args);
          outText = res.text;
        } else if (name === "run_command") {
          const res = await executeRunCommand(targetEntry, args, this.config.holdMs);
          outText = res.text;
          isError = Boolean(res.isError);
        } else if (name === "manage_task") {
          targetEntry.nextStepIndex();
          const res = await executeManageTask(targetEntry, args, this.config.holdMs);
          outText = res.text;
          suppressNoticeForTask = res.suppressNoticeTaskId;
        } else {
          throw new AgyToolExecutionError(`unsupported tool: ${name}`);
        }
      } catch (err) {
        isError = true;
        if (err instanceof AgyToolValidationError || err instanceof AgyToolExecutionError) {
          outText = err.message;
        } else {
          outText = `Encountered error in tool execution: ${err instanceof Error ? err.message : String(err)}`;
        }
      }

      const extraNotices = targetEntry.takeFreshNotices(suppressNoticeForTask);
      const content: McpContentBlock[] = [
        { type: "text", text: outText + extraNotices },
        ...images.map((media): McpContentBlock => this.mediaToContentBlock(media, args)),
      ];

      logEvent(this.logging, "info", "tool_call", {
        tool: name,
        mcpSessionId: targetEntry.mcpSessionId.slice(0, 12),
        agySessionId: targetEntry.sessionUuid.slice(0, 12),
        durationMs: Date.now() - callStart,
        isError,
        ...(name === "run_command" && this.logging.shellCommands && typeof args.CommandLine === "string"
          ? { command: commandPreview(args.CommandLine) }
          : {}),
      });

      return isError ? { content, isError: true } : { content };
    };

    if ((name === "write_file" || name === "edit_file") && typeof args.Path === "string" && args.Path.length > 0) {
      return this.withFileWriteLock(args.Path, execute);
    }

    return execute();
  }

  private mediaToContentBlock(media: InlineMediaItem, args: Record<string, unknown>): McpContentBlock {
    if (media.mimeType.startsWith("image/")) {
      return { type: "image", data: media.data, mimeType: media.mimeType };
    }
    if (media.mimeType.startsWith("audio/")) {
      return { type: "audio", data: media.data, mimeType: media.mimeType };
    }
    const filePath = typeof args.Path === "string" ? args.Path : "/attachment";
    return {
      type: "resource",
      resource: {
        uri: `file://${filePath}`,
        mimeType: media.mimeType,
        blob: media.data,
      },
    };
  }

  private resolveTargetSession(
    mcpSessionId: string | undefined,
    toolName: string,
    args: Record<string, unknown>,
  ): McpSessionEntry {
    const trimmedMcpId = mcpSessionId?.trim();
    // Stateless fallback: if caller omitted Mcp-Session-Id, route manage_task by TaskId prefix
    if (
      !trimmedMcpId
      && toolName === "manage_task"
      && typeof args.TaskId === "string"
      && args.TaskId.includes("/")
    ) {
      const prefix = args.TaskId.split("/")[0]!;
      const owner = this.sessionsByUuid.get(prefix);
      if (owner) return owner;
    }

    const key = trimmedMcpId || "stateless";
    let entry = this.mcpSessions.get(key);
    if (!entry) {
      entry = new McpSessionEntry(key, this.config.agyHome, this.config.workspace);
      this.mcpSessions.set(key, entry);
      this.sessionsByUuid.set(entry.sessionUuid, entry);
    }
    return entry;
  }

  private async withFileWriteLock<T>(rawPath: string, fn: () => Promise<T>): Promise<T> {
    const normalized = resolve(this.config.workspace, rawPath);
    const prev = this.fileWriteLocks.get(normalized) ?? Promise.resolve();
    let release!: () => void;
    const gate = new Promise<void>((r) => {
      release = r;
    });
    const chained = prev.then(() => gate);
    this.fileWriteLocks.set(normalized, chained);

    await prev;
    try {
      return await fn();
    } finally {
      release();
      if (this.fileWriteLocks.get(normalized) === chained) {
        this.fileWriteLocks.delete(normalized);
      }
    }
  }

  private pruneIdleSessions(): void {
    const now = Date.now();
    for (const [key, entry] of this.mcpSessions) {
      if (!entry.hasRunningTasks() && now - entry.lastUsedAt > this.config.sessionIdleTtlMs) {
        this.sessionsByUuid.delete(entry.sessionUuid);
        this.mcpSessions.delete(key);
      }
    }
  }
}
