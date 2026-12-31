import { browser } from "wxt/browser";
import { defineBackground } from "wxt/utils/define-background";
import {
  SSE_PORT_NAME,
  type BackgroundToPortMessage,
  type FetchCallsRequestMessage,
  type FetchCallsResponseMessage,
  type OffscreenCommandMessage,
  type OffscreenEventMessage,
  type PortToBackgroundMessage,
} from "../lib/protocol.js";
import { performFetchCalls, startFetchSseStream } from "../lib/sse-runner.js";

interface ChromeOffscreenApi {
  hasDocument?: () => Promise<boolean>;
  createDocument: (params: {
    url: string;
    reasons: string[];
    justification: string;
  }) => Promise<void>;
}

function getChromeOffscreen(): ChromeOffscreenApi | null {
  const g = globalThis as unknown as { chrome?: { offscreen?: ChromeOffscreenApi } };
  return g.chrome?.offscreen ?? null;
}

export default defineBackground(() => {
  const streamToPort = new Map<string, ReturnType<typeof browser.runtime.connect>>();
  const localStops = new Map<string, () => void>();
  let offscreenCreating: Promise<boolean> | null = null;

  async function ensureOffscreenDocument(): Promise<boolean> {
    const offscreen = getChromeOffscreen();
    if (!offscreen) return false;

    if (offscreenCreating) return offscreenCreating;

    offscreenCreating = (async () => {
      try {
        if (typeof offscreen.hasDocument === "function") {
          const exists = await offscreen.hasDocument();
          if (exists) return true;
        }
        await offscreen.createDocument({
          url: "offscreen.html",
          reasons: ["WORKERS"],
          justification: "Maintain persistent local SSE connection to Gemini Workspace activity stream.",
        });
        return true;
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err);
        if (msg.includes("Only a single offscreen document")) {
          return true;
        }
        return false;
      } finally {
        offscreenCreating = null;
      }
    })();

    return offscreenCreating;
  }

  function safePost(port: ReturnType<typeof browser.runtime.connect>, msg: BackgroundToPortMessage): void {
    try {
      port.postMessage(msg);
    } catch {
      // Port already disconnected
    }
  }

  async function stopStream(streamId: string): Promise<void> {
    streamToPort.delete(streamId);
    const localStop = localStops.get(streamId);
    if (localStop) {
      localStop();
      localStops.delete(streamId);
      return;
    }

    if (getChromeOffscreen()) {
      const cmd: OffscreenCommandMessage = {
        target: "gw-pi-offscreen",
        type: "stop",
        streamId,
      };
      await browser.runtime.sendMessage(cmd).catch(() => {});
    }
  }

  browser.runtime.onMessage.addListener((raw: unknown) => {
    if (!raw || typeof raw !== "object") return undefined;

    // Relay events coming back from Chrome offscreen document
    if ("source" in raw && (raw as { source?: unknown }).source === "gw-pi-offscreen") {
      const ev = raw as OffscreenEventMessage;
      const port = streamToPort.get(ev.streamId);
      if (port) {
        if (ev.type === "open") {
          safePost(port, { type: "open", streamId: ev.streamId });
        } else if (ev.type === "frame") {
          safePost(port, { type: "frame", streamId: ev.streamId, frame: ev.frame });
        } else if (ev.type === "error") {
          streamToPort.delete(ev.streamId);
          safePost(port, { type: "error", streamId: ev.streamId, error: ev.error, status: ev.status });
        } else if (ev.type === "close") {
          streamToPort.delete(ev.streamId);
          safePost(port, { type: "close", streamId: ev.streamId });
        }
      }
      return undefined;
    }

    // Handle /web/api/calls snapshot requests from content script or popup
    const msg = raw as FetchCallsRequestMessage | undefined;
    if (msg?.type === "gw-pi:fetch-calls") {
      return performFetchCalls(msg.params)
        .then((data): FetchCallsResponseMessage => ({ ok: true, data }))
        .catch((err: unknown): FetchCallsResponseMessage => {
          const status = err && typeof err === "object" && "status" in err
            ? Number((err as { status?: unknown }).status)
            : undefined;
          const error = err instanceof Error ? err.message : String(err);
          return { ok: false, error, status };
        });
    }

    return undefined;
  });

  browser.runtime.onConnect.addListener((port) => {
    if (port.name !== SSE_PORT_NAME) return;
    const ownedStreams = new Set<string>();

    port.onMessage.addListener((raw: unknown) => {
      const msg = raw as PortToBackgroundMessage | undefined;
      if (!msg) return;

      if (msg.type === "stop") {
        ownedStreams.delete(msg.streamId);
        void stopStream(msg.streamId);
        return;
      }

      if (msg.type === "start") {
        ownedStreams.add(msg.streamId);
        streamToPort.set(msg.streamId, port);

        void (async () => {
          const useOffscreen = await ensureOffscreenDocument();
          if (!ownedStreams.has(msg.streamId)) return;

          if (useOffscreen) {
            const cmd: OffscreenCommandMessage = {
              target: "gw-pi-offscreen",
              type: "start",
              streamId: msg.streamId,
              params: msg.params,
            };
            try {
              await browser.runtime.sendMessage(cmd);
              return;
            } catch {
              // Fall back to direct background fetch if offscreen relay failed
            }
          }

          // Firefox (or Chrome fallback): run fetch + ReadableStream directly in background
          localStops.get(msg.streamId)?.();
          const stop = startFetchSseStream(msg.params, {
            onOpen() {
              safePost(port, { type: "open", streamId: msg.streamId });
            },
            onFrame(frame) {
              safePost(port, { type: "frame", streamId: msg.streamId, frame });
            },
            onError(error, status) {
              localStops.delete(msg.streamId);
              streamToPort.delete(msg.streamId);
              safePost(port, { type: "error", streamId: msg.streamId, error, status });
            },
            onClose() {
              localStops.delete(msg.streamId);
              streamToPort.delete(msg.streamId);
              safePost(port, { type: "close", streamId: msg.streamId });
            },
          });
          localStops.set(msg.streamId, stop);
        })();
      }
    });

    port.onDisconnect.addListener(() => {
      for (const streamId of ownedStreams) {
        void stopStream(streamId);
      }
      ownedStreams.clear();
    });
  });
});
