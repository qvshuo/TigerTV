import './app.css'
import { el, button } from '../../ui/dom.js'
import { siteHeader } from '../../ui/header.js'
import { homeView, searchView } from './views/catalog.js'
import { detailView } from './views/detail.js'
import { settingsView } from './views/settings.js'
import { episodeIndex, identifyEpisode, findAlternative, playbackHistory } from './playback.ts'
import { createSourceHealth } from './source-health.ts'
import { catalogDetails, matchesSource } from './catalog-details.ts'
import { catalogSearch } from './catalog-search.ts'
import { playerWarmup } from './player-warmup.ts'
import { shellUpdate } from './shell-update.ts'
import { categories, defaultDanmakuUrl, gatewayConfig, webUrl } from './api.ts'
import { homeRecommendations } from './recommendations.ts'
import { getRecent, removeRecent, getSettings, read, write } from './storage.ts'
import { episodeFocus, historyRoute, newRouteId, rememberEntry, routePath } from './router.ts'

let route = { page: 'home', id: '' }
let settings = getSettings()
let defaultDanmaku = false
let catalogReady = false
let recent, lastSite
let resultLimit = 16
let keyboardMode = false
let pendingFocus, view, viewId
const savedPosters = read('work-posters', {})
let workPosters = savedPosters && typeof savedPosters === 'object' && !Array.isArray(savedPosters)
  ? Object.fromEntries(Object.entries(savedPosters).filter(([, url]) => typeof url === 'string')) : {}
const detailWorks = new Map()
const playbacks = playbackHistory(schedule)
const sourceHealth = createSourceHealth()
const healthSiteKey = item => item.site.gateway || item.site.name
const home = homeRecommendations(schedule)
const searchSession = catalogSearch(() => {
  if (route.page === 'detail') details.updateWork(currentWork())
  schedule()
})
const orderSources = items => sourceHealth.orderCandidates(items, healthSiteKey)
const details = catalogDetails(index => play(index, undefined, true), schedule, orderSources, replaceSource)
const warmup = playerWarmup(schedule)
const update = shellUpdate(schedule)
const header = siteHeader({
  title: '小老虎爱看剧', maxlength: 120, logo: import.meta.env.BASE_URL + 'icon-192.png',
  onHome: () => show('home'), onSettings: () => show('settings'), onSearch: runSearch,
})
const { main } = header
const currentPlayback = () => route.page === 'play' ? playbacks.get(route.id) : undefined
const recentById = new Map()
refreshRecent()

function refreshRecent() {
  const history = getRecent(true)
  lastSite = history[0]?.source.site
  recent = history.filter(item => !item.hidden)
  recentById.clear()
  for (const item of history) recentById.set(item.work.id, item)
}

function currentWork() {
  const entry = route.page === 'play' ? route.detail : route
  const search = searchSession.state
  if (search && entry.search?.id === search.visit.id) {
    return search.works.find(work => work.id === entry.workId) ?? details.work
  }
  return details.work
}

function detailInfo() {
  const work = currentWork()
  return details.info(work, route.source, work && recentById.get(work.id))
}

function transition(next, historyMode = 'push', resume) {
  const playback = currentPlayback()
  const previous = route
  const returningToResources = previous.page === 'play' && next.page === 'detail' &&
    previous.detail.id === next.id && previous.focus === 'detail-resources-focus'
  if (historyMode === 'restore' && previous.page === 'play' && next.page === 'detail' && playback &&
      previous.detail.id === next.id) {
    const { line, episode, index } = playback.selection
    next = { ...previous.detail, focus: returningToResources ? 'detail-resources-focus' : episodeFocus(line, episode, index) }
    window.history.replaceState(next, '')
  }
  if (historyMode !== 'restore') {
    const path = routePath(next)
    if (historyMode === 'push') window.history.pushState(next, '', path)
    else window.history.replaceState(next, '', path)
  }
  if (previous.page === 'play' && (next.page !== 'play' || next.id !== previous.id)) {
    view?.closeAttempt?.()
    playbacks.leave(previous.id)
    refreshRecent()
  }
  route = next
  const nextDetail = next.page === 'detail' ? next : next.page === 'play' ? next.detail : undefined
  if (nextDetail?.id !== details.id || !nextDetail) {
    details.leave()
  }
  if (next.page === 'home') {
    home.load(categories.find(([id]) => id === next.category)?.[0] ?? categories[0][0])
  } else if (previous.page === 'home') home.leave()
  const searchParent = next.page === 'search' ? next : nextDetail?.search
  const searchVisit = searchSession.state?.visit
  if (searchVisit && searchParent?.id !== searchVisit.id) {
    searchSession.leave()
  }
  if (next.page === 'search') startSearch(next)
  if (next.page === 'detail') {
    if (details.id) details.updateWork(currentWork())
    else restoreDetail(next, resume, historyMode === 'push' && !resume)
  }
  if (next.page === 'play') {
    details.pausePrefetch()
    if (!catalogReady) void refreshCatalog()
    if (playbacks.get(next.id)) {
      warmup.load(() => route.id, next.id)
    } else {
      transition(next.detail, 'replace')
      return
    }
  }
  if (next.page === 'settings' && !catalogReady) void refreshCatalog()
  const focus = returningToResources ? 'detail-resources-focus' : historyMode === 'restore' ? next.focus : undefined
  pendingFocus = focus ?? null
  if (!focus) window.scrollTo({ top: 0 })
  schedule()
}

