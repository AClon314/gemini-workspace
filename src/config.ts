import { existsSync } from "node:fs";
import { homedir, hostname } from "node:os";
import { join, resolve } from "node:path";
import type { LoggingConfig } from "./logger.js";
import type { OAuthConfig } from "./oauth-provider.js";
import { expandHomePath } from "./path-utils.js";
import { canonicalScopes } from "./oauth-provider.js";
import { loadGeminiSpaceFiles } from "./user-config.js";

export interface AgyBridgeConfig {
  bin: string;
  workspace: string;
  agyHome: string;
  modelId: string;
  wireProtocol: "genai" | "openai";
  holdMs: number;
  callTimeoutMs: number;
  maxTurnsPerSession: number;
  sessionIdleTtlMs: number;
  exposedTools: string[];
}

export interface ServerConfig {
  configDir: string;
  stateDir: string;
  host: string;
  port: number;
  listenPort: number;
  hostLabel: string;
  oauth: OAuthConfig;
  allowedHosts: string[];
  publicBaseUrl: string;
  agy: AgyBridgeConfig;
  skills: { enabled: boolean; paths: string[] };
  codeMode: { enabled: boolean };
  ui: { enabled: boolean };
  activity: {
    enabled: boolean;
    maxCalls: number;
    storageRetentionDays: number;
    clientWindowDays: number;
    readToken?: string;
    allowedOrigins: string[];
    eventBufferSize: number;
    sseHeartbeatMs: number;
  };
  logging: LoggingConfig;
}

export function resolveDefaultAgyBin(env: NodeJS.ProcessEnv = process.env): string {
  const override = env.GEMINI_SPACE_AGY_BIN ?? env.GEMINI_WORKSPACE_AGY_BIN;
  if (override?.trim()) {
    return resolve(expandHomePath(override));
  }
  return join(homedir(), ".local", "bin", "agy");
}

