import {
  SseParser,
  buildCallsUrl,
  buildEventsUrl,
  mountPiMode,
  type ActivityCallsResponse,
  type FetchCallsParams,
  type OpenEventStreamParams,
  type PiModeConfig,
  type PlatformAdapter,
  type SseStreamCallbacks,
  type SseStreamHandle,
} from "@gemini-space/pi-mode-core";

const STORAGE_KEY = "gw_pi_mode_config";

function readStoredConfig(): Partial<PiModeConfig> {
  try {
    const raw = GM_getValue<string | Partial<PiModeConfig> | undefined>(STORAGE_KEY, undefined);
    if (!raw) return {};
    if (typeof raw === "string") {
      return JSON.parse(raw) as Partial<PiModeConfig>;
    }
    if (typeof raw === "object") {
      return raw;
    }
  } catch {
    // Ignore malformed stored value
  }
  return {};
}

function writeStoredConfig(patch: Partial<PiModeConfig>): void {
  const merged = { ...readStoredConfig(), ...patch };
  GM_setValue(STORAGE_KEY, JSON.stringify(merged));
}

function createUserscriptAdapter(): PlatformAdapter {
  return {
    async loadConfig(): Promise<Partial<PiModeConfig>> {
      return readStoredConfig();
    },

    async saveConfig(patch: Partial<PiModeConfig>): Promise<void> {
      writeStoredConfig(patch);
    },

    fetchCalls(params: FetchCallsParams): Promise<ActivityCallsResponse> {
      return new Promise((resolve, reject) => {
        const url = buildCallsUrl(params.serverUrl, params.session);
        GM_xmlhttpRequest({
          method: "GET",
          url,
          headers: {
            Authorization: `Bearer ${params.readToken}`,
            Accept: "application/json",
          },
          timeout: 15_000,
          onload(res) {
            if (res.status < 200 || res.status >= 300) {
              const err = new Error(`HTTP ${res.status} ${res.statusText}`) as Error & { status?: number };
              err.status = res.status;
              reject(err);
              return;
            }
            try {
              resolve(JSON.parse(res.responseText) as ActivityCallsResponse);
            } catch (err) {
              reject(err instanceof Error ? err : new Error("Invalid JSON response"));
            }
          },
          onerror(res) {
            const err = new Error(`Network error (${res.status || "offline"})`) as Error & { status?: number };
            if (res.status) err.status = res.status;
            reject(err);
          },
          ontimeout() {
            reject(new Error("Request timed out"));
          },
        });
      });
    },

    openEventStream(params: OpenEventStreamParams, callbacks: SseStreamCallbacks): SseStreamHandle {
      const url = buildEventsUrl(params.serverUrl, params.session);
      const headers: Record<string, string> = {
        Authorization: `Bearer ${params.readToken}`,
        Accept: "text/event-stream",
      };
      if (params.lastEventId != null && params.lastEventId > 0) {
        headers["Last-Event-ID"] = String(params.lastEventId);
      }

      const parser = new SseParser();
      let consumedOffset = 0;
      let opened = false;
      let closed = false;

      const drainResponse = (responseText: string | undefined) => {
        if (!responseText || responseText.length <= consumedOffset) return;
        const delta = responseText.slice(consumedOffset);
        consumedOffset = responseText.length;
        for (const frame of parser.feed(delta)) {
          if (!closed) callbacks.onFrame(frame);
        }
      };

      const req = GM_xmlhttpRequest({
        method: "GET",
        url,
        headers,
        onreadystatechange(res) {
          if (closed) return;
          if (res.readyState >= 2 && res.status >= 400) {
            closed = true;
            const err = new Error(`HTTP ${res.status} ${res.statusText}`) as Error & { status?: number };
            err.status = res.status;
            callbacks.onError(err, res.status);
            req.abort?.();
            return;
          }
          if (res.readyState >= 2 && res.status >= 200 && res.status < 300 && !opened) {
            opened = true;
            callbacks.onOpen?.();
          }
          if (res.readyState === 3) {
            drainResponse(res.responseText);
          }
        },
        onprogress(res) {
          if (closed) return;
          if (res.status >= 400) return;
          if (!opened && res.status >= 200 && res.status < 300) {
            opened = true;
            callbacks.onOpen?.();
          }
          drainResponse(res.responseText);
        },
        onload(res) {
          if (closed) return;
          if (res.status >= 400) {
            closed = true;
            const err = new Error(`HTTP ${res.status} ${res.statusText}`) as Error & { status?: number };
            err.status = res.status;
            callbacks.onError(err, res.status);
            return;
          }
          drainResponse(res.responseText);
          for (const frame of parser.flush()) {
            if (!closed) callbacks.onFrame(frame);
          }
          closed = true;
          callbacks.onClose();
        },
        onerror(res) {
          if (closed) return;
          closed = true;
          const err = new Error(`Event stream error (${res.status || "offline"})`) as Error & { status?: number };
          if (res.status) err.status = res.status;
          callbacks.onError(err, res.status || undefined);
        },
        onabort() {
          closed = true;
        },
      });

      return {
        close() {
          if (closed) return;
          closed = true;
          try {
            req.abort?.();
          } catch {
            // ignore
          }
        },
      };
    },
  };
}

async function bootstrap(): Promise<void> {
  const adapter = createUserscriptAdapter();
  const controller = await mountPiMode(adapter);

  if (typeof GM_registerMenuCommand === "function") {
    GM_registerMenuCommand("Toggle Gemini Trace", () => {
      void controller.toggleEnabled();
    });
    GM_registerMenuCommand("Open Gemini Trace Trace Drawer", () => {
      controller.openDrawer();
    });
    GM_registerMenuCommand("Gemini Trace Settings", () => {
      controller.openSettings();
    });
  }
}

void bootstrap();
