package art.anjing.tigertv.core

private fun StringBuilder.seg(duration: String, uri: String) {
    appendLine("#EXTINF:$duration,")
    appendLine(uri)
}

internal val iqiyiHlsFixture = buildString {
    appendLine("#EXTM3U")
    appendLine("#EXT-X-VERSION:3")
    appendLine("#EXT-X-TARGETDURATION:5")
    appendLine("#EXT-X-MEDIA-SEQUENCE:0")
    appendLine("#EXT-X-PLAYLIST-TYPE:VOD")
    for (index in 0..230) seg("4.800000", "content-$index.ts")
    appendLine("#EXT-X-DISCONTINUITY")
    for (index in 0..3) seg("4.000000", "known-$index")
    seg("1.566667", "known-4")
    appendLine("#EXT-X-DISCONTINUITY")
    for (index in 236..606) seg("4.800000", "content-$index.ts")
    seg("0.520000", "content-607.ts")
    appendLine("#EXT-X-ENDLIST")
}

internal val encryptedHlsFixture = buildString {
    val key = """#EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0x00000000000000000000000000000000"""
    fun adBlock() {
        appendLine("#EXT-X-DISCONTINUITY")
        appendLine("#EXT-X-KEY:METHOD=NONE")
        for (i in 0..2) seg("5", "ad-$i.ts")
        seg("2.567", "ad-3.ts")
    }
    fun contentBlock(start: Int, count: Int, tailDuration: String) {
        for (i in 0 until count - 1) seg("2", "content-${start + i}.ts")
        seg(tailDuration, "content-${start + count - 1}.ts")
    }
    appendLine("#EXTM3U")
    appendLine("#EXT-X-VERSION:3")
    appendLine("#EXT-X-TARGETDURATION:4")
    appendLine("#EXT-X-PLAYLIST-TYPE:VOD")
    appendLine("#EXT-X-MEDIA-SEQUENCE:0")
    appendLine(key)
    contentBlock(0, 425, "3.32")
    adBlock()
    appendLine("#EXT-X-DISCONTINUITY")
    appendLine(key)
    contentBlock(429, 393, "1.84")
    adBlock()
    appendLine("#EXT-X-DISCONTINUITY")
    appendLine(key)
    contentBlock(826, 627, "0.96")
    adBlock()
    appendLine("#EXT-X-ENDLIST")
}

internal val realHlsFixture = buildString {
    fun adBlock() {
        appendLine("#EXT-X-DISCONTINUITY")
        for (i in 100..107) seg("3", "/video/adjump/time/$i.ts")
        seg("1.76", "/video/adjump/time/108.ts")
        appendLine("#EXT-X-DISCONTINUITY")
    }
    appendLine("#EXTM3U")
    appendLine("#EXT-X-VERSION:3")
    appendLine("#EXT-X-TARGETDURATION:6")
    appendLine("#EXT-X-PLAYLIST-TYPE:VOD")
    appendLine("#EXT-X-MEDIA-SEQUENCE:0")
    for (i in 0..99) seg("3", "content/$i.ts")
    adBlock()
    for (i in 109..809) seg("3", "content/$i.ts")
    adBlock()
    for (i in 819..980) seg("3", "content/$i.ts")
    appendLine("#EXT-X-ENDLIST")
}

internal val crossWorkHlsFixtures = List(4) {
    buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-MEDIA-SEQUENCE:0")
        seg("1", "before.ts")
        appendLine("#EXT-X-DISCONTINUITY")
        for (i in 0..7) seg("3", "/video/adjump/time/$i.ts")
        seg("1.76", "/video/adjump/time/8.ts")
        appendLine("#EXT-X-DISCONTINUITY")
        seg("1", "after.ts")
        appendLine("#EXT-X-ENDLIST")
    }
}
