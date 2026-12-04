package com.phoenix.citizen.security

import com.phoenix.citizen.data.model.Detection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlin.math.abs

/**
 * How many of the fires on the map are also in PHOENIX's verified (signed, fresh) copy of the feed.
 *
 * The map draws the unsigned /api/detections. The signature check covers only /api/detections/signed.
 * Without this comparison the Settings screen could only say "the signed copy is genuine", and a reader
 * would take that to mean the map is genuine. This gives the honest number instead.
 *
 * Informational only: a fire that is not in the verified copy stays on the map. Public safety, never
 * fail closed.
 */
object FeedCoverage {

    data class Pos(val lat: Double, val lon: Double)

    /** A fire as drawn on the map: id as text (the signed feed carries ids as strings). */
    data class MapFire(val id: String?, val lat: Double, val lon: Double)

    data class Coverage(
        /** Map fires whose id is in the verified copy AND whose position agrees. */
        val covered: Int,
        /** All fires on the map. */
        val total: Int,
        /** Id found in the verified copy but at a different position: not counted as covered. */
        val positionMismatch: Int,
    )

    /** 0.001 deg is about 110 m: same point, allowing for float formatting between the two feeds. */
    const val POS_TOL_DEG = 0.001

    private val _mapFires = MutableStateFlow<List<MapFire>?>(null)
    /** The fires of the last successful map load; null until the map has loaded once. */
    val mapFires: StateFlow<List<MapFire>?> = _mapFires

    fun publishMap(detections: List<Detection>) {
        _mapFires.value = detections.map { MapFire(it.id?.toString(), it.lat, it.lon ?: it.lng) }
    }

    /** Rows of a signed feed body (already signature-checked by the caller). */
    fun parseRows(body: ByteArray): Map<String, Pos> {
        val root = Json.parseToJsonElement(String(body, Charsets.UTF_8)).jsonObject
        val rows = root["rows"] as? JsonArray ?: return emptyMap()
        val out = HashMap<String, Pos>(rows.size * 2)
        for (r in rows) {
            val o = r as? JsonObject ?: continue
            val id = (o["id"] as? JsonPrimitive)?.content ?: continue
            val lat = (o["lat"] as? JsonPrimitive)?.doubleOrNull ?: continue
            val lon = (o["lon"] as? JsonPrimitive)?.doubleOrNull ?: continue
            out[id] = Pos(lat, lon)
        }
        return out
    }

    fun compare(map: List<MapFire>, verified: Map<String, Pos>): Coverage {
        var covered = 0; var mismatch = 0
        for (f in map) {
            val v = f.id?.let { verified[it] } ?: continue
            if (abs(v.lat - f.lat) <= POS_TOL_DEG && abs(v.lon - f.lon) <= POS_TOL_DEG) covered++ else mismatch++
        }
        return Coverage(covered, map.size, mismatch)
    }

    /** "45 s", "12 min", "2 h 5 min", "3 d 4 h". Units read the same in Italian and English. */
    fun formatAge(seconds: Long): String {
        val s = abs(seconds)
        return when {
            s < 60 -> "$s s"
            s < 3600 -> "${s / 60} min"
            s < 86400 -> "${s / 3600} h ${(s % 3600) / 60} min"
            else -> "${s / 86400} d ${(s % 86400) / 3600} h"
        }
    }
}
