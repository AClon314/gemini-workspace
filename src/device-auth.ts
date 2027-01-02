import { createHash, createPublicKey, randomBytes, randomInt, verify } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, statSync, writeFileSync } from "node:fs";
import { homedir } from "node:os";
import { dirname, join } from "node:path";

export interface DeviceLoginMetadata {
  ip?: string;
  userAgent?: string;
  origin?: string;
}

export interface AuthorizedDevice {
  keyId: string;
  label: string;
  publicKeyPem: string;
  createdAt: string;
  revoked?: boolean;
  lastLoginAt?: string;
  lastLoginIp?: string;
  lastUserAgent?: string;
  lastOrigin?: string;
  loginCount?: number;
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

interface PendingPairingCode {
  code: string;
  expiresAt: number;
  failedAttempts: number;
}

const CHALLENGE_TTL_MS = 60_000;
const DEVICE_SESSION_TTL_MS = 24 * 60 * 60 * 1_000;
const MAX_PENDING_CHALLENGES = 128;
const PAIRING_CODE_TTL_MS = 3 * 60 * 1_000;
const MAX_PAIRING_CODES = 8;
const MAX_PAIRING_FAILURES = 5;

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

export function buildPairingSigningPayload(code: string, keyId: string): string {
  return `gemini-trace-pair-v1\n${code}\n${keyId}`;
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
  private readonly pairingCodes = new Map<string, PendingPairingCode>();
  private pairingGlobalFailures = 0;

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
    for (const [code, entry] of this.pairingCodes) {
      if (entry.expiresAt <= now) this.pairingCodes.delete(code);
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
    meta?: DeviceLoginMetadata,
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

    this.recordLoginAudit(device.keyId, meta);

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

  listDevices(): Array<{
    keyId: string;
    label: string;
    createdAt: string;
    lastLoginAt?: string;
    lastLoginIp?: string;
    lastUserAgent?: string;
    lastOrigin?: string;
    loginCount: number;
  }> {
    this.refreshDevicesIfNeeded();
    return [...this.cachedDevices.values()].map((d) => ({
      keyId: d.keyId,
      label: d.label,
      createdAt: d.createdAt || (d as unknown as { addedAt?: string }).addedAt || "",
      lastLoginAt: d.lastLoginAt,
      lastLoginIp: d.lastLoginIp,
      lastUserAgent: d.lastUserAgent,
      lastOrigin: d.lastOrigin,
      loginCount: typeof d.loginCount === "number" && Number.isFinite(d.loginCount) ? d.loginCount : 0,
    }));
  }

  private recordLoginAudit(keyId: string, meta?: DeviceLoginMetadata): void {
    const nowIso = new Date().toISOString();
    const ip = meta?.ip?.trim().slice(0, 80) || undefined;
    const ua = meta?.userAgent?.trim().slice(0, 180) || undefined;
    const origin = meta?.origin?.trim().slice(0, 120) || undefined;

    const cached = this.cachedDevices.get(keyId);
    if (cached) {
      cached.lastLoginAt = nowIso;
      if (ip) cached.lastLoginIp = ip;
      if (ua) cached.lastUserAgent = ua;
      if (origin) cached.lastOrigin = origin;
      cached.loginCount = (typeof cached.loginCount === "number" ? cached.loginCount : 0) + 1;
    }

    try {
      const current = loadDevicesFromDisk(this.filePath);
      const target = current.find((d) => d.keyId === keyId);
      if (!target) return;
      target.lastLoginAt = nowIso;
      if (ip) target.lastLoginIp = ip;
      if (ua) target.lastUserAgent = ua;
      if (origin) target.lastOrigin = origin;
      target.loginCount = (typeof target.loginCount === "number" ? target.loginCount : 0) + 1;
      mkdirSync(dirname(this.filePath), { recursive: true });
      const payload: AuthorizedDevicesFile = { version: 1, devices: current };
      writeFileSync(this.filePath, `${JSON.stringify(payload, null, 2)}\n`, { mode: 0o600 });
      this.cachedMtimeMs = statSync(this.filePath).mtimeMs;
    } catch {
      // Best-effort audit persistence; never block login if disk write fails
    }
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

  createPairingCode(ttlMs: number = PAIRING_CODE_TTL_MS): {
    code: string;
    expiresAt: number;
    ttlSeconds: number;
  } {
    const now = Date.now();
    this.pruneExpired(now);
    while (this.pairingCodes.size >= MAX_PAIRING_CODES) {
      const oldest = this.pairingCodes.keys().next().value;
      if (oldest) this.pairingCodes.delete(oldest);
      else break;
    }
    let code = "";
    for (let i = 0; i < 16; i += 1) {
      const candidate = String(randomInt(0, 1_000_000)).padStart(6, "0");
      if (!this.pairingCodes.has(candidate)) {
        code = candidate;
        break;
      }
    }
    if (!code) {
      code = String(randomInt(0, 1_000_000)).padStart(6, "0");
    }
    const clampedTtl = Math.max(30_000, Math.min(10 * 60_000, ttlMs));
    const expiresAt = now + clampedTtl;
    this.pairingCodes.set(code, { code, expiresAt, failedAttempts: 0 });
    this.pairingGlobalFailures = 0;
    return {
      code,
      expiresAt,
      ttlSeconds: Math.round(clampedTtl / 1000),
    };
  }

  redeemPairingCode(
    rawCode: string,
    publicKeyPem: string,
    label: string,
    signatureBase64: string,
  ): { ok: true; device: AuthorizedDevice } | { ok: false; status: number; error: string } {
    const now = Date.now();
    this.pruneExpired(now);
    const code = rawCode.replace(/[\s-]+/g, "").trim();
    if (!/^\d{6}$/.test(code)) {
      return { ok: false, status: 400, error: "Pairing code must be 6 digits." };
    }

    const entry = this.pairingCodes.get(code);
    if (!entry || entry.expiresAt <= now) {
      if (this.pairingCodes.size > 0) {
        this.pairingGlobalFailures += 1;
        if (this.pairingGlobalFailures >= MAX_PAIRING_FAILURES) {
          // Burn all active pairing codes on repeated wrong guesses to prevent brute force
          this.pairingCodes.clear();
          this.pairingGlobalFailures = 0;
          return {
            ok: false,
            status: 429,
            error: "Too many invalid pairing attempts; active pairing codes were invalidated. Generate a new code.",
          };
        }
      }
      return { ok: false, status: 401, error: "Invalid or expired pairing code." };
    }

    const normalizedPem = publicKeyPem.trim();
    if (!normalizedPem.includes("BEGIN PUBLIC KEY")) {
      return { ok: false, status: 400, error: "Invalid SPKI publicKeyPem." };
    }

    let keyId: string;
    let pubKey: ReturnType<typeof createPublicKey>;
    try {
      pubKey = createPublicKey(normalizedPem);
      keyId = computeKeyIdFromPem(normalizedPem);
    } catch {
      return { ok: false, status: 400, error: "Unable to parse ECDSA public key PEM." };
    }

    let sigBuf: Buffer;
    try {
      sigBuf = Buffer.from(signatureBase64.trim(), "base64");
      if (sigBuf.length === 0) {
        return { ok: false, status: 400, error: "Missing proof-of-possession signature." };
      }
    } catch {
      return { ok: false, status: 400, error: "Malformed signature encoding." };
    }

    const payloadBuf = Buffer.from(buildPairingSigningPayload(code, keyId), "utf8");
    let verified = false;
    try {
      verified = verify("sha256", payloadBuf, pubKey, sigBuf);
      if (!verified && sigBuf.length === 64) {
        verified = verify("sha256", payloadBuf, { key: pubKey, dsaEncoding: "ieee-p1363" }, sigBuf);
      }
    } catch {
      verified = false;
    }

    if (!verified) {
      entry.failedAttempts += 1;
      if (entry.failedAttempts >= MAX_PAIRING_FAILURES) {
        this.pairingCodes.delete(code);
      }
      return { ok: false, status: 401, error: "Proof-of-possession signature verification failed." };
    }

    // Single-use: consume immediately
    this.pairingCodes.delete(code);
    this.pairingGlobalFailures = 0;

    const device = addAuthorizedDevice(this.filePath, normalizedPem, label);
    this.cachedMtimeMs = -1;
    this.refreshDevicesIfNeeded();
    return { ok: true, device };
  }
}
