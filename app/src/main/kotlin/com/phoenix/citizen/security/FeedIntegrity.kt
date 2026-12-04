package com.phoenix.citizen.security

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.MLDSAParameters
import org.bouncycastle.crypto.params.MLDSAPublicKeyParameters
import org.bouncycastle.crypto.params.ParametersWithContext
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.crypto.signers.MLDSASigner
import java.security.MessageDigest
import java.util.Base64

/**
 * Checks the PHOENIX signed detections feed (GET /api/detections/signed).
 *
 * Format (same as cf_edge/src/feed_verify.ts and the phoenix-outcome grader): header X-PQC-Integrity =
 * base64(UTF-8 JSON PDL-PQC-SIG/2 envelope), alg id-MLDSA65-Ed25519-SHA512, the RFC 10073 composite.
 * ML-DSA-65 (context = label) AND Ed25519 over
 *   M' = "CompositeAlgorithmSignatures2025" || label || len(ctx) || ctx || SHA-512(manifest)
 * and the manifest carries SHA-512 + length of the exact body bytes. Both halves must verify.
 *
 * Bouncy Castle's lightweight API is used on every Android version: the platform JCA "ML-DSA" signature
 * (API 37) has no way to pass the composite label as the ML-DSA context.
 *
 * The check never hides or blocks fires. It reports whether PHOENIX's signed copy of the feed is genuine
 * AND fresh. It says nothing by itself about the fires on the map: the map loads the separate, unsigned
 * /api/detections. [FeedCoverage] compares the two and reports how many map fires the verified copy holds.
 *
 * Freshness: a genuine signature on an old document is a replay, not a live feed. signed_at is inside the
 * signed manifest, so it cannot be edited without breaking the signature; it is compared with the device
 * clock. Older than [MAX_AGE_S] (30 min, the phoenix-outcome grader's STALE_MIN) or more than
 * [MAX_FUTURE_S] ahead of the clock -> STALE, never VALID.
 */
object FeedIntegrity {

    const val HEADER = "X-PQC-Integrity"
    const val SIGNED_PATH = "api/detections/signed"
    const val EXPECT_CTX = "phoenix.detections"
    private const val ALG = "id-MLDSA65-Ed25519-SHA512"
    private val LABEL = "COMPSIG-MLDSA65-Ed25519-SHA512".toByteArray(Charsets.US_ASCII)
    private val PREFIX = "CompositeAlgorithmSignatures2025".toByteArray(Charsets.US_ASCII)
    private const val MPK = 1952; private const val MSIG = 3309; private const val TPK = 32; private const val TSIG = 64
    private val FIELDS = setOf("pdl_pqc_sig", "alg", "kid", "ctx", "signed_at", "signer", "payload_sha512", "payload_len", "meta", "sig")
    /** Same bound as the phoenix-outcome grader (STALE_MIN = 30). */
    const val MAX_AGE_S = 30L * 60
    /** Clock skew allowed before a signed_at counts as future-dated. */
    const val MAX_FUTURE_S = 5L * 60
    private val CTRL = Regex("[\\x00-\\x1f\\x7f-\\x9f  ]")

    enum class Verdict { NOT_CHECKED, VALID, UNSIGNED, INVALID, UNTRUSTED_KEY, WRONG_CONTEXT, MALFORMED, REVOKED, STALE, BLIND }

    data class Result(
        val verdict: Verdict,
        val detail: String,
        val kid: String? = null,
        val signedAt: String? = null,
        /** Device clock minus signed_at, seconds, at check time. Negative = dated in the future. */
        val ageSeconds: Long? = null,
        /** Fires in the verified copy (id -> lat/lon). Only set for VALID; never for anything unverified. */
        val verifiedFires: Map<String, FeedCoverage.Pos>? = null,
    )

    private val _last = MutableStateFlow(Result(Verdict.NOT_CHECKED, "not checked yet"))
    val last: StateFlow<Result> = _last

    private val json = Json { ignoreUnknownKeys = false }

    /** Fetch the signed feed and record the verdict. A failed fetch is BLIND, never a pass. */
    suspend fun refresh(client: OkHttpClient, baseUrl: String): Result = withContext(Dispatchers.IO) {
        val r = try {
            client.newCall(Request.Builder().url(baseUrl.trimEnd('/') + "/" + SIGNED_PATH).build()).execute().use { resp ->
                if (!resp.isSuccessful) Result(Verdict.BLIND, "HTTP ${resp.code}")
                else check(resp.body?.bytes() ?: ByteArray(0), resp.header(HEADER))
            }
        } catch (e: Exception) {
            Result(Verdict.BLIND, "fetch failed: ${e.javaClass.simpleName}")
        }
        _last.value = r
        r
    }

