package art.anjing.tigertv.ui.player

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.hls.HlsDataSourceFactory
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.session.MediaSession
import art.anjing.tigertv.core.USER_AGENT
import art.anjing.tigertv.core.effectiveToVideoMs
import art.anjing.tigertv.core.hlsPrefetchDefaults
import art.anjing.tigertv.core.normalizeUrl
import art.anjing.tigertv.core.productDefaults
import art.anjing.tigertv.core.videoToEffectiveMs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

data class PlayerSnapshot(
    val positionMillis: Long = 0,
    val durationMillis: Long = 0,
    val bufferedMillis: Long = 0,
    val playWhenReady: Boolean = false,
    val ready: Boolean = false,
    val buffering: Boolean = false,
    val ended: Boolean = false,
    val seekable: Boolean = false,
    val speed: Float = 1f
)

@androidx.annotation.OptIn(UnstableApi::class)
class Media3Controller(context: Context) {
    private interface PlaybackListener : Player.Listener, AnalyticsListener

    private val appContext = context.applicationContext
    @Volatile private var hlsSession: HlsPlaybackSession? = null
    internal val removedIntervals get() = hlsSession?.removed.orEmpty()
    private var hlsPrefetch: HlsSegmentPrefetch? = null
    private val upstream = DefaultDataSource.Factory(appContext, OkHttpDataSource.Factory(PlaybackHttp.client).setUserAgent(USER_AGENT))
    private val cachedMediaSourceFactory = DefaultMediaSourceFactory(MediaDiskCache.factory(appContext, upstream))
    private val forwardBufferMs = productDefaults.forwardBufferSeconds * 1_000
    val player = ExoPlayer.Builder(appContext)
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBufferDurationsMsForStreaming(
                    forwardBufferMs,
                    forwardBufferMs,
                    1_000,
                    2_000,
                )
                .build()
        )
        .setSeekBackIncrementMs(10_000)
        .setSeekForwardIncrementMs(10_000)
        .setMediaSourceFactory(DefaultMediaSourceFactory(upstream))
        .build()

    private val sessionPlayer = object : ForwardingPlayer(player) {
        override fun play() = this@Media3Controller.play()
        override fun pause() = this@Media3Controller.pause()
        override fun stop() {
            savePosition(force = true)
            super.stop()
        }
        override fun seekTo(positionMs: Long) = this@Media3Controller.seekTo(positionMs)
        override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
            clearEnded()
            super.seekTo(mediaItemIndex, positionMs)
            savePosition(force = true)
        }
        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (playWhenReady) play() else pause()
        }
    }
    private val mediaSession = MediaSession.Builder(appContext, sessionPlayer)
        .setId(java.util.UUID.randomUUID().toString())
        .build()

    var snapshot by mutableStateOf(PlayerSnapshot())
        private set
    var livePositionMillis by mutableLongStateOf(0L)
        private set
    var liveBufferedMillis by mutableLongStateOf(0L)
        private set
    var hasVideoFrame by mutableStateOf(false)
        private set
    private var resumeOnForeground = false
    private var inBackground = false
    private var pendingLoad: (() -> Unit)? = null
    private var listener: PlaybackListener? = null
    private var onPosition: ((Long, Boolean) -> Unit)? = null
    private var onResumed: (() -> Unit)? = null
    private var onReplay: (() -> Unit)? = null
    private var lastSavedPosition: Long? = null
    private var didStart = false
    private var restoring = false
    private var clampPrestartedPosition = false
    private var ended = false
    private var closed = false
    private data class NextPreheat(val uri: Uri, val filterAds: Boolean, val job: Job)
    private var nextPreheat: NextPreheat? = null

    private fun clearEnded() {
        if (ended) {
            ended = false
            onResumed?.invoke()
        }
    }

    fun load(
        url: String, positionMillis: Long, title: String,
        onStarted: () -> Unit, onPosition: (Long, Boolean) -> Unit, onError: (String) -> Unit,
        filterAds: Boolean = productDefaults.filterAds, speed: Float = 1f, onEnded: () -> Unit = {},
        onResumed: () -> Unit = {}, onReplay: (() -> Unit)? = null,
    ) {
        if (closed) return
        unload()
        if (inBackground) {
            pendingLoad = { load(url, positionMillis, title, onStarted, onPosition, onError, filterAds, speed, onEnded, onResumed, onReplay) }
            return
        }
        val uri = normalizeUrl(url).toUri()
        if (nextPreheat?.let { it.uri != uri || it.filterAds != filterAds } == true) cancelNextPreheat()
        val valid = when (uri.scheme?.lowercase()) {
            "http", "https" -> !uri.host.isNullOrBlank()
            "file" -> uri.path?.startsWith("/") == true
            else -> false
        }
        if (!valid) {
            onError("无效播放地址")
            return
        }
        val mayFilter = filterAds && mayFilterHls(uri)
        val currentSession = HlsPlaybackSession(uri, filterAds)
        player.setPlaybackSpeed(speed)
        hlsSession = currentSession
        this.onPosition = onPosition
        this.onResumed = onResumed
        this.onReplay = onReplay
        restoring = true
        clampPrestartedPosition = false
        listener = object : PlaybackListener {
            override fun onEvents(player: Player, events: Player.Events) { if (listener === this) refresh() }

            override fun onDownstreamFormatChanged(eventTime: AnalyticsListener.EventTime, mediaLoadData: MediaLoadData) {
                if (listener !== this || mediaLoadData.trackType == C.TRACK_TYPE_AUDIO) return
                val manifest = player.currentManifest as? HlsManifest ?: return
                val format = mediaLoadData.trackFormat ?: return
                currentSession.selectVideoVariant(manifest.multivariantPlaylist, manifest.mediaPlaylist.baseUri.toUri(), format)
            }

            override fun onRenderedFirstFrame() {
                if (listener === this) hasVideoFrame = true
            }

            private fun applyRestoreSeek(duration: Long) {
                if (restoring) {
                    if (mayFilter) {
                        val effective = videoToEffectiveMs(currentSession.removed, positionMillis)
                        if (effective > 0) player.seekTo(if (duration != C.TIME_UNSET && effective >= duration) 0 else effective)
                    } else if (duration != C.TIME_UNSET && positionMillis >= duration) player.seekTo(0)
                    restoring = false
                } else if (clampPrestartedPosition) {
                    clampPrestartedPosition = false
                    if (duration != C.TIME_UNSET && player.currentPosition >= duration) player.seekTo(0)
                }
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (listener !== this || timeline.isEmpty) return
                val duration = player.duration
                if (duration != C.TIME_UNSET && duration > 0L) applyRestoreSeek(duration)
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (listener !== this) return
                if (state == Player.STATE_READY || state == Player.STATE_ENDED) {
                    applyRestoreSeek(player.duration)
                }
                if (state == Player.STATE_ENDED && didStart && !ended) {
                    ended = true
                    lastSavedPosition = 0
                    onEnded()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (listener !== this) return
                if (isPlaying && !restoring && !didStart) {
                    didStart = true
                    onStarted()
                } else if (!isPlaying) savePosition(force = true)
            }

            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (listener !== this) return
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    hlsPrefetch?.cancelPending()
                    if (!restoring && didStart) cancelNextPreheat()
                    clearEnded()
                    savePosition(force = true)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (listener !== this) return
                savePosition(force = true)
                hlsPrefetch?.cancelPending()
                cancelNextPreheat()
                onError(error.message ?: "播放失败")
            }
        }.also {
            player.addListener(it)
            if (mayFilter) player.addAnalyticsListener(it)
        }
        try {
            val metadata = MediaMetadata.Builder().setTitle(title).build()
            val item = MediaItem.Builder().setUri(uri).setMediaMetadata(metadata).build()
            val cachedPlaylist = if (mayFilter && positionMillis > 0) HlsPlaylistCache.get(uri, true)?.takeIf { !it.isMaster } else null
            val startPosition = when {
                !mayFilter -> positionMillis.coerceAtLeast(0)
                cachedPlaylist != null -> {
                    restoring = false
                    clampPrestartedPosition = true
                    videoToEffectiveMs(cachedPlaylist.removed, positionMillis).coerceAtLeast(0)
                }
                else -> 0L
            }
            if (mayFilterHls(uri)) {
                val prefetch = HlsSegmentPrefetch(upstream, MediaDiskCache::isCached)
                hlsPrefetch = prefetch
                val hlsFactory = HlsMediaSource.Factory(HlsDataSourceFactory { type ->
                    if (type == C.DATA_TYPE_MEDIA) MediaDiskCache.wrap(appContext, prefetch.source())
                    else HlsAdDataSource(upstream.createDataSource(), currentSession)
                }).setPlaylistParserFactory(prefetch)
                player.setMediaSource(hlsFactory.createMediaSource(item), startPosition)
            } else if (uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true)) {
                player.setMediaSource(cachedMediaSourceFactory.createMediaSource(item), startPosition)
            } else {
                player.setMediaItem(item, startPosition)
            }
            player.prepare()
        } catch (error: Exception) {
            unload()
            onError(error.message ?: "播放失败")
        }
    }

    fun refresh() {
        if (closed) return
        val position = player.currentPosition.coerceAtLeast(0)
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0
        val buffered = player.bufferedPosition.coerceAtLeast(0)
        livePositionMillis = position
        liveBufferedMillis = buffered
        snapshot = PlayerSnapshot(
            positionMillis = position, durationMillis = duration,
            bufferedMillis = buffered, playWhenReady = player.playWhenReady && !ended,
            ready = player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_ENDED,
            buffering = player.playbackState == Player.STATE_BUFFERING || restoring,
            ended = ended, seekable = duration > 0 && player.isCurrentMediaItemSeekable,
            speed = player.playbackParameters.speed
        )
    }

    fun refreshProgress() {
        if (closed) return
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0
        if (duration != snapshot.durationMillis) {
            refresh()
            return
        }
        livePositionMillis = player.currentPosition.coerceAtLeast(0)
        liveBufferedMillis = player.bufferedPosition.coerceAtLeast(0)
    }

    private fun shouldPreheatNextEpisode(): Boolean {
        if (closed || ended || !didStart || restoring || !player.isPlaying) return false
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: return false
        val position = player.currentPosition.coerceAtLeast(0)
        val buffered = player.bufferedPosition.coerceAtLeast(0)
        return duration - position <= hlsPrefetchDefaults.nextPreheatRemainingSeconds * 1000L &&
            (buffered >= (duration - hlsPrefetchDefaults.nextPreheatEndMarginSeconds * 1000L).coerceAtLeast(0L) ||
                buffered - position >= hlsPrefetchDefaults.nextPreheatAheadSeconds * 1000L)
    }

    fun preheatNext(scope: CoroutineScope, url: String, filterAds: Boolean) {
        if (!shouldPreheatNextEpisode()) return
        val uri = normalizeUrl(url).toUri()
        if (!mayFilterHls(uri) || nextPreheat?.let { it.uri == uri && it.filterAds == filterAds } == true) return
        cancelNextPreheat()
        val job = scope.launch {
            HlsPlaylistCache.prefetch(uri, filterAds)?.firstSegmentUri?.let { HlsSegmentPrefetch.warmSegment(it) }
        }
        nextPreheat = NextPreheat(uri, filterAds, job)
    }

    fun cancelNextPreheat() {
        val preheat = nextPreheat ?: return
        nextPreheat = null
        preheat.job.cancel()
        HlsSegmentPrefetch.clearWarmed()
    }

    fun togglePlayback() {
        if (closed) return
        if (player.playWhenReady && !ended) pause() else play()
        refresh()
    }

    fun seekTo(positionMillis: Long) {
        if (closed) return
        if (snapshot.seekable) {
            clearEnded()
            player.seekTo(positionMillis.coerceIn(0, (snapshot.durationMillis - 1_000).coerceAtLeast(0)))
        }
        refresh()
    }

    fun setSpeed(speed: Float) {
        if (closed) return
        player.setPlaybackSpeed(speed)
        refresh()
    }

    fun onBackground() {
        if (closed || inBackground) return
        inBackground = true
        resumeOnForeground = player.playWhenReady && !ended
        hlsPrefetch?.cancelPending()
        cancelNextPreheat()
        savePosition(force = true)
        player.pause()
    }

    fun onForeground() {
        if (closed || !inBackground) return
        inBackground = false
        val resume = resumeOnForeground
        resumeOnForeground = false
        val load = pendingLoad
        pendingLoad = null
        load?.invoke()
        if (resume && player.mediaItemCount > 0) play()
    }

    fun playbackProgressPercent(savedPositionMillis: Long): Int? {
        if (ended) return 100
        if (savedPositionMillis == 0L) return 0
        val duration = player.duration.takeIf { it > 0 } ?: return null
        return (100.0 * player.currentPosition / duration).toInt().coerceIn(0, 100)
    }

    fun savePosition(force: Boolean = false) {
        if (closed || !didStart || restoring || ended) return
        val current = player.currentPosition.coerceAtLeast(0)
        val position = hlsSession?.removed?.let { effectiveToVideoMs(it, current) } ?: current
        if (!force && position == lastSavedPosition) return
        lastSavedPosition = position
        onPosition?.invoke(position, force)
    }

    fun play() {
        if (closed) return
        if (ended) {
            onReplay?.let { it(); return }
            clearEnded()
            player.seekTo(0)
        }
        // Loads requested after ON_PAUSE retain playback intent until ON_RESUME.
        if (inBackground) resumeOnForeground = true else player.play()
    }

    fun pause() {
        if (closed) return
        resumeOnForeground = false
        savePosition(force = true)
        player.pause()
    }

    fun unload() {
        if (closed) return
        pendingLoad = null
        savePosition(force = true)
        listener?.let {
            player.removeListener(it)
            player.removeAnalyticsListener(it)
        }
        listener = null
        onPosition = null
        onResumed = null
        onReplay = null
        lastSavedPosition = null
        resumeOnForeground = false
        didStart = false
        restoring = false
        clampPrestartedPosition = false
        ended = false
        player.stop()
        player.clearMediaItems()
        hlsPrefetch?.close()
        hlsPrefetch = null
        hlsSession = null
        hasVideoFrame = false
        livePositionMillis = 0L
        liveBufferedMillis = 0L
        snapshot = PlayerSnapshot(speed = player.playbackParameters.speed)
    }

    fun close() {
        if (closed) return
        cancelNextPreheat()
        unload()
        mediaSession.release()
        player.release()
        closed = true
    }
}
