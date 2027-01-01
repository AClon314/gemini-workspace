import { gzipSync } from "node:zlib";
import express, { type Request, type Response, type Router } from "express";
import type { ActivityEvent, ActivityStore } from "./activity-store.js";
import { DeviceAuthManager } from "./device-auth.js";

export const SPACE_WEB_PATH = "/web";
const SESSION_COOKIE = "gemini_space_web_session";
const SESSION_COOKIE_MAX_AGE_SEC = 24 * 60 * 60;

export interface McpInspectPayload {
  name: string;
  version: string;
  instructions: string;
  tools: Array<{
    name: string;
    description?: string;
    inputSchema?: Record<string, unknown>;
  }>;
}

export interface ActivityWebOptions {
  authorizedDevicesPath?: string;
  allowedOrigins?: string[];
  sseHeartbeatMs?: number;
  activity: ActivityStore;
  activeMcpSessions: () => number;
  emergencyStop?: () => { killedTasks: number; killedExecutions: number };
  mcpInspect?: () => McpInspectPayload;
}

export function createActivityWebRouter(options: ActivityWebOptions): Router {
  const {
    authorizedDevicesPath,
    allowedOrigins = [],
    sseHeartbeatMs = 15_000,
    activity,
    activeMcpSessions,
    emergencyStop,
    mcpInspect,
  } = options;
  const router = express.Router();
  const deviceAuth = new DeviceAuthManager(authorizedDevicesPath);
  const allowedOriginSet = new Set(
    allowedOrigins.map((o) => o.trim()).filter((o) => o.length > 0 && o !== "*"),
  );

  router.use(express.urlencoded({ extended: false, limit: "32kb" }));
  router.use(express.json({ limit: "64kb" }));

  router.use((_req, res, next) => {
    res.setHeader("X-Frame-Options", "DENY");
    res.setHeader("X-Content-Type-Options", "nosniff");
    res.setHeader("Referrer-Policy", "no-referrer");
    res.setHeader("Cache-Control", "no-store");
    next();
  });

  const getAuthenticatedKeyId = (req: Request): string | null => {
    const cookieTok = parseCookie(req.header("cookie"), SESSION_COOKIE);
    if (cookieTok) {
      const k = deviceAuth.getSessionKeyId(cookieTok);
      if (k) return k;
    }
    const authHeader = req.header("authorization");
    if (authHeader) {
      const match = /^Bearer\s+(.+)$/i.exec(authHeader.trim());
      if (match) {
        const k = deviceAuth.getSessionKeyId(match[1]!.trim());
        if (k) return k;
      }
    }
    return null;
  };

  const isCookieAuthenticated = (req: Request): boolean => {
    const token = parseCookie(req.header("cookie"), SESSION_COOKIE);
    if (!token) return false;
    return deviceAuth.validateSessionToken(token);
  };

  const isBearerAuthenticated = (req: Request): boolean => {
    const authHeader = req.header("authorization");
    if (!authHeader) return false;
    const match = /^Bearer\s+(.+)$/i.exec(authHeader.trim());
    if (!match) return false;
    return deviceAuth.validateSessionToken(match[1]!.trim());
  };

  const checkApiOrigin = (req: Request, res: Response): boolean => {
    const origin = req.header("origin")?.trim();
    if (!origin) return true;

    const sameOrigin = `${isHttpsRequest(req) ? "https" : "http"}://${req.header("host") ?? ""}`;
    if (origin === sameOrigin) {
      return true;
    }

    if (allowedOriginSet.has(origin)) {
      res.setHeader("Access-Control-Allow-Origin", origin);
      res.setHeader("Vary", "Origin");
      res.setHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
      res.setHeader("Access-Control-Allow-Headers", "Authorization, Content-Type, Last-Event-ID");
      return true;
    }

    res.status(403).json({ error: "Origin not allowed" });
    return false;
  };

  const checkApiAuth = (req: Request, res: Response): boolean => {
    if (typeof req.query.token === "string" && req.query.token.length > 0) {
      res.status(400).json({ error: "Token in URL query is not allowed; use Authorization header or session cookie." });
      return false;
    }
    if (!isCookieAuthenticated(req) && !isBearerAuthenticated(req)) {
      res.status(401).json({ error: "Unauthorized" });
      return false;
    }
    return true;
  };

  router.post("/logout", (req, res) => {
    const token = parseCookie(req.header("cookie"), SESSION_COOKIE);
    if (token) deviceAuth.revokeSessionToken(token);
    res.setHeader(
      "Set-Cookie",
      `${SESSION_COOKIE}=; HttpOnly; SameSite=Strict; Path=${SPACE_WEB_PATH}; Max-Age=0`,
    );
    res.redirect(303, `${SPACE_WEB_PATH}/`);
  });

  router.options(["/api/calls", "/api/events", "/api/bindings", "/api/kill-all", "/api/mcp/inspect", "/api/devices", "/api/devices/revoke", "/api/prune", "/api/auth/challenge", "/api/auth/verify"], (req, res) => {
    if (!checkApiOrigin(req, res)) return;
    res.status(204).end();
  });

  router.post("/api/auth/challenge", (req, res) => {
    if (!checkApiOrigin(req, res)) return;
    const keyId = String((req.body as { keyId?: unknown } | undefined)?.keyId ?? "").trim();
    if (!keyId) {
      res.status(400).json({ error: "Missing keyId" });
      return;
    }
    const ch = deviceAuth.createChallenge(keyId);
    if (!ch) {
      res.status(403).json({ error: "Device public key not authorized", keyId });
      return;
    }
    res.json(ch);
  });

  router.post("/api/auth/verify", (req, res) => {
    if (!checkApiOrigin(req, res)) return;
    const body = (req.body ?? {}) as {
      challengeId?: unknown;
      keyId?: unknown;
      signature?: unknown;
      setCookie?: unknown;
    };
    const challengeId = String(body.challengeId ?? "").trim();
    const keyId = String(body.keyId ?? "").trim();
    const signature = String(body.signature ?? "").trim();
    if (!challengeId || !keyId || !signature) {
      res.status(400).json({ error: "Missing challengeId, keyId, or signature" });
      return;
    }
    const sess = deviceAuth.verifyChallenge(challengeId, keyId, signature);
    if (!sess) {
      res.status(401).json({ error: "Invalid or expired challenge signature" });
      return;
    }
    if (body.setCookie === true) {
      const secureAttr = isHttpsRequest(req) ? "; Secure" : "";
      res.setHeader(
        "Set-Cookie",
        `${SESSION_COOKIE}=${sess.token}; HttpOnly; SameSite=Strict; Path=${SPACE_WEB_PATH}; Max-Age=${SESSION_COOKIE_MAX_AGE_SEC}${secureAttr}`,
      );
    }
    res.json({
      token: sess.token,
      expiresAt: sess.expiresAt,
      keyId: sess.keyId,
      label: sess.label,
    });
  });

  router.get("/api/calls", (req, res) => {
    if (!checkApiOrigin(req, res)) return;
    if (!checkApiAuth(req, res)) return;

    const sessionFilter = typeof req.query.session === "string" && req.query.session
      ? req.query.session
      : undefined;
    const threadFilter = typeof req.query.thread === "string" && req.query.thread
      ? req.query.thread
      : undefined;
    const turnFilter = typeof req.query.turn === "string" && req.query.turn
      ? req.query.turn
      : undefined;
    const includeAll = req.query.all === "1" || req.query.all === "true";
    const parsedDays = typeof req.query.days === "string" && /^\d+$/.test(req.query.days.trim())
      ? Number.parseInt(req.query.days.trim(), 10)
      : undefined;
    const parsedLimit = typeof req.query.limit === "string" && /^\d+$/.test(req.query.limit.trim())
      ? Math.max(1, Math.min(150, Number.parseInt(req.query.limit.trim(), 10)))
      : 150;
    const windowOpts = { windowDays: parsedDays, includeAll };
    const payload = {
      activeSessions: activeMcpSessions(),
      latestEventId: activity.latestEventId(),
      retention: activity.getRetentionConfig(),
      sessions: activity.listSessions(windowOpts),
      threads: activity.listThreads(windowOpts),
      calls: activity.listCalls({
        mcpSessionId: sessionFilter,
        threadKey: threadFilter,
        turnHash: turnFilter,
        limit: parsedLimit,
        ...windowOpts,
      }),
    };
    const jsonBuf = Buffer.from(JSON.stringify(payload), "utf8");
    const acceptEnc = req.header("accept-encoding") ?? "";
    if (acceptEnc.includes("gzip") && jsonBuf.length > 1024) {
      const gz = gzipSync(jsonBuf, { level: 6 });
      res.setHeader("Content-Type", "application/json; charset=utf-8");
      res.setHeader("Content-Encoding", "gzip");
      res.setHeader("Vary", "Accept-Encoding");
      res.status(200).send(gz);
      return;
    }
    res.setHeader("Content-Type", "application/json; charset=utf-8");
    res.status(200).send(jsonBuf);
  });

  router.post("/api/bindings", (req, res) => {
    if (!checkApiOrigin(req, res)) return;
    if (!checkApiAuth(req, res)) return;

    const body = req.body as {
      bindings?: Array<{
        callId?: unknown;
        threadKey?: unknown;
        threadTitle?: unknown;
        turnHash?: unknown;
        promptPreview?: unknown;
        source?: unknown;
      }>;
    } | undefined;
    const rawList = Array.isArray(body?.bindings) ? body.bindings : [];
    const normalized = rawList
      .filter((item): item is NonNullable<typeof item> => Boolean(item && typeof item === "object"))
      .map((item) => ({
        callId: typeof item.callId === "number" ? item.callId : Number.NaN,
        threadKey: typeof item.threadKey === "string" ? item.threadKey : "",
        threadTitle: typeof item.threadTitle === "string" ? item.threadTitle : "",
        turnHash: typeof item.turnHash === "string" ? item.turnHash : "",
        promptPreview: typeof item.promptPreview === "string" ? item.promptPreview : "",
        source: typeof item.source === "string" ? item.source : "android",
      }));

    if (normalized.length === 0) {
      res.status(400).json({ error: "Provide a non-empty bindings array." });
      return;
    }

    const saved = activity.bindCalls(normalized);
    res.json({
      ok: true,
      bound: saved.length,
      threads: activity.listThreads(),
    });
  });

  router.post("/api/kill-all", (req, res) => {
    if (!checkApiOrigin(req, res)) return;
    if (!checkApiAuth(req, res)) return;

    const result = emergencyStop ? emergencyStop() : { killedTasks: 0, killedExecutions: 0 };
    res.json({
      ok: true,
      killedTasks: result.killedTasks,
      killedExecutions: result.killedExecutions,
    });
  });

  router.get("/api/mcp/inspect", (req, res) => {
    if (!checkApiOrigin(req, res)) return;
    if (!checkApiAuth(req, res)) return;

    if (!mcpInspect) {
      res.status(404).json({ error: "MCP inspection not configured" });
      return;
    }
    const payload = mcpInspect();
    res.json({
      ok: true,
      name: payload.name,
      version: payload.version,
      instructions: payload.instructions,
      toolCount: payload.tools.length,
      tools: payload.tools,
    });
  });

  router.get("/api/devices", (req, res) => {
    if (!checkApiOrigin(req, res)) return;
    if (!checkApiAuth(req, res)) return;

    res.json({
      ok: true,
      currentKeyId: getAuthenticatedKeyId(req),
      devices: deviceAuth.listDevices(),
    });
  });

  router.post("/api/devices/revoke", (req, res) => {
    if (!checkApiOrigin(req, res)) return;
    if (!checkApiAuth(req, res)) return;

    const keyId = String((req.body as { keyId?: unknown } | undefined)?.keyId ?? "").trim();
    if (!keyId) {
      res.status(400).json({ error: "Missing keyId" });
      return;
    }
    const currentKeyId = getAuthenticatedKeyId(req);
    if (currentKeyId && keyId === currentKeyId) {
      res.status(400).json({ error: "Cannot revoke the currently active device key." });
      return;
    }
    const revoked = deviceAuth.revokeDevice(keyId);
    if (!revoked) {
      res.status(404).json({ error: "Device key not found" });
      return;
    }
    res.json({ ok: true, revoked: true, keyId });
  });

  router.post("/api/prune", (req, res) => {
    if (!checkApiOrigin(req, res)) return;
    if (!checkApiAuth(req, res)) return;

    const rawDays = (req.body as { days?: unknown } | undefined)?.days;
    const days = typeof rawDays === "number" ? rawDays : Number.parseInt(String(rawDays ?? ""), 10);
    if (!Number.isFinite(days) || days < 0 || days > 3650) {
      res.status(400).json({ error: "Provide days as an integer between 0 and 3650 (0 clears all)." });
      return;
    }
    const result = activity.pruneOlderThanDays(days);
    res.json({
      ok: true,
      days: Math.floor(days),
      deletedCalls: result.deletedCalls,
      deletedBindings: result.deletedBindings,
    });
  });

  router.get("/api/events", (req, res) => {
    if (!checkApiOrigin(req, res)) return;
    if (!checkApiAuth(req, res)) return;

    const sessionFilter = typeof req.query.session === "string" && req.query.session
      ? req.query.session
      : undefined;

    res.status(200);
    res.setHeader("Content-Type", "text/event-stream; charset=utf-8");
    res.setHeader("Cache-Control", "no-cache, no-transform");
    res.setHeader("Connection", "keep-alive");
    res.setHeader("X-Accel-Buffering", "no");
    res.flushHeaders?.();

    const writeEvent = (event: ActivityEvent): void => {
      if (sessionFilter && event.mcpSessionId && event.mcpSessionId !== sessionFilter) {
        return;
      }
      if (res.writableEnded || res.destroyed) return;
      res.write(`id: ${event.eventId}\nevent: ${event.type}\ndata: ${JSON.stringify(event)}\n\n`);
    };

    const rawLastEventId = req.header("last-event-id")?.trim();
    if (rawLastEventId) {
      const parsedLastId = Number.parseInt(rawLastEventId, 10);
      if (Number.isInteger(parsedLastId) && String(parsedLastId) === rawLastEventId) {
        const replay = activity.replaySince(parsedLastId);
        if (replay.resyncRequired) {
          res.write(
            `event: resync\ndata: ${JSON.stringify({
              reason: "buffer_gap",
              latestEventId: activity.latestEventId(),
            })}\n\n`,
          );
        } else {
          for (const missed of replay.events) {
            writeEvent(missed);
          }
        }
      } else {
        res.write(
          `event: resync\ndata: ${JSON.stringify({
            reason: "invalid_last_event_id",
            latestEventId: activity.latestEventId(),
          })}\n\n`,
        );
      }
    }

    res.write(
      `event: ready\ndata: ${JSON.stringify({
        latestEventId: activity.latestEventId(),
        activeSessions: activeMcpSessions(),
      })}\n\n`,
    );

    const unsubscribe = activity.subscribe(writeEvent);
    const heartbeat = setInterval(() => {
      if (res.writableEnded || res.destroyed) return;
      res.write(": ping\n\n");
    }, sseHeartbeatMs);
    heartbeat.unref?.();

    let cleanedUp = false;
    const cleanup = () => {
      if (cleanedUp) return;
      cleanedUp = true;
      clearInterval(heartbeat);
      unsubscribe();
      unsubClose();
      if (!res.writableEnded && !res.destroyed) {
        res.end();
      }
    };

    const unsubClose = activity.onClose(cleanup);
    req.once("close", cleanup);
    res.once("close", cleanup);
  });

  router.get(["/", ""], (req, res) => {
    if (!isCookieAuthenticated(req)) {
      res.status(200).type("html").send(renderLoginHtml());
      return;
    }
    const sessionFilter = typeof req.query.session === "string" && req.query.session
      ? req.query.session
      : undefined;
    const sessions = activity.listSessions();
    const calls = activity.listCalls({ mcpSessionId: sessionFilter, limit: 100 });
    res.status(200).type("html").send(
      renderDashboardHtml({
        activeSessions: activeMcpSessions(),
        selectedSession: sessionFilter,
        sessions,
        calls,
      }),
    );
  });

  return router;
}

