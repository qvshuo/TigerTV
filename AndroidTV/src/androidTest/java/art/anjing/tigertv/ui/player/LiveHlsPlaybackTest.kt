package art.anjing.tigertv.ui.player

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.core.net.toUri
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import art.anjing.tigertv.debug.SeekProbeActivity
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject

/** Opt-in real CDN test. No fixture or historical ad position is substituted for current media. */
@androidx.annotation.OptIn(UnstableApi::class)
class LiveHlsPlaybackTest {
    @Test fun surveySourcesAtDoubleSpeed() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val input = context.filesDir.resolve("source-playback-survey.json")
        assumeTrue(input.isFile)
        val samples = JSONArray(input.readText())
        for (index in 0 until samples.length()) {
            val sample = samples.getJSONObject(index)
            val result = JSONObject().put("id", sample.getString("id"))
            val launchedAt = SystemClock.elapsedRealtime()
            val intent = Intent(context, SeekProbeActivity::class.java).setData(sample.getString("url").toUri())
                .putExtra("start_ms", 0L).putExtra("end_ms", 1L)
            try {
                ActivityScenario.launch<SeekProbeActivity>(intent).use { scenario ->
                    var firstFrameAt = 0L
                    var position = 0L
                    var stallStart = 0L
                    var stallMs = 0L
                    var stalls = 0
                    var active = true
                    var outcome = "timeout"
                    scenario.onActivity { it.controller!!.apply { setSpeed(2f); play() } }
                    while (active && SystemClock.elapsedRealtime() - launchedAt < 26_000) {
                        scenario.onActivity {
                            val controller = it.controller!!
                            val player = controller.player
                            val now = SystemClock.elapsedRealtime()
                            position = player.currentPosition
                            if (firstFrameAt == 0L && controller.hasVideoFrame && player.isPlaying) firstFrameAt = now
                            if (firstFrameAt > 0) {
                                if (player.playbackState == Player.STATE_BUFFERING && stallStart == 0L) {
                                    stallStart = now
                                    stalls++
                                } else if (stallStart != 0L && player.isPlaying) {
                                    stallMs += now - stallStart
                                    stallStart = 0L
                                }
                            }
                            if (player.playerError != null) {
                                outcome = "playback_error"
                                result.put("error_code", player.playerError!!.errorCodeName)
                                active = false
                            } else if (position >= 20_000 || player.playbackState == Player.STATE_ENDED) {
                                outcome = if (firstFrameAt > 0 && position >= 20_000) "played" else "short"
                                active = false
                            }
                            result.put("rate", player.playbackParameters.speed.toDouble())
                                .put("filtered_segments", controller.removedIntervals.size)
                        }
                        if (active) Thread.sleep(100)
                    }
                    val now = SystemClock.elapsedRealtime()
                    result.put("status", outcome).put("position_ms", position).put("stalls", stalls)
                        .put("stall_ms", stallMs + if (stallStart == 0L) 0 else now - stallStart)
                        .put("startup_ms", if (firstFrameAt == 0L) JSONObject.NULL else firstFrameAt - launchedAt)
                }
            } catch (error: Exception) {
                result.put("status", error.javaClass.simpleName)
            }
            instrumentation.sendStatus(0, Bundle().apply { putString("source_playback", result.toString()) })
        }
    }

    @Test fun currentPlaylistPlaysAcrossRemovedGroups() {
        val args = InstrumentationRegistry.getArguments()
        val url = args.getString("media_url")
        val site = args.getString("media_site")
        assumeNotNull(url, site)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(context, SeekProbeActivity::class.java).setData(url!!.toUri())
            .putExtra("start_ms", 0L).putExtra("end_ms", 1L)
        ActivityScenario.launch<SeekProbeActivity>(intent).use { scenario ->
            fun <T> onPlayer(block: (Media3Controller) -> T): T {
                var value: T? = null
                scenario.onActivity { value = block(it.controller!!) }
                @Suppress("UNCHECKED_CAST") return value as T
            }
            fun await(label: String, timeout: Long = 30_000, condition: (Media3Controller) -> Boolean) {
                val end = android.os.SystemClock.elapsedRealtime() + timeout
                while (android.os.SystemClock.elapsedRealtime() < end) {
                    if (onPlayer { assertNull(it.player.playerError); condition(it) }) return
                    Thread.sleep(100)
                }
                fail("Timed out: $label")
            }
            if (args.getString("expect_filter") == "false") {
                onPlayer { it.play() }
                await("original CDN playback") { it.player.isPlaying }
                onPlayer { it.player.seekTo(120_000) }
                await("original CDN seek") { it.player.isPlaying && it.player.currentPosition > 121_000 }
                onPlayer {
                    assertTrue(it.removedIntervals.isEmpty())
                    assertTrue(it.player.videoDecoderCounters!!.renderedOutputBufferCount > 0)
                    assertTrue(it.player.audioDecoderCounters!!.renderedOutputBufferCount > 0)
                    it.pause()
                }
                val paused = onPlayer { it.player.currentPosition }
                Thread.sleep(1_000)
                assertTrue(kotlin.math.abs(onPlayer { it.player.currentPosition } - paused) < 100)
                onPlayer { it.setSpeed(2f); it.play() }
                await("original CDN rate") { it.player.currentPosition > paused + 1_000 }
                android.util.Log.i("TigerTVLive", "source=$site filtered=false audioVideoRendered=true seekPauseRate=true")
                return
            }
            await("current filtered media") { it.player.playbackState == Player.STATE_READY && it.removedIntervals.isNotEmpty() }
            val intervals = onPlayer { it.removedIntervals }
            assertTrue(intervals.isNotEmpty())
            // Use only intervals recognized from this exact response. Check every retained join.
            val duration = onPlayer { it.player.duration }
            for (ad in intervals) {
                val boundary = art.anjing.tigertv.core.videoToEffectiveMs(intervals, ad.endMs)
                // A removed tail has no following scene: check the retained end separately.
                if (boundary + 2_000 >= duration) continue
                onPlayer { it.player.seekTo((boundary - 1_200).coerceAtLeast(0)); it.play() }
                await("join playback") { it.player.isPlaying && it.player.currentPosition >= boundary + 1_200 }
                onPlayer {
                    assertTrue(it.player.videoDecoderCounters!!.renderedOutputBufferCount > 0)
                    assertTrue(it.player.audioDecoderCounters!!.renderedOutputBufferCount > 0)
                    assertEquals(ad.endMs + 1_000, art.anjing.tigertv.core.effectiveToVideoMs(intervals, boundary + 1_000))
                }
            }
            onPlayer { it.pause() }
            val paused = onPlayer { it.player.currentPosition }
            Thread.sleep(1_000)
            assertTrue(kotlin.math.abs(onPlayer { it.player.currentPosition } - paused) < 100)
            onPlayer { it.setSpeed(1.5f); it.play() }
            await("rate playback") { it.player.currentPosition >= paused + 1_000 }
            onPlayer { assertEquals(1.5f, it.player.playbackParameters.speed) }
            android.util.Log.i("TigerTVLive", "source=$site groups=${intervals.size} removedMs=${intervals.sumOf { it.endMs - it.startMs }} durationMs=$duration audioVideoRendered=true pauseAndRate=true")
        }
    }
}