function rememberFocus(focus) {
  route = { ...route, focus }
  window.history.replaceState(route, '')
}

function show(targetPage) {
  if (route.page === targetPage) return
  const id = newRouteId()
  transition(targetPage === 'home' ? { page: targetPage, id, category: home.category } : { page: targetPage, id })
}

function chooseCategory(id, retry = false) {
  if (route.page !== 'home' || (!retry && home.category === id)) return
  home.load(id)
  schedule()
  route = { page: 'home', id: route.id, category: id }
  window.history.replaceState(route, '')
}

function back() {
  window.history.back()
}

function restorePage(event) {
  const next = historyRoute(event.state)
  transition(next ?? { page: 'home', id: newRouteId() }, 'restore')
}

async function refreshCatalog() {
  try {
    const config = await gatewayConfig()
    catalogReady = true
    defaultDanmaku = config.defaultDanmaku
    schedule()
  } catch { }
}

function cardMetadata(work) {
  const played = recentById.get(work.id)
  return played && !played.hidden ? played.work.display : work.display
}
function posterCandidates(work) {
  return [workPosters[work.id], cardMetadata(work).poster, work.display.poster, ...work.sources.map(item => item.poster)]
    .filter(Boolean)
}
function rememberPoster(work, url) {
  if (workPosters[work.id] === url) return
  workPosters = Object.fromEntries([[work.id, url],
    ...Object.entries(workPosters).filter(([id]) => id !== work.id).slice(0, 99)])
  write('work-posters', workPosters)
}

function runSearch(keyword, trigger) {
  if (trigger) rememberFocus(trigger)
  if (route.page === 'search' && route.query === keyword) startSearch(route, true)
  else transition({ page: 'search', id: newRouteId(), query: keyword })
}

function startSearch(visit, retry = false) {
  const entering = searchSession.state?.visit?.id !== visit.id
  if (entering || retry) details.clearFailed()
  if (!catalogReady) void refreshCatalog()
  if (entering) resultLimit = 16
  if (retry) pendingFocus = null
  searchSession.start(visit, retry)
  schedule()
}

function restoreDetail(entry, resume, defaultChoice = false) {
  if (entry.search) startSearch(entry.search)
  const work = detailWorks.get(entry.id) ?? recentById.get(entry.workId)?.work
  void details.restore(entry, work, resume, defaultChoice)
}

function chooseSource(item) {
  const visibleWork = currentWork()
  if (route.page !== 'detail' || !item.site.gateway || !visibleWork) return
  if (details.resource?.kind === 'ready' && matchesSource(item, details.resource.value.source)) return
  replaceSource(item)
  details.select(visibleWork, item)
}

function replaceSource(item) {
  replaceDetail({ ...route, source: { gateway: item.site.gateway, id: item.id }, line: undefined })
}

function replaceDetail(entry) {
  window.history.replaceState(entry, '')
  route = entry
}
async function open(work, trigger, resume) {
  warmup.preload()
  const previous = resume ?? recentById.get(work.id)
  const choice = resume?.source ?? details.preferred(work, previous?.source, lastSite)
  if (!choice) return
  let gateway = choice.site.gateway
  if (!gateway) {
    const entry = route.id
    const catalog = await gatewayConfig().catch(() => undefined)
    if (route.id !== entry) return
    gateway = catalog?.sites.find(site => site.name === choice.site.name && !site.ambiguousName)?.gateway
  }
  rememberFocus(trigger)
  const entry = { page: 'detail', id: newRouteId(), workId: work.id,
    source: { gateway: gateway ?? choice.site.name, id: choice.id }, search: route.page === 'search' ? route : undefined }
  rememberEntry(detailWorks, entry.id, work)
  transition(entry, 'push', resume)
}

