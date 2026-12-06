package art.anjing.tigertv.ui.player

import androidx.compose.runtime.*
import art.anjing.tigertv.core.*
import kotlinx.coroutines.*

internal class DanmakuState(
    private val scope: CoroutineScope,
    private val client: (String) -> DanmakuClient,
    initialEnabled: Boolean = true,
    private val episodeLabel: String = "",
    private val rememberTitle: (String, Long) -> Unit = { _, _ -> },
    private val preferredTitle: (String) -> Long? = { null },
    private val workYear: String = "",
    private val rememberEpisode: (String, DanmakuChoice) -> Unit = { _, _ -> },
    private val preferredEpisode: (String) -> DanmakuChoice? = { null },
    private val rememberAutoEpisode: (String, DanmakuChoice) -> Unit = { _, _ -> },
    private val preferredAutoEpisode: (String) -> DanmakuChoice? = { null },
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
    val busy: Boolean get() = loadingStep != null
    var error by mutableStateOf<String?>(null); private set
    private var job: Job? = null
    private var episodesHydrationJob: Job? = null
    private var prefetchJob: Job? = null
    private enum class RequestMode { Automatic, Manual }
    private var requestMode: RequestMode? = null
    private var workTitle = ""
    private var base by mutableStateOf("")
    private var configuredClient: DanmakuClient? = null
    val isConfigured: Boolean get() = base.isNotBlank()
    private var generation = 0

    private fun cancelRequest() {
        ++generation; job?.cancel(); job = null; requestMode = null; loadingStep = null
    }

    fun toggleEnabled() {
        enabled = !enabled
        if (!enabled) {
            prefetchJob?.cancel(); prefetchJob = null
            if (requestMode == RequestMode.Automatic) cancelRequest()
        }
    }

    private fun request(step: DanmakuPhase, automatic: Boolean = false, block: suspend () -> Unit) {
        cancelRequest()
        if (!automatic) {
            episodesHydrationJob?.cancel()
            episodesHydrationJob = null
        }
        val ticket = generation
        requestMode = if (automatic) RequestMode.Automatic else RequestMode.Manual; loadingStep = step; error = null
        job = scope.launch {
            try { block() }
            catch (e: CancellationException) {
                if (e is TimeoutCancellationException) {
                    val kind = classifyDanmakuError(e)
                    if (ticket == generation && (!automatic || track == null)) error = kind.label
                    android.util.Log.w("TigerTVDanmaku", "request timeout [${kind.name}]")
                } else {
                    throw e
                }
            }
            catch (e: Exception) {
                val kind = classifyDanmakuError(e)
                if (ticket == generation && (!automatic || track == null)) error = kind.label
                android.util.Log.w("TigerTVDanmaku", "request failed [${kind.name}]: ${e.javaClass.simpleName}")
            }
            finally { if (ticket == generation) { loadingStep = null; requestMode = null } }
        }
    }

    fun configure(url: String) {
        val normalized = url.trim().trimEnd('/')
        if (base == normalized) return
        cancelRequest(); episodesHydrationJob?.cancel(); episodesHydrationJob = null
        prefetchJob?.cancel(); prefetchJob = null
        error = null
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
            request(DanmakuPhase.Search) {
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
        request(DanmakuPhase.Search, automatic = true) {
            val ticket = generation
            api.autoMatch(
                query,
                workYear,
                episodeLabel,
                savedTitle = preferredTitle(base),
                savedEpisode = preferredEpisode(base),
                savedAutoEpisode = preferredAutoEpisode(base),
                onPhase = { if (ticket == generation) loadingStep = it },
                onTitles = { results -> if (ticket == generation) titles = (titles + results).distinctBy { it.id } },
                onAutoMatch = { choice -> if (ticket == generation) rememberAutoEpisode(base, choice) },
                onMatch = { match -> if (ticket == generation) activeChoice = match },
            )
            if (ticket == generation && track == null) error = DanmakuErrorKind.NotFound.label
        }
    }

    fun showCurrentChoice() {
        if (requestMode == RequestMode.Manual) return
        val match = activeChoice ?: return
        if (titles.none { it.id == match.title.id }) titles = listOf(match.title) + titles
        draft = Draft(match.title, match.episodes, match.episode)
        if (match.episodesIncomplete) {
            val api = configuredClient ?: return
            val server = base
            episodesHydrationJob?.cancel()
            episodesHydrationJob = scope.launch {
                try {
                    val available = api.episodes(match.title.id)
                    currentCoroutineContext().ensureActive()
                    if (base == server && available.isNotEmpty()) {
                        val merged = if (available.any { it.id == match.episode.id }) available else listOf(match.episode) + available
                        if (activeChoice === match) {
                            activeChoice = match.copy(episodes = merged, episodesIncomplete = false)
                        }
                        if (draft?.title?.id == match.title.id) {
                            draft = Draft(match.title, merged, match.episode)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
    }

    fun select(title: DanmakuTitle) {
        val api = configuredClient ?: return
        draft = Draft(title, emptyList())
        request(DanmakuPhase.Episodes) {
            val available = api.episodes(title.id)
            currentCoroutineContext().ensureActive()
            draft = Draft(title, available)
            if (available.isEmpty()) error = "暂无剧集"
        }
    }

    fun select(episode: DanmakuEpisode, onSelected: () -> Unit = {}) {
        val api = configuredClient ?: return
        val title = selectedTitle ?: return
        val available = episodes
        if (episode !in available) return
        request(DanmakuPhase.Track) {
            val data = api.comments(episode.id, manual = true)
            currentCoroutineContext().ensureActive()
            if (data.comments.isEmpty()) {
                error = DanmakuErrorKind.NotFound.label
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
        prefetchJob?.cancel()
        prefetchJob = scope.launch {
            try {
                val available = if (!match.episodesIncomplete) match.episodes else api.episodes(match.title.id)
                val nextEpisode = matchingDanmakuEpisode(available, nextEpisodeLabel, nextSeason) ?: return@launch
                if (nextEpisode.id == match.episode.id) return@launch
                api.comments(nextEpisode.id)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                android.util.Log.d("TigerTVDanmaku", "prefetch next failed [${classifyDanmakuError(error).name}]")
            }
        }
    }

    fun close() {
        cancelRequest()
        episodesHydrationJob?.cancel()
        episodesHydrationJob = null
    }
}
