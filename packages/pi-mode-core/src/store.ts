import {
  DEFAULT_PI_MODE_CONFIG,
  type ActivityCallRecord,
  type ActivityCallsResponse,
  type ActivityEvent,
  type ActivitySessionSummary,
  type PiModeConfig,
  type SseConnectionState,
} from "./types.js";

export interface PiModeState {
  config: PiModeConfig;
  connectionState: SseConnectionState;
  lastError: string | null;
  activeSessions: number;
  latestEventId: number;
  sessions: ActivitySessionSummary[];
  calls: ActivityCallRecord[];
  selectedCallId: number | null;
  settingsOpen: boolean;
  showAllSessions: boolean;
  lastUpdatedAt: number | null;
}

export type StoreListener = (state: PiModeState) => void;

const MAX_CALLS_IN_MEMORY = 250;

export class PiModeStore {
  private state: PiModeState;
  private readonly listeners = new Set<StoreListener>();

  constructor(initialConfig?: Partial<PiModeConfig>) {
    this.state = {
      config: { ...DEFAULT_PI_MODE_CONFIG, ...initialConfig },
      connectionState: "idle",
      lastError: null,
      activeSessions: 0,
      latestEventId: 0,
      sessions: [],
      calls: [],
      selectedCallId: null,
      settingsOpen: false,
      showAllSessions: false,
      lastUpdatedAt: null,
    };
  }

  getState(): PiModeState {
    return this.state;
  }

  subscribe(listener: StoreListener): () => void {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  }

  updateConfig(patch: Partial<PiModeConfig>): void {
    const nextConfig: PiModeConfig = {
      ...this.state.config,
      ...patch,
    };
    this.setState({ config: nextConfig });
  }

  setConnectionState(connectionState: SseConnectionState, lastError: string | null = null): void {
    this.setState({ connectionState, lastError });
  }

  setDrawerOpen(drawerOpen: boolean): void {
    this.setState({
      config: { ...this.state.config, drawerOpen },
    });
  }

  setSettingsOpen(settingsOpen: boolean): void {
    this.setState({ settingsOpen });
  }

  setShowAllSessions(showAllSessions: boolean): void {
    this.setState({ showAllSessions });
  }

  pinSession(sessionId: string | null): void {
    this.setState({
      showAllSessions: false,
      config: { ...this.state.config, pinnedSessionId: sessionId },
    });
  }

  selectCall(callId: number | null): void {
    this.setState({
      selectedCallId: this.state.selectedCallId === callId ? null : callId,
    });
  }

  applySnapshot(snapshot: ActivityCallsResponse): void {
    const dedupedCalls = dedupeAndSortCalls(snapshot.calls);
    this.setState({
      activeSessions: snapshot.activeSessions,
      latestEventId: Math.max(this.state.latestEventId, snapshot.latestEventId),
      sessions: snapshot.sessions,
      calls: dedupedCalls,
      lastUpdatedAt: Date.now(),
      lastError: null,
    });
  }

  applyReady(latestEventId: number, activeSessions: number): void {
    this.setState({
      activeSessions,
      latestEventId: Math.max(this.state.latestEventId, latestEventId),
      connectionState: "connected",
      lastError: null,
      lastUpdatedAt: Date.now(),
    });
  }

  applyEvent(event: ActivityEvent): void {
    const latestEventId = Math.max(this.state.latestEventId, event.eventId);
    if (!event.call) {
      this.setState({ latestEventId, lastUpdatedAt: Date.now() });
      return;
    }

    const incoming = event.call;
    const prevCalls = this.state.calls;
    const existingIdx = prevCalls.findIndex((c) => c.id === incoming.id);

    let nextCalls: ActivityCallRecord[];
    if (existingIdx >= 0) {
      nextCalls = prevCalls.slice();
      nextCalls[existingIdx] = incoming;
    } else {
      nextCalls = [incoming, ...prevCalls];
    }
    nextCalls = dedupeAndSortCalls(nextCalls);

    const nextSessions = recomputeSessions(this.state.sessions, nextCalls, incoming);

    this.setState({
      latestEventId,
      calls: nextCalls,
      sessions: nextSessions,
      lastUpdatedAt: Date.now(),
    });
  }

  private setState(partial: Partial<PiModeState>): void {
    this.state = { ...this.state, ...partial };
    for (const listener of this.listeners) {
      listener(this.state);
    }
  }
}

function dedupeAndSortCalls(calls: ActivityCallRecord[]): ActivityCallRecord[] {
  const byId = new Map<number, ActivityCallRecord>();
  for (const call of calls) {
    byId.set(call.id, call);
  }
  return Array.from(byId.values())
    .sort((a, b) => b.id - a.id)
    .slice(0, MAX_CALLS_IN_MEMORY);
}

function recomputeSessions(
  existing: ActivitySessionSummary[],
  calls: ActivityCallRecord[],
  touched: ActivityCallRecord,
): ActivitySessionSummary[] {
  const bySession = new Map<string, ActivitySessionSummary>();
  for (const s of existing) {
    bySession.set(s.mcpSessionId, { ...s });
  }

  const sessionCalls = calls.filter((c) => c.mcpSessionId === touched.mcpSessionId);
  const runningCount = sessionCalls.filter((c) => c.status === "running").length;
  const errorCount = sessionCalls.filter((c) => c.status === "error" || c.isError).length;
  const prev = bySession.get(touched.mcpSessionId);
  const callCount = Math.max(prev?.callCount ?? 0, sessionCalls.length);
  const lastCallAt = sessionCalls[0]?.updatedAt ?? touched.updatedAt ?? touched.createdAt;

  bySession.set(touched.mcpSessionId, {
    mcpSessionId: touched.mcpSessionId,
    callCount,
    errorCount,
    runningCount,
    lastCallAt,
  });

  return Array.from(bySession.values()).sort((a, b) => {
    const aMs = Date.parse(a.lastCallAt) || 0;
    const bMs = Date.parse(b.lastCallAt) || 0;
    return bMs - aMs;
  });
}