function parseCookie(cookieHeader: string | undefined, name: string): string | undefined {
  if (!cookieHeader) return undefined;
  for (const part of cookieHeader.split(";")) {
    const idx = part.indexOf("=");
    if (idx < 0) continue;
    const k = part.slice(0, idx).trim();
    if (k === name) return part.slice(idx + 1).trim();
  }
  return undefined;
}

function isHttpsRequest(req: Request): boolean {
  return req.secure || req.header("x-forwarded-proto") === "https";
}

function esc(s: string): string {
  return s
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;")
    .replaceAll("\"", "&quot;")
    .replaceAll("'", "&#39;");
}

function renderLoginHtml(): string {
  return `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>Gemini Trace · Device Auth</title>
  <style>
    body { font-family: system-ui, -apple-system, sans-serif; margin: 0; background: #000000; color: #f5f5f5; }
    main { max-width: 480px; margin: 10vh auto; padding: 28px; background: #000000; border: 1px solid #2c2f33; border-radius: 16px; }
    h1 { margin: 0 0 8px; font-size: 20px; }
    p { margin: 0 0 16px; color: #a0a6ad; font-size: 14px; line-height: 1.5; }
    .status { margin-bottom: 14px; padding: 10px 12px; border-radius: 10px; border: 1px solid #2c2f33; background: #0a0a0a; font-size: 13px; color: #cbd5e1; }
    .status.err { border-color: #7f1d1d; background: #2a0d0b; color: #fecaca; }
    .status.ok { border-color: #14532d; background: #072213; color: #86efac; }
    label { display: block; font-size: 11px; text-transform: uppercase; color: #a0a6ad; margin: 12px 0 4px; }
    pre { margin: 0; padding: 10px; border-radius: 10px; border: 1px solid #2c2f33; background: #0a0a0a; color: #e2e8f0; font-size: 11.5px; overflow: auto; white-space: pre-wrap; word-break: break-all; }
    .row { display: flex; gap: 8px; margin-top: 14px; }
    button { flex: 1; padding: 11px 14px; border: 1px solid #2c2f33; border-radius: 10px; background: #121315; color: #f5f5f5; font-weight: 600; font-size: 14px; cursor: pointer; }
    button.primary { background: #a8c7fa; color: #041e49; border-color: #a8c7fa; }
    button:disabled { opacity: 0.5; cursor: default; }
  </style>
</head>
<body>
  <main>
    <h1>Gemini Trace · ECDSA Device Auth</h1>
    <p>This dashboard requires an authorized browser ECDSA P-256 device key in <code>authorized_devices.json</code> (no password or localhost exemption).</p>
    <div id="status" class="status">Initializing browser ECDSA keypair…</div>
    <label>Key ID</label>
    <pre id="keyId">—</pre>
    <label>Public Key (PEM)</label>
    <pre id="pubPem">—</pre>
    <div class="row">
      <button id="copyBtn" type="button">Copy Public Key</button>
      <button id="authBtn" class="primary" type="button">Sign in with Key</button>
    </div>
  </main>
  <script>
  (() => {
    const DB = "gemini_trace_web_auth";
    const STORE = "keys";
    const KEY_NAME = "ecdsa_p256";
    const statusEl = document.getElementById("status");
    const keyIdEl = document.getElementById("keyId");
    const pubPemEl = document.getElementById("pubPem");
    const copyBtn = document.getElementById("copyBtn");
    const authBtn = document.getElementById("authBtn");

    function setStatus(msg, cls) {
      statusEl.textContent = msg;
      statusEl.className = "status" + (cls ? " " + cls : "");
    }
    function openDb() {
      return new Promise((resolve, reject) => {
        const req = indexedDB.open(DB, 1);
        req.onupgradeneeded = () => req.result.createObjectStore(STORE);
        req.onsuccess = () => resolve(req.result);
        req.onerror = () => reject(req.error);
      });
    }
    async function idbGet(key) {
      const db = await openDb();
      return new Promise((resolve, reject) => {
        const tx = db.transaction(STORE, "readonly");
        const req = tx.objectStore(STORE).get(key);
        req.onsuccess = () => resolve(req.result);
        req.onerror = () => reject(req.error);
      });
    }
    async function idbPut(key, val) {
      const db = await openDb();
      return new Promise((resolve, reject) => {
        const tx = db.transaction(STORE, "readwrite");
        tx.objectStore(STORE).put(val, key);
        tx.oncomplete = () => resolve();
        tx.onerror = () => reject(tx.error);
      });
    }
    function toBase64(buf) {
      const bytes = new Uint8Array(buf);
      let s = "";
      for (let i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
      return btoa(s);
    }
    function toPem(spkiBuf) {
      const b64 = toBase64(spkiBuf);
      const lines = b64.match(/.{1,64}/g) || [];
      return "-----BEGIN PUBLIC KEY-----\\n" + lines.join("\\n") + "\\n-----END PUBLIC KEY-----";
    }
    async function computeKeyId(spkiBuf) {
      const hash = new Uint8Array(await crypto.subtle.digest("SHA-256", spkiBuf));
      return Array.from(hash.slice(0, 8)).map((b) => b.toString(16).padStart(2, "0")).join("");
    }
    async function getOrCreateIdentity() {
      let pair = await idbGet(KEY_NAME);
      if (!pair || !pair.privateKey || !pair.publicKey) {
        pair = await crypto.subtle.generateKey(
          { name: "ECDSA", namedCurve: "P-256" },
          false,
          ["sign", "verify"]
        );
        await idbPut(KEY_NAME, pair);
      }
      const spki = await crypto.subtle.exportKey("spki", pair.publicKey);
      return {
        privateKey: pair.privateKey,
        keyId: await computeKeyId(spki),
        publicKeyPem: toPem(spki),
      };
    }
    let identity = null;
    async function authenticate() {
      if (!identity) return;
      authBtn.disabled = true;
      try {
        setStatus("Requesting challenge…");
        const chRes = await fetch("${SPACE_WEB_PATH}/api/auth/challenge", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ keyId: identity.keyId }),
        });
        if (chRes.status === 403) {
          setStatus("Key not authorized yet. Add this Public Key PEM to authorized_devices.json on the server, then click Sign in.", "err");
          return;
        }
        if (!chRes.ok) {
          setStatus("Challenge failed (HTTP " + chRes.status + ")", "err");
          return;
        }
        const ch = await chRes.json();
        const payload = new TextEncoder().encode("gemini-trace-auth-v1\\n" + ch.challengeId + "\\n" + ch.nonce + "\\n" + identity.keyId);
        const sig = await crypto.subtle.sign({ name: "ECDSA", hash: "SHA-256" }, identity.privateKey, payload);
        const vRes = await fetch("${SPACE_WEB_PATH}/api/auth/verify", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            challengeId: ch.challengeId,
            keyId: identity.keyId,
            signature: toBase64(sig),
            setCookie: true,
          }),
        });
        if (!vRes.ok) {
          setStatus("Signature verification failed (HTTP " + vRes.status + ")", "err");
          return;
        }
        setStatus("Authenticated! Loading dashboard…", "ok");
        window.location.reload();
      } catch (e) {
        setStatus("Auth error: " + (e && e.message ? e.message : String(e)), "err");
      } finally {
        authBtn.disabled = false;
      }
    }
    copyBtn.addEventListener("click", async () => {
      if (!identity) return;
      await navigator.clipboard.writeText(identity.publicKeyPem);
      setStatus("Public key PEM copied to clipboard.", "ok");
    });
    authBtn.addEventListener("click", authenticate);
    if (!window.crypto || !window.crypto.subtle) {
      setStatus("WebCrypto requires HTTPS (or localhost). Open this page over HTTPS.", "err");
      return;
    }
    getOrCreateIdentity().then((id) => {
      identity = id;
      keyIdEl.textContent = id.keyId;
      pubPemEl.textContent = id.publicKeyPem;
      return authenticate();
    }).catch((e) => {
      setStatus("Key init error: " + (e && e.message ? e.message : String(e)), "err");
    });
  })();
  </script>
</body>
</html>`;
}

