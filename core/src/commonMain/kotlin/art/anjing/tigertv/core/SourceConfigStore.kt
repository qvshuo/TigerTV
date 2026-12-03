package art.anjing.tigertv.core

import art.anjing.tigertv.domain.SourceConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

class SourceConfigStore internal constructor(
    directory: String,
    private val source: String?,
    private val storage: Storage,
    private val network: Network,
    private val clock: () -> Long,
    private val configUrls: List<Pair<String, Long>>,
    private val log: suspend (String, Exception) -> Unit,
) {
    private val mutex = Mutex()
    private val cachePath = "$directory/source-config-cache.json"
    private var memory: Pair<Long, SourceConfig>? = null

    suspend fun load(): SourceConfig = mutex.withLock {
        if (source != null) {
            return@withLock memory?.second ?: parseConfig(storage.read(source) ?: error("读取 source 失败: $source"))
                .also { memory = 0L to it }
        }
        val now = clock()
        memory?.takeIf { now - it.first in 0 until CoreService.DAY }?.let { return@withLock it.second }
        val disk = readCachedConfig()
        val timestamp = disk?.first ?: 0L
        val raw = disk?.second
        if (raw != null && now - timestamp in 0 until CoreService.DAY) {
            cacheRead { parseConfig(raw) }?.let {
                memory = timestamp to it
                return@withLock it
            }
        }
        val errors = mutableListOf<String>()
        for ((url, timeout) in configUrls) {
            try {
                val text = network.get(url, timeout)
                val config = parseConfig(text)
                val fetchedAt = clock()
                cacheRead { storage.writeAtomic(cachePath, "$fetchedAt\n$text") }
                memory = fetchedAt to config
                return@withLock config
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errors += "$url: ${e.message}"
                log("config", e)
            }
        }
        if (raw != null) {
            cacheRead { parseConfig(raw) }?.let {
                memory = timestamp to it
                return@withLock it
            }
        }
        error("加载配置失败: ${errors.joinToString("; ")}")
    }

    private fun readCachedConfig(): Pair<Long, String>? {
        val text = cacheRead { storage.read(cachePath) }?.trimStart() ?: return null
        if (text.startsWith('{')) {
            val legacy = cacheRead { wireJson.parseToJsonElement(text) as? JsonObject } ?: return null
            val raw = legacy["config"]?.toString() ?: return null
            val timestamp = (legacy["fetchedAtMillis"] as? JsonPrimitive)?.longOrNull ?: 0L
            return timestamp to raw
        }
        val newline = text.indexOf('\n')
        if (newline <= 0) return null
        val timestamp = text.substring(0, newline).toLongOrNull() ?: return null
        return timestamp to text.substring(newline + 1)
    }
}
