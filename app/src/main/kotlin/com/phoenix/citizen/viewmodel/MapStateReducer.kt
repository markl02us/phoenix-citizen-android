package com.phoenix.citizen.viewmodel

import com.phoenix.citizen.data.model.Detection

/**
 * What the map should show after a viewport load finishes.
 *
 * WHY THIS IS PURE AND SEPARATE. `fetchDetections` swallowed every failure into `emptyList()`,
 * and the view model then did:
 *
 *     _state.value = MapState(detections = list, loading = false)
 *
 * Two consequences, both bad, and neither visible in the code that caused them:
 *
 *   1. A FAILED LOAD LOOKED EXACTLY LIKE "NO FIRES". Same empty list, same state, no flag. On the
 *      one screen a person in Sicily opens to decide whether a fire is near them, a dropped
 *      connection painted an empty map and the map said nothing was wrong.
 *   2. A FAILED LOAD ERASED FIRES ALREADY ON SCREEN, because the assignment replaced the whole
 *      state rather than updating it. Panning on a flaky connection wiped real detections.
 *
 * So a failure now keeps the last good detections and says the refresh failed. Showing stale
 * fires with a "could not refresh" notice is honest; showing none is not.
 */
object MapStateReducer {

    /**
     * @param prev   the state before the load
     * @param result the fetched detections, or null when the fetch FAILED (empty list means the
     *               fetch succeeded and there genuinely are no fires — the distinction this whole
     *               file exists to preserve)
     */
    fun reduce(prev: MapState, result: List<Detection>?): MapState =
        if (result == null) {
            // Keep what we had. An empty map is a claim, and we have no basis for it.
            prev.copy(loading = false, loadFailed = true)
        } else {
            MapState(detections = result, loading = false, loadFailed = false)
        }
}
