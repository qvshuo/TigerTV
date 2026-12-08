import danmakuSelection from '../../shared/danmaku-selection.json' with { type: 'json' }
import doubanCategories from '../../shared/douban-categories.json' with { type: 'json' }
import networkTimeouts from '../../shared/network-timeouts.json' with { type: 'json' }
import productDefaults from '../../shared/product-defaults.json' with { type: 'json' }
import { isIP } from 'node:net'
import { gzip } from 'node:zlib'
import { promisify } from 'node:util'
import { HttpStatusError, object, parseJson, readBytes, readText } from '../common/http.ts'
import { createInFlightDeduper } from '../common/in-flight.ts'

const gzipAsync = promisify(gzip)
const decoder = new TextDecoder()

import { hotLimit, posterRoute } from '../common/douban.ts'
import { isCatalogSource, sourceRecommendation, type SourceRecommendation } from '../common/source-config.ts'

export const metadataPrefix = '/api/metadata/'
const userAgent = networkTimeouts.userAgent
const categories = new Set(doubanCategories.map(({ collection }) => collection))
const cardFields = ['vod_id', 'vod_name', 'vod_pic', 'vod_year', 'vod_remarks', 'type_name']
const detailFields = [...cardFields, 'vod_content', 'vod_area', 'vod_play_from', 'vod_play_url']
const operations = ['ac', 'wd', 'ids', 'pg', 'pagesize']
type Site = { name: string; api: string; recommendation?: SourceRecommendation }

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
    sites.set(key, { name, api, ...(recommendation && { recommendation }) })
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
    url.username || url.password || url.search || url.hash || /[?#]/.test(trimmed)) {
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
const maxDanmakuCacheBytes = 64 * 1024 * 1024
const maxPosterCacheBytes = 16 * 1024 * 1024
const hotCacheTtlMs = 5 * 60_000
const posterCacheTtlMs = 30 * 60_000

class DanmakuServiceError extends Error {
  constructor(message: string) {
    super(message)
    this.name = 'DanmakuServiceError'
  }
}

function classifyDanmakuUpstream(error: unknown) {
  if (error instanceof HttpStatusError) {
    if (error.status === 401 || error.status === 403 || error.status === 429) {
      return { status: error.status, kind: 'restricted', message: 'Danmaku upstream restricted', reason: `HTTP ${error.status}`, retryable: false }
    }
    if (error.status === 408 || error.status === 504) {
      return { status: 504, kind: 'timeout', message: 'Danmaku upstream timeout', reason: `HTTP ${error.status}`, retryable: true }
    }
    return { status: 502, kind: 'service', message: 'Danmaku upstream error', reason: `HTTP ${error.status}`, retryable: error.status >= 500 }
  }
  if (error instanceof DOMException && (error.name === 'TimeoutError' || error.name === 'AbortError')) {
    return { status: 504, kind: 'timeout', message: 'Danmaku upstream timeout', reason: error.name, retryable: true }
  }
  if (error instanceof SyntaxError || (error instanceof Error && (error.name === 'DanmakuServiceError' || error.message === '响应过大' || error.message === '响应为空'))) {
    return { status: 502, kind: 'service', message: 'Danmaku upstream error', reason: error instanceof Error ? error.name : 'SyntaxError', retryable: false }
  }
  return { status: 502, kind: 'unreachable', message: 'Upstream metadata unavailable', reason: error instanceof Error ? error.name : 'Error', retryable: true }
}

type DanmakuCacheEntry = {
  raw: Uint8Array<ArrayBuffer>
  gzip?: Uint8Array<ArrayBuffer>
  gzipPromise?: Promise<Uint8Array<ArrayBuffer>>
  expiresAt: number
  size: number
}
type BytesCacheEntry = { raw: Uint8Array<ArrayBuffer>; expiresAt: number; size: number }

export function createMetadata(sites: Map<string, Site>, origin = '', requestUpstream = fetch, timeout?: number, danmakuUrl = '') {
  const danmakuBase = parseDanmakuBase(danmakuUrl)
  const catalog = Object.fromEntries([...sites].map(([key, { name, recommendation }]) => [key, { name, recommendation }]))
  const upstreamLimit = 20
  const backgroundLimit = 16
  let pending = 0
  let danmakuCacheBytes = 0
  const danmakuCache = new Map<string, DanmakuCacheEntry>()
  const danmakuFlights = createInFlightDeduper<Uint8Array<ArrayBuffer>>()
  const hotCache = new Map<string, { body: string; expiresAt: number }>()
  let posterCacheBytes = 0
  const posterCache = new Map<string, BytesCacheEntry>()

  function evictDanmaku(now = Date.now()) {
    for (const [key, entry] of danmakuCache) {
      if (entry.expiresAt <= now || danmakuCacheBytes > maxDanmakuCacheBytes) {
        danmakuCache.delete(key)
        danmakuCacheBytes -= entry.size
      } else if (danmakuCacheBytes <= maxDanmakuCacheBytes) break
    }
  }

  function cacheDanmaku(key: string, entry: DanmakuCacheEntry) {
    const previous = danmakuCache.get(key)
    if (previous) {
      danmakuCache.delete(key)
      danmakuCacheBytes -= previous.size
    }
    danmakuCache.set(key, entry)
    danmakuCacheBytes += entry.size
    evictDanmaku()
  }

  async function serveDanmaku(key: string, entry: DanmakuCacheEntry, request: Request, headers: Headers) {
    headers.append('Vary', 'Accept-Encoding')
    headers.set('Content-Type', 'application/json; charset=utf-8')
    if (entry.raw.byteLength >= 1024 && request.headers.get('Accept-Encoding')?.toLowerCase().includes('gzip')) {
      if (!entry.gzip) {
        entry.gzipPromise ??= gzipAsync(entry.raw).then(buf => {
          const compressed = new Uint8Array(buf)
          entry.gzip = compressed
          if (danmakuCache.get(key) === entry) {
            entry.size += compressed.byteLength
            danmakuCacheBytes += compressed.byteLength
            evictDanmaku()
          }
          return compressed
        }).finally(() => {
          entry.gzipPromise = undefined
        })
        await entry.gzipPromise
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
      if (request.headers.get('Origin') === origin) {
        headers.set('Access-Control-Allow-Origin', origin)
        headers.set('Access-Control-Expose-Headers', 'X-TigerTV-Error, X-TigerTV-Retryable')
      }
    }
    const json = (value: unknown, status = 200) => Response.json(value, { status, headers })
    const fail = (status: number, error: string) => json({ error }, status)
    if (request.method !== 'GET') return fail(405, 'GET required')
    const inbound = new URL(request.url)
    const route = inbound.pathname.slice(metadataPrefix.length)
    if (route === 'config' && !inbound.search) return json({ api_site: catalog, defaultDanmaku: Boolean(danmakuBase) })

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
        danmakuTtl = danmakuSelection.directoryTtlMs
      } else if (bangumi) {
        if (inbound.search) return fail(400, 'Invalid danmaku request')
        target = new URL(`${danmakuBase}/api/v2/bangumi/${bangumi[1]}`)
        upstreamTimeout = danmakuSelection.episodesTimeoutMs
        danmakuTtl = danmakuSelection.directoryTtlMs
      } else if (comment) {
        if (badQuery(inbound.search) || duplicateParam(params) || params.size !== 2 ||
          params.get('format') !== 'json' || params.get('duration') !== 'true') {
          return fail(400, 'Invalid danmaku comment request')
        }
        target = new URL(`${danmakuBase}/api/v2/comment/${comment[1]}?format=json&duration=true`)
        upstreamTimeout = danmakuSelection.manualTrackTimeoutMs
        danmakuTtl = danmakuSelection.trackTtlMs
        danmakuTrack = true
      } else return fail(404, 'Unknown metadata route')

      const cacheKey = target.href
      const bypassCache = danmakuRoute === 'api/v2/search/anime' &&
        request.headers.get('Cache-Control')?.includes('no-cache') === true
      const cached = bypassCache ? undefined : danmakuCache.get(cacheKey)
      if (cached) {
        danmakuCache.delete(cacheKey)
        if (cached.expiresAt > Date.now()) {
          danmakuCache.set(cacheKey, cached)
          return serveDanmaku(cacheKey, cached, request, headers)
        }
        danmakuCacheBytes -= cached.size
      }

      if (request.signal.aborted) return fail(502, 'Upstream metadata unavailable')
      let flight = bypassCache ? undefined : danmakuFlights.join(cacheKey, request.signal)
      if (!flight) {
        if (pending >= upstreamLimit) return fail(503, 'Metadata busy')
        const ttl = danmakuTtl
        const isTrack = danmakuTrack
        const requestTimeout = timeout ?? upstreamTimeout
        const work = async (sharedSignal: AbortSignal) => {
          pending++
          try {
            const response = await requestUpstream(target, {
              headers: upstreamHeaders, redirect: 'error',
              signal: AbortSignal.any([sharedSignal, AbortSignal.timeout(requestTimeout)]),
            })
            const raw = await readBytes(response, productDefaults.maxResponseBytes)
            const parsed = JSON.parse(decoder.decode(raw))
            if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) throw new DanmakuServiceError('Invalid danmaku response')
            const record = parsed as Record<string, unknown>
            const eligible = isTrack
              ? Array.isArray(record.comments) && record.comments.length > 0
              : record.success === true && (
                danmakuRoute === 'api/v2/search/anime'
                  ? Array.isArray(record.animes) && record.animes.length > 0
                  : Boolean(record.bangumi && typeof record.bangumi === 'object' && !Array.isArray(record.bangumi) &&
                    Array.isArray((record.bangumi as Record<string, unknown>).episodes) &&
                    ((record.bangumi as Record<string, unknown>).episodes as unknown[]).length > 0)
              )
            if (eligible) {
              cacheDanmaku(cacheKey, { raw, expiresAt: Date.now() + ttl, size: raw.byteLength })
            }
            return raw
          } finally {
            pending--
          }
        }
        flight = bypassCache
          ? work(request.signal)
          : danmakuFlights.dedupe(cacheKey, request.signal, work)
      }
      try {
        const raw = await flight
        const entry = danmakuCache.get(cacheKey) ?? { raw, expiresAt: 0, size: 0 }
        return serveDanmaku(cacheKey, entry, request, headers)
      } catch (error) {
        if (request.signal.aborted) return fail(502, 'Upstream metadata unavailable')
        const classified = classifyDanmakuUpstream(error)
        console.warn('[metadata:danmaku]', danmakuRoute, classified.reason)
        headers.set('X-TigerTV-Error', classified.kind)
        if (classified.retryable) headers.set('X-TigerTV-Retryable', '1')
        return fail(classified.status, classified.message)
      }
    } else if (poster) {
      target = new URL(`https://${poster[1]}.doubanio.com/view/photo/m_ratio_poster/public/${poster[2]}`)
      upstreamHeaders.set('Referer', 'https://m.douban.com/')
      const cachedPoster = posterCache.get(target.href)
      if (cachedPoster) {
        posterCache.delete(target.href)
        if (cachedPoster.expiresAt > Date.now()) {
          posterCache.set(target.href, cachedPoster)
          headers.set('Content-Type', 'image/jpeg')
          headers.set('Cache-Control', 'public, max-age=86400')
          return new Response(cachedPoster.raw as BodyInit, { headers })
        }
        posterCacheBytes -= cachedPoster.size
      }
    } else if (operation === 'hot' && categories.has(key)) {
      const start = inbound.searchParams.get('start') ?? '0'
      if (inbound.searchParams.size > (inbound.searchParams.has('start') ? 1 : 0) ||
          !/^(0|[1-9]\d{0,4})$/.test(start)) return fail(400, 'Invalid recommendation offset')
      target = new URL(`https://m.douban.com/rexxar/api/v2/subject_collection/${key}/items?start=${start}&count=${hotLimit}`)
      upstreamHeaders.set('Referer', 'https://m.douban.com/tv/')
      const cachedHot = hotCache.get(target.href)
      if (cachedHot) {
        hotCache.delete(target.href)
        if (cachedHot.expiresAt > Date.now()) {
          hotCache.set(target.href, cachedHot)
          headers.set('Content-Type', 'application/json; charset=utf-8')
          return new Response(cachedHot.body, { headers })
        }
      }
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
        if (!keyword || keyword.length > 120 || !validNumber(page, productDefaults.searchMaxPages) ||
          [...params.keys()].some(name => name !== 'q' && name !== 'page')) return fail(400, 'Invalid search')
        query.set('wd', keyword)
        query.set('pg', page)
        query.set('pagesize', String(productDefaults.searchPageSize))
        fields = cardFields
      } else {
        const id = params.get('id') ?? ''
        if (params.size !== 1 || !validNumber(id, 2147483647)) return fail(400, 'Invalid ID')
        query.set('ids', id)
        fields = detailFields
      }
      if (nested) target.searchParams.set('url', nested.href)
    } else return fail(404, 'Unknown metadata route')

    if (pending >= (operation === 'detail' ? upstreamLimit : backgroundLimit)) return fail(503, 'Metadata busy')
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
        const image = await readBytes(response, 2 * 1024 * 1024)
        const previous = posterCache.get(target.href)
        if (previous) {
          posterCache.delete(target.href)
          posterCacheBytes -= previous.size
        }
        posterCache.set(target.href, { raw: image, expiresAt: Date.now() + posterCacheTtlMs, size: image.byteLength })
        posterCacheBytes += image.byteLength
        const now = Date.now()
        for (const [k, v] of posterCache) {
          if (v.expiresAt <= now || posterCacheBytes > maxPosterCacheBytes || posterCache.size > 128) {
            posterCache.delete(k)
            posterCacheBytes -= v.size
          } else if (posterCacheBytes <= maxPosterCacheBytes && posterCache.size <= 128) break
        }
        headers.set('Content-Type', 'image/jpeg')
        headers.set('Cache-Control', 'public, max-age=86400')
        return new Response(image as BodyInit, { headers })
      }
      const text = await readText(response)
      if (fields) {
        const data = object(parseJson(text))
        if (data.code == null) throw new Error('Invalid catalog response')
        const rows = data.list ?? []
        if (!Array.isArray(rows) || rows.some(row => !row || typeof row !== 'object' || Array.isArray(row))) {
          throw new Error('Invalid catalog list')
        }
        const list = rows.map(row => pick(object(row), fields!))
        return json(operation === 'search' ? { code: data.code, pagecount: data.pagecount, list } : { code: data.code, list })
      }
      const { subject_collection_items: rows, total } = object(JSON.parse(text))
      if (!Array.isArray(rows)) throw new Error('Invalid recommendation response')
      const projected = rows.slice(0, hotLimit).map(value => {
        const row = object(value)
        return { id: row.id, title: row.title, year: row.year, pic: { large: object(row.pic).large }, rating: { value: object(row.rating).value } }
      })
      const body = JSON.stringify({ total, subject_collection_items: projected })
      if (projected.length) {
        hotCache.set(target.href, { body, expiresAt: Date.now() + hotCacheTtlMs })
        if (hotCache.size > 32) hotCache.delete(hotCache.keys().next().value!)
      }
      headers.set('Content-Type', 'application/json; charset=utf-8')
      return new Response(body, { headers })
    } catch {
      return fail(502, 'Upstream metadata unavailable')
    } finally {
      pending--
    }
  }
}
