package com.phoenix.citizen.security

import com.phoenix.citizen.security.FeedIntegrity.Verdict
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.ParametersWithContext
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.crypto.params.MLDSAKeyGenerationParameters
import org.bouncycastle.crypto.generators.MLDSAKeyPairGenerator
import org.bouncycastle.crypto.params.MLDSAParameters
import org.bouncycastle.crypto.params.MLDSAPrivateKeyParameters
import org.bouncycastle.crypto.params.MLDSAPublicKeyParameters
import org.bouncycastle.crypto.signers.MLDSASigner
import org.junit.Assert.assertEquals
import org.junit.Test
import java.security.SecureRandom
import java.util.Base64

/** Keys are generated fresh in memory per run (throwaway; nothing written to disk). */
class FeedIntegrityTest {
    private val rnd = SecureRandom()
    private val ml = MLDSAKeyPairGenerator().apply { init(MLDSAKeyGenerationParameters(rnd, MLDSAParameters.ml_dsa_65)) }.generateKeyPair()
    private val mlPk = (ml.public as MLDSAPublicKeyParameters).encoded
    private val ed = Ed25519KeyPairGenerator().apply { init(Ed25519KeyGenerationParameters(rnd)) }.generateKeyPair()
    private val edPk = (ed.public as Ed25519PublicKeyParameters).encoded
    private val kid = FeedIntegrity.kidOf(mlPk)
    private val edKid = FeedIntegrity.kidOf(edPk)
    private val keys = mapOf(kid to mlPk)
    private val edKeys = mapOf(edKid to edPk)
    private val body = """{"detections":[{"id":"9007199254740993","frp_mw":62.0,"place":"Licata — città"}]}""".toByteArray()
    private val b64 = Base64.getEncoder()

    private fun mlSign(msg: ByteArray, ctx: String): String {
        val s = MLDSASigner()
        val sk = ml.private as MLDSAPrivateKeyParameters
        s.init(true, if (ctx.isEmpty()) sk else ParametersWithContext(sk, ctx.toByteArray()))
        s.update(msg, 0, msg.size)
        return b64.encodeToString(s.generateSignature())
    }

    private fun edSign(msg: ByteArray): String {
        val s = Ed25519Signer(); s.init(true, ed.private as Ed25519PrivateKeyParameters); s.update(msg, 0, msg.size)
        return b64.encodeToString(s.generateSignature())
    }

    private fun hdr(sig: String, ctx: String = "phoenix-feed-v1", k: String = kid, extra: String = "") =
        "v=1; alg=ML-DSA-65; kid=$k; ctx=$ctx; sig=$sig$extra"

    private fun check(b: ByteArray, h: String?) = FeedIntegrity.check(b, h, keys, edKeys)

    @Test fun verifiesExactBytes() = assertEquals(Verdict.VERIFIED, check(body, hdr(mlSign(body, "phoenix-feed-v1"))).verdict)

    @Test fun emptyContextVerifies() = assertEquals(Verdict.VERIFIED, check(body, hdr(mlSign(body, ""), ctx = "")).verdict)

    @Test fun oneByteTamperFails() {
        val sig = mlSign(body, "phoenix-feed-v1")
        val t = body.copyOf(); t[t.size / 2] = (t[t.size / 2].toInt() xor 1).toByte()
        assertEquals(Verdict.INVALID, check(t, hdr(sig)).verdict)
    }

    @Test fun reserialisedJsonFails() {
        val sig = mlSign(body, "phoenix-feed-v1")
        val re = body.toString(Charsets.UTF_8).replace("62.0", "62").toByteArray()
        assertEquals(Verdict.INVALID, check(re, hdr(sig)).verdict)
    }

    @Test fun wrongContextFails() = assertEquals(Verdict.INVALID, check(body, hdr(mlSign(body, "pdl-feed-v1"))).verdict)

    @Test fun contextOutsideAllowListRefused() = assertEquals(Verdict.INVALID, check(body, hdr(mlSign(body, "x"), ctx = "x")).verdict)

    @Test fun missingHeaderIsUnsignedNotVerified() {
        assertEquals(Verdict.UNSIGNED, check(body, null).verdict)
        assertEquals(Verdict.UNSIGNED, check(body, "").verdict)
    }

    @Test fun unpinnedKeyIsNotVerified() =
        assertEquals(Verdict.UNKNOWN_KEY, check(body, hdr(mlSign(body, "phoenix-feed-v1"), k = "0000000000000000")).verdict)

    @Test fun hybridBothLegs() {
        val r = check(body, hdr(mlSign(body, "phoenix-feed-v1"), extra = "; ed25519-kid=$edKid; ed25519=${edSign(body)}"))
        assertEquals(Verdict.VERIFIED, r.verdict); assertEquals(true, r.hybrid)
    }

    @Test fun badEd25519LegFailsEvenWithGoodMlDsa() {
        val other = body.copyOf(); other[0] = 'X'.code.toByte()
        val r = check(body, hdr(mlSign(body, "phoenix-feed-v1"), extra = "; ed25519-kid=$edKid; ed25519=${edSign(other)}"))
        assertEquals(Verdict.INVALID, r.verdict)
    }

    @Test fun garbageSignatureIsNotVerified() {
        val r = check(body, hdr(b64.encodeToString(ByteArray(3309))))
        assertEquals(Verdict.INVALID, r.verdict)
    }

    @Test fun pinnedProductionKeyHasExpectedKid() =
        assertEquals("679290db44537124", FeedIntegrity.kidOf(Base64.getDecoder().decode(PinnedKeys.PHOENIX_MLDSA65_B64)))
}