function renderDashboardHtml(data: {
  activeSessions: number;
  selectedSession?: string;
  sessions: ReturnType<ActivityStore["listSessions"]>;
  calls: ReturnType<ActivityStore["listCalls"]>;
}): string {
  const sessionChips = [
    `<a class="chip ${!data.selectedSession ? "active" : ""}" href="${SPACE_WEB_PATH}/">All (${data.sessions.reduce((n, s) => n + s.callCount, 0)})</a>`,
    ...data.sessions.map((s) => {
      const active = data.selectedSession === s.mcpSessionId ? "active" : "";
      const short = s.mcpSessionId === "stateless" ? "stateless" : s.mcpSessionId.slice(0, 8);
      return `<a class="chip ${active}" href="${SPACE_WEB_PATH}/?session=${encodeURIComponent(s.mcpSessionId)}">${esc(short)} (${s.callCount}${s.runningCount ? ` · ${s.runningCount} run` : ""}${s.errorCount ? ` · ${s.errorCount} err` : ""})</a>`;
    }),
  ].join("");

  const rows = data.calls.length === 0
    ? `<p class="empty">No tool calls recorded yet.</p>`
    : data.calls
        .map((c) => {
          const badgeClass = c.status === "running" ? "run" : c.isError ? "bad" : "ok";
          const badgeText = c.status === "running" ? "RUN" : c.isError ? "ERR" : "OK";
          return `<details class="call ${c.isError ? "err" : c.status === "running" ? "run" : ""}">
  <summary>
    <span class="badge ${badgeClass}">${badgeText}</span>
    <strong class="tool">${esc(c.tool)}</strong>
    <span class="meta">session <code>${esc(c.mcpSessionId.slice(0, 8))}</code> · ${c.status === "running" ? "running" : `${c.durationMs} ms`}${c.toksPerSec !== null ? ` · ${c.toksPerSec.toFixed(1)} tok/s` : ""} · ${esc(c.createdAt.replace("T", " ").slice(0, 19))}Z</span>
  </summary>
  <div class="payload">
    <div class="lbl">Arguments</div>
    <pre>${esc(c.argsJson)}</pre>
    <div class="lbl">Output Preview</div>
    <pre>${esc(c.outputPreview)}</pre>
  </div>
</details>`;
        })
        .join("\n");

  return `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>Gemini Space AGY Activity</title>
  <style>
    body { font-family: system-ui, -apple-system, sans-serif; margin: 0; background: #0b1120; color: #e2e8f0; }
    header { display: flex; align-items: center; justify-content: space-between; padding: 16px 24px; border-bottom: 1px solid #1f2937; background: #0f172a; }
    h1 { margin: 0; font-size: 18px; }
    .hdr-right { display: flex; gap: 12px; align-items: center; font-size: 13px; color: #94a3b8; }
    .btn { padding: 6px 12px; border-radius: 6px; border: 1px solid #334155; background: #1e293b; color: #e2e8f0; text-decoration: none; cursor: pointer; font-size: 13px; }
    .btn.danger { background: #7f1d1d; border-color: #ef4444; color: #fee2e2; font-weight: 600; }
    .btn.danger:hover { background: #991b1b; }
    .container { max-width: 1060px; margin: 20px auto; padding: 0 20px; }
    .chips { display: flex; flex-wrap: wrap; gap: 8px; margin-bottom: 18px; }
    .chip { padding: 6px 11px; border-radius: 999px; background: #111827; border: 1px solid #1f2937; color: #cbd5e1; text-decoration: none; font-size: 13px; }
    .chip.active { background: #0284c7; border-color: #38bdf8; color: #fff; }
    .toast { display: none; margin-bottom: 14px; padding: 10px 14px; border-radius: 8px; font-size: 13px; border: 1px solid #334155; background: #111827; color: #e2e8f0; }
    .toast.ok { border-color: #059669; color: #6ee7b7; }
    .toast.err { border-color: #dc2626; color: #fca5a5; }
    details.inspect { margin-bottom: 16px; border: 1px solid #1f2937; border-radius: 10px; background: #0f172a; overflow: hidden; }
    details.inspect > summary { padding: 10px 14px; cursor: pointer; font-size: 13px; font-weight: 600; color: #93c5fd; list-style: none; display: flex; align-items: center; justify-content: space-between; }
    .inspect-body { padding: 12px 14px; border-top: 1px solid #1f2937; background: #030712; }
    .tool-item { margin-top: 8px; border: 1px solid #1f2937; border-radius: 8px; background: #0b1120; }
    .tool-item > summary { padding: 8px 12px; cursor: pointer; font-size: 12.5px; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; color: #e2e8f0; list-style: none; }
    .tool-item > div { padding: 8px 12px; border-top: 1px solid #1f2937; }
    .mgmt-row { display: flex; align-items: center; justify-content: space-between; gap: 10px; padding: 8px 10px; border: 1px solid #1f2937; border-radius: 8px; background: #0b1120; margin-top: 8px; flex-wrap: wrap; }
    .mgmt-meta { font-size: 12px; color: #94a3b8; }
    .prune-bar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-top: 8px; }
    .num-in { width: 76px; padding: 6px 8px; border-radius: 6px; border: 1px solid #334155; background: #0b1120; color: #e2e8f0; font-size: 13px; }
    details.call { margin-bottom: 8px; border: 1px solid #1f2937; border-radius: 10px; background: #111827; overflow: hidden; }
    details.call.err { border-color: #7f1d1d; }
    details.call.run { border-color: #1d4ed8; }
    summary { display: flex; align-items: center; gap: 10px; padding: 11px 14px; cursor: pointer; list-style: none; }
    .badge { font-size: 11px; font-weight: 700; padding: 2px 7px; border-radius: 5px; }
    .badge.ok { background: #064e3b; color: #6ee7b7; }
    .badge.bad { background: #7f1d1d; color: #fca5a5; }
    .badge.run { background: #1e3a8a; color: #93c5fd; }
    .tool { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 14px; }
    .meta { margin-left: auto; color: #94a3b8; font-size: 12px; }
    .payload { padding: 12px 14px; border-top: 1px solid #1f2937; background: #030712; }
    .lbl { font-size: 11px; text-transform: uppercase; color: #64748b; margin: 6px 0 4px; }
    pre { margin: 0 0 10px; white-space: pre-wrap; word-break: break-word; font-size: 12px; color: #cbd5e1; max-height: 280px; overflow: auto; }
    .empty { color: #64748b; font-size: 14px; }
  </style>
</head>
<body>
  <header>
    <h1>Gemini Space · Activity</h1>
    <div class="hdr-right">
      <span>Sessions: <strong>${data.activeSessions}</strong></span>
      <button id="killBtn" class="btn danger" type="button">Kill All</button>
      <a class="btn" href="${SPACE_WEB_PATH}/${data.selectedSession ? `?session=${encodeURIComponent(data.selectedSession)}` : ""}">Refresh</a>
      <form method="post" action="${SPACE_WEB_PATH}/logout" style="margin:0"><button class="btn" type="submit">Sign out</button></form>
    </div>
  </header>
  <div class="container">
    <div id="toast" class="toast"></div>
    <details id="inspectBox" class="inspect">
      <summary>
        <span>MCP Instructions &amp; Tool Schemas</span>
        <span id="inspectMeta" style="color:#64748b;font-weight:400;font-size:12px;">Click to preview</span>
      </summary>
      <div id="inspectBody" class="inspect-body">
        <span class="empty">Loading…</span>
      </div>
    </details>
    <details id="mgmtBox" class="inspect">
      <summary>
        <span>Devices &amp; Data Maintenance</span>
        <span id="mgmtMeta" style="color:#64748b;font-weight:400;font-size:12px;">ECDSA Keys · Prune History</span>
      </summary>
      <div class="inspect-body">
        <div class="lbl">Authorized ECDSA Devices</div>
        <div id="devicesList"><span class="empty">Loading…</span></div>
        <div class="lbl" style="margin-top:16px;">Prune Activity History</div>
        <div class="prune-bar">
          <span class="mgmt-meta">Delete calls older than</span>
          <input id="pruneDays" class="num-in" type="number" min="0" max="3650" value="7" />
          <span class="mgmt-meta">days (0 = clear all)</span>
          <button id="pruneBtn" class="btn danger" type="button">Prune Data</button>
        </div>
      </div>
    </details>
    <div class="chips">${sessionChips}</div>
    ${rows}
  </div>
  <script>
  (function () {
    const killBtn = document.getElementById("killBtn");
    const toast = document.getElementById("toast");
    const inspectBox = document.getElementById("inspectBox");
    const inspectBody = document.getElementById("inspectBody");
    const inspectMeta = document.getElementById("inspectMeta");
    const mgmtBox = document.getElementById("mgmtBox");
    const devicesList = document.getElementById("devicesList");
    const pruneDays = document.getElementById("pruneDays");
    const pruneBtn = document.getElementById("pruneBtn");
    let armed = false;
    let armTimer = null;
    let pruneArmed = false;
    let pruneTimer = null;
    let inspectLoaded = false;

    function showToast(msg, cls) {
      toast.textContent = msg;
      toast.className = "toast " + (cls || "");
      toast.style.display = "block";
    }

    function escHtml(s) {
      return String(s).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
    }

    killBtn.addEventListener("click", async () => {
      if (!armed) {
        armed = true;
        killBtn.textContent = "Confirm Kill?";
        clearTimeout(armTimer);
        armTimer = setTimeout(() => { armed = false; killBtn.textContent = "Kill All"; }, 4000);
        return;
      }
      armed = false;
      clearTimeout(armTimer);
      killBtn.disabled = true;
      killBtn.textContent = "Stopping…";
      try {
        const r = await fetch("${SPACE_WEB_PATH}/api/kill-all", { method: "POST" });
        const d = await r.json();
        if (!r.ok) throw new Error(d.error || ("HTTP " + r.status));
        showToast("Emergency stop executed: " + d.killedTasks + " shell task(s), " + d.killedExecutions + " script(s) terminated.", "ok");
      } catch (e) {
        showToast("Kill failed: " + (e && e.message ? e.message : String(e)), "err");
      } finally {
        killBtn.disabled = false;
        killBtn.textContent = "Kill All";
      }
    });

    async function loadDevices() {
      try {
        const r = await fetch("${SPACE_WEB_PATH}/api/devices");
        const d = await r.json();
        if (!r.ok) throw new Error(d.error || ("HTTP " + r.status));
        const devs = d.devices || [];
        if (devs.length === 0) {
          devicesList.innerHTML = '<span class="empty">No authorized devices.</span>';
          return;
        }
        devicesList.innerHTML = devs.map((dev) => {
          const isCur = d.currentKeyId && dev.keyId === d.currentKeyId;
          const badge = isCur ? '<span class="badge ok">CURRENT</span>' : '<button class="btn danger revoke-btn" data-key="' + escHtml(dev.keyId) + '" type="button">Revoke</button>';
          return '<div class="mgmt-row"><div><strong>' + escHtml(dev.label || dev.keyId) + '</strong> <code class="mgmt-meta">' + escHtml(dev.keyId) + '</code>' +
            (dev.createdAt ? '<div class="mgmt-meta">Added: ' + escHtml(dev.createdAt.replace("T", " ").slice(0, 19)) + 'Z</div>' : '') +
            '</div><div>' + badge + '</div></div>';
        }).join("");
        devicesList.querySelectorAll(".revoke-btn").forEach((btn) => {
          let revArmed = false;
          let revTimer = null;
          btn.addEventListener("click", async () => {
            if (!revArmed) {
              revArmed = true;
              btn.textContent = "Confirm?";
              clearTimeout(revTimer);
              revTimer = setTimeout(() => { revArmed = false; btn.textContent = "Revoke"; }, 4000);
              return;
            }
            revArmed = false;
            clearTimeout(revTimer);
            btn.disabled = true;
            btn.textContent = "Revoking…";
            try {
              const keyId = btn.getAttribute("data-key");
              const res = await fetch("${SPACE_WEB_PATH}/api/devices/revoke", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ keyId }),
              });
              const out = await res.json();
              if (!res.ok) throw new Error(out.error || ("HTTP " + res.status));
              showToast("Revoked device key " + keyId + ".", "ok");
              loadDevices();
            } catch (err) {
              showToast("Revoke failed: " + (err && err.message ? err.message : String(err)), "err");
              btn.disabled = false;
              btn.textContent = "Revoke";
            }
          });
        });
      } catch (e) {
        devicesList.innerHTML = '<span class="empty">Failed to load devices: ' + escHtml(e && e.message ? e.message : String(e)) + '</span>';
      }
    }

    mgmtBox.addEventListener("toggle", () => {
      if (mgmtBox.open) loadDevices();
    });

    pruneBtn.addEventListener("click", async () => {
      const days = Number.parseInt(pruneDays.value, 10);
      if (!Number.isFinite(days) || days < 0) {
        showToast("Please enter a valid number of days (>= 0).", "err");
        return;
      }
      if (!pruneArmed) {
        pruneArmed = true;
        pruneBtn.textContent = days === 0 ? "Clear ALL?" : "Confirm (>" + days + "d)?";
        clearTimeout(pruneTimer);
        pruneTimer = setTimeout(() => { pruneArmed = false; pruneBtn.textContent = "Prune Data"; }, 4000);
        return;
      }
      pruneArmed = false;
      clearTimeout(pruneTimer);
      pruneBtn.disabled = true;
      pruneBtn.textContent = "Pruning…";
      try {
        const r = await fetch("${SPACE_WEB_PATH}/api/prune", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ days }),
        });
        const d = await r.json();
        if (!r.ok) throw new Error(d.error || ("HTTP " + r.status));
        showToast("Pruned " + d.deletedCalls + " call(s) and " + d.deletedBindings + " binding(s). Refreshing…", "ok");
        setTimeout(() => location.reload(), 900);
      } catch (e) {
        showToast("Prune failed: " + (e && e.message ? e.message : String(e)), "err");
      } finally {
        pruneBtn.disabled = false;
        pruneBtn.textContent = "Prune Data";
      }
    });

    inspectBox.addEventListener("toggle", async () => {
      if (!inspectBox.open || inspectLoaded) return;
      try {
        const r = await fetch("${SPACE_WEB_PATH}/api/mcp/inspect");
        const d = await r.json();
        if (!r.ok) throw new Error(d.error || ("HTTP " + r.status));
        inspectLoaded = true;
        inspectMeta.textContent = d.name + " v" + d.version + " · " + d.toolCount + " tools";
        const toolsHtml = (d.tools || []).map((t) =>
          '<details class="tool-item"><summary>' + escHtml(t.name) + '</summary><div>' +
          '<div class="lbl">Description</div><pre>' + escHtml(t.description || "") + '</pre>' +
          '<div class="lbl">Input Schema</div><pre>' + escHtml(JSON.stringify(t.inputSchema || {}, null, 2)) + '</pre>' +
          '</div></details>'
        ).join("");
        inspectBody.innerHTML =
          '<div class="lbl">Server Instructions</div><pre>' + escHtml(d.instructions || "") + '</pre>' +
          '<div class="lbl">Exposed Tools (' + d.toolCount + ')</div>' + toolsHtml;
      } catch (e) {
        inspectBody.innerHTML = '<span class="empty">Failed to load: ' + escHtml(e && e.message ? e.message : String(e)) + '</span>';
      }
    });
  })();
  </script>
</body>
</html>`;
}
