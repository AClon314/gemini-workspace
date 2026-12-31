import type { ActivityCallRecord, ActivitySessionSummary } from "./types.js";

export type SubagentLaneStatus = "running" | "error" | "ok";

export interface SubagentLane {
  mcpSessionId: string;
  shortId: string;
  status: SubagentLaneStatus;
  runningCount: number;
  errorCount: number;
  callCount: number;
  firstToolSummary: string;
  latestToolSummary: string;
  startedAt: string;
  lastActivityAt: string;
  elapsedMs: number;
  isActiveWindow: boolean;
  calls: ActivityCallRecord[];
}

export interface SubagentClusterSummary {
  lanes: SubagentLane[];
  activeLanes: SubagentLane[];
  concurrentCount: number;
  runningSessionCount: number;
  runningCallCount: number;
  focusedSessionId: string | null;
  isPinned: boolean;
}

export const DEFAULT_ACTIVE_WINDOW_MS = 5 * 60 * 1_000;
export const DEFAULT_CONCURRENT_WINDOW_MS = 90 * 1_000;

export function formatShortSessionId(mcpSessionId: string): string {
  if (!mcpSessionId || mcpSessionId === "stateless") return "stateless";
  return mcpSessionId.slice(0, 8);
}

export function summarizeToolCall(tool: string, argsJson: string): string {
  const hint = extractPrimaryArgHint(argsJson);
  if (!hint) return tool;
  return `${tool} · ${hint}`;
}

export function extractPrimaryArgHint(argsJson: string): string {
  if (!argsJson || argsJson === "{}") return "";
  let parsed: unknown;
  try {
    parsed = JSON.parse(argsJson);
  } catch {
    return truncate(argsJson.trim(), 56);
  }

  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    return truncate(String(parsed ?? ""), 56);
  }

  const obj = parsed as Record<string, unknown>;
  const priorityKeys = [
    "Path",
    "path",
    "TargetFile",
    "CommandLine",
    "command",
    "toolSummary",
    "pattern",
    "query",
    "cwd",
    "TaskId",
    "Action",
  ];

  for (const key of priorityKeys) {
    const val = obj[key];
    if (typeof val === "string" && val.trim()) {
      const cleaned = key === "Path" || key === "path" || key === "TargetFile" || key === "cwd"
        ? shortenPath(val.trim())
        : val.trim().replace(/\s+/g, " ");
      return truncate(cleaned, 56);
    }
  }

  if (Array.isArray(obj.queries) && obj.queries.length > 0) {
    const first = obj.queries[0] as Record<string, unknown> | undefined;
    const firstPat = typeof first?.pattern === "string" ? first.pattern : "";
    const suffix = obj.queries.length > 1 ? ` (+${obj.queries.length - 1})` : "";
    return truncate(`${firstPat || `${obj.queries.length} queries`}${suffix}`, 56);
  }

  if (Array.isArray(obj.edits) && obj.edits.length > 0) {
    const first = obj.edits[0] as Record<string, unknown> | undefined;
    const firstPath = typeof first?.path === "string" ? shortenPath(first.path) : `${obj.edits.length} files`;
    const suffix = obj.edits.length > 1 ? ` (+${obj.edits.length - 1})` : "";
    return truncate(`${firstPath}${suffix}`, 56);
  }

  if (Array.isArray(obj.commands) && obj.commands.length > 0) {
    return `${obj.commands.length} checks`;
  }

  if (Array.isArray(obj.paths) && obj.paths.length > 0) {
    const firstPath = typeof obj.paths[0] === "string" ? shortenPath(obj.paths[0]) : "";
    const suffix = obj.paths.length > 1 ? ` (+${obj.paths.length - 1})` : "";
    return truncate(`${firstPath || `${obj.paths.length} paths`}${suffix}`, 56);
  }

  if (typeof obj.code === "string" && obj.code.trim()) {
    return truncate(obj.code.trim().split("\n")[0] ?? "script", 48);
  }

  const keys = Object.keys(obj);
  return keys.length > 0 ? truncate(keys.slice(0, 3).join(", "), 48) : "";
}

