export interface AgyFunctionDeclaration {
  name: string;
  description?: string;
  parameters?: Record<string, unknown>;
  parametersJsonSchema?: Record<string, unknown>;
}

/**
 * Built-in `agy`-style tool declarations (trimmed for MCP without IDE-only ArtifactMetadata).
 */
export const AGY_BUILTIN_DECLARATIONS: readonly AgyFunctionDeclaration[] = [
  {
    name: "read_file",
    description:
      "Read text, image, pdf, or video file. Cap: 800 lines or 46080 bytes per call.",
    parameters: {
      type: "OBJECT",
      properties: {
        ByteOffset: {
          type: "INTEGER",
          description:
            "Byte offset into the line range. Use to continue reading when content is truncated by the byte limit.",
        },
        EndLine: {
          type: "INTEGER",
          description:
            "End line to read (inclusive). Omit to read until the end of the file, within the per-read limits.",
        },
        Path: {
          type: "STRING",
          description: "The absolute path of the file to read.",
        },
        StartLine: {
          type: "INTEGER",
          description: "Start line to read (inclusive). Omit to read from the beginning of the file.",
        },
      },
      required: ["Path"],
    },
  },
  {
    name: "write_file",
    description:
      "Create a file or append when Append=true (creates parent dirs). Fails if file exists unless Overwrite or Append is true.",
    parameters: {
      type: "OBJECT",
      properties: {
        Append: {
          type: "BOOLEAN",
          description:
            "Append Content to the end of the file (creating it if missing). Cannot combine with Overwrite=true.",
        },
        Content: {
          type: "STRING",
          description: "Full contents to write.",
        },
        Overwrite: {
          type: "BOOLEAN",
          description: "Overwrite an existing file, replacing its entire contents.",
        },
        Path: {
          type: "STRING",
          description: "Absolute path of the file to write.",
          minLength: "1",
        },
      },
      required: ["Path", "Content"],
    },
  },
  {
    name: "edit_file",
    description:
      "Edit an existing file without line numbers. Pass Target+Replacement for one change, or Edits:[{Target,Replacement}] for non-overlapping pre-call changes (atomic: any failure applies none). Target must match exact text incl. whitespace; every occurrence is replaced unless made unique with surrounding lines.",
    parameters: {
      type: "OBJECT",
      properties: {
        Edits: {
          type: "ARRAY",
          description:
            "Non-overlapping {Target, Replacement} edits against pre-call file text (atomic; use instead of Target/Replacement).",
          items: {
            type: "OBJECT",
            properties: {
              Replacement: {
                type: "STRING",
                description: "Replacement text (empty string deletes Target).",
              },
              Target: {
                type: "STRING",
                description: "Exact text to replace, incl. whitespace (replaces all occurrences).",
                minLength: "1",
              },
            },
            required: ["Target", "Replacement"],
          },
        },
        Path: {
          type: "STRING",
          description: "Absolute path of the file to modify.",
          minLength: "1",
        },
        Replacement: {
          type: "STRING",
          description: "Replacement text (empty string deletes Target). Required unless Edits is set.",
        },
        Target: {
          type: "STRING",
          description: "Exact text to replace, incl. whitespace (replaces all occurrences). Required unless Edits is set.",
        },
      },
      required: ["Path"],
    },
  },
  {
    name: "run_command",
    description:
      "Run a shell command in a new local session (Shell: zsh; cwd/env do not persist). If still running after wait timeout, continues as a background task; poll manage_task(\"status\") to inspect.",
    parameters: {
      type: "OBJECT",
      properties: {
        CommandLine: {
          type: "STRING",
          description: "Exact command line to execute.",
        },
        IsDaemon: {
          type: "BOOLEAN",
          description:
            "True for indefinite background daemons (dev servers, watchers, tunnels). Default false.",
        },
        WaitMsBeforeAsync: {
          type: "INTEGER",
          description:
            "Milliseconds to wait before backgrounding (500-10000; 5000-10000 for sync commands, 500 for background).",
        },
        toolSummary: {
          type: "STRING",
          description:
            "Brief 2-5 word noun phrase describing the command (e.g. 'Git status check', 'Unit test execution').",
        },
      },
      required: ["CommandLine", "toolSummary", "WaitMsBeforeAsync"],
    },
  },
  {
    name: "manage_task",
    description:
      "Manage background tasks: 'list', 'status' (recent logs), 'send_input', or 'kill'. Use TaskId from 'list'.",
    parameters: {
      type: "OBJECT",
      properties: {
        Action: {
          type: "STRING",
          description:
            "'list' reports the running tasks; the other actions operate on the task named in TaskId.",
          enum: ["list", "kill", "status", "send_input"],
        },
        Input: {
          type: "STRING",
          description: "Input to deliver to the task. Required for 'send_input'.",
        },
        TaskId: {
          type: "STRING",
          description: "Task to manage, as reported by 'list'. Required for 'kill', 'status' and 'send_input'.",
        },
      },
      required: ["Action"],
    },
  },
];

const DECL_BY_NAME = new Map<string, AgyFunctionDeclaration>(
  AGY_BUILTIN_DECLARATIONS.map((d) => [d.name, d]),
);

/**
 * Formats a Date as local RFC3339 with seconds precision (`Z` when UTC offset is 0),
 * matching `agy`'s `Created At` / `Completed At` header lines.
 */