function choosePlaybackSource() {
  if (route.page !== 'play') return
  route = { ...route, focus: 'detail-resources-focus' }
  if (route.fromRecent) transition(route.detail, 'replace')
  else back()
}

function replay(current, options) {
  if (currentPlayback() !== current) return
  playbacks.start(route.id, { selection: current.selection, episodes: current.episodes, options, resumeAt: 0 })
}

async function retryPlayback(current) {
  if (currentPlayback() !== current) return false
  const { selection } = current
  const visit = details.enter()
  const loaded = await details.request(selection.source, visit, true).catch(() => undefined)
  if (!loaded || visit.signal.aborted || currentPlayback() !== current) return false
  const line = loaded.lines.find(item => item.id === selection.line)
  if (!line) return false
  const index = episodeIndex(line.episodes, selection)
  if (index < 0) return false
  const saved = view.closeAttempt()
  if (!saved) return false
  details.useLine(currentWork() ?? selection.work, loaded, line.id)
  playbacks.start(route.id, {
    selection: identifyEpisode(selection.work, loaded.source, line, index),
    episodes: line.episodes, options: saved.options, resumeAt: saved.position,
  })
  return true
}

function advance(selection, options) {
  if (currentPlayback()?.selection === selection) play(selection.index + 1, options)
}

async function fallbackSource(selection, signal, position) {
  const current = currentPlayback()
  if (route.page !== 'play' || !current || current.selection !== selection) return false
  const activeRoute = route
  const visit = details.enter()
  const work = currentWork() ?? selection.work
  const stale = () => visit.signal.aborted || signal.aborted || route !== activeRoute || currentPlayback() !== current
  sourceHealth.recordFailure(healthSiteKey(selection.source))
  const match = await findAlternative(
    current, work, candidate => details.request(candidate, visit), stale,
    orderSources,
  )
  if (!match || stale()) return false
  const { loaded, target, episodes, tried } = match
  const { gateway } = loaded.source.site
  if (!gateway) return false
  const saved = view?.closeAttempt?.()
  details.useLine(work, loaded, target.line)
  playbacks.start(activeRoute.id, {
    selection: target, episodes, options: saved?.options, tried, resumeAt: position,
  })
  route = { ...activeRoute, detail: { ...activeRoute.detail, source: { gateway, id: loaded.source.id }, line: target.line } }
  window.history.replaceState(route, '')
  return true
}

function play(index, options, fromRecent = false) {
  const playback = currentPlayback()
  if (playback) {
    if (!playback.episodes[index]) return
    view?.closeAttempt?.()
    playbacks.select(route.id, index, options)
    return
  }
  const { work, line: currentLine, state } = detailInfo()
  const readyDetail = state?.kind === 'ready' && state.value
  const episode = currentLine?.episodes[index]
  if (route.page !== 'detail' || !work || !currentLine || !episode || !readyDetail) return
  const detailRoute = { ...route, line: currentLine.id, focus: episodeFocus(currentLine.id, episode.name, index) }
  const entry = { page: 'play', id: newRouteId(), detail: detailRoute, fromRecent }
  const selection = identifyEpisode({ ...work, display: cardMetadata(work) }, readyDetail.source, currentLine, index)
  playbacks.start(entry.id, { selection, episodes: currentLine.episodes, options })
  replaceDetail(detailRoute)
  transition(entry, fromRecent ? 'replace' : 'push')
}

function editSetting(key, value) {
  settings = { ...settings, [key]: value }
  write('settings', settings)
}
function applyServer(address) {
  editSetting('danmakuServer', address)
  schedule()
}

function remove(item) {
  const index = recent.indexOf(item)
  removeRecent(item)
  refreshRecent()
  view.update(recent)
  const next = recent[Math.min(index, recent.length - 1)]
  document.getElementById(next ? 'recent-' + next.work.id : 'hot-heading')?.focus({ preventScroll: true })
}

function retryDetail() {
  const state = details.resource
  if (state?.kind !== 'failed') return
  if (state.source) details.retry(route.line)
  else restoreDetail(route, state.resume)
}

function restoreFocus(waiting) {
  if (pendingFocus === undefined) return
  const target = pendingFocus && document.getElementById(pendingFocus)
  if (!target && waiting) return
  pendingFocus = undefined
  if (target) target.scrollIntoView({ block: 'nearest' })
  if (keyboardMode) {
    const focus = target || main.querySelector('[data-page-focus]') || main
    focus.focus({ preventScroll: true })
  }
}

const updateButton = button('quiet', '更新并重新加载', update.apply)
const banner = el('div', 'update-banner', el('p', { role: 'status' }, '新版本已就绪'))

