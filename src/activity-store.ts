import { EventEmitter } from "node:events";
import type { StatementSync } from "node:sqlite";
import { openDatabase, type DatabaseHandle } from "./db/client.js";

export type ActivityCallStatus = "running" | "ok" | "error";

export interface TraceBinding {
  callId: number;
  threadKey: string;
  threadTitle: string;
  turnHash: string;
  promptPreview: string;
  source: string;
  boundAt: string;
}

export interface ThreadTraceSummary {
  threadKey: string;
  threadTitle: string;
  turnCount: number;
  callCount: number;
  lastBoundAt: string;
}

export interface ActivityCallRecord {
  id: number;
  createdAt: string;
  updatedAt: string;
  mcpSessionId: string;
  parentMcpSessionId: string | null;
  agentId: string | null;
  tool: string;
  argsJson: string;
  outputPreview: string;
  durationMs: number;
  isError: boolean;
  status: ActivityCallStatus;
  argsTokens: number;
  genMs: number | null;
  toksPerSec: number | null;
  binding?: TraceBinding | null;
}

export interface ActivitySessionSummary {
  mcpSessionId: string;
  callCount: number;
  errorCount: number;
  runningCount: number;
  lastCallAt: string;
}

export interface TurnLifecycleState {
  deviceKeyId: string;
  turnHash: string;
  threadKey: string;
  threadTitle: string;
  promptPreview: string;
  source: string;
  status: "active" | "draining" | "ended";
  startedAt: string;
  endedAt?: string;
  reason?: string;
  lastActivityAt: string;
}

export type ActivityEventType =
  | "call.started"
  | "call.finished"
  | "binding.updated"
  | "turn.started"
  | "turn.ended"
  | "agent.started"
  | "agent.updated"
  | "agent.finished";

export interface ActivityEvent {
  eventId: number;
  type: ActivityEventType;
  timestamp: string;
  mcpSessionId?: string;
  call?: ActivityCallRecord;
  bindings?: TraceBinding[];
  turn?: TurnLifecycleState;
  agent?: Record<string, unknown>;
}

export interface ReplayResult {
  events: ActivityEvent[];
  resyncRequired: boolean;
}

export interface ActivityRetentionOptions {
  /** Days to retain activity rows in SQLite (0 = keep forever / disable rotation). Default: 30. */
  storageRetentionDays?: number;
  /** Default days window served to clients (0 = serve all stored records). Default: 7. */
  clientWindowDays?: number;
}

export interface ActivityRetentionConfig {
  maxCalls: number;
  storageRetentionDays: number;
  clientWindowDays: number;
}

const MS_PER_DAY = 86_400_000;
const MAX_ARGS_CHARS = 8_000;
const MAX_OUTPUT_CHARS = 8_000;
const MIN_TOKENS_FOR_THROUGHPUT = 30;
const MIN_GEN_MS = 250;
const MAX_GEN_MS = 120_000;

export class ActivityStore {
  private readonly database: DatabaseHandle;
  private readonly insertStmt: StatementSync;
  private readonly finishStmt: StatementSync;
  private readonly getByIdStmt: StatementSync;
  private readonly pruneStmt: StatementSync;
  private readonly pruneByAgeStmt: StatementSync;
  private readonly pruneOrphanBindingsStmt: StatementSync;
  private readonly listSessionsStmt: StatementSync;
  private readonly listCallsBySessionStmt: StatementSync;
  private readonly listCallsByThreadStmt: StatementSync;
  private readonly listCallsByTurnStmt: StatementSync;
  private readonly listCallsAllStmt: StatementSync;
  private readonly upsertBindingStmt: StatementSync;
  private readonly insertBindingIfUnboundStmt: StatementSync;
  private readonly listUnboundSinceIdStmt: StatementSync;
  private readonly listUnboundSinceTimeStmt: StatementSync;
  private readonly listThreadsStmt: StatementSync;
  private readonly emitter = new EventEmitter();
  private readonly eventBuffer: ActivityEvent[] = [];
  private readonly maxEventBufferSize: number;
  private readonly storageRetentionDays: number;
  private readonly clientWindowDays: number;
  private readonly sessionLastFinishedAtMs = new Map<string, number>();
  private readonly activeTurns = new Map<string, TurnLifecycleState>();
  private readonly activeTurnWatchdogs = new Map<string, ReturnType<typeof setTimeout>>();
  private nextEventId = 1;
  private insertCount = 0;

