import danmakuRules from '../../shared/danmaku-selection.json' with { type: 'json' }
import heuristics from '../../shared/hls-heuristics.json' with { type: 'json' }
import productDefaults from '../../shared/product-defaults.json' with { type: 'json' }
import type { HlsJsVideoElement } from '@videojs/html/media/hlsjs-video'
import { webUrl, type Episode } from './api.ts'
import { effectiveTime, originalTime, type Interval } from './hls.ts'
import {
  getPosition, getSpeed, getVolume, recordStarted,
  savePosition, saveSpeed, saveVolume, type PlaybackOptions, type Selection, type Settings,
} from './storage.ts'

export type Media = HTMLVideoElement | HlsJsVideoElement

export type PlaybackControllerCallbacks = {
  mount: HTMLElement
  overlay: HTMLElement
  selection: Selection
  episode: Episode
  playbackEpisodes: Episode[]
  settings: Settings
  priorOptions?: PlaybackOptions
  resumePosition?: number
  danmakuEnabled: () => boolean
  autoNextEnabled: () => boolean
  onMediaChange: (media: Media | undefined) => void
  onDuration: (duration: number) => void
  onVolume: (volume: number, muted: boolean) => void
  onFirstFrame: (ready: boolean) => void
  onBuffering: (buffering: boolean) => void
  onWakeDanmaku: (reset?: boolean) => void
  onFontSize: (size: number) => void
  onFail: () => void
  onAutoplayBlocked: (blocked: boolean) => void
  onReplay: () => void
  onPreheatNext: (url: string) => void
  onCancelNextPreheat: () => void
  onSelectEpisode: (index: number, options?: PlaybackOptions) => void
}

