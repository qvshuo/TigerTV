import { gunzipSync } from 'node:zlib'
import { expect, test } from 'bun:test'
import { createMetadata, loadSources, metadataPrefix, parseDanmakuBase } from '../player/server/metadata.ts'

const sources = loadSources({ api_site: {
  first: { name: '🎬 Alpha', api: 'https://catalog.test/api?ac=list&keep=1' },
  second: { name: '🎬 Beta', api: 'https://beta.test/api' },
  duplicate: { name: '🎬 Same', api: 'https://beta.test/api' },
  proxy: { name: '🎬 Wrapper', api: 'https://wrapped.test/api?url=x' },
  local: { name: '🎬 Local', api: 'https://127.0.0.1/api' },
  commented: { name: '🎬 Commented', api: 'https://ignored.test', _comment: null },
} })

test('metadata routes keep source order, enforce CORS and project only catalog fields', async () => {
  const paths: URL[] = []
  const handle = createMetadata(sources, 'https://web.test', async (target, init) => {
    const url = new URL(String(target))
    paths.push(url)
    expect(init?.redirect).toBe('error')
    expect(new Headers(init?.headers).get('User-Agent')).toContain('Safari/')
    if (url.hostname === 'm.douban.com') {
      expect(new Headers(init?.headers).get('Referer')).toBe('https://m.douban.com/subject_collection/tv_domestic')
      expect(url.searchParams.get('count')).toBe('50')
      return Response.json({ total: 50, subject_collection_items: [{ title: '片', pic: { large: 'poster', unrelated: true } }] })
    }
    expect(url.hostname).toBe('catalog.test')
    expect(url.searchParams.get('keep')).toBe('1')
    return new Response('{"code":1.0,"pagecount":2,"list":[{"vod_id":9,"vod_name":"片","vod_play_url":"第1集$https://cdn.test/stream.m3u8","ignored":"x"}]}')
  })
  const call = (path: string, options?: RequestInit) =>
    handle(new Request('http://localhost' + metadataPrefix + path, options))
  const config = await call('config', { headers: { Origin: 'https://web.test' } })
  expect(config.headers.get('Access-Control-Allow-Origin')).toBe('https://web.test')
  const catalog = (await config.json()).api_site
  expect(Object.keys(catalog)).toEqual(['first', 'second'])
  expect(catalog.first).toEqual({ name: '🎬 Alpha' })
  expect((await call('config', { headers: { Origin: 'https://other.test' } })).headers.has('Access-Control-Allow-Origin')).toBe(false)
  for (const [route, status] of [
    ['detail/other?id=1', 404], ['search/proxy?q=x', 404], ['search/first?q=x&page=101', 400],
    ['detail/first?id=1&id=2', 400], ['detail/first?id=2147483648', 400], ['search/first?q=%GG', 400],
    ['search/first?q=x&url=https://cdn.test/a.m3u8', 400], ['hot/tv_domestic?url=x', 400], ['hot/tv_domestic?start=1&start=2', 400],
    ['media/first', 404],
  ] as const) expect((await call(route)).status).toBe(status)
  expect((await call('config', { method: 'POST' })).status).toBe(405)
  expect(paths).toHaveLength(0)

  const keyword = new URLSearchParams({ q: '逐玉 +', page: '2' })
  expect(await (await call('search/first?' + keyword)).json()).toEqual({
    code: '1.0', pagecount: '2', list: [{ vod_id: '9', vod_name: '片' }],
  })
  expect(paths[0].searchParams.get('wd')).toBe('逐玉 +')
  expect(paths[0].searchParams.get('pg')).toBe('2')
  const detail = await (await call('detail/first?id=9')).json()
  expect(paths[1].searchParams.get('ids')).toBe('9')
  expect(detail.list[0].vod_play_url).toBe('第1集$https://cdn.test/stream.m3u8')
  expect((await call('hot/tv_domestic?start=36')).status).toBe(400)
  const recommendations = await (await call('hot/tv_domestic')).json()
  expect(paths[2].searchParams.get('start')).toBe('0')
  expect(paths[2].searchParams.get('playable')).toBe('0')
  expect(recommendations.subject_collection_items[0].pic).toEqual({ large: 'poster' })
})

