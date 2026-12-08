import heuristics from '../../shared/hls-heuristics.json' with { type: 'json' }
import { dedupeRequest, joinRequest } from '../common/in-flight.ts'
import { LruCache } from './lib/lru-cache.ts'
import { readText } from '../common/http.ts'
import { filterPlaylist, type Interval } from './hls.ts'

export type PrefetchedPlaylist = {
  url: string
  text: string
  removed: Interval[]
  variants?: Map<string, boolean>
  firstSegmentUrl?: string
}

export const trimPlaylistStart = (raw: string) => raw.replace(/^[\uFEFF \t\r\n]+/, '')

export const prefetchTimeoutMs = heuristics.prefetchTimeoutMs
export const playlistCache = new LruCache<PrefetchedPlaylist>(heuristics.playlistCacheEntries, heuristics.playlistTtlMs)

export function playlistCacheKey(url: string, filterAds: boolean) {
  return `playlist:${filterAds ? '1' : '0'}:${url}`
}

export function getCachedPlaylist(url: string, filterAds: boolean): PrefetchedPlaylist | undefined {
  return playlistCache.get(playlistCacheKey(url, filterAds))
}

function firstWholeSegment(text: string, base: string): string | undefined {
  let skipNext = false
  for (const rawLine of text.split(/\r?\n/)) {
    const line = rawLine.trim()
    if (!line) continue
    if (line.startsWith('#')) {
      if (line.startsWith('#EXT-X-BYTERANGE:') || line === '#EXT-X-GAP') skipNext = true
      if (line.startsWith('#EXT-X-MAP:')) return
      continue
    }
    if (skipNext) { skipNext = false; continue }
    try {
      const resolved = new URL(line, base).href
      if (/^https?:\/\//i.test(resolved)) return resolved
    } catch { }
    return undefined
  }
  return undefined
}

export function cachedRemovedIntervals(url: string, filterAds: boolean): Interval[] | undefined {
  const entry = getCachedPlaylist(url, filterAds)
  return entry && !entry.variants ? entry.removed : undefined
}

function attributes(line: string) {
  return new Map([...line.slice(line.indexOf(':') + 1).matchAll(/([A-Z0-9-]+)=("[^"]*"|[^,]+)/g)]
    .map(([, key, value]) => [key, value.replace(/^"|"$/g, '')]))
}
const audioCodecs = new Set(heuristics.audioCodecs)

export function hlsVideoVariants(text: string, base: string) {
  const lines = trimPlaylistStart(text).split(/\r?\n/).filter(Boolean)
  const variants = new Map<string, boolean>()
  if (lines[0] !== '#EXTM3U' || lines.some(line => /^#(?:EXTINF:|EXT-X-(?:DEFINE|SESSION-KEY):)/.test(line))) return variants
  const resolve = (uri: string | undefined) => {
    if (!uri || uri.startsWith('#') || /\s/.test(uri)) return
    try { return new URL(uri, base).href } catch { return }
  }
  const audio = lines.filter(line => line.startsWith('#EXT-X-MEDIA:')).map(attributes)
    .filter(entry => entry.get('TYPE') === 'AUDIO' && entry.has('URI'))
  const audioUrls = new Set(audio.map(entry => resolve(entry.get('URI'))))
  const audioGroups = new Set(audio.map(entry => entry.get('GROUP-ID')).filter(group => group !== undefined))
  for (const [index, line] of lines.entries()) {
    if (!line.startsWith('#EXT-X-STREAM-INF:')) continue
    const uri = resolve(lines[index + 1])
    if (!uri) return new Map<string, boolean>()
    const entry = attributes(line)
    const codecs = entry.get('CODECS')?.split(',')
    if (audioUrls.has(uri) || (!entry.has('RESOLUTION') && !entry.has('VIDEO') &&
      codecs?.every(codec => audioCodecs.has(codec.trim().toLowerCase().split('.')[0])))) continue
    variants.set(uri, variants.get(uri) !== false && !audioGroups.has(entry.get('AUDIO') ?? ''))
  }
  return variants
}

export async function prefetchPlaylist(url: string, filterAds: boolean, signal: AbortSignal): Promise<PrefetchedPlaylist | undefined> {
  if (signal.aborted || !/^https?:\/\//i.test(url)) return
  const key = playlistCacheKey(url, filterAds)
  const cached = getCachedPlaylist(url, filterAds)
  if (cached) return cached
  try {
    return await dedupeRequest(key, signal, async shared => {
      const response = await fetch(url, {
        credentials: 'omit',
        referrerPolicy: 'no-referrer',
        priority: 'low',
        signal: AbortSignal.any([shared, AbortSignal.timeout(prefetchTimeoutMs)]),
      })
      const raw = trimPlaylistStart(await readText(response))
      shared.throwIfAborted()
      const resolvedUrl = response.url || url
      if (!raw.startsWith('#EXTM3U')) return
      const tags = raw.split(/\r?\n/)
      const isMaster = tags.some(line => line.startsWith('#EXT-X-STREAM-INF:'))
      if (!isMaster && !tags.includes('#EXT-X-ENDLIST')) return
      const variants = isMaster ? hlsVideoVariants(raw, resolvedUrl) : undefined
      const filtered = !isMaster && filterAds ? filterPlaylist(raw, resolvedUrl) : undefined
      const text = filtered?.text ?? raw
      const entry: PrefetchedPlaylist = {
        url: resolvedUrl, text, removed: filtered?.removed ?? [],
        variants,
        firstSegmentUrl: isMaster ? undefined : firstWholeSegment(text, resolvedUrl),
      }
      playlistCache.set(key, entry)
      return entry
    })
  } catch {
    return undefined
  }
}

export function joinPlaylistPrefetch(key: string, signal: AbortSignal) {
  return joinRequest<PrefetchedPlaylist | undefined>(key, signal)
}
