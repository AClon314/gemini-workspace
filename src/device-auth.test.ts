import assert from "node:assert/strict";
import { generateKeyPairSync, sign } from "node:crypto";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { describe, it } from "node:test";
import {
  addAuthorizedDevice,
  buildChallengeSigningPayload,
  DeviceAuthManager,
} from "./device-auth.js";

describe("device-auth (SSH-style ECDSA P-256 public key)", () => {
  it("authenticates an authorized device, blocks replay, and honors immediate revocation", () => {
    const dir = mkdtempSync(join(tmpdir(), "gw-devauth-"));
    try {
      const authFile = join(dir, "authorized_devices.json");
      const { publicKey, privateKey } = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
      const pubPem = publicKey.export({ type: "spki", format: "pem" }).toString();

      const dev = addAuthorizedDevice(authFile, pubPem, "PKG110-Test");
      const mgr = new DeviceAuthManager(authFile);

      // Unknown device rejected
      assert.equal(mgr.createChallenge("deadbeef00000000"), null);

      // Authorized device gets challenge
      const ch = mgr.createChallenge(dev.keyId);
      assert.ok(ch);
      const payload = buildChallengeSigningPayload(ch.challengeId, ch.nonce, dev.keyId);
      const sig = sign("sha256", Buffer.from(payload, "utf8"), privateKey).toString("base64");

      const sess = mgr.verifyChallenge(ch.challengeId, dev.keyId, sig);
      assert.ok(sess);
      assert.equal(sess.keyId, dev.keyId);
      assert.equal(mgr.validateSessionToken(sess.token), true);

      // Replay of same challenge must fail
      assert.equal(mgr.verifyChallenge(ch.challengeId, dev.keyId, sig), null);

      // Immediate revocation via file edit (no server restart needed)
      writeFileSync(authFile, JSON.stringify({ version: 1, devices: [] }), "utf8");
      assert.equal(mgr.validateSessionToken(sess.token), false);
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });
});
