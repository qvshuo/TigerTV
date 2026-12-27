package art.anjing.tigertv.core

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun nowMillis(): Long = kotlin.time.Clock.System.now().toEpochMilliseconds()

const val CONFIG_CDN_URL = "https://cdn.jsdelivr.net/gh/qvshuo/TigerTV@main/shared/LunaTV-config.json"
const val CONFIG_RAW_URL = "https://raw.githubusercontent.com/qvshuo/TigerTV/refs/heads/main/shared/LunaTV-config.json"

class CoreService(
    directory: String,
    source: String? = null,
    storage: Storage = platformStorage(),
    private val client: HttpClient = platformHttpClient(),
    clock: () -> Long = ::nowMillis,
    private val logger: Logger = FileLogger(storage, "$directory/tigertv.log"),
    searchCacheTtlMillis: Long = productDefaults.searchCacheTtlMs,
    configUrls: List<Pair<String, Long>> = listOf(CONFIG_CDN_URL to networkTimeouts.configRequestMs, CONFIG_RAW_URL to 5_000L),
    historyDirectory: String = directory,
) {
    private val network = Network(client)
    private val logMutex = Mutex()
    private suspend fun log(context: String, error: Exception) = logMutex.withLock {
        logger.log("WARN", context, error.message ?: error.toString())
    }
    private val danmakuTracks = lazy {
        DanmakuTrackCache(clock, storage = storage, directory = "$historyDirectory/danmaku", log = ::log)
    }

    val config = SourceConfigStore(directory, source, storage, network, clock, configUrls, ::log)
    val library by lazy { ShelfLibrary(network, storage, "$directory/shelf.json", clock) }
    private val scope = CoroutineScope(SupervisorJob())
    val catalog = CatalogClient(scope, config, network, clock, searchCacheTtlMillis, ::log)
    val hotSearch = HotSearchStore(directory, storage, network, clock, ::log)
    val covers = CoverResolver(directory, storage, catalog, clock, ::log)
    val history = HistoryStore(historyDirectory, storage, clock, ::log)

    fun danmakuClient(baseUrl: String): DanmakuClient = DanmakuClient(network, baseUrl, danmakuTracks.value, ::log)

    fun close() {
        scope.cancel()
        covers.flushSync()
        if (danmakuTracks.isInitialized()) danmakuTracks.value.close()
        client.close()
    }

    companion object {
        const val DAY = 86_400_000L
    }
}

internal inline fun <T> cacheRead(block: () -> T): T? = try { block() }
catch (e: CancellationException) { throw e }
catch (_: Exception) { null }
