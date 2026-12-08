package art.anjing.tigertv.ui.viewmodel

import androidx.compose.runtime.mutableStateMapOf
import art.anjing.tigertv.core.productDefaults
import art.anjing.tigertv.domain.FetchResponse
import art.anjing.tigertv.domain.ResourceId
import art.anjing.tigertv.domain.SearchResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal class DetailRequests(
    private val scope: CoroutineScope,
    private val fetch: suspend (SearchResult) -> Result<FetchResponse>,
) {
    private sealed interface Entry {
        class Loading(val result: Deferred<Result<FetchResponse>>) : Entry
        class Ready(val at: TimeMark, var usedAt: TimeMark, val detail: FetchResponse) : Entry
        data object Failed : Entry
    }

    private val entries = mutableStateMapOf<ResourceId, Entry>()

    fun cachedDetail(source: SearchResult): FetchResponse? {
        val entry = entries[source.resourceId] as? Entry.Ready ?: return null
        if (entry.at.elapsedNow() >= productDefaults.detailCacheTtlMs.milliseconds) return null
        entry.usedAt = TimeSource.Monotonic.markNow()
        return entry.detail
    }

    fun isDetailLoading(source: SearchResult): Boolean = entries[source.resourceId] is Entry.Loading

    suspend fun detailForCover(source: SearchResult): FetchResponse? =
        cachedDetail(source) ?: (entries[source.resourceId] as? Entry.Loading)?.result?.await()?.getOrNull()

    fun hasFailed(source: SearchResult): Boolean = entries[source.resourceId] is Entry.Failed

    fun canDefaultTo(source: SearchResult): Boolean {
        if (hasFailed(source)) return false
        return cachedDetail(source)?.playSources?.isEmpty() != true
    }

    fun requestDetail(source: SearchResult, refresh: Boolean = false): Deferred<Result<FetchResponse>> {
        val key = source.resourceId
        if (refresh) {
            (entries.remove(key) as? Entry.Loading)?.result?.cancel()
        } else {
            val current = entries[key]
            if (current is Entry.Loading) return current.result
        }
        lateinit var pending: Entry.Loading
        val result = scope.async(start = CoroutineStart.LAZY) {
            val outcome = fetch(source)
            ensureActive()
            val detail = outcome.getOrNull()
            if (detail != null) {
                entries.keys.toList().forEach { entryKey ->
                    val expired = (entries[entryKey] as? Entry.Ready)?.at?.elapsedNow()?.let { it >= productDefaults.detailCacheTtlMs.milliseconds } == true
                    if (expired) entries.remove(entryKey)
                }
                while (entries.values.count { it is Entry.Ready } >= productDefaults.detailCacheMaxEntries) {
                    entries.entries.filter { it.value is Entry.Ready }
                        .maxByOrNull { (it.value as Entry.Ready).usedAt.elapsedNow() }
                        ?.let { entries.remove(it.key) } ?: break
                }
                val now = TimeSource.Monotonic.markNow()
                entries[key] = Entry.Ready(now, now, detail)
            } else {
                entries[key] = Entry.Failed
            }
            outcome
        }
        result.invokeOnCompletion { cause ->
            if (cause != null && entries[key] === pending) entries.remove(key)
        }
        pending = Entry.Loading(result)
        entries[key] = pending
        result.start()
        return result
    }

    fun cancelPending() {
        val pending = entries.entries.filter { it.value is Entry.Loading }
        pending.forEach { (key, value) ->
            entries.remove(key)
            (value as Entry.Loading).result.cancel()
        }
    }

    fun clearFailedAndPending() {
        val toRemove = entries.entries.filter { it.value is Entry.Loading || it.value is Entry.Failed }
        toRemove.forEach { (key, value) ->
            entries.remove(key)
            (value as? Entry.Loading)?.result?.cancel()
        }
    }

    fun clearAll() {
        val loading = entries.values.filterIsInstance<Entry.Loading>()
        entries.clear()
        loading.forEach { it.result.cancel() }
    }
}
