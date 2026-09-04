package com.phoenix.citizen.alerts

/**
 * Turning a finished area check into the line(s) the Alerts screen shows.
 *
 * WHY THIS IS ITS OWN FILE. The decision used to live inside the `AreaAlertsScreen` composable,
 * where nothing could test it, and it was wrong in a way no one could see:
 *
 *     s.results.joinToString("\n") { ... }
 *
 * An area whose request failed was dropped from `results` entirely, while `ranAreas` still counted
 * it. So N areas with zero results joined to an EMPTY STRING, and the screen rendered a blank
 * space under the "Check now" button. Not an error. Not "all clear". Nothing — which a reader
 * takes as "no fires near me".
 *
 * That is live today. `/api/fires_near` 404s in production because the deployed Worker predates
 * the route, so EVERY area fails and every user pressing "Check now" sees the blank panel. The
 * people this app exists for are in Sicily during fire season.
 *
 * Pure, so it can be tested without a Context, an emulator, or the network. The labels are passed
 * in because they come from string resources in two languages.
 */
object AreaCheckSummaryText {

    /**
     * @param none      shown when there are no active areas at all
     * @param clear     per-area suffix when the area was checked and is quiet
     * @param inside    unit label for fires inside the area
     * @param approaching unit label for fires approaching the area
     * @param failed    per-area suffix when the server could not be asked
     */
    fun render(
        summary: AreaAlertChecker.CheckSummary,
        none: String,
        clear: String,
        inside: String,
        approaching: String,
        failed: String,
    ): String {
        if (summary.ranAreas == 0) return none
        val body = summary.results.joinToString("\n") { r ->
            when {
                !r.checked -> "• ${r.label}: $failed"
                r.inside == 0 && r.approaching == 0 -> "• ${r.label}: $clear"
                else -> "• ${r.label}: ${r.inside} $inside, ${r.approaching} $approaching"
            }
        }
        // Belt and braces. Even if some future path drops an area from `results` again, N areas
        // must never render as an empty string — silence here reads as reassurance.
        return body.ifEmpty { failed }
    }
}
