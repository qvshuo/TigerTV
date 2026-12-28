import { spyOn, test } from 'bun:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import Hls from 'hls.js'
import { HttpStatusError, parseJson } from '../common/http.ts'
import { parseConfig, webUrl } from '../player/src/api.ts'
import { integer, parseLines, workId } from '../common/catalog.ts'
import { filterPlaylist, effectiveTime, originalTime, hlsVideoVariants } from '../common/hls.ts'
import { createSourceHealth } from '../player/src/source-health.ts'
import { isValidTsPacket, shouldRemoveInsertedWindow } from '../shelf/server/media.ts'
import { normalizeMediaDir, requireSameWork } from '../shelf/server/storage.ts'
import { playlistLoader, rateAwareAbr } from '../player/src/hls-loader.ts'
import { fragmentLoader } from '../player/src/hls-prefetch.ts'
import { autoMatch, shouldUpgrade } from '../player/src/danmaku/selection.ts'
import { DanmakuClient } from '../player/src/danmaku/client.ts'
import { drawComments, fitsDanmaku } from '../player/src/danmaku/canvas.ts'
import { matchingEpisode, titleCandidates, titleRank } from '../player/src/danmaku/matching.ts'
import { getBookmark, getDanmakuChoice, getPosition, getRecent, getSavedDanmakuEnabled, getSettings, getSpeed, getVolume, recordStarted, saveDanmakuChoice, saveDanmakuEnabled, savePosition, saveSpeed, saveVolume } from '../player/src/storage.ts'

const fixture = name => readFileSync(new URL(`../../docs/fixtures/${name}.sample.json`, import.meta.url), 'utf8')
const json = name => JSON.parse(fixture(name))

test('recent writes in two tabs keep each work', () => {
  const data = new Map()
  const makeTab = () => ({
    get length() { return data.size },
    key: index => [...data.keys()][index] ?? null,
    getItem: key => data.get(key) ?? null,
    setItem: (key, value) => data.set(key, value),
    removeItem: key => data.delete(key),
  })
  const initialStorage = globalThis.localStorage
  const first = makeTab()
  const second = makeTab()
  const source = { site: { name: '来源' }, id: 1 }
  const selection = id => ({ work: { id, display: source, sources: [source] }, source, line: '0', episode: '第1集', index: 0 })
  try {
    globalThis.localStorage = first
    recordStarted(selection('A'), 1)
    globalThis.localStorage = second
    assert.equal(getRecent().length, 1)
    globalThis.localStorage = first
    recordStarted(selection('B'), 2)
    globalThis.localStorage = second
    savePosition(selection('A'), 60, 25)
    globalThis.localStorage = makeTab()
    assert.deepEqual(getRecent().map(record => [record.work.id, record.progress]), [['B', undefined], ['A', 25]])
  } finally {
    globalThis.localStorage = initialStorage
  }
})

test.each([0.5, 1, 2])('%sx HLS uses the same prefetch window and can restart on the stock loader', async rate => {
  const fragments = Array.from({ length: 10 }, (_, sn) => ({
    sn, level: 0, type: 'main', byteRange: [], url: `https://fixtures.example/${sn}.m4s`,
    initSegment: { sn: 'initSegment' },
  }))
  const lifecycle = new AbortController()
  const Loader = fragmentLoader(
    () => ({ levels: [{ details: { live: false, startSN: 0, fragments } }] }),
    Object.assign(new EventTarget(), { playbackRate: rate }), lifecycle.signal,
  )
  let body
  let reads = 0
  const requested = Promise.withResolvers()
  const consumed = Promise.withResolvers()
  const downloads = []
  const transport = spyOn(globalThis, 'fetch').mockImplementation((url, options) => {
    downloads.push(url)
    if (url !== fragments[1].url) return Promise.resolve(new Response(new Uint8Array(1)))
    const stream = new ReadableStream({
      start(controller) {
        body = controller
        options.signal.addEventListener('abort', () => controller.error(new Error('cancelled')), { once: true })
      },
      pull() {
        if (reads++ === 0) requested.resolve()
        else consumed.resolve()
      },
    }, { highWaterMark: 0 })
    return Promise.resolve(new Response(stream, { headers: { 'Content-Length': '32' } }))
  })
  const restarted = Promise.withResolvers()
  const stock = spyOn(Hls.DefaultConfig.loader.prototype, 'load').mockImplementation(function (context) {
    assert.equal(this.stats.loading.start, 0)
    assert.equal(this.stats.loaded, 0)
    if (context.frag.sn === 1) restarted.resolve()
  })
  try {
    const context = frag => ({ frag, url: frag.url, part: null })
    const active = new Loader(Hls.DefaultConfig)
    new Loader(Hls.DefaultConfig).load(context(fragments[0]), {}, {})
    assert.deepEqual(downloads, fragments.slice(1, 6).map(frag => frag.url))
    active.load(context(fragments[1]), {}, {})
    assert.deepEqual(downloads, fragments.slice(1, 7).map(frag => frag.url))
    assert.equal(rateAwareAbr(2).abrBandWidthFactor * 2, rateAwareAbr(1).abrBandWidthFactor)
    assert.equal(rateAwareAbr(2).abrBandWidthUpFactor * 2, rateAwareAbr(1).abrBandWidthUpFactor)
    assert.ok(active.stats.loading.start > 0)
    await requested.promise
    body.enqueue(new Uint8Array(8))
    await consumed.promise
    assert.ok(active.stats.loading.first >= active.stats.loading.start)
    assert.equal(active.stats.loaded, 8)
    assert.equal(active.stats.total, 32)
    body.error(new Error('failed after partial transfer'))
    await restarted.promise
    assert.equal(stock.mock.calls.length, 2)
  } finally {
    lifecycle.abort()
    transport.mockRestore()
    stock.mockRestore()
  }
})

