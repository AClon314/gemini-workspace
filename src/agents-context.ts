import { createHash } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, realpathSync, statSync, writeFileSync } from "node:fs";
import { homedir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { estimateTokens } from "./activity-store.js";
import type { AgentsInjectionMode } from "./config-schema.js";
import { expandHomePath } from "./path-utils.js";

export const DEFAULT_BASE_INSTRUCTIONS_FILE = "~/.gemini-space/AGENTS.md";

export interface BaseInstructionsVars {
  hostLabel: string;
  osName: string;
  shellName: string;
  holdSeconds: number;
}

export interface AgentsInstructionsOptions {
  baseFile?: string;
  autoSeedBaseFile?: boolean;
  maxTokens?: number;
  globalAgentsMode?: AgentsInjectionMode;
  workspaceAgentsMode?: AgentsInjectionMode;
  workspaceAgentsPaths?: readonly string[];
  excludeFiles?: readonly string[];
  fallbackWorkspace: string;
  homeDir?: string;
}

export function buildDefaultBaseInstructionsTemplate(codeModeEnabled: boolean): string {
  const lines = [
    `Host: "{{hostLabel}}" ({{osName}}, {{shellName}}). Prefer these local tools over the cloud sandbox for local files, Git, services, and devices.`,
    `- Files: pass absolute paths (cwd included). Single-file: read_file/edit_file/write_file. Multi-file: batch_search/quick_outline/read_slices/apply_edits/run_checks (output cap: 24000 chars / 32768B UTF-8).`,
    `- Shell: run_command waits <= {{holdSeconds}}s before backgrounding; poll manage_task("status") if needed.`,
    ...(codeModeEnabled ? [`- Code Mode: execute runs async JS over tools.* in one round trip.`] : []),
    `- Reconnect: if tools disappear after a restart, ask the user to mention @<connector> to re-attach.`,
  ];
  return `${lines.join("\n")}\n`;
}

export function renderBaseInstructionsTemplate(
  template: string,
  vars: BaseInstructionsVars,
): string {
  return template
    .replaceAll("{{hostLabel}}", vars.hostLabel)
    .replaceAll("{{osName}}", vars.osName)
    .replaceAll("{{shellName}}", vars.shellName)
    .replaceAll("{{holdSeconds}}", String(vars.holdSeconds))
    .trim();
}

export function resolveBaseInstructionsPath(
  baseFile?: string,
  homeDir?: string,
): string {
  const raw = baseFile?.trim() || DEFAULT_BASE_INSTRUCTIONS_FILE;
  if (homeDir && raw.startsWith("~/")) {
    return resolve(join(homeDir, raw.slice(2)));
  }
  return resolve(expandHomePath(raw));
}

export function loadOrSeedBaseInstructions(options: {
  baseFile?: string;
  homeDir?: string;
  codeModeEnabled: boolean;
  vars: BaseInstructionsVars;
  autoSeed?: boolean;
}): { path: string; text: string } {
  const filePath = resolveBaseInstructionsPath(options.baseFile, options.homeDir);
  const existing = readFileSafe(filePath);
  if (existing !== null) {
    return {
      path: filePath,
      text: renderBaseInstructionsTemplate(existing, options.vars),
    };
  }

  const defaultTemplate = buildDefaultBaseInstructionsTemplate(options.codeModeEnabled);
  if (options.autoSeed !== false) {
    try {
      mkdirSync(dirname(filePath), { recursive: true });
      if (!existsSync(filePath)) {
        writeFileSync(filePath, defaultTemplate, "utf8");
      }
    } catch {
      // Read-only or restricted home dir; fall back cleanly to built-in template
    }
  }
  return {
    path: filePath,
    text: renderBaseInstructionsTemplate(defaultTemplate, options.vars),
  };
}

export interface DiscoveredAgentsFile {
  path: string;
  content: string;
}

/**
 * Deduplicates AGENTS.md files by:
 * 1. Exact resolved path
 * 2. Symlink canonical target (`realpathSync`)
 * 3. Hardlink identity (`dev:ino`)
 * 4. Normalized content SHA-256 hash (catches copied files)
 */
export class AgentsFileDeduplicator {
  private readonly seenPaths = new Set<string>();
  private readonly seenRealPaths = new Set<string>();
  private readonly seenInodes = new Set<string>();
  private readonly seenHashes = new Set<string>();

  markPathOnly(filePath: string): void {
    this.seenPaths.add(resolve(filePath));
  }

  markFile(filePath: string, preloadedContent?: string | null): void {
    const abs = resolve(filePath);
    this.seenPaths.add(abs);
    const id = inspectFileIdentity(abs);
    if (id.realPath) this.seenRealPaths.add(id.realPath);
    if (id.inodeKey) this.seenInodes.add(id.inodeKey);
    const content = preloadedContent !== undefined ? preloadedContent : readFileSafe(abs);
    if (content !== null) {
      this.seenHashes.add(hashAgentsContent(content));
    }
  }

  tryClaim(filePath: string, content: string): boolean {
    const abs = resolve(filePath);
    if (this.seenPaths.has(abs)) return false;

    const id = inspectFileIdentity(abs);
    if (id.realPath && this.seenRealPaths.has(id.realPath)) return false;
    if (id.inodeKey && this.seenInodes.has(id.inodeKey)) return false;

    const hash = hashAgentsContent(content);
    if (this.seenHashes.has(hash)) return false;

    this.seenPaths.add(abs);
    if (id.realPath) this.seenRealPaths.add(id.realPath);
    if (id.inodeKey) this.seenInodes.add(id.inodeKey);
    this.seenHashes.add(hash);
    return true;
  }
}

function inspectFileIdentity(filePath: string): { realPath?: string; inodeKey?: string } {
  let realPath: string | undefined;
  let inodeKey: string | undefined;
  try {
    realPath = realpathSync(filePath);
  } catch {
    // ignore
  }
  try {
    const st = statSync(filePath);
    if (st.isFile() && st.ino > 0) {
      inodeKey = `${st.dev}:${st.ino}`;
    }
  } catch {
    // ignore
  }
  return { realPath, inodeKey };
}

function hashAgentsContent(content: string): string {
  const normalized = content.replace(/\r\n/g, "\n").trim();
  return createHash("sha256").update(normalized, "utf8").digest("hex");
}

const TRUNCATION_SUFFIX = "\n…[truncated]";

/**
 * Truncates text so its estimated token count does not exceed `maxTokens`.
 */
export function truncateToTokens(text: string, maxTokens: number, sourcePath?: string): string {
  if (maxTokens <= 0 || !text) return "";
  if (estimateTokens(text) <= maxTokens) return text;

  const suffix = sourcePath
    ? `\n…[truncated; call read_file("${sourcePath}") for full text]`
    : TRUNCATION_SUFFIX;
  const suffixTokens = estimateTokens(suffix);
  const budget = Math.max(1, maxTokens - suffixTokens);

  let lo = 0;
  let hi = text.length;
  while (lo < hi) {
    const mid = Math.ceil((lo + hi) / 2);
    if (estimateTokens(text.slice(0, mid)) <= budget) {
      lo = mid;
    } else {
      hi = mid - 1;
    }
  }
  return text.slice(0, lo).trimEnd() + suffix;
}

/**
 * Walks every directory level from filesystem root down to each configured path
 * (e.g. /pathA/pathB/pathC -> /, /pathA, /pathA/pathB, /pathA/pathB/pathC)
 * and collects every existing AGENTS.md in shallow-to-deep order.
 */
export function discoverHierarchicalAgentsFiles(
  paths: readonly string[],
  excludePaths: ReadonlySet<string> = new Set(),
  deduplicator?: AgentsFileDeduplicator,
): DiscoveredAgentsFile[] {
  const dedup = deduplicator ?? new AgentsFileDeduplicator();
  if (!deduplicator) {
    for (const excluded of excludePaths) {
      dedup.markFile(excluded);
    }
  } else {
    for (const excluded of excludePaths) {
      dedup.markPathOnly(excluded);
    }
  }
  const visitedCandidates = new Set<string>();
  const found: DiscoveredAgentsFile[] = [];

  for (const rawPath of paths) {
    const trimmed = rawPath.trim();
    if (!trimmed) continue;
    const targetDir = resolve(expandHomePath(trimmed));

    const chain: string[] = [];
    let curr = targetDir;
    while (true) {
      chain.push(curr);
      const parent = dirname(curr);
      if (parent === curr) break;
      curr = parent;
    }
    chain.reverse(); // shallowest -> deepest

    for (const dir of chain) {
      const candidate = join(dir, "AGENTS.md");
      if (visitedCandidates.has(candidate)) continue;
      visitedCandidates.add(candidate);
      const content = readFileSafe(candidate);
      if (content !== null && dedup.tryClaim(candidate, content)) {
        found.push({ path: candidate, content });
      }
    }
  }

  return found;
}

export function buildAgentsSections(
  baseText: string,
  options: AgentsInstructionsOptions,
): string[] {
  const sections: string[] = [];
  const maxTokens = Math.max(100, options.maxTokens ?? 2000);
  const globalAgentsMode = options.globalAgentsMode ?? "inline";
  const workspaceAgentsMode = options.workspaceAgentsMode ?? "link";
  const workspaceAgentsPaths = options.workspaceAgentsPaths ?? [];
  let usedTokens = estimateTokens(baseText);

  const home = options.homeDir ?? homedir();
  const globalAgentsPath = resolve(join(home, ".agents", "AGENTS.md"));
  const dedup = new AgentsFileDeduplicator();
  for (const excluded of options.excludeFiles ?? []) {
    dedup.markFile(excluded);
  }
  const exclude = new Set<string>([
    globalAgentsPath,
    ...(options.excludeFiles ?? []).map((p) => resolve(p)),
  ]);

  // 1. Global ~/.agents/AGENTS.md (none / link / inline, default inline)
  if (globalAgentsMode !== "none") {
    const content = readFileSafe(globalAgentsPath);
    if (content !== null && dedup.tryClaim(globalAgentsPath, content)) {
      if (globalAgentsMode === "link") {
        const block = `Global host notes: [~/.agents/AGENTS.md](${globalAgentsPath})`;
        sections.push(block);
        usedTokens += estimateTokens(block);
      } else {
        const header = `## Host Context (${globalAgentsPath})\n`;
        const remaining = Math.max(0, maxTokens - usedTokens - estimateTokens(header));
        if (remaining > 12) {
          const body = truncateToTokens(content.trim(), remaining, globalAgentsPath);
          const block = `${header}${body}`;
          sections.push(block);
          usedTokens += estimateTokens(block);
        }
      }
    }
  }

  // 2. Hierarchical path AGENTS.md (none / link / inline, default link)
  if (workspaceAgentsMode !== "none") {
    const rawRoots = workspaceAgentsPaths.length > 0
      ? workspaceAgentsPaths
      : [options.fallbackWorkspace];
    const files = discoverHierarchicalAgentsFiles(rawRoots, exclude, dedup);

    if (files.length > 0) {
      if (workspaceAgentsMode === "link") {
        const lines = [
          "Workspace AGENTS.md (read with read_file when working under these paths):",
          ...files.map((f) => `- [${f.path}](${f.path})`),
        ];
        const block = lines.join("\n");
        sections.push(block);
        usedTokens += estimateTokens(block);
      } else {
        // Inline mode: if total exceeds remaining tokens, equally divide remaining tokens across each file
        const remaining = Math.max(0, maxTokens - usedTokens);
        const rawBlocks = files.map((f) => ({
          path: f.path,
          header: `## AGENTS.md (${f.path})\n`,
          body: f.content.trim(),
        }));
        const totalNeeded = rawBlocks.reduce(
          (sum, b) => sum + estimateTokens(`${b.header}${b.body}`),
          0,
        );

        if (totalNeeded <= remaining) {
          for (const b of rawBlocks) {
            const block = `${b.header}${b.body}`;
            sections.push(block);
            usedTokens += estimateTokens(block);
          }
        } else if (remaining > 0) {
          const perFileBudget = Math.floor(remaining / rawBlocks.length);
          for (const b of rawBlocks) {
            const headerTokens = estimateTokens(b.header);
            const bodyBudget = Math.max(8, perFileBudget - headerTokens);
            const block = `${b.header}${truncateToTokens(b.body, bodyBudget, b.path)}`;
            sections.push(block);
            usedTokens += estimateTokens(block);
          }
        }
      }
    }
  }

  return sections;
}

function readFileSafe(filePath: string): string | null {
  try {
    if (!existsSync(filePath) || !statSync(filePath).isFile()) return null;
    const text = readFileSync(filePath, "utf8");
    return text.trim().length > 0 ? text : null;
  } catch {
    return null;
  }
}
