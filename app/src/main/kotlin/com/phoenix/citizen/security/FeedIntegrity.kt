package com.phoenix.citizen.security

import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.ParametersWithContext
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.crypto.params.MLDSAParameters
import org.bouncycastle.crypto.params.MLDSAPublicKeyParameters
import org.bouncycastle.crypto.signers.MLDSASigner
import java.security.MessageDigest
import java.util.Base64

/**
 * Checks the detached signature that PHOENIX puts on the exact bytes of a feed response.
 *
 * Header (one line):  X-PQC-Integrity: v=1; alg=ML-DSA-65; kid=<16 hex>; ctx=<ctx>; sig=<base64>
 *                                      [; ed25519-kid=<16 hex>; ed25519=<base64>]
 * kid = first 16 hex chars of SHA-256 over the raw public key. The signed message is the
 * response body exactly as received (no JSON re-serialisation).
 *
 * The check never blocks the feed: fires are shown whatever the verdict. A public-safety map
 * that goes blank because a signer failed is worse than one marked "not verified".
 */
object FeedIntegrity {

    const val HEADER = "X-PQC-Integrity"

    enum class Verdict { NOT_CHECKED, VERIFIED, UNSIGNED, INVALID, UNKNOWN_KEY, ERROR }

    data class Result(
        val verdict: Verdict,
        val detail: String,
        val engine: String? = null,
        val kid: String? = null,
        val hybrid: Boolean = false,
    )

    /** Contexts the publisher may use. The header names one; anything else is refused. */
    val ALLOWED_CONTEXTS = setOf("phoenix-feed-v1", "pdl-feed-v1", "")

    /** PHOENIX publisher ML-DSA-65 key, kid 679290db44537124 (1952-byte raw public key). */
    private val PINNED_MLDSA65: Map<String, ByteArray> by lazy {
        val pk = Base64.getDecoder().decode(PinnedKeys.PHOENIX_MLDSA65_B64)
        mapOf(kidOf(pk) to pk)
    }

    /** Ed25519 keys for the classical leg. Empty until PHOENIX publishes one. */
    private val PINNED_ED25519: Map<String, ByteArray> by lazy {
        PinnedKeys.PHOENIX_ED25519_B64.map { Base64.getDecoder().decode(it) }.associateBy { kidOf(it) }
    }

    private val _last = MutableStateFlow(Result(Verdict.NOT_CHECKED, "no feed fetched yet"))
    val last: StateFlow<Result> = _last

    fun publish(r: Result) { _last.value = r }

    fun kidOf(pk: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(pk).joinToString("") { "%02x".format(it) }.take(16)

    fun parseHeader(h: String): Map<String, String> =
        h.split(';').mapNotNull { part ->
            val i = part.indexOf('=')
            if (i <= 0) null else part.substring(0, i).trim().lowercase() to part.substring(i + 1).trim()
        }.toMap()

    /** Verify [body] against [header]. Pure: no state is touched. */
    fun check(
        body: ByteArray,
        header: String?,
        mldsaKeys: Map<String, ByteArray> = PINNED_MLDSA65,
        edKeys: Map<String, ByteArray> = PINNED_ED25519,
    ): Result {
        if (header.isNullOrBlank()) return Result(Verdict.UNSIGNED, "no $HEADER header")
        return try {
            val f = parseHeader(header)
            if (f["v"] != "1") return Result(Verdict.ERROR, "unsupported header version ${f["v"]}")
            if (f["alg"] != "ML-DSA-65") return Result(Verdict.ERROR, "unsupported alg ${f["alg"]}")
            val ctx = f["ctx"] ?: ""
            if (ctx !in ALLOWED_CONTEXTS) return Result(Verdict.INVALID, "context not allowed")
            val kid = f["kid"] ?: return Result(Verdict.ERROR, "no kid")
            val pk = mldsaKeys[kid] ?: return Result(Verdict.UNKNOWN_KEY, "kid $kid is not pinned", kid = kid)
            val sig = Base64.getDecoder().decode(f["sig"] ?: return Result(Verdict.ERROR, "no sig"))
            val (ok, engine) = verifyMlDsa65(pk, body, sig, ctx)
            if (!ok) return Result(Verdict.INVALID, "ML-DSA-65 signature does not match the bytes", engine, kid)

            val edSigB64 = f["ed25519"]
            var hybrid = false
            if (edSigB64 != null) {
                val edKid = f["ed25519-kid"] ?: return Result(Verdict.ERROR, "ed25519 without kid", engine, kid)
                val edPk = edKeys[edKid]
                if (edPk != null) {
                    if (!verifyEd25519(edPk, body, Base64.getDecoder().decode(edSigB64))) {
                        return Result(Verdict.INVALID, "Ed25519 signature does not match the bytes", engine, kid)
                    }
                    hybrid = true
                }
            }
            Result(Verdict.VERIFIED, if (hybrid) "ML-DSA-65 + Ed25519" else "ML-DSA-65", engine, kid, hybrid)
        } catch (e: Exception) {
            Result(Verdict.ERROR, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * ML-DSA-65. Android 17 (API 37) exposes ML-DSA through the platform provider, but the JCA
     * Signature API carries no context string, so the platform is used only for an empty context.
     * Every other case, and every older Android, uses Bouncy Castle's lightweight API.
     */
    private fun verifyMlDsa65(pk: ByteArray, msg: ByteArray, sig: ByteArray, ctx: String): Pair<Boolean, String> {
        if (ctx.isEmpty() && sdkInt() >= 37) {
            platformMlDsa(pk, msg, sig)?.let { return it to "platform" }
        }
        val s = MLDSASigner()
        val pub = MLDSAPublicKeyParameters(MLDSAParameters.ml_dsa_65, pk)
        s.init(false, if (ctx.isEmpty()) pub else ParametersWithContext(pub, ctx.toByteArray(Charsets.UTF_8)))
        s.update(msg, 0, msg.size)
        return s.verifySignature(sig) to "bouncycastle"
    }

    private fun platformMlDsa(pk: ByteArray, msg: ByteArray, sig: ByteArray): Boolean? = try {
        // SubjectPublicKeyInfo for id-ml-dsa-65 (2.16.840.1.101.3.4.3.18), 1952-byte key.
        val prefix = byteArrayOf(
            0x30, 0x82.toByte(), 0x07, 0xb2.toByte(), 0x30, 0x0b, 0x06, 0x09, 0x60, 0x86.toByte(), 0x48, 0x01,
            0x65, 0x03, 0x04, 0x03, 0x12, 0x03, 0x82.toByte(), 0x07, 0xa1.toByte(), 0x00,
        )
        val kf = java.security.KeyFactory.getInstance("ML-DSA")
        val key = kf.generatePublic(java.security.spec.X509EncodedKeySpec(prefix + pk))
        val v = java.security.Signature.getInstance("ML-DSA")
        v.initVerify(key); v.update(msg); v.verify(sig)
    } catch (_: Exception) { null }

    private fun verifyEd25519(pk: ByteArray, msg: ByteArray, sig: ByteArray): Boolean {
        val s = Ed25519Signer()
        s.init(false, Ed25519PublicKeyParameters(pk, 0))
        s.update(msg, 0, msg.size)
        return s.verifySignature(sig)
    }

    private fun sdkInt(): Int = try { Build.VERSION.SDK_INT } catch (_: Throwable) { 0 }
}