test('MacCMS input, first-arrival identity, preserved parameters and playback groups', () => {
  const valid = parseJson(fixture('api-integers'), new Set(['value'])).valid
  for (const { value, expected } of valid) assert.equal(integer(value), expected)
  const raw = JSON.parse(fixture('api-integers'), (key, value, ctx) =>
    typeof value === 'number' && ctx?.source ? ctx.source : value)
  for (const value of raw.invalid) assert.throws(() => integer(value))
  const ids = json('aggregation').map(row => workId({ site: { name: row.site }, id: row.vod_id, title: row.vod_name, year: row.vod_year }))
  assert.equal(new Set(ids).size, 3)
  assert.equal(ids[2], ids[3])
  const source = json('detail-raw').list[0]
  assert.deepEqual(parseLines(source.vod_play_url, source.vod_play_from).map(line => [line.name, line.episodes.length]), [['线路A', 2], ['线路B', 1]])
  assert.deepEqual(parseLines('$$$第二集$https://example.test/a?q=$1', 'A$$$B'), [
    { id: '1', name: 'B', episodes: [{ name: '第二集', url: 'https://example.test/a?q=$1' }] },
  ])
  const config = parseConfig({ api_site: {
    a: { name: '🎬A' },
    b: { name: '🎬A' },
  } })
  assert.deepEqual(config, [
    { name: '🎬A', gateway: 'a', ambiguousName: true },
    { name: '🎬A', gateway: 'b', ambiguousName: true },
  ])
  assert.equal(webUrl('https://media.example/剧集%2F/第一集.m3u8?token=猫+2'),
    'https://media.example/%E5%89%A7%E9%9B%86%2F/%E7%AC%AC%E4%B8%80%E9%9B%86.m3u8?token=%E7%8C%AB+2')
})

test('Android and Web remove the same interval and preserve the key and relative URLs', () => {
  const { uris, playlist, expected, startMs, endMs } = json('hls-filter')
  const base = 'https://fixtures.example/video.m3u8'
  const result = filterPlaylist(playlist, base)
  assert.deepEqual(result, { text: expected, removed: [{ start: startMs / 1000, end: endMs / 1000 }] })
  assert.ok(Math.abs(originalTime(startMs / 1000, result.removed) - endMs / 1000) < 1e-9)
  assert.ok(Math.abs(effectiveTime(endMs / 1000, result.removed) - startMs / 1000) < 1e-9)
  assert.equal(effectiveTime(startMs / 1000 + 1, result.removed), startMs / 1000)
  for (const input of [
    playlist.replace(uris[2], 'changed.ts'),
    playlist.replaceAll('#EXT-X-DISCONTINUITY\n', ''),
    playlist.replace('MEDIA-SEQUENCE:0', 'MEDIA-SEQUENCE:0\n#EXT-X-MEDIA-SEQUENCE:1'),
    playlist.replace('IV=0x00000000000000000000000000000001', 'KEYFORMAT="drm"'),
    playlist.replace('#EXTINF:5,', '#EXT-X-MAP:URI="init.mp4",BYTERANGE="24"\n#EXTINF:5,'),
    playlist.replace('#EXTINF:5,', '#EXT-X-BYTERANGE:0@0\n#EXTINF:5,'),
  ]) assert.equal(filterPlaylist(input, base), undefined)
})

