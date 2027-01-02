import assert from "node:assert/strict";
import { generateKeyPairSync, sign } from "node:crypto";
import { mkdtempSync, rmSync } from "node:fs";
import type { AddressInfo } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import express from "express";
import { ActivityStore } from "./activity-store.js";
import { createActivityWebRouter, SPACE_WEB_PATH } from "./activity-web.js";
import { addAuthorizedDevice, buildChallengeSigningPayload } from "./device-auth.js";

function createTempDir(): string {
  return mkdtempSync(join(tmpdir(), "gw-activity-test-"));
}

test("ActivityStore tracks running -> ok/error lifecycle and replays events with resync detection", () => {
  const dir = createTempDir();
  const store = new ActivityStore(dir, 100, 50);
  try {
    const started = store.startCall({
      mcpSessionId: "sess-1",
      tool: "read_file",
      args: { Path: "/tmp/a.txt" },
    });
    assert.equal(started.status, "running");
    assert.equal(started.isError, false);

    const sessionsWhileRunning = store.listSessions();
    assert.equal(sessionsWhileRunning.length, 1);
    assert.equal(sessionsWhileRunning[0]?.runningCount, 1);

    const finished = store.finishCall(started.id, {
      outputText: "hello world",
      durationMs: 42,
      isError: false,
    });
    assert.ok(finished);
    assert.equal(finished.status, "ok");
    assert.equal(finished.durationMs, 42);
    assert.equal(finished.outputPreview, "hello world");

    const sessionsAfter = store.listSessions();
    assert.equal(sessionsAfter[0]?.runningCount, 0);
    assert.equal(sessionsAfter[0]?.errorCount, 0);

    // Replay since event 1 should return event 2 (call.finished)
    const replay = store.replaySince(1);
    assert.equal(replay.resyncRequired, false);
    assert.equal(replay.events.length, 1);
    assert.equal(replay.events[0]?.type, "call.finished");

    // Replaying from a future event ID (e.g. after server restart) requests resync
    const futureReplay = store.replaySince(999);
    assert.equal(futureReplay.resyncRequired, true);
    assert.equal(futureReplay.events.length, 0);

    // Overflow buffer (>50 events) and verify gap triggers resync
    for (let i = 0; i < 60; i++) {
      store.emitAgentEvent("agent.updated", { agentId: `a-${i}` }, "sess-1");
    }
    const gapReplay = store.replaySince(1);
    assert.equal(gapReplay.resyncRequired, true);
  } finally {
    store.close();
    rmSync(dir, { recursive: true, force: true });
  }
});

test("ActivityStore computes server-side tok/s for >=30 token calls and filters <30 token calls", () => {
  const dir = createTempDir();
  const store = new ActivityStore(dir, 100, 50);
  try {
    const t0 = 1_700_000_000_000;
    // First call in session has no prior finish timestamp -> toksPerSec is null
    const c1 = store.startCall({
      mcpSessionId: "sess-tok",
      tool: "read_file",
      args: { Path: "/tmp/example.ts" },
      nowMs: t0,
    });
    assert.equal(c1.toksPerSec, null);
    assert.equal(c1.genMs, null);
    store.finishCall(c1.id, { outputText: "ok", durationMs: 50, isError: false, nowMs: t0 + 50 });

    // Second call has <30 tokens -> filtered out (toksPerSec remains null)
    const c2 = store.startCall({
      mcpSessionId: "sess-tok",
      tool: "read_file",
      args: { Path: "/tmp/b.ts" },
      nowMs: t0 + 2_050,
    });
    assert.ok(c2.argsTokens < 30);
    assert.equal(c2.genMs, 2_000);
    assert.equal(c2.toksPerSec, null);
    store.finishCall(c2.id, { outputText: "ok", durationMs: 20, isError: false, nowMs: t0 + 2_070 });

    // Third call has >=30 tokens after a 2000ms generation gap -> computes tok/s and persists to SQLite
    const bigPayload = "const value = 12345;\n".repeat(25);
    const c3 = store.startCall({
      mcpSessionId: "sess-tok",
      tool: "write_file",
      args: { Path: "/tmp/out.ts", Content: bigPayload },
      nowMs: t0 + 4_070,
    });
    assert.ok(c3.argsTokens >= 30);
    assert.equal(c3.genMs, 2_000);
    assert.ok(c3.toksPerSec !== null && c3.toksPerSec > 10);
    const finished3 = store.finishCall(c3.id, { outputText: "written", durationMs: 30, isError: false, nowMs: t0 + 4_100 });
    assert.equal(finished3?.toksPerSec, c3.toksPerSec);

    // Verify persisted in SQLite across listCalls
    const listed = store.listCalls({ mcpSessionId: "sess-tok", includeAll: true });
    const persisted3 = listed.find((c) => c.id === c3.id);
    assert.equal(persisted3?.argsTokens, c3.argsTokens);
    assert.equal(persisted3?.genMs, 2_000);
    assert.equal(persisted3?.toksPerSec, c3.toksPerSec);
  } finally {
    store.close();
    rmSync(dir, { recursive: true, force: true });
  }
});