  constructor(
    stateDir: string,
    private readonly maxCalls = 5_000,
    eventBufferSize = 500,
    retention: ActivityRetentionOptions = {},
  ) {
    this.maxEventBufferSize = Math.max(50, eventBufferSize);
    this.storageRetentionDays = normalizeDays(retention.storageRetentionDays, 30);
    this.clientWindowDays = normalizeDays(retention.clientWindowDays, 7);
    this.emitter.setMaxListeners(100);
    this.database = openDatabase(stateDir);
    this.insertStmt = this.database.sqlite.prepare(
      `insert into mcp_activity_calls
        (created_at, updated_at, mcp_session_id, parent_mcp_session_id, agent_id, tool, args_json, output_preview, duration_ms, is_error, status, args_tokens, gen_ms, toks_per_sec)
       values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
    );
    this.finishStmt = this.database.sqlite.prepare(
      `update mcp_activity_calls
       set updated_at = ?, output_preview = ?, duration_ms = ?, is_error = ?, status = ?
       where id = ?`,
    );
    const selectCallWithBinding = `
      select
        c.id, c.created_at, c.updated_at, c.mcp_session_id, c.parent_mcp_session_id,
        c.agent_id, c.tool, c.args_json, c.output_preview, c.duration_ms, c.is_error, c.status,
        c.args_tokens, c.gen_ms, c.toks_per_sec,
        b.thread_key as b_thread_key, b.thread_title as b_thread_title, b.turn_hash as b_turn_hash,
        b.prompt_preview as b_prompt_preview, b.source as b_source, b.bound_at as b_bound_at
      from mcp_activity_calls c
      left join mcp_activity_bindings b on b.call_id = c.id
    `;
    this.getByIdStmt = this.database.sqlite.prepare(
      `${selectCallWithBinding} where c.id = ?`,
    );
    this.pruneStmt = this.database.sqlite.prepare(
      `delete from mcp_activity_calls
       where id < (
         select id from mcp_activity_calls order by id desc limit 1 offset ?
       )`,
    );
    this.pruneByAgeStmt = this.database.sqlite.prepare(
      `delete from mcp_activity_calls where created_at < ?`,
    );
    this.pruneOrphanBindingsStmt = this.database.sqlite.prepare(
      `delete from mcp_activity_bindings
       where call_id not in (select id from mcp_activity_calls)`,
    );
    this.listSessionsStmt = this.database.sqlite.prepare(
      `select
         mcp_session_id,
         count(*) as call_count,
         sum(is_error) as error_count,
         sum(case when status = 'running' then 1 else 0 end) as running_count,
         max(created_at) as last_call_at
       from mcp_activity_calls
       where created_at >= ?
       group by mcp_session_id
       order by last_call_at desc`,
    );
    this.listCallsBySessionStmt = this.database.sqlite.prepare(
      `${selectCallWithBinding}
       where c.mcp_session_id = ? and c.created_at >= ?
       order by c.id desc
       limit ?`,
    );
    this.listCallsByThreadStmt = this.database.sqlite.prepare(
      `${selectCallWithBinding}
       where b.thread_key = ? and c.created_at >= ?
       order by c.id desc
       limit ?`,
    );
    this.listCallsByTurnStmt = this.database.sqlite.prepare(
      `${selectCallWithBinding}
       where b.turn_hash = ? and c.created_at >= ?
       order by c.id desc
       limit ?`,
    );
    this.listCallsAllStmt = this.database.sqlite.prepare(
      `${selectCallWithBinding}
       where c.created_at >= ?
       order by c.id desc
       limit ?`,
    );
    this.upsertBindingStmt = this.database.sqlite.prepare(
      `insert into mcp_activity_bindings
        (call_id, thread_key, thread_title, turn_hash, prompt_preview, source, bound_at)
       values (?, ?, ?, ?, ?, ?, ?)
       on conflict(call_id) do update set
         thread_key = excluded.thread_key,
         thread_title = excluded.thread_title,
         turn_hash = excluded.turn_hash,
         prompt_preview = excluded.prompt_preview,
         source = excluded.source,
         bound_at = excluded.bound_at`,
    );
    this.insertBindingIfUnboundStmt = this.database.sqlite.prepare(
      `insert or ignore into mcp_activity_bindings
        (call_id, thread_key, thread_title, turn_hash, prompt_preview, source, bound_at)
       values (?, ?, ?, ?, ?, ?, ?)`,
    );
    this.listUnboundSinceIdStmt = this.database.sqlite.prepare(
      `select c.id
       from mcp_activity_calls c
       left join mcp_activity_bindings b on b.call_id = c.id
       where b.call_id is null and c.id > ? and c.created_at >= ?
       order by c.id asc
       limit 50`,
    );
    this.listUnboundSinceTimeStmt = this.database.sqlite.prepare(
      `select c.id
       from mcp_activity_calls c
       left join mcp_activity_bindings b on b.call_id = c.id
       where b.call_id is null and c.created_at >= ?
       order by c.id asc
       limit 50`,
    );
    this.listThreadsStmt = this.database.sqlite.prepare(
      `select
         b.thread_key,
         max(b.thread_title) as thread_title,
         count(distinct b.turn_hash) as turn_count,
         count(b.call_id) as call_count,
         max(b.bound_at) as last_bound_at
       from mcp_activity_bindings b
       inner join mcp_activity_calls c on c.id = b.call_id
       where c.created_at >= ?
       group by b.thread_key
       order by last_bound_at desc
       limit 50`,
    );

    // Reconcile orphaned "running" calls left behind by a prior server crash or self-restart
    this.database.sqlite
      .prepare(
        `update mcp_activity_calls
         set status = 'error',
             is_error = 1,
             output_preview = case when output_preview = '' then '(interrupted by server restart)' else output_preview end,
             updated_at = ?
         where status = 'running'`,
      )
      .run(new Date().toISOString());

    if (this.storageRetentionDays > 0) {
      this.pruneExpired();
    }
  }

  getRetentionConfig(): ActivityRetentionConfig {
    return {
      maxCalls: this.maxCalls,
      storageRetentionDays: this.storageRetentionDays,
      clientWindowDays: this.clientWindowDays,
    };
  }

  pruneExpired(nowMs = Date.now()): { deletedCalls: number; deletedBindings: number } {
    let deletedCalls = 0;
    if (this.storageRetentionDays > 0) {
      const cutoff = new Date(nowMs - this.storageRetentionDays * MS_PER_DAY).toISOString();
      const res = this.pruneByAgeStmt.run(cutoff);
      deletedCalls += Number(res.changes ?? 0);
    }
    if (this.maxCalls > 0) {
      const res = this.pruneStmt.run(Math.max(0, this.maxCalls - 1));
      deletedCalls += Number(res.changes ?? 0);
    }
    const orphanRes = this.pruneOrphanBindingsStmt.run();
    return {
      deletedCalls,
      deletedBindings: Number(orphanRes.changes ?? 0),
    };
  }

  pruneOlderThanDays(days: number, nowMs = Date.now()): { deletedCalls: number; deletedBindings: number } {
    const clampedDays = Math.max(0, Math.min(3650, Math.floor(days)));
    let deletedCalls = 0;
    if (clampedDays === 0) {
      const res = this.database.sqlite.prepare("delete from mcp_activity_calls").run();
      deletedCalls = Number(res.changes ?? 0);
    } else {
      const cutoff = new Date(nowMs - clampedDays * MS_PER_DAY).toISOString();
      const res = this.pruneByAgeStmt.run(cutoff);
      deletedCalls = Number(res.changes ?? 0);
    }
    const orphanRes = this.pruneOrphanBindingsStmt.run();
    const deletedBindings = Number(orphanRes.changes ?? 0);
    if (deletedCalls > 0) {
      try {
        this.database.sqlite.exec("VACUUM");
      } catch {
        // VACUUM is best-effort
      }
    }
    return { deletedCalls, deletedBindings };
  }

  startCall(entry: {
    mcpSessionId: string | undefined;
    tool: string;
    args: Record<string, unknown> | undefined;
    parentMcpSessionId?: string;
    agentId?: string;
    nowMs?: number;
  }): ActivityCallRecord {
    const sessionId = entry.mcpSessionId?.trim() || "stateless";
    const nowMs = entry.nowMs ?? Date.now();
    const now = new Date(nowMs).toISOString();
    const rawArgsJson = serializeArgsRaw(entry.args);
    const argsJson = rawArgsJson.slice(0, MAX_ARGS_CHARS);
    const { argsTokens, genMs, toksPerSec } = this.computeThroughput(sessionId, rawArgsJson, nowMs);

    const info = this.insertStmt.run(
      now,
      now,
      sessionId,
      entry.parentMcpSessionId?.trim() || null,
      entry.agentId?.trim() || null,
      entry.tool,
      argsJson,
      "",
      0,
      0,
      "running",
      argsTokens,
      genMs,
      toksPerSec,
    );
    const id = Number(info.lastInsertRowid);
    this.maybePrune();

    // Auto-bind inline when there is a single unambiguous active (non-draining) turn.
    // Fail-unbound when 0 or >1 devices have active turns to prevent cross-device corruption.
    let autoBinding: TraceBinding | null = null;
    const autoTurn = this.resolveUnambiguousAutoBindTurn();
    if (autoTurn) {
      this.insertBindingIfUnboundStmt.run(
        id,
        autoTurn.threadKey,
        autoTurn.threadTitle,
        autoTurn.turnHash,
        autoTurn.promptPreview,
        autoTurn.source,
        now,
      );
      autoBinding = {
        callId: id,
        threadKey: autoTurn.threadKey,
        threadTitle: autoTurn.threadTitle,
        turnHash: autoTurn.turnHash,
        promptPreview: autoTurn.promptPreview,
        source: autoTurn.source,
        boundAt: now,
      };
      this.touchActiveTurns(now);
    }

    const record: ActivityCallRecord = {
      id,
      createdAt: now,
      updatedAt: now,
      mcpSessionId: sessionId,
      parentMcpSessionId: entry.parentMcpSessionId?.trim() || null,
      agentId: entry.agentId?.trim() || null,
      tool: entry.tool,
      argsJson,
      outputPreview: "",
      durationMs: 0,
      isError: false,
      status: "running",
      argsTokens,
      genMs,
      toksPerSec,
      binding: autoBinding,
    };

    this.publish({
      type: "call.started",
      mcpSessionId: sessionId,
      call: record,
    });
    return record;
  }

  finishCall(
    id: number,
    update: {
      outputText: string;
      durationMs: number;
      isError: boolean;
      nowMs?: number;
    },
  ): ActivityCallRecord | undefined {
    const nowMs = update.nowMs ?? Date.now();
    const updatedAt = new Date(nowMs).toISOString();
    const outputPreview = update.outputText.slice(0, MAX_OUTPUT_CHARS);
    const durationMs = Math.max(0, Math.round(update.durationMs));
    const status: ActivityCallStatus = update.isError ? "error" : "ok";

    this.finishStmt.run(
      updatedAt,
      outputPreview,
      durationMs,
      update.isError ? 1 : 0,
      status,
      id,
    );

    const row = this.getByIdStmt.get(id) as Record<string, unknown> | undefined;
    if (!row) return undefined;
    const record = mapRow(row);
    this.sessionLastFinishedAtMs.set(record.mcpSessionId, nowMs);
    this.touchActiveTurns(updatedAt);
    this.publish({
      type: "call.finished",
      mcpSessionId: record.mcpSessionId,
      call: record,
    });
    return record;
  }

  recordCall(entry: {
    mcpSessionId: string | undefined;
    tool: string;
    args: Record<string, unknown> | undefined;
    outputText: string;
    durationMs: number;
    isError: boolean;
    parentMcpSessionId?: string;
    agentId?: string;
    nowMs?: number;
  }): ActivityCallRecord {
    const sessionId = entry.mcpSessionId?.trim() || "stateless";
    const nowMs = entry.nowMs ?? Date.now();
    const now = new Date(nowMs).toISOString();
    const rawArgsJson = serializeArgsRaw(entry.args);
    const argsJson = rawArgsJson.slice(0, MAX_ARGS_CHARS);
    const outputPreview = entry.outputText.slice(0, MAX_OUTPUT_CHARS);
    const durationMs = Math.max(0, Math.round(entry.durationMs));
    const status: ActivityCallStatus = entry.isError ? "error" : "ok";
    const startedMs = Math.max(0, nowMs - durationMs);
    const { argsTokens, genMs, toksPerSec } = this.computeThroughput(sessionId, rawArgsJson, startedMs);

    const info = this.insertStmt.run(
      now,
      now,
      sessionId,
      entry.parentMcpSessionId?.trim() || null,
      entry.agentId?.trim() || null,
      entry.tool,
      argsJson,
      outputPreview,
      durationMs,
      entry.isError ? 1 : 0,
      status,
      argsTokens,
      genMs,
      toksPerSec,
    );
    const id = Number(info.lastInsertRowid);
    this.sessionLastFinishedAtMs.set(sessionId, nowMs);
    this.maybePrune();

    const record: ActivityCallRecord = {
      id,
      createdAt: now,
      updatedAt: now,
      mcpSessionId: sessionId,
      parentMcpSessionId: entry.parentMcpSessionId?.trim() || null,
      agentId: entry.agentId?.trim() || null,
      tool: entry.tool,
      argsJson,
      outputPreview,
      durationMs,
      isError: entry.isError,
      status,
      argsTokens,
      genMs,
      toksPerSec,
    };

    this.publish({
      type: "call.finished",
      mcpSessionId: sessionId,
      call: record,
    });
    return record;
  }

  emitAgentEvent(
    type: "agent.started" | "agent.updated" | "agent.finished",
    agent: Record<string, unknown>,
    mcpSessionId?: string,
  ): ActivityEvent {
    return this.publish({
      type,
      mcpSessionId: mcpSessionId?.trim() || undefined,
      agent,
    });
  }

  subscribe(listener: (event: ActivityEvent) => void): () => void {
    this.emitter.on("event", listener);
    return () => {
      this.emitter.off("event", listener);
    };
  }

  onClose(listener: () => void): () => void {
    this.emitter.on("close", listener);
    return () => {
      this.emitter.off("close", listener);
    };
  }

  latestEventId(): number {
    return this.nextEventId - 1;
  }

  replaySince(lastEventId: number): ReplayResult {
    const latest = this.latestEventId();
    if (!Number.isInteger(lastEventId) || lastEventId < 0) {
      return { events: [], resyncRequired: true };
    }
    if (lastEventId === latest) {
      return { events: [], resyncRequired: false };
    }
    if (lastEventId > latest) {
      // Server likely restarted and event IDs reset
      return { events: [], resyncRequired: true };
    }
    if (this.eventBuffer.length === 0) {
      return { events: [], resyncRequired: latest > lastEventId };
    }
    const oldestBuffered = this.eventBuffer[0]!.eventId;
    if (lastEventId < oldestBuffered - 1) {
      return { events: [], resyncRequired: true };
    }
    return {
      events: this.eventBuffer.filter((e) => e.eventId > lastEventId),
      resyncRequired: false,
    };
  }

  listSessions(options: { windowDays?: number; includeAll?: boolean } = {}): ActivitySessionSummary[] {
    const cutoff = this.resolveWindowCutoff(options.windowDays, options.includeAll);
    const rows = this.listSessionsStmt.all(cutoff) as Array<{
      mcp_session_id: string;
      call_count: number;
      error_count: number | null;
      running_count: number | null;
      last_call_at: string;
    }>;

    return rows.map((r) => ({
      mcpSessionId: r.mcp_session_id,
      callCount: Number(r.call_count),
      errorCount: Number(r.error_count ?? 0),
      runningCount: Number(r.running_count ?? 0),
      lastCallAt: r.last_call_at,
    }));
  }

  bindCalls(
    entries: Array<{
      callId: number;
      threadKey: string;
      threadTitle: string;
      turnHash: string;
      promptPreview?: string;
      source?: string;
    }>,
  ): TraceBinding[] {
    const now = new Date().toISOString();
    const saved: TraceBinding[] = [];
    for (const raw of entries.slice(0, 50)) {
      if (!Number.isInteger(raw.callId) || raw.callId <= 0) continue;
      const threadKey = raw.threadKey.trim().slice(0, 120);
      const threadTitle = raw.threadTitle.trim().slice(0, 160) || threadKey;
      const turnHash = raw.turnHash.trim().slice(0, 80);
      if (!threadKey || !turnHash) continue;
      const promptPreview = (raw.promptPreview ?? "").trim().slice(0, 200);
      const source = (raw.source ?? "android").trim().slice(0, 32) || "android";

      this.upsertBindingStmt.run(
        raw.callId,
        threadKey,
        threadTitle,
        turnHash,
        promptPreview,
        source,
        now,
      );
      saved.push({
        callId: raw.callId,
        threadKey,
        threadTitle,
        turnHash,
        promptPreview,
        source,
        boundAt: now,
      });
    }
    if (saved.length > 0) {
      this.touchActiveTurns(now);
      this.publish({
        type: "binding.updated",
        bindings: saved,
      });
    }
    return saved;
  }

  getActiveTurn(deviceKeyId?: string): TurnLifecycleState | null {
    if (deviceKeyId) {
      const own = this.activeTurns.get(deviceKeyId);
      if (own) return { ...own };
    }
    const sole = this.resolveUnambiguousAutoBindTurn();
    if (sole) return { ...sole };
    const first = this.activeTurns.values().next().value as TurnLifecycleState | undefined;
    return first ? { ...first } : null;
  }

  listActiveTurns(): TurnLifecycleState[] {
    return Array.from(this.activeTurns.values()).map((t) => ({ ...t }));
  }

  startTurn(input: {
    deviceKeyId?: string;
    turnHash: string;
    threadKey?: string;
    threadTitle?: string;
    promptPreview?: string;
    source?: string;
    sinceCallId?: number;
    lookbackMs?: number;
  }): { turn: TurnLifecycleState; retroBoundCallIds: number[] } {
    const deviceKeyId = (input.deviceKeyId ?? "").trim().slice(0, 64) || "default";
    const turnHash = input.turnHash.trim().slice(0, 80);
    const nowMs = Date.now();
    const now = new Date(nowMs).toISOString();
    const existing = this.activeTurns.get(deviceKeyId);
    if (existing && existing.turnHash !== turnHash) {
      this.endTurn({ deviceKeyId, turnHash: existing.turnHash, reason: "superseded" });
    }
    const threadKey = (input.threadKey ?? "").trim().slice(0, 120) || turnHash;
    const threadTitle = (input.threadTitle ?? "").trim().slice(0, 160) || threadKey;
    const promptPreview = (input.promptPreview ?? "").trim().slice(0, 200);
    const source = (input.source ?? "android").trim().slice(0, 32) || "android";

    const isSame = existing?.turnHash === turnHash;
    const nextTurn: TurnLifecycleState = {
      deviceKeyId,
      turnHash,
      threadKey,
      threadTitle,
      promptPreview: promptPreview || existing?.promptPreview || "",
      source,
      status: "active",
      startedAt: isSame && existing ? existing.startedAt : now,
      lastActivityAt: now,
    };
    this.activeTurns.set(deviceKeyId, nextTurn);
    this.scheduleTurnWatchdog(deviceKeyId);

    const snapshot = { ...nextTurn };
    if (!isSame) {
      this.publish({
        type: "turn.started",
        turn: snapshot,
      });
    }

    // Retroactive catch-up bind: claim strictly unbound calls that raced ahead of turn.start
    // only when this device is the sole active (non-draining) turn.
    const retroBound: TraceBinding[] = [];
    if (this.resolveUnambiguousAutoBindTurn()?.deviceKeyId === deviceKeyId) {
      const sinceCallId = typeof input.sinceCallId === "number" && Number.isFinite(input.sinceCallId)
        ? Math.floor(input.sinceCallId)
        : 0;
      const lookbackMs = typeof input.lookbackMs === "number" && Number.isFinite(input.lookbackMs)
        ? Math.max(0, Math.min(30_000, Math.floor(input.lookbackMs)))
        : 5_000;
      const rows = sinceCallId > 0
        ? (this.listUnboundSinceIdStmt.all(sinceCallId, new Date(nowMs - 60_000).toISOString()) as Array<{ id: number }>)
        : lookbackMs > 0
          ? (this.listUnboundSinceTimeStmt.all(new Date(nowMs - lookbackMs).toISOString()) as Array<{ id: number }>)
          : [];

      for (const r of rows) {
        const callId = Number(r.id);
        if (!Number.isInteger(callId) || callId <= 0) continue;
        const res = this.insertBindingIfUnboundStmt.run(
          callId,
          threadKey,
          threadTitle,
          turnHash,
          nextTurn.promptPreview,
          source,
          now,
        );
        if (Number(res.changes ?? 0) > 0) {
          retroBound.push({
            callId,
            threadKey,
            threadTitle,
            turnHash,
            promptPreview: nextTurn.promptPreview,
            source,
            boundAt: now,
          });
        }
      }
      if (retroBound.length > 0) {
        this.publish({
          type: "binding.updated",
          bindings: retroBound,
        });
      }
    }

    return {
      turn: snapshot,
      retroBoundCallIds: retroBound.map((b) => b.callId),
    };
  }

  drainTurn(input: { deviceKeyId?: string; turnHash?: string; reason?: string }): TurnLifecycleState | null {
    const target = this.findMatchingTurn(input.deviceKeyId, input.turnHash);
    if (!target) return null;
    const now = new Date().toISOString();
    target.status = "draining";
    target.lastActivityAt = now;
    if (input.reason) {
      target.reason = input.reason.trim().slice(0, 48);
    }
    this.scheduleTurnWatchdog(target.deviceKeyId, 30_000);
    return { ...target };
  }

  endTurn(input: { deviceKeyId?: string; turnHash?: string; reason?: string; source?: string }): TurnLifecycleState | null {
    const target = this.findMatchingTurn(input.deviceKeyId, input.turnHash);
    if (!target) return null;
    this.clearTurnWatchdog(target.deviceKeyId);
    const now = new Date().toISOString();
    const ended: TurnLifecycleState = {
      ...target,
      status: "ended",
      endedAt: now,
      lastActivityAt: now,
      reason: (input.reason ?? "completed").trim().slice(0, 48) || "completed",
    };
    this.activeTurns.delete(target.deviceKeyId);
    this.publish({
      type: "turn.ended",
      turn: ended,
    });
    return ended;
  }

  private findMatchingTurn(deviceKeyId?: string, turnHash?: string): TurnLifecycleState | null {
    const key = deviceKeyId?.trim();
    const hash = turnHash?.trim().slice(0, 80);
    if (key) {
      const own = this.activeTurns.get(key);
      if (!own) return null;
      if (hash && own.turnHash !== hash) return null;
      return own;
    }
    if (hash) {
      for (const turn of this.activeTurns.values()) {
        if (turn.turnHash === hash) return turn;
      }
      return null;
    }
    return this.activeTurns.size === 1
      ? (this.activeTurns.values().next().value as TurnLifecycleState)
      : null;
  }

  private resolveUnambiguousAutoBindTurn(): TurnLifecycleState | null {
    let sole: TurnLifecycleState | null = null;
    for (const turn of this.activeTurns.values()) {
      if (turn.status !== "active") continue;
      if (sole !== null) return null; // >1 active devices -> fail unbound
      sole = turn;
    }
    return sole;
  }

  private touchActiveTurns(nowIso: string): void {
    for (const [deviceKeyId, turn] of this.activeTurns.entries()) {
      turn.lastActivityAt = nowIso;
      this.scheduleTurnWatchdog(deviceKeyId);
    }
  }

  private clearTurnWatchdog(deviceKeyId: string): void {
    const timer = this.activeTurnWatchdogs.get(deviceKeyId);
    if (timer) {
      clearTimeout(timer);
      this.activeTurnWatchdogs.delete(deviceKeyId);
    }
  }

  private scheduleTurnWatchdog(deviceKeyId: string, idleMs = 45_000): void {
    this.clearTurnWatchdog(deviceKeyId);
    const current = this.activeTurns.get(deviceKeyId);
    if (!current) return;
    const watchedHash = current.turnHash;
    const timer = setTimeout(() => {
      this.activeTurnWatchdogs.delete(deviceKeyId);
      const latest = this.activeTurns.get(deviceKeyId);
      if (!latest || latest.turnHash !== watchedHash) return;
      const hasRunning = this.listCalls({ limit: 30 }).some((c) => c.status === "running");
      if (hasRunning) {
        this.scheduleTurnWatchdog(deviceKeyId, idleMs);
        return;
      }
      this.endTurn({ deviceKeyId, turnHash: watchedHash, reason: "server_idle_timeout" });
    }, idleMs);
    timer.unref();
    this.activeTurnWatchdogs.set(deviceKeyId, timer);
  }

  listThreads(options: { windowDays?: number; includeAll?: boolean } = {}): ThreadTraceSummary[] {
    const cutoff = this.resolveWindowCutoff(options.windowDays, options.includeAll);
    const rows = this.listThreadsStmt.all(cutoff) as Array<{
      thread_key: string;
      thread_title: string;
      turn_count: number;
      call_count: number;
      last_bound_at: string;
    }>;
    return rows.map((r) => ({
      threadKey: r.thread_key,
      threadTitle: r.thread_title,
      turnCount: Number(r.turn_count),
      callCount: Number(r.call_count),
      lastBoundAt: r.last_bound_at,
    }));
  }

  listCalls(
    options: {
      mcpSessionId?: string;
      threadKey?: string;
      turnHash?: string;
      limit?: number;
      windowDays?: number;
      includeAll?: boolean;
    } = {},
  ): ActivityCallRecord[] {
    const limit = Math.max(1, Math.min(options.limit ?? 100, 500));
    const cutoff = this.resolveWindowCutoff(options.windowDays, options.includeAll);
    const rows = options.turnHash
      ? (this.listCallsByTurnStmt.all(options.turnHash, cutoff, limit) as Array<Record<string, unknown>>)
      : options.threadKey
        ? (this.listCallsByThreadStmt.all(options.threadKey, cutoff, limit) as Array<Record<string, unknown>>)
        : options.mcpSessionId
          ? (this.listCallsBySessionStmt.all(options.mcpSessionId, cutoff, limit) as Array<Record<string, unknown>>)
          : (this.listCallsAllStmt.all(cutoff, limit) as Array<Record<string, unknown>>);

    return rows.map(mapRow);
  }

  close(): void {
    this.emitter.emit("close");
    this.emitter.removeAllListeners();
    this.database.close();
  }

  private publish(payload: Omit<ActivityEvent, "eventId" | "timestamp">): ActivityEvent {
    const event: ActivityEvent = {
      eventId: this.nextEventId++,
      timestamp: new Date().toISOString(),
      ...payload,
    };
    this.eventBuffer.push(event);
    if (this.eventBuffer.length > this.maxEventBufferSize) {
      this.eventBuffer.shift();
    }
    this.emitter.emit("event", event);
    return event;
  }

  private resolveWindowCutoff(windowDays?: number, includeAll?: boolean): string {
    if (includeAll) return "";
    const days = windowDays !== undefined ? normalizeDays(windowDays, 0) : this.clientWindowDays;
    if (days <= 0) return "";
    return new Date(Date.now() - days * MS_PER_DAY).toISOString();
  }

  private computeThroughput(
    sessionId: string,
    rawArgsJson: string,
    startedAtMs: number,
  ): { argsTokens: number; genMs: number | null; toksPerSec: number | null } {
    const argsTokens = estimateTokens(rawArgsJson);
    const prevFinishedAtMs = this.sessionLastFinishedAtMs.get(sessionId);
    if (prevFinishedAtMs === undefined) {
      return { argsTokens, genMs: null, toksPerSec: null };
    }
    const gapMs = startedAtMs - prevFinishedAtMs;
    if (gapMs < MIN_GEN_MS || gapMs > MAX_GEN_MS) {
      return { argsTokens, genMs: null, toksPerSec: null };
    }
    const genMs = Math.round(gapMs);
    if (argsTokens < MIN_TOKENS_FOR_THROUGHPUT) {
      return { argsTokens, genMs, toksPerSec: null };
    }
    const toksPerSec = Math.round((argsTokens / (genMs / 1000)) * 10) / 10;
    return { argsTokens, genMs, toksPerSec };
  }

  private maybePrune(): void {
    this.insertCount += 1;
    const base = this.maxCalls > 0 ? Math.floor(this.maxCalls / 4) : 50;
    const pruneEvery = Math.max(1, Math.min(50, base));
    if (this.insertCount % pruneEvery === 0) {
      this.pruneExpired();
    }
  }
}

function normalizeDays(value: number | undefined, fallback: number): number {
  if (typeof value !== "number" || !Number.isFinite(value)) return fallback;
  return Math.max(0, Math.min(3650, Math.floor(value)));
}

function serializeArgsRaw(args: Record<string, unknown> | undefined): string {
  try {
    return JSON.stringify(args ?? {});
  } catch {
    return "{}";
  }
}

export function estimateTokens(text: string): number {
  if (!text) return 0;
  let cjkChars = 0;
  let otherChars = 0;
  for (let i = 0; i < text.length; i += 1) {
    const code = text.charCodeAt(i);
    if (code <= 0x20) continue;
    if (
      (code >= 0x4e00 && code <= 0x9fff) ||
      (code >= 0x3400 && code <= 0x4dbf) ||
      (code >= 0x3040 && code <= 0x30ff) ||
      (code >= 0xac00 && code <= 0xd7af) ||
      (code >= 0xff00 && code <= 0xffef)
    ) {
      cjkChars += 1;
    } else {
      otherChars += 1;
    }
  }
  return Math.round(cjkChars + otherChars * 0.25);
}

function mapRow(r: Record<string, unknown>): ActivityCallRecord {
  const isError = Number(r.is_error) !== 0;
  const rawStatus = typeof r.status === "string" ? r.status : "";
  const status: ActivityCallStatus = rawStatus === "running" || rawStatus === "ok" || rawStatus === "error"
    ? rawStatus
    : (isError ? "error" : "ok");
  const binding: TraceBinding | null = r.b_thread_key
    ? {
        callId: Number(r.id),
        threadKey: String(r.b_thread_key),
        threadTitle: String(r.b_thread_title ?? r.b_thread_key),
        turnHash: String(r.b_turn_hash ?? ""),
        promptPreview: String(r.b_prompt_preview ?? ""),
        source: String(r.b_source ?? "android"),
        boundAt: String(r.b_bound_at ?? ""),
      }
    : null;
  const rawGenMs = r.gen_ms === null || r.gen_ms === undefined ? null : Number(r.gen_ms);
  const rawToks = r.toks_per_sec === null || r.toks_per_sec === undefined ? null : Number(r.toks_per_sec);
  return {
    id: Number(r.id),
    createdAt: String(r.created_at),
    updatedAt: r.updated_at ? String(r.updated_at) : String(r.created_at),
    mcpSessionId: String(r.mcp_session_id),
    parentMcpSessionId: r.parent_mcp_session_id ? String(r.parent_mcp_session_id) : null,
    agentId: r.agent_id ? String(r.agent_id) : null,
    tool: String(r.tool),
    argsJson: String(r.args_json),
    outputPreview: String(r.output_preview),
    durationMs: Number(r.duration_ms),
    isError,
    status,
    argsTokens: Number(r.args_tokens ?? 0),
    genMs: rawGenMs !== null && Number.isFinite(rawGenMs) ? rawGenMs : null,
    toksPerSec: rawToks !== null && Number.isFinite(rawToks) ? rawToks : null,
    binding,
  };
}
