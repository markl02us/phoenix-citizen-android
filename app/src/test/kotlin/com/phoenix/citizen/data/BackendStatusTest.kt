package com.phoenix.citizen.data

import com.phoenix.citizen.data.model.BackendStatus
import com.phoenix.citizen.data.model.BackendStatusCheck
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant

/**
 * Settings > "Backend status" must end in an honest terminal state. Up to 2.1.7 it decoded the old
 * {count, warnings} object, the live server sends an array, and the screen said "Loading…" forever.
 */
class BackendStatusTest {
    /** Recorded from https://adr-wildfire.com/api/source_health at the response's Date header. */
    private val live = javaClass.classLoader!!.getResourceAsStream("backend/source_health_2026-12-04.json")!!
        .readBytes().decodeToString()
    private val recordedAt = Instant.parse("2026-12-04T11:32:39Z")

    @Test fun liveServerAnswerIsReachableWithItsRealCounts() {
        // 13 sources, all with rows in 24 h; newest row 11:23:35 -> 9 min before the recording.
        assertEquals(BackendStatus.Reachable(sources = 13, activeLast24h = 13, newestAgeMin = 9),
            BackendStatusCheck.classify(200, live, recordedAt))
    }

    @Test fun sourceWithNoRowsIn24hIsNotCountedActive() {
        val body = """[{"source":"a","last_ts":"2026-12-04T10:00:00+00:00","n_24h":3},
                       {"source":"b","last_ts":"2026-12-01T10:00:00+00:00","n_24h":0}]"""
        assertEquals(BackendStatus.Reachable(2, 1, 92),
            BackendStatusCheck.classify(200, body, recordedAt))
    }

    @Test fun oldObjectShapeIsReportedUnreadableNotLoading() {
        val s = BackendStatusCheck.classify(200, """{"count":3,"warnings":[]}""", recordedAt)
        assertTrue(s.toString(), s is BackendStatus.BadResponse)
    }

    @Test fun removedRouteIsABadResponseWithItsCode() {
        assertEquals(BackendStatus.BadResponse(404, "HTTP 404"),
            BackendStatusCheck.classify(404, "<!doctype html><title>404 Not Found</title>", recordedAt))
    }

    @Test fun htmlWith200IsUnreadable() {
        assertEquals(BackendStatus.BadResponse(200, "not JSON"),
            BackendStatusCheck.classify(200, "<!DOCTYPE html><html lang=\"it\">", recordedAt))
    }

    @Test fun emptyBodyIsUnreadable() {
        assertTrue(BackendStatusCheck.classify(200, null, recordedAt) is BackendStatus.BadResponse)
    }

    @Test fun hangingServerTimesOutWithinTheBound() = runBlocking {
        val t0 = System.nanoTime()
        val s = BackendStatusCheck.run(timeoutMs = 300) { delay(60_000); 200 to live }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(s.toString(), s is BackendStatus.TimedOut)
        assertTrue("took $ms ms", ms < 5_000)
    }

    @Test fun okHttpSocketTimeoutIsTimedOut() = runBlocking {
        val s = BackendStatusCheck.run { throw SocketTimeoutException("timeout") }
        assertTrue(s.toString(), s is BackendStatus.TimedOut)
    }

    @Test fun noNetworkIsUnreachable() = runBlocking {
        val s = BackendStatusCheck.run { throw UnknownHostException("adr-wildfire.com") }
        assertTrue(s.toString(), s is BackendStatus.Unreachable)
    }

    @Test fun everyOutcomeIsTerminal() = runBlocking {
        val fetches: List<suspend () -> Pair<Int, String?>> = listOf(
            { 200 to live }, { 500 to "oops" }, { 200 to "[]" }, { 200 to "{}" },
            { throw IllegalStateException("x") }, { throw SocketTimeoutException() },
        )
        for (f in fetches) {
            val s = BackendStatusCheck.run(timeoutMs = 300, now = { recordedAt }, fetch = f)
            assertTrue("stuck on $s", s != BackendStatus.Checking)
        }
    }
}