export function loadConfig(env: NodeJS.ProcessEnv = process.env): ServerConfig {
  const files = loadGeminiSpaceFiles(env);
  const stored = files.config;
  const stateDir = resolve(expandHomePath(stored.storage.stateDir));
  const host = stored.server.host;
  const port = stored.server.port;
  const listenPortOverride = env.GEMINI_SPACE_LISTEN_PORT ?? env.GEMINI_WORKSPACE_LISTEN_PORT;
  const listenPort = listenPortOverride !== undefined ? parseListenPort(listenPortOverride) : port;
  const hostLabel = (env.GEMINI_SPACE_HOST_LABEL ?? stored.server.label ?? hostname()).trim() || hostname();

  const publicBaseUrl = parsePublicBaseUrl(
    stored.server.publicBaseUrl ?? localPublicBaseUrl(host, port),
  );

  const derivedAllowedHosts = [
    "localhost",
    "127.0.0.1",
    "::1",
    host,
    new URL(publicBaseUrl).hostname,
    ...stored.server.allowedHosts,
  ];

  const workspace = resolve(
    expandHomePath(env.GEMINI_SPACE_AGY_WORKSPACE ?? env.GEMINI_WORKSPACE_AGY_WORKSPACE ?? stored.agy.workspace),
  );
  const agyHome = resolve(
    expandHomePath(env.GEMINI_SPACE_AGY_HOME ?? env.GEMINI_WORKSPACE_AGY_HOME ?? stored.agy.agyHome ?? join(stateDir, "agy-home")),
  );
  const agyBin = stored.agy.bin
    ? resolve(expandHomePath(stored.agy.bin))
    : resolveDefaultAgyBin(env);

  return {
    configDir: files.dir,
    stateDir,
    host,
    port,
    listenPort,
    hostLabel,
    oauth: {
      ownerToken: parseRequiredSecret(
        env.GEMINI_SPACE_OAUTH_OWNER_TOKEN ?? env.GEMINI_WORKSPACE_OAUTH_OWNER_TOKEN ?? files.auth.ownerToken,
      ),
      accessTokenTtlSeconds: stored.oauth.accessTokenTtlSeconds,
      refreshTokenTtlSeconds: stored.oauth.refreshTokenTtlSeconds,
      refreshTokenGraceSeconds: stored.oauth.refreshTokenGraceSeconds,
      scopes: canonicalScopes(stored.oauth.scopes),
      allowedResourceUrls: stored.oauth.allowedResourceUrls,
      allowedRedirectHosts: stored.oauth.allowedRedirectHosts,
    },
    allowedHosts: normalizeAllowedHosts(derivedAllowedHosts),
    publicBaseUrl,
    agy: {
      bin: agyBin,
      workspace,
      agyHome,
      modelId: env.GEMINI_SPACE_AGY_MODEL ?? env.GEMINI_WORKSPACE_AGY_MODEL ?? stored.agy.modelId,
      wireProtocol: stored.agy.wireProtocol,
      holdMs: stored.agy.holdMs,
      callTimeoutMs: stored.agy.callTimeoutMs,
      maxTurnsPerSession: stored.agy.maxTurnsPerSession,
      sessionIdleTtlMs: stored.agy.sessionIdleTtlMs,
      exposedTools: (env.GEMINI_SPACE_AGY_TOOLS ?? env.GEMINI_WORKSPACE_AGY_TOOLS)
        ? (env.GEMINI_SPACE_AGY_TOOLS ?? env.GEMINI_WORKSPACE_AGY_TOOLS)!.split(",").map((s) => s.trim()).filter(Boolean)
        : stored.agy.exposedTools,
    },
    skills: {
      enabled: stored.skills.enabled,
      paths: stored.skills.paths,
    },
    codeMode: {
      enabled: (env.GEMINI_SPACE_CODE_MODE ?? env.GEMINI_WORKSPACE_CODE_MODE) === "0"
        ? false
        : (env.GEMINI_SPACE_CODE_MODE ?? env.GEMINI_WORKSPACE_CODE_MODE) === "1"
          ? true
          : stored.codeMode.enabled,
    },
    ui: {
      enabled: stored.ui.enabled,
    },
    activity: {
      enabled: stored.activity.enabled,
      maxCalls: stored.activity.maxCalls,
      storageRetentionDays: stored.activity.storageRetentionDays,
      clientWindowDays: stored.activity.clientWindowDays,
      readToken: parseOptionalSecret(
        env.GEMINI_SPACE_ACTIVITY_READ_TOKEN ?? env.GEMINI_WORKSPACE_ACTIVITY_READ_TOKEN ?? files.auth.activityReadToken,
      ),
      allowedOrigins: Array.from(new Set(stored.activity.allowedOrigins.map((o) => o.trim()).filter(Boolean))),
      eventBufferSize: stored.activity.eventBufferSize,
      sseHeartbeatMs: stored.activity.sseHeartbeatMs,
    },
    logging: {
      ...stored.logging,
      trustProxy: stored.server.trustProxy,
    },
  };
}

function parseListenPort(raw: string): number {
  const n = Number(raw.trim());
  if (!Number.isInteger(n) || n < 1 || n > 65_535) {
    throw new Error(`Invalid listen port override: ${raw}`);
  }
  return n;
}

function normalizeAllowedHosts(hosts: string[]): string[] {
  if (hosts.includes("*")) return ["*"];
  return Array.from(new Set(hosts.map((h) => h.trim()).filter(Boolean)));
}

function parseRequiredSecret(value: string | undefined): string {
  const secret = value?.trim();
  if (!secret) {
    throw new Error("OAuth owner token is required. Run: gemini-space init");
  }
  if (secret.length < 16) {
    throw new Error("OAuth owner token must be at least 16 characters long.");
  }
  return secret;
}

function parseOptionalSecret(value: string | undefined): string | undefined {
  const secret = value?.trim();
  if (!secret) return undefined;
  if (secret.length < 16) {
    throw new Error("Activity read token must be at least 16 characters long.");
  }
  return secret;
}

function parsePublicBaseUrl(value: string): string {
  const parsed = new URL(value);
  parsed.hash = "";
  parsed.search = "";
  parsed.pathname = parsed.pathname.replace(/\/+$/, "");
  return parsed.toString().replace(/\/$/, "");
}

function localPublicBaseUrl(host: string, port: number): string {
  const publicHost = host === "0.0.0.0" || host === "::" ? "127.0.0.1" : host;
  const formattedHost = publicHost.includes(":") && !publicHost.startsWith("[")
    ? `[${publicHost}]`
    : publicHost;
  return `http://${formattedHost}:${port}`;
}
