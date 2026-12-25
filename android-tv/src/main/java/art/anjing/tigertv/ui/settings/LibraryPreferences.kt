package art.anjing.tigertv.ui.settings

import android.content.Context
import androidx.core.content.edit
import art.anjing.tigertv.core.ShelfLibrary
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun normalizeHttpBaseUrl(raw: String): String? {
    val trimmed = raw.trim().trimEnd('/')
    if (trimmed.isEmpty() || trimmed.any { it in "?#@\\" || it.isWhitespace() }) return null
    val parsed = trimmed.toHttpUrlOrNull() ?: return null
    if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || parsed.query != null || parsed.fragment != null) return null
    return parsed.toString().trimEnd('/')
}

internal object LibraryPreferences {
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("shelf", 0)

    fun load(context: Context): ShelfLibrary.Config? =
        normalizeHttpBaseUrl(prefs(context).getString("server", "").orEmpty())?.let { ShelfLibrary.Config(it) }

    fun save(context: Context, server: String): ShelfLibrary.Config? {
        val config = normalizeHttpBaseUrl(server)?.let { ShelfLibrary.Config(it) }
        prefs(context).edit { putString("server", config?.server) }
        return config
    }
}
