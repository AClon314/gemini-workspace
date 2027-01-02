import assert from "node:assert/strict";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { describe, it } from "node:test";
import { ActivityStore } from "./activity-store.js";
import { openDatabase } from "./db/client.js";

function isoDaysAgo(daysAgo: number): string {
  return new Date(Date.now() - daysAgo * 86_400_000).toISOString();
}

describe("ActivityStore retention and client window", () => {
  it("enforces default 7-day client window and 30-day storage rotation with orphan binding cleanup", () => {
    const dir = mkdtempSync(join(tmpdir(), "gw-retention-"));
    try {
      const store = new ActivityStore(dir, 500, 100, {
        storageRetentionDays: 30,
        clientWindowDays: 7,
      });

      const recent = store.recordCall({
        mcpSessionId: "s-recent",
        tool: "read_file",
        args: { Path: "a.ts" },
        outputText: "ok",
        durationMs: 10,
        isError: false,
      });
      store.startTurn({
        deviceKeyId: "dev-retention",
        threadKey: "th_recent",
        threadTitle: "Recent",
        turnHash: "t_1",
        sinceCallId: 0,
      });
      store.endTurn({ deviceKeyId: "dev-retention", turnHash: "t_1" });

      const mid = store.recordCall({
        mcpSessionId: "s-mid",
        tool: "edit_file",
        args: { Path: "b.ts" },
        outputText: "ok",
        durationMs: 12,
        isError: false,
      });
      store.startTurn({
        deviceKeyId: "dev-retention",
        threadKey: "th_mid",
        threadTitle: "Mid",
        turnHash: "t_2",
        sinceCallId: recent.id,
      });
      store.endTurn({ deviceKeyId: "dev-retention", turnHash: "t_2" });

      const old = store.recordCall({
        mcpSessionId: "s-old",
        tool: "run_command",
        args: { CommandLine: "ls" },
        outputText: "ok",
        durationMs: 15,
        isError: false,
      });
      store.startTurn({
        deviceKeyId: "dev-retention",
        threadKey: "th_old",
        threadTitle: "Old",
        turnHash: "t_3",
        sinceCallId: mid.id,
      });
      store.endTurn({ deviceKeyId: "dev-retention", turnHash: "t_3" });

      // Backdate timestamps directly in SQLite to simulate 3d, 15d, and 45d old records
      const db = openDatabase(dir);
      try {
        db.sqlite.prepare("update mcp_activity_calls set created_at = ?, updated_at = ? where id = ?")
          .run(isoDaysAgo(3), isoDaysAgo(3), recent.id);
        db.sqlite.prepare("update mcp_activity_calls set created_at = ?, updated_at = ? where id = ?")
          .run(isoDaysAgo(15), isoDaysAgo(15), mid.id);
        db.sqlite.prepare("update mcp_activity_calls set created_at = ?, updated_at = ? where id = ?")
          .run(isoDaysAgo(45), isoDaysAgo(45), old.id);
      } finally {
        db.close();
      }

      // Default client query (7-day window): only sees 3-day-old record
      const defaultCalls = store.listCalls();
      assert.deepEqual(defaultCalls.map((c) => c.id), [recent.id]);
      assert.deepEqual(store.listThreads().map((t) => t.threadKey), ["th_recent"]);
      assert.deepEqual(store.listSessions().map((s) => s.mcpSessionId), ["s-recent"]);

      // Explicit includeAll / windowDays=0 before pruning sees all 3 stored records
      assert.equal(store.listCalls({ includeAll: true }).length, 3);
      assert.equal(store.listCalls({ windowDays: 0 }).length, 3);

      // Run 30-day storage rotation: deletes 45-day-old call + its orphaned binding
      const pruned = store.pruneExpired();
      assert.equal(pruned.deletedCalls, 1);
      assert.equal(pruned.deletedBindings, 1);

      // After rotation, 15-day-old and 3-day-old remain in storage, 45-day-old is gone
      const remainingAll = store.listCalls({ includeAll: true });
      assert.deepEqual(remainingAll.map((c) => c.id).sort((a, b) => a - b), [recent.id, mid.id]);

      store.close();
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });

  it("supports unlimited mode (storageRetentionDays=0, clientWindowDays=0, maxCalls=0) with no rotation", () => {
    const dir = mkdtempSync(join(tmpdir(), "gw-retention-unlim-"));
    try {
      const store = new ActivityStore(dir, 0, 100, {
        storageRetentionDays: 0,
        clientWindowDays: 0,
      });

      const old = store.recordCall({
        mcpSessionId: "s-ancient",
        tool: "read_file",
        args: {},
        outputText: "ok",
        durationMs: 5,
        isError: false,
      });

      const db = openDatabase(dir);
      try {
        db.sqlite.prepare("update mcp_activity_calls set created_at = ?, updated_at = ? where id = ?")
          .run(isoDaysAgo(180), isoDaysAgo(180), old.id);
      } finally {
        db.close();
      }

      const pruned = store.pruneExpired();
      assert.equal(pruned.deletedCalls, 0);
      assert.deepEqual(store.listCalls().map((c) => c.id), [old.id]);
      assert.deepEqual(store.getRetentionConfig(), {
        maxCalls: 0,
        storageRetentionDays: 0,
        clientWindowDays: 0,
      });

      store.close();
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });
});
