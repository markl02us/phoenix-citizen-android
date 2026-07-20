package com.phoenix.citizen.alerts

import com.phoenix.citizen.data.model.AreaAlertState
import com.phoenix.citizen.data.model.FiresNearResponse
import com.phoenix.citizen.data.model.NearbyFire
import com.phoenix.citizen.data.model.WatchArea

/**
 * Pure decision logic for area alerts — no Android, no I/O, fully unit-testable.
 *
 * Given a watch area, the fires the backend reports inside/approaching it, and
 * the prior per-area bookkeeping, decide:
 *   - whether to raise a notification (and its bilingual copy), and
 *   - the updated [AreaAlertState] to persist.
 *
 * Rules:
 *   - A detection is announced at most once per area (dedupe by detection_id).
 *   - "Inside" (a fire within the inner ring) outranks "approaching".
 *   - A short cooldown prevents an ongoing fire — which keeps producing new
 *     detection ids — from spamming the user; new detections during the cooldown
 *     are silently folded in (marked seen) so they don't re-fire afterwards.
 *   - "Moving closer" is added when the nearest fire is meaningfully closer than
 *     it was on the previous check.
 */
object AreaAlertLogic {

    const val NOTIFIED_ID_CAP = 300
    const val DEFAULT_COOLDOWN_MS = 15 * 60 * 1000L
    const val TREND_EPS_KM = 1.0

    const val CLASS_INSIDE = "inside"
    const val CLASS_APPROACHING = "approaching"

    const val ORIGIN_SATELLITE = "satellite"
    const val ORIGIN_CITIZEN = "citizen"
    const val ORIGIN_GROUND_RELAY = "ground_relay"

    /**
     * A hit with no `origin` is satellite: the field only appears on responses
     * to include_citizen=1 clients, and before it existed /api/fires_near
     * returned satellite detections exclusively.
     */
    fun originOf(fire: NearbyFire): String = fire.origin ?: ORIGIN_SATELLITE

    fun isSatellite(fire: NearbyFire): Boolean = originOf(fire) == ORIGIN_SATELLITE

    /**
     * Notification identity. Satellite keeps the historical "areaId:class" key
     * verbatim so existing installs keep replacing (not stacking) their alerts.
     * Non-satellite origins get their own slot, so a citizen report can never
     * silently overwrite a live satellite fire alert for the same area.
     */
    fun dedupeKeyFor(area: WatchArea, classification: String, origin: String): String =
        if (origin == ORIGIN_SATELLITE) "${area.id}:$classification"
        else "${area.id}:$classification:$origin"

    data class PlannedNotification(
        val classification: String,   // CLASS_INSIDE | CLASS_APPROACHING
        val priorityHigh: Boolean,
        val title: String,
        val body: String,
        val dedupeKey: String,
    )

    data class Plan(
        val notifications: List<PlannedNotification>,
        val newState: AreaAlertState,
    )

    fun plan(
        area: WatchArea,
        resp: FiresNearResponse,
        prior: AreaAlertState,
        nowMs: Long,
        lang: String,
        cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    ): Plan {
        val notified = prior.notifiedIds.toHashSet()
        val inside = resp.inside
        val approaching = resp.approaching
        val allFires = inside + approaching
        val currentNearest = allFires.minOfOrNull { it.distanceKm }

        val newInside = inside.filter { it.detectionId !in notified }
        val newApproaching = approaching.filter { it.detectionId !in notified }
        val hasNew = newInside.isNotEmpty() || newApproaching.isNotEmpty()

        // Nothing new to announce — just refresh the nearest distance for trend.
        if (!hasNew) {
            return Plan(
                emptyList(),
                prior.copy(lastNearestKm = currentNearest ?: prior.lastNearestKm),
            )
        }

        val coveredIds = capIds(prior.notifiedIds, allFires.map { it.detectionId })
        val withinCooldown =
            prior.lastNotifiedAtMs != 0L && (nowMs - prior.lastNotifiedAtMs) < cooldownMs

        if (withinCooldown) {
            // Acknowledge the new detections silently so they don't fire later.
            return Plan(
                emptyList(),
                prior.copy(
                    notifiedIds = coveredIds,
                    lastNearestKm = currentNearest ?: prior.lastNearestKm,
                ),
            )
        }

        val priorNearest = prior.lastNearestKm
        val movingCloser = priorNearest != null && currentNearest != null &&
            currentNearest < priorNearest - TREND_EPS_KM

        val notif =
            if (newInside.isNotEmpty()) buildInside(area, inside.first(), lang)
            else buildApproaching(area, approaching.first(), movingCloser, lang)

        return Plan(
            listOf(notif),
            prior.copy(
                notifiedIds = coveredIds,
                lastNearestKm = currentNearest ?: prior.lastNearestKm,
                lastNotifiedAtMs = nowMs,
            ),
        )
    }

    /** Merge prior + current detection ids, de-duplicated, keeping the most recent CAP. */
    fun capIds(prior: List<Long>, current: List<Long>): List<Long> {
        val merged = LinkedHashSet<Long>(prior.size + current.size)
        merged.addAll(prior)
        merged.addAll(current)
        val list = merged.toList()
        return if (list.size <= NOTIFIED_ID_CAP) list else list.takeLast(NOTIFIED_ID_CAP)
    }

