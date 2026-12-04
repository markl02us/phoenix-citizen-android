package com.phoenix.citizen

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.work.Configuration
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.phoenix.citizen.worker.SyncWorker
import com.phoenix.citizen.data.repository.DevicePrefs
import com.phoenix.citizen.util.AppLocale
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/**
 * Top-level Application class.
 *
 * Responsibilities:
 *  - Set up notification channels
 *  - Initialize WorkManager with custom config
 *  - Schedule the periodic [SyncWorker] that drains the offline report queue
 */
class PhoenixApp : Application(), Configuration.Provider {

    override fun attachBaseContext(base: Context) {
        // The user's saved language (Italian by default, Sicily-first). See AppLocale.
        super.attachBaseContext(AppLocale.wrap(base))
    }

    override fun onCreate() {
        super.onCreate()
        migrateLanguageMirror()
        // osmdroid policy requires a user agent set before any tile request.
        org.osmdroid.config.Configuration.getInstance().userAgentValue = packageName
        createNotificationChannels()
        scheduleSyncWorker()
    }

    /**
     * Up to 2.1.7 the choice lived only in DataStore (and was ignored). On the first start after
     * the upgrade, copy it to the synchronous mirror AppLocale reads, so a user who already picked
     * English gets English without having to pick it again. Runs once; bounded so a slow disk can
     * never hold the app's start.
     */
    private fun migrateLanguageMirror() {
        if (AppLocale.storedChoice(this) != null) return
        val saved = runBlocking {
            withTimeoutOrNull(1500) { DevicePrefs(this@PhoenixApp).languageFlow.first() }
        } ?: return
        AppLocale.storeChoice(this, saved)
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setMinimumLoggingLevel(android.util.Log.INFO)
            .build()

    private fun createNotificationChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val nearby = NotificationChannel(
            CHANNEL_NEARBY,
            getString(R.string.channel_nearby_fires),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(R.string.channel_nearby_fires_desc)
            enableVibration(true)
        }

        val confirmed = NotificationChannel(
            CHANNEL_CONFIRMED,
            getString(R.string.channel_confirmed),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = getString(R.string.channel_confirmed_desc)
        }

        val area = NotificationChannel(
            CHANNEL_AREA,
            getString(R.string.channel_area),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(R.string.channel_area_desc)
            enableVibration(true)
        }

        nm.createNotificationChannel(nearby)
        nm.createNotificationChannel(confirmed)
        nm.createNotificationChannel(area)
    }

    private fun scheduleSyncWorker() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .build()

        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            SyncWorker.WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }

    companion object {
        const val CHANNEL_NEARBY = "phoenix_nearby_fires"
        const val CHANNEL_CONFIRMED = "phoenix_confirmed"
        const val CHANNEL_AREA = "phoenix_area_alerts"
    }
}
