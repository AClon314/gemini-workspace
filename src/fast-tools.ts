import path from "node:path";
import type { BridgeToolCallResult } from "./agy-bridge.js";
import { runApplyEdits, type ApplyEditsInput } from "./agy-fast/tools/apply-edits.js";
import { runBatchSearch, type BatchSearchInput } from "./agy-fast/tools/batch-search.js";
import {
  runQuickOutline,
  runReadSlices,
  type QuickOutlineInput,
  type ReadSlicesInput,
} from "./agy-fast/tools/read-slices.js";
import { runChecks, type RunChecksInput } from "./agy-fast/tools/run-checks.js";
import { MCP_CALL_BUDGET_SEC } from "./agy-fast/utils/exec-utils.js";
import { cleanGeminiToolSchema } from "./schema-clean.js";

interface FastToolDefinition {
  name: string;
  description: string;
  inputSchema: Record<string, unknown>;
}

type FastResult = { text: string; isError?: boolean };

const CWD = { type: "string", description: "Absolute workspace directory (or ~/...)." };

const DEFINITIONS: FastToolDefinition[] = [
  {
    name: "batch_search",
    description:
      "Parallel search in one call: literal, regex, fuzzy paths, glob (*/{a,b}, no |), read-only git. path: abs or rel to abs cwd; glob filters text/regex; fileType: lang/ext. multiline spans lines (dot matches \\n); count/file counts lines or multiline matches. Defaults: content, caseSensitive=true, contextLines=0, maxResults=40, glob sortBy=path (mtime newest).",
    inputSchema: {
      type: "object",
      properties: {
        cwd: CWD,
        queries: {
          type: "array",
          minItems: 1,
          maxItems: 20,
          items: {
            type: "object",
            properties: {
              type: { type: "string", enum: ["text", "regex", "glob", "fuzzy", "git"] },
              pattern: { type: "string" },
              path: { type: "string" },
              glob: { type: "string" },
              multiline: { type: "boolean" },
              outputMode: { type: "string", enum: ["content", "files_with_matches", "count"] },
              fileType: { type: "string" },
              sortBy: { type: "string", enum: ["path", "mtime"] },
              caseSensitive: { type: "boolean" },
              contextLines: { type: "integer", minimum: 0, maximum: 5 },
              maxResults: { type: "integer", minimum: 1, maximum: 200 },
            },
            required: ["type", "pattern"],
          },
        },
        maxChars: { type: "integer", minimum: 500, maximum: 32768 },
      },
      required: ["cwd", "queries"],
    },
  },
  {
    name: "apply_edits",
    description: `Atomic multi-file edits. Exact target in 1-based window (all if replaceAll). Nonempty hunks XOR full-file create (overwrite allows replace). bestEffort writes valid files atomically per file, shows closest lines, skips verify on failure. dryRun=true validates only. verify runs shell cmd in cwd (max ${MCP_CALL_BUDGET_SEC}s).`,
    inputSchema: {
      type: "object",
      properties: {
        cwd: CWD,
        edits: {
          type: "array",
          minItems: 1,
          maxItems: 50,
          items: {
            type: "object",
            properties: {
              path: { type: "string" },
              hunks: {
                type: "array",
                items: {
                  type: "object",
                  properties: {
                    target: { type: "string" },
                    replacement: { type: "string" },
                    startLine: { type: "integer", minimum: 1 },
                    endLine: { type: "integer", minimum: 1 },
                    replaceAll: { type: "boolean" },
                  },
                  required: ["target", "replacement"],
                },
              },
              create: { type: "string" },
              overwrite: { type: "boolean" },
            },
            required: ["path"],
          },
        },
        dryRun: { type: "boolean" },
        bestEffort: { type: "boolean" },
        verify: { type: "string" },
        verifyTimeoutSec: { type: "integer", minimum: 1, maximum: MCP_CALL_BUDGET_SEC },
        maxVerifyChars: { type: "integer", minimum: 300, maximum: 24000 },
      },
      required: ["cwd", "edits"],
    },
  },
  {
    name: "read_slices",
    description:
      "Batch symbol outlines (TS/JS/HTML/Vue/Svelte/CSS/Py/GDScript/Go/Rust/Java/MD/JSON/YAML; <=40 files) + <=120-line slices. For >150 known lines, prefer parallel read_file(StartLine,EndLine). slices: 1-based [start,end]; lineRanges: 'path:start-end,s2-e2'.",
    inputSchema: {
      type: "object",
      properties: {
        cwd: CWD,
        outlines: { type: "array", maxItems: 40, items: { type: "string" } },
        slices: {
          type: "array",
          maxItems: 30,
          items: {
            type: "object",
            properties: {
              path: { type: "string" },
              ranges: {
                type: "array",
                minItems: 1,
                items: { type: "array", minItems: 2, maxItems: 2, items: { type: "integer", minimum: 1 } },
              },
            },
            required: ["path", "ranges"],
          },
        },
        lineRanges: { type: "array", maxItems: 30, items: { type: "string" } },
        maxChars: { type: "integer", minimum: 1000, maximum: 32768 },
      },
      required: ["cwd"],
    },
  },
  {
    name: "quick_outline",
    description:
      "Symbol/section line-range outlines for large files (same languages as read_slices; <=40 files) before ranged read_file(StartLine,EndLine).",
    inputSchema: {
      type: "object",
      properties: {
        cwd: CWD,
        paths: { type: "array", minItems: 1, maxItems: 40, items: { type: "string" } },
        maxChars: { type: "integer", minimum: 1000, maximum: 32768 },
      },
      required: ["cwd", "paths"],
    },
  },
  {
    name: "run_checks",
    description: `Run >=2 independent non-interactive shell commands concurrently. outputMode: 'compact' (default: hide passing logs) or 'full'. concurrency=4. Shared ${MCP_CALL_BUDGET_SEC}s budget; unstarted commands are skipped (use run_command for longer jobs). command.cwd overrides cwd; name labels output.`,
    inputSchema: {
      type: "object",
      properties: {
        cwd: CWD,
        commands: {
          type: "array",
          minItems: 1,
          maxItems: 12,
          items: {
            type: "object",
            properties: {
              name: { type: "string" },
              command: { type: "string" },
              cwd: { type: "string" },
              timeoutSec: { type: "integer", minimum: 1, maximum: MCP_CALL_BUDGET_SEC },
            },
            required: ["command"],
          },
        },
        concurrency: { type: "integer", minimum: 1, maximum: 8 },
        timeoutSec: { type: "integer", minimum: 1, maximum: MCP_CALL_BUDGET_SEC },
        outputMode: { type: "string", enum: ["compact", "full"] },
        maxChars: { type: "integer", minimum: 500, maximum: 32768 },
      },
      required: ["cwd", "commands"],
    },
  },
];

