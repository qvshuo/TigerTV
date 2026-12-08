import doubanCategories from '../../shared/douban-categories.json' with { type: 'json' }
import networkTimeouts from '../../shared/network-timeouts.json' with { type: 'json' }
import productDefaults from '../../shared/product-defaults.json' with { type: 'json' }
import { object, parseJson, readText } from '../common/http.ts'
import { hotLimit, posterKey } from '../common/douban.ts'
import { sourceRecommendation, type SourceRecommendation } from '../common/source-config.ts'
import { foldWidth } from './lib/text.ts'

export type Site = { name: string; gateway?: string; ambiguousName?: boolean; recommendation?: SourceRecommendation }
export const displaySourceName = (name: string) => name.replaceAll("🎬", "").trim()
export type Source = { site: Site; id: number; title: string; year: string; poster: string; remarks: string; category?: string; area?: string }
export const sourceIdentity = (source: Source) => [
  source.site.gateway ? 'site:' + source.site.gateway : source.site.name, source.id,
] as const
export const sourceKey = (source: Source) => JSON.stringify(sourceIdentity(source))
export type Work = { id: string; display: Source; sources: Source[] }
export type Episode = { name: string; url: string }
export type Line = { id: string; name: string; episodes: Episode[] }
export type Detail = { source: Source; overview: string; lines: Line[] }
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
    credentials: 'omit',
    headers,
    priority,
    referrerPolicy: 'no-referrer',
  })
  return parse(await readText(response))
}

export function scalar(raw: unknown): string {
  return typeof raw === 'string' || typeof raw === 'number' || typeof raw === 'boolean' ? String(raw) : ''
}
export function integer(raw: unknown): number {
  const value = scalar(raw).trim()
  const match = /^([+-]?)(?:(\d+)(?:\.(\d*))?|\.(\d+))(?:e([+-]?\d+))?$/i.exec(value)
  if (!match) throw new Error('无效整数')
  const fraction = match[3] || match[4] || ''
  const digits = ((match[2] ?? '') + fraction).replace(/^0+/, '')
  if (!digits) return 0
  const shift = Number(match[5] ?? 0) - fraction.length
  const count = digits.length + shift
  if (!Number.isSafeInteger(shift) || count <= 0 || count > 10 || (shift < 0 && /[1-9]/.test(digits.slice(count)))) {
    throw new Error('无效整数')
  }
  const result = Number(match[1] + digits.slice(0, count).padEnd(count, '0'))
  if (result < -2147483648 || result > 2147483647) throw new Error('整数超出范围')
  return result
}

type GatewaySite = Site & { gateway: string }

