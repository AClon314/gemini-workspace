import {
  mountPiMode,
  type ActivityCallsResponse,
  type FetchCallsParams,
  type OpenEventStreamParams,
  type PiModeConfig,
  type PlatformAdapter,
  type SseStreamCallbacks,
  type SseStreamHandle,
} from "@gemini-workspace/pi-mode-core";
import { browser } from "wxt/browser";
import { defineContentScript } from "wxt/utils/define-content-script";
import {
  SSE_PORT_NAME,
  STORAGE_KEY,
  type BackgroundToPortMessage,
  type FetchCallsRequestMessage,
  type FetchCallsResponseMessage,
  type PortToBackgroundMessage,
} from "../lib/protocol.js";

function createExtensionAdapter(): PlatformAdapter {
  let streamSeq = 0;

  return {
    async loadConfig(): Promise<Partial<PiModeConfig>> {
      const result = await browser.storage.local.get(STORAGE_KEY);
      const saved = result[STORAGE_KEY];
      return saved && typeof saved === "object" ? (saved as Partial<PiModeConfig>) : {};
    },

    async saveConfig(patch: Partial<PiModeConfig>): Promise<void> {
      const current = await this.loadConfig();
      await browser.storage.local.set({
        [STORAGE_KEY]: { ...current, ...patch },
      });
    },

    onConfigChange(listener: (patch: Partial<PiModeConfig>) => void): () => void {
      const handler = (
        changes: Record<string, { newValue?: unknown }>,
        areaName: string,
      ) => {
        if (areaName !== "local") return;
        const change = changes[STORAGE_KEY];
        if (change?.newValue && typeof change.newValue === "object") {
          listener(change.newValue as Partial<PiModeConfig>);
        }
      };
      browser.storage.onChanged.addListener(handler);
      return () => {
        browser.storage.onChanged.removeListener(handler);
      };
    },

    async fetchCalls(params: FetchCallsParams): Promise<ActivityCallsResponse> {
      const req: FetchCallsRequestMessage = {
        type: "gw-pi:fetch-calls",
        params,
      };
      const res = (await browser.runtime.sendMessage(req)) as FetchCallsResponseMessage | undefined;
      if (!res) {
        throw new Error("No response from background service worker.");
      }
      if (!res.ok) {
        const err = new Error(res.error) as Error & { status?: number };
        err.status = res.status;
        throw err;
      }
      return res.data;
    },

    openEventStream(params: OpenEventStreamParams, callbacks: SseStreamCallbacks): SseStreamHandle {
      const streamId = `s-${Date.now()}-${++streamSeq}`;
      const port = browser.runtime.connect({ name: SSE_PORT_NAME });
      let closed = false;

      port.onMessage.addListener((raw: unknown) => {
        if (closed) return;
        const msg = raw as BackgroundToPortMessage | undefined;
        if (!msg || msg.streamId !== streamId) return;

        if (msg.type === "open") {
          callbacks.onOpen?.();
        } else if (msg.type === "frame") {
          callbacks.onFrame(msg.frame);
        } else if (msg.type === "error") {
          closed = true;
          const err = new Error(msg.error) as Error & { status?: number };
          err.status = msg.status;
          callbacks.onError(err, msg.status);
          try {
            port.disconnect();
          } catch {
            // ignore
          }
        } else if (msg.type === "close") {
          closed = true;
          callbacks.onClose();
          try {
            port.disconnect();
          } catch {
            // ignore
          }
        }
      });

      port.onDisconnect.addListener(() => {
        if (!closed) {
          closed = true;
          callbacks.onClose();
        }
      });

      const startMsg: PortToBackgroundMessage = {
        type: "start",
        streamId,
        params,
      };
      port.postMessage(startMsg);

      return {
        close() {
          if (closed) return;
          closed = true;
          try {
            const stopMsg: PortToBackgroundMessage = { type: "stop", streamId };
            port.postMessage(stopMsg);
          } catch {
            // ignore
          }
          try {
            port.disconnect();
          } catch {
            // ignore
          }
        },
      };
    },
  };
}

export default defineContentScript({
  matches: ["https://gemini.google.com/app*"],
  runAt: "document_idle",
  async main() {
    const adapter = createExtensionAdapter();
    await mountPiMode(adapter);
  },
});
