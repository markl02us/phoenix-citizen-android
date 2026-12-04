package com.phoenix.citizen.data.model

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.InterruptedIOException
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

/**
 * What Settings > "Backend status" shows. Every check ends in one of the terminal states; only
 * [Checking] means "still waiting", and [BackendStatusCheck.run] is bounded by a timeout.
 *
 * Up to 2.1.7 the screen showed "Loading…" whenever the result was null, and the result was null
 * on EVERY failure. /api/source_health now answers with a JSON array of per-source freshness rows
 * (live, 2026-12-04); the app still decoded the old {count, warnings} object, the decode threw,
 * the catch returned null, and the screen said "Loading…" forever. A timeout or a dead network
 * ended the same way.
 */
sealed interface BackendStatus {
    data object Checking : BackendStatus

    /**
     * The server answered with readable per-source data. Facts only: no "all systems nominal"
     * verdict, because the endpoint carries no health judgement and the app should not invent one.
     */
    data class Reachable(
        val sources: Int,
        /** Sources with at least one row in the last 24 h (n_24h > 0). */
        val activeLast24h: Int,
        /** Age of the newest row across all sources, minutes; null if no source gave a timestamp. */
        val newestAgeMin: Long?,
    ) : BackendStatus

    /** Answered, but not with something we can read (HTTP error code, HTML page, unknown JSON). */
    data class BadResponse(val httpCode: Int, val detail: String) : BackendStatus

    /** No answer: DNS, connection refused, TLS, no network. */
    data class Unreachable(val detail: String) : BackendStatus

    /** No answer in time (our overall bound, or OkHttp's connect/read timeout). */
    data class TimedOut(val detail: String) : BackendStatus
}

object BackendStatusCheck {
    /** Frozen 2026-12-04: longer than OkHttp's 15 s connect, shorter than a user's patience. */
    const val TIMEOUT_MS = 20_000L

    private val json = Json { ignoreUnknownKeys = true }

    /** Turns one HTTP answer from /api/source_health into a terminal state. Pure. */
    fun classify(httpCode: Int, body: String?, now: Instant): BackendStatus {
        if (httpCode !in 200..299) return BackendStatus.BadResponse(httpCode, "HTTP $httpCode")
        val el = try {
            json.parseToJsonElement(body ?: "")
        } catch (e: Exception) {
            return BackendStatus.BadResponse(httpCode, "not JSON")
        }
        return when (el) {
            // Live shape since Nov 2026: [{"source","last_ts","n_24h"}, ...]
            is JsonArray -> fromRows(el, now) ?: BackendStatus.BadResponse(httpCode, "unknown row shape")
            else -> BackendStatus.BadResponse(httpCode, "unknown shape")
        }
    }

    private fun fromRows(rows: JsonArray, now: Instant): BackendStatus.Reachable? {
        var active = 0
        var newest: Instant? = null
        for (r in rows) {
            val o = r as? JsonObject ?: return null
            o["source"]?.jsonPrimitive?.contentOrNull ?: return null
            val n24 = o["n_24h"]?.jsonPrimitive?.intOrNull ?: 0
            val ts = o["last_ts"]?.jsonPrimitive?.contentOrNull?.let(::parseTs)
            if (n24 > 0) active++
            if (ts != null && (newest == null || ts.isAfter(newest))) newest = ts
        }
        return BackendStatus.Reachable(
            sources = rows.size,
            activeLast24h = active,
            newestAgeMin = newest?.let { Duration.between(it, now).toMinutes() },
        )
    }

    private fun parseTs(s: String): Instant? =
        try { OffsetDateTime.parse(s).toInstant() } catch (_: Exception) {
            try { Instant.parse(s) } catch (_: Exception) { null }
        }

    /**
     * Runs one check: [fetch] returns (HTTP code, body). Never throws, never returns [BackendStatus.Checking].
     */
    suspend fun run(
        timeoutMs: Long = TIMEOUT_MS,
        now: () -> Instant = Instant::now,
        fetch: suspend () -> Pair<Int, String?>,
    ): BackendStatus = try {
        val (code, body) = withTimeout(timeoutMs) { fetch() }
        classify(code, body, now())
    } catch (e: TimeoutCancellationException) {
        BackendStatus.TimedOut("no answer in ${timeoutMs / 1000} s")
    } catch (e: InterruptedIOException) {
        // OkHttp's own connect/read timeouts (SocketTimeoutException is a subclass).
        BackendStatus.TimedOut(e.message?.take(80) ?: "socket timeout")
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e // the screen went away; let the coroutine end
    } catch (e: Exception) {
        BackendStatus.Unreachable(e.javaClass.simpleName + (e.message?.let { ": " + it.take(80) } ?: ""))
    }
}
