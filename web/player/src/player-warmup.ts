import { webUrl } from './api.ts'

export function playerWarmup(changed: () => void) {
  let Player: typeof import('./player.js').default | undefined
  let playerLoadFailed = false
  let playerModulePromise: Promise<typeof import('./player.js')> | undefined
  const preconnectedOrigins = new Set<string>()
  let activeWarmup: { targetUrl: string; controller: AbortController } | undefined

  function preload() {
    playerModulePromise ??= import('./player.js').catch(error => {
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
    void playerModulePromise!.then(module => { Player = module.default; changed() }).catch(() => {
      if (currentRouteId() === expectedId) {
        playerLoadFailed = true
        changed()
      }
    })
  }

  function preheatEpisode(rawUrl: string, signal: AbortSignal) {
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
        void import('./hls-prefetch-playlist.ts').then(mod => mod.prefetchPlaylist(targetUrl, signal)).catch(() => {})
      }
    } catch { }
  }

  function stop() {
    activeWarmup?.controller.abort()
    activeWarmup = undefined
  }

  function sync(rawUrl: string | undefined, playUrl: string) {
    const targetUrl = rawUrl ? webUrl(rawUrl) : ''
    if (targetUrl) {
      if (activeWarmup && activeWarmup.targetUrl === targetUrl && !activeWarmup.controller.signal.aborted) {
        return
      }
      stop()
      const controller = new AbortController()
      activeWarmup = { targetUrl, controller }
      preheatEpisode(rawUrl!, controller.signal)
      return
    }
    if (playUrl && activeWarmup && activeWarmup.targetUrl === playUrl) return
    stop()
  }

  return {
    get Player() { return Player },
    get loadFailed() { return playerLoadFailed },
    preload,
    load,
    sync,
  }
}
