#!/usr/bin/env node
/**
 * Manage SSH-style trusted device public keys in ~/.gemini-workspace/authorized_devices.json.
 *
 * Usage:
 *   node scripts/trust-device.mjs list
 *   node scripts/trust-device.mjs add --label "My Phone" --pem-file pub.pem
 *   node scripts/trust-device.mjs add --label "My Phone" --spki-b64 <base64-spki-der>
 *   cat pub.pem | node scripts/trust-device.mjs add --label "My Phone"
 *   node scripts/trust-device.mjs revoke <keyId>
 */
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const DEFAULT_PATH = path.join(os.homedir(), ".gemini-workspace", "authorized_devices.json");

function parseArgs(argv) {
  const args = { _: [] };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a.startsWith("--")) {
      const key = a.slice(2);
      const val = argv[i + 1] && !argv[i + 1].startsWith("--") ? argv[++i] : "true";
      args[key] = val;
    } else {
      args._.push(a);
    }
  }
  return args;
}

function spkiB64ToPem(b64) {
  const clean = b64.replace(/\s+/g, "");
  const lines = clean.match(/.{1,64}/g) ?? [];
  return `-----BEGIN PUBLIC KEY-----\n${lines.join("\n")}\n-----END PUBLIC KEY-----\n`;
}

function computeKeyIdFromPem(pem) {
  const keyObj = crypto.createPublicKey(pem);
  const der = keyObj.export({ type: "spki", format: "der" });
  return crypto.createHash("sha256").update(der).digest("hex").slice(0, 16);
}

function loadStore(filePath) {
  if (!fs.existsSync(filePath)) return { devices: [] };
  const parsed = JSON.parse(fs.readFileSync(filePath, "utf8"));
  return { devices: Array.isArray(parsed?.devices) ? parsed.devices : [] };
}

function saveStore(filePath, store) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true, mode: 0o700 });
  fs.writeFileSync(filePath, JSON.stringify(store, null, 2) + "\n", { mode: 0o600 });
}

const args = parseArgs(process.argv.slice(2));
const cmd = args._[0] ?? "list";
const filePath = args.file ?? DEFAULT_PATH;

if (cmd === "list") {
  const store = loadStore(filePath);
  if (store.devices.length === 0) {
    console.log(`No authorized devices in ${filePath}`);
  } else {
    for (const d of store.devices) {
      console.log(`${d.keyId}  ${d.label || "(unlabeled)"}  added=${d.addedAt || "unknown"}`);
    }
  }
} else if (cmd === "add") {
  let pem = "";
  if (args["spki-b64"]) {
    pem = spkiB64ToPem(args["spki-b64"]);
  } else if (args["pem-file"]) {
    pem = fs.readFileSync(args["pem-file"], "utf8");
  } else if (!process.stdin.isTTY) {
    pem = fs.readFileSync(0, "utf8");
  } else {
    console.error("Error: provide --spki-b64, --pem-file, or pipe PEM on stdin.");
    process.exit(1);
  }
  const keyId = computeKeyIdFromPem(pem);
  const label = args.label || "Android Device";
  const store = loadStore(filePath);
  const now = new Date().toISOString();
  const idx = store.devices.findIndex((d) => d.keyId === keyId);
  const entry = { keyId, label, publicKeyPem: pem.trim(), addedAt: now };
  if (idx >= 0) {
    store.devices[idx] = entry;
  } else {
    store.devices.push(entry);
  }
  saveStore(filePath, store);
  console.log(`Trusted device registered: keyId=${keyId} label="${label}" file=${filePath}`);
} else if (cmd === "revoke") {
  const targetId = args._[1];
  if (!targetId) {
    console.error("Usage: node scripts/trust-device.mjs revoke <keyId>");
    process.exit(1);
  }
  const store = loadStore(filePath);
  const before = store.devices.length;
  store.devices = store.devices.filter((d) => d.keyId !== targetId);
  saveStore(filePath, store);
  console.log(before === store.devices.length ? `Key ID not found: ${targetId}` : `Revoked device: ${targetId}`);
} else {
  console.error(`Unknown command: ${cmd}. Use list | add | revoke.`);
  process.exit(1);
}
