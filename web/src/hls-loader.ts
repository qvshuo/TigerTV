import Hls, { type HlsConfig, type LoaderCallbacks, type LoaderConfiguration, type PlaylistLoaderContext } from 'hls.js'
import productDefaults from '../../shared/product-defaults.json' with { type: 'json' }
import { filterPlaylist, type Interval } from './hls.ts'
import {
  getCachedPlaylist, hlsVideoVariants, joinPlaylistPrefetch,
  playlistCacheKey, prefetchTimeoutMs, trimPlaylistStart, type PrefetchedPlaylist,
} from './hls-prefetch-playlist.ts'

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
  const aliases = new Map<string, string>()
  let activeVariant: string | undefined
  function newManifest(next: Map<string, boolean>, intervals: Interval[]) {
    variants = next
    timelines.clear()
    aliases.clear()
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
      const canonical = aliases.get(context.url) ?? context.url
      const canUseCache = type === 'manifest' || (type === 'level' && variants.get(canonical) === true)
      if (!canUseCache) return this.loadUncached(context, config, callbacks)
      const { signal } = this.manifest = new AbortController()
      const key = playlistCacheKey(context.url, filterAds)
      const deliver = (cached?: PrefetchedPlaylist) => {
        if (signal.aborted) return
        if (!cached) return this.loadUncached(context, config, callbacks)
        if (type === 'manifest') newManifest(cached.variants ?? new Map(), cached.removed)
        else {
          timelines.set(canonical, cached.removed)
          activeVariant ??= canonical
          if (activeVariant === canonical) publish(cached.removed)
        }
        const now = performance.now()
        this.stats.loading.start = this.stats.loading.first = this.stats.loading.end = now
        this.stats.loaded = this.stats.total = cached.text.length
        callbacks.onSuccess({ url: cached.url, data: cached.text }, this.stats, context, null)
      }
      const hit = getCachedPlaylist(context.url, filterAds)
      if (hit) {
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
          const playlist = typeof raw === 'string' && raw.length <= productDefaults.maxResponseBytes ? trimPlaylistStart(raw) : undefined
          const url = response.url || ctx.url
          if (url !== ctx.url) aliases.set(url, ctx.url)
          const canonical = aliases.get(ctx.url) ?? ctx.url
          const variant = type === 'level' ? variants.get(canonical) : undefined
          if (type === 'manifest' || variant !== undefined) {
            const filtered = filterAds && playlist && variant !== false ? filterPlaylist(playlist, url) : undefined
            const intervals = filtered?.removed ?? []
            if (variant !== undefined) {
              timelines.set(canonical, intervals)
              activeVariant ??= canonical
            }
            if (type === 'manifest') newManifest(playlist ? hlsVideoVariants(playlist, url) : new Map(), intervals)
            else if (activeVariant === canonical) publish(intervals)
            if (filtered) response = { ...response, data: filtered.text }
          }
          callbacks.onSuccess(response, stats, ctx, networkDetails)
        },
      })
    }
  }
  function selectVideoVariant(url: string) {
    const canonical = aliases.get(url) ?? url
    if (!variants.has(canonical)) return
    activeVariant = canonical
    publish(timelines.get(canonical) ?? [])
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