const RUNNERS: Record<string, (args: Record<string, unknown>) => Promise<FastResult>> = {
  batch_search: (args) => runBatchSearch(args as unknown as BatchSearchInput),
  apply_edits: (args) => runApplyEdits(args as unknown as ApplyEditsInput),
  read_slices: (args) => runReadSlices(args as unknown as ReadSlicesInput),
  quick_outline: (args) => runQuickOutline(args as unknown as QuickOutlineInput),
  run_checks: (args) => runChecks(args as unknown as RunChecksInput),
};

let cachedFastDefinitions: FastToolDefinition[] | undefined;

export function fastToolDefinitions(): FastToolDefinition[] {
  cachedFastDefinitions ??= DEFINITIONS.map((d) => ({ ...d, inputSchema: cleanGeminiToolSchema(d.inputSchema) }));
  return cachedFastDefinitions;
}

export function isFastTool(name: string): boolean {
  return Object.hasOwn(RUNNERS, name);
}

export async function callFastTool(
  name: string,
  rawArgs: Record<string, unknown> | undefined,
): Promise<BridgeToolCallResult> {
  const args = rawArgs ?? {};
  const run = RUNNERS[name];
  if (!run) return errorResult(`Unknown tool: ${name}`);

  const cwd = typeof args.cwd === "string" ? args.cwd.trim() : "";
  if (!cwd || !(path.isAbsolute(cwd) || cwd === "~" || cwd.startsWith("~/"))) {
    return errorResult(`Error: 'cwd' must be an absolute workspace path (received ${JSON.stringify(args.cwd ?? null)}).`);
  }

  const res = await run({ ...args, cwd });
  return res.isError
    ? { content: [{ type: "text", text: res.text }], isError: true }
    : { content: [{ type: "text", text: res.text }] };
}

function errorResult(text: string): BridgeToolCallResult {
  return { content: [{ type: "text", text }], isError: true };
}
