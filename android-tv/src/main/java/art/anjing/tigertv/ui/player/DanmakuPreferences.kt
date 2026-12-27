package art.anjing.tigertv.ui.player

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import art.anjing.tigertv.BuildConfig
import art.anjing.tigertv.core.DanmakuChoice
import art.anjing.tigertv.core.danmakuTrackTtlMs
import art.anjing.tigertv.core.productDefaults
import art.anjing.tigertv.ui.viewmodel.PlaybackTarget
import kotlinx.serialization.json.Json

internal val DEFAULT_DANMAKU_SERVER: String = BuildConfig.DEFAULT_DANMAKU_SERVER

private val danmakuPrefsJson = Json { ignoreUnknownKeys = true }

private fun danmakuIdentityHash(server: String, workId: String, site: String, vararg episodeIdentity: String): String {
    val parts = listOf(server.trim().trimEnd('/'), workId, site) + episodeIdentity
    val value = parts.joinToString("") { "${it.length}:$it" }
    return java.security.MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
}

/** Length framing avoids collisions; hash keeps the service token out of preference keys. */
internal fun danmakuPreferenceKey(server: String, workId: String, site: String, vararg episodeIdentity: String): String =
    "manual-title:" + danmakuIdentityHash(server, workId, site, *episodeIdentity)

internal class DanmakuPreferences(context: Context) {
    private val store = context.applicationContext.getSharedPreferences("danmaku", Context.MODE_PRIVATE)
    private val autoMatchesLock = Any()
    private val orderLock = Any()
    private var autoMatchesCache: LinkedHashMap<String, DanmakuChoice>? = null

    private fun trackBoundedKey(orderKey: String, key: String, editor: SharedPreferences.Editor) {
        synchronized(orderLock) {
            val raw = store.getString(orderKey, null)
            val list = if (raw == null) mutableListOf() else runCatching {
                danmakuPrefsJson.decodeFromString<MutableList<String>>(raw)
            }.getOrElse { mutableListOf() }
            list.remove(key)
            list.add(key)
            while (list.size > productDefaults.maxDanmakuEntries) {
                editor.remove(list.removeAt(0))
            }
            editor.putString(orderKey, danmakuPrefsJson.encodeToString(list))
        }
    }

    val hasDefaultServer: Boolean
        get() = DEFAULT_DANMAKU_SERVER.isNotEmpty()

    var customServer: String
        get() = store.getString("server", "").orEmpty()
        set(value) { store.edit { putString("server", value) } }

    val server: String
        get() = customServer.ifBlank { DEFAULT_DANMAKU_SERVER }

