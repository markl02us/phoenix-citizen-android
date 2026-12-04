package com.phoenix.citizen.security

import com.phoenix.citizen.data.model.Detection
import com.phoenix.citizen.security.FeedCoverage.MapFire
import com.phoenix.citizen.security.FeedCoverage.Pos
import org.junit.Assert.assertEquals
import org.junit.Test

/** "N of M fires on the map are in the verified copy": the number Settings shows instead of implying the map is verified. */
class FeedCoverageTest {
    private val body = javaClass.classLoader!!.getResourceAsStream("feed/signed_body_2026-12-04.bin")!!.readBytes()
    private val rows = FeedCoverage.parseRows(body)

    @Test fun parsesEveryRowOfTheRealSignedFeed() {
        assertEquals(917, rows.size)
        assertEquals(Pos(38.15, 13.21), rows["234832"])
    }

    @Test fun mapBuiltFromTheVerifiedRowsIsFullyCovered() {
        val map = rows.map { (id, p) -> MapFire(id, p.lat, p.lon) }
        assertEquals(FeedCoverage.Coverage(917, 917, 0), FeedCoverage.compare(map, rows))
    }

    @Test fun fireMissingFromTheVerifiedCopyIsNotCovered() {
        val map = listOf(MapFire("234832", 38.15, 13.21), MapFire("999999999", 38.15, 13.21), MapFire(null, 37.0, 14.0))
        assertEquals(FeedCoverage.Coverage(1, 3, 0), FeedCoverage.compare(map, rows))
    }

    @Test fun sameIdAtAnotherPositionIsNotCovered() {
        // Same id, moved 0.01 deg (~1 km): an unsigned feed could relabel a fire; it must not count.
        val map = listOf(MapFire("234832", 38.16, 13.21), MapFire("234833", 38.15, 13.23 + 0.0009))
        assertEquals(FeedCoverage.Coverage(1, 2, 1), FeedCoverage.compare(map, rows))
    }

    @Test fun emptyVerifiedCopyCoversNothing() =
        assertEquals(FeedCoverage.Coverage(0, 1, 0), FeedCoverage.compare(listOf(MapFire("234832", 38.15, 13.21)), emptyMap()))

    @Test fun publishMapUsesIdAsTextAndLonFallsBackToLng() {
        FeedCoverage.publishMap(listOf(
            Detection(id = 234832, source = "wind_diff", lat = 38.15, lng = 13.21),
            Detection(id = 1, source = "x", lat = 1.0, lng = 2.0, lon = 3.0),
        ))
        assertEquals(listOf(MapFire("234832", 38.15, 13.21), MapFire("1", 1.0, 3.0)), FeedCoverage.mapFires.value)
    }

    @Test fun ageFormatting() {
        assertEquals("45 s", FeedCoverage.formatAge(45))
        assertEquals("12 min", FeedCoverage.formatAge(12 * 60 + 5))
        assertEquals("2 h 0 min", FeedCoverage.formatAge(7200))
        assertEquals("10 min", FeedCoverage.formatAge(-600))
        assertEquals("3 d 4 h", FeedCoverage.formatAge(3 * 86400 + 4 * 3600 + 59))
    }
}