function renderPlayer(playback) {
  if (warmup.Player) {
    view ??= warmup.Player(main, {
      onBack: back, onChooseSource: choosePlaybackSource, onSelectEpisode: play,
      onAdvance: advance, onFallbackSource: fallbackSource, onReplay: replay, onRetry: retryPlayback,
      onPlaybackStarted: selection => sourceHealth.recordSuccess(healthSiteKey(selection.source)),
      onSaveServer: applyServer,
    })
    view.update(playback, settings, defaultDanmaku, settings.danmakuServer || (defaultDanmaku ? defaultDanmakuUrl() : ''))
  } else if (warmup.loadFailed) {
    if (!main.querySelector('.feedback')) update.check()
    main.replaceChildren(el('div', 'feedback', el('p', { role: 'alert' }, '播放器加载失败'),
      button('quiet', '← 返回', back),
      button('primary', '重试', () => {
        warmup.load(() => route.id, route.id)
        schedule()
      }),
      update.available && updateButton))
  } else main.replaceChildren(el('div', { class: 'video-surface', 'aria-busy': true }))
}

let scheduled = false
function schedule() {
  if (scheduled) return
  scheduled = true
  queueMicrotask(render)
}

function render() {
  scheduled = false
  const { page, id } = route
  if (viewId !== id) {
    view?.destroy()
    view = undefined
    viewId = id
    main.replaceChildren()
  }
  const state = searchSession.state
  const playback = currentPlayback()
  const info = page === 'detail' ? detailInfo() : undefined
  const title = page === 'home' ? '小老虎爱看剧' : page === 'settings' ? '设置'
    : page === 'search' ? route.query + '的搜索结果' : page === 'detail' ? info?.work?.display.title || '作品详情'
    : playback?.selection.work.display.title || '正在播放'
  document.title = title + ' · TigerTV'
  header.update(page, page === 'search' ? route.query : '', page === 'search' && state?.status === 'loading')
  if (update.pendingReload && (page !== 'play' || warmup.loadFailed)) location.reload()
  updateButton.disabled = update.applying
  const target = info?.line?.episodes[Math.max(0, info.resumeIndex)]
  warmup.sync(target?.url, playback ? webUrl(playback.episodes[playback.selection.index]?.url ?? '') : '')
  const cards = { candidates: posterCandidates, remember: rememberPoster, open }
  let waiting = false
  switch (page) {
    case 'home': {
      if (pendingFocus?.startsWith('hot-')) {
        const index = home.items.findIndex(item => 'hot-' + item.id === pendingFocus)
        home.visible = Math.max(home.visible, index + 1)
        waiting = home.kind === 'loading'
      }
      view ??= homeView(main, home, { ...cards, remove, choose: chooseCategory, search: header.submit })
      view.update(recent)
      break
    }
    case 'search': {
      if (!state) return
      if (pendingFocus) {
        const index = state.works.findIndex(work => 'result-' + work.id === pendingFocus)
        resultLimit = Math.max(resultLimit, index + 1)
      }
      view ??= searchView(main, route.query, { ...cards, metadata: cardMetadata, retry: () => startSearch(route, true), rememberLimit: value => { resultLimit = value } })
      view.update(state, resultLimit)
      waiting = state.status === 'loading' && !!pendingFocus
      break
    }
    case 'detail':
      view ??= detailView(main, { play, chooseSource, retry: retryDetail, cached: details.cached })
      view.update(info)
      waiting = info?.state?.kind === 'loading' && !!pendingFocus
      break
    case 'play':
      renderPlayer(playback)
      break
    case 'settings':
      if (!view) {
        view = settingsView(settings, editSetting, applyServer)
        main.replaceChildren(view.root)
      }
      view.update(settings.danmakuServer, defaultDanmaku)
      break
  }
  if (page !== 'play' && update.available) {
    if (!banner.isConnected) {
      banner.append(updateButton)
      main.prepend(banner)
    }
  } else banner.remove()
  restoreFocus(waiting)
}

window.addEventListener('popstate', restorePage)
window.addEventListener('online', () => { if (!catalogReady) void refreshCatalog() })
window.addEventListener('keydown', event => {
  if (event.metaKey || event.ctrlKey || event.altKey) return
  pendingFocus = undefined
  keyboardMode = true
})
window.addEventListener('pointerdown', () => {
  pendingFocus = undefined
  keyboardMode = false
})

void refreshCatalog()
const saved = historyRoute(history.state)
const initial = location.hash
if (saved) transition(saved, 'restore')
else {
  transition({ page: 'home', id: newRouteId() }, 'replace')
  if (initial === '#search') queueMicrotask(() => header.panel.showPopover())
  else if (initial === '#settings') show('settings')
}
