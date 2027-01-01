import type { WireInput } from "./json-value.js";
import { randomBytes } from "node:crypto";
import {
  existsSync,
  mkdirSync,
  readFileSync,
  renameSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { homedir } from "node:os";
import { basename, dirname, join, resolve } from "node:path";
import {
  applyEdits,
  modify,
  parse,
  printParseErrorCode,
  type ParseError,
} from "jsonc-parser";
import * as z from "zod/v4";
import {
  defaultGeminiSpaceConfig,
  geminiSpaceConfigSchema,
  type GeminiSpaceConfig,
  type GeminiSpaceConfigInput,
} from "./config-schema.js";
import { expandHomePath } from "./path-utils.js";

const geminiSpaceAuthConfigSchema = z.object({
  ownerToken: z.string().optional(),
}).passthrough();

export type GeminiSpaceUserConfig = GeminiSpaceConfig;
export type GeminiSpaceAuthConfig = z.infer<typeof geminiSpaceAuthConfigSchema>;

export interface GeminiSpaceFiles {
  dir: string;
  configPath: string;
  authPath: string;
  configExists: boolean;
  authExists: boolean;
  config: GeminiSpaceConfig;
  auth: GeminiSpaceAuthConfig;
}

export interface GeminiSpaceConfigEdit {
  path: (string | number)[];
  value: unknown;
}

export function geminiSpaceConfigDir(env: NodeJS.ProcessEnv = process.env): string {
  return resolve(expandHomePath(env.GEMINI_SPACE_CONFIG_DIR ?? join(homedir(), ".gemini-space")));
}

export function geminiSpaceConfigPath(env: NodeJS.ProcessEnv = process.env): string {
  return join(geminiSpaceConfigDir(env), "config.jsonc");
}

export function geminiSpaceAuthPath(env: NodeJS.ProcessEnv = process.env): string {
  return join(geminiSpaceConfigDir(env), "auth.json");
}

export function loadGeminiSpaceFiles(env: NodeJS.ProcessEnv = process.env): GeminiSpaceFiles {
  const dir = geminiSpaceConfigDir(env);
  const configPath = geminiSpaceConfigPath(env);
  const authPath = geminiSpaceAuthPath(env);

  const configExists = existsSync(configPath);
  const authExists = existsSync(authPath);

  return {
    dir,
    configPath,
    authPath,
    configExists,
    authExists,
    config: configExists ? readJsoncConfig(configPath) : defaultGeminiSpaceConfig(),
    auth: authExists ? readJsonFile(authPath, geminiSpaceAuthConfigSchema) : {},
  };
}

export function writeGeminiSpaceConfig(
  config: GeminiSpaceConfigInput,
  env: NodeJS.ProcessEnv = process.env,
): string {
  const filePath = geminiSpaceConfigPath(env);
  const parsed = geminiSpaceConfigSchema.parse(config);
  atomicWrite(filePath, serializeConfig(parsed), 0o600);
  return filePath;
}

export function readGeminiSpaceConfigRaw(env: NodeJS.ProcessEnv = process.env): {
  path: string;
  raw: string;
  config: GeminiSpaceConfig;
} {
  const files = loadGeminiSpaceFiles(env);
  const raw = files.configExists
    ? readFileSync(files.configPath, "utf8")
    : serializeConfig(files.config);
  return { path: files.configPath, raw, config: files.config };
}

export function writeGeminiSpaceConfigRaw(
  rawJsonc: string,
  env: NodeJS.ProcessEnv = process.env,
): {
  path: string;
  raw: string;
  config: GeminiSpaceConfig;
} {
  const filePath = geminiSpaceConfigPath(env);
  const config = parseJsoncConfig(rawJsonc, filePath);
  const normalized = rawJsonc.endsWith("\n") ? rawJsonc : `${rawJsonc}\n`;
  atomicWrite(filePath, normalized, 0o600);
  return { path: filePath, raw: normalized, config };
}

export function setGeminiSpaceConfigValue(
  path: (string | number)[],
  value: WireInput,
  env: NodeJS.ProcessEnv = process.env,
): string {
  return setGeminiSpaceConfigValues([{ path, value }], env);
}

export function setGeminiSpaceConfigValues(
  edits: GeminiSpaceConfigEdit[],
  env: NodeJS.ProcessEnv = process.env,
): string {
  const files = loadGeminiSpaceFiles(env);
  const source = files.configExists
    ? readFileSync(files.configPath, "utf8")
    : serializeConfig(files.config);

  const updated = edits.reduce(
    (document, edit) => applyEdits(document, modify(document, edit.path, edit.value, {
      formattingOptions: { insertSpaces: true, tabSize: 2, eol: "\n" },
    })),
    source,
  );

  parseJsoncConfig(updated, files.configPath);
  atomicWrite(files.configPath, updated.endsWith("\n") ? updated : `${updated}\n`, 0o600);
  return files.configPath;
}

export function writeGeminiSpaceAuth(
  auth: GeminiSpaceAuthConfig,
  env: NodeJS.ProcessEnv = process.env,
): string {
  const filePath = geminiSpaceAuthPath(env);
  mkdirSync(geminiSpaceConfigDir(env), { recursive: true });
  writeFileSync(filePath, `${JSON.stringify(geminiSpaceAuthConfigSchema.parse(auth), null, 2)}\n`, { mode: 0o600 });
  return filePath;
}

export function generateOwnerToken(): string {
  return randomBytes(32).toString("base64url");
}

function readJsoncConfig(filePath: string): GeminiSpaceConfig {
  try {
    return parseJsoncConfig(readFileSync(filePath, "utf8"), filePath);
  } catch (error) {
    if (error instanceof GeminiSpaceConfigFileError) throw error;
    throw fileError("read", filePath, error);
  }
}

function parseJsoncConfig(source: string, filePath: string): GeminiSpaceConfig {
  const errors: ParseError[] = [];
  const value = parse(source, errors, { allowTrailingComma: true });

  if (errors.length > 0) {
    const first = errors[0]!;
    throw new GeminiSpaceConfigFileError(
      `Unable to read ${filePath}: ${printParseErrorCode(first.error)} at offset ${first.offset}`,
    );
  }

  try {
    return geminiSpaceConfigSchema.parse(value);
  } catch (error) {
    throw fileError("read", filePath, error);
  }
}

function serializeConfig(config: GeminiSpaceConfig): string {
  return `${JSON.stringify(config, null, 2)}\n`;
}

function atomicWrite(filePath: string, source: string, mode: number): void {
  mkdirSync(dirname(filePath), { recursive: true });
  const temporaryPath = join(
    dirname(filePath),
    `.${basename(filePath)}.${process.pid}.${randomBytes(8).toString("hex")}.tmp`,
  );

  try {
    writeFileSync(temporaryPath, source, { mode, flag: "wx" });
    renameSync(temporaryPath, filePath);
  } catch (error) {
    rmSync(temporaryPath, { force: true });
    throw error;
  }
}

function readJsonFile<T>(filePath: string, schema: z.ZodType<T>): T {
  try {
    return schema.parse(JSON.parse(readFileSync(filePath, "utf8")) as unknown);
  } catch (error) {
    throw fileError("read", filePath, error);
  }
}

function fileError(action: "read", filePath: string, error: WireInput): Error {
  const reason = error instanceof Error ? error.message : String(error);
  return new GeminiSpaceConfigFileError(`Unable to ${action} ${filePath}: ${reason}`);
}

class GeminiSpaceConfigFileError extends Error {}