    /** Pure check of [body] against the [header] value. */
    fun check(
        body: ByteArray,
        header: String?,
        keys: List<PinnedKeys.FeedKey> = PinnedKeys.PHOENIX_FEED_KEYS,
        expectCtx: String = EXPECT_CTX,
        nowMs: Long = System.currentTimeMillis(),
    ): Result {
        if (header.isNullOrBlank() || header == "UNSIGNED") return Result(Verdict.UNSIGNED, "server marked the feed UNSIGNED")
        if (header == "NONE") return Result(Verdict.UNSIGNED, "no signed feed published yet")
        val e: JsonObject
        val kid: String; val ctx: String; val signedAt: String; val sha: String; val len: Long; val sigB64: String
        val manifest: ByteArray
        try {
            e = json.parseToJsonElement(String(Base64.getDecoder().decode(header), Charsets.UTF_8)).jsonObject
            for (k in e.keys) require(k in FIELDS) { "unknown field $k" }
            require((e["pdl_pqc_sig"] as? JsonPrimitive)?.intOrNull == 2) { "not a pdl_pqc_sig/2 envelope" }
            fun str(k: String): String = (e[k] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("missing $k")
            require(str("alg") == ALG) { "alg" }
            kid = str("kid"); ctx = str("ctx"); signedAt = str("signed_at"); sha = str("payload_sha512"); sigB64 = str("sig")
            val signer = str("signer")
            len = (e["payload_len"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: error("payload_len")
            require(Regex("^[0-9a-f]{32}$").matches(kid) && Regex("^[0-9a-f]{128}$").matches(sha)) { "kid/sha512 format" }
            require(len >= 0) { "payload_len" }
            require(Regex("^[a-z0-9][a-z0-9._-]{0,63}$").matches(ctx)) { "ctx" }
            require(!CTRL.containsMatchIn(signer)) { "signer" }
            require(Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$").matches(signedAt)) { "signed_at" }
            val meta = (e["meta"] as? JsonObject) ?: error("meta")
            val metaLines = meta.keys.sorted().map { k ->
                val v = (meta[k] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("meta entry")
                require(Regex("^[a-z0-9_]{1,32}$").matches(k) && !CTRL.containsMatchIn(v)) { "meta entry" }
                "meta.$k=$v"
            }
            val lines = listOf("PDL-PQC-SIG/2", "alg=$ALG", "kid=$kid", "ctx=$ctx", "signed_at=$signedAt",
                "signer=$signer", "payload_sha512=$sha", "payload_len=$len") + metaLines
            manifest = (lines.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8)
        } catch (ex: Exception) {
            return Result(Verdict.MALFORMED, ex.message?.take(200) ?: ex.javaClass.simpleName)
        }
        val key = keys.firstOrNull { it.kid == kid && it.alg == ALG }
            ?: return Result(Verdict.UNTRUSTED_KEY, "signed by a key the app does not pin", kid, signedAt)
        if (ctx != expectCtx) return Result(Verdict.WRONG_CONTEXT, "ctx $ctx", kid, signedAt)
        val pub: ByteArray; val sig: ByteArray
        try {
            pub = Base64.getDecoder().decode(key.pubB64); sig = Base64.getDecoder().decode(sigB64)
            require(pub.size == MPK + TPK && sig.size == MSIG + TSIG) { "key/signature length" }
        } catch (ex: Exception) {
            return Result(Verdict.MALFORMED, ex.message ?: "base64", kid, signedAt)
        }
        val digest = MessageDigest.getInstance("SHA-512").digest(body).joinToString("") { "%02x".format(it) }
        if (body.size.toLong() != len || digest != sha) {
            return Result(Verdict.INVALID, "the bytes served do not match the signature", kid, signedAt)
        }
        val ph = MessageDigest.getInstance("SHA-512").digest(manifest)
        val ctxB = ctx.toByteArray(Charsets.UTF_8)
        val mp = PREFIX + LABEL + byteArrayOf(ctxB.size.toByte()) + ctxB + ph
        val okM = try {
            MLDSASigner().run {
                init(false, ParametersWithContext(MLDSAPublicKeyParameters(MLDSAParameters.ml_dsa_65, pub.copyOfRange(0, MPK)), LABEL))
                update(mp, 0, mp.size); verifySignature(sig.copyOfRange(0, MSIG))
            }
        } catch (ex: Exception) { return Result(Verdict.BLIND, "ML-DSA-65 verify threw: ${ex.javaClass.simpleName}", kid, signedAt) }
        val okT = try {
            Ed25519Signer().run {
                init(false, Ed25519PublicKeyParameters(pub, MPK))
                update(mp, 0, mp.size); verifySignature(sig.copyOfRange(MSIG, MSIG + TSIG))
            }
        } catch (ex: Exception) { return Result(Verdict.BLIND, "Ed25519 verify threw: ${ex.javaClass.simpleName}", kid, signedAt) }
        if (!okM || !okT) return Result(Verdict.INVALID, "composite check failed (ml-dsa $okM, ed25519 $okT)", kid, signedAt)
        if (key.status == "revoked") return Result(Verdict.REVOKED, "genuine signature by a revoked key", kid, signedAt)
        val age = nowMs / 1000 - java.time.Instant.parse(signedAt).epochSecond
        if (age > MAX_AGE_S) {
            return Result(Verdict.STALE, "genuine but signed ${FeedCoverage.formatAge(age)} ago (limit ${MAX_AGE_S / 60} min)", kid, signedAt, age)
        }
        if (-age > MAX_FUTURE_S) {
            return Result(Verdict.STALE, "genuine but dated ${FeedCoverage.formatAge(-age)} in the future (device clock?)", kid, signedAt, age)
        }
        val fires = try { FeedCoverage.parseRows(body) } catch (_: Exception) { null }
        return Result(Verdict.VALID, "ML-DSA-65 + Ed25519", kid, signedAt, age, fires)
    }
}
