package com.clawptt

import android.util.Base64
import android.util.Log
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.crypto.util.PrivateKeyInfoFactory
import org.bouncycastle.crypto.util.PrivateKeyFactory
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * This device's Ed25519 identity, used to prove itself to the OpenClaw gateway on every `connect`.
 * Generated once and persisted in [Config]'s encrypted prefs; `deviceId` is what the operator
 * approves with `openclaw devices approve`.
 *
 * Uses BouncyCastle's **lightweight API** rather than JCA (`Signature.getInstance("Ed25519")`) on
 * purpose: R8 breaks JCA provider registration, so the JCA path fails *only* in a signed release
 * build — the worst possible place to discover it. The official client carries the same note.
 *
 * Every encoding here is load-bearing. The gateway re-derives the device id from the public key and
 * compares, so a padded or standard-alphabet key fails as an opaque `device-id-mismatch`:
 *  - `publicKey` / `signature` on the wire: **unpadded base64url**
 *  - `deviceId`: **lowercase hex SHA-256 of the raw 32 public-key bytes**
 *  - stored locally: standard base64 (private key as PKCS#8, public key raw)
 */
object DeviceIdentity {

    private const val TAG = "ClawPTT"

    data class Identity(val deviceId: String, val publicKeyRaw: ByteArray, val privatePkcs8: ByteArray)

    @Volatile private var cached: Identity? = null

    /**
     * Loads the stored identity, generating one on first use. Self-heals drift: if the stored
     * `deviceId` doesn't match the id re-derived from the stored public key, the record is rewritten
     * (otherwise the gateway would reject every connect and there'd be no way back).
     */
    @Synchronized
    fun loadOrCreate(cfg: Config): Identity {
        cached?.let { return it }

        val priv = cfg.devicePrivateKey
        val pub = cfg.devicePublicKey
        if (priv.isNotBlank() && pub.isNotBlank()) {
            val loaded = runCatching {
                val pubRaw = Base64.decode(pub, Base64.NO_WRAP)
                val privRaw = Base64.decode(priv, Base64.NO_WRAP)
                Identity(sha256Hex(pubRaw), pubRaw, privRaw)
            }.getOrNull()
            if (loaded != null) {
                if (loaded.deviceId != cfg.deviceId) {
                    Log.w(TAG, "device id drift — rewriting (${cfg.deviceId} -> ${loaded.deviceId})")
                    cfg.deviceId = loaded.deviceId
                }
                cached = loaded
                return loaded
            }
            Log.w(TAG, "stored device identity unreadable — regenerating")
        }
        return generate(cfg)
    }

    private fun generate(cfg: Config): Identity {
        val gen = Ed25519KeyPairGenerator().apply {
            init(Ed25519KeyGenerationParameters(SecureRandom()))
        }
        val kp = gen.generateKeyPair()
        val pubRaw = (kp.public as Ed25519PublicKeyParameters).encoded            // exactly 32 bytes
        // Persist the private key as PKCS#8 so it can be parsed back after a restart or upgrade.
        val privPkcs8 = PrivateKeyInfoFactory.createPrivateKeyInfo(kp.private as Ed25519PrivateKeyParameters).encoded

        val id = Identity(sha256Hex(pubRaw), pubRaw, privPkcs8)
        cfg.devicePublicKey = Base64.encodeToString(pubRaw, Base64.NO_WRAP)
        cfg.devicePrivateKey = Base64.encodeToString(privPkcs8, Base64.NO_WRAP)
        cfg.deviceId = id.deviceId
        cached = id
        Log.i(TAG, "generated device identity ${id.deviceId.take(12)}…")
        return id
    }

    /** Drops the in-memory copy so the next [loadOrCreate] re-reads (or regenerates) after an unpair. */
    @Synchronized fun forget() { cached = null }

    /** Base64url, no padding — the wire form for `device.publicKey`. */
    fun publicKeyB64Url(id: Identity): String = b64Url(id.publicKeyRaw)

    /**
     * Signs the v3 device-proof payload. Pipe-delimited UTF-8, **not JSON**:
     * `v3|deviceId|clientId|clientMode|role|scopesCSV|signedAtMs|token|nonce|platform|deviceFamily`
     *
     * [signedAtMs] must be the `ts` from the server's `connect.challenge`, echoed verbatim — the
     * gateway enforces a ±2 minute skew window, and echoing its own clock makes that trivially true.
     * `role` and `scopes` are inside the signature, which is why the operator and node sockets need
     * distinct signatures from the same key.
     */
    fun sign(
        id: Identity,
        clientId: String,
        clientMode: String,
        role: String,
        scopes: List<String>,
        signedAtMs: Long,
        token: String?,
        nonce: String,
        platform: String,
        deviceFamily: String,
    ): String? = runCatching {
        val payload = listOf(
            "v3", id.deviceId, clientId, clientMode, role,
            scopes.joinToString(","),            // no space; same order as the frame's scopes array
            signedAtMs.toString(),
            token.orEmpty(),                     // absent token signs as an empty field
            nonce,
            asciiLower(platform), asciiLower(deviceFamily),
        ).joinToString("|")

        val bytes = payload.toByteArray(Charsets.UTF_8)
        val signer = Ed25519Signer().apply {
            init(true, PrivateKeyFactory.createKey(id.privatePkcs8) as Ed25519PrivateKeyParameters)
            update(bytes, 0, bytes.size)
        }
        b64Url(signer.generateSignature())
    }.onFailure { Log.w(TAG, "device proof signing failed: ${it.message}") }.getOrNull()

    /**
     * ASCII-only lowercasing, deliberately not `String.lowercase()`: that is locale-aware, so under a
     * Turkish locale "Android" would produce a dotless ı and the signature would fail silently. The
     * gateway and the reference clients all use this exact transform, so it must match byte for byte.
     */
    private fun asciiLower(s: String): String {
        val t = s.trim()
        val sb = StringBuilder(t.length)
        for (ch in t) sb.append(if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch)
        return sb.toString()
    }

    private fun b64Url(data: ByteArray): String =
        Base64.encodeToString(data, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data)
            .joinToString("") { "%02x".format(it) }
}
