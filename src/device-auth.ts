import { createHash, createPublicKey, randomBytes, verify } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, statSync, writeFileSync } from "node:fs";
import { homedir } from "node:os";
import { dirname, join } from "node:path";

export interface AuthorizedDevice {
  keyId: string;
  label: string;
  publicKeyPem: string;
  createdAt: string;
  revoked?: boolean;
}

interface AuthorizedDevicesFile {
  version: 1;
  devices: AuthorizedDevice[];
}

interface PendingChallenge {
  challengeId: string;
  keyId: string;
  nonce: string;
  expiresAt: number;
}

interface DeviceSession {
  token: string;
  keyId: string;
  label: string;
  expiresAt: number;
}

const CHALLENGE_TTL_MS = 60_000;
const DEVICE_SESSION_TTL_MS = 24 * 60 * 60 * 1_000;
const MAX_PENDING_CHALLENGES = 128;

export function defaultAuthorizedDevicesPath(): string {
  return join(homedir(), ".gemini-space", "authorized_devices.json");
}

export function computeKeyIdFromPem(publicKeyPem: string): string {
  const der = createPublicKey(publicKeyPem).export({ type: "spki", format: "der" });
  return createHash("sha256").update(der).digest("hex").slice(0, 16);
}

export function buildChallengeSigningPayload(
  challengeId: string,
  nonce: string,
  keyId: string,
): string {
  return `gemini-trace-auth-v1\n${challengeId}\n${nonce}\n${keyId}`;
}

export function addAuthorizedDevice(
  filePath: string,
  publicKeyPem: string,
  label: string,
): AuthorizedDevice {
  const normalizedPem = publicKeyPem.trim() + "\n";
  const keyId = computeKeyIdFromPem(normalizedPem);
  const devices = loadDevicesFromDisk(filePath);
  const now = new Date().toISOString();
  const entry: AuthorizedDevice = {
    keyId,
    label: label.trim() || `device-${keyId.slice(0, 6)}`,
    publicKeyPem: normalizedPem,
    createdAt: now,
    revoked: false,
  };
  const next = devices.filter((d) => d.keyId !== keyId);
  next.push(entry);
  mkdirSync(dirname(filePath), { recursive: true });
  const payload: AuthorizedDevicesFile = { version: 1, devices: next };
  writeFileSync(filePath, `${JSON.stringify(payload, null, 2)}\n`, { mode: 0o600 });
  return entry;
}

function loadDevicesFromDisk(filePath: string): AuthorizedDevice[] {
  if (!existsSync(filePath)) return [];
  try {
    const parsed = JSON.parse(readFileSync(filePath, "utf8")) as Partial<AuthorizedDevicesFile>;
    if (!Array.isArray(parsed.devices)) return [];
    return parsed.devices.filter(
      (d): d is AuthorizedDevice =>
        Boolean(d) &&
        typeof d.keyId === "string" &&
        typeof d.publicKeyPem === "string" &&
        d.keyId.length > 0 &&
        d.publicKeyPem.includes("BEGIN PUBLIC KEY"),
    );
  } catch {
    return [];
  }
}

export class DeviceAuthManager {
  private readonly filePath: string;
  private cachedMtimeMs = -1;
  private cachedDevices = new Map<string, AuthorizedDevice>();
  private readonly challenges = new Map<string, PendingChallenge>();
  private readonly sessions = new Map<string, DeviceSession>();

  constructor(filePath: string = defaultAuthorizedDevicesPath()) {
    this.filePath = filePath;
  }

  private refreshDevicesIfNeeded(): void {
    if (!existsSync(this.filePath)) {
      this.cachedDevices.clear();
      this.cachedMtimeMs = -1;
      return;
    }
    try {
      const mtimeMs = statSync(this.filePath).mtimeMs;
      if (mtimeMs === this.cachedMtimeMs) return;
      const list = loadDevicesFromDisk(this.filePath);
      const next = new Map<string, AuthorizedDevice>();
      for (const dev of list) {
        if (!dev.revoked) {
          next.set(dev.keyId, dev);
        }
      }
      this.cachedDevices = next;
      this.cachedMtimeMs = mtimeMs;
    } catch {
      // Keep previous cache on transient read error
    }
  }

  private pruneExpired(now: number): void {
    for (const [id, ch] of this.challenges) {
      if (ch.expiresAt <= now) this.challenges.delete(id);
    }
    for (const [tok, sess] of this.sessions) {
      if (sess.expiresAt <= now) this.sessions.delete(tok);
    }
  }