test("ActivityStore reconciles orphaned running calls on startup", () => {
  const dir = createTempDir();
  const store1 = new ActivityStore(dir, 100, 50);
  let orphanId = 0;
  try {
    const started = store1.startCall({
      mcpSessionId: "sess-restart",
      tool: "run_command",
      args: { CommandLine: "systemctl --user restart gemini-workspace.service" },
    });
    orphanId = started.id;
    assert.equal(started.status, "running");
  } finally {
    store1.close();
  }

  const store2 = new ActivityStore(dir, 100, 50);
  try {
    const calls = store2.listCalls({ mcpSessionId: "sess-restart", includeAll: true });
    const recovered = calls.find((c) => c.id === orphanId);
    assert.ok(recovered);
    assert.equal(recovered.status, "error");
    assert.equal(recovered.isError, true);
    assert.equal(recovered.outputPreview, "(interrupted by server restart)");
    const sessions = store2.listSessions({ includeAll: true });
    assert.equal(sessions[0]?.runningCount, 0);
  } finally {
    store2.close();
    rmSync(dir, { recursive: true, force: true });
  }
});

test("Activity web API enforces ECDSA device auth (DER & WebCrypto P1363), rejects query tokens, checks Origin allowlist, and streams SSE", async () => {
  const dir = createTempDir();
  const store = new ActivityStore(dir, 100, 50);
  const devicesPath = join(dir, "authorized_devices.json");
  const { publicKey, privateKey } = generateKeyPairSync("ec", { namedCurve: "P-256" });
  const publicKeyPem = publicKey.export({ type: "spki", format: "pem" }).toString();
  const device = addAuthorizedDevice(devicesPath, publicKeyPem, "test-ecdsa-device");
  const allowedExtOrigin = "chrome-extension://abcdefghijklmnop";

  const app = express();
  app.use(
    SPACE_WEB_PATH,
    createActivityWebRouter({
      authorizedDevicesPath: devicesPath,
      allowedOrigins: [allowedExtOrigin],
      sseHeartbeatMs: 5_000,
      activity: store,
      activeMcpSessions: () => 2,
    }),
  );

  const server = await new Promise<ReturnType<typeof app.listen>>((resolve) => {
    const s = app.listen(0, "127.0.0.1", () => resolve(s));
  });
  const port = (server.address() as AddressInfo).port;
  const baseUrl = `http://127.0.0.1:${port}${SPACE_WEB_PATH}`;

  try {
    // 1. Unauthenticated -> 401
    const unauth = await fetch(`${baseUrl}/api/calls`);
    assert.equal(unauth.status, 401);

    // 2. Token in URL query -> 400
    const queryTokenRes = await fetch(`${baseUrl}/api/calls?token=gt_dummy`);
    assert.equal(queryTokenRes.status, 400);

    // 3. Unauthorized keyId -> 403
    const badKeyCh = await fetch(`${baseUrl}/api/auth/challenge`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ keyId: "0000000000000000" }),
    });
    assert.equal(badKeyCh.status, 403);

    // 4. ECDSA challenge-verify with DER signature -> Bearer session token
    const chRes = await fetch(`${baseUrl}/api/auth/challenge`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ keyId: device.keyId }),
    });
    assert.equal(chRes.status, 200);
    const ch = (await chRes.json()) as { challengeId: string; nonce: string };
    const payload = buildChallengeSigningPayload(ch.challengeId, ch.nonce, device.keyId);
    const derSig = sign("sha256", Buffer.from(payload, "utf8"), privateKey);
    const verifyRes = await fetch(`${baseUrl}/api/auth/verify`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        challengeId: ch.challengeId,
        keyId: device.keyId,
        signature: derSig.toString("base64"),
      }),
    });
    assert.equal(verifyRes.status, 200);
    const { token: sessionToken } = (await verifyRes.json()) as { token: string };
    assert.match(sessionToken, /^gt_/);

    // 4b. ECDSA challenge-verify with IEEE P1363 signature (WebCrypto) + setCookie: true
    const ch2Res = await fetch(`${baseUrl}/api/auth/challenge`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ keyId: device.keyId }),
    });
    const ch2 = (await ch2Res.json()) as { challengeId: string; nonce: string };
    const payload2 = buildChallengeSigningPayload(ch2.challengeId, ch2.nonce, device.keyId);
    const p1363Sig = sign("sha256", Buffer.from(payload2, "utf8"), {
      key: privateKey,
      dsaEncoding: "ieee-p1363",
    });
    assert.equal(p1363Sig.length, 64);
    const verify2Res = await fetch(`${baseUrl}/api/auth/verify`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        challengeId: ch2.challengeId,
        keyId: device.keyId,
        signature: p1363Sig.toString("base64"),
        setCookie: true,
      }),
    });
    assert.equal(verify2Res.status, 200);
    const cookie = verify2Res.headers.get("set-cookie")?.split(";")[0] ?? "";
    assert.match(cookie, /^gemini_space_web_session=gt_/);

    const cookieCalls = await fetch(`${baseUrl}/api/calls`, { headers: { cookie } });
    assert.equal(cookieCalls.status, 200);

    // Logout revokes cookie session
    const logoutRes = await fetch(`${baseUrl}/logout`, {
      method: "POST",
      headers: { cookie },
      redirect: "manual",
    });
    assert.equal(logoutRes.status, 303);
    const revokedCalls = await fetch(`${baseUrl}/api/calls`, { headers: { cookie } });
    assert.equal(revokedCalls.status, 401);

    // 5. Disallowed Origin -> 403
    const badOrigin = await fetch(`${baseUrl}/api/calls`, {
      headers: {
        Authorization: `Bearer ${sessionToken}`,
        Origin: "https://evil.example",
      },
    });
    assert.equal(badOrigin.status, 403);

    // 6. Allowlisted extension Origin -> OPTIONS 204 & GET 200 with exact ACAO
    const preflight = await fetch(`${baseUrl}/api/events`, {
      method: "OPTIONS",
      headers: { Origin: allowedExtOrigin },
    });
    assert.equal(preflight.status, 204);
    assert.equal(preflight.headers.get("access-control-allow-origin"), allowedExtOrigin);

    const callsRes = await fetch(`${baseUrl}/api/calls`, {
      headers: {
        Authorization: `Bearer ${sessionToken}`,
        Origin: allowedExtOrigin,
      },
    });
    assert.equal(callsRes.status, 200);
    assert.equal(callsRes.headers.get("access-control-allow-origin"), allowedExtOrigin);
    const callsJson = await callsRes.json() as { activeSessions: number; latestEventId: number; calls: unknown[] };
    assert.equal(callsJson.activeSessions, 2);
    assert.equal(callsJson.latestEventId, 0);

    // 7. Live SSE stream with call.started -> call.finished
    const ac = new AbortController();
    const sseRes = await fetch(`${baseUrl}/api/events`, {
      headers: {
        Authorization: `Bearer ${sessionToken}`,
        Origin: allowedExtOrigin,
      },
      signal: ac.signal,
    });
    assert.equal(sseRes.status, 200);
    assert.match(sseRes.headers.get("content-type") ?? "", /text\/event-stream/);
    assert.equal(sseRes.headers.get("x-accel-buffering"), "no");

    const reader = sseRes.body!.getReader();
    const decoder = new TextDecoder();
    let buffer = "";

    const readUntil = async (predicate: (text: string) => boolean): Promise<string> => {
      const deadline = Date.now() + 3_000;
      while (!predicate(buffer) && Date.now() < deadline) {
        const chunk = await reader.read();
        if (chunk.done) break;
        buffer += decoder.decode(chunk.value, { stream: true });
      }
      return buffer;
    };

    await readUntil((t) => t.includes("event: ready"));
    assert.match(buffer, /event: ready/);

    const started = store.startCall({
      mcpSessionId: "sess-sse",
      tool: "batch_search",
      args: { pattern: "foo" },
    });
    await readUntil((t) => t.includes("event: call.started"));
    assert.match(buffer, /id: 1\nevent: call\.started/);

    store.finishCall(started.id, {
      outputText: "matched 3 lines",
      durationMs: 18,
      isError: false,
    });
    await readUntil((t) => t.includes("event: call.finished"));
    assert.match(buffer, /id: 2\nevent: call\.finished/);

    ac.abort();
    await reader.cancel().catch(() => {});

    // 8. Reconnect with Last-Event-ID: 1 replays only event 2
    const ac2 = new AbortController();
    const replayRes = await fetch(`${baseUrl}/api/events`, {
      headers: {
        Authorization: `Bearer ${sessionToken}`,
        "Last-Event-ID": "1",
      },
      signal: ac2.signal,
    });
    assert.equal(replayRes.status, 200);
    const reader2 = replayRes.body!.getReader();
    let buf2 = "";
    while (!buf2.includes("event: ready")) {
      const chunk = await reader2.read();
      if (chunk.done) break;
      buf2 += decoder.decode(chunk.value, { stream: true });
    }
    assert.doesNotMatch(buf2, /event: call\.started/);
    assert.match(buf2, /id: 2\nevent: call\.finished/);
    ac2.abort();
    await reader2.cancel().catch(() => {});
  } finally {
    store.close();
    await new Promise<void>((resolve) => server.close(() => resolve()));
    rmSync(dir, { recursive: true, force: true });
  }
});

