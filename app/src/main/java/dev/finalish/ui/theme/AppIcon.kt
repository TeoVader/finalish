package dev.finalish.ui.theme

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.edit

/**
 * "Matching app icon": exactly one launcher alias (.Icon<Accent> in the manifest) is enabled.
 * The default is Glicine, which is also what wallpaper colours and "off" fall back to.
 */
object AppIcon {
    @Volatile
    private var lastApplied: String? = null

    fun apply(context: Context, match: Boolean, accent: String, dynamic: Boolean) {
        val wanted = if (match && !dynamic && AccentTheme.entries.any { it.name == accent }) accent else AccentTheme.Glicine.name
        if (lastApplied == wanted) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_APPLIED, null) == wanted) {
            lastApplied = wanted
            return
        }
        val pm = context.packageManager
        var ok = true
        // Enable the new one first so the app always has a launcher entry.
        AccentTheme.entries.sortedBy { it.name != wanted }.forEach { t ->
            val component = ComponentName(context, "dev.finalish.Icon${t.name}")
            val state = if (t.name == wanted) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            val current = pm.getComponentEnabledSetting(component)
            if (current == state) return@forEach
            if (t.name == AccentTheme.Glicine.name && state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED &&
                current == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            ) return@forEach // enabled by the manifest already
            if (runCatching { pm.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP) }.isFailure) {
                ok = false
            }
        }
        if (ok) {
            lastApplied = wanted
            prefs.edit { putString(KEY_APPLIED, wanted) }
        }
    }

    private const val PREFS = "app_icon"
    private const val KEY_APPLIED = "applied"
}
