import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { PiModeStore } from "./store.js";
import { ActivityStreamClient } from "./stream-client.js";
import type {
  ActivityCallsResponse,
  PlatformAdapter,
  SseStreamCallbacks,
} from "./types.js";

describe("ActivityStreamClient", () => {
  it("hydrates initial snapshot, applies SSE events, and resyncs on resync frame", async () => {
    let fetchCount = 0;
    let capturedCallbacks: SseStreamCallbacks | null = null;
    let lastRequestedEventId: number | undefined;

    const adapter: PlatformAdapter = {
      async loadConfig() {
        return {};
      },
      async saveConfig() {},
      async fetchCalls(): Promise<ActivityCallsResponse> {
        fetchCount += 1;
        return {
          activeSessions: 1,
          latestEventId: fetchCount === 1 ? 5 : 9,
          sessions: [],
          calls: [
            {
              id: 1,
              createdAt: "2026-12-31T12:00:00.000Z",
              updatedAt: "2026-12-31T12:00:01.000Z",
              mcpSessionId: "sess-1",
              parentMcpSessionId: null,
              agentId: null,
              tool: "read_file",
              argsJson: "{}",
              outputPreview: "hello",
              durationMs: 25,
              isError: false,
              status: "ok",
            },
          ],
        };
      },
      openEventStream(params, callbacks) {
        lastRequestedEventId = params.lastEventId;
        capturedCallbacks = callbacks;
        callbacks.onOpen?.();
        return { close() {} };
      },
    };

    const store = new PiModeStore({
      enabled: true,
      serverUrl: "http://127.0.0.1:7677",
      readToken: "secret-read-token-1234",
    });
    const client = new ActivityStreamClient(adapter, store);
    client.start();

    await new Promise((r) => setTimeout(r, 20));
    assert.equal(fetchCount, 1);
    assert.equal(lastRequestedEventId, 5);
    assert.equal(store.getState().connectionState, "connected");
    assert.equal(store.getState().calls.length, 1);

    capturedCallbacks!.onFrame({
      id: "6",
      event: "call.started",
      data: JSON.stringify({
        eventId: 6,
        type: "call.started",
        timestamp: "2026-12-31T12:00:02.000Z",
        mcpSessionId: "sess-2",
        call: {
          id: 2,
          createdAt: "2026-12-31T12:00:02.000Z",
          updatedAt: "2026-12-31T12:00:02.000Z",
          mcpSessionId: "sess-2",
          parentMcpSessionId: null,
          agentId: null,
          tool: "batch_search",
          argsJson: "{\"queries\":[{\"pattern\":\"foo\"}]}",
          outputPreview: "",
          durationMs: 0,
          isError: false,
          status: "running",
        },
      }),
    });

    assert.equal(store.getState().latestEventId, 6);
    assert.equal(store.getState().calls.length, 2);
    assert.equal(store.getState().calls[0]?.status, "running");

    // Trigger resync
    capturedCallbacks!.onFrame({
      event: "resync",
      data: JSON.stringify({ reason: "buffer_gap", latestEventId: 9 }),
    });
    await new Promise((r) => setTimeout(r, 20));
    assert.equal(fetchCount, 2);
    assert.equal(store.getState().latestEventId, 9);

    client.stop();
  });

  it("stops retrying on 401 unauthorized", async () => {
    const adapter: PlatformAdapter = {
      async loadConfig() {
        return {};
      },
      async saveConfig() {},
      async fetchCalls() {
        const err = new Error("Unauthorized") as Error & { status?: number };
        err.status = 401;
        throw err;
      },
      openEventStream() {
        throw new Error("should not open stream on 401");
      },
    };

    const store = new PiModeStore({
      enabled: true,
      serverUrl: "http://127.0.0.1:7677",
      readToken: "bad-token",
    });
    const client = new ActivityStreamClient(adapter, store);
    client.start();
    await new Promise((r) => setTimeout(r, 20));
    assert.equal(store.getState().connectionState, "unauthorized");
    client.stop();
  });
});
