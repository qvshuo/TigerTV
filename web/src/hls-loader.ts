import Hls, { type HlsConfig, type LoaderCallbacks, type LoaderConfiguration, type PlaylistLoaderContext } from 'hls.js'
import productDefaults from '../../shared/product-defaults.json' with { type: 'json' }
import { filterPlaylist, type Interval } from './hls.ts'
import {
  cachedRemovedIntervals, getCachedPlaylist, hlsVideoVariants, joinPlaylistPrefetch,
  playlistCache, playlistCacheKey, prefetchPlaylist, prefetchTimeoutMs, type PrefetchedPlaylist,
} from './hls-prefetch-playlist.ts'

export { cachedRemovedIntervals, hlsVideoVariants, prefetchPlaylist, type PrefetchedPlaylist }

export function rateAwareAbr(playbackRate: number) {
  const scale = Math.max(1, playbackRate)
  return {
    abrBandWidthFactor: Hls.DefaultConfig.abrBandWidthFactor / scale,
    abrBandWidthUpFactor: Hls.DefaultConfig.abrBandWidthUpFactor / scale,
  }
}

export function playlistLoader(publish: (intervals: Interval[]) => void, filterAds = productDefaults.filterAds) {
  let variants = new Map<string, boolean>()
  const timelines = new Map<string, Interval[]>()
  let activeVariant: string | undefined
  function newManifest(next: Map<string, boolean>, intervals: Interval[]) {
    variants = next
    timelines.clear()
    activeVariant = undefined
    publish(intervals)
  }
  // The stock loader also handles the playlist-specific context fields.
  const Base = Hls.DefaultConfig.loader as NonNullable<HlsConfig['pLoader']>
  const pLoader = class extends Base {
    private manifest?: AbortController

    override abort() {
      this.manifest?.abort()
      super.abort()
    }

    override destroy() {
      this.manifest?.abort()
      super.destroy()
    }

    load(context: PlaylistLoaderContext, config: LoaderConfiguration, callbacks: LoaderCallbacks<PlaylistLoaderContext>) {
      const type = context.type
      this.manifest?.abort()
      if (type !== 'manifest') return this.loadUncached(context, config, callbacks)
      const { signal } = this.manifest = new AbortController()
      const key = playlistCacheKey(context.url, filterAds)
      const deliver = (cached?: PrefetchedPlaylist) => {
        if (signal.aborted) return
        if (!cached) return this.loadUncached(context, config, callbacks)
        if (playlistCache.get(key) === cached) playlistCache.delete(key)
        newManifest(cached.variants ?? new Map(), cached.removed)
        const now = performance.now()
        this.stats.loading.start = this.stats.loading.first = this.stats.loading.end = now
        this.stats.loaded = this.stats.total = cached.text.length
        callbacks.onSuccess({ url: cached.url, data: cached.text }, this.stats, context, null)
      }
      const hit = getCachedPlaylist(context.url, filterAds)
      if (hit) {
        playlistCache.delete(key)
        queueMicrotask(() => deliver(hit))
        return
      }
      const { maxTimeToFirstByteMs, maxLoadTimeMs } = config.loadPolicy
      if (Math.min(maxTimeToFirstByteMs, maxLoadTimeMs) >= prefetchTimeoutMs) {
        const pending = joinPlaylistPrefetch(key, signal)
        if (pending) {
          void pending.then(deliver, () => deliver())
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
          const variant = type === 'level' ? variants.get(ctx.url) : undefined
          if (type === 'manifest' || variant !== undefined) {
            const filtered = filterAds && playlist && variant !== false ? filterPlaylist(playlist, url) : undefined
            const intervals = filtered?.removed ?? []
            if (variant !== undefined) {
              timelines.set(ctx.url, intervals)
              activeVariant ??= ctx.url
            }
            if (type === 'manifest') newManifest(playlist ? hlsVideoVariants(playlist, url) : new Map(), intervals)
            else if (activeVariant === ctx.url) publish(intervals)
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