test('shared adaptive HLS playlists retain initialization maps and original byte offsets', () => {
  const { masters, media } = json('hls-adaptive')
  for (const { playlist, base, variants } of masters)
    assert.deepEqual(Object.fromEntries(hlsVideoVariants(playlist, base)), variants)
  for (const { playlist, removed, contains = [], excludes = [] } of media) {
    const output = filterPlaylist(playlist, 'https://fixtures.example/video.m3u8')
    assert.deepEqual(output?.removed ?? [], removed.map(([start, end]) => ({ start: start / 1000, end: end / 1000 })))
    if (!removed.length) assert.equal(output, undefined)
    for (const text of contains) assert.ok(output.text.includes(text), text)
    for (const text of excludes) assert.ok(!output.text.includes(text), text)
  }
})

test('only a known unfilterable video variant clears the active HLS intervals', () => {
  const { playlist, expected, startMs, endMs } = json('hls-filter')
  const base = "https://unrelated.example/"
  const master = [
    '#EXTM3U',
    '#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="audio",URI="audio.m3u8"',
    '#EXT-X-STREAM-INF:BANDWIDTH=1000',
    'video.m3u8',
    '#EXT-X-STREAM-INF:BANDWIDTH=2000,AUDIO="audio"',
    'external.m3u8',
  ].join('\n')
  const transport = spyOn(Hls.DefaultConfig.loader.prototype, 'load')
    .mockImplementation((ctx, _config, { onSuccess }) => {
      onSuccess({ url: ctx.url, data: ctx.type === 'manifest' ? master : playlist }, {}, ctx, null)
    })
  try {
    const published = []
    const { pLoader: Loader, bind } = playlistLoader(intervals => published.push(intervals))
    function load(type, path) {
      let data
      new Loader(Hls.DefaultConfig).load({ type, url: base + path }, { loadPolicy: Hls.DefaultConfig.manifestLoadPolicy.default }, {
        onSuccess(response) { data = response.data },
      })
      return data
    }
    assert.equal(load('manifest', 'master.m3u8'), master)
    assert.equal(load('level', 'video.m3u8'), expected)
    assert.equal(load('audioTrack', 'audio.m3u8'), playlist)
    assert.equal(load('level', 'unknown.m3u8'), playlist)
    const intervals = [{ start: startMs / 1000, end: endMs / 1000 }]
    assert.deepEqual(published, [[], intervals])
    assert.equal(load('level', 'external.m3u8'), playlist)
    assert.deepEqual(published, [[], intervals])
    let switched
    const engine = {
      levels: ['video.m3u8', 'external.m3u8', 'unknown.m3u8'].map(path => ({ uri: base + path })),
      on(event, listener) { assert.equal(event, Hls.Events.LEVEL_SWITCHED); switched = listener },
      off() {},
    }
    const unbind = bind(engine)
    for (const level of [0, 2, 1]) switched(Hls.Events.LEVEL_SWITCHED, { level })
    assert.deepEqual(published, [[], intervals, intervals, []])
    assert.equal(load('level', 'video.m3u8'), expected)
    assert.deepEqual(published.at(-1), [])
    switched(Hls.Events.LEVEL_SWITCHED, { level: 0 })
    assert.deepEqual(published.at(-1), intervals)
    unbind()
  } finally {
    transport.mockRestore()
  }
})

test('match season, date and parts, and upgrade only a compatible cut', () => {
  const fixture = json('danmaku-matching')
  for (const { query, candidate, year, rank } of fixture.titleCases) {
    assert.equal(titleRank(query, candidate, year) ?? null, rank)
  }
  for (const { label, id } of fixture.episodeCases) {
    assert.equal(matchingEpisode(fixture.episodes, label)?.id ?? null, id)
  }
  assert.equal(shouldUpgrade({ comments: [{mode: 1}], duration: 1600 }, { comments: [{mode: 1}, {mode: 1}], duration: 1608 }), true)
  assert.equal(shouldUpgrade({ comments: [{mode: 1}], duration: 1600 }, { comments: [{mode: 1}, {mode: 1}], duration: 1620 }), false)
  for (const { label, episodes, id, workSeason } of fixture.localEpisodeCases) {
    assert.equal(matchingEpisode(episodes, label, workSeason)?.id ?? null, id, label)
  }
  for (const { query, titles, ids } of fixture.titleCandidateCases) {
    const candidates = titles.map((title, index) => ({ id: index + 1, title, source: 'test' }))
    assert.deepEqual(titleCandidates(query, candidates, '').map(match => match.item.id), ids, query)
  }
})

