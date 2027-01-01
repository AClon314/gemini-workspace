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
  argsTokens?: number;
  genMs?: number | null;
  toksPerSec?: number | null;
}

export interface ActivitySessionSummary {
  mcpSessionId: string;
  callCount: number;
  errorCount: number;
  runningCount: number;
  lastCallAt: string;
}

export interface ActivityCallsResponse {
  activeSessions: number;
  latestEventId: number;
  sessions: ActivitySessionSummary[];
  calls: ActivityCallRecord[];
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

export interface SseReadyPayload {
  latestEventId: number;
  activeSessions: number;
}

export interface SseResyncPayload {
  reason: string;
  latestEventId: number;
}

export interface SseFrame {
  id?: string;
  event: string;
  data: string;
}

export type SseConnectionState =
  | "idle"
  | "connecting"
  | "connected"
  | "reconnecting"
  | "error"
  | "unauthorized";

export interface PiModeConfig {
  enabled: boolean;
  serverUrl: string;
  readToken: string;
  drawerOpen: boolean;
  pinnedSessionId: string | null;
}

export const DEFAULT_PI_MODE_CONFIG: PiModeConfig = {
  enabled: true,
  serverUrl: "http://127.0.0.1:7676",
  readToken: "",
  drawerOpen: false,
  pinnedSessionId: null,
};

export interface SseStreamCallbacks {
  onOpen?: () => void;
  onFrame: (frame: SseFrame) => void;
  onError: (error: Error, status?: number) => void;
  onClose: () => void;
}

export interface SseStreamHandle {
  close(): void;
}

export interface FetchCallsParams {
  serverUrl: string;
  readToken: string;
  session?: string;
}

export interface OpenEventStreamParams {
  serverUrl: string;
  readToken: string;
  lastEventId?: number;
  session?: string;
}

export interface PlatformAdapter {
  loadConfig(): Promise<Partial<PiModeConfig>>;
  saveConfig(patch: Partial<PiModeConfig>): Promise<void>;
  onConfigChange?(listener: (patch: Partial<PiModeConfig>) => void): () => void;
  fetchCalls(params: FetchCallsParams): Promise<ActivityCallsResponse>;
  openEventStream(params: OpenEventStreamParams, callbacks: SseStreamCallbacks): SseStreamHandle;
}

export function normalizeServerUrl(url: string): string {
  const trimmed = url.trim().replace(/\/+$/, "");
  if (!trimmed) return DEFAULT_PI_MODE_CONFIG.serverUrl;
  return trimmed;
}

export function buildCallsUrl(serverUrl: string, session?: string): string {
  const base = normalizeServerUrl(serverUrl);
  const query = session ? `?session=${encodeURIComponent(session)}` : "";
  return `${base}/web/api/calls${query}`;
}

export function buildEventsUrl(serverUrl: string, session?: string): string {
  const base = normalizeServerUrl(serverUrl);
  const query = session ? `?session=${encodeURIComponent(session)}` : "";
  return `${base}/web/api/events${query}`;
}
