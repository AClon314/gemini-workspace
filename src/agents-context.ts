import { existsSync, mkdirSync, readFileSync, statSync, writeFileSync } from "node:fs";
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
    `Host: "{{hostLabel}}" ({{osName}}, {{shellName}}). Tools execute directly on the user's machine—always prefer them over the cloud sandbox for local files, Git, services, and devices.`,
    `- Files: pass absolute paths. Use read_file/edit_file/write_file for single files; batch_search/quick_outline/read_slices/apply_edits/run_checks (require absolute cwd) for multi-file ops.`,
    `- Shell: run_command waits up to {{holdSeconds}}s before backgrounding; poll manage_task("status") if needed.`,
    ...(codeModeEnabled ? [`- Code Mode: use execute to run an async JS snippet over tools.* in one round trip.`] : []),
    `- Reconnect: if this connector disconnects (e.g. after a service restart) and tools disappear on a later turn, ask the user to mention @<connector> (such as @Gemini Space) to re-attach it.`,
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

const TRUNCATION_SUFFIX = "\n…[truncated]";

/**
 * Truncates text so its estimated token count does not exceed `maxTokens`.
 */
export function truncateToTokens(text: string, maxTokens: number): string {
  if (maxTokens <= 0 || !text) return "";
  if (estimateTokens(text) <= maxTokens) return text;

  const suffixTokens = estimateTokens(TRUNCATION_SUFFIX);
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
  return text.slice(0, lo).trimEnd() + TRUNCATION_SUFFIX;
}

/**
 * Walks every directory level from filesystem root down to each configured path
 * (e.g. /pathA/pathB/pathC -> /, /pathA, /pathA/pathB, /pathA/pathB/pathC)
 * and collects every existing AGENTS.md in shallow-to-deep order.
 */
export function discoverHierarchicalAgentsFiles(
  paths: readonly string[],
  excludePaths: ReadonlySet<string> = new Set(),
): DiscoveredAgentsFile[] {
  const seen = new Set<string>(excludePaths);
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
      if (seen.has(candidate)) continue;
      seen.add(candidate);
      const content = readFileSafe(candidate);
      if (content !== null) {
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
  const maxTokens = Math.max(100, options.maxTokens ?? 600);
  const globalAgentsMode = options.globalAgentsMode ?? "inline";
  const workspaceAgentsMode = options.workspaceAgentsMode ?? "link";
  const workspaceAgentsPaths = options.workspaceAgentsPaths ?? [];
  let usedTokens = estimateTokens(baseText);

  const home = options.homeDir ?? homedir();
  const globalAgentsPath = resolve(join(home, ".agents", "AGENTS.md"));
  const exclude = new Set<string>([
    globalAgentsPath,
    ...(options.excludeFiles ?? []).map((p) => resolve(p)),
  ]);

  // 1. Global ~/.agents/AGENTS.md (none / link / inline, default inline)
  if (globalAgentsMode !== "none") {
    const content = readFileSafe(globalAgentsPath);
    if (content !== null) {
      if (globalAgentsMode === "link") {
        const block = `Global host notes: [~/.agents/AGENTS.md](${globalAgentsPath})`;
        sections.push(block);
        usedTokens += estimateTokens(block);
      } else {
        const header = `## Host Context (${globalAgentsPath})\n`;
        const remaining = Math.max(0, maxTokens - usedTokens - estimateTokens(header));
        if (remaining > 12) {
          const body = truncateToTokens(content.trim(), remaining);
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
    const files = discoverHierarchicalAgentsFiles(rawRoots, exclude);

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
            const block = `${b.header}${truncateToTokens(b.body, bodyBudget)}`;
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
