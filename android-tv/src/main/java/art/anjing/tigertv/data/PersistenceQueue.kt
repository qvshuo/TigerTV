package art.anjing.tigertv.data

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

internal class PersistenceQueue(
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope = CoroutineScope(
        SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, error ->
            Log.w("TigerTV", "Persistence failed", error)
        }
    )
) {
    private var pending: Job? = null

    @Synchronized
    fun enqueue(write: suspend () -> Unit) {
        val previous = pending
        pending = scope.launch {
            previous?.join()
            try {
                write()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("TigerTV", "Persistence write failed", e)
            }
        }
    }

    suspend fun awaitPending() {
        val latest = synchronized(this) { pending }
        latest?.join()
    }
}
