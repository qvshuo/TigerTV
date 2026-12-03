package art.anjing.tigertv.ui.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import art.anjing.tigertv.core.filterHlsAds

@RunWith(AndroidJUnit4::class)
@OptIn(UnstableApi::class)
class HlsAdDataSourceTest {
    private val uri = Uri.parse("https://example.test/video.m3u8")
    private fun playlist(): String {
        val ad = (0..8).joinToString("") { "#EXTINF:${if (it == 8) "1.76" else "3.0"},\n/video/adjump/time/$it.ts\n" }
        return "#EXTM3U\n#EXTINF:3,\nbefore.ts\n#EXT-X-DISCONTINUITY\n${ad}#EXT-X-DISCONTINUITY\n#EXTINF:3,\nafter.ts\n#EXT-X-ENDLIST\n"
    }
    private class Fake(private val data: ByteArray, private val address: Uri) : DataSource {
        var position = 0
        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun open(dataSpec: DataSpec): Long { position = 0; return data.size.toLong() }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position == data.size) return C.RESULT_END_OF_INPUT
            val count = minOf(length, data.size - position)
            data.copyInto(buffer, offset, position, position + count); position += count
            return count
        }
        override fun getUri(): Uri = address
        override fun close() = Unit
    }
    private fun read(source: DataSource, address: Uri = uri): String {
        source.open(DataSpec(address))
        val out = ByteArrayOutputStream(); val buffer = ByteArray(128)
        while (true) { val count = source.read(buffer, 0, buffer.size); if (count == C.RESULT_END_OF_INPUT) break; out.write(buffer, 0, count) }
        source.close()
        return out.toString("UTF-8")
    }
    @Test fun filtersSameResponseAndBindsTimelineToSession() {
        val old = HlsPlaybackSession(uri)
        val next = HlsPlaybackSession(uri)
        val filtered = read(HlsAdDataSource(Fake(playlist().toByteArray(), uri), old) { text ->
            filterHlsAds(text) { it.startsWith("/video/adjump/time/") }
        })
        assertFalse(filtered.contains("/video/adjump/time/"))
        assertTrue(filtered.contains("before.ts")); assertTrue(filtered.contains("after.ts"))
        assertEquals(28_760L, art.anjing.tigertv.core.effectiveToVideoMs(old.removed, 3_000))
        assertTrue(next.removed.isEmpty())
        val changed = playlist().replace("/video/adjump/time/", "/new-content/")
        val refreshed = read(HlsAdDataSource(Fake(changed.toByteArray(), uri), old) { text ->
            filterHlsAds(text) { it.startsWith("/video/adjump/time/") }
        })
        assertEquals(changed, refreshed)
        assertTrue(old.removed.isEmpty())
    }
    @Test fun switchingFilteringOffKeepsOriginalBytesAndTimeline() {
        val session = HlsPlaybackSession(uri, filterAds = false)
        val input = playlist()
        val source = HlsAdDataSource(Fake(input.toByteArray(), uri), session) { _ ->
            fail("Disabled filtering must not invoke the parser")
            null
        }
        assertEquals(input, read(source))
        assertTrue(session.removed.isEmpty())
    }

    @Test fun unsupportedTagsAndUnmatchedStructuresReturnOriginal() {
        val input = playlist().replace("#EXTM3U", "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"key\"")
        val session = HlsPlaybackSession(uri)
        assertEquals(input, read(HlsAdDataSource(Fake(input.toByteArray(), uri), session)))
        assertTrue(session.removed.isEmpty())
        val other = HlsPlaybackSession(uri)
        assertEquals(playlist(), read(HlsAdDataSource(Fake(playlist().toByteArray(), uri), other)))
        assertTrue(other.removed.isEmpty())
    }
    @Test fun adaptiveVideoVariantsAreFilteredAndIndependentAudioIsPassedThrough() {
        val session = HlsPlaybackSession(uri)
        val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nchild/index.m3u8\n"
        assertEquals(master, read(HlsAdDataSource(Fake(master.toByteArray(), uri), session)))
        val child = Uri.parse("https://example.test/child/index.m3u8")
        assertEquals(mapOf(child to true), session.videoVariants)
        val ad = listOf("4", "4", "4", "4", "1.566667").mapIndexed { index, duration ->
            "#EXTINF:$duration,\nhttp://assets.example:8080/stream/$index.jpeg?sig=$index\n"
        }.joinToString("")
        val input = "#EXTM3U\n#EXTINF:20,\n/videos/before.jpeg\n#EXT-X-DISCONTINUITY\n" +
            ad + "#EXT-X-DISCONTINUITY\n#EXTINF:20,\n/videos/after.jpeg\n#EXT-X-ENDLIST\n"
        val filtered = read(HlsAdDataSource(Fake(input.toByteArray(), child), session), child)
        assertFalse(filtered.contains("/stream/"))
        assertTrue(session.removed.isNotEmpty())
        val changed = master + "#EXT-X-STREAM-INF:BANDWIDTH=2000\nother.m3u8\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=3000,AUDIO=\"audio\"\nexternal.m3u8\n" +
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"audio\",URI=\"audio.m3u8\"\n"
        assertEquals(changed, read(HlsAdDataSource(Fake(changed.toByteArray(), uri), session)))
        val other = Uri.parse("https://example.test/other.m3u8")
        val external = Uri.parse("https://example.test/external.m3u8")
        val parsed = HlsPlaylistParser().parse(uri, changed.byteInputStream()) as HlsMultivariantPlaylist
        fun select(address: Uri) {
            val downstream = parsed.variants.first { it.url == address }.format
                .buildUpon().setId(null).setMetadata(null).build()
            session.selectVideoVariant(parsed, address, downstream)
        }
        assertEquals(mapOf(child to true, other to true, external to false), session.videoVariants)
        val switched = read(HlsAdDataSource(Fake(input.toByteArray(), Uri.parse("http://mirror.example:8088/stream.m3u8")), session), other)
        assertEquals(filtered, switched)
        val videoTimeline = session.removed
        assertTrue(videoTimeline.isNotEmpty())
        for (path in listOf("audio.m3u8", "unknown.m3u8", "external.m3u8")) {
            val address = uri.buildUpon().path(path).build()
            assertEquals(input, read(HlsAdDataSource(Fake(input.toByteArray(), address), session) {
                error("This playlist must bypass the filter")
            }, address))
            assertSame(videoTimeline, session.removed)
        }
        select(other)
        assertSame(videoTimeline, session.removed)
        select(external)
        assertTrue(session.removed.isEmpty())
        assertEquals(filtered, read(HlsAdDataSource(Fake(input.toByteArray(), other), session), other))
        assertTrue(session.removed.isEmpty())
        select(other)
        assertTrue(session.removed.isNotEmpty())
    }

    @Test fun keepsCueMarkersWithoutGamblingEvidence() {
        val session = HlsPlaybackSession(uri)
        assertEquals(playlist(), read(HlsAdDataSource(Fake(playlist().toByteArray(), uri), session)))
        assertTrue(session.removed.isEmpty())

        val tagged = "#EXTM3U\n" + (0..10).joinToString("") { index ->
            when (index) {
                3 -> "#EXT-X-CUE-OUT:8\n#EXTINF:4,\npart3.ts\n"
                4 -> "#EXTINF:4,\npart4.ts\n"
                5 -> "#EXT-X-CUE-IN\n#EXTINF:20,\npart5.ts\n"
                else -> "#EXTINF:20,\npart$index.ts\n"
            }
        } + "#EXT-X-ENDLIST\n"
        assertEquals(tagged, read(HlsAdDataSource(Fake(tagged.toByteArray(), uri), session)))
        assertTrue(session.removed.isEmpty())
    }
}
