<script lang="ts">
  import { untrack } from 'svelte'
  import danmakuRules from '../../../shared/danmaku-selection.json' with { type: 'json' }
  import './player-skin.ts'
  import type { TigerVideoPlayer, TigerVideoSkin } from './player-skin.ts'
  import '@videojs/html/i18n'
  import '@videojs/html/i18n/locales/zh-CN/register'
  import { webUrl } from './api.ts'
  import { displaySourceName, type Episode } from '../../common/catalog.ts'
  import type { PlaybackOptions, Selection, Settings } from './storage.ts'
  import { drawComments } from './danmaku/canvas.ts'
  import { danmakuSession } from './danmaku/session.svelte.ts'
  import { startPlaybackController, type Media } from './playback-controller.ts'
  import ChoicePicker from '../../ui/ChoicePicker.svelte'

  let { selection, episode, nextEpisode, settings, danmakuServer, onBack, onChooseSource, onDanmakuSettings, playbackEpisodes, onSelectEpisode, onAdvance, onFallbackSource, onPlaybackStarted, inherited, resumeAt }:
    { selection: Selection; episode: Episode; nextEpisode?: Episode; settings: Settings; danmakuServer: string; onBack: () => void; onChooseSource: () => void; playbackEpisodes: Episode[];
      onDanmakuSettings: (trigger: HTMLElement) => void; onSelectEpisode: (index: number, options?: PlaybackOptions) => void;
      onAdvance: (selection: Selection, options: PlaybackOptions) => void
      onFallbackSource: (selection: Selection, signal: AbortSignal, position: number) => Promise<boolean>;
      onPlaybackStarted?: (selection: Selection, firstFrameMs: number) => void;
      inherited?: PlaybackOptions; resumeAt?: number } = $props()

  let container = $state<TigerVideoSkin>()
  let player = $state<TigerVideoPlayer>()
  let danmakuLayer = $state<HTMLDivElement>()
  let canvas = $state<HTMLCanvasElement>()
  let dialog = $state<HTMLDialogElement>()
  let episodeDialog = $state<HTMLDialogElement>()
  let danmakuTrigger = $state<HTMLButtonElement>()
  let danmakuInput = $state<HTMLInputElement>()
  let retryButton = $state<HTMLButtonElement>()

  let danmakuPickerOpen = $state(false)
  let hasVideoFrame = $state(false)
  let restart = $state.raw<{ selection: Selection; position: number }>()
  let playbackNotice = $state<'failed' | 'switching' | 'autoplay-blocked'>()

  let media: Media | undefined
  let duration = 0
  let volume = 1
  let muted = false
  let buffering = true
  let danmakuFontSize = 0
  let danmakuBounds: { width: number; height: number } | undefined
  let activeAttempt: { close(): number } | undefined
  let nextPreheat: { url: string; controller: AbortController } | undefined
  let wakeDanmaku: (reset?: boolean) => void = () => {}
  let fullscreenExitedAt = -Infinity

  const danmaku = danmakuSession(
    () => selection, () => danmakuServer, () => inherited?.danmakuEnabled,
    () => Boolean(dialog?.open), () => dialog?.close(),
    () => settings.autoNext ? nextEpisode?.name : undefined,
  )
  const danmakuStatus = $derived(hasVideoFrame && danmaku.enabled && !danmakuPickerOpen && !danmaku.track
    ? danmaku.status : undefined)

  $effect(() => {
    if (!danmakuStatus?.transient) return
    const timer = window.setTimeout(danmaku.clearStatus, danmakuRules.render.statusDurationMs)
    return () => window.clearTimeout(timer)
  })
  $effect(() => {
    if (playbackNotice === 'failed' || playbackNotice === 'autoplay-blocked') {
      if (document.fullscreenElement) void document.exitFullscreen().catch(() => {})
      else if (player?.store?.isFullscreen) void player.store.exitFullscreen().catch(() => {})
      retryButton?.focus()
    }
  })
  $effect(() => {
    if (!settings.autoNext) cancelNextPreheat()
  })
  $effect(() => () => cancelNextPreheat())

  function fullscreenChanged() {
    if (!document.fullscreenElement) fullscreenExitedAt = performance.now()
  }
  function toggle() {
    if (!media) return
    if (media.paused) void media.play().catch(() => {})
    else media.pause()
  }
  function seek(time: number) {
    if (media && duration > 0) media.currentTime = Math.max(0, Math.min(Math.max(0, duration - 1), time))
  }
  function changeVolume(value: number, mute = value === 0) {
    if (!media) return
    media.volume = Math.max(0, Math.min(1, value))
    media.muted = mute
    volume = media.volume
    muted = media.muted
  }
  function cancelNextPreheat() {
    if (!nextPreheat) return
    nextPreheat.controller.abort()
    nextPreheat = undefined
    void import('./hls-prefetch.ts').then(mod => mod.clearWarmedSegment()).catch(() => {})
  }
  function preheatNext(nextUrl: string) {
    if (nextPreheat && nextPreheat.url === nextUrl && !nextPreheat.controller.signal.aborted) {
      return
    }
    cancelNextPreheat()
    const controller = new AbortController()
    nextPreheat = { url: nextUrl, controller }
    void Promise.all([import('./hls-prefetch-playlist.ts'), import('./hls-prefetch.ts')]).then(([playlistMod, fragMod]) => {
      if (controller.signal.aborted) return
      return playlistMod.prefetchPlaylist(nextUrl, controller.signal).then(entry => {
        if (!controller.signal.aborted && entry?.firstSegmentUrl) fragMod.warmSegment(entry.firstSegmentUrl, controller.signal)
      })
    }).catch(() => {})
  }
  function exit(action: () => void) {
    if (player?.store?.isFullscreen && !document.fullscreenElement) {
      void player.store.exitFullscreen().catch(() => {})
    }
    cancelNextPreheat()
    closeAttempt()
    action()
  }
  export function closeAttempt() { activeAttempt?.close() }
  function restartPlayback(position?: number) {
    const saved = activeAttempt?.close()
    restart = { selection, position: position ?? saved ?? 0 }
  }
  function showEpisodePicker() {
    episodeDialog?.showModal()
    const current = episodeDialog?.querySelector<HTMLButtonElement>('[aria-current="true"]')
    current?.focus({ preventScroll: true })
    current?.scrollIntoView({ block: 'center' })
  }
  function shortcut(event: KeyboardEvent) {
    if (event.defaultPrevented || event.isComposing || event.altKey || event.ctrlKey || event.metaKey || document.querySelector(':modal, :popover-open')) return
    if (playbackNotice === 'failed' && event.key !== 'Escape') return
    const target = event.composedPath()[0]
    if (target instanceof Element && target.closest('input, textarea, select, [contenteditable]:not([contenteditable="false"])')) return
    if (event.key === ' ' && target instanceof Element && target.closest('button, a, [role=button]')) return
    if (event.key !== 'Escape' && container && event.composedPath().includes(container)) return
    const store = player?.store
    switch (event.key.toLowerCase()) {
      case ' ':
        if (!event.repeat) toggle()
        break
      case 'arrowleft': seek((media?.currentTime ?? 0) - 10); break
      case 'arrowright': seek((media?.currentTime ?? 0) + 10); break
      case 'arrowup': changeVolume(volume + 0.05, false); break
      case 'arrowdown': changeVolume(volume - 0.05, volume <= 0.05); break
      case 'f':
        if (!event.repeat && store) void (store.isFullscreen ? store.exitFullscreen() : store.requestFullscreen()).catch(() => {})
        break
      case 'escape':
        if (document.fullscreenElement || store?.isFullscreen) {
          void (document.fullscreenElement ? document.exitFullscreen() : store?.exitFullscreen())?.catch(() => {})
        } else if (!event.repeat && performance.now() - fullscreenExitedAt > 100) exit(onBack)
        break
      default: return
    }
    event.preventDefault()
  }
  function seekSliderShortcut(event: KeyboardEvent) {
    if (event.defaultPrevented || event.isComposing || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return
    if (!event.composedPath().some(target => target instanceof Element && target.localName === 'media-time-slider')) return
    if (event.key !== 'ArrowLeft' && event.key !== 'ArrowRight') return
    seek((media?.currentTime ?? 0) + (event.key === 'ArrowLeft' ? -10 : 10))
    event.preventDefault()
    event.stopPropagation()
  }

  $effect(() => {
    const session = selection
    const requested = restart
    const ep = episode
    const mount = container
    const overlay = danmakuLayer
    const priorOptions = inherited
    if (!mount || !overlay) return
    const activeUrl = webUrl(ep.url)
    if (nextPreheat && nextPreheat.url !== activeUrl) {
      cancelNextPreheat()
    }
    playbackNotice = undefined
    const abort = new AbortController()
    const { signal } = abort
    const options = untrack(() => ({ ...settings }))
    function fail() {
      if (!signal.aborted && selection === session && restart === requested) playbackNotice = 'failed'
    }
    async function fallback(position: number) {
      if (signal.aborted || selection !== session || restart !== requested) return
      playbackNotice = 'switching'
      try {
        if (!await onFallbackSource(session, signal, position)) fail()
      } catch {
        fail()
      }
    }
    const startedAt = performance.now()
    let reportedStart = false
    const controller = startPlaybackController({
      mount,
      overlay,
      selection: session,
      episode: ep,
      nextEpisode,
      settings: options,
      priorOptions,
      resumePosition: requested?.selection === session ? requested.position : resumeAt,
      danmakuEnabled: () => danmaku.enabled,
      autoNextEnabled: () => settings.autoNext,
      onMediaChange: el => {
        media = el
      },
      onDuration: value => { duration = value },
      onVolume: (v, m) => { volume = v; muted = m },
      onFirstFrame: ready => {
        hasVideoFrame = ready
        if (ready && !reportedStart && !signal.aborted) {
          reportedStart = true
          onPlaybackStarted?.(session, Math.max(1, Math.round(performance.now() - startedAt)))
        }
      },
      onBuffering: state => { buffering = state },
      onWakeDanmaku: seekReset => { wakeDanmaku(seekReset) },
      onFontSize: (size, bounds) => { danmakuFontSize = size; danmakuBounds = bounds },
      onFail: position => { void fallback(position) },
      onAutoplayBlocked: blocked => {
        if (selection === session && restart === requested) playbackNotice = blocked ? 'autoplay-blocked' : undefined
      },
      onReplay: () => restartPlayback(0),
      onPreheatNext: preheatNext,
      onCancelNextPreheat: cancelNextPreheat,
      onAdvance: options => onAdvance(session, options),
    })
    const attempt = {
      close() {
        abort.abort()
        return controller.close()
      },
    }
    activeAttempt = attempt
    return () => {
      attempt.close()
      if (activeAttempt === attempt) activeAttempt = undefined
    }
  })

  $effect(() => {
    const element = canvas
    if (!element) return
    const selected = danmaku.enabled ? danmaku.track : undefined
    const status = danmakuStatus?.message
    let frame = 0
    let timer = 0
    let reset = false
    function cancelPaint() {
      cancelAnimationFrame(frame)
      window.clearTimeout(timer)
      frame = 0
    }
    function paint() {
      frame = 0
      const el = media
      const time = el?.currentTime ?? 0
      const next = drawComments(element!, selected, time, danmakuFontSize, reset, status, danmakuBounds)
      reset = false
      if (!selected || !el || el.paused || el.seeking || buffering || el.ended) return
      if (next === 0) frame = requestAnimationFrame(paint)
      else if (Number.isFinite(next) && el.playbackRate > 0) timer = window.setTimeout(paint, Math.max(1, (next - time) * 1000 / el.playbackRate))
    }
    wakeDanmaku = (seekReset = false) => {
      reset ||= seekReset
      cancelPaint()
      frame = requestAnimationFrame(paint)
    }
    const resize = new ResizeObserver(() => wakeDanmaku(true))
    resize.observe(element)
    wakeDanmaku()
    return () => {
      resize.disconnect()
      cancelPaint()
      wakeDanmaku = () => {}
    }
  })

  function showDanmakuPicker() {
    danmaku.restoreDanmakuChoice()
    dialog?.showModal()
  }
</script>

<svelte:window onkeydown={shortcut} />
<svelte:document onfullscreenchange={fullscreenChanged} />
<div class="page-actions">
  <button class="quiet" onclick={() => exit(onBack)}>← 返回</button>
</div>
<media-i18n lang="zh-CN"><tiger-video-player bind:this={player}>
  <tiger-video-skin bind:this={container} class="video-surface" onkeydowncapture={seekSliderShortcut}>
    <div class="danmaku-layer" bind:this={danmakuLayer}>
      <canvas bind:this={canvas} class="danmaku" aria-hidden="true"></canvas>
      <p class="sr-only" role="status">{danmakuStatus?.message ?? ''}</p>
    </div>
  </tiger-video-skin>
</tiger-video-player></media-i18n>

{#if playbackNotice === 'failed'}
  <div class="feedback">
    <p role="alert">无法播放</p>
    <button class="primary" bind:this={retryButton} onclick={() => restartPlayback()}>重试</button>
    <button class="quiet" onclick={() => exit(onChooseSource)}>返回选源</button>
  </div>
{:else if playbackNotice === 'switching'}
  <p class="muted work-meta" role="status">正在切换资源…</p>
{:else if playbackNotice === 'autoplay-blocked'}
  <div class="feedback">
    <p role="status">等待开始播放</p>
    <button type="button" class="primary" bind:this={retryButton} onclick={toggle}>播放</button>
  </div>
{/if}

<div class="player-meta">
  <div>
    <h1>{selection.work.display.title}</h1>
    <p class="muted">{[selection.episode || `第 ${selection.index + 1} 集`, displaySourceName(selection.source.site.name)].filter(Boolean).join(' · ')}</p>
  </div>
  <div class="player-actions">
    <button class="quiet" onclick={showEpisodePicker} aria-haspopup="dialog">选集</button>
    <label class="danmaku-toggle">
      <input type="checkbox" role="switch" checked={danmaku.enabled} onchange={event => danmaku.setDanmakuEnabled(event.currentTarget.checked)} />
      弹幕
    </label>
    <button class="quiet" bind:this={danmakuTrigger} onclick={showDanmakuPicker} aria-haspopup="dialog">选择弹幕</button>
  </div>
</div>

<dialog class="episode-dialog" bind:this={episodeDialog} aria-labelledby="playback-episodes-heading">
  <form method="dialog" class="dialog-header">
    <h2 id="playback-episodes-heading">选集</h2>
    <button class="quiet">关闭</button>
  </form>
  <ol class={['episode-grid', 'episode-picker', { wide: playbackEpisodes.some(item => item.name.length > 10) }]} role="list">
    {#each playbackEpisodes as item, index (index)}
      <li>
        <button class="choice" aria-current={index === selection.index ? 'true' : undefined}
          onclick={() => {
            episodeDialog?.close()
            if (index !== selection.index) {
              closeAttempt()
              onSelectEpisode(index, { volume, muted, danmakuEnabled: danmaku.enabled })
            }
          }}>{item.name.trim() || `第 ${index + 1} 集`}</button>
      </li>
    {/each}
  </ol>
</dialog>

<dialog bind:this={dialog} aria-labelledby="danmaku-heading" ontoggle={event => { danmakuPickerOpen = event.newState === 'open' }}>
  <form method="dialog" class="dialog-header">
    <h2 id="danmaku-heading">选择弹幕</h2>
    <button class="quiet">关闭</button>
  </form>
  {#if danmakuServer}
    <form class="search-form" onsubmit={event => {
      event.preventDefault()
      if (!danmaku.keyword.trim()) { danmakuInput?.focus(); return }
      danmaku.search()
    }}>
      <input type="search" aria-label="弹幕作品名" enterkeyhint="search" bind:this={danmakuInput} bind:value={danmaku.keyword} />
      <button class="primary">搜索</button>
    </form>
    {#if danmaku.titles.length}
      <ChoicePicker label="来源" value={danmaku.manualTitle}
        items={danmaku.titles.map(item => ({ id: item.id, label: [item.title, item.source].filter(Boolean).join(' · ') }))}
        onSelect={danmaku.chooseTitle} />
    {/if}
    {#if danmaku.episodes.length}
      <ChoicePicker label="剧集" value={danmaku.manualEpisode}
        items={danmaku.episodes.map(item => ({ id: item.id, label: item.title.trim() || (item.number.trim() ? `第 ${item.number.trim()} 集` : '未命名剧集') }))}
        onSelect={danmaku.chooseEpisode} />
    {/if}
    <p class="muted picker-status" role="status">{danmaku.manualStatus}</p>
  {:else}
    <p class="muted">未设置弹幕服务地址</p>
    <button type="button" class="primary picker-action" onclick={() => {
      dialog?.close()
      if (danmakuTrigger) onDanmakuSettings(danmakuTrigger)
    }}>前往设置</button>
  {/if}
</dialog>
