import {
  SseParser,
  buildCallsUrl,
  buildEventsUrl,
  type ActivityCallsResponse,
  type FetchCallsParams,
  type OpenEventStreamParams,
  type SseFrame,
} from "@gemini-workspace/pi-mode-core";

export interface FetchSseHandlers {
  onOpen(): void;
  onFrame(frame: SseFrame): void;
  onError(error: string, status?: number): void;
  onClose(): void;
}

export async function performFetchCalls(params: FetchCallsParams): Promise<ActivityCallsResponse> {
  const url = buildCallsUrl(params.serverUrl, params.session);
  const res = await fetch(url, {
    method: "GET",
    headers: {
      Authorization: `Bearer ${params.readToken}`,
      Accept: "application/json",
    },
    cache: "no-store",
  });

  if (!res.ok) {
    const err = new Error(`HTTP ${res.status} ${res.statusText}`) as Error & { status?: number };
    err.status = res.status;
    throw err;
  }

  return (await res.json()) as ActivityCallsResponse;
}

export function startFetchSseStream(
  params: OpenEventStreamParams,
  handlers: FetchSseHandlers,
): () => void {
  const controller = new AbortController();
  let closed = false;

  const run = async () => {
    const url = buildEventsUrl(params.serverUrl, params.session);
    const headers: Record<string, string> = {
      Authorization: `Bearer ${params.readToken}`,
      Accept: "text/event-stream",
    };
    if (params.lastEventId != null && params.lastEventId > 0) {
      headers["Last-Event-ID"] = String(params.lastEventId);
    }

    try {
      const res = await fetch(url, {
        method: "GET",
        headers,
        cache: "no-store",
        signal: controller.signal,
      });

      if (!res.ok) {
        if (!closed) {
          handlers.onError(`HTTP ${res.status} ${res.statusText}`, res.status);
        }
        return;
      }

      if (!res.body) {
        if (!closed) {
          handlers.onError("ReadableStream unavailable on SSE response.");
        }
        return;
      }

      if (!closed) handlers.onOpen();

      const reader = res.body.getReader();
      const decoder = new TextDecoder();
      const parser = new SseParser();

      while (!closed) {
        const { done, value } = await reader.read();
        if (done) break;
        const text = decoder.decode(value, { stream: true });
        for (const frame of parser.feed(text)) {
          if (!closed) handlers.onFrame(frame);
        }
      }

      const remaining = decoder.decode();
      if (remaining) {
        for (const frame of parser.feed(remaining)) {
          if (!closed) handlers.onFrame(frame);
        }
      }
      for (const frame of parser.flush()) {
        if (!closed) handlers.onFrame(frame);
      }

      if (!closed) handlers.onClose();
    } catch (err) {
      if (closed || controller.signal.aborted) return;
      const msg = err instanceof Error ? err.message : String(err);
      handlers.onError(msg);
    }
  };

  void run();

  return () => {
    closed = true;
    controller.abort();
  };
}
