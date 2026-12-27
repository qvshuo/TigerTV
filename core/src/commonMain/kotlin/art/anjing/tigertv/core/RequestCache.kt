package art.anjing.tigertv.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.ContinuationInterceptor

internal class RequestCache<T>(
    private val scope: CoroutineScope,
    clock: () -> Long = ::nowMillis,
    ttlMs: Long = 0,
    limit: Int = 0,
    writtenAt: (T) -> Long = { clock() },
) {
    private class Flight<T>(val result: Deferred<T>, val refreshing: Boolean, var waiters: Int = 1)

    private val lock = Mutex()
    private val entries = if (limit > 0) TtlCache<String, T>(clock, ttlMs, limit, writtenAt) else null
    private val pending = mutableMapOf<String, Flight<T>>()

    suspend fun peek(key: String): T? = lock.withLock { entries?.get(key) }

    suspend fun put(key: String, value: T) = lock.withLock { entries?.put(key, value) }

    suspend fun dedupe(
        key: String,
        flightKey: String = key,
        fresh: Boolean = false,
        keep: (T) -> Boolean,
        fetch: suspend () -> T,
    ): T {
        val dispatcher = currentCoroutineContext()[ContinuationInterceptor] ?: Dispatchers.Default
        val flight = lock.withLock {
            if (!fresh) entries?.get(key)?.let { return it }
            val active = pending[flightKey]
            if (active != null && !active.result.isCompleted && (!fresh || active.refreshing)) {
                active.waiters++
                return@withLock active
            }
            val result = scope.async(dispatcher, start = CoroutineStart.LAZY) {
                val value = fetch()
                if (keep(value)) lock.withLock {
                    if (pending[flightKey]?.result === coroutineContext[Job]) entries?.put(key, value)
                }
                value
            }
            Flight(result, refreshing = fresh).also { pending[flightKey] = it }
        }
        return try {
            flight.result.await()
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    if (--flight.waiters == 0) {
                        if (pending[flightKey] === flight) pending.remove(flightKey)
                        flight.result.cancel()
                    }
                }
            }
        }
    }
}
