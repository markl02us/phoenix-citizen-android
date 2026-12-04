package com.phoenix.citizen.security

/**
 * PHOENIX detections-feed key set (PUBLIC keys only), pinned in the app on purpose: the app never trusts
 * the key list the server it is judging hands out. Same set as cf_edge/src/feed_keys.ts and the
 * phoenix-outcome grader. Fingerprint A995 FEC5 D003 51CB C5AE 4DF7 37FF BDD3.
 * pub = ML-DSA-65 public key (1952 B) || Ed25519 public key (32 B), base64.
 */
object PinnedKeys {
    data class FeedKey(val kid: String, val alg: String, val pubB64: String, val status: String)

    val PHOENIX_FEED_KEYS: List<FeedKey> = listOf(
        FeedKey(
            kid = "a995fec5d00351cbc5ae4df737ffbdd3",
            alg = "id-MLDSA65-Ed25519-SHA512",
            pubB64 = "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",
            status = "active",
        ),
    )
}
