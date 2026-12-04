package com.phoenix.citizen.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.phoenix.citizen.data.model.Detection
import com.phoenix.citizen.data.repository.ReportRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class MapState(
    val detections: List<Detection> = emptyList(),
    val loading: Boolean = false,
    /**
     * The last load could not reach the backend. The detections above are then STALE, not
     * absent — distinguishing the two is the point. See [MapStateReducer].
     */
    val loadFailed: Boolean = false,
)

class MapViewModel(app: Application) : AndroidViewModel(app) {
    private val repo = ReportRepository(app)
    private val _state = MutableStateFlow(MapState())
    val state: StateFlow<MapState> = _state.asStateFlow()

    fun loadForViewport(south: Double, west: Double, north: Double, east: Double) {
        viewModelScope.launch {
            _state.value = _state.value.copy(loading = true)
            // null means the fetch FAILED. An empty list means it succeeded and there are no
            // fires. Collapsing those two into `emptyList()` is what made a dropped connection
            // paint a reassuring empty map.
            val list = repo.fetchDetectionsOrNull("24h", south, west, north, east)
            _state.value = MapStateReducer.reduce(_state.value, list)
            // Lets Settings say how many map fires are in PHOENIX's verified signed copy. Display only.
            if (list != null) com.phoenix.citizen.security.FeedCoverage.publishMap(list)
        }
    }
}
