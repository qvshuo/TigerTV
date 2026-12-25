import { searchSites } from '../../common/search.ts'
import doubanCategories from '../../../shared/douban-categories.json' with { type: 'json' }
import networkTimeouts from '../../../shared/network-timeouts.json' with { type: 'json' }
import productDefaults from '../../../shared/product-defaults.json' with { type: 'json' }
import { object, parseJson, readText } from '../../common/http.ts'
import { hotLimit, posterKey } from '../../common/douban.ts'
import {
  cleanOverview, detailRow, parseLines, scalar, sourceFrom, sourceKey,
  type Detail, type Site, type Source, type Work,
} from '../../common/catalog.ts'

export type HotItem = { id: string; title: string; year: string; poster: string; rating: number }

function gatewayUrl(route: string, params?: Record<string, string>) {
  const result = new URL('./api/metadata/' + route, document.baseURI)
  result.search = new URLSearchParams(params).toString()
  return result.href
}

export function webUrl(value: string): string {
  try {
    const url = new URL(value.startsWith('//') ? 'https:' + value : value)
    if (url.protocol === 'https:' || (url.protocol === 'http:' && location.protocol === 'http:')) return url.href
  } catch { }
  return ''
}

export async function getJson(url: string, signal?: AbortSignal, timeout = 10_000, parse: (text: string) => unknown = parseJson, priority?: RequestPriority, headers?: HeadersInit): Promise<unknown> {
  const allowed = webUrl(url)
  if (!allowed) throw new Error('来源需要 HTTPS')
  const deadline = AbortSignal.timeout(timeout)
  const response = await fetch(allowed, {
    signal: signal ? AbortSignal.any([signal, deadline]) : deadline,
    credentials: 'same-origin',
    headers,
    priority,
    referrerPolicy: 'no-referrer',
  })
  return parse(await readText(response))
}

type GatewaySite = Site & { gateway: string }

export function parseConfig(raw: unknown): GatewaySite[] {
  const sites: GatewaySite[] = []
  const counts = new Map<string, number>()
  for (const [gateway, value] of Object.entries(object(object(raw).api_site))) {
    const { name } = object(value)
    if (typeof name !== 'string' || !name || !/^[a-z0-9_.-]+$/i.test(gateway)) continue
    sites.push({ name, gateway })
    counts.set(name, (counts.get(name) ?? 0) + 1)
  }
  if (!sites.length) throw new Error('找不到可用资源站')
  return sites.map(site => counts.get(site.name)! > 1 ? { ...site, ambiguousName: true } : site)
}

export type GatewayConfig = { sites: GatewaySite[]; defaultDanmaku: boolean }

let config: Promise<GatewayConfig> | undefined
let lastConfig: GatewayConfig | undefined
let configExpires = 0
export function gatewayConfig(): Promise<GatewayConfig> {
  if (config && Date.now() >= configExpires) config = undefined
  if (config) return config
  const loading = getJson(gatewayUrl('config'), undefined, networkTimeouts.configRequestMs, JSON.parse)
    .then(raw => {
      const parsed = { sites: parseConfig(raw), defaultDanmaku: object(raw).defaultDanmaku === true }
      lastConfig = parsed
      configExpires = Date.now() + 24 * 3600_000
      return parsed
    })
    .catch(error => {
      if (lastConfig) {
        configExpires = Date.now() + 60_000
        return lastConfig
      }
      if (config === loading) config = undefined
      throw error
    })
  config = loading
  return loading
}

export function defaultDanmakuUrl(): string {
  return new URL('./api/metadata/danmaku', document.baseURI).href
}

const searchCache = new Map<string, { expires: number; works: Work[]; siteCount: number; sourceCount: number }>()
const searchCacheTtl = productDefaults.searchCacheTtlMs

function mergeSearchWorks(previous: Work[], fresh: Work[], order?: Map<string, number>, completed?: Set<string>) {
  if (!previous.length) return fresh
  const byId = new Map(fresh.map(work => [work.id, work]))
  const freshKeys = new Set(fresh.flatMap(work => work.sources.map(sourceKey)))
  const kept = previous.flatMap(work => {
    const current = byId.get(work.id)
    byId.delete(work.id)
    const retained = order && completed ? work.sources.filter(source => {
      const site = source.site.gateway
      return site !== undefined && order.has(site) && !completed.has(site) &&
        !freshKeys.has(sourceKey(source))
    }) : []
    if (!retained.length) return current ? [current] : []
    const sources = [...current?.sources ?? [], ...retained]
      .sort((a, b) => order!.get(a.site.gateway!)! - order!.get(b.site.gateway!)!)
    const display = current?.display ?? (retained.includes(work.display) ? work.display : retained[0])
    return [{ ...work, sources, display }]
  })
  return [...kept, ...byId.values()]
}

