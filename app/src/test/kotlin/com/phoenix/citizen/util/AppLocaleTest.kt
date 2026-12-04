package com.phoenix.citizen.util

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

/** Up to 2.1.7 the app forced Italian whatever the saved choice was; "Inglese" was saved and ignored. */
class AppLocaleTest {
    @Test fun englishChoiceGivesEnglishOnAnItalianPhone() {
        assertEquals("en", AppLocale.resolve("en", Locale.ITALY).language)
    }

    @Test fun italianChoiceGivesItalianOnAnEnglishPhone() {
        assertEquals("it", AppLocale.resolve("it", Locale.US).language)
    }

    @Test fun systemChoiceFollowsTheDevice() {
        assertEquals("en", AppLocale.resolve("system", Locale.US).language)
        assertEquals("it", AppLocale.resolve("system", Locale.ITALY).language)
    }

    @Test fun noChoiceYetIsItalianEvenOnAnEnglishPhone() {
        // Sicily-first default, unchanged from earlier releases for users who never touched it.
        assertEquals("it", AppLocale.resolve(null, Locale.US).language)
        assertEquals("it", AppLocale.resolve("garbage", Locale.US).language)
    }

    @Test fun serverAlertsFollowTheSameChoice() {
        assertEquals("en", AppLocale.alertLanguage("en", Locale.ITALY))
        assertEquals("en", AppLocale.alertLanguage("system", Locale.US))
        assertEquals("it", AppLocale.alertLanguage("system", Locale.GERMANY))
        assertEquals("it", AppLocale.alertLanguage("it", Locale.US))
    }
}