test('work-wide speed, volume settings, separate episode progress and recent deduplication', () => {
  const store = new Map()
  const savedLocalStorage = globalThis.localStorage
  globalThis.localStorage = { getItem: key => store.get(key), setItem: (key, value) => store.set(key, value) }
  try {
  assert.equal(getSettings().autoNext, true)
  const first = { site: { name: '360', api: '' }, id: 10 }
  const second = { site: { name: '暴风', api: '' }, id: 22 }
  const work = { id: '逐玉', display: first, sources: [first, second] }
  const episode = { work, source: first, line: '0', episode: '第1集', index: 0 }
  const other = { ...episode, source: second, line: '1' }
  const next = { ...episode, episode: '第2集', index: 1 }
  recordStarted(episode, 1)
  recordStarted({ ...episode, work: { ...work, id: '其他作品' } }, 2)
  recordStarted({ ...other, work: { ...work, display: second } }, 3)
  assert.equal(getRecent()[0].work.display.id, first.id)
  assert.equal(getRecent()[0].source.id, second.id)
  assert.equal(getBookmark(work.id, first).episode, episode.episode)
  assert.deepEqual(getRecent().map(r => [r.work.id, r.at]), [[work.id, 3], ['其他作品', 2]])
  saveSpeed(episode.work.id, 1.5, true)
  assert.equal(getSpeed(other.work.id, true), 1.5)
  assert.equal(getSpeed(other.work.id, false), 1)
  saveSpeed(work.id, 2, false)
  assert.equal(getSpeed(work.id, true), 1.5)
  savePosition(episode, 15.23)
  savePosition(next, 4)
  savePosition(other, 2)
  assert.deepEqual([getPosition(episode), getPosition(next), getPosition(other)], [15.23, 4, 2])
  savePosition(other, 3, 25)
  savePosition(episode, 16)
  assert.equal(getRecent()[0].progress, 25)
  savePosition(other, 4)
  assert.equal(getPosition(other), 4)
  assert.equal(Object.hasOwn(getRecent()[0], 'progress'), false)
  saveVolume(0.42, true, true)
  assert.deepEqual(getVolume(true), { volume: 0.42, muted: true })
  assert.deepEqual(getVolume(false), { volume: 1, muted: false })
  } finally {
    globalThis.localStorage = savedLocalStorage
  }
})

test('unverified playlist signals never remove a segment', () => {
  for (const { name, playlist } of json('hls-smart')) assert.equal(filterPlaylist(playlist), undefined, name)
})

test('shared strategies match independently of playlist origin', () => {
  for (const { name, base, playlist, removed, contains = [] } of json('hls-strategies')) {
    const mirror = new URL(base)
    mirror.protocol = 'http:'
    mirror.host = 'mirror.test:8800'
    for (const url of [base, mirror.href]) {
      const result = filterPlaylist(playlist, url)
      assert.deepEqual(result?.removed ?? [], removed.map(([start, end]) => ({ start: start / 1000, end: end / 1000 })), name)
      if (result) {
        assert.ok(Math.abs(originalTime(removed[0][0] / 1000, result.removed) - removed[0][1] / 1000) < 1e-9, name)
        for (const text of contains) assert.ok(result.text.includes(text), name)
      }
    }
  }
})

test('conservative work identities are stable across sources', () => {
  const identities = new Map()
  for (const row of json('work-identity')) {
    const id = workId({site:{name:row.site}, id:row.vod_id, title:row.vod_name, year:row.vod_year})
    if (identities.has(row.expected)) assert.equal(id, identities.get(row.expected))
    identities.set(row.expected, id)
  }
  assert.equal(new Set(identities.values()).size, identities.size)
})


test('reopening a remembered episode reuses a parsed track scoped to its API address', async () => {
  const originalFetch = globalThis.fetch
  const requested = []
  globalThis.fetch = async url => {
    requested.push(new URL(url).pathname)
    return Response.json({ videoDuration: 100, comments: [{ p: '4,1,16777215', m: 'fixture' }] })
  }
  try {
    const signal = new AbortController().signal
    const memory = { episode: { title: 7, id: 9 } }
    const tracks = []
    for (const address of ['https://fixture.test/a', 'https://fixture.test/a', 'https://fixture.test/b']) {
      const client = new DanmakuClient(address, signal)
      await autoMatch(client, '作品', '', '第1集', memory, track => tracks.push(track), signal)
    }
    assert.deepEqual(requested, ['/a/api/v2/comment/9', '/b/api/v2/comment/9'])
    assert.equal(tracks.length, 3)
    assert.equal(tracks[0], tracks[1])
    assert.notEqual(tracks[1], tracks[2])
  } finally {
    globalThis.fetch = originalFetch
  }
})

