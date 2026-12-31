import { EventEmitter } from "node:events";
import type { StatementSync } from "node:sqlite";
import { openDatabase, type DatabaseHandle } from "./db/client.js";

export type ActivityCallStatus = "running" | "ok" | "error";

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
  | "agent.started"
  | "agent.updated"
  | "agent.finished";

export interface ActivityEvent {
  eventId: number;
  type: ActivityEventType;
  timestamp: string;
  mcpSessionId?: string;
  call?: ActivityCallRecord;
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
  private readonly listCallsAllStmt: StatementSync;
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
    this.getByIdStmt = this.database.sqlite.prepare(
      `select id, created_at, updated_at, mcp_session_id, parent_mcp_session_id, agent_id, tool, args_json, output_preview, duration_ms, is_error, status
       from mcp_activity_calls
       where id = ?`,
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
      `select id, created_at, updated_at, mcp_session_id, parent_mcp_session_id, agent_id, tool, args_json, output_preview, duration_ms, is_error, status
       from mcp_activity_calls
       where mcp_session_id = ?
       order by id desc
       limit ?`,
    );
    this.listCallsAllStmt = this.database.sqlite.prepare(
      `select id, created_at, updated_at, mcp_session_id, parent_mcp_session_id, agent_id, tool, args_json, output_preview, duration_ms, is_error, status
       from mcp_activity_calls
       order by id desc
       limit ?`,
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

  listCalls(options: { mcpSessionId?: string; limit?: number } = {}): ActivityCallRecord[] {
    const limit = Math.max(1, Math.min(options.limit ?? 100, 500));
    const rows = options.mcpSessionId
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
  };
}
