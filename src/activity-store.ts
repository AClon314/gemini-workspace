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
  binding?: TraceBinding | null;
}

export interface ActivitySessionSummary {
  mcpSessionId: string;
  callCount: number;
  errorCount: number;
  runningCount: number;
  lastCallAt: string;
}

export type ActivityEventType =
  | "call.started"
  | "call.finished"
  | "binding.updated"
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
  agent?: Record<string, unknown>;
}

export interface ReplayResult {
  events: ActivityEvent[];
  resyncRequired: boolean;
}

const MAX_ARGS_CHARS = 8_000;
const MAX_OUTPUT_CHARS = 8_000;

export class ActivityStore {
  private readonly database: DatabaseHandle;
  private readonly insertStmt: StatementSync;
  private readonly finishStmt: StatementSync;
  private readonly getByIdStmt: StatementSync;
  private readonly pruneStmt: StatementSync;
  private readonly listSessionsStmt: StatementSync;
  private readonly listCallsBySessionStmt: StatementSync;
  private readonly listCallsByThreadStmt: StatementSync;
  private readonly listCallsByTurnStmt: StatementSync;
  private readonly listCallsAllStmt: StatementSync;
  private readonly upsertBindingStmt: StatementSync;
  private readonly listThreadsStmt: StatementSync;
  private readonly emitter = new EventEmitter();
  private readonly eventBuffer: ActivityEvent[] = [];
  private readonly maxEventBufferSize: number;
  private nextEventId = 1;
  private insertCount = 0;

  constructor(
    stateDir: string,
    private readonly maxCalls = 500,
    eventBufferSize = 500,
  ) {
    this.maxEventBufferSize = Math.max(50, eventBufferSize);
    this.emitter.setMaxListeners(100);
    this.database = openDatabase(stateDir);
    this.insertStmt = this.database.sqlite.prepare(
      `insert into mcp_activity_calls
        (created_at, updated_at, mcp_session_id, parent_mcp_session_id, agent_id, tool, args_json, output_preview, duration_ms, is_error, status)
       values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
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
    this.listSessionsStmt = this.database.sqlite.prepare(
      `select
         mcp_session_id,
         count(*) as call_count,
         sum(is_error) as error_count,
         sum(case when status = 'running' then 1 else 0 end) as running_count,
         max(created_at) as last_call_at
       from mcp_activity_calls
       group by mcp_session_id
       order by last_call_at desc`,
    );
    this.listCallsBySessionStmt = this.database.sqlite.prepare(
      `${selectCallWithBinding}
       where c.mcp_session_id = ?
       order by c.id desc
       limit ?`,
    );
    this.listCallsByThreadStmt = this.database.sqlite.prepare(
      `${selectCallWithBinding}
       where b.thread_key = ?
       order by c.id desc
       limit ?`,
    );
    this.listCallsByTurnStmt = this.database.sqlite.prepare(
      `${selectCallWithBinding}
       where b.turn_hash = ?
       order by c.id desc
       limit ?`,
    );
    this.listCallsAllStmt = this.database.sqlite.prepare(
      `${selectCallWithBinding}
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
    this.listThreadsStmt = this.database.sqlite.prepare(
      `select
         b.thread_key,
         max(b.thread_title) as thread_title,
         count(distinct b.turn_hash) as turn_count,
         count(b.call_id) as call_count,
         max(b.bound_at) as last_bound_at
       from mcp_activity_bindings b
       inner join mcp_activity_calls c on c.id = b.call_id
       group by b.thread_key
       order by last_bound_at desc
       limit 50`,
    );
  }

  startCall(entry: {
    mcpSessionId: string | undefined;
    tool: string;
    args: Record<string, unknown> | undefined;
    parentMcpSessionId?: string;
    agentId?: string;
  }): ActivityCallRecord {
    const sessionId = entry.mcpSessionId?.trim() || "stateless";
    const now = new Date().toISOString();
    const argsJson = serializeArgs(entry.args);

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
    );
    const id = Number(info.lastInsertRowid);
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
      outputPreview: "",
      durationMs: 0,
      isError: false,
      status: "running",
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
    },
  ): ActivityCallRecord | undefined {
    const updatedAt = new Date().toISOString();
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
  }): ActivityCallRecord {
    const sessionId = entry.mcpSessionId?.trim() || "stateless";
    const now = new Date().toISOString();
    const argsJson = serializeArgs(entry.args);
    const outputPreview = entry.outputText.slice(0, MAX_OUTPUT_CHARS);
    const durationMs = Math.max(0, Math.round(entry.durationMs));
    const status: ActivityCallStatus = entry.isError ? "error" : "ok";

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
    );
    const id = Number(info.lastInsertRowid);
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

  listSessions(): ActivitySessionSummary[] {
    const rows = this.listSessionsStmt.all() as Array<{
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
      this.publish({
        type: "binding.updated",
        bindings: saved,
      });
    }
    return saved;
  }

  listThreads(): ThreadTraceSummary[] {
    const rows = this.listThreadsStmt.all() as Array<{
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
    options: { mcpSessionId?: string; threadKey?: string; turnHash?: string; limit?: number } = {},
  ): ActivityCallRecord[] {
    const limit = Math.max(1, Math.min(options.limit ?? 100, 500));
    const rows = options.turnHash
      ? (this.listCallsByTurnStmt.all(options.turnHash, limit) as Array<Record<string, unknown>>)
      : options.threadKey
        ? (this.listCallsByThreadStmt.all(options.threadKey, limit) as Array<Record<string, unknown>>)
        : options.mcpSessionId
          ? (this.listCallsBySessionStmt.all(options.mcpSessionId, limit) as Array<Record<string, unknown>>)
          : (this.listCallsAllStmt.all(limit) as Array<Record<string, unknown>>);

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

  private maybePrune(): void {
    this.insertCount += 1;
    const pruneEvery = Math.max(1, Math.min(50, Math.floor(this.maxCalls / 4)));
    if (this.insertCount % pruneEvery === 0) {
      this.pruneStmt.run(Math.max(0, this.maxCalls - 1));
    }
  }
}

function serializeArgs(args: Record<string, unknown> | undefined): string {
  try {
    return JSON.stringify(args ?? {}).slice(0, MAX_ARGS_CHARS);
  } catch {
    return "{}";
  }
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
    binding,
  };
}