test('automatic danmaku uses a same-date fallback while the preferred track is pending', async () => {
  const preferred = Promise.withResolvers()
  const fallbackStarted = Promise.withResolvers()
  const received = []
  const requested = []
  const fallback = { duration: 60, comments: [{ mode: 1, time: 1, text: '备用', color: 0xffffff }] }
  const signal = AbortSignal.timeout(1000)
  const client = {
    cachedSearch: () => undefined,
    cachedEpisodes: () => undefined,
    cachedTrack: async () => undefined,
    search: async () => [
      { id: 1, title: '日期综艺', source: 'imgo' },
      { id: 2, title: '日期综艺', source: 'migu' },
      { id: 3, title: '日期综艺', source: '360' },
    ],
    episodes: async id => id === 2 ? [] : [{
      id, title: '第6期上：节目标题 2026-11-19期', number: '11', seasonId: '',
    }],
    track: id => {
      requested.push(id)
      if (id === 1) return preferred.promise
      fallbackStarted.resolve()
      return Promise.resolve(fallback)
    },
  }
  const matching = autoMatch(client, '日期综艺', '2026', '第20261119期上', {}, track => received.push(track), signal)
  await fallbackStarted.promise
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.deepEqual(requested, [1, 3])
  assert.deepEqual(received, [fallback])
  preferred.reject(new DOMException('首选超时', 'TimeoutError'))
  await matching
  assert.deepEqual(received, [fallback])
})

test('a restricted candidate does not discard a parallel episode match', async () => {
  const track = { duration: 60, comments: [{ mode: 1, time: 1, text: '正常', color: 0xffffff }] }
  const client = {
    cachedSearch: () => [{ id: 1, title: '作品', source: 'iqiyi' }, { id: 2, title: '作品', source: 'youku' }],
    cachedEpisodes: () => undefined,
    cachedTrack: async () => undefined,
    episodes: async id => {
      if (id === 1) throw new HttpStatusError(403)
      return [{ id, title: '第1集', number: '1' }]
    },
    track: async () => track,
  }
  const received = []
  await autoMatch(client, '作品', '', '第1集', {}, value => received.push(value), AbortSignal.timeout(1000))
  assert.deepEqual(received, [track])
})

test('duplicate episode labels, separate positions and hashed danmaku server keys', () => {
  const store = new Map()
  const savedLocalStorage = globalThis.localStorage
  globalThis.localStorage = {
    get length() { return store.size },
    key: index => [...store.keys()][index] ?? null,
    getItem: key => store.get(key) ?? null,
    setItem: (key, value) => store.set(key, value),
    removeItem: key => store.delete(key),
  }
  try {
  const source = { id: 1, site: { name: 'same site' } }
  const selection = { work: { id: 'duplicate-test' }, source, line: 'first', episode: 'Episode', index: 0 }
  const anotherIndex = { ...selection, index: 1 }
  const anotherSource = { ...selection, source: { ...source, id: 2 } }
  const otherLine = { ...selection, line: 'second' }
  savePosition(selection, 10)
  savePosition(anotherIndex, 20)
  savePosition(anotherSource, 30)
  savePosition(otherLine, 40)
  assert.deepEqual([selection, anotherIndex, anotherSource, otherLine].map(getPosition), [10, 20, 30, 40])

  assert.equal(getSavedDanmakuEnabled(selection), undefined)
  saveDanmakuEnabled(selection, false)
  assert.equal(getSavedDanmakuEnabled(selection), false)
  assert.equal(getSavedDanmakuEnabled(anotherIndex), undefined)
  saveDanmakuChoice(selection, 'https://danmu.example.com/secret-token', { title: 42, id: 99 })
  assert.equal(getDanmakuChoice(selection, 'https://danmu.example.com/secret-token').title, 42)
  for (const key of store.keys()) {
    assert.equal(key.includes('secret-token'), false)
    assert.equal(key.includes('danmu.example.com'), false)
  }
  } finally {
    globalThis.localStorage = savedLocalStorage
  }
})