export function startPlaybackController(cb: PlaybackControllerCallbacks) {
  const { selection, episode, playbackEpisodes, settings, priorOptions, mount, overlay } = cb
  const url = webUrl(episode.url)
  cb.onDuration(0)
  let livePosition = cb.resumePosition ?? getPosition(selection)
  if (!url) {
    cb.onFail()
    return { close: () => livePosition }
  }

  let speed = getSpeed(selection.work.id, settings.rememberSpeed)
  const volumeSettings = priorOptions ?? getVolume(settings.rememberVolume)
  let volume = volumeSettings.volume
  let muted = volumeSettings.muted
  cb.onVolume(volume, muted)

  const hls = /\.m3u8$/i.test(new URL(url).pathname)
  let nativeFallback = false
  const lifetime = new AbortController()
  let attemptedPlay = false
  let phase: 'preparing' | 'playing' | 'ended' | 'failed' = 'preparing'
  let completed = false
  let recordedStart = false
  let lastSaved = livePosition
  let removed: Interval[] = []
  let activeMedia: Media | undefined
  let cleanupMedia: (() => void) | undefined

  const release = () => {
    if (lifetime.signal.aborted) return livePosition
    cleanupMedia?.()
    lifetime.abort()
    activeMedia = undefined
    cb.onMediaChange(undefined)
    return livePosition
  }

  let hlsLoader: typeof import('./hls-loader.ts').playlistLoader | undefined
  let rateAwareAbr: typeof import('./hls-loader.ts').rateAwareAbr | undefined
  let cachedIntervals: typeof import('./hls-prefetch-playlist.ts').cachedRemovedIntervals | undefined
  let prefetch: typeof import('./hls-prefetch.ts').fragmentLoader | undefined

  const install = () => {
    const el = hls && !nativeFallback
      ? document.createElement('hlsjs-video') as HlsJsVideoElement
      : document.createElement('video')
    activeMedia = el
    cb.onMediaChange(el)
    cb.onAutoplayBlocked(false)
    cb.onFirstFrame(false)
    cb.onBuffering(true)
    cb.onWakeDanmaku(true)
    const events = new AbortController()

    function save() {
      if (phase !== 'playing' || el.seeking || !Number.isFinite(el.currentTime)) return
      livePosition = originalTime(el.currentTime, removed)
      if (lastSaved !== livePosition) {
        const progress = livePosition === 0 ? 0
          : Number.isFinite(el.duration) && el.duration > 0
            ? Math.min(100, Math.max(0, Math.floor(el.currentTime / el.duration * 100)))
            : undefined
        savePosition(selection, livePosition, progress)
        lastSaved = livePosition
      }
    }

    function tick() {
      save()
      if (!cb.autoNextEnabled()) {
        cb.onCancelNextPreheat()
        return
      }
      if (phase !== 'playing' || el.seeking) return
      const remaining = Number.isFinite(el.duration) && el.duration > 0 ? el.duration - el.currentTime : Infinity
      if (remaining <= heuristics.nextPreheatRemainingSeconds) {
        const ranges = el.buffered
        if (!ranges) return
        let bufferedAhead = false
        for (let index = 0; index < ranges.length; index++) {
          if (ranges.start(index) <= el.currentTime &&
            (ranges.end(index) >= el.duration - heuristics.nextPreheatEndMarginSeconds ||
              ranges.end(index) - el.currentTime >= heuristics.nextPreheatAheadSeconds)) {
            bufferedAhead = true
            break
          }
        }
        if (!bufferedAhead) return
        const nextEp = playbackEpisodes[selection.index + 1]
        const nextUrl = nextEp ? webUrl(nextEp.url) : ''
        if (nextUrl && /\.m3u8$/i.test(new URL(nextUrl).pathname)) {
          cb.onPreheatNext(nextUrl)
        }
      }
    }

    const on = (name: string, handler: EventListener) => el.addEventListener(name, handler, { signal: events.signal })
    let waitingForFrame = false
    let hasFrame = false
    function firstFrame() {
      if (hasFrame || waitingForFrame || el.videoHeight <= 0) return
      const video = el instanceof HTMLVideoElement ? el : el.engine?.media
      if (video instanceof HTMLVideoElement && video.requestVideoFrameCallback) {
        waitingForFrame = true
        const callback = video.requestVideoFrameCallback(() => {
          if (!events.signal.aborted) {
            hasFrame = true
            cb.onFirstFrame(true)
          }
        })
        events.signal.addEventListener('abort', () => video.cancelVideoFrameCallback(callback), { once: true })
      } else {
        hasFrame = true
        cb.onFirstFrame(true)
      }
    }
    for (const event of ['loadeddata', 'playing']) on(event, firstFrame)

    let currentFontSize = 0
    const placeDanmaku = () => {
      const width = el.clientWidth
      const height = el.clientHeight
      const aspect = el.videoWidth > 0 && el.videoHeight > 0 ? el.videoWidth / el.videoHeight : width / height
      if (!width || !height || !Number.isFinite(aspect) || aspect <= 0) return
      const contentWidth = Math.min(width, height * aspect)
      const contentHeight = Math.min(height, width / aspect)
      overlay.style.width = `${contentWidth}px`
      overlay.style.blockSize = `${Math.min(contentHeight, Math.ceil(danmakuRules.render.fontSizeWeb * danmakuRules.render.lineHeight * danmakuRules.render.lanes) + 1)}px`
      overlay.style.left = `${(width - contentWidth) / 2}px`
      overlay.style.top = `${(height - contentHeight) / 2}px`
      const fontSize = danmakuRules.render.fontSizeWeb
      if (fontSize !== currentFontSize) {
        currentFontSize = fontSize
        cb.onFontSize(fontSize)
        cb.onWakeDanmaku(true)
      }
    }
    const layout = new ResizeObserver(placeDanmaku)
    layout.observe(el)
    layout.observe(mount)
    on('resize', placeDanmaku)
    window.visualViewport?.addEventListener('resize', placeDanmaku, { signal: events.signal })
    for (const event of ['waiting', 'seeking']) {
      on(event, () => {
        if (event === 'seeking') cb.onCancelNextPreheat()
        cb.onBuffering(true)
        cb.onWakeDanmaku(event === 'seeking')
      })
    }
    for (const event of ['pause', 'ratechange', 'ended', 'loadeddata']) on(event, () => cb.onWakeDanmaku())

    let boundFilter = false
    let restoring = false
    let clampPrestarted = false
    const filtering = el instanceof HTMLVideoElement ? undefined : hlsLoader?.(intervals => {
      if (!lifetime.signal.aborted && !events.signal.aborted && activeMedia === el) {
        const changed = removed.length !== intervals.length ||
          removed.some(({ start, end }, index) => start !== intervals[index].start || end !== intervals[index].end)
        removed = intervals
        if (changed) cb.onWakeDanmaku(true)
      }
    }, settings.filterAds)

    on('loadedmetadata', () => {
      if (!boundFilter && filtering && settings.filterAds && !(el instanceof HTMLVideoElement) && el.engine) {
        boundFilter = true
        events.signal.addEventListener('abort', filtering.bind(el.engine), { once: true })
      }
      placeDanmaku()
      if (restoring) {
        restoring = false
        const resume = effectiveTime(livePosition, removed)
        const target = Number.isFinite(el.duration) && el.duration > 0 && resume >= el.duration ? 0 : resume
        if (Math.abs(el.currentTime - target) > 0.25) el.currentTime = target
      } else if (clampPrestarted) {
        clampPrestarted = false
        if (Number.isFinite(el.duration) && el.duration > 0 && el.currentTime >= el.duration) el.currentTime = 0
      }
      cb.onDuration(Number.isFinite(el.duration) ? el.duration : 0)
      el.playbackRate = speed
      if (!attemptedPlay) void el.play().catch(error => {
        if (!events.signal.aborted && error instanceof DOMException && error.name === 'NotAllowedError') {
          cb.onBuffering(false)
          cb.onAutoplayBlocked(true)
        }
      })
      attemptedPlay = true
    })
    on('durationchange', () => { cb.onDuration(Number.isFinite(el.duration) ? el.duration : 0) })
    on('play', () => {
      if (phase === 'ended' && (el.ended || el.currentTime < 0.1)) cb.onReplay()
    })
    on('playing', () => {
      if (lifetime.signal.aborted || phase === 'failed') return
      cb.onBuffering(false)
      cb.onWakeDanmaku()
      cb.onAutoplayBlocked(false)
      if (phase === 'preparing') phase = 'playing'
      if (!recordedStart) { recordedStart = true; recordStarted(selection) }
    })
    on('pause', save)
    on('seeked', () => {
      cb.onBuffering(el.readyState < 3)
      cb.onWakeDanmaku(true)
      if (phase === 'ended' && !el.ended) phase = 'playing'
      save()
    })
    on('ratechange', () => {
      if (el.playbackRate === speed) return
      speed = el.playbackRate
      el.defaultPlaybackRate = speed
      if (!(el instanceof HTMLVideoElement) && el.engine && rateAwareAbr) {
        Object.assign(el.engine.config, rateAwareAbr(speed))
      }
      saveSpeed(selection.work.id, speed, settings.rememberSpeed)
    })
    on('volumechange', () => {
      volume = el.volume
      muted = el.muted
      cb.onVolume(volume, muted)
      saveVolume(volume, muted, settings.rememberVolume)
    })
    on('ended', () => {
      if (lifetime.signal.aborted || phase !== 'playing' || el.seeking) return
      phase = 'ended'
      livePosition = 0
      savePosition(selection, 0, 100)
      lastSaved = 0
      const advance = !completed && cb.autoNextEnabled() && playbackEpisodes[selection.index + 1]
      completed = true
      if (advance) {
        cb.onSelectEpisode(selection.index + 1, {
          volume: el.volume, muted: el.muted, danmakuEnabled: cb.danmakuEnabled(),
        })
      } else cb.onCancelNextPreheat()
    })
    on('error', () => {
      if (lifetime.signal.aborted || phase === 'failed' || phase === 'ended') return
      cb.onCancelNextPreheat()
      save()
      if (!(el instanceof HTMLVideoElement) && el.engineName === 'hlsjs' &&
        document.createElement('video').canPlayType('application/vnd.apple.mpegurl')) {
        cleanupMedia?.()
        nativeFallback = true
        attemptedPlay = false
        phase = 'preparing'
        removed = []
        install()
        return
      }
      phase = 'failed'
      cb.onFail()
      release()
    })

    const visibility = () => {
      if (document.hidden) {
        cb.onCancelNextPreheat()
        save()
      }
    }
    document.addEventListener('visibilitychange', visibility, { signal: events.signal })
    window.addEventListener('pagehide', save, { signal: events.signal })
    const timer = window.setInterval(tick, 5000)

    cleanupMedia = () => {
      if (events.signal.aborted) return
      save()
      events.abort()
      hasFrame = false
      cb.onFirstFrame(false)
      layout.disconnect()
      cb.onBuffering(true)
      cb.onWakeDanmaku(true)
      window.clearInterval(timer)
      el.pause()
      if (el instanceof HTMLVideoElement) {
        el.removeAttribute('src')
        el.load()
      }
      el.remove()
    }

    el.setAttribute('playsinline', '')
    el.setAttribute('preload', 'auto')
    mount.insertBefore(el, overlay)
    placeDanmaku()
    el.volume = volume
    el.muted = muted
    el.defaultPlaybackRate = speed
    el.playbackRate = speed
    if (el instanceof HTMLVideoElement) {
      restoring = livePosition > 0
      el.src = url
    } else {
      const cachedRemoved = settings.filterAds ? cachedIntervals?.(url, true) : undefined
      let startPosition = -1
      if (!settings.filterAds) {
        if (livePosition > 0) {
          startPosition = livePosition
          clampPrestarted = true
        }
      } else if (cachedRemoved !== undefined) {
        if (cachedRemoved.length) removed = cachedRemoved
        if (livePosition > 0) {
          startPosition = effectiveTime(livePosition, cachedRemoved)
          clampPrestarted = startPosition > 0
        }
      } else if (livePosition > 0) {
        startPosition = 0
        restoring = true
      }
      el.source = {
        src: url, type: 'application/vnd.apple.mpegurl', preferPlayback: 'mse',
        engine: { hlsJs: {
          startPosition,
          maxBufferLength: productDefaults.forwardBufferSeconds,
          maxBufferSize: 150 * 1000 * 1000,
          backBufferLength: 30,
          ...rateAwareAbr?.(speed),
          pLoader: filtering?.pLoader,
          fLoader: prefetch?.(() => el.engine, el, events.signal),
        } },
      }
    }
  }

  if (hls) {
    void Promise.all([
      import('@videojs/html/media/hlsjs-video'),
      import('./hls-loader.ts'),
      import('./hls-prefetch.ts'),
      import('./hls-prefetch-playlist.ts'),
    ]).then(([, loaderMod, fragments, prefetchPlaylistMod]) => {
      if (lifetime.signal.aborted) return
      hlsLoader = loaderMod.playlistLoader
      rateAwareAbr = loaderMod.rateAwareAbr
      cachedIntervals = prefetchPlaylistMod.cachedRemovedIntervals
      prefetch = fragments.fragmentLoader
      install()
    }).catch(() => {
      if (lifetime.signal.aborted) return
      nativeFallback = true
      install()
    })
  } else {
    install()
  }

  return { close: release }
}
