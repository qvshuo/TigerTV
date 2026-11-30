import Hls, { type HlsConfig, type LoaderCallbacks, type LoaderConfiguration, type PlaylistLoaderContext } from 'hls.js'
import productDefaults from '../../shared/product-defaults.json' with { type: 'json' }
import { readText } from '../common/http.ts'
import { filterPlaylist, type Interval } from './hls.ts'

export type PrefetchedPlaylist = {
  url: string
  text: string
  removed: Interval[]
  isMaster: boolean
  variants?: Map<string, boolean>
  firstSegmentUrl?: string
  expiresAt: number
}

const playlistTtlMs = 120_000
const playlistCache = new Map<string, PrefetchedPlaylist>()
const inFlightPlaylists = new Map<string, Promise<PrefetchedPlaylist | undefined>>()

function playlistCacheKey(url: string, filterAds: boolean) {
  return `${filterAds ? '1' : '0'}:${url}`
}

function getCachedPlaylist(url: string, filterAds: boolean): PrefetchedPlaylist | undefined {
  const key = playlistCacheKey(url, filterAds)
  const entry = playlistCache.get(key)
  if (!entry) return undefined
  playlistCache.delete(key)
  if (entry.expiresAt <= Date.now()) return undefined
  playlistCache.set(key, entry)
  return entry
}

function setCachedPlaylist(url: string, filterAds: boolean, entry: PrefetchedPlaylist) {
  const key = playlistCacheKey(url, filterAds)
  playlistCache.delete(key)
  playlistCache.set(key, entry)
  if (playlistCache.size > 4) playlistCache.delete(playlistCache.keys().next().value!)
}