test("ActivityStore turn lifecycle supports retroactive catch-up bind, inline auto-bind, draining, and multi-device fail-unbound", () => {
  const dir = mkdtempSync(join(tmpdir(), "gemini-space-turn-lifecycle-"));
  const store = new ActivityStore(dir, 50, 50);
  try {
    // 1. Call races ahead of turn.start -> retroactively claimed via sinceCallId
    const preCall = store.startCall({ mcpSessionId: "s1", tool: "read_file", args: { Path: "/a" } });
    assert.equal(preCall.binding, null);
    const earlyCall = store.startCall({ mcpSessionId: "s1", tool: "edit_file", args: { Path: "/b" } });
    assert.equal(earlyCall.binding, null);

    const startedA = store.startTurn({
      deviceKeyId: "devA",
      turnHash: "t_alpha",
      threadKey: "th_1",
      threadTitle: "Thread 1",
      promptPreview: "Fix bug",
      sinceCallId: preCall.id,
    });
    assert.deepEqual(startedA.retroBoundCallIds, [earlyCall.id]);

    // 2. Subsequent call auto-binds inline when devA is the sole active turn
    const liveCall = store.startCall({ mcpSessionId: "s1", tool: "run_command", args: { CommandLine: "ls" } });
    assert.equal(liveCall.binding?.turnHash, "t_alpha");

    // 3. Second concurrent active device -> Fail-Unbound (never corrupts attribution)
    store.startTurn({
      deviceKeyId: "devB",
      turnHash: "t_beta",
      threadKey: "th_2",
      threadTitle: "Thread 2",
      promptPreview: "Other task",
    });
    const ambiguousCall = store.startCall({ mcpSessionId: "s2", tool: "batch_search", args: {} });
    assert.equal(ambiguousCall.binding, null);

    // 4. Draining devA immediately lets devB resume unambiguous inline auto-binding
    store.drainTurn({ deviceKeyId: "devA", turnHash: "t_alpha", reason: "screen_off" });
    const devBCall = store.startCall({ mcpSessionId: "s2", tool: "read_file", args: { Path: "/c" } });
    assert.equal(devBCall.binding?.turnHash, "t_beta");

    // 5. Stale endTurn with mismatched turnHash is ignored; matching turnHash ends cleanly
    assert.equal(store.endTurn({ deviceKeyId: "devB", turnHash: "t_wrong" }), null);
    assert.equal(store.getActiveTurn("devB")?.turnHash, "t_beta");
    const endedB = store.endTurn({ deviceKeyId: "devB", turnHash: "t_beta", reason: "completed" });
    assert.equal(endedB?.status, "ended");
    assert.equal(store.endTurn({ deviceKeyId: "devA", turnHash: "t_alpha", reason: "screen_off" })?.status, "ended");
    assert.equal(store.listActiveTurns().length, 0);
  } finally {
    store.close();
    rmSync(dir, { recursive: true, force: true });
  }
});