export async function search(query: string, signal: AbortSignal, publish: (works: Work[]) => void, previous: Work[] = []) {
  signal.throwIfAborted()
  const now = Date.now()
  for (const [key, value] of searchCache) if (value.expires <= now) searchCache.delete(key)
  const cached = searchCache.get(query)
  if (cached) {
    publish(mergeSearchWorks(previous, cached.works))
    return { failed: 0, total: cached.siteCount }
  }
  const { sites: config } = await gatewayConfig()
  signal.throwIfAborted()
  const order = new Map(config.map((site, index) => [site.gateway, index]))
  let scheduled: ReturnType<typeof setTimeout> | undefined
  const result = await searchSites(config, signal, (site, page, budget) => {
    const url = gatewayUrl(`search/${encodeURIComponent(site.gateway)}`, { q: query, page: String(page) })
    return getJson(url, budget, networkTimeouts.catalogRequestMs)
  }, webUrl, (works, completed) => {
    scheduled ??= setTimeout(() => {
      scheduled = undefined
      if (!signal.aborted) publish(mergeSearchWorks(previous, [...works.values()], order, completed))
    }, 50)
  }).finally(() => clearTimeout(scheduled))
  signal.throwIfAborted()
  const { works: snapshot, completed, failures, sourceCount } = result
  publish(mergeSearchWorks(previous, snapshot, order, completed))
  if (!failures && sourceCount <= productDefaults.searchCacheMaxResults) {
    searchCache.delete(query)
    searchCache.set(query, { expires: Date.now() + searchCacheTtl, works: snapshot, siteCount: config.length, sourceCount })
    while (searchCache.size > productDefaults.searchCacheMaxEntries ||
      [...searchCache.values()].reduce((total, entry) => total + entry.sourceCount, 0) > productDefaults.searchCacheMaxResults) {
      searchCache.delete(searchCache.keys().next().value!)
    }
  }
  return { failed: failures, total: config.length }
}

export async function getDetail(source: Source, signal: AbortSignal, priority?: RequestPriority): Promise<Detail> {
  const site = (await gatewayConfig()).sites.find(item => item.gateway === source.site.gateway)
  if (!site) throw new Error('来源未启用')
  const url = gatewayUrl(`detail/${encodeURIComponent(site.gateway)}`, { id: String(source.id) })
  const row = detailRow(await getJson(url, signal, networkTimeouts.catalogRequestMs, parseJson, priority), source.id)
  return { source: sourceFrom(site, row, webUrl), overview: cleanOverview(row.vod_content),
    lines: parseLines(scalar(row.vod_play_url), scalar(row.vod_play_from)) }
}

export const categories = doubanCategories.map(({ collection, name }) => [collection, name] as const)

export function doubanPoster(url: string) {
  const route = posterKey(url)
  return route ? gatewayUrl(route) : ''
}

function hotCache(category: string): { at: number; items: HotItem[] } | null {
  try { return JSON.parse(localStorage.getItem(`tigertv:hot:first:${category}`) ?? 'null') } catch { return null }
}

async function fallbackHot(category: string, signal: AbortSignal, cached: ReturnType<typeof hotCache>): Promise<HotItem[]> {
  const age = cached ? Date.now() - cached.at : -1
  if (cached && age >= 0 && age < productDefaults.doubanStaleTtlMs) return cached.items
  const { default: data } = await import('./douban-snapshot.json')
  signal.throwIfAborted()
  return data.categories[category as keyof typeof data.categories]?.slice(0, hotLimit) ?? []
}

export function recommendations(category: string, signal: AbortSignal) {
  const cached = hotCache(category)
  return {
    fallback: fallbackHot(category, signal, cached),
    current: hot(category, signal, undefined, cached),
  }
}

export async function hot(category: string, signal: AbortSignal, priority?: RequestPriority, cached = hotCache(category)): Promise<HotItem[]> {
  const age = cached ? Date.now() - cached.at : -1
  if (cached && age >= 0 && age < productDefaults.doubanFreshTtlMs) return cached.items
  const items = new Map<string, HotItem>()
  const raw = object(await getJson(gatewayUrl(`hot/${category}`), signal, networkTimeouts.recommendationRequestMs, JSON.parse, priority))
  const page = raw.subject_collection_items
  if (!Array.isArray(page)) throw new Error('豆瓣响应异常')
  for (const value of page.slice(0, hotLimit)) {
    const entry = object(value)
    const id = scalar(entry.id).trim()
    const title = scalar(entry.title).trim()
    if (!id || !title || items.has(id)) continue
    const rawRating = Number(object(entry.rating).value)
    const rating = Number.isFinite(rawRating) && rawRating > 0 && rawRating <= 10 ? rawRating : 0
    items.set(id, {
      id, title, year: scalar(entry.year).trim(), poster: webUrl(scalar(object(entry.pic).large).trim()),
      rating,
    })
  }
  signal.throwIfAborted()
  const complete = [...items.values()]
  if (!complete.length) throw new Error('热门剧集为空')
  try { localStorage.setItem(`tigertv:hot:first:${category}`, JSON.stringify({ at: Date.now(), items: complete })) } catch { }
  return complete
}