    fun observeServer(onChange: (String) -> Unit): () -> Unit {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "server") onChange(server)
        }
        store.registerOnSharedPreferenceChangeListener(listener)
        onChange(server)
        return { store.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun forEpisode(session: PlaybackTarget?) = Episode(store, session, this)

    private fun readAutoMatchesLocked(): LinkedHashMap<String, DanmakuChoice> {
        autoMatchesCache?.let { return it }
        val raw = store.getString("auto-matches", null)
        val parsed = if (raw == null) LinkedHashMap() else runCatching {
            danmakuPrefsJson.decodeFromString<LinkedHashMap<String, DanmakuChoice>>(raw)
        }.getOrElse { LinkedHashMap() }
        autoMatchesCache = parsed
        return parsed
    }

    private fun writeAutoMatchesLocked(entries: LinkedHashMap<String, DanmakuChoice>) {
        autoMatchesCache = entries
        store.edit { putString("auto-matches", danmakuPrefsJson.encodeToString(entries)) }
    }

    class Episode(
        private val store: SharedPreferences,
        session: PlaybackTarget?,
        private val owner: DanmakuPreferences,
    ) {
        private val workId = session?.workId.orEmpty()
        private val sourceKey = session?.sourceKey.orEmpty()
        private val line = session?.line.orEmpty()
        private val name = session?.episode.orEmpty()
        private val originalIndex = session?.index.toString()
        private val index = if (session?.uniqueEpisode == true) "" else originalIndex
        private fun enabledKey(at: String) = "enabled:" + listOf(workId, sourceKey, line, name, at)
            .joinToString("") { "${it.length}:$it" }

        private val enabledKey = enabledKey(index)
        private fun savedEnabledKey() = if (store.contains(enabledKey)) enabledKey else enabledKey(originalIndex)

        fun hasSavedEnabled(): Boolean = store.contains(savedEnabledKey())

        var enabled: Boolean
            get() = store.getBoolean(savedEnabledKey(), productDefaults.danmakuEnabled)
            set(value) {
                store.edit {
                    putBoolean(enabledKey, value)
                    owner.trackBoundedKey("enabled-order", enabledKey, this)
                }
            }

        private fun titleKey(server: String) = danmakuPreferenceKey(server, workId, sourceKey)
        private fun episodeKey(server: String, at: String = index) = danmakuPreferenceKey(server, workId, sourceKey, line, name, at)

        fun rememberTitle(server: String, id: Long) {
            val key = titleKey(server)
            store.edit {
                putLong(key, id)
                owner.trackBoundedKey("manual-title-order", key, this)
            }
        }

        fun preferredTitle(server: String): Long? =
            store.getLong(titleKey(server), -1).takeIf { it > 0 }

        fun rememberEpisode(server: String, choice: DanmakuChoice) {
            val key = episodeKey(server)
            store.edit {
                putString(key, danmakuPrefsJson.encodeToString(choice))
                owner.trackBoundedKey("manual-episode-order", key, this)
            }
        }

        fun preferredEpisode(server: String): DanmakuChoice? {
            val saved = store.getString(episodeKey(server), null)
                ?: store.getString(episodeKey(server, originalIndex), null) ?: return null
            return runCatching { danmakuPrefsJson.decodeFromString<DanmakuChoice>(saved) }.getOrNull()
        }

        private fun autoEpisodeHash(server: String, at: String = index) =
            danmakuIdentityHash(server, workId, sourceKey, line, name, at)

        fun rememberAutoEpisode(server: String, choice: DanmakuChoice) {
            if (server.isBlank()) return
            val now = System.currentTimeMillis()
            val key = autoEpisodeHash(server)
            synchronized(owner.autoMatchesLock) {
                val entries = owner.readAutoMatchesLocked()
                entries.entries.removeAll { (_, v) ->
                    v.savedAt <= 0L || now - v.savedAt !in 0 until danmakuTrackTtlMs
                }
                entries.remove(key)
                entries[key] = choice.copy(savedAt = now)
                while (entries.size > productDefaults.maxDanmakuEntries) {
                    entries.remove(entries.keys.first())
                }
                owner.writeAutoMatchesLocked(entries)
            }
        }

        fun preferredAutoEpisode(server: String): DanmakuChoice? {
            if (server.isBlank()) return null
            val now = System.currentTimeMillis()
            synchronized(owner.autoMatchesLock) {
                val entries = owner.readAutoMatchesLocked()
                val key = autoEpisodeHash(server).takeIf { it in entries } ?: autoEpisodeHash(server, originalIndex)
                val existing = entries[key] ?: return null
                if (existing.savedAt <= 0L || now - existing.savedAt !in 0 until danmakuTrackTtlMs) {
                    entries.remove(key)
                    owner.writeAutoMatchesLocked(entries)
                    return null
                }
                if (entries.keys.lastOrNull() != key) {
                    entries.remove(key)
                    entries[key] = existing
                    owner.writeAutoMatchesLocked(entries)
                }
                return existing
            }
        }
    }

    companion object {
        @Volatile private var instance: DanmakuPreferences? = null
        fun of(context: Context): DanmakuPreferences = instance ?: synchronized(this) {
            instance ?: DanmakuPreferences(context).also { instance = it }
        }
    }
}
