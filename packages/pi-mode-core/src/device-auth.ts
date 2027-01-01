/**
 * Browser-native SSH-style ECDSA P-256 device authentication using WebCrypto + IndexedDB.
 * Private keys are generated as non-extractable CryptoKey objects, matching AndroidKeyStore security,
 * and authenticate against `/web/api/auth/challenge` + `/web/api/auth/verify`.
 */

export interface WebDeviceIdentity {
  keyId: string;
  publicKeyPem: string;
}

export interface WebDeviceSession {
  token: string;
  expiresAt: number;
  keyId: string;
  label?: string;
}

const DB_NAME = "gemini-trace-device-auth";
const STORE_NAME = "keys";
const KEY_RECORD_ID = "primary-ecdsa-p256";

function bytesToHex(bytes: Uint8Array): string {
  let out = "";
  for (let i = 0; i < bytes.length; i++) {
    out += bytes[i]!.toString(16).padStart(2, "0");
  }
  return out;
}

function bytesToBase64(bytes: Uint8Array): string {
  let binary = "";
  for (let i = 0; i < bytes.length; i++) {
    binary += String.fromCharCode(bytes[i]!);
  }
  return btoa(binary);
}

export function formatSpkiPem(spkiDer: Uint8Array): string {
  const b64 = bytesToBase64(spkiDer);
  const lines = b64.match(/.{1,64}/g) ?? [];
  return `-----BEGIN PUBLIC KEY-----\n${lines.join("\n")}\n-----END PUBLIC KEY-----`;
}

/**
 * Convert WebCrypto ECDSA P-256 IEEE P1363 signature (64-byte raw r||s)
 * to ASN.1 DER sequence expected by Node.js `crypto.verify("sha256", ...)`.
 */
export function p1363ToDer(sig: Uint8Array): Uint8Array {
  if (sig.length !== 64) {
    throw new Error(`Expected 64-byte P-256 P1363 signature, got ${sig.length}`);
  }
  const encodeInt = (raw: Uint8Array): Uint8Array => {
    let start = 0;
    while (start < raw.length - 1 && raw[start] === 0) start++;
    const trimmed = raw.subarray(start);
    const needsPad = (trimmed[0]! & 0x80) !== 0;
    const out = new Uint8Array(2 + trimmed.length + (needsPad ? 1 : 0));
    out[0] = 0x02; // INTEGER
    out[1] = trimmed.length + (needsPad ? 1 : 0);
    if (needsPad) {
      out[2] = 0x00;
      out.set(trimmed, 3);
    } else {
      out.set(trimmed, 2);
    }
    return out;
  };

  const r = encodeInt(sig.subarray(0, 32));
  const s = encodeInt(sig.subarray(32, 64));
  const seq = new Uint8Array(2 + r.length + s.length);
  seq[0] = 0x30; // SEQUENCE
  seq[1] = r.length + s.length;
  seq.set(r, 2);
  seq.set(s, 2 + r.length);
  return seq;
}

export async function computeKeyIdFromSpki(spkiDer: Uint8Array): Promise<string> {
  const copy = new Uint8Array(spkiDer);
  const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", copy));
  return bytesToHex(digest).slice(0, 16);
}

export function buildChallengeSigningPayload(challengeId: string, nonce: string, keyId: string): Uint8Array {
  return new TextEncoder().encode(`gemini-trace-auth-v1\n${challengeId}\n${nonce}\n${keyId}`);
}

interface StoredKeyRecord {
  id: string;
  privateKey: CryptoKey;
  publicKey: CryptoKey;
  spkiDer: Uint8Array;
  keyId: string;
}

function openKeyDb(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    const req = indexedDB.open(DB_NAME, 1);
    req.onupgradeneeded = () => {
      const db = req.result;
      if (!db.objectStoreNames.contains(STORE_NAME)) {
        db.createObjectStore(STORE_NAME, { keyPath: "id" });
      }
    };
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error ?? new Error("Failed to open IndexedDB"));
  });
}

async function loadOrCreateKeyRecord(): Promise<StoredKeyRecord> {
  const db = await openKeyDb();
  try {
    const existing = await new Promise<StoredKeyRecord | undefined>((resolve, reject) => {
      const tx = db.transaction(STORE_NAME, "readonly");
      const req = tx.objectStore(STORE_NAME).get(KEY_RECORD_ID);
      req.onsuccess = () => resolve(req.result as StoredKeyRecord | undefined);
      req.onerror = () => reject(req.error);
    });
    if (existing?.privateKey && existing?.spkiDer && existing?.keyId) {
      return existing;
    }

    const pair = await crypto.subtle.generateKey(
      { name: "ECDSA", namedCurve: "P-256" },
      false, // private key is non-extractable
      ["sign", "verify"],
    );
    const spkiDer = new Uint8Array(await crypto.subtle.exportKey("spki", pair.publicKey));
    const keyId = await computeKeyIdFromSpki(spkiDer);
    const record: StoredKeyRecord = {
      id: KEY_RECORD_ID,
      privateKey: pair.privateKey,
      publicKey: pair.publicKey,
      spkiDer,
      keyId,
    };
    await new Promise<void>((resolve, reject) => {
      const tx = db.transaction(STORE_NAME, "readwrite");
      tx.objectStore(STORE_NAME).put(record);
      tx.oncomplete = () => resolve();
      tx.onerror = () => reject(tx.error);
    });
    return record;
  } finally {
    db.close();
  }
}

export async function getOrCreateWebDeviceIdentity(): Promise<WebDeviceIdentity> {
  const rec = await loadOrCreateKeyRecord();
  return {
    keyId: rec.keyId,
    publicKeyPem: formatSpkiPem(rec.spkiDer),
  };
}

export async function authenticateWebDevice(
  serverBaseUrl: string,
  fetchImpl: typeof fetch = fetch,
): Promise<WebDeviceSession> {
  const base = serverBaseUrl.replace(/\/+$/, "");
  const rec = await loadOrCreateKeyRecord();

  const chRes = await fetchImpl(`${base}/web/api/auth/challenge`, {
    method: "POST",
    headers: { "Content-Type": "application/json", Accept: "application/json" },
    body: JSON.stringify({ keyId: rec.keyId }),
  });
  if (chRes.status === 403) {
    throw new Error(`Device not authorized (Key ID: ${rec.keyId})`);
  }
  if (!chRes.ok) {
    throw new Error(`Challenge failed (HTTP ${chRes.status})`);
  }
  const ch = (await chRes.json()) as { challengeId: string; nonce: string };

  const payload = buildChallengeSigningPayload(ch.challengeId, ch.nonce, rec.keyId);
  const p1363 = new Uint8Array(
    await crypto.subtle.sign(
      { name: "ECDSA", hash: "SHA-256" },
      rec.privateKey,
      new Uint8Array(payload),
    ),
  );
  const derSigB64 = bytesToBase64(p1363ToDer(p1363));

  const verRes = await fetchImpl(`${base}/web/api/auth/verify`, {
    method: "POST",
    headers: { "Content-Type": "application/json", Accept: "application/json" },
    body: JSON.stringify({
      challengeId: ch.challengeId,
      keyId: rec.keyId,
      signature: derSigB64,
    }),
  });
  if (!verRes.ok) {
    throw new Error(`Verify failed (HTTP ${verRes.status})`);
  }
  return (await verRes.json()) as WebDeviceSession;
}
