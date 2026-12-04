package com.phoenix.citizen.util

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import java.util.Locale

/**
 * The app's display language, applied to every Context the app creates.
 *
 * Up to 2.1.7 both PhoenixApp and MainActivity forced Locale("it") in attachBaseContext and never
 * read the saved choice, so picking "Inglese" in Settings was stored and ignored. The choice is
 * now kept in DataStore (for the flows) AND mirrored to a SharedPreferences key, because
 * attachBaseContext runs before any coroutine can read DataStore.
 *
 * Choices: "it" (default, Sicily-first), "en", "system" (follow the device's language).
 */
object AppLocale {
    const val IT = "it"
    const val EN = "en"
    const val SYSTEM = "system"
    const val DEFAULT = IT

    private const val PREFS = "phoenix_locale"
    private const val KEY = "language"

    /** Pure: which Locale a stored choice means on a device whose own language is [device]. */
    fun resolve(choice: String?, device: Locale): Locale = when (choice) {
        EN -> Locale(EN)
        SYSTEM -> device
        IT -> Locale(IT)
        else -> Locale(DEFAULT) // unknown/missing: the documented default, never the device by accident
    }

    /** Server-side alert language for a stored choice ("en" or "it"; the server has only these two). */
    fun alertLanguage(choice: String?, device: Locale): String =
        if (resolve(choice, device).language == EN) EN else IT

    fun deviceLocale(): Locale = Resources.getSystem().configuration.locales[0] ?: Locale(DEFAULT)

    /** Synchronous read of the mirror; null when it was never written (first run after upgrade). */
    fun storedChoice(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)

    /** Write the mirror. apply() updates the in-memory map at once, so a recreate() right after sees it. */
    fun storeChoice(ctx: Context, choice: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, choice).apply()
    }

    /** A Context whose resources use the chosen language. Call from attachBaseContext. */
    fun wrap(base: Context): Context {
        val locale = resolve(storedChoice(base), deviceLocale())
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        return base.createConfigurationContext(config)
    }
}
