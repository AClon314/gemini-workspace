import assert from "node:assert/strict";
import nodeCrypto from "node:crypto";
import test from "node:test";
import {
  buildChallengeSigningPayload,
  computeKeyIdFromSpki,
  formatSpkiPem,
  p1363ToDer,
} from "./device-auth.js";

test("WebCrypto ECDSA P-256 P1363->DER signature verifies cleanly in Node.js crypto", async () => {
  const pair = await crypto.subtle.generateKey(
    { name: "ECDSA", namedCurve: "P-256" },
    true,
    ["sign", "verify"],
  );
  const spkiDer = new Uint8Array(await crypto.subtle.exportKey("spki", pair.publicKey));
  const pem = formatSpkiPem(spkiDer);
  const keyId = await computeKeyIdFromSpki(spkiDer);
  assert.equal(keyId.length, 16);

  const payload = buildChallengeSigningPayload("ch_123", "nonce_abc", keyId);
  const rawP1363 = new Uint8Array(
    await crypto.subtle.sign({ name: "ECDSA", hash: "SHA-256" }, pair.privateKey, payload),
  );
  const derSig = p1363ToDer(rawP1363);

  const verified = nodeCrypto.verify("sha256", Buffer.from(payload), pem, Buffer.from(derSig));
  assert.equal(verified, true);
});
