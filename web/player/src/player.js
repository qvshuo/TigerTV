import danmakuRules from '../../../shared/danmaku-selection.json' with { type: 'json' }
import './player-skin.ts'
import '@videojs/html/i18n'
import '@videojs/html/i18n/locales/zh-CN/register'
import { webUrl } from './api.ts'
import { identifyEpisode } from './playback.ts'
import { displaySourceName } from '../../common/catalog.ts'
import { drawComments } from './danmaku/canvas.ts'
import { danmakuSession } from './danmaku/session.ts'
import { startPlaybackController } from './playback-controller.ts'
import { episodeLabel, fillEpisodeGrid } from '../../ui/catalog.js'
import { el, button } from '../../ui/dom.js'
import { choicePicker } from './picker.js'
import { serverForm } from './views/settings.js'

function dialogBox(id, title, ...children) {
  return el('dialog', { 'aria-labelledby': id },
    el('form', { method: 'dialog', class: 'dialog-header' }, el('h2', { id }, title), el('button', 'quiet', '关闭')),
    ...children)
}

export default function createPlayer(main, {
  onBack, onChooseSource, onSelectEpisode, onAdvance, onFallbackSource, onPlaybackStarted, onReplay, onRetry, onSaveServer,
}) {
  let playback, settings, selection, nextEpisode, server, playbackNotice
  let media, danmakuBounds, activeAttempt, nextPreheat, visibleStatus, statusTimer
  let duration = 0
  let volume = 1
  let muted = false
  let buffering = true
  let hasVideoFrame = false
  let danmakuFontSize = 0
  let fullscreenExitedAt = -Infinity
  const lifetime = new AbortController()
  const canvas = el('canvas', { class: 'danmaku', 'aria-hidden': true })
  const statusText = el('p', { class: 'sr-only', role: 'status' })
  const danmakuLayer = el('div', 'danmaku-layer', canvas, statusText)
  const container = el('tiger-video-skin', 'video-surface', danmakuLayer)
  const player = el('tiger-video-player', null, container)
  const stage = el('div', 'player-stage', el('media-i18n', { lang: 'zh-CN' }, player))
  const title = el('h1')
  const subtitle = el('p', 'muted')
  const episodes = el('ol', { class: 'episode-grid episode-picker', role: 'list' })
  const episodeDialog = dialogBox('playback-episodes-heading', '选集', episodes)
  episodeDialog.className = 'episode-dialog'
  const dialog = dialogBox('danmaku-heading', '选择弹幕')
  const danmaku = danmakuSession(changed, () => dialog.open, () => dialog.close(),
    () => settings.autoNext && nextEpisode
      ? identifyEpisode(selection.work, selection.source, { id: selection.line, episodes: playback.episodes }, selection.index + 1)
      : undefined,
    () => duration)
  const toggleInput = el('input', { type: 'checkbox', role: 'switch',
    onchange: () => danmaku.setDanmakuEnabled(toggleInput.checked) })
  const popup = { 'aria-haspopup': 'dialog' }
  const trigger = button('quiet', '选择弹幕', showDanmakuPicker, popup)
  const actions = el('div', 'player-actions', button('quiet', '选集', showEpisodePicker, popup),
    el('label', 'danmaku-toggle', toggleInput, '弹幕'), trigger)
  const meta = el('div', 'player-meta', el('div', null, title, subtitle), actions)
  const address = serverForm('player-server', onSaveServer)
  const serverDialog = dialogBox('player-settings-heading', '弹幕设置', address.form)
  serverDialog.className = 'settings-page'
  serverDialog.onclose = () => {
    address.reset()
    trigger.focus({ preventScroll: true })
  }
  const input = el('input', { type: 'search', 'aria-label': '弹幕作品名', enterkeyhint: 'search',
    oninput: () => { danmaku.keyword = input.value } })
  const form = el('form', { class: 'form-row', onsubmit(event) {
    event.preventDefault()
    if (!input.value.trim()) input.focus()
    else danmaku.search()
  } }, input, el('button', 'primary', '搜索'))
  const sources = choicePicker('danmaku-source', '来源', danmaku.chooseTitle)
  const tracks = choicePicker('danmaku-episode', '剧集', danmaku.chooseEpisode)
  const manual = el('p', { class: 'muted picker-status', role: 'status' })
  dialog.addEventListener('toggle', changed)
  main.replaceChildren(el('div', 'page-actions', button('quiet', '← 返回', () => exit(onBack))),
    stage, meta, episodeDialog, dialog, serverDialog)

  const resize = new ResizeObserver(() => wakeDanmaku(true))
  resize.observe(canvas)
  window.addEventListener('keydown', shortcut, { signal: lifetime.signal })
  document.addEventListener('fullscreenchange', fullscreenChanged, { signal: lifetime.signal })
  container.addEventListener('keydown', seekSliderShortcut, { capture: true })

  function showDanmakuPicker() {
    danmaku.restoreDanmakuChoice()
    input.value = danmaku.keyword
    dialog.showModal()
    changed()
  }

  let pending = false
  function changed() {
    if (pending) return
    pending = true
    queueMicrotask(() => {
      pending = false
      if (lifetime.signal.aborted) return
      toggleInput.checked = danmaku.enabled
      const status = hasVideoFrame && danmaku.enabled && !dialog.open && !danmaku.track ? danmaku.status : undefined
      if (visibleStatus !== status) {
        visibleStatus = status
        statusText.textContent = status?.message ?? ''
        clearTimeout(statusTimer)
        if (status?.transient) statusTimer = setTimeout(danmaku.clearStatus, danmakuRules.render.statusDurationMs)
      }
      wakeDanmaku()
      if (!dialog.open || !server) return
      manual.textContent = danmaku.manualStatus
      sources.update(danmaku.titles.map(item => ({ id: item.id, label: [item.title, item.source].filter(Boolean).join(' · ') })), danmaku.manualTitle)
      tracks.update(danmaku.episodes.map(item => ({
        id: item.id, label: item.title.trim() || (item.number.trim() ? '第 ' + item.number.trim() + ' 集' : '未命名剧集'),
      })), danmaku.manualEpisode)
      if (!danmaku.titles.length) sources.root.remove()
      else if (!sources.root.isConnected) form.after(sources.root)
      if (!danmaku.episodes.length) tracks.root.remove()
      else if (!tracks.root.isConnected) manual.before(tracks.root)
    })
  }

  let feedback
  function notice(kind) {
    if (playbackNotice === kind) return
    playbackNotice = kind
    const focused = document.activeElement
    const focusPlayback = focused === document.body || focused === main || stage.contains(focused)
    if (feedback?.contains(focused) && !kind) main.focus({ preventScroll: true })
    feedback?.remove()
    container.inert = kind === 'failed' || kind === 'retrying' || kind === 'autoplay-blocked'
    if (!kind) return
    if (kind === 'switching' || kind === 'retrying') {
      feedback = el('p', { class: 'muted work-meta', role: 'status' }, kind === 'retrying' ? '正在重试…' : '正在切换资源…')
      meta.before(feedback)
      return
    }
    const failed = kind === 'failed'
    const retry = button('primary', failed ? '重试' : '播放', failed ? retryPlayback : toggle)
    feedback = el('div', 'feedback', el('p', { role: failed ? 'alert' : 'status' }, failed ? '无法播放' : '等待开始播放'),
      retry, failed && button('quiet', '返回选源', () => exit(onChooseSource)))
    stage.append(feedback)
    if (document.fullscreenElement) void document.exitFullscreen().catch(() => {})
    else if (player.store?.isFullscreen) void player.store.exitFullscreen().catch(() => {})
    if (focusPlayback && !document.querySelector(':modal, :popover-open')) retry.focus({ preventScroll: true })
  }

  function fullscreenChanged() {
    if (!document.fullscreenElement) fullscreenExitedAt = performance.now()
  }
  function toggle() {
    if (!media) return
    if (media.paused) void media.play().catch(() => {})
    else media.pause()
  }
  function seek(time) {
    if (media && duration > 0) media.currentTime = Math.max(0, Math.min(Math.max(0, duration - 1), time))
  }
  function changeVolume(value, mute = value === 0) {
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
  }
  function preheatNext(nextUrl) {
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
  function exit(action) {
    if (player?.store?.isFullscreen && !document.fullscreenElement) {
      void player.store.exitFullscreen().catch(() => {})
    }
    cancelNextPreheat()
    action()
  }
  function currentOptions() {
    return { volume, muted, danmakuEnabled: danmaku.enabled }
  }
  function closeAttempt() {
    const attempt = activeAttempt
    activeAttempt = undefined
    if (attempt) return { position: attempt.close(), options: currentOptions() }
  }
  async function retryPlayback() {
    const current = playback
    notice('retrying')
    if (!await onRetry(current) && playback === current && !lifetime.signal.aborted) notice('failed')
  }
  function showEpisodePicker() {
    episodeDialog?.showModal()
    const current = episodeDialog?.querySelector('[aria-current="true"]')
    current?.focus({ preventScroll: true })
    current?.scrollIntoView({ block: 'center' })
  }
  function shortcut(event) {
    if (event.defaultPrevented || event.isComposing || event.altKey || event.ctrlKey || event.metaKey || document.querySelector(':modal, :popover-open')) return
    if ((playbackNotice === 'failed' || playbackNotice === 'retrying') && event.key !== 'Escape') return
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
  function seekSliderShortcut(event) {
    if (event.defaultPrevented || event.isComposing || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return
    if (!event.composedPath().some(target => target instanceof Element && target.localName === 'media-time-slider')) return
    if (event.key !== 'ArrowLeft' && event.key !== 'ArrowRight') return
    seek((media?.currentTime ?? 0) + (event.key === 'ArrowLeft' ? -10 : 10))
    event.preventDefault()
    event.stopPropagation()
  }

  function beginAttempt() {
    const current = playback
    const session = current.selection
    const ep = current.episodes[session.index]
    const activeUrl = webUrl(ep.url)
    if (nextPreheat && nextPreheat.url !== activeUrl) {
      cancelNextPreheat()
    }
    notice()
    const abort = new AbortController()
    const { signal } = abort
    function fail() {
      if (ownsAttempt()) notice('failed')
    }
    async function fallback(position) {
      if (!ownsAttempt()) return
      notice('switching')
      try {
        if (!await onFallbackSource(session, signal, position)) fail()
      } catch {
        fail()
      }
    }
    const ownsAttempt = () => !signal.aborted && playback === current
    const controller = startPlaybackController({
      mount: container,
      overlay: danmakuLayer,
      selection: session,
      episode: ep,
      nextEpisode,
      settings: { ...settings },
      priorOptions: current.options,
      resumePosition: current.resumeAt,
      danmakuEnabled: () => danmaku.enabled,
      autoNextEnabled: () => settings.autoNext,
      onMediaChange: el => {
        media = el
      },
      onDuration: value => { duration = value },
      onVolume: (v, m) => { volume = v; muted = m },
      onStarted: () => { if (ownsAttempt()) onPlaybackStarted(session) },
      onFirstFrame: ready => {
        hasVideoFrame = ready
        changed()
      },
      onBuffering: state => { buffering = state },
      onWakeDanmaku: seekReset => { wakeDanmaku(seekReset) },
      onFontSize: (size, bounds) => { danmakuFontSize = size; danmakuBounds = bounds },
      onFail: position => { void fallback(position) },
      onAutoplayBlocked: blocked => {
        if (ownsAttempt()) notice(blocked ? 'autoplay-blocked' : undefined)
      },
      onReplay: () => { if (ownsAttempt()) onReplay(current, currentOptions()) },
      onPreheatNext: preheatNext,
      onCancelNextPreheat: cancelNextPreheat,
      onAdvance: options => { if (ownsAttempt()) onAdvance(session, options) },
    })
    activeAttempt = {
      close() {
        abort.abort()
        return controller.close()
      },
    }
  }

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
    const selected = danmaku.enabled ? danmaku.track : undefined
    const next = drawComments(canvas, selected, time, danmakuFontSize, reset, visibleStatus?.message, danmakuBounds)
    reset = false
    if (!selected || !el || el.paused || el.seeking || buffering || el.ended) return
    if (next === 0) frame = requestAnimationFrame(paint)
    else if (Number.isFinite(next) && el.playbackRate > 0) timer = window.setTimeout(paint, Math.max(1, (next - time) * 1000 / el.playbackRate))
  }
  function wakeDanmaku(seekReset = false) {
    reset ||= seekReset
    cancelPaint()
    frame = requestAnimationFrame(paint)
  }

  function update(current, preferences, defaultDanmaku, addressUrl) {
    address.update(preferences.danmakuServer, defaultDanmaku)
    const restart = playback !== current
    const resetComments = selection !== current.selection || server !== addressUrl
    if (restart) {
      closeAttempt()
      duration = 0
    }
    playback = current
    settings = preferences
    selection = current.selection
    nextEpisode = current.episodes[selection.index + 1]
    if (resetComments) {
      server = addressUrl
      danmaku.start(selection, server, current.options?.danmakuEnabled)
      dialog.replaceChildren(dialog.firstChild)
      if (server) dialog.append(form, manual)
      else dialog.append(el('p', 'muted', '未设置弹幕服务地址'), button('primary picker-action', '前往设置', () => {
        dialog.close()
        serverDialog.showModal()
      }))
    }
    if (!restart) return
    title.textContent = selection.work.display.title
    subtitle.textContent = [episodeLabel(selection.episode, selection.index),
      displaySourceName(selection.source.site.name)].filter(Boolean).join(' · ')
    fillEpisodeGrid(episodes, current.episodes, (item, index) =>
      el('li', null, button('choice', episodeLabel(item.name, index), () => {
        episodeDialog.close()
        if (index !== selection.index) onSelectEpisode(index, currentOptions())
      }, { 'aria-current': index === selection.index ? 'true' : undefined })))
    beginAttempt()
  }

  function destroy() {
    lifetime.abort()
    closeAttempt()
    cancelNextPreheat()
    resize.disconnect()
    cancelPaint()
    clearTimeout(statusTimer)
    sources.close()
    tracks.close()
    danmaku.destroy()
    address.destroy()
  }

  return { update, closeAttempt, destroy }
}