export function formatAgyTimestamp(d: Date = new Date()): string {
  const pad = (n: number) => String(Math.abs(n)).padStart(2, "0");
  const offMinutes = -d.getTimezoneOffset();
  const body =
    `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}` +
    `T${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
  if (offMinutes === 0) return `${body}Z`;
  const sign = offMinutes >= 0 ? "+" : "-";
  const abs = Math.abs(offMinutes);
  return `${body}${sign}${pad(Math.floor(abs / 60))}:${pad(abs % 60)}`;
}

/**
 * Formats a Date as UTC RFC3339 with seconds precision (`YYYY-MM-DDTHH:MM:SSZ`),
 * matching `agy`'s `startTime` and `<SYSTEM_MESSAGE>` timestamps.
 */
export function formatAgyUtcTimestamp(d: Date = new Date()): string {
  return d.toISOString().replace(/\.\d{3}Z$/, "Z");
}

export class AgyToolValidationError extends Error {
  constructor(bullets: string[]) {
    super(`Encountered error in tool validation: invalid arguments:\n${bullets.map((b) => `- ${b}`).join("\n")}`);
    this.name = "AgyToolValidationError";
  }
}

export class AgyToolExecutionError extends Error {
  constructor(detail: string) {
    super(`Encountered error in tool execution: ${detail}`);
    this.name = "AgyToolExecutionError";
  }
}

function jsonTypeLabel(val: unknown): string {
  if (val === null) return "null";
  if (Array.isArray(val)) return "array";
  return typeof val;
}

function validateValueAgainstSchema(
  val: unknown,
  propSchema: Record<string, unknown>,
  ptr: string,
  bullets: string[],
): void {
  const wantType = String(propSchema.type ?? "").toLowerCase();

  if (wantType === "string") {
    if (typeof val !== "string") {
      bullets.push(`at '${ptr}': got ${jsonTypeLabel(val)}, want string`);
      return;
    }
    const minLenRaw = propSchema.minLength;
    const minLen = typeof minLenRaw === "number" ? minLenRaw : typeof minLenRaw === "string" ? Number(minLenRaw) : 0;
    if (minLen > 0 && [...val].length < minLen) {
      bullets.push(`at '${ptr}': minLength: got ${[...val].length}, want ${minLen}`);
      return;
    }
    const allowedEnum = propSchema.enum as string[] | undefined;
    if (Array.isArray(allowedEnum) && !allowedEnum.includes(val)) {
      bullets.push(`at '${ptr}': value must be one of ${allowedEnum.map((e) => `'${e}'`).join(", ")}`);
    }
  } else if (wantType === "integer") {
    if (typeof val !== "number" || !Number.isInteger(val)) {
      bullets.push(`at '${ptr}': got ${jsonTypeLabel(val)}, want integer`);
    }
  } else if (wantType === "boolean") {
    if (typeof val !== "boolean") {
      bullets.push(`at '${ptr}': got ${jsonTypeLabel(val)}, want boolean`);
    }
  } else if (wantType === "array") {
    if (!Array.isArray(val)) {
      bullets.push(`at '${ptr}': got ${jsonTypeLabel(val)}, want array`);
      return;
    }
    const items = propSchema.items as Record<string, unknown> | undefined;
    if (items) {
      val.forEach((item, index) => {
        validateValueAgainstSchema(item, items, `${ptr}/${index}`, bullets);
      });
    }
  } else if (wantType === "object") {
    if (!val || typeof val !== "object" || Array.isArray(val)) {
      bullets.push(`at '${ptr}': got ${jsonTypeLabel(val)}, want object`);
      return;
    }
    validateObjectAgainstSchema(val as Record<string, unknown>, propSchema, ptr, bullets);
  }
}

function validateObjectAgainstSchema(
  obj: Record<string, unknown>,
  schema: Record<string, unknown>,
  pathPrefix: string,
  bullets: string[],
): void {
  const properties = (schema.properties ?? {}) as Record<string, Record<string, unknown>>;
  const required = (schema.required ?? []) as string[];

  const missing = required.filter((key) => !(key in obj) || obj[key] === undefined);
  if (missing.length === 1) {
    const msg = `missing property '${missing[0]}'`;
    bullets.push(pathPrefix ? `at '${pathPrefix}': ${msg}` : msg);
  } else if (missing.length > 1) {
    const msg = `missing properties ${missing.map((k) => `'${k}'`).join(", ")}`;
    bullets.push(pathPrefix ? `at '${pathPrefix}': ${msg}` : msg);
  }

  const extras = Object.keys(obj).filter((key) => obj[key] !== undefined && !(key in properties));

  for (const [propKey, propSchema] of Object.entries(properties).sort(([a], [b]) => a.localeCompare(b))) {
    if (!(propKey in obj) || obj[propKey] === undefined) continue;
    validateValueAgainstSchema(obj[propKey], propSchema, `${pathPrefix}/${propKey}`, bullets);
  }

  if (extras.length > 0) {
    const msg = `additional properties ${extras.sort().map((k) => `'${k}'`).join(", ")} not allowed`;
    bullets.push(pathPrefix ? `at '${pathPrefix}': ${msg}` : msg);
  }
}

/**
 * Deterministically validates tool arguments against `agy 1.5.25`'s schema rules.
 */
export function validateAgyToolArgs(
  toolName: string,
  rawArgs: Record<string, unknown>,
  customDecl?: AgyFunctionDeclaration,
): void {
  const decl = customDecl ?? DECL_BY_NAME.get(toolName);
  const schema = (decl?.parameters ?? decl?.parametersJsonSchema) as Record<string, unknown> | undefined;
  if (!schema) return;

  const bullets: string[] = [];
  validateObjectAgainstSchema(rawArgs, schema, "", bullets);
  if (bullets.length > 0) {
    throw new AgyToolValidationError(bullets);
  }
}