export function clusterSubagentLanes(params: {
  calls: ActivityCallRecord[];
  sessions: ActivitySessionSummary[];
  pinnedSessionId: string | null;
  nowMs?: number;
  activeWindowMs?: number;
  concurrentWindowMs?: number;
}): SubagentClusterSummary {
  const nowMs = params.nowMs ?? Date.now();
  const activeWindowMs = params.activeWindowMs ?? DEFAULT_ACTIVE_WINDOW_MS;
  const concurrentWindowMs = params.concurrentWindowMs ?? DEFAULT_CONCURRENT_WINDOW_MS;

  const callsBySession = new Map<string, ActivityCallRecord[]>();
  for (const call of params.calls) {
    const key = call.mcpSessionId || "stateless";
    const list = callsBySession.get(key);
    if (list) {
      list.push(call);
    } else {
      callsBySession.set(key, [call]);
    }
  }

  const sessionMap = new Map<string, ActivitySessionSummary>();
  for (const summary of params.sessions) {
    sessionMap.set(summary.mcpSessionId, summary);
  }
  for (const key of callsBySession.keys()) {
    if (!sessionMap.has(key)) {
      const list = callsBySession.get(key)!;
      sessionMap.set(key, {
        mcpSessionId: key,
        callCount: list.length,
        errorCount: list.filter((c) => c.isError || c.status === "error").length,
        runningCount: list.filter((c) => c.status === "running").length,
        lastCallAt: list[0]?.updatedAt ?? list[0]?.createdAt ?? new Date(nowMs).toISOString(),
      });
    }
  }

  const lanes: SubagentLane[] = [];

  for (const [sessionId, summary] of sessionMap.entries()) {
    const sessionCalls = (callsBySession.get(sessionId) ?? [])
      .slice()
      .sort((a, b) => b.id - a.id);

    const runningCount = sessionCalls.length > 0
      ? sessionCalls.filter((c) => c.status === "running").length
      : summary.runningCount;
    const errorCount = sessionCalls.length > 0
      ? sessionCalls.filter((c) => c.status === "error" || c.isError).length
      : summary.errorCount;
    const callCount = Math.max(summary.callCount, sessionCalls.length);

    const oldestCall = sessionCalls[sessionCalls.length - 1];
    const newestCall = sessionCalls[0];

    const startedAt = oldestCall?.createdAt ?? summary.lastCallAt;
    const lastActivityAt = newestCall?.updatedAt ?? newestCall?.createdAt ?? summary.lastCallAt;

    const startedMs = Date.parse(startedAt);
    const lastMs = Date.parse(lastActivityAt);
    const isRunning = runningCount > 0;
    const endMs = isRunning ? nowMs : (Number.isFinite(lastMs) ? lastMs : nowMs);
    const elapsedMs = Number.isFinite(startedMs) ? Math.max(0, endMs - startedMs) : 0;

    const isActiveWindow = isRunning || (Number.isFinite(lastMs) && nowMs - lastMs <= activeWindowMs);

    const status: SubagentLaneStatus = isRunning
      ? "running"
      : (newestCall?.status === "error" || newestCall?.isError || errorCount > 0)
        ? "error"
        : "ok";

    lanes.push({
      mcpSessionId: sessionId,
      shortId: formatShortSessionId(sessionId),
      status,
      runningCount,
      errorCount,
      callCount,
      firstToolSummary: oldestCall ? summarizeToolCall(oldestCall.tool, oldestCall.argsJson) : "session",
      latestToolSummary: newestCall ? summarizeToolCall(newestCall.tool, newestCall.argsJson) : "session",
      startedAt,
      lastActivityAt,
      elapsedMs,
      isActiveWindow,
      calls: sessionCalls,
    });
  }

  // Sort: running sessions first, then most recently active
  lanes.sort((a, b) => {
    if (a.runningCount > 0 && b.runningCount === 0) return -1;
    if (b.runningCount > 0 && a.runningCount === 0) return 1;
    const aMs = Date.parse(a.lastActivityAt) || 0;
    const bMs = Date.parse(b.lastActivityAt) || 0;
    return bMs - aMs;
  });

  const activeLanes = lanes.filter((l) => l.isActiveWindow);
  const concurrentCount = lanes.filter((l) => {
    if (l.runningCount > 0) return true;
    const lastMs = Date.parse(l.lastActivityAt);
    return Number.isFinite(lastMs) && nowMs - lastMs <= concurrentWindowMs;
  }).length;

  const runningSessionCount = lanes.filter((l) => l.runningCount > 0).length;
  const runningCallCount = lanes.reduce((sum, l) => sum + l.runningCount, 0);

  const pinnedExists = params.pinnedSessionId != null
    && lanes.some((l) => l.mcpSessionId === params.pinnedSessionId);
  const focusedSessionId = pinnedExists
    ? params.pinnedSessionId
    : (lanes[0]?.mcpSessionId ?? null);

  return {
    lanes,
    activeLanes,
    concurrentCount,
    runningSessionCount,
    runningCallCount,
    focusedSessionId,
    isPinned: pinnedExists,
  };
}

export function formatDuration(ms: number): string {
  if (!Number.isFinite(ms) || ms < 0) return "0 ms";
  if (ms < 1_000) return `${Math.round(ms)} ms`;
  if (ms < 60_000) return `${(ms / 1_000).toFixed(1)} s`;
  const mins = Math.floor(ms / 60_000);
  const secs = Math.round((ms % 60_000) / 1_000);
  return `${mins}m ${secs}s`;
}

function shortenPath(p: string): string {
  const parts = p.split("/").filter(Boolean);
  if (parts.length <= 2) return p;
  return `…/${parts.slice(-2).join("/")}`;
}

function truncate(s: string, max: number): string {
  if (s.length <= max) return s;
  return `${s.slice(0, Math.max(0, max - 1))}…`;
}
