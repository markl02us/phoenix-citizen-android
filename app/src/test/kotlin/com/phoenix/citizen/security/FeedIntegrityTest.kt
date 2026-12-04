package com.phoenix.citizen.security

import com.phoenix.citizen.security.FeedIntegrity.Verdict
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Base64

/**
 * Cross-implementation: the fixture is a real signed feed captured from
 * https://adr-wildfire.com/api/detections/signed on 2026-12-04 (signed on the PHOENIX box by pdl_pqc2 / pyca),
 * verified here by Bouncy Castle against the key the app pins. Public data only, no secrets.
 */
class FeedIntegrityTest {
    private fun res(n: String) = javaClass.classLoader!!.getResourceAsStream("feed/$n")!!.readBytes()
    private val body = res("signed_body_2026-12-04.bin")
    private val hdr = String(res("signed_hdr_2026-12-04.b64")).trim()
    private val b64 = Base64.getEncoder()

    private fun envelope(): JsonObject = Json.parseToJsonElement(String(Base64.getDecoder().decode(hdr))).jsonObject
    private fun reHeader(change: (MutableMap<String, kotlinx.serialization.json.JsonElement>) -> Unit): String {
        val m = envelope().toMutableMap(); change(m)
        return b64.encodeToString(JsonObject(m).toString().toByteArray())
    }

    @Test fun liveSignedFeedVerifies() {
        val r = FeedIntegrity.check(body, hdr)
        assertEquals(r.detail, Verdict.VALID, r.verdict)
        assertEquals("a995fec5d00351cbc5ae4df737ffbdd3", r.kid)
    }

    @Test fun oneByteTamperIsInvalid() {
        val t = body.copyOf(); t[5000] = (t[5000].toInt() xor 1).toByte()
        assertEquals(Verdict.INVALID, FeedIntegrity.check(t, hdr).verdict)
    }

    @Test fun truncatedBodyIsInvalid() =
        assertEquals(Verdict.INVALID, FeedIntegrity.check(body.copyOf(body.size - 1), hdr).verdict)

    @Test fun editedManifestFieldBreaksTheSignature() {
        // signed_at changed, body untouched: hash still matches, composite signature must fail.
        val h = reHeader { it["signed_at"] = JsonPrimitive("2030-01-01T00:00:00Z") }
        assertEquals(Verdict.INVALID, FeedIntegrity.check(body, h).verdict)
    }

    @Test fun flippedMlDsaHalfIsInvalid() {
        val sig = Base64.getDecoder().decode((envelope()["sig"] as JsonPrimitive).content)
        sig[10] = (sig[10].toInt() xor 1).toByte()
        val h = reHeader { it["sig"] = JsonPrimitive(b64.encodeToString(sig)) }
        val r = FeedIntegrity.check(body, h)
        assertEquals(Verdict.INVALID, r.verdict); assert(r.detail.contains("ml-dsa false")) { r.detail }
    }

    @Test fun flippedEd25519HalfIsInvalid() {
        val sig = Base64.getDecoder().decode((envelope()["sig"] as JsonPrimitive).content)
        sig[3309 + 10] = (sig[3309 + 10].toInt() xor 1).toByte()
        val h = reHeader { it["sig"] = JsonPrimitive(b64.encodeToString(sig)) }
        val r = FeedIntegrity.check(body, h)
        assertEquals(Verdict.INVALID, r.verdict); assert(r.detail.contains("ed25519 false")) { r.detail }
    }

    @Test fun unpinnedKeyIsNotTrusted() =
        assertEquals(Verdict.UNTRUSTED_KEY, FeedIntegrity.check(body, hdr, keys = emptyList()).verdict)

    @Test fun revokedKeyIsReportedAsRevoked() {
        val k = PinnedKeys.PHOENIX_FEED_KEYS[0].copy(status = "revoked")
        assertEquals(Verdict.REVOKED, FeedIntegrity.check(body, hdr, keys = listOf(k)).verdict)
    }

    @Test fun wrongExpectedContextIsRefused() =
        assertEquals(Verdict.WRONG_CONTEXT, FeedIntegrity.check(body, hdr, expectCtx = "ingv.fused").verdict)

    @Test fun unknownEnvelopeFieldIsMalformed() =
        assertEquals(Verdict.MALFORMED, FeedIntegrity.check(body, reHeader { it["extra"] = JsonPrimitive("x") }).verdict)

    @Test fun unsignedAndNoneMarkersAreNotValid() {
        assertEquals(Verdict.UNSIGNED, FeedIntegrity.check(body, null).verdict)
        assertEquals(Verdict.UNSIGNED, FeedIntegrity.check(body, "UNSIGNED").verdict)
        assertEquals(Verdict.UNSIGNED, FeedIntegrity.check(body, "NONE").verdict)
    }

    @Test fun garbageHeaderIsMalformed() =
        assertEquals(Verdict.MALFORMED, FeedIntegrity.check(body, "not-base64!!").verdict)
}
