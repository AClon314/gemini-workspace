import * as z from "zod/v4";

export const GEMINI_SPACE_CONFIG_VERSION = 1 as const;

export const DEFAULT_AGY_EXPOSED_TOOLS = [
  "read_file",
  "write_file",
  "edit_file",
  "run_command",
  "manage_task",
] as const;

export const AGENTS_INJECTION_MODES = ["none", "link", "inline"] as const;
export type AgentsInjectionMode = (typeof AGENTS_INJECTION_MODES)[number];

const serverConfigSchema = z.object({
  host: z.string().trim().min(1).default("127.0.0.1"),
  port: z.number().int().min(1).max(65_535).default(7676),
  label: z.string().trim().min(1).optional(),
  publicBaseUrl: z.string().url().nullable().default(null),
  allowedHosts: z.array(z.string().trim().min(1)).default([]),
  trustProxy: z.union([z.boolean(), z.literal("loopback")]).default(false),
}).strict().prefault({});

const storageConfigSchema = z.object({
  stateDir: z.string().trim().min(1).default("~/.local/share/gemini-space"),
}).strict().prefault({});

const agyConfigSchema = z.object({
  bin: z.string().trim().min(1).optional(),
  workspace: z.string().trim().min(1).default("~"),
  agyHome: z.string().trim().min(1).optional(),
  modelId: z.string().trim().min(1).default("gemini-3.1-pro-preview"),
  wireProtocol: z.enum(["genai", "openai"]).default("genai"),
  holdMs: z.number().int().min(1_000).max(58_000).default(45_000),
  callTimeoutMs: z.number().int().min(5_000).max(120_000).default(50_000),
  maxTurnsPerSession: z.number().int().min(5).max(1_000).default(80),
  sessionIdleTtlMs: z.number().int().min(60_000).max(24 * 60 * 60_000).default(30 * 60_000),
  exposedTools: z.array(z.string().trim().min(1)).min(1).default([...DEFAULT_AGY_EXPOSED_TOOLS]),
}).strict().prefault({});

const skillsConfigSchema = z.object({
  enabled: z.boolean().default(true),
  paths: z.array(z.string().trim().min(1)).default([]),
}).strict().prefault({});

const instructionsConfigSchema = z.object({
  baseFile: z.string().trim().min(1).default("~/.gemini-space/AGENTS.md"),
  maxTokens: z.number().int().min(100).max(32_000).default(2000),
  globalAgentsMode: z.enum(AGENTS_INJECTION_MODES).default("inline"),
  workspaceAgentsMode: z.enum(AGENTS_INJECTION_MODES).default("link"),
  workspaceAgentsPaths: z.array(z.string().trim().min(1)).default([]),
}).strict().prefault({});

const codeModeConfigSchema = z.object({
  enabled: z.boolean().default(true),
}).strict().prefault({});

const uiConfigSchema = z.object({
  enabled: z.boolean().default(true),
}).strict().prefault({});

const activityConfigSchema = z.object({
  enabled: z.boolean().default(true),
  maxCalls: z.number().int().min(0).max(1_000_000).default(5_000),
  /** Days to retain activity rows in SQLite (0 = keep forever, no rotation). */
  storageRetentionDays: z.number().int().min(0).max(3650).default(30),
  /** Default days window served to clients (0 = serve all stored records). */
  clientWindowDays: z.number().int().min(0).max(3650).default(7),
  allowedOrigins: z.array(
    z.string().trim().min(1).refine((v) => v !== "*", "Wildcard '*' is not allowed in activity.allowedOrigins"),
  ).default([]),
  eventBufferSize: z.number().int().min(50).max(5_000).default(500),
  sseHeartbeatMs: z.number().int().min(5_000).max(60_000).default(15_000),
}).strict().prefault({});

const loggingConfigSchema = z.object({
  level: z.enum(["silent", "error", "warn", "info", "debug"]).default("info"),
  format: z.enum(["json", "pretty"]).default("json"),
  requests: z.boolean().default(true),
  assets: z.boolean().default(false),
  toolCalls: z.boolean().default(true),
  shellCommands: z.boolean().default(false),
}).strict().prefault({});

const oauthConfigSchema = z.object({
  accessTokenTtlSeconds: z.number().int().positive().default(60 * 60),
  refreshTokenTtlSeconds: z.number().int().positive().default(30 * 24 * 60 * 60),
  refreshTokenGraceSeconds: z.number().int().min(0).max(600).default(300),
  scopes: z.array(z.string().trim().min(1)).min(1).default(["gemini-space"]),
  allowedResourceUrls: z.array(z.string().trim().url().refine((value) => {
    const url = URL.parse(value);
    return url !== null && (url.protocol === "https:"
      || (url.protocol === "http:" && ["localhost", "127.0.0.1", "[::1]"].includes(url.hostname)));
  }, "Resource URLs must use HTTPS, or HTTP on localhost, 127.0.0.1, or [::1]"))
    .default([]),
  allowedRedirectHosts: z.array(z.string().trim().min(1)).min(1).default([
    "gemini.google.com",
    "oauth-redirect.googleusercontent.com",
    "oauth-redirect-sandbox.googleusercontent.com",
    "oauth-redirect-test.googleusercontent.com",
    "chatgpt.com",
    "localhost",
    "127.0.0.1",
  ]),
}).strict().prefault({});

export const geminiSpaceConfigSchema = z.object({
  $schema: z.string().url().optional(),
  configVersion: z.literal(GEMINI_SPACE_CONFIG_VERSION).default(GEMINI_SPACE_CONFIG_VERSION),
  server: serverConfigSchema,
  storage: storageConfigSchema,
  agy: agyConfigSchema,
  skills: skillsConfigSchema,
  instructions: instructionsConfigSchema,
  codeMode: codeModeConfigSchema,
  ui: uiConfigSchema,
  activity: activityConfigSchema,
  logging: loggingConfigSchema,
  oauth: oauthConfigSchema,
}).strict();

export type GeminiSpaceConfig = z.output<typeof geminiSpaceConfigSchema>;
export type GeminiSpaceConfigInput = z.input<typeof geminiSpaceConfigSchema>;

export function defaultGeminiSpaceConfig(): GeminiSpaceConfig {
  return geminiSpaceConfigSchema.parse({ configVersion: GEMINI_SPACE_CONFIG_VERSION });
}
