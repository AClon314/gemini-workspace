#!/usr/bin/env node
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const localesDir = path.resolve(__dirname, "../locales");
const KEY_RE = /^[a-z0-9]+(\.[a-z0-9_]+)+$/;
const PLACEHOLDER_RE = /\{([a-zA-Z0-9_]+)\}/g;

function extractPlaceholders(str) {
  const out = new Set();
  for (const m of str.matchAll(PLACEHOLDER_RE)) {
    out.add(m[1]);
  }
  return [...out].sort();
}

const files = fs.readdirSync(localesDir).filter((f) => f.endsWith(".json")).sort();
if (!files.includes("en.json")) {
  console.error("Missing canonical locales/en.json");
  process.exit(1);
}

const base = JSON.parse(fs.readFileSync(path.join(localesDir, "en.json"), "utf8"));
const baseKeys = Object.keys(base).sort();
let errors = 0;

for (const key of baseKeys) {
  if (!KEY_RE.test(key)) {
    console.error(`[en.json] Invalid key format: "${key}"`);
    errors++;
  }
  if (typeof base[key] !== "string" || base[key].trim().length === 0) {
    console.error(`[en.json] Empty or non-string value for "${key}"`);
    errors++;
  }
}

for (const file of files) {
  if (file === "en.json") continue;
  const data = JSON.parse(fs.readFileSync(path.join(localesDir, file), "utf8"));
  const keys = Object.keys(data).sort();
  const baseSet = new Set(baseKeys);
  const keySet = new Set(keys);

  for (const k of baseKeys) {
    if (!keySet.has(k)) {
      console.error(`[${file}] Missing key: "${k}"`);
      errors++;
      continue;
    }
    if (typeof data[k] !== "string" || data[k].trim().length === 0) {
      console.error(`[${file}] Empty or non-string value for "${k}"`);
      errors++;
      continue;
    }
    const basePh = extractPlaceholders(base[k]).join(",");
    const targetPh = extractPlaceholders(data[k]).join(",");
    if (basePh !== targetPh) {
      console.error(`[${file}] Placeholder mismatch for "${k}": expected {${basePh}}, got {${targetPh}}`);
      errors++;
    }
  }

  for (const k of keys) {
    if (!baseSet.has(k)) {
      console.error(`[${file}] Extra key not in en.json: "${k}"`);
      errors++;
    }
  }
}

if (errors > 0) {
  console.error(`i18n parity check failed with ${errors} error(s).`);
  process.exit(1);
}
console.log(`i18n parity OK: ${files.length} locales, ${baseKeys.length} keys verified.`);
