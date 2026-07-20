package com.phoenix.citizen.data.repository

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.phoenix.citizen.data.model.AreaAlertState
import com.phoenix.citizen.data.model.WatchArea
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

private val Context.areaAlertDataStore by preferencesDataStore(name = "area_alerts_prefs")

/**
 * Device-local persistence for the user's watch areas (range rings) and the
 * per-area notification bookkeeping. Everything lives on-device — no account,
 * no server-side list to leak. Serialized as JSON blobs inside DataStore.
 */
class AreaAlertStore(private val context: Context) {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private object Keys {
        val AREAS = stringPreferencesKey("watch_areas")
        val STATES = stringPreferencesKey("area_states")
        /**
         * Tombstones for areas deleted on this device while offline, as
         * "areaId:epochMs" entries. Without these a delete would be undone by the
         * next sync, because the server would still hold the row and push it back.
         * Cleared once the server acknowledges the deletion.
         */
        val TOMBSTONES = stringPreferencesKey("watch_area_tombstones")
    }

    private val areaListSer = ListSerializer(WatchArea.serializer())
    private val stateListSer = ListSerializer(AreaAlertState.serializer())

    val areasFlow: Flow<List<WatchArea>> = context.areaAlertDataStore.data.map { prefs ->
        decodeAreas(prefs[Keys.AREAS])
    }

    private fun decodeAreas(raw: String?): List<WatchArea> =
        if (raw.isNullOrBlank()) emptyList()
        else runCatching { json.decodeFromString(areaListSer, raw) }.getOrDefault(emptyList())

    private fun decodeStates(raw: String?): List<AreaAlertState> =
        if (raw.isNullOrBlank()) emptyList()
        else runCatching { json.decodeFromString(stateListSer, raw) }.getOrDefault(emptyList())

    suspend fun getAreas(): List<WatchArea> = areasFlow.first()

    /** Insert or replace (matched by id). */
    suspend fun upsert(area: WatchArea) {
        context.areaAlertDataStore.edit { prefs ->
            val current = decodeAreas(prefs[Keys.AREAS]).filterNot { it.id == area.id }
            prefs[Keys.AREAS] = json.encodeToString(areaListSer, current + area)
        }
    }

    suspend fun delete(id: String) {
        context.areaAlertDataStore.edit { prefs ->
            val areas = decodeAreas(prefs[Keys.AREAS]).filterNot { it.id == id }
            prefs[Keys.AREAS] = json.encodeToString(areaListSer, areas)
            val states = decodeStates(prefs[Keys.STATES]).filterNot { it.areaId == id }
            prefs[Keys.STATES] = json.encodeToString(stateListSer, states)
            // Record a tombstone so the next sync propagates the deletion instead
            // of the server resurrecting the area.
            val tomb = decodeTombstones(prefs[Keys.TOMBSTONES]).toMutableMap()
            tomb[id] = System.currentTimeMillis()
            prefs[Keys.TOMBSTONES] = encodeTombstones(tomb)
        }
    }

    // ────────────────────────── sync support ──────────────────────────

    private fun decodeTombstones(raw: String?): Map<String, Long> =
        if (raw.isNullOrBlank()) emptyMap()
        else raw.split('\n').mapNotNull { line ->
            val i = line.lastIndexOf(':')
            if (i <= 0) null else {
                val ts = line.substring(i + 1).toLongOrNull() ?: return@mapNotNull null
                line.substring(0, i) to ts
            }
        }.toMap()

    private fun encodeTombstones(m: Map<String, Long>): String =
        m.entries.joinToString("\n") { "${it.key}:${it.value}" }

    suspend fun getTombstones(): Map<String, Long> =
        decodeTombstones(context.areaAlertDataStore.data.first()[Keys.TOMBSTONES])

    /** Drop tombstones the server has acknowledged. */
    suspend fun clearTombstones(ids: Collection<String>) {
        if (ids.isEmpty()) return
        context.areaAlertDataStore.edit { prefs ->
            val tomb = decodeTombstones(prefs[Keys.TOMBSTONES]).toMutableMap()
            ids.forEach { tomb.remove(it) }
            prefs[Keys.TOMBSTONES] = encodeTombstones(tomb)
        }
    }

    /**
     * Replace the local area set with server truth after a successful sync.
     * Per-area notification STATE is preserved for surviving areas, so adopting
     * the server's list never re-notifies the user about a fire they already saw.
     */
    suspend fun replaceAll(areas: List<WatchArea>) {
        context.areaAlertDataStore.edit { prefs ->
            prefs[Keys.AREAS] = json.encodeToString(areaListSer, areas)
            val keep = areas.map { it.id }.toHashSet()
            val states = decodeStates(prefs[Keys.STATES]).filter { it.areaId in keep }
            prefs[Keys.STATES] = json.encodeToString(stateListSer, states)
        }
    }

    suspend fun setEnabled(id: String, enabled: Boolean) {
        context.areaAlertDataStore.edit { prefs ->
            val areas = decodeAreas(prefs[Keys.AREAS]).map {
                // Bump the sync clock so this toggle wins over an older server copy.
                if (it.id == id) it.copy(enabled = enabled, updatedUtc = System.currentTimeMillis()) else it
            }
            prefs[Keys.AREAS] = json.encodeToString(areaListSer, areas)
        }
    }

    suspend fun getState(areaId: String): AreaAlertState =
        decodeStates(context.areaAlertDataStore.data.first()[Keys.STATES])
            .firstOrNull { it.areaId == areaId }
            ?: AreaAlertState(areaId = areaId)

    suspend fun putState(state: AreaAlertState) {
        context.areaAlertDataStore.edit { prefs ->
            val others = decodeStates(prefs[Keys.STATES]).filterNot { it.areaId == state.areaId }
            prefs[Keys.STATES] = json.encodeToString(stateListSer, others + state)
        }
    }
}
