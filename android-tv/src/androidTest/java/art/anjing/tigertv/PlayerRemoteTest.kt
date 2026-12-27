package art.anjing.tigertv

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import art.anjing.tigertv.domain.episodePositionKey
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.ViewModelStore
import androidx.media3.ui.PlayerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.Surface
import art.anjing.tigertv.core.*
import art.anjing.tigertv.ui.player.PlaybackPreferences
import art.anjing.tigertv.ui.player.PlayerScreen
import art.anjing.tigertv.ui.theme.TigerTVTheme
import art.anjing.tigertv.ui.viewmodel.TigerTVViewModel
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TestRule

@RunWith(AndroidJUnit4::class)
class PlayerRemoteTest {
    @get:Rule(order = 0) val preferencesBackup: TestRule = PlaybackPreferencesBackup()
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val shown = mutableStateOf(true)
    private lateinit var rootView: View
    private val store = ViewModelStore()
    private lateinit var model: TigerTVViewModel
    private lateinit var video: File
    private var exits = 0

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Before fun preparePlayer() {
        val context = instrumentation.targetContext
        context.getSharedPreferences("danmaku", 0).edit().clear().commit()
        context.getSharedPreferences("playback", 0).edit().clear().commit()
        video = File(context.cacheDir, "remote-control-test.mp4")
        instrumentation.context.assets.open("player-test.mp4").use { input -> video.outputStream().use(input::copyTo) }
        val files = ConcurrentHashMap<String, String>().apply {
            put("source", """{"api_site":{"test":{"name":"🎬测试","api":"https://fixture.test/api"}}}""")
        }
        val storage = object : Storage {
            override fun read(path: String) = files[path]
            override fun writeAtomic(path: String, text: String) { files[path] = text }
        }
        val mediaUrl = video.toURI().toString()
        val episodes = "第一集$$mediaUrl#第二集$$mediaUrl"
        val separator = "$$$"
        val lineNames = "主线${separator}备用线路"
        val lineEpisodes = episodes + separator + episodes
        val response = """{"code":1,"list":[{"vod_id":1,"vod_name":"遥控器测试","vod_year":"2026","vod_play_from":"$lineNames","vod_play_url":"$lineEpisodes"}]}"""
        val core = CoreService("cache", "source", storage, configureClient(HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            if (path.contains("/api/v2/")) {
                if (BuildConfig.DEFAULT_DANMAKU_SERVER.isEmpty()) {
                    assertEquals("Only the saved API address may be used", "fixture.test", request.url.host)
                }
            }
            if (request.url.host == "m.douban.com") respond("""{"subject_collection_items":[]}""")
            else if (path.endsWith("/api/v2/search/anime")) respond("""{"success":true,"animes":[{"animeId":101,"animeTitle":"遥控器测试(2026)【国产剧】","source":"test"},{"animeId":102,"animeTitle":"遥控器测试(2026)【国产剧】","source":"other"}]}""")
            else if (path.contains("/api/v2/bangumi/")) respond("""{"success":true,"bangumi":{"episodes":[{"episodeId":11,"episodeNumber":"1","episodeTitle":"第1集：再见朋友！出发前…"},{"episodeId":12,"episodeNumber":"2"},{"episodeId":13,"episodeTitle":"抢鲜版：真心话抢先看"},{"episodeId":14,"episodeTitle":"加更版：张萌落泪马天宇拥抱"}]}}""")
            else if (path.contains("/api/v2/comment/")) respond("""{"comments":[{"p":"300,1,16777215","m":"布局测试弹幕"}]}""")
            else {
                assertEquals("Ordinary playback must not probe through core", "fixture.test", request.url.host)
                respond(response)
            }
        })))
        compose.runOnIdle {
            model = TigerTVViewModel(core)
            store.put("player", model)
            model.onKeywordChange("遥控器测试")
            model.search()
        }
        compose.waitUntil(10_000) { model.works.isNotEmpty() && !model.isSearching }
        compose.runOnIdle { model.detail.selectResult(model.works.single().sources.first { it.site == "🎬测试" }) }
        compose.waitUntil(10_000) { model.detail.fetchResponse != null && !model.detail.isFetching }
        compose.runOnIdle { model.detail.selectEpisode(0) }
        compose.waitUntil(10_000) { model.detail.playback.current?.url != null }
        compose.setContent {
            TigerTVTheme {
                Surface(Modifier.fillMaxSize()) {
                    rootView = LocalView.current
                    if (shown.value) {
                        PlayerScreen(model) { exits++; shown.value = false }
                    }
                }
            }
        }
        compose.waitUntil(15_000) { model.viewingHistory?.work(model.works.single().id)?.resources?.isNotEmpty() == true }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(model.detail.playback.current?.url, findPlayerView(rootView)?.player?.currentMediaItem?.localConfiguration?.uri.toString())
        }
    }

    @After fun cleanup() {
        compose.runOnIdle { shown.value = false }
        compose.waitForIdle()
        compose.runOnIdle { store.clear() }
        if (::video.isInitialized) video.delete()
    }

    private fun remote(code: Int) {
        instrumentation.sendKeyDownUpSync(code)
        compose.waitForIdle()
    }


    @Test fun naturalEndAutoAdvancesAtTheRememberedWorkSpeed() {
        val prefs = instrumentation.targetContext.getSharedPreferences("playback", 0)
        compose.runOnIdle {
            PlaybackPreferences(instrumentation.targetContext).saveSpeed(model.works.single().id, 1.5f)
            val player = findPlayerView(rootView)!!.player!!
            player.setPlaybackSpeed(1.25f)
            player.seekTo(player.duration - 300)
        }
        compose.waitUntil(10_000) { model.detail.playback.selectedEpisodeIndex == 1 }
        compose.waitUntil(10_000) { model.viewingHistory?.work(model.works.single().id)?.resources?.values?.singleOrNull()?.episode == "第二集" }
        compose.runOnIdle {
            val player = findPlayerView(rootView)!!.player!!
            assertEquals(1.5f, player.playbackParameters.speed)
            prefs.edit().putBoolean("autoNext", false).putBoolean("rememberSpeed", false).apply()
            model.detail.selectEpisode(0)
        }
        compose.waitUntil(10_000) { model.viewingHistory?.work(model.works.single().id)?.resources?.values?.singleOrNull()?.episode == "第一集" }
        compose.runOnIdle {
            val player = findPlayerView(rootView)!!.player!!
            assertEquals(1f, player.playbackParameters.speed)
            player.seekTo(player.duration - 300)
        }
        compose.waitUntil(10_000) {
            var ended = false
            instrumentation.runOnMainSync {
                ended = findPlayerView(rootView)?.player?.playbackState == androidx.media3.common.Player.STATE_ENDED
            }
            ended
        }
        compose.runOnIdle {
            assertEquals(0, model.detail.playback.selectedEpisodeIndex)
            val recent = model.recentPlayback.single()
            assertEquals(0L, recent.positionMillis)
            assertEquals(100, recent.progressPercent)
        }
    }

    private fun firstEpisodePosition(): Long {
        val work = model.works.single()
        val source = work.sources.first { it.site == "🎬测试" }
        return model.viewingHistory?.work(work.id)?.positions?.get(source.resourceId.key)?.get("0")?.get(episodePositionKey("第一集", 0, unique = true)) ?: 0
    }

    @Test fun playbackFailureShowsErrorAndRemoteBackExits() {
        val first = compose.runOnIdle { requireNotNull(model.detail.playback.current) }
        compose.runOnIdle { model.detail.playback.failed(first) }
        compose.waitUntil(5_000) { model.detail.playback.current?.line != first.line }
        compose.runOnIdle {
            val fallback = requireNotNull(model.detail.playback.current)
            assertEquals(first.episode, fallback.episode)
            model.detail.playback.failed(fallback)
        }
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText("无法播放")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("无法播放").assertIsDisplayed()
        compose.onNodeWithText("重试").assertIsDisplayed()
        captureWhenRequested("playback-error")
        remote(KeyEvent.KEYCODE_BACK)
        assertEquals(1, exits)
    }

    @Test fun pauseNavigationSpeedAndLayeredBackUseTheRemote() {
        remote(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("player-play").assertExists()
        compose.onNodeWithTag("player-play").assertContentDescriptionEquals("播放")
        compose.onNodeWithTag("player-previous").assertIsNotEnabled().assertContentDescriptionEquals("上一集")
        compose.onNodeWithText("选集").assertIsDisplayed()
        remote(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithTag("player-episodes").assertIsFocused()
        remote(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("第一集").assertIsFocused()
        remote(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithTag("player-episodes").assertIsFocused()
        remote(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("设置").assertDoesNotExist()
        SystemClock.sleep(5_300)
        compose.onNodeWithTag("player-play").assertExists()
        compose.onNodeWithTag("player-timeline").performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(0.25f)) }
        compose.waitUntil(5_000) {
            val position = firstEpisodePosition()
            position in 29_000L..31_000L
        }
        compose.onNodeWithTag("player-play").assertExists()
        // Native seek completion can restore focus after the saved position updates.
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("player-play") and isFocused()).fetchSemanticsNodes().isNotEmpty()
        }
        captureWhenRequested("transport")
        remote(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithTag("player-next").assertIsFocused()
        captureWhenRequested("focus")
        remote(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithTag("player-speed").assertIsFocused().assertContentDescriptionEquals("倍速 1.0×")
        compose.onNodeWithText("倍速").assertIsDisplayed()
        compose.onNodeWithText("倍速 1.0×").assertDoesNotExist()
        remote(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("播放倍速").assertDoesNotExist()
        listOf("0.5×", "0.75×", "1.0×", "1.25×", "1.5×", "1.75×", "2.0×").forEach { rate ->
            val label = compose.onNodeWithText(rate, useUnmergedTree = true)
            label.assertIsDisplayed()
            val layouts = mutableListOf<TextLayoutResult>()
            label.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            assertFalse("Speed label must fit the compact menu: $rate", layouts.single().hasVisualOverflow)
        }
        compose.onNodeWithText("1.0×").assertIsFocused()
        captureWhenRequested("speed-menu")
        remote(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("1.0×").assertIsFocused()
        remote(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithText("0.75×").assertIsFocused()
        remote(KeyEvent.KEYCODE_DPAD_DOWN)
        remote(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("1.25×").assertIsFocused()
        remote(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("player-speed").assertIsFocused()
        remote(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("1.25×").assertIsSelected()
        remote(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("1.5×").assertIsFocused()
        remote(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("1.75×").assertIsFocused()
        remote(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("2.0×").assertIsFocused()
        remote(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithTag("player-speed").assertIsFocused()
        remote(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithText("1.25×").assertIsFocused()
        remote(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithTag("player-speed").assertIsFocused()
        assertEquals(0, exits)
        remote(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithTag("player-play").assertDoesNotExist()
        assertEquals(0, exits)
        remote(KeyEvent.KEYCODE_BACK)
        assertEquals(1, exits)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun findPlayerView(view: View): PlayerView? {
        if (view is PlayerView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) findPlayerView(view.getChildAt(index))?.let { return it }
        }
        return null
    }
}

internal fun captureWhenRequested(name: String) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val requested = InstrumentationRegistry.getArguments().getString("screenshots")
    if (requested != "true" && name !in requested.orEmpty().split(",")) return
    instrumentation.waitForIdleSync()
    SystemClock.sleep(300)
    val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
    try {
        File(instrumentation.targetContext.filesDir, "player-$name.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    } finally {
        bitmap.recycle()
    }
}
