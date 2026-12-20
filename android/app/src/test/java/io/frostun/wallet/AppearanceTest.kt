package io.frostun.wallet

import androidx.appcompat.app.AppCompatDelegate
import org.junit.Assert.assertEquals
import org.junit.Test

class AppearanceTest {
    @Test
    fun darkIsTheDefault() {
        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, Appearance.nightMode(null))
        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, Appearance.nightMode("dark"))
        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, Appearance.nightMode("unknown"))
    }

    @Test
    fun lightAndSystemMapToAppCompatModes() {
        assertEquals(AppCompatDelegate.MODE_NIGHT_NO, Appearance.nightMode("light"))
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, Appearance.nightMode("system"))
    }

    @Test
    fun settingsOffersTheThreeModesInOrder() {
        assertEquals(listOf("dark", "light", "system"), Appearance.codes)
    }
}