test('metadata enforces response size, deadlines and concurrent upstream limits', async () => {
  const input = () => new Request('http://localhost/api/metadata/detail/first?id=9')
  const oversized = createMetadata(sources, '', async () => new Response(new Uint8Array(10 * 1024 * 1024 + 1)))
  expect((await oversized(input())).status).toBe(502)
  const timeout = createMetadata(sources, '', async (_, init) => {
    await new Promise((_, reject) => init?.signal?.addEventListener('abort', () => reject(init.signal?.reason)))
    return Response.json({})
  }, 10)
  expect((await timeout(input())).status).toBe(502)

  const malformed = createMetadata(sources, '', async () => Response.json({ code: 1, list: {} }))
  expect((await malformed(input())).status).toBe(502)

  const gate = Promise.withResolvers<void>()
  let requests = 0
  const handler = createMetadata(sources, '', async () => {
    requests++
    await gate.promise
    return Response.json({ code: 1, list: [] })
  })
  const background = new Request('http://localhost/api/metadata/search/first?q=测试')
  const parallel = Array.from({ length: 16 }, () => handler(background))
  expect((await handler(background)).status).toBe(503)
  parallel.push(...Array.from({ length: 4 }, () => handler(input())))
  expect((await handler(input())).status).toBe(503)
  expect((await handler(new Request('http://localhost/api/metadata/config'))).status).toBe(200)
  expect(requests).toBe(2)
  gate.resolve()
  expect((await Promise.all(parallel)).every(result => result.ok)).toBe(true)
})

test('serves only public Douban JPEG posters with the required referer', async () => {
  const bytes = Uint8Array.of(0xff, 0xd8, 0xff, 0xd9)
  const calls: string[] = []
  const handle = createMetadata(sources, '', async (url, init) => {
    calls.push(String(url))
    expect(new Headers(init?.headers).get('Referer')).toBe('https://m.douban.com/')
    return new Response(bytes, { headers: { 'Content-Type': 'image/jpeg' } })
  })
  for (const path of ['poster/other/p123.jpg', 'poster/img3/x.m3u8', 'poster/img3/p123.jpg?url=https://example.com']) {
    expect((await handle(new Request('http://localhost' + metadataPrefix + path))).status).toBe(404)
  }
  const response = await handle(new Request('http://localhost' + metadataPrefix + 'poster/img3/p123.jpg'))
  expect(calls).toEqual(['https://img3.doubanio.com/view/photo/m_ratio_poster/public/p123.jpg'])
  expect(response.headers.get('Content-Type')).toBe('image/jpeg')
  expect(new Uint8Array(await response.arrayBuffer())).toEqual(bytes)
})

test('default HTTPS metadata endpoints keep a fixed upstream', async () => {
  const raw = await Bun.file(new URL('../../shared/LunaTV-config.json', import.meta.url)).json()
  const sites = loadSources(raw)
  expect(sites.size).toBe(Object.keys(raw.api_site).length)
  const handle = createMetadata(sites, '', async (target, init) => {
    const url = new URL(String(target))
    expect(url.protocol).toBe('https:')
    expect(init?.redirect).toBe('error')
    expect(url.searchParams.get('wd')).toBe('中文&url=http://127.0.0.1')
    expect(url.searchParams.has('url')).toBe(false)
    expect(url.pathname).toMatch(/^\/(?:api\.php\/)?provide\/vod\/?$/)
    expect([...sites.values()].some(site => new URL(site.api).hostname === url.hostname)).toBe(true)
    return Response.json({ code: 1, list: [] })
  })
  for (const key of sites.keys()) {
    const query = new URLSearchParams({ q: '中文&url=http://127.0.0.1' })
    expect((await handle(new Request(`http://local/api/metadata/search/${key}?${query}`))).status).toBe(200)
    query.set('url', 'http://127.0.0.1')
    expect((await handle(new Request(`http://local/api/metadata/search/${key}?${query}`))).status).toBe(400)
  }
  expect((await handle(new Request('http://local/api/metadata/media/bdzy1.com'))).status).toBe(404)
})

