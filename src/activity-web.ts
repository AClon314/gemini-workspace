import { gzipSync } from "node:zlib";
import express, { type Request, type Response, type Router } from "express";
import { estimateTokens, type ActivityEvent, type ActivityStore } from "./activity-store.js";
import type { GeminiSpaceConfig } from "./config-schema.js";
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

export interface WebConfigManager {
  get: () => { path: string; raw: string; config: GeminiSpaceConfig };
  save: (rawJsonc: string) => { path: string; raw: string; config: GeminiSpaceConfig };
}

export interface ActivityWebOptions {
  authorizedDevicesPath?: string;
  allowedOrigins?: string[];
  sseHeartbeatMs?: number;
  activity: ActivityStore;
  activeMcpSessions: () => number;
  emergencyStop?: () => { killedTasks: number; killedExecutions: number };
  mcpInspect?: () => McpInspectPayload;
  configManager?: WebConfigManager;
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
    configManager,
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

  router.options(["/api/calls", "/api/events", "/api/bindings", "/api/turn", "/api/kill-all", "/api/mcp/inspect", "/api/devices", "/api/devices/revoke", "/api/devices/pair-code", "/api/prune", "/api/auth/challenge", "/api/auth/verify", "/api/auth/pair"], (req, res) => {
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
    const sess = deviceAuth.verifyChallenge(challengeId, keyId, signature, extractClientLoginMeta(req));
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

  router.post("/api/auth/pair", (req, res) => {
    if (!checkApiOrigin(req, res)) return;
    const body = (req.body ?? {}) as {
      code?: unknown;
      publicKeyPem?: unknown;
      label?: unknown;
      signature?: unknown;
    };
    const code = String(body.code ?? "").trim();
    const publicKeyPem = String(body.publicKeyPem ?? "").trim();
    const label = String(body.label ?? "").trim().slice(0, 64);
    const signature = String(body.signature ?? "").trim();
    if (!code || !publicKeyPem || !signature) {
      res.status(400).json({ error: "Missing code, publicKeyPem, or signature." });
      return;
    }
    const result = deviceAuth.redeemPairingCode(code, publicKeyPem, label, signature);
    if (!result.ok) {
      res.status(result.status).json({ error: result.error });
      return;
    }
    res.json({
      ok: true,
      keyId: result.device.keyId,
      label: result.device.label,
      createdAt: result.device.createdAt,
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
    const deviceKeyId = getAuthenticatedKeyId(req) ?? undefined;
    const payload = {
      activeSessions: activeMcpSessions(),
      latestEventId: activity.latestEventId(),
      activeTurn: activity.getActiveTurn(deviceKeyId),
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
    res.setHeader("Deprecation", "true");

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

  router.post("/api/turn", (req, res) => {
    if (!checkApiOrigin(req, res)) return;
    if (!checkApiAuth(req, res)) return;

    const deviceKeyId = getAuthenticatedKeyId(req) ?? "default";
    const body = req.body as {
      event?: unknown;
      turnHash?: unknown;
      threadKey?: unknown;
      threadTitle?: unknown;
      promptPreview?: unknown;
      reason?: unknown;
      source?: unknown;
      sinceCallId?: unknown;
      lookbackMs?: unknown;
    } | undefined;

    const event = typeof body?.event === "string" ? body.event.trim().toLowerCase() : "";
    const turnHash = typeof body?.turnHash === "string" ? body.turnHash.trim() : "";
    const threadKey = typeof body?.threadKey === "string" ? body.threadKey.trim() : undefined;
    const threadTitle = typeof body?.threadTitle === "string" ? body.threadTitle.trim() : undefined;
    const promptPreview = typeof body?.promptPreview === "string" ? body.promptPreview.trim() : undefined;
    const reason = typeof body?.reason === "string" ? body.reason.trim() : undefined;
    const source = typeof body?.source === "string" ? body.source.trim() : "android";
    const sinceCallId = typeof body?.sinceCallId === "number" ? body.sinceCallId : undefined;
    const lookbackMs = typeof body?.lookbackMs === "number" ? body.lookbackMs : undefined;

    if (event === "start") {
      if (!turnHash) {
        res.status(400).json({ error: "Provide turnHash for turn start." });
        return;
      }
      const { turn, retroBoundCallIds } = activity.startTurn({
        deviceKeyId,
        turnHash,
        threadKey,
        threadTitle,
        promptPreview,
        source,
        sinceCallId,
        lookbackMs,
      });
      res.json({
        ok: true,
        turn,
        retroBoundCallIds,
        activeTurn: activity.getActiveTurn(deviceKeyId),
      });
      return;
    }
    if (event === "drain") {
      const turn = activity.drainTurn({ deviceKeyId, turnHash: turnHash || undefined, reason });
      res.json({ ok: true, drained: Boolean(turn), turn, activeTurn: activity.getActiveTurn(deviceKeyId) });
      return;
    }
    if (event === "end") {
      const turn = activity.endTurn({ deviceKeyId, turnHash: turnHash || undefined, reason, source });
      res.json({ ok: true, ended: Boolean(turn), turn, activeTurn: activity.getActiveTurn(deviceKeyId) });
      return;
    }
    res.status(400).json({ error: "event must be 'start', 'drain', or 'end'." });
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
      instructionsTokens: estimateTokens(payload.instructions),
      instructionsChars: payload.instructions.length,
      toolCount: payload.tools.length,
      tools: payload.tools,
    });
  });

  router.options("/api/config", (req, res) => {
    if (!checkApiOrigin(req, res)) return;
    res.status(204).end();
  });

  router.get("/api/config", (req, res) => {
    if (!checkApiOrigin(req, res)) return;
    if (!checkApiAuth(req, res)) return;
    if (!configManager) {
      res.status(404).json({ error: "Config management not configured" });
      return;
    }
    try {
      const data = configManager.get();
      res.json({ ok: true, ...data });
    } catch (err) {
      res.status(500).json({ error: err instanceof Error ? err.message : String(err) });
    }
  });

  router.post("/api/config", (req, res) => {
    if (!checkApiOrigin(req, res)) return;
    if (!checkApiAuth(req, res)) return;
    if (!configManager) {
      res.status(404).json({ error: "Config management not configured" });
      return;
    }
    const body = req.body as { raw?: unknown; config?: unknown } | undefined;
    const raw = typeof body?.raw === "string"
      ? body.raw
      : body?.config && typeof body.config === "object"
        ? `${JSON.stringify(body.config, null, 2)}\n`
        : "";
    if (!raw.trim()) {
      res.status(400).json({ error: "Provide raw JSONC text or config object." });
      return;
    }
    try {
      const saved = configManager.save(raw);
      res.json({ ok: true, ...saved });
    } catch (err) {
      res.status(400).json({ error: err instanceof Error ? err.message : String(err) });
    }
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

  router.post("/api/devices/pair-code", (req, res) => {
    if (!checkApiOrigin(req, res)) return;
    if (!checkApiAuth(req, res)) return;
    const generated = deviceAuth.createPairingCode();
    res.json({
      ok: true,
      code: generated.code,
      expiresAt: generated.expiresAt,
      ttlSeconds: generated.ttlSeconds,
    });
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
    <div style="margin-top:16px;padding-top:14px;border-top:1px solid #2c2f33;">
      <label style="margin-top:0;">Or Pair with 6-Digit Temporary Code (from an authorized Web Console)</label>
      <div class="row" style="margin-top:8px;">
        <input id="pairCode" type="text" inputmode="numeric" maxlength="7" placeholder="123456" style="flex:1;padding:10px 12px;border-radius:10px;border:1px solid #2c2f33;background:#0a0a0a;color:#f5f5f5;font:700 16px/1 ui-monospace,SFMono-Regular,Menlo,monospace;letter-spacing:3px;text-align:center;" />
        <button id="pairBtn" type="button">Pair &amp; Sign in</button>
      </div>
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
    const pairCodeEl = document.getElementById("pairCode");
    const pairBtn = document.getElementById("pairBtn");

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
    pairBtn.addEventListener("click", async () => {
      if (!identity) return;
      const code = String(pairCodeEl.value || "").replace(/[\\s-]+/g, "").trim();
      if (!/^\\d{6}$/.test(code)) {
        setStatus("Enter a valid 6-digit pairing code.", "err");
        return;
      }
      pairBtn.disabled = true;
      try {
        setStatus("Signing pairing proof…");
        const payload = new TextEncoder().encode("gemini-trace-pair-v1\\n" + code + "\\n" + identity.keyId);
        const sig = await crypto.subtle.sign({ name: "ECDSA", hash: "SHA-256" }, identity.privateKey, payload);
        const pRes = await fetch("${SPACE_WEB_PATH}/api/auth/pair", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            code,
            publicKeyPem: identity.publicKeyPem,
            label: "Web Browser (" + (navigator.platform || "client").slice(0, 24) + ")",
            signature: toBase64(sig),
          }),
        });
        const pData = await pRes.json().catch(() => ({}));
        if (!pRes.ok) {
          setStatus("Pairing failed: " + (pData.error || ("HTTP " + pRes.status)), "err");
          return;
        }
        setStatus("Paired! Signing in…", "ok");
        await authenticate();
      } catch (e) {
        setStatus("Pair error: " + (e && e.message ? e.message : String(e)), "err");
      } finally {
        pairBtn.disabled = false;
      }
    });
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

function summarizeCallArgs(argsJson: string): string {
  try {
    const obj = JSON.parse(argsJson) as Record<string, unknown>;
    if (obj && typeof obj === "object" && !Array.isArray(obj)) {
      const priorityKeys = ["CommandLine", "Path", "TargetFile", "cwd", "query", "pattern", "toolSummary", "code"];
      for (const k of priorityKeys) {
        const v = obj[k];
        if (typeof v === "string" && v.trim()) {
          return v.trim().replace(/\s+/g, " ").slice(0, 120);
        }
      }
      const entries = Object.entries(obj)
        .slice(0, 3)
        .map(([k, v]) => `${k}=${typeof v === "string" ? v : JSON.stringify(v)}`)
        .join(" ");
      if (entries) return entries.replace(/\s+/g, " ").slice(0, 120);
    }
  } catch {
    // Fallback to raw preview
  }
  return argsJson.replace(/\s+/g, " ").slice(0, 120);
}

function extractClientLoginMeta(req: Request): { ip?: string; userAgent?: string; origin?: string } {
  const cfIp = req.header("cf-connecting-ip")?.trim();
  const xff = req.header("x-forwarded-for")?.split(",")[0]?.trim();
  const rawIp = cfIp || xff || req.ip || req.socket.remoteAddress || "";
  const ip = rawIp.replace(/^::ffff:/, "").trim() || undefined;
  const userAgent = req.header("user-agent")?.trim() || undefined;
  const origin = req.header("origin")?.trim() || undefined;
  return { ip, userAgent, origin };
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

  const tableRows = data.calls.length === 0
    ? `<tr><td colspan="7" class="empty" style="padding:18px;text-align:center;">No tool calls recorded yet.</td></tr>`
    : data.calls
        .map((c) => {
          const rowCls = c.status === "running" ? "row-run" : c.isError ? "row-err" : "row-ok";
          const tagCls = c.status === "running" ? "tag-run" : c.isError ? "tag-err" : "tag-ok";
          const tagText = c.status === "running" ? "RUN" : c.isError ? "ERR" : "OK";
          const argsSummary = summarizeCallArgs(c.argsJson);
          const sessionShort = c.mcpSessionId === "stateless" ? "stateless" : c.mcpSessionId.slice(0, 8);
          const durText = c.status === "running" ? "running" : `${c.durationMs} ms`;
          const speedText = c.toksPerSec !== null ? `${c.toksPerSec.toFixed(1)} tok/s` : "—";
          const timeText = c.createdAt.replace("T", " ").slice(0, 19);
          const searchQ = `${tagText} ${c.tool} ${sessionShort} ${argsSummary}`.toLowerCase();
          return `<tr class="log-row ${rowCls}" data-call-id="${c.id}" data-q="${esc(searchQ)}">
  <td class="col-status"><span class="tag ${tagCls}">${tagText}</span></td>
  <td class="col-tool"><span class="chev">▸</span><strong class="tool">${esc(c.tool)}</strong></td>
  <td class="col-args"><span class="args-preview" title="${esc(argsSummary)}">${esc(argsSummary)}</span></td>
  <td class="col-sess"><code class="mono muted">${esc(sessionShort)}</code></td>
  <td class="col-dur mono">${esc(durText)}</td>
  <td class="col-spd mono">${esc(speedText)}</td>
  <td class="col-time mono muted" data-utc="${esc(c.createdAt)}">${esc(timeText)}Z</td>
</tr>
<tr class="detail-row" data-detail-for="${c.id}" style="display:none;">
  <td colspan="7">
    <div class="payload">
      <div class="lbl">Arguments</div>
      <pre>${esc(c.argsJson)}</pre>
      <div class="lbl">Output Preview</div>
      <pre>${esc(c.outputPreview)}</pre>
    </div>
  </td>
</tr>`;
        })
        .join("\n");

  const rows = `<div class="log-controls">
      <input id="logFilter" type="search" placeholder="Filter tool, arguments, session, or status (ok/err/run)…" />
    </div>
    <div class="table-wrap">
      <table class="log-table">
        <thead>
          <tr>
            <th class="col-status">Status</th>
            <th class="col-tool">Tool</th>
            <th class="col-args">Arguments</th>
            <th class="col-sess">Session</th>
            <th class="col-dur">Duration</th>
            <th class="col-spd">Speed</th>
            <th class="col-time">Time</th>
          </tr>
        </thead>
        <tbody id="logTbody">${tableRows}</tbody>
      </table>
    </div>`;

  return `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>Gemini Space AGY Activity</title>
  <style>
    body { font-family: system-ui, -apple-system, sans-serif; margin: 0; background: #000000; color: #f5f5f5; }
    header { display: flex; align-items: center; justify-content: space-between; padding: 16px 24px; border-bottom: 1px solid #2c2f33; background: #000000; }
    h1 { margin: 0; font-size: 18px; color: #f5f5f5; }
    .hdr-right { display: flex; gap: 12px; align-items: center; font-size: 13px; color: #a0a6ad; }
    .btn { padding: 6px 12px; border-radius: 8px; border: 1px solid #2c2f33; background: #121315; color: #f5f5f5; text-decoration: none; cursor: pointer; font-size: 13px; }
    .btn:hover { background: #1c1e22; }
    .btn.danger { background: #3b1412; border-color: #f2b8b5; color: #f2b8b5; font-weight: 600; }
    .btn.danger:hover { background: #521a17; }
    .container { max-width: 1060px; margin: 20px auto; padding: 0 20px; }
    .chips { display: flex; flex-wrap: wrap; gap: 8px; margin-bottom: 18px; }
    .chip { padding: 6px 11px; border-radius: 999px; background: #0a0a0a; border: 1px solid #2c2f33; color: #d1d5db; text-decoration: none; font-size: 13px; }
    .chip.active { background: #0842a0; border-color: #a8c7fa; color: #d3e3fd; }
    .toast { display: none; margin-bottom: 14px; padding: 10px 14px; border-radius: 10px; font-size: 13px; border: 1px solid #2c2f33; background: #0a0a0a; color: #f5f5f5; }
    .toast.ok { border-color: #6dd58c; background: #0e2b19; color: #6dd58c; }
    .toast.err { border-color: #f2b8b5; background: #3b1412; color: #f2b8b5; }
    details.inspect { margin-bottom: 16px; border: 1px solid #2c2f33; border-radius: 12px; background: #000000; overflow: hidden; }
    details.inspect > summary { padding: 10px 14px; cursor: pointer; font-size: 13px; font-weight: 600; color: #a8c7fa; list-style: none; display: flex; align-items: center; justify-content: space-between; }
    .inspect-body { padding: 12px 14px; border-top: 1px solid #2c2f33; background: #000000; }
    .tool-item { margin-top: 8px; border: 1px solid #2c2f33; border-radius: 8px; background: #0a0a0a; }
    .tool-item > summary { padding: 8px 12px; cursor: pointer; font-size: 12.5px; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; color: #f5f5f5; list-style: none; }
    .tool-item > div { padding: 8px 12px; border-top: 1px solid #2c2f33; }
    .mgmt-row { display: flex; align-items: center; justify-content: space-between; gap: 10px; padding: 8px 10px; border: 1px solid #2c2f33; border-radius: 8px; background: #0a0a0a; margin-top: 8px; flex-wrap: wrap; }
    .mgmt-meta { font-size: 12px; color: #a0a6ad; }
    .prune-bar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-top: 8px; }
    .num-in { width: 76px; padding: 6px 8px; border-radius: 6px; border: 1px solid #2c2f33; background: #0a0a0a; color: #f5f5f5; font-size: 13px; }
    .cfg-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(220px, 1fr)); gap: 10px; margin-bottom: 12px; }
    .cfg-field { display: flex; flex-direction: column; gap: 4px; }
    .cfg-field label { font-size: 11.5px; color: #a0a6ad; }
    .cfg-in, .cfg-sel, .cfg-ta { padding: 6px 8px; border-radius: 6px; border: 1px solid #2c2f33; background: #0a0a0a; color: #f5f5f5; font-size: 12.5px; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
    .cfg-ta { min-height: 64px; resize: vertical; }
    .cfg-jsonc { width: 100%; box-sizing: border-box; min-height: 220px; padding: 10px; border-radius: 8px; border: 1px solid #2c2f33; background: #000000; color: #e2e8f0; font-size: 12px; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; resize: vertical; }
    .cfg-chk { display: flex; align-items: center; gap: 6px; font-size: 12.5px; color: #e2e8f0; padding-top: 18px; }
    .cfg-sec { border: 1px solid #2c2f33; border-radius: 8px; padding: 10px 12px; margin-bottom: 10px; background: #0a0a0a; }
    .cfg-sec legend { font-size: 11.5px; font-weight: 700; color: #a8c7fa; padding: 0 6px; }
    .cfg-bar { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; margin-top: 10px; }
    .log-controls { display: flex; gap: 8px; margin-bottom: 10px; }
    #logFilter { width: 100%; box-sizing: border-box; padding: 8px 10px; border-radius: 6px; border: 1px solid #1e1e1e; background: #0a0a0a; color: #eaeaea; font-size: 13px; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; outline: none; }
    #logFilter:focus { border-color: #4da3ff; }
    .table-wrap { width: 100%; overflow-x: auto; border: 1px solid #1e1e1e; border-radius: 8px; background: #000000; }
    table.log-table, table.dev-table { width: 100%; border-collapse: collapse; table-layout: auto; min-width: 720px; }
    table.log-table thead th, table.dev-table thead th { text-align: left; font-size: 11.5px; font-weight: 600; color: #6e6e6e; background: #0a0a0a; padding: 9px 12px; border-bottom: 1px solid #1e1e1e; white-space: nowrap; letter-spacing: 0.03em; }
    table.log-table td, table.dev-table td { padding: 8px 12px; border-top: 1px solid #1e1e1e; font-size: 13px; vertical-align: middle; }
    table.log-table tbody tr:first-child td, table.dev-table tbody tr:first-child td { border-top: none; }
    tr.log-row { cursor: pointer; }
    tr.log-row.row-ok td { background: #000000; }
    tr.log-row.row-ok:hover td { background: #111111; }
    tr.log-row.row-err td { background: #1a0709; }
    tr.log-row.row-err:hover td { background: #2b0d11; }
    tr.log-row.row-run td { background: #071426; }
    tr.log-row.row-run:hover td { background: #0c203b; }
    tr.detail-row td { padding: 0; background: #0a0a0a; border-top: 1px solid #1e1e1e; }
    .col-status { width: 64px; white-space: nowrap; }
    .col-tool { white-space: nowrap; }
    .col-args { max-width: 340px; }
    .col-sess { width: 88px; white-space: nowrap; }
    th.col-dur, td.col-dur, th.col-spd, td.col-spd, th.col-time, td.col-time { text-align: right; white-space: nowrap; }
    .chev { display: inline-block; width: 14px; color: #6e6e6e; font-size: 11px; }
    .args-preview { display: inline-block; max-width: 320px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: #b5b5b5; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 12px; vertical-align: middle; }
    .tag { display: inline-block; font-size: 11px; font-weight: 600; border-radius: 4px; padding: 1px 7px; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; white-space: nowrap; }
    .tag-ok { color: #4ad664; background: #0c2e17; border: 1px solid #1d5c2f; }
    .tag-err { color: #f87171; background: #320e13; border: 1px solid #662028; }
    .tag-run { color: #4da3ff; background: #0d2138; border: 1px solid #1e4b7a; }
    .mono { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 12px; }
    .muted { color: #8a8a8a; }
    summary { display: flex; align-items: center; gap: 10px; padding: 11px 14px; cursor: pointer; list-style: none; }
    .badge { font-size: 11px; font-weight: 700; padding: 2px 7px; border-radius: 5px; }
    .badge.ok { background: #0e2b19; color: #6dd58c; }
    .badge.bad { background: #3b1412; color: #f2b8b5; }
    .badge.run { background: #0842a0; color: #d3e3fd; }
    .tool { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 13.5px; color: #eaeaea; }
    .payload { padding: 12px 14px; background: #0a0a0a; }
    .lbl { font-size: 11px; text-transform: uppercase; color: #a0a6ad; margin: 6px 0 4px; }
    pre { margin: 0 0 10px; white-space: pre-wrap; word-break: break-word; font-size: 12px; color: #e2e8f0; max-height: 280px; overflow: auto; }
    .empty { color: #a0a6ad; font-size: 14px; }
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
    <details id="configBox" class="inspect">
      <summary>
        <span>Server Config (config.jsonc)</span>
        <span id="configMeta" style="color:#64748b;font-weight:400;font-size:12px;">Form ↔ JSONC</span>
      </summary>
      <div class="inspect-body">
        <form id="cfgForm" autocomplete="off">
          <fieldset class="cfg-sec">
            <legend>MCP Instructions &amp; AGENTS.md</legend>
            <div class="cfg-grid">
              <div class="cfg-field" style="grid-column:1/-1;">
                <label for="f_instr_baseFile">Base instructions file (supports {{hostLabel}}, {{osName}}, {{shellName}}, {{holdSeconds}})</label>
                <input id="f_instr_baseFile" class="cfg-in" type="text" placeholder="~/.gemini-space/AGENTS.md" />
              </div>
              <div class="cfg-field">
                <label for="f_instr_maxTokens">maxTokens (Gemini Web ~600 / 2k chars)</label>
                <input id="f_instr_maxTokens" class="cfg-in" type="number" min="100" max="32000" />
              </div>
              <div class="cfg-field">
                <label for="f_instr_globalMode">~/.agents/AGENTS.md</label>
                <select id="f_instr_globalMode" class="cfg-sel">
                  <option value="inline">inline (内联)</option>
                  <option value="link">link (MD链接)</option>
                  <option value="none">none (无)</option>
                </select>
              </div>
              <div class="cfg-field">
                <label for="f_instr_wsMode">Hierarchical path AGENTS.md</label>
                <select id="f_instr_wsMode" class="cfg-sel">
                  <option value="link">link (MD链接)</option>
                  <option value="inline">inline (内联/均分截断)</option>
                  <option value="none">none (无)</option>
                </select>
              </div>
            </div>
            <div class="cfg-field">
              <label for="f_instr_wsPaths">workspaceAgentsPaths (one path per line; empty = agy.workspace)</label>
              <textarea id="f_instr_wsPaths" class="cfg-ta" placeholder="/path/to/project"></textarea>
            </div>
          </fieldset>

          <fieldset class="cfg-sec">
            <legend>Server &amp; Storage</legend>
            <div class="cfg-grid">
              <div class="cfg-field"><label for="f_srv_host">server.host</label><input id="f_srv_host" class="cfg-in" type="text" /></div>
              <div class="cfg-field"><label for="f_srv_port">server.port</label><input id="f_srv_port" class="cfg-in" type="number" min="1" max="65535" /></div>
              <div class="cfg-field"><label for="f_srv_label">server.label</label><input id="f_srv_label" class="cfg-in" type="text" /></div>
              <div class="cfg-field"><label for="f_srv_publicBaseUrl">server.publicBaseUrl</label><input id="f_srv_publicBaseUrl" class="cfg-in" type="text" /></div>
              <div class="cfg-field">
                <label for="f_srv_trustProxy">server.trustProxy</label>
                <select id="f_srv_trustProxy" class="cfg-sel">
                  <option value="false">false</option>
                  <option value="loopback">loopback</option>
                  <option value="true">true</option>
                </select>
              </div>
              <div class="cfg-field"><label for="f_sto_stateDir">storage.stateDir</label><input id="f_sto_stateDir" class="cfg-in" type="text" /></div>
            </div>
          </fieldset>

          <fieldset class="cfg-sec">
            <legend>AGY Engine, Code Mode &amp; Skills</legend>
            <div class="cfg-grid">
              <div class="cfg-field"><label for="f_agy_workspace">agy.workspace</label><input id="f_agy_workspace" class="cfg-in" type="text" /></div>
              <div class="cfg-field"><label for="f_agy_holdMs">agy.holdMs</label><input id="f_agy_holdMs" class="cfg-in" type="number" min="1000" max="58000" /></div>
              <div class="cfg-field"><label for="f_agy_callTimeoutMs">agy.callTimeoutMs</label><input id="f_agy_callTimeoutMs" class="cfg-in" type="number" min="5000" max="120000" /></div>
              <div class="cfg-field"><label for="f_agy_exposedTools">agy.exposedTools (comma-separated)</label><input id="f_agy_exposedTools" class="cfg-in" type="text" /></div>
              <label class="cfg-chk"><input id="f_codeMode_enabled" type="checkbox" /> codeMode.enabled</label>
              <label class="cfg-chk"><input id="f_skills_enabled" type="checkbox" /> skills.enabled</label>
            </div>
            <div class="cfg-field">
              <label for="f_skills_paths">skills.paths (one path per line)</label>
              <textarea id="f_skills_paths" class="cfg-ta"></textarea>
            </div>
          </fieldset>

          <fieldset class="cfg-sec">
            <legend>Activity, OAuth &amp; Logging</legend>
            <div class="cfg-grid">
              <label class="cfg-chk"><input id="f_ui_enabled" type="checkbox" /> ui.enabled</label>
              <label class="cfg-chk"><input id="f_act_enabled" type="checkbox" /> activity.enabled</label>
              <div class="cfg-field"><label for="f_act_maxCalls">activity.maxCalls</label><input id="f_act_maxCalls" class="cfg-in" type="number" min="0" max="1000000" /></div>
              <div class="cfg-field"><label for="f_act_storageDays">activity.storageRetentionDays</label><input id="f_act_storageDays" class="cfg-in" type="number" min="0" max="3650" /></div>
              <div class="cfg-field"><label for="f_act_clientDays">activity.clientWindowDays</label><input id="f_act_clientDays" class="cfg-in" type="number" min="0" max="3650" /></div>
              <div class="cfg-field"><label for="f_oauth_grace">oauth.refreshTokenGraceSeconds</label><input id="f_oauth_grace" class="cfg-in" type="number" min="0" max="600" /></div>
              <div class="cfg-field">
                <label for="f_log_level">logging.level</label>
                <select id="f_log_level" class="cfg-sel">
                  <option value="silent">silent</option>
                  <option value="error">error</option>
                  <option value="warn">warn</option>
                  <option value="info">info</option>
                  <option value="debug">debug</option>
                </select>
              </div>
              <div class="cfg-field">
                <label for="f_log_format">logging.format</label>
                <select id="f_log_format" class="cfg-sel">
                  <option value="json">json</option>
                  <option value="pretty">pretty</option>
                </select>
              </div>
            </div>
          </fieldset>

          <div class="lbl">Raw config.jsonc (Underlying Source of Truth — Live Bidirectional Sync)</div>
          <textarea id="cfgJsonc" class="cfg-jsonc" spellcheck="false"></textarea>
          <div class="cfg-bar">
            <span id="cfgStatus" class="mgmt-meta">Not loaded</span>
            <div style="display:flex;gap:8px;">
              <button id="cfgReloadBtn" class="btn" type="button">Reload</button>
              <button id="cfgSaveBtn" class="btn" type="submit" style="border-color:#0284c7;background:#0369a1;">Save config.jsonc</button>
            </div>
          </div>
        </form>
      </div>
    </details>
    <details id="mgmtBox" class="inspect">
      <summary>
        <span>Devices &amp; Data Maintenance</span>
        <span id="mgmtMeta" style="color:#64748b;font-weight:400;font-size:12px;">ECDSA Keys · Prune History</span>
      </summary>
      <div class="inspect-body">
        <div class="lbl">Pair New Device (6-Digit One-Time Code · 3 min)</div>
        <div class="prune-bar" style="margin-bottom:14px;">
          <button id="genPairBtn" class="btn" type="button" style="border-color:#0284c7;background:#0369a1;color:#fff;">Generate Pairing Code</button>
          <span id="pairCodeOut" style="font:700 20px/1 ui-monospace,SFMono-Regular,Menlo,monospace;letter-spacing:4px;color:#a8c7fa;"></span>
          <span id="pairCodeMeta" class="mgmt-meta"></span>
        </div>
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
    const configBox = document.getElementById("configBox");
    const configMeta = document.getElementById("configMeta");
    const cfgForm = document.getElementById("cfgForm");
    const cfgJsonc = document.getElementById("cfgJsonc");
    const cfgStatus = document.getElementById("cfgStatus");
    const cfgReloadBtn = document.getElementById("cfgReloadBtn");
    const cfgSaveBtn = document.getElementById("cfgSaveBtn");
    const mgmtBox = document.getElementById("mgmtBox");
    const genPairBtn = document.getElementById("genPairBtn");
    const pairCodeOut = document.getElementById("pairCodeOut");
    const pairCodeMeta = document.getElementById("pairCodeMeta");
    const devicesList = document.getElementById("devicesList");
    let pairCountdownTimer = null;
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

    function fmtLocalTime(iso) {
      if (!iso) return "Never";
      const d = new Date(iso);
      if (Number.isNaN(d.getTime())) return String(iso);
      const pad = (n) => String(n).padStart(2, "0");
      return d.getFullYear() + "-" + pad(d.getMonth() + 1) + "-" + pad(d.getDate()) + " " +
        pad(d.getHours()) + ":" + pad(d.getMinutes()) + ":" + pad(d.getSeconds());
    }

    function summarizeUa(ua) {
      if (!ua) return "—";
      const s = String(ua).toLowerCase();
      if (s.includes("dalvik") || s.includes("okhttp") || s.includes("android")) {
        if (s.includes("chrome/")) return "Android Chrome";
        if (s.includes("firefox/")) return "Android Firefox";
        return "Android App";
      }
      if (s.includes("edg/")) return "Edge";
      if (s.includes("chrome/")) return "Chrome";
      if (s.includes("firefox/")) return "Firefox";
      if (s.includes("safari/")) return "Safari";
      return String(ua).slice(0, 28);
    }

    // Format log timestamps in browser local time & wire expandable table rows + filter
    document.querySelectorAll("#logTbody td.col-time[data-utc]").forEach((td) => {
      const utc = td.getAttribute("data-utc");
      if (utc) td.textContent = fmtLocalTime(utc);
    });
    document.querySelectorAll("#logTbody tr.log-row").forEach((row) => {
      row.addEventListener("click", () => {
        const id = row.getAttribute("data-call-id");
        const detail = document.querySelector('#logTbody tr.detail-row[data-detail-for="' + id + '"]');
        const chev = row.querySelector(".chev");
        if (!detail) return;
        const open = detail.style.display !== "none";
        detail.style.display = open ? "none" : "";
        if (chev) chev.textContent = open ? "▸" : "▾";
      });
    });
    const logFilter = document.getElementById("logFilter");
    if (logFilter) {
      logFilter.addEventListener("input", (e) => {
        const q = String(e.target.value || "").trim().toLowerCase();
        document.querySelectorAll("#logTbody tr.log-row").forEach((row) => {
          const id = row.getAttribute("data-call-id");
          const match = !q || (row.getAttribute("data-q") || "").includes(q);
          row.style.display = match ? "" : "none";
          if (!match) {
            const detail = document.querySelector('#logTbody tr.detail-row[data-detail-for="' + id + '"]');
            if (detail) detail.style.display = "none";
            const chev = row.querySelector(".chev");
            if (chev) chev.textContent = "▸";
          }
        });
      });
    }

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
        const devRows = devs.map((dev) => {
          const isCur = d.currentKeyId && dev.keyId === d.currentKeyId;
          const action = isCur ? '<span class="tag tag-ok">CURRENT</span>' : '<button class="btn danger revoke-btn" data-key="' + escHtml(dev.keyId) + '" type="button">Revoke</button>';
          const lastTime = dev.lastLoginAt ? fmtLocalTime(dev.lastLoginAt) : "Never";
          const lastIp = dev.lastLoginIp || "—";
          const uaFull = dev.lastUserAgent || "";
          const uaShort = summarizeUa(uaFull);
          const countTxt = dev.loginCount ? (" (" + dev.loginCount + "×)") : "";
          return '<tr>' +
            '<td><strong>' + escHtml(dev.label || dev.keyId) + '</strong><div class="mono muted">' + escHtml(dev.keyId) + '</div></td>' +
            '<td class="mono">' + escHtml(lastTime + countTxt) + '</td>' +
            '<td class="mono">' + escHtml(lastIp) + '</td>' +
            '<td class="muted" title="' + escHtml(uaFull) + '">' + escHtml(uaShort) + '</td>' +
            '<td style="text-align:right;white-space:nowrap;">' + action + '</td>' +
          '</tr>';
        }).join("");
        devicesList.innerHTML = '<div class="table-wrap"><table class="dev-table"><thead><tr>' +
          '<th>Device / Key ID</th><th>Last Login</th><th>Last IP</th><th>Client</th><th style="text-align:right;">Action</th>' +
          '</tr></thead><tbody>' + devRows + '</tbody></table></div>';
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

    genPairBtn.addEventListener("click", async () => {
      genPairBtn.disabled = true;
      genPairBtn.textContent = "Generating…";
      try {
        const res = await fetch("${SPACE_WEB_PATH}/api/devices/pair-code", { method: "POST" });
        const d = await res.json();
        if (!res.ok) throw new Error(d.error || ("HTTP " + res.status));
        const formatted = String(d.code).slice(0, 3) + " " + String(d.code).slice(3);
        pairCodeOut.textContent = formatted;
        const expiresAt = Number(d.expiresAt) || (Date.now() + 180000);
        clearInterval(pairCountdownTimer);
        const tick = () => {
          const left = Math.max(0, Math.ceil((expiresAt - Date.now()) / 1000));
          if (left <= 0) {
            pairCodeOut.textContent = "";
            pairCodeMeta.textContent = "Expired — generate a new code";
            clearInterval(pairCountdownTimer);
            return;
          }
          const m = Math.floor(left / 60);
          const s = String(left % 60).padStart(2, "0");
          pairCodeMeta.textContent = "Single-use · expires in " + m + ":" + s;
        };
        tick();
        pairCountdownTimer = setInterval(tick, 1000);
        showToast("Pairing code " + formatted + " ready (valid 3 min, single-use).", "ok");
      } catch (e) {
        showToast("Failed to generate pairing code: " + (e && e.message ? e.message : String(e)), "err");
      } finally {
        genPairBtn.disabled = false;
        genPairBtn.textContent = "Generate Pairing Code";
      }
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

    async function loadInspect() {
      try {
        const r = await fetch("${SPACE_WEB_PATH}/api/mcp/inspect");
        const d = await r.json();
        if (!r.ok) throw new Error(d.error || ("HTTP " + r.status));
        inspectLoaded = true;
        inspectMeta.textContent = d.name + " v" + d.version + " · " + d.toolCount + " tools · ~" + d.instructionsTokens + " tok (" + d.instructionsChars + " chars)";
        const toolsHtml = (d.tools || []).map((t) =>
          '<details class="tool-item"><summary>' + escHtml(t.name) + '</summary><div>' +
          '<div class="lbl">Description</div><pre>' + escHtml(t.description || "") + '</pre>' +
          '<div class="lbl">Input Schema</div><pre>' + escHtml(JSON.stringify(t.inputSchema || {}, null, 2)) + '</pre>' +
          '</div></details>'
        ).join("");
        inspectBody.innerHTML =
          '<div class="lbl">Server Instructions (~' + d.instructionsTokens + ' tokens · ' + d.instructionsChars + ' chars)</div><pre>' + escHtml(d.instructions || "") + '</pre>' +
          '<div class="lbl">Exposed Tools (' + d.toolCount + ')</div>' + toolsHtml;
      } catch (e) {
        inspectBody.innerHTML = '<span class="empty">Failed to load: ' + escHtml(e && e.message ? e.message : String(e)) + '</span>';
      }
    }

    inspectBox.addEventListener("toggle", () => {
      if (inspectBox.open && !inspectLoaded) loadInspect();
    });

    // Bidirectional Form <-> config.jsonc sync
    let currentCfgObj = null;
    let syncingCfg = false;

    function stripJsonc(text) {
      let out = "";
      let inStr = false;
      let esc = false;
      let inLine = false;
      let inBlock = false;
      for (let i = 0; i < text.length; i++) {
        const ch = text[i];
        const next = text[i + 1];
        if (inLine) {
          if (ch === "\\n") { inLine = false; out += ch; }
          continue;
        }
        if (inBlock) {
          if (ch === "*" && next === "/") { inBlock = false; i++; }
          continue;
        }
        if (inStr) {
          out += ch;
          if (esc) { esc = false; }
          else if (ch === "\\\\") { esc = true; }
          else if (ch === '"') { inStr = false; }
          continue;
        }
        if (ch === '"') { inStr = true; out += ch; continue; }
        if (ch === "/" && next === "/") { inLine = true; i++; continue; }
        if (ch === "/" && next === "*") { inBlock = true; i++; continue; }
        out += ch;
      }
      return out.replace(/,\\s*([}\\]])/g, "$1");
    }

    function setEl(id, val) {
      const el = document.getElementById(id);
      if (!el) return;
      if (el.type === "checkbox") el.checked = Boolean(val);
      else el.value = val == null ? "" : String(val);
    }

    function getEl(id) {
      return document.getElementById(id);
    }

    function populateFormFromConfig(cfg) {
      if (!cfg || typeof cfg !== "object") return;
      syncingCfg = true;
      try {
        const instr = cfg.instructions || {};
        setEl("f_instr_baseFile", instr.baseFile ?? "~/.gemini-space/AGENTS.md");
        setEl("f_instr_maxTokens", instr.maxTokens ?? 600);
        setEl("f_instr_globalMode", instr.globalAgentsMode ?? "inline");
        setEl("f_instr_wsMode", instr.workspaceAgentsMode ?? "link");
        setEl("f_instr_wsPaths", Array.isArray(instr.workspaceAgentsPaths) ? instr.workspaceAgentsPaths.join("\\n") : "");

        const srv = cfg.server || {};
        setEl("f_srv_host", srv.host ?? "127.0.0.1");
        setEl("f_srv_port", srv.port ?? 7676);
        setEl("f_srv_label", srv.label ?? "");
        setEl("f_srv_publicBaseUrl", srv.publicBaseUrl ?? "");
        setEl("f_srv_trustProxy", String(srv.trustProxy ?? false));
        setEl("f_sto_stateDir", (cfg.storage && cfg.storage.stateDir) ?? "");

        const agy = cfg.agy || {};
        setEl("f_agy_workspace", agy.workspace ?? "~");
        setEl("f_agy_holdMs", agy.holdMs ?? 45000);
        setEl("f_agy_callTimeoutMs", agy.callTimeoutMs ?? 50000);
        setEl("f_agy_exposedTools", Array.isArray(agy.exposedTools) ? agy.exposedTools.join(", ") : "");
        setEl("f_codeMode_enabled", cfg.codeMode ? cfg.codeMode.enabled : true);
        setEl("f_skills_enabled", cfg.skills ? cfg.skills.enabled : true);
        setEl("f_skills_paths", cfg.skills && Array.isArray(cfg.skills.paths) ? cfg.skills.paths.join("\\n") : "");

        setEl("f_ui_enabled", cfg.ui ? cfg.ui.enabled : true);
        const act = cfg.activity || {};
        setEl("f_act_enabled", act.enabled ?? true);
        setEl("f_act_maxCalls", act.maxCalls ?? 5000);
        setEl("f_act_storageDays", act.storageRetentionDays ?? 30);
        setEl("f_act_clientDays", act.clientWindowDays ?? 7);
        setEl("f_oauth_grace", (cfg.oauth && cfg.oauth.refreshTokenGraceSeconds) ?? 300);
        setEl("f_log_level", (cfg.logging && cfg.logging.level) ?? "info");
        setEl("f_log_format", (cfg.logging && cfg.logging.format) ?? "json");
      } finally {
        syncingCfg = false;
      }
    }

    function applyFormToConfigObj() {
      const base = currentCfgObj ? JSON.parse(JSON.stringify(currentCfgObj)) : { configVersion: 1 };
      const lines = (id) => getEl(id).value.split(/\\r?\\n/).map((s) => s.trim()).filter(Boolean);
      const num = (id, fallback) => {
        const n = Number.parseInt(getEl(id).value, 10);
        return Number.isFinite(n) ? n : fallback;
      };

      base.instructions = Object.assign({}, base.instructions, {
        baseFile: getEl("f_instr_baseFile").value.trim() || "~/.gemini-space/AGENTS.md",
        maxTokens: num("f_instr_maxTokens", 600),
        globalAgentsMode: getEl("f_instr_globalMode").value,
        workspaceAgentsMode: getEl("f_instr_wsMode").value,
        workspaceAgentsPaths: lines("f_instr_wsPaths"),
      });

      const tpRaw = getEl("f_srv_trustProxy").value;
      const trustProxy = tpRaw === "true" ? true : tpRaw === "loopback" ? "loopback" : false;
      const srvLabel = getEl("f_srv_label").value.trim();
      const pubUrl = getEl("f_srv_publicBaseUrl").value.trim();
      base.server = Object.assign({}, base.server, {
        host: getEl("f_srv_host").value.trim() || "127.0.0.1",
        port: num("f_srv_port", 7676),
        publicBaseUrl: pubUrl || null,
        trustProxy,
      });
      if (srvLabel) base.server.label = srvLabel;
      else delete base.server.label;

      base.storage = Object.assign({}, base.storage, {
        stateDir: getEl("f_sto_stateDir").value.trim() || "~/.local/share/gemini-space",
      });

      const tools = getEl("f_agy_exposedTools").value.split(",").map((s) => s.trim()).filter(Boolean);
      base.agy = Object.assign({}, base.agy, {
        workspace: getEl("f_agy_workspace").value.trim() || "~",
        holdMs: num("f_agy_holdMs", 45000),
        callTimeoutMs: num("f_agy_callTimeoutMs", 50000),
        exposedTools: tools.length > 0 ? tools : ["read_file", "write_file", "edit_file", "run_command", "manage_task"],
      });

      base.codeMode = Object.assign({}, base.codeMode, { enabled: getEl("f_codeMode_enabled").checked });
      base.skills = Object.assign({}, base.skills, {
        enabled: getEl("f_skills_enabled").checked,
        paths: lines("f_skills_paths"),
      });
      base.ui = Object.assign({}, base.ui, { enabled: getEl("f_ui_enabled").checked });
      base.activity = Object.assign({}, base.activity, {
        enabled: getEl("f_act_enabled").checked,
        maxCalls: num("f_act_maxCalls", 5000),
        storageRetentionDays: num("f_act_storageDays", 30),
        clientWindowDays: num("f_act_clientDays", 7),
      });
      base.oauth = Object.assign({}, base.oauth, {
        refreshTokenGraceSeconds: num("f_oauth_grace", 300),
      });
      base.logging = Object.assign({}, base.logging, {
        level: getEl("f_log_level").value,
        format: getEl("f_log_format").value,
      });

      currentCfgObj = base;
      syncingCfg = true;
      cfgJsonc.value = JSON.stringify(base, null, 2) + "\\n";
      syncingCfg = false;
      cfgStatus.textContent = "Form synced → JSONC (unsaved)";
    }

    async function loadConfig() {
      cfgStatus.textContent = "Loading…";
      try {
        const r = await fetch("${SPACE_WEB_PATH}/api/config");
        const d = await r.json();
        if (!r.ok) throw new Error(d.error || ("HTTP " + r.status));
        currentCfgObj = d.config;
        syncingCfg = true;
        cfgJsonc.value = d.raw || (JSON.stringify(d.config, null, 2) + "\\n");
        syncingCfg = false;
        populateFormFromConfig(d.config);
        configMeta.textContent = d.path || "config.jsonc";
        cfgStatus.textContent = "Loaded (" + (d.path || "config.jsonc") + ")";
      } catch (e) {
        cfgStatus.textContent = "Load failed: " + (e && e.message ? e.message : String(e));
      }
    }

    configBox.addEventListener("toggle", () => {
      if (configBox.open && !currentCfgObj) loadConfig();
    });
    cfgReloadBtn.addEventListener("click", () => loadConfig());

    cfgForm.addEventListener("input", (ev) => {
      if (syncingCfg || ev.target === cfgJsonc) return;
      applyFormToConfigObj();
    });
    cfgForm.addEventListener("change", (ev) => {
      if (syncingCfg || ev.target === cfgJsonc) return;
      applyFormToConfigObj();
    });

    cfgJsonc.addEventListener("input", () => {
      if (syncingCfg) return;
      try {
        const parsed = JSON.parse(stripJsonc(cfgJsonc.value));
        currentCfgObj = parsed;
        populateFormFromConfig(parsed);
        cfgStatus.textContent = "JSONC parsed → Form synced (unsaved)";
      } catch (err) {
        cfgStatus.textContent = "JSONC syntax error: " + (err && err.message ? err.message : String(err));
      }
    });

    cfgForm.addEventListener("submit", async (ev) => {
      ev.preventDefault();
      cfgSaveBtn.disabled = true;
      cfgSaveBtn.textContent = "Saving…";
      try {
        const r = await fetch("${SPACE_WEB_PATH}/api/config", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ raw: cfgJsonc.value }),
        });
        const d = await r.json();
        if (!r.ok) throw new Error(d.error || ("HTTP " + r.status));
        currentCfgObj = d.config;
        syncingCfg = true;
        cfgJsonc.value = d.raw;
        syncingCfg = false;
        populateFormFromConfig(d.config);
        inspectLoaded = false;
        if (inspectBox.open) loadInspect();
        cfgStatus.textContent = "Saved! Instructions refreshed live (restart service for port/host changes).";
        showToast("Saved config.jsonc & refreshed MCP instructions.", "ok");
      } catch (e) {
        const msg = e && e.message ? e.message : String(e);
        cfgStatus.textContent = "Save failed: " + msg;
        showToast("Config save failed: " + msg, "err");
      } finally {
        cfgSaveBtn.disabled = false;
        cfgSaveBtn.textContent = "Save config.jsonc";
      }
    });
  })();
  </script>
</body>
</html>`;
}
