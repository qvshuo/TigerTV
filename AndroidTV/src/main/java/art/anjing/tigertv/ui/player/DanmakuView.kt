package art.anjing.tigertv.ui.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.LruCache
import android.view.View
import androidx.core.graphics.withClip
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.media3.common.Player
import art.anjing.tigertv.core.DanmakuComment
import art.anjing.tigertv.core.DanmakuPhase
import art.anjing.tigertv.core.DanmakuTrack
import art.anjing.tigertv.core.danmakuRenderRules

/** One draw loop; positions derive from the actual Media3 clock, never wall time. */
internal class DanmakuView(context: Context) : View(context) {
    private val render = danmakuRenderRules
    private val lifetime = render.lifetimeMs
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = render.fontSizeTv * resources.displayMetrics.density
        typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
        style = Paint.Style.STROKE
        color = Color.BLACK
        strokeWidth = 2f * render.stroke * resources.displayMetrics.density
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = strokePaint.textSize
        typeface = strokePaint.typeface
        style = Paint.Style.FILL
    }

    private class Item {
        var timeMs = 0L
        var color = 0
        var text = ""
        var width = 0f
        var lane = 0
    }

    private val widths = LruCache<String, Float>(256)
    private val lastInLane = arrayOfNulls<Item>(render.lanes)
    private val wake = Runnable { invalidate() }
    internal var drawCount = 0L; private set
    private val active = ArrayDeque<Item>(render.visibleLimit)
    private val spare = ArrayDeque(List(render.visibleLimit) { Item() })
    private var comments: List<DanmakuComment> = emptyList()
    private var track: DanmakuTrack? = null
    private var cursor = 0
    private var contentWidthForLanes = 0f
    private var laneCount = 0
    private var lastTime = Long.MIN_VALUE
    private var loadingLabel: String? = null
    private var loadingLabelWidth = 0f
    private var player: Player? = null
    private var listenerAttached = false
    internal val commentCount: Int get() = comments.size
    internal var drawnCount = 0
        private set
    internal var lastClockMs = 0L
        private set

    private var cachedVideoWidth = -1
    private var cachedVideoHeight = -1
    private var cachedPixelRatio = -1f
    private var cachedWidth = -1
    private var cachedHeight = -1
    private var cachedLeft = 0f
    private var cachedTop = 0f
    private var cachedDanmakuHeight = 0f
    private var cachedLaneHeight = 0f
    private var cachedContentWidth = 0f
    private var cachedLanes = 0

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (!player.isPlaying || events.containsAny(
                    Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    Player.EVENT_IS_PLAYING_CHANGED,
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                    Player.EVENT_PLAYBACK_PARAMETERS_CHANGED,
                    Player.EVENT_VIDEO_SIZE_CHANGED,
                    Player.EVENT_TIMELINE_CHANGED,
                )
            ) {
                if (isVisible) invalidate()
            }
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            reset()
            if (isVisible) invalidate()
        }
    }

    private fun updateListenerAttachment() {
        val shouldAttach = isAttachedToWindow && isVisible && player != null
        if (shouldAttach && !listenerAttached) {
            player?.addListener(listener)
            listenerAttached = true
        } else if (!shouldAttach && listenerAttached) {
            player?.removeListener(listener)
            listenerAttached = false
        }
    }

    fun bind(media: Player, data: DanmakuTrack?, enabled: Boolean, loading: DanmakuPhase? = null, message: String? = null) {
        var changed = false
        if (player !== media) {
            if (listenerAttached) {
                player?.removeListener(listener)
                listenerAttached = false
            }
            player = media
            reset()
            changed = true
        }
        if (track !== data) {
            track = data
            comments = data?.comments.orEmpty()
            reset()
            changed = true
        }
        val status = (loading?.label ?: message)?.takeIf { enabled }
        if (loadingLabel != status) {
            loadingLabel = status
            loadingLabelWidth = status?.let(fillPaint::measureText) ?: 0f
            contentDescription = status
            changed = true
        }
        val nextVisibility = if (status != null || enabled && comments.isNotEmpty()) VISIBLE else GONE
        if (visibility != nextVisibility) {
            visibility = nextVisibility
            if (isGone) drawnCount = 0
            removeCallbacks(wake)
            changed = true
        }
        updateListenerAttachment()
        if (changed && isVisible) invalidate()
    }

    private fun drawOutlined(canvas: Canvas, text: String, x: Float, y: Float, color: Int) {
        canvas.drawText(text, x, y, strokePaint)
        fillPaint.color = 0xFF000000.toInt() or color
        canvas.drawText(text, x, y, fillPaint)
    }

    private fun recycle(item: Item) {
        if (lastInLane[item.lane] === item) lastInLane[item.lane] = null
        item.text = ""
        spare.addLast(item)
    }

    private fun expire(timeMs: Long) {
        while (active.isNotEmpty() && timeMs - active.first().timeMs >= lifetime) recycle(active.removeFirst())
    }

    private fun clearActive() {
        while (active.isNotEmpty()) recycle(active.removeFirst())
    }

    private fun reset() {
        clearActive()
        drawnCount = 0
        lastTime = Long.MIN_VALUE
        cursor = 0
        removeCallbacks(wake)
    }

    private fun lowerBound(time: Long): Int {
        var lo = 0
        var hi = comments.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (comments[mid].timeMs < time) lo = mid + 1 else hi = mid
        }
        return lo
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { reset() }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        removeCallbacks(wake)
        val media = player ?: return
        drawCount++
        val now = media.currentPosition.coerceAtLeast(0)
        lastClockMs = now
        if (now < lastTime || lastTime == Long.MIN_VALUE || now - lastTime > 1_500) {
            clearActive()
            cursor = lowerBound((now - 2 * lifetime).coerceAtLeast(0))
        }
        val size = render.fontSizeTv * resources.displayMetrics.density
        if (size <= 0f) return
        val video = media.videoSize
        if (width != cachedWidth || height != cachedHeight ||
            video.width != cachedVideoWidth || video.height != cachedVideoHeight ||
            video.pixelWidthHeightRatio != cachedPixelRatio || size != fillPaint.textSize
        ) {
            if (size != fillPaint.textSize) {
                widths.evictAll()
                strokePaint.textSize = size
                fillPaint.textSize = size
                loadingLabelWidth = loadingLabel?.let(fillPaint::measureText) ?: 0f
            }
            val aspect = if (video.width > 0 && video.height > 0) {
                video.width * video.pixelWidthHeightRatio / video.height
            } else {
                width.toFloat() / height.coerceAtLeast(1)
            }
            val cw = minOf(width.toFloat(), height * aspect)
            val ch = minOf(height.toFloat(), width / aspect)
            val lh = size * render.lineHeight
            cachedWidth = width
            cachedHeight = height
            cachedVideoWidth = video.width
            cachedVideoHeight = video.height
            cachedPixelRatio = video.pixelWidthHeightRatio
            cachedContentWidth = cw
            cachedLeft = (width - cw) / 2
            cachedTop = (height - ch) / 2
            cachedLaneHeight = lh
            cachedDanmakuHeight = minOf(ch, lh * render.lanes)
            cachedLanes = (ch / lh).toInt().coerceIn(1, render.lanes)
        }
        val contentWidth = cachedContentWidth
        val laneHeight = cachedLaneHeight
        val danmakuHeight = cachedDanmakuHeight
        val lanes = cachedLanes
        val left = cachedLeft
        val top = cachedTop
        if (contentWidthForLanes != contentWidth || laneCount != lanes) {
            contentWidthForLanes = contentWidth
            laneCount = lanes
            clearActive()
            cursor = lowerBound((now - 2 * lifetime).coerceAtLeast(0))
        }
        loadingLabel?.let { label ->
            val x = (width - loadingLabelWidth) / 2
            val y = top + fillPaint.textSize * 1.3f
            canvas.withClip(left, top, left + contentWidth, top + danmakuHeight) {
                drawOutlined(canvas, label, x, y, 0xFFFFFF)
            }
            return
        }
        val gap = fillPaint.textSize * render.gapEm
        while (cursor < comments.size && comments[cursor].timeMs <= now) {
            val comment = comments[cursor++]
            expire(comment.timeMs)
            if (spare.isEmpty()) continue
            val text = comment.text.take(100)
            val textWidth = widths.get(text) ?: fillPaint.measureText(text).also { widths.put(text, it) }
            var lane = -1
            for (i in 0 until lanes) {
                val previous = lastInLane[i]
                if (previous == null || render.fits(contentWidth, previous.width, textWidth, comment.timeMs - previous.timeMs, gap)) {
                    lane = i
                    break
                }
            }
            if (lane < 0) continue
            val item = spare.removeFirst()
            item.timeMs = comment.timeMs
            item.color = comment.color
            item.text = text
            item.width = textWidth
            item.lane = lane
            active.addLast(item)
            lastInLane[lane] = item
        }
        expire(now)
        drawnCount = active.size
        val baseline = top + fillPaint.textSize * 1.3f
        canvas.withClip(left, top, left + contentWidth, top + danmakuHeight) {
            for (i in 0 until active.size) {
                val item = active[i]
                val x = left + contentWidth - (now - item.timeMs).toFloat() / lifetime * (contentWidth + item.width)
                val y = baseline + item.lane * laneHeight
                drawOutlined(canvas, item.text, x, y, item.color)
            }
        }
        lastTime = now
        if (media.isPlaying && isVisible) {
            if (active.isNotEmpty()) postInvalidateOnAnimation()
            else if (cursor < comments.size) {
                val delay = ((comments[cursor].timeMs - now).coerceAtLeast(1) / media.playbackParameters.speed).toLong().coerceAtLeast(1)
                postDelayed(wake, delay)
            }
        }
    }

    fun release() {
        removeCallbacks(wake)
        if (listenerAttached) {
            player?.removeListener(listener)
            listenerAttached = false
        }
        player = null
        clearActive()
        comments = emptyList()
        track = null
        widths.evictAll()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateListenerAttachment()
        reset()
        if (isVisible) invalidate()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(wake)
        if (listenerAttached) {
            player?.removeListener(listener)
            listenerAttached = false
        }
        super.onDetachedFromWindow()
    }
}
