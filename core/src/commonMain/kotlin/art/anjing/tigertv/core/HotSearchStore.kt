package art.anjing.tigertv.core

import art.anjing.tigertv.domain.HotSearchCategory
import art.anjing.tigertv.domain.HotSearchItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class HotSearchStore internal constructor(
    private val directory: String,
    private val storage: Storage,
    private val network: Network,
    private val clock: () -> Long,
    private val log: suspend (String, Exception) -> Unit,
) {
    private class CategorySlot {
        val lock = Mutex()
        var cached: HotSearchCache? = null
    }

    private val slots by lazy { HOT_SEARCH_COLLECTIONS.associate { it.id to CategorySlot() } }

    fun categories(): List<HotSearchCategory> = HOT_SEARCH_COLLECTIONS.map { HotSearchCategory(it.id, it.name) }

    suspend fun warm(category: String, onReady: suspend (String, List<HotSearchItem>) -> Unit = { _, _ -> }) {
        for (collection in HOT_SEARCH_COLLECTIONS) {
            if (collection.id == category) continue
            val titles = load(collection.id)
            if (titles.isNotEmpty()) onReady(collection.id, titles)
        }
    }

    suspend fun load(category: String, onUpdate: (suspend (List<HotSearchItem>) -> Unit)? = null): List<HotSearchItem> {
        val collection = HOT_SEARCH_COLLECTIONS.firstOrNull { it.id == category } ?: error("未知热门分类")
        val slot = slots.getValue(category)
        return slot.lock.withLock {
            val now = clock()
            val path = "$directory/hot-cards-v2-${collection.id}.json"
            val cached = slot.cached?.takeIf { now - it.fetchedAtMillis in 0 until CoreService.DAY }
                ?: cacheRead { storage.read(path)?.let { text -> wireJson.decodeFromString<HotSearchCache>(text) } }
                    ?.also { slot.cached = it }
            val age = cached?.let { now - it.fetchedAtMillis }
            if (cached != null && age != null && age in 0 until FRESH_TTL_MS) return@withLock cached.titles
            try {
                val pageSize = 50
                val items = linkedMapOf<String, HotSearchItem>()
                var start = 0
                do {
                    val raw = network.get(
                        "https://m.douban.com/rexxar/api/v2/subject_collection/${collection.collection}/items?start=$start&count=$pageSize",
                        networkTimeouts.recommendationRequestMs,
                        mapOf("Referer" to "https://m.douban.com/tv/${collection.id}"),
                    )
                    val page = wireJson.decodeFromString<HotSearchPage>(raw)
                    val previousSize = items.size
                    for (item in page.items) {
                        if (item.id.isBlank() || item.title.isBlank() || item.id in items) continue
                        items[item.id] = HotSearchItem(
                            item.id, item.title.trim(), item.year.trim(), item.pic?.large.orEmpty().trim(),
                            item.rating?.value?.takeIf { it > 0 && it <= 10 },
                            (item.rating?.count ?: 0).coerceAtLeast(0), item.status,
                        )
                    }
                    start += page.items.size
                    val hasMore = page.total?.let { start < it } ?: (page.items.size >= pageSize)
                    val advanced = items.size > previousSize
                    if (advanced && hasMore) onUpdate?.invoke(items.values.toList())
                } while (advanced && hasMore)
                val titles = items.values.toList()
                check(titles.isNotEmpty()) { "热门剧集为空" }
                val entry = HotSearchCache(clock(), titles)
                slot.cached = entry
                cacheRead { storage.writeAtomic(path, wireJson.encodeToString(entry)) }
                titles
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("hotSearches:$category", e)
                if (cached != null && age != null && age in 0 until CoreService.DAY) cached.titles else emptyList()
            }
        }
    }

    private companion object {
        const val FRESH_TTL_MS = 6 * 60 * 60 * 1000L
    }
}
