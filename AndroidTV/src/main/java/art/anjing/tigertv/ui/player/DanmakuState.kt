package art.anjing.tigertv.ui.player

import androidx.compose.runtime.*
import art.anjing.tigertv.core.*
import kotlinx.coroutines.*

internal class DanmakuState(
    private val scope: CoroutineScope, private val client: (String) -> DanmakuClient,
    initialEnabled: Boolean = true, private val episodeLabel: String = "",
    private val rememberTitle: (String, Long) -> Unit = { _, _ -> },
    private val preferredTitle: (String) -> Long? = { null },
    private val workYear: String = "",
    private val rememberEpisode: (String, DanmakuChoice) -> Unit = { _, _ -> },
    private val preferredEpisode: (String) -> DanmakuChoice? = { null },
) {
    var enabled by mutableStateOf(initialEnabled); private set
    var titles by mutableStateOf<List<DanmakuTitle>>(emptyList()); private set
    var manualQuery by mutableStateOf("")
    private data class Draft(val title: DanmakuTitle, val episodes: List<DanmakuEpisode>, val episode: DanmakuEpisode? = null)
    private var draft by mutableStateOf<Draft?>(null)
    private var activeChoice by mutableStateOf<DanmakuMatch?>(null, referentialEqualityPolicy())
    val episodes get() = draft?.episodes ?: activeChoice?.episodes.orEmpty()
    val selectedTitle get() = draft?.title ?: activeChoice?.title
    val selectedEpisode get() = if (draft != null) draft?.episode else activeChoice?.episode
    val track get() = activeChoice?.track
    val hasComments get() = track?.comments?.isNotEmpty() == true
    var loadingStep by mutableStateOf<DanmakuPhase?>(null); private set
    val manualLoadingStep get() = loadingStep.takeIf { requestMode == RequestMode.Manual }
    val busy: Boolean get() = loadingStep != null
    var error by mutableStateOf<String?>(null); private set
    private var job: Job? = null
    private var prefetchJob: Job? = null
    private enum class RequestMode { Automatic, Manual }
    private var requestMode: RequestMode? = null
    private var workTitle = ""
    private var base by mutableStateOf("")
    private var configuredClient: DanmakuClient? = null
    val isConfigured: Boolean get() = base.isNotBlank()
    private var generation = 0

    private fun cancelRequest() {
        ++generation; job?.cancel(); job = null; prefetchJob?.cancel(); prefetchJob = null; requestMode = null; loadingStep = null
    }

    fun toggleEnabled() {
        enabled = !enabled
        if (!enabled) {
            prefetchJob?.cancel(); prefetchJob = null
            if (requestMode == RequestMode.Automatic) cancelRequest()
        }
    }

    private fun request(message: String, step: DanmakuPhase, automatic: Boolean = false, block: suspend () -> Unit) {
        cancelRequest()
        val ticket = generation
        requestMode = if (automatic) RequestMode.Automatic else RequestMode.Manual; loadingStep = step; error = null
        job = scope.launch {
            try { block() }
            catch (e: TimeoutCancellationException) {
                if (ticket == generation && !automatic) error = message
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (ticket == generation && !automatic) error = message
                android.util.Log.w("TigerTVDanmaku", "request failed: ${e.javaClass.simpleName}")
            }
            finally { if (ticket == generation) { loadingStep = null; requestMode = null } }
        }
    }

    private suspend fun comments(id: Long): DanmakuTrack {
        loadingStep = DanmakuPhase.Track
        return checkNotNull(configuredClient).comments(id, manual = true)
    }

    fun configure(url: String) {
        val normalized = url.trim().trimEnd('/')
        if (base == normalized) return
        cancelRequest(); error = null
        base = normalized
        configuredClient = normalized.takeIf { it.isNotEmpty() }?.let(client)
        activeChoice = null
        draft = null
        titles = emptyList()
    }

    fun search(keyword: String, useSaved: Boolean = true) {
        val api = configuredClient ?: run { error = "未设置弹幕服务地址"; return }
        val query = keyword.trim()
        if (!useSaved) {
            manualQuery = query
            draft = null
            request("无法加载弹幕", DanmakuPhase.Search) {
                val matches = api.search(query, fresh = true)
                currentCoroutineContext().ensureActive()
                titles = matches
                if (titles.isEmpty()) error = "未找到匹配作品"
            }
            return
        }
        workTitle = query
        if (manualQuery.isEmpty()) manualQuery = query
        draft = null
        titles = emptyList()
        activeChoice = null
        request("无法加载弹幕", DanmakuPhase.Search, automatic = true) {
            api.autoMatch(query, workYear, episodeLabel, preferredTitle(base), preferredEpisode(base),
                onPhase = { loadingStep = it },
                onTitles = { results -> titles = (titles + results).distinctBy { it.id } },
                onMatch = { match -> activeChoice = match },
            )
        }
    }

    fun showCurrentChoice() {
        if (requestMode == RequestMode.Manual) return
        val match = activeChoice ?: return
        if (titles.none { it.id == match.title.id }) titles = listOf(match.title) + titles
        draft = Draft(match.title, match.episodes, match.episode)
    }

    fun select(title: DanmakuTitle) {
        val api = configuredClient ?: return
        draft = Draft(title, emptyList())
        request("无法加载弹幕", DanmakuPhase.Episodes) {
            val available = api.episodes(title.id)
            currentCoroutineContext().ensureActive()
            draft = Draft(title, available)
            if (available.isEmpty()) error = "暂无剧集"
        }
    }

    fun select(episode: DanmakuEpisode, onSelected: () -> Unit = {}) {
        val title = selectedTitle ?: return
        val available = episodes
        if (episode !in available) return
        request("无法加载弹幕", DanmakuPhase.Track) {
            val data = comments(episode.id)
            currentCoroutineContext().ensureActive()
            if (data.comments.isEmpty()) {
                error = "未找到本集弹幕"
                return@request
            }
            draft = Draft(title, available, episode)
            activeChoice = DanmakuMatch(title, available, episode, data)
            rememberTitle(base, title.id)
            rememberEpisode(base, DanmakuChoice(title, episode))
            onSelected()
        }
    }

    fun prefetchNext(nextEpisodeLabel: String) {
        val api = configuredClient ?: return
        val match = activeChoice ?: return
        if (!enabled || nextEpisodeLabel.isBlank()) return
        val nextSeason = danmakuSeason(workTitle) ?: danmakuSeason(nextEpisodeLabel)
        val nextEpisode = matchingDanmakuEpisode(match.episodes, nextEpisodeLabel, nextSeason) ?: return
        if (nextEpisode.id == match.episode.id) return
        prefetchJob?.cancel()
        prefetchJob = scope.launch {
            try {
                api.comments(nextEpisode.id)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
            }
        }
    }

    fun close() { cancelRequest() }
}
