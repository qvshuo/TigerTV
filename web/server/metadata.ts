import danmakuSelection from '../../shared/danmaku-selection.json' with { type: 'json' }
import doubanCategories from '../../shared/douban-categories.json' with { type: 'json' }
import networkTimeouts from '../../shared/network-timeouts.json' with { type: 'json' }
import { isIP } from 'node:net'
import { object, parseJson, readBounded, readText } from '../common/http.ts'

import { hotLimit, posterRoute } from '../common/douban.ts'
import { isCatalogSource, sourceRecommendation, type SourceRecommendation } from '../common/source-config.ts'

export const metadataPrefix = '/api/metadata/'
const userAgent = 'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/27.2 Safari/605.1.15'
const categories = new Set(doubanCategories.map(({ collection }) => collection))
const cardFields = ['vod_id', 'vod_name', 'vod_pic', 'vod_year', 'vod_remarks', 'type_name']
const detailFields = [...cardFields, 'vod_content', 'vod_area', 'vod_play_from', 'vod_play_url']
const operations = ['ac', 'wd', 'ids', 'pg', 'pagesize']
type Site = { name: string; api: string; gateway: string; recommendation?: SourceRecommendation }

const trustedHttp = 'http://caiji.dyttzyapi.com/api.php/provide/vod'
const trustedWrappers = new Set([
  'https://pz.v88.qzz.io/?url=https://api.apibdzy.com/api.php/provide/vod',
  'https://pz.v88.qzz.io/?url=https://lovedan.net/api.php/provide/vod',
])