  createChallenge(keyId: string): { challengeId: string; nonce: string; expiresAt: number } | null {
    this.refreshDevicesIfNeeded();
    const device = this.cachedDevices.get(keyId.trim());
    if (!device || device.revoked) {
      return null;
    }
    const now = Date.now();
    this.pruneExpired(now);
    if (this.challenges.size >= MAX_PENDING_CHALLENGES) {
      const oldestKey = this.challenges.keys().next().value;
      if (oldestKey) this.challenges.delete(oldestKey);
    }
    const challengeId = randomBytes(16).toString("hex");
    const nonce = randomBytes(32).toString("base64url");
    const expiresAt = now + CHALLENGE_TTL_MS;
    this.challenges.set(challengeId, {
      challengeId,
      keyId: device.keyId,
      nonce,
      expiresAt,
    });
    return { challengeId, nonce, expiresAt };
  }

  verifyChallenge(
    challengeId: string,
    keyId: string,
    signatureBase64: string,
  ): DeviceSession | null {
    this.refreshDevicesIfNeeded();
    const now = Date.now();
    this.pruneExpired(now);

    const pending = this.challenges.get(challengeId);
    if (!pending) return null;
    // Single-use: consume immediately to prevent replay
    this.challenges.delete(challengeId);
    if (pending.expiresAt <= now || pending.keyId !== keyId.trim()) {
      return null;
    }

    const device = this.cachedDevices.get(pending.keyId);
    if (!device || device.revoked) return null;

    let sigBuf: Buffer;
    try {
      sigBuf = Buffer.from(signatureBase64.trim(), "base64");
      if (sigBuf.length === 0) return null;
    } catch {
      return null;
    }

    const payload = buildChallengeSigningPayload(pending.challengeId, pending.nonce, pending.keyId);
    const payloadBuf = Buffer.from(payload, "utf8");
    let ok = false;
    try {
      const pubKey = createPublicKey(device.publicKeyPem);
      ok = verify("sha256", payloadBuf, pubKey, sigBuf);
      if (!ok && sigBuf.length === 64) {
        // Browser WebCrypto ECDSA P-256 produces raw IEEE P1363 (r || s, 64 bytes)
        ok = verify("sha256", payloadBuf, { key: pubKey, dsaEncoding: "ieee-p1363" }, sigBuf);
      }
    } catch {
      ok = false;
    }
    if (!ok) return null;

    const token = `gt_${randomBytes(32).toString("base64url")}`;
    const session: DeviceSession = {
      token,
      keyId: device.keyId,
      label: device.label,
      expiresAt: now + DEVICE_SESSION_TTL_MS,
    };
    this.sessions.set(token, session);
    return session;
  }

  validateSessionToken(token: string): boolean {
    if (!token.startsWith("gt_")) return false;
    this.refreshDevicesIfNeeded();
    const sess = this.sessions.get(token);
    if (!sess) return false;
    if (sess.expiresAt <= Date.now()) {
      this.sessions.delete(token);
      return false;
    }
    // Immediate revocation check: if device was removed/revoked from authorized_devices.json, reject
    if (!this.cachedDevices.has(sess.keyId)) {
      this.sessions.delete(token);
      return false;
    }
    return true;
  }

  getSessionKeyId(token: string): string | null {
    if (!this.validateSessionToken(token)) return null;
    return this.sessions.get(token)?.keyId ?? null;
  }

  listDevices(): Array<{ keyId: string; label: string; createdAt: string }> {
    this.refreshDevicesIfNeeded();
    return [...this.cachedDevices.values()].map((d) => ({
      keyId: d.keyId,
      label: d.label,
      createdAt: d.createdAt || (d as unknown as { addedAt?: string }).addedAt || "",
    }));
  }

  revokeDevice(keyId: string): boolean {
    const target = keyId.trim();
    if (!target) return false;
    const current = loadDevicesFromDisk(this.filePath);
    const next = current.filter((d) => d.keyId !== target);
    if (next.length === current.length) {
      return false;
    }
    mkdirSync(dirname(this.filePath), { recursive: true });
    const payload: AuthorizedDevicesFile = { version: 1, devices: next };
    writeFileSync(this.filePath, `${JSON.stringify(payload, null, 2)}\n`, { mode: 0o600 });
    this.cachedMtimeMs = -1;
    this.refreshDevicesIfNeeded();
    for (const [tok, sess] of this.sessions) {
      if (sess.keyId === target) this.sessions.delete(tok);
    }
    for (const [id, ch] of this.challenges) {
      if (ch.keyId === target) this.challenges.delete(id);
    }
    return true;
  }

  revokeSessionToken(token: string): void {
    this.sessions.delete(token);
  }
}
