import { catalogId, catalogUrl, detailRow, vodPage } from '../../common/catalog.ts'
import danmakuSelection from '../../../shared/danmaku-selection.json' with { type: 'json' }
import doubanCategories from '../../../shared/douban-categories.json' with { type: 'json' }
import networkTimeouts from '../../../shared/network-timeouts.json' with { type: 'json' }
import productDefaults from '../../../shared/product-defaults.json' with { type: 'json' }
import { isIP } from 'node:net'
import { gzip } from 'node:zlib'
import { promisify } from 'node:util'
import { WeightedLruCache, LruCache } from '../../common/lru.ts'
import { classifyDanmakuUpstream, DanmakuServiceError } from '../../common/danmaku-errors.ts'
import { HttpStatusError, object, parseJson, readBytes, readText } from '../../common/http.ts'
import { createInFlightDeduper } from '../../common/in-flight.ts'
import { hotLimit, posterRoute } from '../../common/douban.ts'
import { filterConfigSites } from '../../common/source-config.ts'

const gzipAsync = promisify(gzip)
const decoder = new TextDecoder()

export const metadataPrefix = '/api/metadata/'
const userAgent = networkTimeouts.userAgent
const categories = new Set(doubanCategories.map(({ collection }) => collection))
const cardFields = ['vod_id', 'vod_name', 'vod_pic', 'vod_year', 'vod_remarks', 'type_name']
const detailFields = [...cardFields, 'vod_content', 'vod_area', 'vod_play_from', 'vod_play_url']
type Site = { name: string; api: string }

