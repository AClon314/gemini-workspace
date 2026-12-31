import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { clusterSubagentLanes, summarizeToolCall } from "./session-clustering.js";
import type { ActivityCallRecord } from "./types.js";

function makeCall(overrides: Partial<ActivityCallRecord> & { id: number; mcpSessionId: string }): ActivityCallRecord {
  return {
    createdAt: "2026-12-31T12:00:00.000Z",
    updatedAt: "2026-12-31T12:00:01.000Z",
    parentMcpSessionId: null,
    agentId: null,
    tool: "read_file",
    argsJson: "{\"Path\":\"/repo/src/index.ts\"}",
    outputPreview: "ok",
    durationMs: 100,
    isError: false,
    status: "ok",
    ...overrides,
  };
}

describe("session-clustering", () => {
  it("clusters concurrent MCP sessions into subagent lanes with running prioritized and Follow Latest vs Pin", () => {
    const nowMs = Date.parse("2026-12-31T12:00:30.000Z");
    const calls: ActivityCallRecord[] = [
      makeCall({
        id: 1,
        mcpSessionId: "sess-aaaa-1111",
        tool: "batch_search",
        argsJson: "{\"queries\":[{\"pattern\":\"ActivityStore\"},{\"pattern\":\"SSE\"}]}",
        createdAt: "2026-12-31T12:00:05.000Z",
        updatedAt: "2026-12-31T12:00:08.000Z",
      }),
      makeCall({
        id: 2,
        mcpSessionId: "sess-bbbb-2222",
        tool: "run_command",
        argsJson: "{\"CommandLine\":\"pnpm test\"}",
        status: "running",
        createdAt: "2026-12-31T12:00:10.000Z",
        updatedAt: "2026-12-31T12:00:10.000Z",
      }),
      makeCall({
        id: 3,
        mcpSessionId: "sess-old-3333",
        tool: "read_file",
        createdAt: "2026-12-31T11:00:00.000Z",
        updatedAt: "2026-12-31T11:00:01.000Z",
      }),
    ];

    const followLatest = clusterSubagentLanes({
      calls,
      sessions: [],
      pinnedSessionId: null,
      nowMs,
    });

    assert.equal(followLatest.lanes.length, 3);
    assert.equal(followLatest.activeLanes.length, 2);
    assert.equal(followLatest.concurrentCount, 2);
    assert.equal(followLatest.runningSessionCount, 1);
    assert.equal(followLatest.runningCallCount, 1);
    assert.equal(followLatest.focusedSessionId, "sess-bbbb-2222");
    assert.equal(followLatest.isPinned, false);
    assert.equal(followLatest.lanes[0]?.shortId, "sess-bbb");

    const pinned = clusterSubagentLanes({
      calls,
      sessions: [],
      pinnedSessionId: "sess-aaaa-1111",
      nowMs,
    });
    assert.equal(pinned.focusedSessionId, "sess-aaaa-1111");
    assert.equal(pinned.isPinned, true);
  });

  it("summarizes tool calls cleanly from args JSON", () => {
    assert.equal(
      summarizeToolCall("read_file", "{\"Path\":\"/workspace/gemini-workspace/HANDOFF.md\"}"),
      "read_file · …/gemini-workspace/HANDOFF.md",
    );
    assert.equal(
      summarizeToolCall("run_command", "{\"CommandLine\":\"pnpm build && pnpm test\"}"),
      "run_command · pnpm build && pnpm test",
    );
  });
});
