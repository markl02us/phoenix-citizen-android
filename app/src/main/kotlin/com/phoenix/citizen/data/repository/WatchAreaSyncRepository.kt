package com.phoenix.citizen.data.repository

import com.phoenix.citizen.data.api.NetworkModule
import com.phoenix.citizen.data.api.PhoenixApiV2
import com.phoenix.citizen.data.model.WatchArea
import com.phoenix.citizen.data.model.WatchAreaDto
import com.phoenix.citizen.data.model.WatchAreasSyncRequest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Keeps this device's watch areas in step with the server, so an area created on
 * the phone is visible on the web and vice versa.
 *
 * Before this existed the two surfaces were completely unlinked: the app stored
 * areas only in DataStore and never told the server, while the web wrote
 * area_alert_subscriptions that the phone never read.
 *
 * DESIGN
 *  - SERVER IS AUTHORITATIVE. After a successful sync the local set is replaced
 *    with what the server returned.
 *  - LOCAL IS A FALLBACK, NOT A SECOND SOURCE OF TRUTH. If the network is down
 *    or the call fails, [syncNow] returns false and leaves DataStore untouched;
 *    the caller carries on checking the local areas. A user must never lose fire
 *    alerts because sync failed — that is the whole point of the feature.
 *  - CONFLICTS: last-write-wins per area on [WatchArea.updatedUtc], resolved
 *    server-side. Deletions travel as tombstones so they aren't resurrected.
 */
class WatchAreaSyncRepository(
    private val store: AreaAlertStore,
    private val prefs: DevicePrefs,
    private val api: PhoenixApiV2 = NetworkModule.apiV2,
) {

    private val isoUtc = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    private fun iso(ms: Long): String = isoUtc.format(Date(if (ms > 0) ms else System.currentTimeMillis()))

    /**
     * Push local areas + tombstones, then adopt the merged server truth.
     *
     * @return true if the server round trip succeeded and local state now
     *         reflects it; false if we could not reach the server (local state
     *         left exactly as it was).
     */
    suspend fun syncNow(): Boolean {
        val token = runCatching { prefs.getOrCreateDeviceHash() }.getOrNull()
        if (token.isNullOrBlank()) return false

        val local = runCatching { store.getAreas() }.getOrDefault(emptyList())
        val tombstones = runCatching { store.getTombstones() }.getOrDefault(emptyMap())

        val payload = buildList {
            local.forEach { a ->
                add(
                    WatchAreaDto(
                        areaId = a.id,
                        label = a.label,
                        lat = a.lat,
                        lon = a.lon,
                        radiusKm = a.radiusKm,
                        approachKm = a.approachKm,
                        enabled = if (a.enabled) 1 else 0,
                        deleted = 0,
                        // Fall back to createdUtc for areas written by ≤2.1.4,
                        // which had no updatedUtc.
                        tsUpdated = iso(if (a.updatedUtc > 0) a.updatedUtc else a.createdUtc),
                    )
                )
            }
            tombstones.forEach { (id, ts) ->
                // A tombstone still needs coordinates to pass server validation;
                // 0,0 is fine because the server skips the AOI check for deletes.
                add(
                    WatchAreaDto(
                        areaId = id, label = "", lat = 0.0, lon = 0.0,
                        radiusKm = 10.0, approachKm = 10.0,
                        enabled = 0, deleted = 1, tsUpdated = iso(ts),
                    )
                )
            }
        }

        val resp = try {
            val r = api.watchAreasSync(WatchAreasSyncRequest(clientToken = token, areas = payload))
            if (r.isSuccessful) r.body() else null
        } catch (_: Throwable) {
            null
        } ?: return false

        // Adopt server truth. The server already excluded tombstoned areas from
        // `areas`, so this both applies remote additions and honours local deletes.
        val merged = resp.areas
            .filter { it.deleted == 0 }
            .map { dto ->
                val existing = local.firstOrNull { it.id == dto.areaId }
                WatchArea(
                    id = dto.areaId,
                    label = dto.label.ifBlank { existing?.label ?: "Area" },
                    lat = dto.lat,
                    lon = dto.lon,
                    radiusKm = dto.radiusKm,
                    approachKm = dto.approachKm,
                    enabled = dto.enabled != 0,
                    createdUtc = existing?.createdUtc ?: System.currentTimeMillis(),
                    updatedUtc = dto.tsUpdated?.let { parseIso(it) } ?: System.currentTimeMillis(),
                )
            }

        store.replaceAll(merged)
        // The server has the tombstones now; stop resending them.
        store.clearTombstones(resp.deletedAreaIds.ifEmpty { tombstones.keys.toList() })
        return true
    }

    private fun parseIso(s: String): Long? =
        runCatching { isoUtc.parse(s)?.time }.getOrNull()
}