function firstWholeSegment(text: string, base: string): string | undefined {
  let skipNext = false
  for (const rawLine of text.split(/\r?\n/)) {
    const line = rawLine.trim()
    if (!line) continue
    if (line.startsWith('#')) {
      if (line.startsWith('#EXT-X-BYTERANGE:') || line.startsWith('#EXT-X-MAP:') || line.startsWith('#EXT-X-KEY:')) {
        if (line.startsWith('#EXT-X-BYTERANGE:')) skipNext = true
      }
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
  return getCachedPlaylist(url, filterAds)?.removed
}

export async function prefetchPlaylist(url: string, filterAds: boolean, signal?: AbortSignal): Promise<PrefetchedPlaylist | undefined> {
  if (!/^https?:\/\//i.test(url)) return undefined
  const cached = getCachedPlaylist(url, filterAds)
  if (cached) return cached
  const key = playlistCacheKey(url, filterAds)
  let flight = inFlightPlaylists.get(key)
  if (!flight) {
    flight = (async () => {
      try {
        const timeout = AbortSignal.timeout(8_000)
        const response = await fetch(url, {
          credentials: 'omit',
          referrerPolicy: 'no-referrer',
          signal: timeout,
        })
        const raw = await readText(response)
        const resolvedUrl = response.url || url
        if (!raw.startsWith('#EXTM3U')) return undefined
        const variants = hlsVideoVariants(raw, resolvedUrl)
        const isMaster = variants.size > 0
        const filtered = !isMaster && filterAds ? filterPlaylist(raw, resolvedUrl) : undefined
        const text = filtered?.text ?? raw
        const removed = filtered?.removed ?? []
        const entry: PrefetchedPlaylist = {
          url: resolvedUrl,
          text,
          removed,
          isMaster,
          variants: isMaster ? variants : undefined,
          firstSegmentUrl: isMaster ? undefined : firstWholeSegment(text, resolvedUrl),
          expiresAt: Date.now() + playlistTtlMs,
        }
        setCachedPlaylist(url, filterAds, entry)
        return entry
      } catch {
        return undefined
      } finally {
        inFlightPlaylists.delete(key)
      }
    })()
    inFlightPlaylists.set(key, flight)
  }
  if (!signal) return flight
  if (signal.aborted) return undefined
  return new Promise<PrefetchedPlaylist | undefined>(resolve => {
    const onAbort = () => resolve(undefined)
    signal.addEventListener('abort', onAbort, { once: true })
    void flight.then(result => {
      signal.removeEventListener('abort', onAbort)
      resolve(result)
    })
  })
}

function attributes(line: string) {
  return new Map([...line.slice(line.indexOf(':') + 1).matchAll(/([A-Z0-9-]+)=("[^"]*"|[^,]+)/g)]
    .map(([, key, value]) => [key, value.replace(/^"|"$/g, '')]))
}
const audioCodecs = new Set(['mp4a', 'ac-3', 'ec-3', 'ac-4', 'opus', 'flac', 'alac', 'mp3', 'mha1', 'mhm1'])

export function hlsVideoVariants(text: string, base: string) {
  const lines = text.split(/\r?\n/).filter(Boolean)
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

export function playlistLoader(publish: (intervals: Interval[]) => void, filterAds = productDefaults.filterAds) {
  let variants = new Map<string, boolean>()
  const timelines = new Map<string, Interval[]>()
  let activeVariant: string | undefined
  // The stock loader also handles the playlist-specific context fields.
  const Base = Hls.DefaultConfig.loader as NonNullable<HlsConfig['pLoader']>
  const pLoader = class extends Base {
    private cancelled = false

    override abort() {
      this.cancelled = true
      super.abort()
    }

    override destroy() {
      this.cancelled = true
      super.destroy()
    }

    load(context: PlaylistLoaderContext, config: LoaderConfiguration, callbacks: LoaderCallbacks<PlaylistLoaderContext>) {
      const type = context.type
      this.cancelled = false
      const deliver = (cached: PrefetchedPlaylist) => {
        if (this.cancelled) return
        if (cached.isMaster) {
          variants = new Map(cached.variants)
          timelines.clear()
          activeVariant = undefined
          publish([])
        } else {
          variants = new Map()
          timelines.clear()
          activeVariant = undefined
          publish(cached.removed)
        }
        const now = performance.now()
        this.stats.loading.start = this.stats.loading.first = this.stats.loading.end = now
        this.stats.loaded = this.stats.total = cached.text.length
        callbacks.onSuccess({ url: cached.url, data: cached.text }, this.stats, context, null)
      }
      if (type === 'manifest') {
        const hit = getCachedPlaylist(context.url, filterAds)
        if (hit) {
          playlistCache.delete(playlistCacheKey(context.url, filterAds))
          queueMicrotask(() => deliver(hit))
          return
        }
        const flight = inFlightPlaylists.get(playlistCacheKey(context.url, filterAds))
        if (flight) {
          void flight.then(entry => {
            if (this.cancelled) return
            if (entry) {
              playlistCache.delete(playlistCacheKey(context.url, filterAds))
              deliver(entry)
            } else {
              this.loadUncached(context, config, callbacks)
            }
          })
          return
        }
      }
      this.loadUncached(context, config, callbacks)
    }

    private loadUncached(context: PlaylistLoaderContext, config: LoaderConfiguration, callbacks: LoaderCallbacks<PlaylistLoaderContext>) {
      const type = context.type
      super.load(context, config, {
        ...callbacks,
        onSuccess(response, stats, ctx, networkDetails) {
          const raw = response.data
          const playlist = typeof raw === 'string' && raw.length <= 10 * 1024 * 1024 ? raw : undefined
          const url = response.url || ctx.url
          if (type === 'manifest') {
            variants = playlist ? hlsVideoVariants(playlist, url) : new Map()
            timelines.clear()
            activeVariant = undefined
          }
          const variant = type === 'level' ? variants.get(ctx.url) : undefined
          if (type === 'manifest' || variant !== undefined) {
            const filtered = filterAds && playlist && variant !== false ? filterPlaylist(playlist, url) : undefined
            const intervals = filtered?.removed ?? []
            if (variant !== undefined) {
              timelines.set(ctx.url, intervals)
              activeVariant ??= ctx.url
            }
            if (type === 'manifest' || activeVariant === ctx.url) publish(intervals)
            if (filtered) response = { ...response, data: filtered.text }
          }
          callbacks.onSuccess(response, stats, ctx, networkDetails)
        },
      })
    }
  }
  function selectVideoVariant(url: string) {
    if (!variants.has(url)) return
    activeVariant = url
    publish(timelines.get(url) ?? [])
  }
  function bind(engine: Hls) {
    const switched = (_: typeof Hls.Events.LEVEL_SWITCHED, { level }: { level: number }) => {
      const variant = engine.levels[level]
      if (variant) selectVideoVariant(variant.uri)
    }
    engine.on(Hls.Events.LEVEL_SWITCHED, switched)
    if (engine.currentLevel >= 0) switched(Hls.Events.LEVEL_SWITCHED, { level: engine.currentLevel })
    return () => engine.off(Hls.Events.LEVEL_SWITCHED, switched)
  }
  return { pLoader, bind }
}