    private fun buildInside(area: WatchArea, nearest: NearbyFire, lang: String): PlannedNotification {
        val km = fmtKm(nearest.distanceKm)
        val origin = originOf(nearest)
        val title: String
        val body: String
        if (isSatellite(nearest)) {
            // UNCHANGED from 2.1.4 — satellite wording must not regress.
            if (lang == "en") {
                title = "🔥 Fire in your area “${area.label}”"
                body = "A fire was detected ~$km km from the centre of “${area.label}”. " +
                    "Open the map to see it, and follow official channels (Fire Brigade 115, Civil Protection)."
            } else {
                title = "🔥 Incendio nell'area «${area.label}»"
                body = "Rilevato un incendio a ~$km km dal centro di «${area.label}». " +
                    "Apri la mappa per vederlo e segui i canali ufficiali (Vigili del Fuoco 115, Protezione Civile)."
            }
        } else {
            // Citizen / ground-relay. Must NOT read as a satellite detection.
            // These rows are status-gated server-side to cross_validated/confirmed,
            // so "verificata" is accurate — the report was corroborated.
            val relay = origin == ORIGIN_GROUND_RELAY
            if (lang == "en") {
                title = "🔥 Fire reported in your area “${area.label}”"
                val who = if (relay) "A citizen report relayed from the ground" else "A citizen report"
                body = "$who (verified) places a fire ~$km km from the centre of “${area.label}”. " +
                    "This is an eyewitness report corroborated by other sources, not a satellite detection. " +
                    "Open the map to see it, and follow official channels (Fire Brigade 115, Civil Protection)."
            } else {
                title = "🔥 Incendio segnalato nell'area «${area.label}»"
                val who = if (relay) "Segnalazione di un cittadino via relè a terra" else "Segnalazione di un cittadino"
                body = "$who (verificata): incendio a ~$km km dal centro di «${area.label}». " +
                    "È una segnalazione confermata da altre fonti, non un rilevamento satellitare. " +
                    "Apri la mappa per vederla e segui i canali ufficiali (Vigili del Fuoco 115, Protezione Civile)."
            }
        }
        return PlannedNotification(
            CLASS_INSIDE, true, title, body, dedupeKeyFor(area, CLASS_INSIDE, origin),
        )
    }

    private fun buildApproaching(
        area: WatchArea,
        nearest: NearbyFire,
        movingCloser: Boolean,
        lang: String,
    ): PlannedNotification {
        val km = fmtKm(nearest.distanceKm)
        val origin = originOf(nearest)
        val title: String
        val body: String
        if (isSatellite(nearest)) {
            // UNCHANGED from 2.1.4 — satellite wording must not regress.
            if (lang == "en") {
                title = "⚠️ Fire approaching your area “${area.label}”"
                val closer = if (movingCloser) " It's moving closer." else ""
                body = "A fire was detected ~$km km ${nearest.compass} of “${area.label}”.$closer " +
                    "Open the map to see it and follow official channels (Fire Brigade 115)."
            } else {
                title = "⚠️ Incendio vicino all'area «${area.label}»"
                val closer = if (movingCloser) " Si sta avvicinando." else ""
                body = "Rilevato un incendio a ~$km km a ${compassIt(nearest.compass)} da «${area.label}».$closer " +
                    "Apri la mappa per vederlo e segui i canali ufficiali (Vigili del Fuoco 115)."
            }
        } else {
            val relay = origin == ORIGIN_GROUND_RELAY
            if (lang == "en") {
                title = "⚠️ Fire reported near your area “${area.label}”"
                val closer = if (movingCloser) " It's moving closer." else ""
                val who = if (relay) "A citizen report relayed from the ground" else "A citizen report"
                body = "$who (verified) places a fire ~$km km ${nearest.compass} of “${area.label}”.$closer " +
                    "This is an eyewitness report corroborated by other sources, not a satellite detection. " +
                    "Open the map to see it and follow official channels (Fire Brigade 115)."
            } else {
                title = "⚠️ Incendio segnalato vicino all'area «${area.label}»"
                val closer = if (movingCloser) " Si sta avvicinando." else ""
                val who = if (relay) "Segnalazione di un cittadino via relè a terra" else "Segnalazione di un cittadino"
                body = "$who (verificata): incendio a ~$km km a ${compassIt(nearest.compass)} da «${area.label}».$closer " +
                    "È una segnalazione confermata da altre fonti, non un rilevamento satellitare. " +
                    "Apri la mappa per vederla e segui i canali ufficiali (Vigili del Fuoco 115)."
            }
        }
        return PlannedNotification(
            CLASS_APPROACHING, true, title, body, dedupeKeyFor(area, CLASS_APPROACHING, origin),
        )
    }

    /** Distance: one decimal under 10 km, whole km above. */
    fun fmtKm(km: Double): String =
        if (km < 10.0) ((km * 10).toLong() / 10.0).toString() else km.toLong().toString()

    /** English 16-point compass → Italian abbreviation (E=Est stays, W=Ovest→O). */
    fun compassIt(c: String): String =
        c.map { ch -> if (ch == 'W') 'O' else ch }.joinToString("")
}
