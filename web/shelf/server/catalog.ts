import { searchSites } from '../../common/search.ts'
import type { Work } from '../../common/shelf.ts'
import { readFileSync } from 'node:fs'
import networkTimeouts from '../../../shared/network-timeouts.json' with { type: 'json' }
import { createInFlightDeduper } from '../../common/in-flight.ts'
import {
  displaySourceName,
  catalogUrl,
  parseLines,
  preferredLine,
  scalar,
  sourceFrom,
  detailRow,
  type Site,
} from '../../common/catalog.ts'
import { parseJson, readText } from '../../common/http.ts'
import { filterConfigSites, type RawCatalogSite } from '../../common/source-config.ts'

export type Candidate = { url: string; preferred: boolean }
export type CatalogDetail = {
  title: string
  year: string
  poster: string
  name: string
  episodes: string[]
  episodesByName: Map<string, Candidate[]>
}

const sourcesPath = Bun.env.SHELF_SOURCES || new URL('../../../shared/LunaTV-config.json', import.meta.url)

function loadSites(): RawCatalogSite[] {
  const raw = JSON.parse(readFileSync(sourcesPath, 'utf8'))
  return filterConfigSites(raw).filter(site => {
    try {
      const url = new URL(site.api)
      return (url.protocol === 'https:' || url.protocol === 'http:') && !url.username && !url.password && !url.hash
    } catch {
      return false
    }
  })
}

const configuredSites = loadSites()
if (!configuredSites.length) throw Error('TigerShelf 未找到可用资源站')

function posterUrl(raw: string): string {
  try {
    const url = new URL(raw.startsWith('//') ? 'https:' + raw : raw)
    return url.protocol === 'https:' || url.protocol === 'http:' ? url.href : ''
  } catch {
    return ''
  }
}

async function getJson(url: string, signal: AbortSignal): Promise<unknown> {
  const deadline = AbortSignal.timeout(networkTimeouts.catalogRequestMs)
  const response = await fetch(url, {
    headers: { 'User-Agent': networkTimeouts.userAgent },
    referrerPolicy: 'no-referrer',
    signal: AbortSignal.any([signal, deadline]),
  })
  return parseJson(await readText(response))
}

export async function searchCatalog(query: string, signal: AbortSignal): Promise<Work[]> {
  const sites = configuredSites.map(site => ({ name: site.name, gateway: site.key, api: site.api }))
  const { works, failures } = await searchSites(sites, signal, (site, page, budget) => {
    const url = catalogUrl(site.api, { keyword: query, page: String(page) }).href
    return getJson(url, budget)
  }, posterUrl)
  if (!works.length && failures === sites.length) throw Error('search failed')
  return works.map(({ id, display, sources }) => ({
    id,
    title: display.title,
    poster: display.poster,
    year: display.year,
    sources: sources.map(item => ({
      site: item.site.gateway!,
      name: displaySourceName(item.site.name),
      vod: item.id,
      remarks: item.remarks,
    })),
  }))
}

const details = createInFlightDeduper<CatalogDetail>()

export function fetchCatalogDetail(siteKey: string, vodId: number, signal = new AbortController().signal) {
  return details.dedupe(siteKey + ':' + vodId, signal, shared => readDetail(siteKey, vodId, shared))
}

async function readDetail(siteKey: string, vodId: number, signal: AbortSignal): Promise<CatalogDetail> {
  const rawSite = configuredSites.find(item => item.key === siteKey)
  if (!rawSite) throw new Error('source')
  const url = catalogUrl(rawSite.api, { id: String(vodId) })
  const row = detailRow(await getJson(url.href, signal), vodId)
  const site: Site = { name: rawSite.name, gateway: rawSite.key }
  const source = sourceFrom(site, row, posterUrl)
  const playLines = parseLines(scalar(row.vod_play_url), scalar(row.vod_play_from))
  const downloadLines = parseLines(scalar(row.vod_down_url), scalar(row.vod_down_from))
  const lines = [...playLines, ...downloadLines]
  const preferred = preferredLine(lines)
  const episodesByName = new Map<string, Candidate[]>()
  for (const line of lines) {
    const isPreferred = line === preferred
    for (const episode of line.episodes) {
      const label = episode.name.trim()
      if (!label) continue
      const list = episodesByName.get(label)
      const candidate: Candidate = { url: episode.url, preferred: isPreferred }
      if (list) list.push(candidate)
      else episodesByName.set(label, [candidate])
    }
  }
  const title = source.title.trim()
  if (!title || !episodesByName.size) throw new Error('source')
  return {
    title,
    year: source.year,
    poster: source.poster,
    name: displaySourceName(rawSite.name),
    episodes: [...episodesByName.keys()],
    episodesByName,
  }
}
