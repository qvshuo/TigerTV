import rules from '../../shared/catalog-rules.json' with { type: 'json' }
import productDefaults from '../../shared/product-defaults.json' with { type: 'json' }
import { object } from './http.ts'
import { foldWidth } from './text.ts'

export type Site = { name: string; gateway?: string; ambiguousName?: boolean }
export type Source = {
  site: Site
  id: number
  title: string
  year: string
  poster: string
  remarks: string
  category?: string
  area?: string
}
export type Work = { id: string; display: Source; sources: Source[] }
export type Episode = { name: string; url: string }
export type Line = { id: string; name: string; episodes: Episode[] }
export type Detail = { source: Source; overview: string; lines: Line[] }

export const displaySourceName = (name: string) => name.replaceAll(rules.sourceMarker, '').trim()

function repeatedNames(sites: Site[]) {
  const names = new Set<string>()
  const repeated = new Set<string>()
  for (const { name } of sites) {
    if (names.has(name)) repeated.add(name)
    names.add(name)
  }
  return repeated
}

export function markAmbiguousSites<T extends Site>(sites: T[]) {
  const repeated = repeatedNames(sites)
  return sites.map(site => repeated.has(site.name) ? { ...site, ambiguousName: true } : site)
}

export function labelSources(sources: Source[]) {
  const repeated = repeatedNames(sources.map(source => source.site))
  return sources.map(({ site, id }) => {
    const label = displaySourceName(site.name)
    if (site.ambiguousName) return `${label} · ${site.gateway} · ${id}`
    return repeated.has(site.name) ? `${label} · ${id}` : label
  })
}

export const sourceIdentity = (source: Pick<Source, 'site' | 'id'>) => [
  source.site.gateway ? 'site:' + source.site.gateway : source.site.name, source.id,
] as const
export const sourceKey = (source: Source) => JSON.stringify(sourceIdentity(source))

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

export function catalogId(row: Record<string, unknown>) {
  const id = integer(row.vod_id)
  if (id <= 0) throw new Error('来源没有有效 ID')
  return id
}

export function sourceFrom(site: Site, value: unknown, normalizePoster: (raw: string) => string): Source {
  const row = object(value)
  const id = catalogId(row)
  return {
    site,
    id,
    title: scalar(row.vod_name),
    year: scalar(row.vod_year),
    poster: normalizePoster(scalar(row.vod_pic)),
    remarks: scalar(row.vod_remarks),
    category: scalar(row.type_name),
    area: scalar(row.vod_area),
  }
}

const resourceWorkId = ([site, id]: ReturnType<typeof sourceIdentity>) => JSON.stringify([null, `${site}-${id}`])

type WorkIdentity = Pick<Source, 'site' | 'id' | 'title' | 'year'>

const taggedAlias = new RegExp(rules.taggedAlias, 'i')
const taggedYear = new RegExp(rules.taggedYear)
const yearWithUnit = new RegExp(rules.yearWithUnit)

export function workId(source: WorkIdentity) {
  const { title, year } = workMetadata(source)
  return title && year ? JSON.stringify([title, year]) : resourceWorkId(sourceIdentity(source))
}

export function workMetadata(source: Pick<WorkIdentity, 'title' | 'year'>) {
  const title = foldWidth(source.title).trim()
  let primary = title.replace(taggedAlias, '').trimEnd() || title
  const rawYear = foldWidth(source.year).trim()
  let year = yearWithUnit.exec(rawYear)?.[1] ?? ''
  const tag = taggedYear.exec(primary)
  if (tag && (!year || tag[1] === year)) {
    const main = primary.slice(0, tag.index).trimEnd()
    if (main) {
      primary = main
      year = tag[1]
    }
  }
  return { title: primary.replace(/[\s\u00a0\ufeff\u001c-\u001f]/gu, '').toLowerCase(), year }
}

export function vodList(value: unknown) {
  const page = object(value)
  if (integer(page.code) !== 1) throw new Error('来源返回搜索错误')
  if (page.list != null && !Array.isArray(page.list)) throw new Error('来源返回无效列表')
  return { page, rows: (page.list ?? []) as unknown[] }
}

export function detailRow(value: unknown, vod: number) {
  const { rows } = vodList(value)
  const match = rows.find(row => {
    try { return integer(object(row).vod_id) === vod } catch { return false }
  })
  if (!match) throw new Error('来源未返回指定作品')
  return object(match)
}

export function catalogUrl(api: string, request: { keyword: string; page: string } | { id: string }, depth = 0): URL {
  if (depth >= 8) throw new Error('proxy depth')
  const url = new URL(api)
  const params = url.searchParams
  const nested = params.get('url')
  if (nested && /^https?:\/\//i.test(nested)) {
    params.set('url', catalogUrl(nested, request, depth + 1).href)
    return url
  }
  for (const key of ['ac', 'wd', 'ids', 'pg', 'pagesize']) params.delete(key)
  params.set('ac', 'detail')
  if ('id' in request) params.set('ids', request.id)
  else {
    params.set('wd', request.keyword)
    params.set('pg', request.page)
    params.set('pagesize', String(productDefaults.searchPageSize))
  }
  return url
}

export function vodPage(value: unknown) {
  const { page, rows } = vodList(value)
  return { rows, pages: 'pagecount' in page ? Math.max(1, integer(page.pagecount)) : 1 }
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

export function preferredLine(lines: Line[], remembered?: string) {
  return lines.find(item => item.id === remembered) ??
    lines.find(item => item.episodes.length > 0 &&
      item.episodes.every(episode => {
        const path = episode.url.split(/[?#]/, 1)[0].toLowerCase()
        return rules.preferredMediaSuffixes.some(suffix => path.endsWith(suffix))
      })) ??
    lines[0]
}

export function cleanOverview(raw: unknown): string {
  return scalar(raw).replace(/<br\s*\/?\s*>|<\/p>/gi, '\n').replace(/<[^>]*>/g, '')
    .replace(/&(nbsp|lt|gt|quot|#39|amp);/g, (_, key: string) => ({ nbsp: ' ', lt: '<', gt: '>', quot: '"', '#39': "'", amp: '&' })[key] ?? '')
    .trim()
}