test('danmaku proxy validates DANMU_API_URL, hides upstream URL and allows only read-only routes', async () => {
  for (const invalid of ['not-a-url', 'ftp://danmu.example.com', 'https://u:p@danmu.example.com', 'https://danmu.example.com/?k=1', 'https://danmu.example.com/#x', 'https://danmu.example.com?', 'https://danmu.example.com#']) {
    expect(() => parseDanmakuBase(invalid)).toThrow('Invalid DANMU_API_URL')
  }
  expect(parseDanmakuBase(' https://danmu.example.com/secret-token/ ')).toBe('https://danmu.example.com/secret-token')

  const disabled = createMetadata(sources)
  const disabledConfig = await (await disabled(new Request('http://localhost' + metadataPrefix + 'config'))).json()
  expect(disabledConfig.defaultDanmaku).toBe(false)
  expect((await disabled(new Request('http://localhost' + metadataPrefix + 'danmaku/api/v2/search/anime?keyword=test'))).status).toBe(404)

  const upstream: URL[] = []
  const enabled = createMetadata(sources, '', async (target, init) => {
    const url = new URL(String(target))
    upstream.push(url)
    expect(init?.redirect).toBe('error')
    return Response.json({ success: true })
  }, undefined, 'https://danmu.example.com/secret-token/')

  const configResponse = await enabled(new Request('http://localhost' + metadataPrefix + 'config'))
  const configText = await configResponse.text()
  expect(JSON.parse(configText).defaultDanmaku).toBe(true)
  expect(configText).not.toContain('danmu.example.com')
  expect(configText).not.toContain('secret-token')

  for (const [route, status] of [
    ['danmaku/api/v2/other', 404],
    ['danmaku/api/v2/search/anime?keyword=a&extra=1', 400],
    ['danmaku/api/v2/bangumi/123?x=1', 400],
    ['danmaku/api/v2/comment/456?format=xml&duration=true', 400],
    ['danmaku/api/v2/bangumi/0', 404],
  ] as const) {
    expect((await enabled(new Request('http://localhost' + metadataPrefix + route))).status).toBe(status)
  }
  expect(upstream).toHaveLength(0)

  expect((await enabled(new Request('http://localhost' + metadataPrefix + 'danmaku/api/v2/search/anime?keyword=%E9%80%90%E7%8E%89'))).status).toBe(200)
  expect((await enabled(new Request('http://localhost' + metadataPrefix + 'danmaku/api/v2/bangumi/123'))).status).toBe(200)
  expect((await enabled(new Request('http://localhost' + metadataPrefix + 'danmaku/api/v2/comment/456?format=json&duration=true'))).status).toBe(200)
  expect(upstream.map(url => url.href)).toEqual([
    'https://danmu.example.com/secret-token/api/v2/search/anime?keyword=%E9%80%90%E7%8E%89',
    'https://danmu.example.com/secret-token/api/v2/bangumi/123',
    'https://danmu.example.com/secret-token/api/v2/comment/456?format=json&duration=true',
  ])

  const badUpstream = createMetadata(sources, '', async () => new Response('not-json'), undefined, 'https://danmu.example.com/secret-token/')
  const badRes = await badUpstream(new Request('http://localhost' + metadataPrefix + 'danmaku/api/v2/bangumi/123'))
  expect(badRes.status).toBe(502)
  expect(badRes.headers.get('X-TigerTV-Error')).toBe('service')

  const restrictedUpstream = createMetadata(sources, '', async () => new Response('denied', { status: 429, headers: { 'Retry-After': '3' } }), undefined, 'https://danmu.example.com/secret-token/')
  const restrictedRes = await restrictedUpstream(new Request('http://localhost' + metadataPrefix + 'danmaku/api/v2/bangumi/123'))
  expect(restrictedRes.status).toBe(429)
  expect(restrictedRes.headers.get('Retry-After')).toBe('3')
  expect(restrictedRes.headers.get('X-TigerTV-Error')).toBe('restricted')

  const timeoutUpstream = createMetadata(sources, '', async () => { throw new DOMException('Timed out', 'TimeoutError') }, undefined, 'https://danmu.example.com/secret-token/')
  const timeoutRes = await timeoutUpstream(new Request('http://localhost' + metadataPrefix + 'danmaku/api/v2/bangumi/123'))
  expect(timeoutRes.status).toBe(504)
  expect(timeoutRes.headers.get('X-TigerTV-Error')).toBe('timeout')
})

