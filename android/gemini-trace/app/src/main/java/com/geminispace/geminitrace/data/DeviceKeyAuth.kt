package com.geminispace.geminitrace.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

data class DeviceKeyIdentity(
    val keyId: String,
    val publicKeyPem: String,
)

data class DeviceSessionToken(
    val token: String,
    val expiresAtMs: Long,
    val keyId: String,
    val label: String?,
)

class DeviceUnauthorizedException(
    val keyId: String,
    message: String = I18n.t("auth.device.unauthorized", "keyId" to keyId),
) : Exception(message)

object DeviceKeyAuth {
    private const val TAG = "GeminiTraceAuth"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "gemini_trace_device_key"

    @Volatile
    private var cachedIdentity: DeviceKeyIdentity? = null

    @Synchronized
    fun getOrCreateIdentity(): DeviceKeyIdentity {
        cachedIdentity?.let { return it }

        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (!ks.containsAlias(KEY_ALIAS)) {
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_SIGN,
            )
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build()
            kpg.initialize(spec)
            kpg.generateKeyPair()
        }

        val cert = ks.getCertificate(KEY_ALIAS)
            ?: throw IllegalStateException("AndroidKeyStore missing certificate for $KEY_ALIAS")
        val spkiDer = cert.publicKey.encoded
        val keyId = computeKeyId(spkiDer)
        val pem = formatSpkiPem(spkiDer)

        val identity = DeviceKeyIdentity(keyId = keyId, publicKeyPem = pem)
        cachedIdentity = identity
        Log.i(TAG, "DEVICE_KEY_ID=$keyId")
        Log.i(TAG, "DEVICE_PUBLIC_KEY_B64=${Base64.encodeToString(spkiDer, Base64.NO_WRAP)}")
        return identity
    }

    fun signPayload(payload: String): String {
        getOrCreateIdentity()
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val privateKey = ks.getKey(KEY_ALIAS, null) as? PrivateKey
            ?: throw IllegalStateException("AndroidKeyStore missing private key for $KEY_ALIAS")

        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(privateKey)
        signer.update(payload.toByteArray(Charsets.UTF_8))
        val derSig = signer.sign()
        return Base64.encodeToString(derSig, Base64.NO_WRAP)
    }

    fun signChallenge(challengeId: String, nonce: String): String {
        val identity = getOrCreateIdentity()
        return signPayload("gemini-trace-auth-v1\n$challengeId\n$nonce\n${identity.keyId}")
    }

    fun pairWithCodeSync(
        baseUrl: String,
        rawCode: String,
        label: String,
        allowInsecureHttp: Boolean = false,
    ): String {
        SmartHttp.validateUrlPolicy(baseUrl, allowInsecureHttp)
        val cleanCode = rawCode.replace(Regex("[\\s-]+"), "").trim()
        if (!Regex("^\\d{6}$").matches(cleanCode)) {
            throw IllegalArgumentException("请输入 6 位数字配对码")
        }
        val identity = getOrCreateIdentity()
        val sigB64 = signPayload("gemini-trace-pair-v1\n$cleanCode\n${identity.keyId}")
        val reqBody = JSONObject()
            .put("code", cleanCode)
            .put("publicKeyPem", identity.publicKeyPem)
            .put("label", label.trim().ifEmpty { "Android" })
            .put("signature", sigB64)
            .toString()
        val (code, body) = postJsonSync("$baseUrl/web/api/auth/pair", reqBody, allowInsecureHttp)
        if (code !in 200..299) {
            val serverErr = runCatching { JSONObject(body).optString("error", "") }.getOrDefault("")
            throw HttpStatusException(code, serverErr.ifBlank { "配对失败 (HTTP $code)" })
        }
        return identity.keyId
    }

    fun authenticateSync(baseUrl: String, allowInsecureHttp: Boolean = false): DeviceSessionToken {
        SmartHttp.validateUrlPolicy(baseUrl, allowInsecureHttp)
        val identity = getOrCreateIdentity()

        val challengeReq = JSONObject().put("keyId", identity.keyId).toString()
        val (challengeCode, challengeBody) = postJsonSync("$baseUrl/web/api/auth/challenge", challengeReq, allowInsecureHttp)
        if (challengeCode == 403) {
            throw DeviceUnauthorizedException(identity.keyId)
        }
        if (challengeCode == 404) {
            throw HttpStatusException(404, I18n.t("auth.device.server_unsupported"))
        }
        if (challengeCode !in 200..299) {
            throw HttpStatusException(challengeCode, "Challenge HTTP $challengeCode")
        }

        val challengeJson = JSONObject(challengeBody)
        val challengeId = challengeJson.optString("challengeId", "")
        val nonce = challengeJson.optString("nonce", "")
        if (challengeId.isBlank() || nonce.isBlank()) {
            throw IllegalStateException("Invalid challenge response from server")
        }

        val signatureB64 = signChallenge(challengeId, nonce)
        val verifyReq = JSONObject()
            .put("challengeId", challengeId)
            .put("keyId", identity.keyId)
            .put("signature", signatureB64)
            .toString()

        val (verifyCode, verifyBody) = postJsonSync("$baseUrl/web/api/auth/verify", verifyReq, allowInsecureHttp)
        if (verifyCode == 401 || verifyCode == 403) {
            throw DeviceUnauthorizedException(
                identity.keyId,
                I18n.t("auth.device.verify_failed", "code" to verifyCode),
            )
        }
        if (verifyCode !in 200..299) {
            throw HttpStatusException(verifyCode, "Verify HTTP $verifyCode")
        }

        val verifyJson = JSONObject(verifyBody)
        val token = verifyJson.optString("token", "")
        val expiresAt = verifyJson.optLong("expiresAt", System.currentTimeMillis() + 12 * 60 * 60 * 1000L)
        val label = verifyJson.optString("label", "").takeIf { it.isNotBlank() }
        if (token.isBlank()) {
            throw IllegalStateException("Server returned empty session token")
        }
        return DeviceSessionToken(
            token = token,
            expiresAtMs = expiresAt,
            keyId = identity.keyId,
            label = label,
        )
    }

    private fun postJsonSync(url: String, jsonBody: String, allowInsecureHttp: Boolean = false): Pair<Int, String> {
        val conn = SmartHttp.openConnection(url, allowInsecureHttp).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 10_000
            readTimeout = 12_000
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
        }
        OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        return code to body
    }

    private fun computeKeyId(spkiDer: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(spkiDer)
        return digest.joinToString("") { "%02x".format(it) }.substring(0, 16)
    }

    private fun formatSpkiPem(spkiDer: ByteArray): String {
        val b64 = Base64.encodeToString(spkiDer, Base64.NO_WRAP)
        val lines = b64.chunked(64).joinToString("\n")
        return "-----BEGIN PUBLIC KEY-----\n$lines\n-----END PUBLIC KEY-----"
    }
}
