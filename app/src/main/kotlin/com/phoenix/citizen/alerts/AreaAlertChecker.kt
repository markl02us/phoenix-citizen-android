package com.phoenix.citizen.alerts

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.phoenix.citizen.MainActivity
import com.phoenix.citizen.PhoenixApp
import com.phoenix.citizen.R
import com.phoenix.citizen.data.api.NetworkModule
import com.phoenix.citizen.data.api.PhoenixApiV2
import com.phoenix.citizen.data.repository.AreaAlertStore
import com.phoenix.citizen.data.repository.DevicePrefs
import com.phoenix.citizen.data.repository.WatchAreaSyncRepository
import kotlinx.coroutines.flow.first

/**
 * Runs the area-alert check: for each enabled watch area, asks the backend which
 * fires are inside / approaching it, applies the pure [AreaAlertLogic], posts any
 * resulting local notification, and persists updated per-area state.
 *
 * Called from [com.phoenix.citizen.worker.SyncWorker] (every ~15 min) and from
 * the Alerts screen's "Check now" button.
 *
 * Delivery is entirely on-device polling + local notifications — it needs no
 * Firebase / FCM credentials and works on any Android 8+ device.
 */
class AreaAlertChecker(
    private val context: Context,
    private val store: AreaAlertStore = AreaAlertStore(context),
    private val prefs: DevicePrefs = DevicePrefs(context),
    private val api: PhoenixApiV2 = NetworkModule.apiV2,
    private val sync: WatchAreaSyncRepository = WatchAreaSyncRepository(store, prefs, api),
) {

    /**
     * One area's outcome. [checked] false means the server could not be asked -- the counts are
     * then meaningless and must not be shown as if they were zero.
     */
    data class AreaResult(
        val label: String,
        val inside: Int,
        val approaching: Int,
        val posted: Int,
        val checked: Boolean = true,
    )
    data class CheckSummary(
        val ranAreas: Int,
        val posted: Int,
        val results: List<AreaResult>,
        /** Areas the server could not be asked about. Never folded into "all clear". */
        val failedAreas: Int = 0,
    )

    /**
     * @param force when true, runs even if the global push toggle is off (used by
     *              the manual "Check now" button so the user can see live counts);
     *              notifications are still only posted when push is enabled.
     */
    suspend fun runCheck(force: Boolean = false): CheckSummary {
        val pushEnabled = prefs.pushEnabledFlow.first()
        if (!pushEnabled && !force) return CheckSummary(0, 0, emptyList())

        val lang = com.phoenix.citizen.util.AppLocale.alertLanguage(
            prefs.languageFlow.first(), com.phoenix.citizen.util.AppLocale.deviceLocale())

        // Reconcile with the server first so an area the user created on the web
        // is watched here too, and one deleted here stops alerting there. Purely
        // best-effort: on failure we fall through to the local areas below, so a
        // network outage can never cost the user their fire alerts.
        runCatching { sync.syncNow() }

        val areas = store.getAreas().filter { it.enabled }

        var totalPosted = 0
        var failed = 0
        val results = ArrayList<AreaResult>(areas.size)

        for (area in areas) {
            // A FAILED CHECK IS NOT A CLEAR CHECK. This used to `continue`, which dropped the
            // area from `results` entirely while `ranAreas` still counted it -- and the screen
            // joins `results` into a string, so N areas and zero results rendered as literally
            // nothing. Not an error, not "all clear": a blank space.
            //
            // That is live today, not hypothetical. /api/fires_near 404s in production (the
            // deployed Worker predates the route), so every area fails and every user pressing
            // "Check now" sees an empty panel where a fire warning would go.
            val resp = try {
                val r = api.firesNear(
                    lat = area.lat,
                    lon = area.lon,
                    radiusKm = area.radiusKm,
                    approachKm = area.approachKm,
                )
                if (r.isSuccessful) r.body() else null
            } catch (_: Throwable) {
                null
            }
            if (resp == null) {
                failed++
                results.add(AreaResult(area.label, 0, 0, 0, checked = false))
                continue
            }

            val prior = store.getState(area.id)
            val plan = AreaAlertLogic.plan(
                area = area,
                resp = resp,
                prior = prior,
                nowMs = System.currentTimeMillis(),
                lang = lang,
            )

            var posted = 0
            if (pushEnabled && canPostNotifications()) {
                plan.notifications.forEach { n ->
                    postNotification(n)
                    posted++
                }
            }
            store.putState(plan.newState)
            totalPosted += posted
            results.add(AreaResult(area.label, resp.counts.inside, resp.counts.approaching, posted))
        }

        return CheckSummary(areas.size, totalPosted, results, failed)
    }

    private fun canPostNotifications(): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        }

    private fun postNotification(n: AreaAlertLogic.PlannedNotification) {
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            // Tapping the alert takes the user straight to the map to see the fire.
            putExtra(MainActivity.EXTRA_OPEN_ROUTE, MainActivity.ROUTE_MAP)
        }
        val pi = PendingIntent.getActivity(
            context,
            n.dedupeKey.hashCode(),
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notif = NotificationCompat.Builder(context, PhoenixApp.CHANNEL_AREA)
            .setSmallIcon(R.drawable.ic_fire)
            .setContentTitle(n.title)
            .setContentText(n.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(n.body))
            .setPriority(if (n.priorityHigh) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        // Stable id per (area × classification) so a refresh replaces rather than stacks.
        NotificationManagerCompat.from(context).notify(n.dedupeKey.hashCode(), notif)
    }
}
