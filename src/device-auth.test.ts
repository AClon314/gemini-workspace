import assert from "node:assert/strict";
import { generateKeyPairSync, sign } from "node:crypto";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { describe, it } from "node:test";
import {
  addAuthorizedDevice,
  buildChallengeSigningPayload,
  buildPairingSigningPayload,
  computeKeyIdFromPem,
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

      const sess = mgr.verifyChallenge(ch.challengeId, dev.keyId, sig, {
        ip: "172.22.2.2",
        userAgent: "Mozilla/5.0 Chrome/131.0",
        origin: "https://space.example.com",
      });
      assert.ok(sess);
      assert.equal(sess.keyId, dev.keyId);
      assert.equal(mgr.validateSessionToken(sess.token), true);

      // Verify last-login audit metadata is persisted and returned in listDevices()
      const listed = mgr.listDevices().find((d) => d.keyId === dev.keyId);
      assert.ok(listed?.lastLoginAt);
      assert.equal(listed?.lastLoginIp, "172.22.2.2");
      assert.equal(listed?.lastUserAgent, "Mozilla/5.0 Chrome/131.0");
      assert.equal(listed?.loginCount, 1);

      // Replay of same challenge must fail
      assert.equal(mgr.verifyChallenge(ch.challengeId, dev.keyId, sig), null);

      // Immediate revocation via file edit (no server restart needed)
      writeFileSync(authFile, JSON.stringify({ version: 1, devices: [] }), "utf8");
      assert.equal(mgr.validateSessionToken(sess.token), false);
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });

  it("pairs a new device with a 6-digit single-use pairing code and burns codes on brute force", () => {
    const dir = mkdtempSync(join(tmpdir(), "gw-devpair-"));
    try {
      const authFile = join(dir, "authorized_devices.json");
      const mgr = new DeviceAuthManager(authFile);
      const { publicKey, privateKey } = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
      const pubPem = publicKey.export({ type: "spki", format: "pem" }).toString();
      const keyId = computeKeyIdFromPem(pubPem);

      // Generate pairing code and verify proof-of-possession signature
      const issued = mgr.createPairingCode();
      assert.match(issued.code, /^\d{6}$/);

      // Wrong signature must fail without burning valid code on 1st try
      const badSig = mgr.redeemPairingCode(issued.code, pubPem, "SM-X818U", Buffer.from("invalid").toString("base64"));
      assert.equal(badSig.ok, false);

      // Valid ECDSA proof-of-possession succeeds
      const pairPayload = buildPairingSigningPayload(issued.code, keyId);
      const pairSig = sign("sha256", Buffer.from(pairPayload, "utf8"), privateKey).toString("base64");
      const paired = mgr.redeemPairingCode(issued.code, pubPem, "SM-X818U", pairSig);
      assert.equal(paired.ok, true);
      if (paired.ok) {
        assert.equal(paired.device.keyId, keyId);
        assert.equal(paired.device.label, "SM-X818U");
      }

      // Single-use: reusing the same code fails
      const reuse = mgr.redeemPairingCode(issued.code, pubPem, "SM-X818U", pairSig);
      assert.equal(reuse.ok, false);

      // Newly paired device can immediately request a challenge
      assert.ok(mgr.createChallenge(keyId));

      // Brute force: 5 wrong guesses burn active pairing codes
      const second = mgr.createPairingCode();
      const wrongCode = second.code === "000000" ? "111111" : "000000";
      for (let i = 0; i < 4; i += 1) {
        const res = mgr.redeemPairingCode(wrongCode, pubPem, "Evil", pairSig);
        assert.equal(res.ok, false);
        assert.equal(res.status, 401);
      }
      const fifth = mgr.redeemPairingCode(wrongCode, pubPem, "Evil", pairSig);
      assert.equal(fifth.ok, false);
      assert.equal(fifth.status, 429);

      // Original second code is now burned
      const secondPayload = buildPairingSigningPayload(second.code, keyId);
      const secondSig = sign("sha256", Buffer.from(secondPayload, "utf8"), privateKey).toString("base64");
      const burned = mgr.redeemPairingCode(second.code, pubPem, "Late", secondSig);
      assert.equal(burned.ok, false);
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });
});