export function loadSources(raw: unknown, subset = '') {
  const sites = new Map<string, Site>()
  const seen = new Set<string>()
  const selected = new Set(subset.split(',').map(key => key.trim()).filter(Boolean))
  for (const [key, value] of Object.entries(object(object(raw).api_site))) {
    const { name, api, ...rest } = object(value)
    if ((selected.size && !selected.has(key)) || !/^[a-z0-9_.-]+$/i.test(key) ||
      typeof name !== 'string' || !isCatalogSource(name) || '_comment' in rest || typeof api !== 'string' || seen.has(api)) continue
    let url: URL | undefined
    try { url = new URL(api) } catch { /* Report rejected configured sources below. */ }
    const trusted = api === trustedHttp || trustedWrappers.has(api)
    if (!trusted && (!url || !/^https:\/\/[^/?#\\:]+(?:[/?]|$)/i.test(api) ||
      url.username || url.password || url.hash || !url.hostname.includes('.') ||
      isIP(url.hostname) || url.searchParams.has('url'))) {
      console.warn(`Unsupported metadata source: ${key}`)
      continue
    }
    const recommendation = sourceRecommendation(rest.recommendation)
    sites.set(key, { name, api, gateway: key, ...(recommendation && { recommendation }) })
    seen.add(api)
  }
  if (!sites.size) throw new Error('No supported metadata sources configured')
  return sites
}

export function parseDanmakuBase(raw = '') {
  const trimmed = raw.trim()
  if (!trimmed) return ''
  let url: URL
  try { url = new URL(trimmed) } catch { throw new Error('Invalid DANMU_API_URL') }
  if ((url.protocol !== 'http:' && url.protocol !== 'https:') ||
    url.username || url.password || url.search || url.hash) {
    throw new Error('Invalid DANMU_API_URL')
  }
  return trimmed.replace(/\/+$/, '')
}

export async function configuredMetadata() {
  const config = Bun.env.TIGERTV_CONFIG || new URL('../../shared/LunaTV-config.json', import.meta.url)
  const sites = loadSources(await Bun.file(config).json(), Bun.env.TIGERTV_SITES)
  return createMetadata(sites, Bun.env.TIGERTV_WEB_ORIGIN, fetch, undefined, Bun.env.DANMU_API_URL)
}

const validNumber = (value: string, max: number) => /^[1-9]\d*$/.test(value) && Number(value) <= max
const pick = (value: Record<string, unknown>, fields: string[]) => Object.fromEntries(fields.map(key => [key, value[key]]))
const badQuery = (search: string) => /;|%(?![0-9a-f]{2})/i.test(search)
const duplicateParam = (params: URLSearchParams) => new Set(params.keys()).size !== params.size
const encoder = new TextEncoder()
const maxDanmakuCacheBytes = 64 * 1024 * 1024

type DanmakuCacheEntry = { raw: Uint8Array<ArrayBuffer>; gzip?: Uint8Array<ArrayBuffer>; expiresAt: number; size: number }

function awaitWithSignal<T>(promise: Promise<T>, signal: AbortSignal): Promise<T> {
  if (signal.aborted) return Promise.reject(signal.reason)
  return new Promise<T>((resolve, reject) => {
    const onAbort = () => reject(signal.reason)
    signal.addEventListener('abort', onAbort, { once: true })
    promise.then(
      value => { signal.removeEventListener('abort', onAbort); resolve(value) },
      error => { signal.removeEventListener('abort', onAbort); reject(error) },
    )
  })
}

export function createMetadata(sites: Map<string, Site>, origin = '', requestUpstream = fetch, timeout?: number, danmakuUrl = '') {
  const danmakuBase = parseDanmakuBase(danmakuUrl)
  let pending = 0
  let danmakuCacheBytes = 0
  const danmakuCache = new Map<string, DanmakuCacheEntry>()
  const danmakuInFlight = new Map<string, Promise<Uint8Array<ArrayBuffer>>>()

  function evictDanmaku(now = Date.now()) {
    for (const [key, entry] of danmakuCache) {
      if (entry.expiresAt <= now || danmakuCacheBytes > maxDanmakuCacheBytes) {
        danmakuCache.delete(key)
        danmakuCacheBytes -= entry.size
      } else if (danmakuCacheBytes <= maxDanmakuCacheBytes) break
    }
  }

  function cacheDanmaku(key: string, entry: DanmakuCacheEntry) {
    if (entry.size > 12 * 1024 * 1024) return
    const previous = danmakuCache.get(key)
    if (previous) {
      danmakuCache.delete(key)
      danmakuCacheBytes -= previous.size
    }
    danmakuCache.set(key, entry)
    danmakuCacheBytes += entry.size
    evictDanmaku()
  }

  function serveDanmaku(key: string, entry: DanmakuCacheEntry, request: Request, headers: Headers) {
    headers.append('Vary', 'Accept-Encoding')
    headers.set('Content-Type', 'application/json; charset=utf-8')
    if (entry.raw.byteLength >= 1024 && request.headers.get('Accept-Encoding')?.toLowerCase().includes('gzip') && typeof Bun !== 'undefined') {
      if (!entry.gzip) {
        entry.gzip = Bun.gzipSync(entry.raw)
        if (danmakuCache.get(key) === entry) {
          entry.size += entry.gzip.byteLength
          danmakuCacheBytes += entry.gzip.byteLength
          evictDanmaku()
        }
      }
      headers.set('Content-Encoding', 'gzip')
      return new Response(entry.gzip as BodyInit, { headers })
    }
    return new Response(entry.raw as BodyInit, { headers })
  }

  return async (request: Request): Promise<Response> => {
    const headers = new Headers({
      'Cache-Control': 'no-store',
      'X-Content-Type-Options': 'nosniff',
      'X-Robots-Tag': 'noindex, nofollow',
    })
    if (origin) {
      headers.set('Vary', 'Origin')
      if (request.headers.get('Origin') === origin) headers.set('Access-Control-Allow-Origin', origin)
    }
    const json = (value: unknown, status = 200) => Response.json(value, { status, headers })
    const fail = (status: number, error: string) => json({ error }, status)
    if (request.method !== 'GET') return fail(405, 'GET required')
    const inbound = new URL(request.url)
    const route = inbound.pathname.slice(metadataPrefix.length)
    if (route === 'config' && !inbound.search) return json({ api_site: Object.fromEntries(sites), defaultDanmaku: Boolean(danmakuBase) })

    const isDanmaku = Boolean(danmakuBase && route.startsWith('danmaku/'))
    const poster = !inbound.search && posterRoute.exec(route)
    const [operation, key, ...rest] = route.split('/')
    if (rest.length && !poster && !isDanmaku) return fail(404, 'Unknown metadata route')
    let target: URL
    let fields: string[] | undefined
    let upstreamTimeout = operation === 'hot' ? networkTimeouts.recommendationRequestMs : networkTimeouts.catalogRequestMs
    let danmakuTtl = 0
    let danmakuTrack = false
    const upstreamHeaders = new Headers({ 'User-Agent': userAgent })
    const site = sites.get(key)
    if (isDanmaku) {
      const danmakuRoute = route.slice('danmaku/'.length)
      const params = inbound.searchParams
      const bangumi = /^api\/v2\/bangumi\/([1-9]\d{0,15})$/.exec(danmakuRoute)
      const comment = /^api\/v2\/comment\/([1-9]\d{0,15})$/.exec(danmakuRoute)
      if (danmakuRoute === 'api/v2/search/anime') {
        const keyword = params.get('keyword')?.trim()
        if (badQuery(inbound.search) || duplicateParam(params) || params.size !== 1 || !keyword || keyword.length > 120) {
          return fail(400, 'Invalid danmaku search')
        }
        target = new URL(danmakuBase + '/api/v2/search/anime')
        target.searchParams.set('keyword', keyword)
        upstreamTimeout = danmakuSelection.searchTimeoutMs
        danmakuTtl = 600_000
      } else if (bangumi) {
        if (inbound.search) return fail(400, 'Invalid danmaku request')
        target = new URL(`${danmakuBase}/api/v2/bangumi/${bangumi[1]}`)
        upstreamTimeout = danmakuSelection.episodesTimeoutMs
        danmakuTtl = 1_800_000
      } else if (comment) {
        if (badQuery(inbound.search) || duplicateParam(params) || params.size !== 2 ||
          params.get('format') !== 'json' || params.get('duration') !== 'true') {
          return fail(400, 'Invalid danmaku comment request')
        }
        target = new URL(`${danmakuBase}/api/v2/comment/${comment[1]}?format=json&duration=true`)
        upstreamTimeout = danmakuSelection.manualTrackTimeoutMs
        danmakuTtl = 21_600_000
        danmakuTrack = true
      } else return fail(404, 'Unknown metadata route')

      const cacheKey = target.href
      const cached = danmakuCache.get(cacheKey)
      if (cached) {
        danmakuCache.delete(cacheKey)
        if (cached.expiresAt > Date.now()) {
          danmakuCache.set(cacheKey, cached)
          return serveDanmaku(cacheKey, cached, request, headers)
        }
        danmakuCacheBytes -= cached.size
      }

      let flight = danmakuInFlight.get(cacheKey)
      if (!flight) {
        if (pending >= 20) return fail(503, 'Metadata busy')
        const ttl = danmakuTtl
        const isTrack = danmakuTrack
        const requestTimeout = timeout ?? upstreamTimeout
        flight = (async () => {
          pending++
          try {
            const response = await requestUpstream(target, {
              headers: upstreamHeaders, redirect: 'error',
              signal: AbortSignal.timeout(requestTimeout),
            })
            const text = await readText(response)
            const parsed = JSON.parse(text)
            if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) throw new Error('Invalid danmaku response')
            const raw = encoder.encode(text)
            const record = parsed as Record<string, unknown>
            const eligible = isTrack
              ? Array.isArray(record.comments) && record.comments.length > 0
              : record.success === true
            if (eligible) {
              cacheDanmaku(cacheKey, { raw, expiresAt: Date.now() + ttl, size: raw.byteLength })
            }
            return raw
          } finally {
            pending--
            danmakuInFlight.delete(cacheKey)
          }
        })()
        flight.catch(() => {})
        danmakuInFlight.set(cacheKey, flight)
      }
      try {
        const raw = await awaitWithSignal(flight, request.signal)
        const entry = danmakuCache.get(cacheKey) ?? { raw, expiresAt: 0, size: 0 }
        return serveDanmaku(cacheKey, entry, request, headers)
      } catch {
        return fail(502, 'Upstream metadata unavailable')
      }
    } else if (poster) {
      target = new URL(`https://${poster[1]}.doubanio.com/view/photo/m_ratio_poster/public/${poster[2]}`)
      upstreamHeaders.set('Referer', 'https://m.douban.com/')
    } else if (operation === 'hot' && categories.has(key)) {
      const start = inbound.searchParams.get('start') ?? '0'
      if (inbound.searchParams.size > (inbound.searchParams.has('start') ? 1 : 0) ||
          !/^(0|[1-9]\d{0,4})$/.test(start)) return fail(400, 'Invalid recommendation offset')
      target = new URL(`https://m.douban.com/rexxar/api/v2/subject_collection/${key}/items?start=${start}&count=${hotLimit}`)
      upstreamHeaders.set('Referer', 'https://m.douban.com/tv/')
    } else if (site && (operation === 'search' || operation === 'detail')) {
      if (badQuery(inbound.search)) return fail(400, 'Invalid query')
      const params = inbound.searchParams
      if (duplicateParam(params)) return fail(400, 'Duplicate parameter')
      target = new URL(site.api)
      const nested = trustedWrappers.has(site.api) ? new URL(target.searchParams.get('url')!) : undefined
      const query = (nested ?? target).searchParams
      for (const flag of operations) query.delete(flag)
      query.set('ac', 'detail')
      if (operation === 'search') {
        const keyword = params.get('q')?.trim()
        const page = params.get('page') ?? '1'
        if (!keyword || keyword.length > 120 || !validNumber(page, 100) ||
          [...params.keys()].some(name => name !== 'q' && name !== 'page')) return fail(400, 'Invalid search')
        query.set('wd', keyword)
        query.set('pg', page)
        query.set('pagesize', '100')
        fields = cardFields
      } else {
        const id = params.get('id') ?? ''
        if (params.size !== 1 || !validNumber(id, 2147483647)) return fail(400, 'Invalid ID')
        query.set('ids', id)
        fields = detailFields
      }
      if (nested) target.searchParams.set('url', nested.href)
    } else return fail(404, 'Unknown metadata route')

    if (pending >= 20) return fail(503, 'Metadata busy')
    pending++
    try {
      const response = await requestUpstream(target, {
        headers: upstreamHeaders, redirect: 'error',
        signal: AbortSignal.any([request.signal, AbortSignal.timeout(timeout ?? upstreamTimeout)]),
      })
      if (poster) {
        if (response.headers.get('Content-Type')?.split(';', 1)[0].toLowerCase() !== 'image/jpeg') {
          void response.body?.cancel().catch(() => {})
          return fail(502, 'Upstream poster unavailable')
        }
        const chunks: BlobPart[] = []
        const image = await readBounded(response, 2 * 1024 * 1024, bytes => { chunks.push(Uint8Array.from(bytes)) },
          () => new Blob(chunks, { type: 'image/jpeg' }))
        headers.set('Cache-Control', 'public, max-age=86400')
        return new Response(image, { headers })
      }
      const text = await readText(response)
      if (fields) {
        const data = object(parseJson(text))
        if (data.code == null) throw new Error('Invalid catalog response')
        const list = Array.isArray(data.list) ? data.list.slice(0, 100)
          .flatMap(row => row && typeof row === 'object' && !Array.isArray(row) ? [pick(object(row), fields)] : []) : []
        return json({ code: data.code, pagecount: data.pagecount, list })
      }
      const { subject_collection_items: rows, total } = object(JSON.parse(text))
      if (!Array.isArray(rows)) throw new Error('Invalid recommendation response')
      return json({ total, subject_collection_items: rows.slice(0, hotLimit).map(value => {
        const row = object(value)
        return { id: row.id, title: row.title, year: row.year, pic: { large: object(row.pic).large }, rating: { value: object(row.rating).value } }
      }) })
    } catch {
      return fail(502, 'Upstream metadata unavailable')
    } finally {
      pending--
    }
  }
}
