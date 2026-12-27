package art.anjing.tigertv.core

internal class TtlCache<K, V>(
    private val clock: () -> Long,
    private val ttlMs: Long,
    private val maxEntries: Int,
    private val writtenAt: (V) -> Long = { clock() },
) {
    private val entries = linkedMapOf<K, Pair<Long, V>>()

    val size: Int get() = entries.size
    val values: Collection<V> get() = entries.values.map { it.second }

    fun get(key: K): V? {
        val entry = entries.remove(key)?.takeIf { clock() - it.first in 0 until ttlMs } ?: return null
        entries[key] = entry
        return entry.second
    }

    fun put(key: K, value: V) {
        entries.remove(key)
        entries[key] = writtenAt(value) to value
        if (entries.size > maxEntries) evictExpired()
        if (entries.size > maxEntries) removeOldest()
    }

    fun removeOldest(): V? = entries.keys.firstOrNull()?.let { entries.remove(it)?.second }

    fun evictExpired() {
        val now = clock()
        entries.entries.removeAll { now - it.value.first !in 0 until ttlMs }
    }
}
