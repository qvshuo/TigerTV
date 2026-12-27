package art.anjing.tigertv.ui.player

import androidx.compose.runtime.*
import art.anjing.tigertv.core.*
import kotlinx.coroutines.*

internal class DanmakuState(
    private val scope: CoroutineScope,
    private val client: (String) -> DanmakuClient,
    initialEnabled: Boolean = productDefaults.danmakuEnabled,
    private val episodeLabel: String = "",
    private val rememberTitle: (String, Long) -> Unit = { _, _ -> },
    private val preferredTitle: (String) -> Long? = { null },
    private val workYear: String = "",
    private val rememberEpisode: (String, DanmakuChoice) -> Unit = { _, _ -> },
    private val preferredEpisode: (String) -> DanmakuChoice? = { null },
    private val rememberAutoEpisode: (String, DanmakuChoice) -> Unit = { _, _ -> },
    private val playbackDurationMs: () -> Long = { 0L },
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
    private class Request(val automatic: Boolean, initialStep: DanmakuPhase) {
        var step by mutableStateOf(initialStep)
        lateinit var job: Job
    }
    private var activeRequest by mutableStateOf<Request?>(null)
    val loadingStep get() = activeRequest?.step
    val busy get() = activeRequest != null
    var error by mutableStateOf<String?>(null); private set
    private var episodesHydrationJob: Job? = null
    private var workTitle = ""
    private var base by mutableStateOf("")
    private var configuredClient: DanmakuClient? = null
    val isConfigured: Boolean get() = base.isNotBlank()

    private fun cancelRequest() {
        val pending = activeRequest
        activeRequest = null
        pending?.job?.cancel()
    }

    fun toggleEnabled() {
        enabled = !enabled
        if (!enabled && activeRequest?.automatic == true) cancelRequest()
    }

    private fun request(step: DanmakuPhase, automatic: Boolean = false, block: suspend (Request) -> Unit) {
        cancelRequest()
        if (!automatic) {
            episodesHydrationJob?.cancel()
            episodesHydrationJob = null
        }
        error = null
        val request = Request(automatic, step)
        request.job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                block(request)
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                val kind = classifyDanmakuError(e)
                if (activeRequest === request && (!automatic || track == null)) error = kind.label
                android.util.Log.w("TigerTVDanmaku", "request failed [${kind.name}]: ${e.javaClass.simpleName}")
            } finally {
                if (activeRequest === request) activeRequest = null
            }
        }
        activeRequest = request
        request.job.start()
    }

    fun configure(url: String) {
        val normalized = url.trim().trimEnd('/')
        if (base == normalized) return
        cancelRequest(); episodesHydrationJob?.cancel(); episodesHydrationJob = null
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
        request(DanmakuPhase.Search, automatic = true) { ticket ->
            api.autoMatch(
                query,
                workYear,
                episodeLabel,
                savedTitle = preferredTitle(base),
                savedEpisode = preferredEpisode(base),
                savedAutoEpisode = preferredAutoEpisode(base),
                playbackDurationMs = playbackDurationMs,
                onPhase = { if (activeRequest === ticket) ticket.step = it },
                onTitles = { results -> if (activeRequest === ticket) titles = (titles + results).distinctBy { it.id } },
                onAutoMatch = { choice -> if (activeRequest === ticket) rememberAutoEpisode(base, choice) },
                onMatch = { match -> if (activeRequest === ticket) activeChoice = match },
            )
            if (activeRequest === ticket && track == null) error = DanmakuErrorKind.NotFound.label
        }
    }

    fun showCurrentChoice() {
        if (activeRequest?.automatic == false) return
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

    suspend fun prefetchNext(nextEpisodeLabel: String, preferences: DanmakuPreferences.Episode) {
        val api = configuredClient ?: return
        val match = activeChoice ?: return
        if (!enabled || nextEpisodeLabel.isBlank()) return
        val server = base
        try {
            val preferred = preferences.preferredTitle(server)
            val known = preferences.preferredEpisode(server) ?: preferences.preferredAutoEpisode(server)
                ?.takeIf { preferred == null || it.title.id == preferred }
            if (known != null) {
                api.comments(known.episode.id)
                return
            }
            if (preferred != null && preferred != match.title.id) return
            val nextSeason = danmakuSeason(workTitle) ?: danmakuSeason(nextEpisodeLabel)
            val available = if (!match.episodesIncomplete) match.episodes else api.episodes(match.title.id)
            val nextEpisode = matchingDanmakuEpisode(available, nextEpisodeLabel, nextSeason) ?: return
            if (nextEpisode.id == match.episode.id) return
            val track = api.comments(nextEpisode.id)
            currentCoroutineContext().ensureActive()
            if (track.comments.isNotEmpty() && activeChoice === match && base == server &&
                preferences.preferredAutoEpisode(server) == null) {
                preferences.rememberAutoEpisode(server, DanmakuChoice(match.title, nextEpisode))
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            android.util.Log.d("TigerTVDanmaku", "prefetch next failed [${classifyDanmakuError(error).name}]")
        }
    }

    fun close() {
        cancelRequest()
        episodesHydrationJob?.cancel()
        episodesHydrationJob = null
    }
}