export function loadSources(raw: unknown, subset = '') {
  const sites = new Map<string, Site>()
  for (const { key, name, api } of filterConfigSites(raw, subset)) {
    let url: URL | undefined
    try { url = new URL(api) } catch { /* Report rejected configured sources below. */ }
    if (!url || !/^https:\/\/[^/?#\\:]+(?:[/?]|$)/i.test(api) ||
      url.username || url.password || url.hash || !url.hostname.includes('.') ||
      isIP(url.hostname) || url.searchParams.has('url')) {
      console.warn(`Unsupported metadata source: ${key}`)
      continue
    }
    sites.set(key, { name, api })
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
  const config = Bun.env.TIGERTV_CONFIG || new URL('../../../shared/LunaTV-config.json', import.meta.url)
  const sites = loadSources(await Bun.file(config).json(), Bun.env.TIGERTV_SITES)
  return createMetadata(sites, Bun.env.TIGERTV_WEB_ORIGIN, fetch, undefined, Bun.env.DANMU_API_URL)
}

const validNumber = (value: string, max: number) => /^[1-9]\d*$/.test(value) && Number(value) <= max
const pick = (value: Record<string, unknown>, fields: string[]) => Object.fromEntries(fields.map(key => [key, value[key]]))
const badQuery = (search: string) => /;|%(?![0-9a-f]{2})/i.test(search)
const duplicateParam = (params: URLSearchParams) => new Set(params.keys()).size !== params.size
const maxDanmakuCacheBytes = 64 * 1024 * 1024
const maxPosterCacheBytes = 16 * 1024 * 1024
const maxCatalogCacheBytes = 16 * 1024 * 1024
const catalogCacheTtlMs = 60_000
const hotCacheTtlMs = 5 * 60_000
const posterCacheTtlMs = 30 * 60_000

type DanmakuCacheEntry = {
  savedAt: number
  raw: Uint8Array<ArrayBuffer>
  gzip?: Uint8Array<ArrayBuffer>
  gzipPromise?: Promise<Uint8Array<ArrayBuffer>>
  expiresAt: number
  size: number
}
type BytesCacheEntry = { raw: Uint8Array<ArrayBuffer>; expiresAt: number; size: number }

export function createMetadata(sites: Map<string, Site>, origin = '', requestUpstream = fetch, timeout?: number, danmakuUrl = '') {
  const danmakuBase = parseDanmakuBase(danmakuUrl)
  const catalog = Object.fromEntries([...sites].map(([key, { name }]) => [key, { name }]))
  const upstreamLimit = 20
  const backgroundLimit = 16
  let pending = 0
  const danmakuCache = new WeightedLruCache<DanmakuCacheEntry>(maxDanmakuCacheBytes)
  const metadataFlights = createInFlightDeduper<string | Uint8Array | null>()
  const danmakuFlights = createInFlightDeduper<DanmakuCacheEntry>()
  const hotCache = new LruCache<string>(32, hotCacheTtlMs)
  const posterCache = new WeightedLruCache<BytesCacheEntry>(maxPosterCacheBytes, 128)
  const catalogCache = new WeightedLruCache<BytesCacheEntry>(maxCatalogCacheBytes, 256)

  async function serveDanmaku(key: string, entry: DanmakuCacheEntry, request: Request, headers: Headers) {
    headers.set('Age', String(Math.max(0, Math.floor((Date.now() - entry.savedAt) / 1000))))
    headers.append('Vary', 'Accept-Encoding')
    headers.set('Content-Type', 'application/json; charset=utf-8')
    if (entry.raw.byteLength >= 1024 && request.headers.get('Accept-Encoding')?.toLowerCase().includes('gzip')) {
      if (!entry.gzip) {
        entry.gzipPromise ??= gzipAsync(entry.raw).then(buf => {
          const compressed = new Uint8Array(buf)
          entry.gzip = compressed
          danmakuCache.grow(key, entry, compressed.byteLength)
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
        headers.set('Access-Control-Expose-Headers', 'X-TigerTV-Error, X-TigerTV-Retryable, Retry-After, Age')
      }
    }
    const json = (value: unknown, status = 200) => Response.json(value, { status, headers })
    const fail = (status: number, error: string) => json({ error }, status)
    if (request.method !== 'GET') return fail(405, 'GET required')
    const inbound = new URL(request.url)
    const refresh = request.headers.get('Cache-Control')?.includes('no-cache') === true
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
      const bypassCache = danmakuRoute === 'api/v2/search/anime' && refresh
      const cached = bypassCache ? undefined : danmakuCache.get(cacheKey)
      if (cached) return serveDanmaku(cacheKey, cached, request, headers)

      if (request.signal.aborted) return fail(502, 'Upstream metadata unavailable')
      let flight = danmakuFlights.join(cacheKey, request.signal, bypassCache)
      if (!flight) {
        if (pending >= upstreamLimit) return fail(503, 'Metadata busy')
        const ttl = danmakuTtl
        const isTrack = danmakuTrack
        const requestTimeout = timeout ?? upstreamTimeout
        const work = async (sharedSignal: AbortSignal, isCurrent: () => boolean) => {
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
            const savedAt = Date.now()
            const entry = { raw, savedAt, expiresAt: savedAt + ttl, size: raw.byteLength }
            if (eligible && isCurrent()) danmakuCache.set(cacheKey, entry)
            return entry
          } finally {
            pending--
          }
        }
        flight = danmakuFlights.dedupe(cacheKey, request.signal, work, bypassCache)
      }
      try {
        return serveDanmaku(cacheKey, await flight, request, headers)
      } catch (error) {
        if (request.signal.aborted) return fail(502, 'Upstream metadata unavailable')
        const classified = classifyDanmakuUpstream(error)
        console.warn('[metadata:danmaku]', danmakuRoute, classified.reason)
        headers.set('X-TigerTV-Error', classified.kind)
        if (error instanceof HttpStatusError && error.retryAfterMs !== undefined) {
          headers.set('Retry-After', String(Math.ceil(error.retryAfterMs / 1000)))
        }
        if (classified.retryable) headers.set('X-TigerTV-Retryable', '1')
        return fail(classified.status, classified.message)
      }
    } else if (poster) {
      target = new URL(`https://${poster[1]}.doubanio.com/view/photo/m_ratio_poster/public/${poster[2]}`)
      upstreamHeaders.set('Referer', 'https://m.douban.com/')
      const cachedPoster = posterCache.get(target.href)
      if (cachedPoster) {
        headers.set('Content-Type', 'image/jpeg')
        headers.set('Cache-Control', 'public, max-age=86400')
        return new Response(cachedPoster.raw as BodyInit, { headers })
      }
    } else if (operation === 'hot' && categories.has(key)) {
      if (inbound.searchParams.size) return fail(400, 'Invalid recommendation query')
      target = new URL(`https://m.douban.com/rexxar/api/v2/subject_collection/${key}/items?playable=0&start=0&count=${hotLimit}`)
      upstreamHeaders.set('Referer', `https://m.douban.com/subject_collection/${key}`)
      const cachedHot = hotCache.get(target.href)
      if (cachedHot) {
        headers.set('Content-Type', 'application/json; charset=utf-8')
        return new Response(cachedHot, { headers })
      }
    } else if (site && (operation === 'search' || operation === 'detail')) {
      if (badQuery(inbound.search)) return fail(400, 'Invalid query')
      const params = inbound.searchParams
      if (duplicateParam(params)) return fail(400, 'Duplicate parameter')
      if (operation === 'search') {
        const keyword = params.get('q')?.trim()
        const page = params.get('page') ?? '1'
        if (!keyword || keyword.length > 120 || !validNumber(page, productDefaults.searchMaxPages) ||
          [...params.keys()].some(name => name !== 'q' && name !== 'page')) return fail(400, 'Invalid search')
        target = catalogUrl(site.api, { keyword, page })
        fields = cardFields
      } else {
        const id = params.get('id') ?? ''
        if (params.size !== 1 || !validNumber(id, 2147483647)) return fail(400, 'Invalid ID')
        target = catalogUrl(site.api, { id })
        fields = detailFields
      }
      const cachedCatalog = refresh ? undefined : catalogCache.get(target.href)
      if (cachedCatalog) {
        headers.set('Content-Type', 'application/json; charset=utf-8')
        return new Response(cachedCatalog.raw as BodyInit, { headers })
      }
    } else return fail(404, 'Unknown metadata route')

    const flightKey = operation + ':' + target.href
    async function load(signal: AbortSignal, isCurrent: () => boolean) {
      const response = await requestUpstream(target, {
        headers: upstreamHeaders, redirect: 'error',
        signal: AbortSignal.any([signal, AbortSignal.timeout(timeout ?? upstreamTimeout)]),
      })
      if (poster) {
        if (response.headers.get('Content-Type')?.split(';', 1)[0].toLowerCase() !== 'image/jpeg') {
          void response.body?.cancel().catch(() => {})
          return null
        }
        const image = await readBytes(response, 2 * 1024 * 1024)
        posterCache.set(target.href, { raw: image, expiresAt: Date.now() + posterCacheTtlMs, size: image.byteLength })
        return image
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
        const payload = operation === 'search' ? { code: data.code, pagecount: data.pagecount, list } : { code: data.code, list }
        const body = new TextEncoder().encode(JSON.stringify(payload))
        if (list.length && isCurrent()) {
          try {
            if (operation === 'detail') detailRow(data, Number(inbound.searchParams.get('id')))
            else {
              vodPage(data)
              for (const row of list) catalogId(row)
            }
          } catch {
            return body
          }
          catalogCache.set(target.href, { raw: body, expiresAt: Date.now() + catalogCacheTtlMs, size: body.byteLength })
        }
        return body
      }
      const { subject_collection_items: rows } = object(JSON.parse(text))
      if (!Array.isArray(rows)) throw new Error('Invalid recommendation response')
      const projected = rows.slice(0, hotLimit).map(value => {
        const row = object(value)
        return { id: row.id, title: row.title, year: row.year, episodes_info: row.episodes_info, pic: { large: object(row.pic).large }, rating: { value: object(row.rating).value } }
      })
      const body = JSON.stringify({ subject_collection_items: projected })
      if (projected.length) hotCache.set(target.href, body)
      return body
    }
    if (pending >= (operation === 'detail' ? upstreamLimit : backgroundLimit)) return fail(503, 'Metadata busy')
    pending++
    try {
      const body = await metadataFlights.dedupe(flightKey, request.signal, load, !!fields && refresh)
      if (body === null) return fail(502, 'Upstream poster unavailable')
      headers.set('Content-Type', poster ? 'image/jpeg' : 'application/json; charset=utf-8')
      if (poster) headers.set('Cache-Control', 'public, max-age=86400')
      return new Response(body as BodyInit, { headers })
    } catch {
      return fail(502, 'Upstream metadata unavailable')
    } finally {
      pending--
    }
  }
}
