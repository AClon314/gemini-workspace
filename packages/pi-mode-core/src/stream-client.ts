import { computeReconnectDelayMs } from "./sse-parser.js";
import type { PiModeStore } from "./store.js";
import {
  normalizeServerUrl,
  type ActivityEvent,
  type PlatformAdapter,
  type SseFrame,
  type SseReadyPayload,
  type SseResyncPayload,
  type SseStreamHandle,
} from "./types.js";

export class ActivityStreamClient {
  private activeHandle: SseStreamHandle | null = null;
  private reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  private retryAttempt = 0;
  private stopped = true;
  private generation = 0;
  private resyncInFlight = false;

  constructor(
    private readonly adapter: PlatformAdapter,
    private readonly store: PiModeStore,
  ) {}

  start(): void {
    const { config } = this.store.getState();
    if (!config.enabled) {
      this.stop();
      return;
    }

    this.stopInternal();
    this.stopped = false;
    this.retryAttempt = 0;
    const gen = ++this.generation;
    void this.connectCycle(gen);
  }

  stop(): void {
    this.stopped = true;
    this.generation += 1;
    this.stopInternal();
    this.store.setConnectionState("idle", null);
  }

  async refreshSnapshot(): Promise<void> {
    const { config } = this.store.getState();
    const serverUrl = normalizeServerUrl(config.serverUrl);
    if (!config.readToken.trim()) {
      this.store.setConnectionState("unauthorized", "Missing read-only activity token.");
      return;
    }
    const snapshot = await this.adapter.fetchCalls({
      serverUrl,
      readToken: config.readToken.trim(),
    });
    this.store.applySnapshot(snapshot);
  }

  private stopInternal(): void {
    if (this.reconnectTimer !== null) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
    if (this.activeHandle) {
      try {
        this.activeHandle.close();
      } catch {
        // Ignore close errors
      }
      this.activeHandle = null;
    }
  }

  private async connectCycle(gen: number): Promise<void> {
    if (this.stopped || gen !== this.generation) return;
    const { config } = this.store.getState();
    const serverUrl = normalizeServerUrl(config.serverUrl);
    const readToken = config.readToken.trim();

    if (!readToken) {
      this.store.setConnectionState("unauthorized", "Set your read-only activity token to connect.");
      return;
    }

    this.store.setConnectionState(this.retryAttempt > 0 ? "reconnecting" : "connecting", null);

    try {
      const snapshot = await this.adapter.fetchCalls({ serverUrl, readToken });
      if (this.stopped || gen !== this.generation) return;
      this.store.applySnapshot(snapshot);
    } catch (err) {
      if (this.stopped || gen !== this.generation) return;
      const status = extractHttpStatus(err);
      if (status === 401 || status === 403) {
        this.store.setConnectionState("unauthorized", errorMessage(err, `Auth failed (${status})`));
        return;
      }
      this.store.setConnectionState("error", errorMessage(err, "Unable to reach Gemini Workspace server."));
      this.scheduleReconnect(gen);
      return;
    }

    if (this.stopped || gen !== this.generation) return;

    const lastEventId = this.store.getState().latestEventId;
    this.activeHandle = this.adapter.openEventStream(
      {
        serverUrl,
        readToken,
        lastEventId: lastEventId > 0 ? lastEventId : undefined,
      },
      {
        onOpen: () => {
          if (this.stopped || gen !== this.generation) return;
          this.retryAttempt = 0;
          this.store.setConnectionState("connected", null);
        },
        onFrame: (frame) => {
          if (this.stopped || gen !== this.generation) return;
          this.handleFrame(frame, gen);
        },
        onError: (err, status) => {
          if (this.stopped || gen !== this.generation) return;
          this.activeHandle = null;
          const code = status ?? extractHttpStatus(err);
          if (code === 401 || code === 403) {
            this.store.setConnectionState("unauthorized", errorMessage(err, `Auth failed (${code})`));
            return;
          }
          this.store.setConnectionState("error", errorMessage(err, "Event stream disconnected."));
          this.scheduleReconnect(gen);
        },
        onClose: () => {
          if (this.stopped || gen !== this.generation) return;
          this.activeHandle = null;
          this.scheduleReconnect(gen);
        },
      },
    );
  }

  private handleFrame(frame: SseFrame, gen: number): void {
    if (frame.event === "ready") {
      const payload = safeJsonParse<SseReadyPayload>(frame.data);
      if (payload) {
        this.retryAttempt = 0;
        this.store.applyReady(payload.latestEventId, payload.activeSessions);
      }
      return;
    }

    if (frame.event === "resync") {
      const payload = safeJsonParse<SseResyncPayload>(frame.data);
      if (payload) {
        void this.performResync(gen);
      }
      return;
    }

    if (
      frame.event === "call.started"
      || frame.event === "call.finished"
      || frame.event === "agent.started"
      || frame.event === "agent.updated"
      || frame.event === "agent.finished"
    ) {
      const event = safeJsonParse<ActivityEvent>(frame.data);
      if (event) {
        this.store.applyEvent(event);
      }
    }
  }

  private async performResync(gen: number): Promise<void> {
    if (this.resyncInFlight || this.stopped || gen !== this.generation) return;
    this.resyncInFlight = true;
    try {
      await this.refreshSnapshot();
    } catch {
      // Ignore transient resync error; stream will reconnect if broken
    } finally {
      this.resyncInFlight = false;
    }
  }

  private scheduleReconnect(gen: number): void {
    if (this.stopped || gen !== this.generation) return;
    if (this.reconnectTimer !== null) return;
    const delay = computeReconnectDelayMs(this.retryAttempt);
    this.retryAttempt += 1;
    this.store.setConnectionState("reconnecting", this.store.getState().lastError);
    this.reconnectTimer = setTimeout(() => {
      this.reconnectTimer = null;
      if (!this.stopped && gen === this.generation) {
        void this.connectCycle(gen);
      }
    }, delay);
  }
}

function safeJsonParse<T>(raw: string): T | null {
  try {
    return JSON.parse(raw) as T;
  } catch {
    return null;
  }
}

function extractHttpStatus(err: unknown): number | undefined {
  if (err && typeof err === "object" && "status" in err) {
    const s = (err as { status?: unknown }).status;
    if (typeof s === "number") return s;
  }
  return undefined;
}

function errorMessage(err: unknown, fallback: string): string {
  if (err instanceof Error && err.message) return err.message;
  if (typeof err === "string" && err) return err;
  return fallback;
}
