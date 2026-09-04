package com.phoenix.citizen

import com.phoenix.citizen.alerts.AreaAlertChecker.AreaResult
import com.phoenix.citizen.alerts.AreaAlertChecker.CheckSummary
import com.phoenix.citizen.alerts.AreaCheckSummaryText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Alerts screen must never render a blank panel after a check.
 *
 * The bug this pins: an area whose `/api/fires_near` request failed was dropped from `results`
 * while `ranAreas` still counted it, and the screen joined `results` into a string. N areas with
 * zero results joined to "" and the panel rendered empty — not an error, not "all clear", just
 * nothing, which a reader takes as "no fires near me".
 *
 * It is live: `/api/fires_near` 404s in production because the deployed Worker predates the route,
 * so every area fails and every user pressing "Check now" gets the blank panel.
 *
 * The logic sat inside a composable where no test could reach it, which is why it stayed wrong.
 */
class AreaCheckSummaryTextTest {

    private val NONE = "No active areas to check."
    private val CLEAR = "all clear, no fires"
    private val INSIDE = "inside"
    private val APPROACHING = "approaching"
    private val FAILED = "could not check"

    private fun render(s: CheckSummary) =
        AreaCheckSummaryText.render(s, NONE, CLEAR, INSIDE, APPROACHING, FAILED)

    @Test
    fun `a failed area says so instead of vanishing`() {
        val s = CheckSummary(
            ranAreas = 1, posted = 0,
            results = listOf(AreaResult("Alessandria della Rocca", 0, 0, 0, checked = false)),
            failedAreas = 1,
        )
        val out = render(s)
        assertTrue("must name the area", out.contains("Alessandria della Rocca"))
        assertTrue("must say it could not be checked", out.contains(FAILED))
        assertTrue("must NOT claim all clear", !out.contains(CLEAR))
    }

    @Test
    fun `every area failing never renders an empty string`() {
        // The exact production shape today: the endpoint 404s, so nothing succeeds.
        val s = CheckSummary(
            ranAreas = 2, posted = 0,
            results = listOf(
                AreaResult("A", 0, 0, 0, checked = false),
                AreaResult("B", 0, 0, 0, checked = false),
            ),
            failedAreas = 2,
        )
        assertTrue("blank is the failure mode being fixed", render(s).isNotBlank())
    }

    @Test
    fun `results dropped entirely still cannot render blank`() {
        // Belt and braces: if some future path drops a failed area from `results` again, the
        // panel must still not go silent. ranAreas says two areas were attempted.
        val s = CheckSummary(ranAreas = 2, posted = 0, results = emptyList(), failedAreas = 2)
        assertEquals(FAILED, render(s))
    }

    @Test
    fun `a genuinely quiet area still reads all clear`() {
        // The fix must not turn a real all-clear into an error; that would be the opposite lie.
        val s = CheckSummary(
            ranAreas = 1, posted = 0,
            results = listOf(AreaResult("Cammarata", 0, 0, 0, checked = true)),
        )
        val out = render(s)
        assertTrue(out.contains(CLEAR))
        assertTrue(!out.contains(FAILED))
    }

    @Test
    fun `counts are shown when there are fires`() {
        val s = CheckSummary(
            ranAreas = 1, posted = 1,
            results = listOf(AreaResult("Cammarata", 2, 1, 1, checked = true)),
        )
        val out = render(s)
        assertTrue(out.contains("2 $INSIDE"))
        assertTrue(out.contains("1 $APPROACHING"))
    }

    @Test
    fun `a mixed check reports each area honestly`() {
        // The case that matters most: one area answered, one did not. Reporting only the answered
        // one would imply the other was fine.
        val s = CheckSummary(
            ranAreas = 2, posted = 0,
            results = listOf(
                AreaResult("Answered", 0, 0, 0, checked = true),
                AreaResult("Unreachable", 0, 0, 0, checked = false),
            ),
            failedAreas = 1,
        )
        val out = render(s)
        assertTrue(out.contains("Answered: $CLEAR"))
        assertTrue(out.contains("Unreachable: $FAILED"))
        assertEquals("one line per area", 2, out.lines().size)
    }

    @Test
    fun `no areas at all is its own message, not a failure`() {
        assertEquals(NONE, render(CheckSummary(0, 0, emptyList())))
    }
}
