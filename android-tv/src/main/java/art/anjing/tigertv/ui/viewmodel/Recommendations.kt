package art.anjing.tigertv.ui.viewmodel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import art.anjing.tigertv.core.HotSearchStore
import art.anjing.tigertv.domain.HotSearchCategory
import art.anjing.tigertv.domain.HotSearchItem
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class Recommendations(
    private val store: HotSearchStore,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
) {
    var items by mutableStateOf<List<HotSearchItem>>(emptyList())
        private set
    val categories: List<HotSearchCategory> = store.categories()
    var selected by mutableStateOf(categories.firstOrNull()?.id.orEmpty())
        private set
    var loading by mutableStateOf(false)
        private set

    private var request: Job? = null

    fun leave() {
        request?.cancel()
        request = null
        loading = false
    }

    fun select(category: String) {
        if (category == selected || categories.none { it.id == category }) return
        leave()
        items = store.cachedInMemory(category)
        selected = category
        load()
    }

    fun load() {
        val category = selected
        if (category.isEmpty()) return
        request?.cancel()
        loading = items.isEmpty()
        request = scope.launch {
            val titles = runSafely {
                withContext(ioDispatcher) {
                    store.load(category) { batch ->
                        withContext(Dispatchers.Main.immediate) {
                            ensureActive()
                            items = batch
                            loading = false
                        }
                    }
                }
            }.getOrNull().orEmpty()
            ensureActive()
            loading = false
            if (titles.isEmpty()) return@launch
            items = titles
            runSafely { withContext(ioDispatcher) { store.warm(category) } }
        }
    }
}
