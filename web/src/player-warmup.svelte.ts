import { webUrl } from './api.ts'
import type PlayerComponent from './Player.svelte'

export function playerWarmup() {
  let Player = $state<typeof PlayerComponent>()
  let playerLoadFailed = $state(false)
  let playerModulePromise: Promise<typeof import('./Player.svelte')> | undefined
  const preconnectedOrigins = new Set<string>()
  let activeWarmup: { targetUrl: string; filterAds: boolean; controller: AbortController } | undefined

  function preload() {
    playerModulePromise ??= import('./Player.svelte').catch(error => {
      playerModulePromise = undefined
      throw error
    })
    void playerModulePromise.catch(() => {})
    void import('./hls-prefetch-playlist.ts').catch(() => {})
  }

  function load(currentRouteId: () => string, expectedId: string) {
    if (Player) return
    playerLoadFailed = false
    preload()
    void playerModulePromise!.then(module => { Player = module.default }).catch(() => {
      if (currentRouteId() === expectedId) playerLoadFailed = true
    })
  }

  function preheatEpisode(rawUrl: string, filterAds: boolean, signal: AbortSignal) {
    const targetUrl = webUrl(rawUrl)
    if (!targetUrl) return
    try {
      const origin = new URL(targetUrl).origin
      if (origin && origin !== location.origin && !preconnectedOrigins.has(origin) && preconnectedOrigins.size < 4) {
        preconnectedOrigins.add(origin)
        const link = document.createElement('link')
        link.rel = 'preconnect'
        link.crossOrigin = 'anonymous'
        link.href = origin
        document.head.appendChild(link)
      }
      if (/\.m3u8$/i.test(new URL(targetUrl).pathname)) {
        void import('./hls-prefetch-playlist.ts').then(mod => mod.prefetchPlaylist(targetUrl, filterAds, signal)).catch(() => {})
      }
    } catch { }
  }

  function stop() {
    activeWarmup?.controller.abort()
    activeWarmup = undefined
  }

  function sync(rawUrl: string | undefined, playUrl: string, filterAds: boolean) {
    const targetUrl = rawUrl ? webUrl(rawUrl) : ''
    if (targetUrl) {
      if (activeWarmup && activeWarmup.targetUrl === targetUrl && activeWarmup.filterAds === filterAds && !activeWarmup.controller.signal.aborted) {
        return
      }
      stop()
      const controller = new AbortController()
      activeWarmup = { targetUrl, filterAds, controller }
      preheatEpisode(rawUrl!, filterAds, controller.signal)
      return
    }
    if (playUrl && activeWarmup && activeWarmup.targetUrl === playUrl && activeWarmup.filterAds === filterAds) return
    stop()
  }

  return {
    get Player() { return Player },
    get loadFailed() { return playerLoadFailed },
    preload,
    load,
    sync,
    stop,
  }
}