test('lane collision checks entry and catch-up, and a seek redraws the active window', () => {
  for (const sample of json('danmaku-collision')) {
    assert.equal(fitsDanmaku(sample.width, sample.previous, sample.incoming, sample.elapsedMs / 1000, sample.gap), sample.fits)
  }
  const savedDpr = globalThis.devicePixelRatio
  globalThis.devicePixelRatio = 1
  try {
    const painted = []
    let baseline
    const context = {
      setTransform() {}, clearRect() { painted.length = 0 },
      measureText() { return { width: 30 } }, strokeText() {},
      fillText(text, x, y) { painted.push(text); baseline = { x, y } },
    }
    const canvas = { clientWidth: 500, clientHeight: 72, width: 0, height: 0, getContext: () => context }
    const track = { comments: [
      { time: 7, mode: 1, text: '滚动', color: 0xffffff },
      { time: 7.1, mode: 5, text: '固定', color: 0xffffff },
      { time: 40, mode: 1, text: '空窗后', color: 0xffffff },
    ] }
    const fontSize = 13.32
    assert.equal(drawComments(canvas, track, 16, fontSize), 40)
    assert.equal(drawComments(canvas, track, 14.9, fontSize, true), 0)
    assert.deepEqual(painted, ['滚动'])
    canvas.clientWidth = 300
    canvas.clientHeight = 144
    assert.equal(drawComments(canvas, track, 14.9, fontSize), 0)
    assert.equal(context.font, `400 ${fontSize}px system-ui, sans-serif`)
    assert.deepEqual(painted, ['滚动'])
    const firstRow = baseline.y
    assert.equal(drawComments(canvas, undefined, 14.9, fontSize, false, '正在加载弹幕…'), Infinity)
    assert.deepEqual(painted, ['正在加载弹幕…'])
    assert.deepEqual(baseline, { x: 135, y: firstRow })
  } finally {
    if (savedDpr === undefined) delete globalThis.devicePixelRatio
    else globalThis.devicePixelRatio = savedDpr
  }
})

test('source health cools down repeated failures and recovers on success', () => {
  let now = 1000
  const health = createSourceHealth(() => now)
  const ordered = () => health.orderCandidates(['a', 'b', 'good'], id => id)
  health.recordFailure('a')
  health.recordFailure('b')
  assert.deepEqual(ordered(), ['good', 'a', 'b'])
  health.recordFailure('a')
  assert.deepEqual(ordered(), ['good', 'b', 'a'])
  health.recordSuccess('a')
  assert.deepEqual(ordered(), ['a', 'good', 'b'])
  now += 1_000_000
  assert.deepEqual(ordered(), ['a', 'b', 'good'])
})

test('shelf validates TS sync bytes, stream-signature ad windows, and mediaDir paths', () => {
  const valid = new Uint8Array(376)
  valid[0] = 0x47
  valid[188] = 0x47
  assert.equal(isValidTsPacket(valid), true)
  const html = new TextEncoder().encode('<html>error</html>'.padEnd(200, ' '))
  assert.equal(isValidTsPacket(html), false)
  const brokenSecond = new Uint8Array(376)
  brokenSecond[0] = 0x47
  brokenSecond[188] = 0x00
  assert.equal(isValidTsPacket(brokenSecond), false)

  const mainSig = 'h264|1920x1080|yuv420p|25/1|aac|48000|2'
  const adSameRes = 'h264|1920x1080|yuv420p|30/1|aac|44100|2'
  assert.equal(shouldRemoveInsertedWindow(mainSig, mainSig, adSameRes), true)
  assert.equal(shouldRemoveInsertedWindow(mainSig, mainSig, mainSig), false)
  assert.equal(shouldRemoveInsertedWindow(mainSig, adSameRes, adSameRes), false)

  assert.equal(normalizeMediaDir(''), '/media')
  assert.equal(normalizeMediaDir('/mnt/media/'), '/mnt/media')
  assert.equal(normalizeMediaDir('relative/path'), undefined)
  assert.equal(normalizeMediaDir('/media/../etc'), undefined)
  for (const path of ['/', '//tmp/video', '/data', '/dev/shm', '/media/.shelf']) {
    assert.equal(normalizeMediaDir(path), undefined)
  }
})

test('Shelf 拒绝来源复用无年份作品的编号', () => {
  const work = { title: 'Ａ 剧', year: '', site: 'site', vod: 1 }
  requireSameWork(work, { title: 'a剧', year: '' })
  assert.throws(() => requireSameWork(work, { title: '另一部剧', year: '' }), /work changed/)
})