export function parseConfig(raw: unknown): GatewaySite[] {
  const sites: GatewaySite[] = []
  const counts = new Map<string, number>()
  for (const [gateway, value] of Object.entries(object(object(raw).api_site))) {
    const { name, recommendation } = object(value)
    if (typeof name !== 'string' || !name || !/^[a-z0-9_.-]+$/i.test(gateway)) continue
    const status = sourceRecommendation(recommendation)
    sites.push({ name, gateway, ...(status && { recommendation: status }) })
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

export function catalogSites(): Promise<GatewaySite[]> {
  return gatewayConfig().then(item => item.sites)
}

export function defaultDanmakuUrl(): string {
  return new URL('./api/metadata/danmaku', document.baseURI).href
}

function sourceFrom(site: Site, value: unknown): Source {
  const row = object(value)
  const id = integer(row.vod_id)
  if (id <= 0) throw new Error('来源没有有效 ID')
  return {
    site, id, title: scalar(row.vod_name), year: scalar(row.vod_year),
    poster: webUrl(scalar(row.vod_pic)), remarks: scalar(row.vod_remarks),
    category: scalar(row.type_name), area: scalar(row.vod_area),
  }
}

const resourceWorkId = ([site, id]: ReturnType<typeof sourceIdentity>) => JSON.stringify([null, `${site}-${id}`])

function workIdentity(title: string, year: string, source: Source) {
  const text = title.replace(/[\s\u00a0\ufeff\u001c-\u001f]/gu, '').toLowerCase()
  return text && year ? JSON.stringify([text, year]) : resourceWorkId(sourceIdentity(source))
}
export function workId(source: Source) {
  const title = foldWidth(source.title).trim()
  const primary = title.replace(/[（(【](?:又名|别名|原名|英文名|aka)\s*[:：]\s*[^)）】]+[)）】]\s*$/i, '') || title
  const rawYear = foldWidth(source.year).trim()
  const year = /^((?:19|20)[0-9]{2})\s*年?$/.exec(rawYear)?.[1] ?? ''
  const tag = /[（(【]((?:19|20)[0-9]{2})[)）】]\s*$/.exec(primary)
  if (tag && (!year || tag[1] === year)) {
    const main = primary.slice(0, tag.index).trimEnd()
    if (main) return workIdentity(main, tag[1], source)
  }
  return workIdentity(primary, year, source)
}
function vodList(value: unknown) {
  const page = object(value)
  if (integer(page.code) !== 1) throw new Error('来源返回搜索错误')
  if (page.list != null && !Array.isArray(page.list)) throw new Error('来源返回无效列表')
  return { page, rows: (page.list ?? []) as unknown[] }
}
function vodPage(value: unknown) {
  const { page, rows } = vodList(value)
  return { rows, pages: 'pagecount' in page ? Math.max(1, integer(page.pagecount)) : 1 }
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
  const config = await catalogSites()
  signal.throwIfAborted()
  const order = new Map(config.map((site, index) => [site.gateway, index]))
  const completed = new Set<string>()
  const works = new Map<string, Work>()
  let snapshot: Work[] = []
  let sourceCount = 0
  let dirty = false
  let scheduled: ReturnType<typeof setTimeout> | undefined
  const flush = () => {
    if (scheduled !== undefined) {
      clearTimeout(scheduled)
      scheduled = undefined
    }
    if (!dirty || signal.aborted) return
    dirty = false
    snapshot = [...works.values()]
    publish(mergeSearchWorks(previous, snapshot, order, completed))
  }
  const enqueuePublish = () => {
    dirty = true
    if (scheduled === undefined) scheduled = setTimeout(flush, 50)
  }
  async function searchSite(site: GatewaySite, siteIndex: number) {
    const budget = AbortSignal.any([signal, AbortSignal.timeout(networkTimeouts.searchSiteMs)])
    const resourceIds = new Set<number>()
    try {
      for (let page = 1; page <= productDefaults.searchMaxPages; page++) {
        const url = gatewayUrl(`search/${encodeURIComponent(site.gateway)}`, { q: query, page: String(page) })
        const { rows, pages } = vodPage(await getJson(url, budget, networkTimeouts.catalogRequestMs))
        signal.throwIfAborted()
        const batch = rows.map(row => sourceFrom(site, row))
        const inserts = new Map<string, { sources: Source[]; index: number }>()
        for (const source of batch) {
          if (resourceIds.has(source.id)) continue
          resourceIds.add(source.id)
          sourceCount++
          const id = workId(source)
          let insert = inserts.get(id)
          if (!insert) {
            const group = works.get(id)
            const sources = group ? [...group.sources] : []
            const next = sources.findIndex(item => order.get(item.site.gateway!)! > siteIndex)
            insert = { sources, index: next < 0 ? sources.length : next }
            inserts.set(id, insert)
            works.set(id, { id, display: group?.display ?? source, sources })
          }
          insert.sources.splice(insert.index++, 0, source)
        }
        if (inserts.size) enqueuePublish()
        if (!rows.length || page >= pages) break
        if (page === productDefaults.searchMaxPages) throw new Error(`搜索分页超过 ${productDefaults.searchMaxPages} 页`)
      }
      completed.add(site.gateway)
    } catch (error) {
      if (signal.aborted) return
      console.info('资源站搜索失败', site.name, error)
    }
  }
  let next = 0
  try {
    await Promise.all(Array.from({ length: Math.min(networkTimeouts.searchConcurrency, config.length) }, async () => {
      while (!signal.aborted && next < config.length) {
        const index = next++
        await searchSite(config[index], index)
      }
    }))
  } finally {
    flush()
  }
  signal.throwIfAborted()
  const failures = config.length - completed.size
  if (previous.length) publish(mergeSearchWorks(previous, snapshot, order, completed))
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

export function parseLines(raw: string, from: string): Line[] {
  const names = from.split('$$$')
  return raw.split('$$$').flatMap((group, index) => {
    const episodes = group.split('#').flatMap(item => {
      const split = item.indexOf('$')
      const url = item.slice(split + 1).trim()
      return split >= 0 && url ? [{ name: item.slice(0, split).trim(), url }] : []
    })
    return episodes.length ? [{ id: String(index), name: names[index]?.trim() || `线路 ${index + 1}`, episodes }] : []
  })
}

export async function getDetail(source: Source, signal: AbortSignal): Promise<Detail> {
  const site = (await catalogSites()).find(item => item.gateway === source.site.gateway)
  if (!site) throw new Error('来源未启用')
  const url = gatewayUrl(`detail/${encodeURIComponent(site.gateway)}`, { id: String(source.id) })
  const { rows } = vodList(await getJson(url, signal, networkTimeouts.catalogRequestMs))
  const value = rows.find(row => {
    try { return integer(object(row).vod_id) === source.id } catch { return false }
  })
  if (!value) throw new Error('来源未返回指定作品')
  const row = object(value)
  const overview = scalar(row.vod_content).replace(/<br\s*\/?\s*>|<\/p>/gi, '\n').replace(/<[^>]*>/g, '')
    .replace(/&(nbsp|lt|gt|quot|#39|amp);/g, (_, key: string) => ({ nbsp: ' ', lt: '<', gt: '>', quot: '"', '#39': "'", amp: '&' })[key] ?? '')
  return { source: sourceFrom(site, row), overview: overview.trim(),
    lines: parseLines(scalar(row.vod_play_url), scalar(row.vod_play_from)) }
}

export const categories = doubanCategories.map(({ collection, name }) => [collection, name] as const)

export function doubanPoster(url: string) {
  const route = posterKey(url)
  return route ? gatewayUrl(route) : ''
}

function hotCache(category: string): { at: number; items: HotItem[] } | null {
  try { return JSON.parse(localStorage.getItem(`tigertv:hot:all:${category}`) ?? 'null') } catch { return null }
}

async function fallbackHot(category: string, signal: AbortSignal, cached: ReturnType<typeof hotCache>): Promise<HotItem[]> {
  const age = cached ? Date.now() - cached.at : -1
  if (cached && age >= 0 && age < productDefaults.doubanStaleTtlMs) return cached.items
  const { default: data } = await import('./douban-snapshot.json')
  signal.throwIfAborted()
  return data.categories[category as keyof typeof data.categories] ?? []
}

export function recommendations(category: string, signal: AbortSignal, onUpdate: (items: HotItem[]) => void) {
  const cached = hotCache(category)
  return {
    fallback: fallbackHot(category, signal, cached),
    current: hot(category, signal, onUpdate, undefined, cached),
  }
}

export async function hot(category: string, signal: AbortSignal, onUpdate?: (items: HotItem[]) => void,
  priority?: RequestPriority, cached = hotCache(category)): Promise<HotItem[]> {
  const age = cached ? Date.now() - cached.at : -1
  if (cached && age >= 0 && age < productDefaults.doubanFreshTtlMs) return cached.items
  const items = new Map<string, HotItem>()
  let start = 0
  while (true) {
    const url = new URL(gatewayUrl(`hot/${category}`), location.href)
    url.searchParams.set('start', String(start))
    const raw = object(await getJson(url.href, signal, networkTimeouts.recommendationRequestMs, JSON.parse, priority))
    const page = raw.subject_collection_items
    if (!Array.isArray(page)) throw new Error('豆瓣响应异常')
    const previousSize = items.size
    for (const value of page) {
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
    start += page.length
    if (items.size === previousSize || (typeof raw.total === 'number' ? start >= raw.total : page.length < hotLimit)) break
    onUpdate?.([...items.values()])
  }
  signal.throwIfAborted()
  const complete = [...items.values()]
  if (!complete.length) throw new Error('热门剧集为空')
  try { localStorage.setItem(`tigertv:hot:all:${category}`, JSON.stringify({ at: Date.now(), items: complete })) } catch { }
  return complete
}