test('danmaku proxy caches eligible responses, deduplicates and cancels orphaned singleflight requests, and gzips responses', async () => {
  let calls = 0
  let inflightSignal: AbortSignal | undefined
  let releaseUpstream: (() => void) | undefined
  const largePayload = {
    success: true,
    comments: Array.from({ length: 40 }, (_, i) => ({ p: `${i},1,16777215`, m: `comment-${i}` })),
  }
  const handle = createMetadata(sources, '', async (target, init) => {
    calls++
    const href = String(target)
    if (href.endsWith('/api/v2/search/anime?keyword=fail')) return Response.json({ success: false, animes: [] })
    if (href.endsWith('/api/v2/comment/10?format=json&duration=true')) return Response.json({ comments: [] })
    if (href.endsWith('/api/v2/comment/20?format=json&duration=true')) {
      inflightSignal = init?.signal ?? undefined
      await new Promise<void>((resolve, reject) => {
        releaseUpstream = resolve
        inflightSignal?.addEventListener('abort', () => reject(inflightSignal!.reason), { once: true })
      })
      return Response.json(largePayload)
    }
    return Response.json(largePayload)
  }, undefined, 'https://danmu.example.com/')

  expect((await handle(new Request('http://localhost' + metadataPrefix + 'danmaku/api/v2/search/anime?keyword=fail'))).status).toBe(200)
  expect((await handle(new Request('http://localhost' + metadataPrefix + 'danmaku/api/v2/search/anime?keyword=fail'))).status).toBe(200)
  expect(calls).toBe(2)

  expect((await handle(new Request('http://localhost' + metadataPrefix + 'danmaku/api/v2/comment/10?format=json&duration=true'))).status).toBe(200)
  expect((await handle(new Request('http://localhost' + metadataPrefix + 'danmaku/api/v2/comment/10?format=json&duration=true'))).status).toBe(200)
  expect(calls).toBe(4)

  const firstCtrl = new AbortController()
  const secondCtrl = new AbortController()
  const url20 = 'http://localhost' + metadataPrefix + 'danmaku/api/v2/comment/20?format=json&duration=true'
  const r1 = handle(new Request(url20, { signal: firstCtrl.signal }))
  const r2 = handle(new Request(url20, { signal: secondCtrl.signal }))
  expect(calls).toBe(5)
  firstCtrl.abort()
  expect((await r1).status).toBe(502)
  expect(inflightSignal?.aborted).toBe(false)
  releaseUpstream?.()
  const r2Res = await r2
  expect(r2Res.status).toBe(200)
  expect(await r2Res.json()).toEqual(largePayload)

  const cachedGzip = await handle(new Request(url20, { headers: { 'Accept-Encoding': 'gzip' } }))
  expect(calls).toBe(5)
  expect(cachedGzip.headers.get('Content-Encoding')).toBe('gzip')
  const decompressed = JSON.parse(gunzipSync(new Uint8Array(await cachedGzip.arrayBuffer())).toString('utf8'))
  expect(decompressed).toEqual(largePayload)

  expect((await handle(new Request('http://localhost' + metadataPrefix + 'danmaku/api/v2/comment/99?format=json&duration=true', { signal: AbortSignal.abort() }))).status).toBe(502)
  expect(calls).toBe(5)

  const soloCtrl = new AbortController()
  const handleOrphan = createMetadata(sources, '', async (_target, init) => {
    calls++
    inflightSignal = init?.signal ?? undefined
    return await new Promise<Response>((_resolve, reject) => {
      inflightSignal?.addEventListener('abort', () => reject(inflightSignal!.reason), { once: true })
    })
  }, undefined, 'https://danmu.example.com/')
  const orphanRes = handleOrphan(new Request('http://localhost' + metadataPrefix + 'danmaku/api/v2/comment/21?format=json&duration=true', { signal: soloCtrl.signal }))
  expect(calls).toBe(6)
  expect(inflightSignal?.aborted).toBe(false)
  soloCtrl.abort()
  expect((await orphanRes).status).toBe(502)
  expect(inflightSignal?.aborted).toBe(true)
})
