package io.frostun.wallet

import android.app.Application
import android.content.Context
import androidx.appcompat.app.AppCompatDelegate

/**
 * Dark, light or the system's choice. The colours follow from resources:
 * values/ holds the dark fw_* tokens and values-notnight/ the light ones, so a
 * mode only has to be handed to AppCompat. Dark stays the default.
 */
object Appearance {
    const val PREF = "appearance"
    const val DARK = "dark"
    const val LIGHT = "light"
    const val SYSTEM = "system"
    val codes: List<String> = listOf(DARK, LIGHT, SYSTEM)

    fun nightMode(code: String?): Int = when (code) {
        LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
        SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        else -> AppCompatDelegate.MODE_NIGHT_YES
    }

    fun current(ctx: Context): String =
        ctx.getSharedPreferences("zkf_wallet", Context.MODE_PRIVATE).getString(PREF, DARK)
            ?.takeIf { it in codes } ?: DARK

    fun set(ctx: Context, code: String) {
        val safe = code.takeIf { it in codes } ?: DARK
        ctx.getSharedPreferences("zkf_wallet", Context.MODE_PRIVATE).edit().putString(PREF, safe).apply()
        AppCompatDelegate.setDefaultNightMode(nightMode(safe))
    }

    fun apply(ctx: Context) = AppCompatDelegate.setDefaultNightMode(nightMode(current(ctx)))
}

/** Applies the saved appearance before the first activity is created. */
class FrostApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Appearance.apply(this)
    }
}
