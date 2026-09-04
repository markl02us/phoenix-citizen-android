package com.phoenix.citizen

import com.phoenix.citizen.data.model.Detection
import com.phoenix.citizen.viewmodel.MapState
import com.phoenix.citizen.viewmodel.MapStateReducer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An empty map is a claim. A failed load gives no basis for it.
 *
 * `fetchDetections` swallowed every failure into `emptyList()` and the view model replaced the
 * whole state with it, so a dropped connection (a) painted an empty map that looked exactly like
 * "no fires near you", and (b) erased fires that were already drawn. On the screen a person in
 * Sicily opens to decide whether to leave.
 */
class MapStateReducerTest {

    private var seq = 0L
    private fun det(tag: String) = Detection(
        id = ++seq, source = tag, lat = 37.5, lng = 14.0,
        timestamp = "2026-09-04T10:00:00Z",
    )

    @Test
    fun `a failed load keeps the fires already on screen`() {
        val prev = MapState(detections = listOf(det("a"), det("b")), loading = true)
        val next = MapStateReducer.reduce(prev, null)
        assertEquals("stale is better than erased", 2, next.detections.size)
        assertTrue(next.loadFailed)
        assertFalse(next.loading)
    }

    @Test
    fun `a failed load is distinguishable from an empty result`() {
        val prev = MapState(detections = emptyList(), loading = true)
        val failed = MapStateReducer.reduce(prev, null)
        val empty = MapStateReducer.reduce(prev, emptyList())
        assertTrue("the failure must be flagged", failed.loadFailed)
        assertFalse("a real all-clear must not be", empty.loadFailed)
        // The bug was that these two were the same value. If they ever compare equal again, the
        // map is back to reporting a dropped connection as "no fires".
        assertTrue("failure and no-fires must not be the same state", failed != empty)
    }

    @Test
    fun `a successful load clears a previous failure`() {
        val prev = MapState(detections = listOf(det("old")), loading = true, loadFailed = true)
        val next = MapStateReducer.reduce(prev, listOf(det("new")))
        assertFalse(next.loadFailed)
        assertEquals(listOf("new"), next.detections.map { it.source })
    }

    @Test
    fun `a successful empty load really does clear the map`() {
        // The fix must not make stale markers permanent: when the backend answers and says there
        // is nothing, the map must empty out.
        val prev = MapState(detections = listOf(det("gone")), loading = true)
        val next = MapStateReducer.reduce(prev, emptyList())
        assertTrue(next.detections.isEmpty())
        assertFalse(next.loadFailed)
    }

    @Test
    fun `loading is always finished, either way`() {
        for (result in listOf(null, emptyList(), listOf(det("x")))) {
            assertFalse(
                "a spinner left running is its own kind of lie",
                MapStateReducer.reduce(MapState(loading = true), result).loading,
            )
        }
    }
}
