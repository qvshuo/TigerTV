<script lang="ts">
  import productDefaults from '../../shared/product-defaults.json' with { type: 'json' }
  import { onMount, tick, untrack } from 'svelte'
  import { catalogDetails, episodeIndex, preferredLine, preferredResource } from './catalog-details.svelte.ts'
  import { catalogSearch } from './catalog-search.svelte.ts'
  import { playerWarmup } from './player-warmup.svelte.ts'
  import { shellUpdate } from './shell-update.svelte.ts'
  import { categories, defaultDanmakuUrl, gatewayConfig, hot, recommendations as loadRecommendations, sourceKey, webUrl, type Detail, type HotItem, type Site, type Source, type Work } from './api.ts'
  import { getBookmark, getPosition, getRecent, getSettings, read, write, type PlaybackOptions, type Recent, type Selection } from './storage.ts'
  import { episodeFocus, historyRoute, newRouteId, rememberEntry, routePath, type DetailRoute, type Playback, type PlayRoute, type Route, type SearchRoute } from './router.svelte.ts'
  import HomeView from './views/HomeView.svelte'
  import SearchView from './views/SearchView.svelte'
  import DetailView from './views/DetailView.svelte'
  import SettingsView from './views/SettingsView.svelte'
  import DanmakuServerForm from './views/DanmakuServerForm.svelte'

  const { searchHistoryLimit } = productDefaults
  let route = $state.raw<Route>({ page: 'home', id: '' })
  const page = $derived(route.page)
  const warmup = playerWarmup()
  const update = shellUpdate(() => page !== 'play' || warmup.loadFailed)
  $effect(() => { if (page === 'play' && warmup.loadFailed) update.check() })
  const detailWorks = new Map<string, Work>()
  let playbacks = $state.raw(new Map<string, Playback>())
  const playback = $derived(route.page === 'play' ? playbacks.get(route.id) : undefined)
  let playerView = $state<{ closeAttempt(): void }>()
  let playbackSettingsDialog = $state<HTMLDialogElement>()
  let danmakuForm = $state<{ reset(): void }>()
  let settingsDialogTrigger: HTMLElement | null = null
  let pendingFocus = $state<string>()
  let keyboardMode = false
  let focusInteraction = 0
  let main = $state<HTMLElement>()

  const initialSettings = getSettings()
  let settings = $state(initialSettings)
  let defaultDanmaku = $state(false)
  const effectiveDanmakuServer = $derived(settings.danmakuServer || (defaultDanmaku ? defaultDanmakuUrl() : ''))

  let category = $state<string>(categories[0][0])
  let recommendations = $state.raw<{ category: string; kind: 'loading' | 'ready' | 'failed'; items: HotItem[] }>()
  const hotItems = $derived(recommendations?.items ?? [])
  let hotVisible = $state(20)
  let hotAttempt = $state(0)
  let recent = $state.raw<Recent[]>(getRecent())
  const recentById = $derived(new Map(recent.map(item => [item.work.id, item])))
  let query = $state('')
  const savedHistory = read<unknown>('search-history', [])
  let historyItems = $state(Array.isArray(savedHistory)
    ? savedHistory.filter((item): item is string => typeof item === 'string' && Boolean(item.trim())).slice(0, searchHistoryLimit)
    : [])
  const savedPosters = read<unknown>('work-posters', {})
  let workPosters = $state.raw<Record<string, string>>(savedPosters && typeof savedPosters === 'object' && !Array.isArray(savedPosters)
    ? Object.fromEntries(Object.entries(savedPosters).filter((entry): entry is [string, string] => typeof entry[1] === 'string'))
    : {})

  const searchSession = catalogSearch()
  const searchState = $derived(searchSession.state)
  const searchVisit = $derived(searchState?.visit)
  const submitted = $derived(searchVisit?.query ?? '')
  const results = $derived(searchState?.works ?? [])
  const searchBusy = $derived(searchState?.status === 'loading')
  let configuredSites = $state.raw<Site[]>([])
  let resultLimit = $state(16)

  type DetailState =
    | { kind: 'loading' | 'failed'; source?: Source; previous?: Detail }
    | { kind: 'ready'; value: Detail; line?: string }
  let detailVisitId = $state<string>()
  const activeDetail = $derived(route.page === 'detail' ? route : route.page === 'play' ? route.detail : undefined)
  let selected = $state.raw<Work>()
  let detailState = $state.raw<DetailState>()
  const source = $derived.by<Source | undefined>(() => {
    if (detailState?.kind === 'ready') return detailState.value.source
    if (detailState?.source) return detailState.source
    if (detailState?.kind === 'failed' && activeDetail && visibleWork) {
      const { gateway, id } = activeDetail.source
      const { title, year } = visibleWork.display
      return { site: { name: '', gateway }, id, title, year, poster: '', remarks: '' }
    }
  })
  const detail = $derived(detailState?.kind === 'ready' ? detailState.value : detailState?.previous)
  const detailBusy = $derived(detailState?.kind === 'loading')
  const detailError = $derived(detailState?.kind === 'failed')
  let resumeUnavailable = $state(false)
  let resourcePickerFor: string | undefined
  const details = catalogDetails()
  let searchInput = $state<HTMLInputElement>()
  let searchPanel = $state<HTMLElement>()

  const readyDetail = $derived(detailState?.kind === 'ready' ? detailState.value : undefined)
  const selectedLine = $derived(detailState?.kind === 'ready' ? detailState.line : undefined)
  const line = $derived(readyDetail?.lines.find(item => item.id === selectedLine))
  const visibleWork = $derived((activeDetail?.search?.id === searchVisit?.id
    ? results.find(work => work.id === activeDetail?.workId) : undefined) ?? selected)
  const configuredSiteByGateway = $derived(new Map(configuredSites.filter(item => item.gateway).map(item => [item.gateway!, item])))
  const isRecommended = (item: Source) => {
    const live = item.site.gateway ? configuredSiteByGateway.get(item.site.gateway) : undefined
    return Boolean(live ? live.recommendation : item.site.recommendation)
  }
  const sourceGroups = $derived([
    { title: '推荐资源', sources: visibleWork?.sources.filter(isRecommended) ?? [] },
    { title: '其他资源', sources: visibleWork?.sources.filter(item => !isRecommended(item)) ?? [] },
  ])
  const bookmark = $derived.by(() => {
    const saved = visibleWork ? recentById.get(visibleWork.id) : undefined
    const matched = saved && source && sameSource(source, saved.source) ? saved : undefined
    return matched ?? (visibleWork && source && getBookmark(visibleWork.id, source))
  })
  const resumeIndex = $derived(line && bookmark?.line === line.id && bookmark ? episodeIndex(line.episodes, bookmark) : -1)
  const playSelection = $derived(visibleWork && source && line && line.episodes.length > 0
    ? identifyEpisode(visibleWork, source, line, Math.max(0, resumeIndex)) : undefined)
  const resumesPlayback = $derived.by(() => {
    void recent
    return playSelection ? getPosition(playSelection) > 0 : false
  })
  const matchingHistory = $derived(historyItems.filter(item => item.includes(query.trim())))
  const asset = import.meta.env.BASE_URL + 'icon-192.png'

  function focusAfterNavigation(id: string, allowFallback = false) {
    if (route.id !== id) return
    const focus = pendingFocus
    if (page === 'search' && focus) {
      const index = results.findIndex(work => 'result-' + work.id === focus)
      if (index >= resultLimit) {
        resultLimit = index + 1
        void tick().then(() => { if (pendingFocus === focus) focusAfterNavigation(id) })
        return
      }
    }
    const target = focus ? document.getElementById(focus) : undefined
    if (target) {
      pendingFocus = undefined
      target.scrollIntoView({ block: 'nearest' })
      if (keyboardMode) target.focus({ preventScroll: true })
    } else if (allowFallback) {
      pendingFocus = undefined
      if (keyboardMode) {
        const target = main?.querySelector<HTMLElement>('[data-page-focus]') ?? main
        target?.focus({ preventScroll: true })
      }
    }
  }

  function transition(next: Route, historyMode: 'push' | 'replace' | 'restore' = 'push', resume?: Recent) {
    const returningToResources = next.page === 'detail' && resourcePickerFor === next.id
    resourcePickerFor = undefined
    const previous = route
    if (!returningToResources && historyMode === 'restore' && previous.page === 'play' && next.page === 'detail' && playback &&
        previous.detail.id === next.id && playback.selection.line === next.line) {
      const { line, episode, index } = playback.selection
      next = { ...next, focus: episodeFocus(line, episode, index) }
      window.history.replaceState(next, '')
    }
    if (historyMode !== 'restore') {
      const path = routePath(next)
      if (historyMode === 'push') window.history.pushState(next, '', path)
      else window.history.replaceState(next, '', path)
    }
    if (previous.page === 'play' && (next.page !== 'play' || next.id !== previous.id)) {
      playerView?.closeAttempt()
      recent = getRecent()
    }
    route = next
    const nextDetail = next.page === 'detail' ? next : next.page === 'play' ? next.detail : undefined
    if (nextDetail?.id !== detailVisitId || !nextDetail) {
      details.leave()
      detailVisitId = undefined
      selected = undefined
      detailState = undefined
      resumeUnavailable = false
    }
    if (next.page === 'home') {
      category = categories.find(([id]) => id === next.category)?.[0] ?? categories[0][0]
    }
    const searchParent = next.page === 'search' ? next : nextDetail?.search
    if (searchVisit && searchParent?.id !== searchVisit.id) {
      searchSession.leave()
    }
    if (next.page === 'search') startSearch(next)
    if (next.page === 'detail' && !detailVisitId) void restoreDetail(next, resume)
    if (next.page === 'play') {
      if (!configuredSites.length) void refreshCatalog()
      if (playbacks.has(next.id)) {
        warmup.load(() => route.id, next.id)
      } else {
        transition(next.detail, 'replace')
        return
      }
    }
    if (next.page === 'settings' && !configuredSites.length) void refreshCatalog()
    const focus = returningToResources ? 'detail-resources-focus' : historyMode === 'restore' ? next.focus : undefined
    const interaction = focusInteraction
    pendingFocus = focus
    if (!focus) window.scrollTo({ top: 0 })
    void tick().then(() => {
      if (pendingFocus !== focus || focusInteraction !== interaction) return
      const waiting = (next.page === 'search' && searchBusy) || (next.page === 'detail' && detailBusy) ||
        (next.page === 'home' && pendingFocus?.startsWith('hot-'))
      focusAfterNavigation(next.id, !waiting)
    })
  }

  function rememberFocus(focus: string) {
    route = { ...route, focus }
    window.history.replaceState(route, '')
  }

  function show(targetPage: 'home' | 'settings') {
    if (route.page === targetPage) return
    const id = newRouteId()
    transition(targetPage === 'home' ? { page: targetPage, id, category } : { page: targetPage, id })
  }

  function chooseCategory(id: string) {
    if (route.page !== 'home' || category === id) return
    category = id
    route = { page: 'home', id: route.id, category }
    window.history.replaceState(route, '')
  }

  function back() {
    window.history.back()
  }

  function restorePage(event: PopStateEvent) {
    const next = historyRoute(event.state)
    transition(next ?? { page: 'home', id: newRouteId() }, 'restore')
  }

  onMount(() => {
    void refreshCatalog()
    const saved = historyRoute(window.history.state)
    const initial = location.hash
    if (saved) transition(saved, 'restore')
    else {
      transition({ page: 'home', id: newRouteId() }, 'replace')
      if (initial === '#search') void tick().then(() => searchPanel?.showPopover())
      else if (initial === '#settings') show('settings')
    }
    return () => { searchSession.leave(); details.leave(); warmup.stop() }
  })

  async function refreshCatalog() {
    try {
      const config = await gatewayConfig()
      configuredSites = config.sites
      defaultDanmaku = config.defaultDanmaku
    } catch { }
  }

  $effect(() => {
    if (page !== 'home') return
    const id = category
    const attempt = hotAttempt
    const visit = new AbortController()
    const previous = untrack(() => recommendations)
    if (previous?.category !== id) hotVisible = 20
    const current = previous?.category === id ? previous.items : []
    recommendations = { category: id, kind: 'loading', items: current }
    const publish = (items: HotItem[]) => {
      if (!visit.signal.aborted && items.length && (!current.length || items.length >= current.length)) {
        recommendations = { category: id, kind: 'loading', items }
      }
    }
    const loading = loadRecommendations(id, visit.signal, publish)
    const fallback = loading.fallback.catch(() => [])
    void fallback.then(items => {
      if (!visit.signal.aborted && recommendations?.kind === 'loading' && !recommendations.items.length) {
        recommendations = { category: id, kind: 'loading', items }
      }
    })
    void loading.current.then(async items => {
      if (visit.signal.aborted) return
      recommendations = { category: id, kind: 'ready', items }
      for (const [other] of categories) {
        if (visit.signal.aborted) break
        if (other !== id) await hot(other, visit.signal, undefined, 'low').catch(() => {})
      }
    }).catch(async error => {
      const cached = await fallback
      if (!visit.signal.aborted) {
        recommendations = { category: id, kind: 'failed', items: recommendations?.items.length ? recommendations.items : cached }
        console.info('豆瓣推荐读取失败', id, attempt, error)
      }
    })
    return () => visit.abort()
  })

  $effect(() => {
    if (page !== 'home' || !pendingFocus?.startsWith('hot-')) return
    const focus = pendingFocus
    const index = hotItems.findIndex(item => 'hot-' + item.id === focus)
    if (index >= 0) {
      hotVisible = Math.max(untrack(() => hotVisible), index + 1)
      const id = route.id
      void tick().then(() => { if (pendingFocus === focus) focusAfterNavigation(id) })
    } else if (recommendations && recommendations.kind !== 'loading') {
      const id = route.id
      void tick().then(() => { if (pendingFocus === focus) focusAfterNavigation(id, true) })
    }
  })

  function clearHistory() {
    historyItems = []
    write('search-history', [])
  }

  function removeHistory(keyword: string) {
    historyItems = historyItems.filter(item => item !== keyword)
    write('search-history', historyItems)
  }

  function cardMetadata(work: Work) {
    return recentById.get(work.id)?.work.display ?? work.display
  }
  function posterCandidates(work: Work): string[] {
    return [workPosters[work.id], cardMetadata(work).poster, work.display.poster, ...work.sources.map(item => item.poster)]
      .filter((url): url is string => Boolean(url))
  }
  function rememberPoster(work: Work, url: string) {
    if (workPosters[work.id] === url) return
    workPosters = Object.fromEntries([[work.id, url],
      ...Object.entries(workPosters).filter(([id]) => id !== work.id).slice(0, 99)])
    write('work-posters', workPosters)
  }

  function runSearch(value = query, trigger?: string) {
    const keyword = value.trim()
    if (!keyword) { searchInput?.focus(); return }
    searchPanel?.hidePopover()
    query = keyword
    historyItems = [keyword, ...historyItems.filter(item => item !== keyword)].slice(0, searchHistoryLimit)
    write('search-history', historyItems)
    if (trigger) rememberFocus(trigger)
    if (route.page === 'search' && route.query === keyword) startSearch(route, true)
    else transition({ page: 'search', id: newRouteId(), query: keyword })
  }

  function startSearch(visit: SearchRoute, retry = false) {
    if (searchVisit?.id !== visit.id || retry) details.clearFailed()
    if (searchVisit?.id !== visit.id) resultLimit = 16
    if (!configuredSites.length) void refreshCatalog()
    searchSession.start(visit, retry)
  }

  $effect(() => {
    if (route.page !== 'search' || searchState?.visit.id !== route.id || !pendingFocus) return
    const { id } = route
    const focus = pendingFocus
    const done = searchState.status !== 'loading'
    if (done || results.some(work => 'result-' + work.id === focus)) {
      void tick().then(() => { if (pendingFocus === focus) focusAfterNavigation(id, done) })
    }
  })

  $effect(() => {
    if (route.page !== 'detail' || detailBusy || !pendingFocus) return
    const { id } = route
    const focus = pendingFocus
    void tick().then(() => { if (pendingFocus === focus) focusAfterNavigation(id, true) })
  })

  $effect(() => {
    if (page !== 'detail' || detailBusy || !visibleWork || !details.visit) return
    const visit = details.visit
    const items = visibleWork.sources.filter(item => !sameSource(item, source))
    let active = true
    void untrack(async () => {
      for (const item of items) {
        if (!active || visit.signal.aborted) break
        if (details.state(sourceKey(item)) !== 'failed') await details.request(item, visit).catch(() => {})
      }
    })
    return () => { active = false }
  })

  async function restoreDetail(entry: DetailRoute, resume?: Recent) {
    const visit = details.enter()
    detailVisitId = entry.id
    const work = detailWorks.get(entry.id) ?? recentById.get(entry.workId)?.work
    selected = work
    if (entry.search) startSearch(entry.search)
    const expected = work?.sources.find(item => item.site.gateway === entry.source.gateway && item.id === entry.source.id)
    if (expected) {
      void loadDetail(expected, { line: entry.line, resume, refresh: !!resume })
      return
    }
    detailState = { kind: 'loading' }
    try {
      const catalog = await gatewayConfig()
      if (visit.signal.aborted || detailVisitId !== entry.id) return
      const site = catalog.sites.find(item => item.gateway === entry.source.gateway)
      if (!site) {
        detailState = { kind: 'failed' }
        resumeUnavailable = !!resume
        return
      }
      const resource = { site, id: entry.source.id, title: '', year: '', poster: '', remarks: '' }
      selected = work ?? { id: entry.workId, display: resource, sources: [resource] }
      void loadDetail(resource, { line: entry.line, resume, refresh: !!resume })
    } catch {
      if (!visit.signal.aborted && detailVisitId === entry.id) {
        detailState = { kind: 'failed' }
        resumeUnavailable = !!resume
      }
    }
  }

  async function loadDetail(nextSource: Source, options: { resume?: Recent; refresh?: boolean; line?: string } = {}) {
    const visit = details.enter()
    const previous = detail
    const pending = { kind: 'loading', source: nextSource, previous } as const
    detailState = pending
    try {
      const response = await details.request(nextSource, visit, options.refresh)
      if (visit.signal.aborted || detailState !== pending) return
      const loaded = { ...response, source: { ...response.source,
        title: response.source.title || nextSource.title,
        year: /^(19|20)\d{2}$/.test(response.source.year) ? response.source.year : nextSource.year,
      } }
      if (selected && !selected.display.title) {
        selected = { ...selected, display: loaded.source, sources: [loaded.source] }
      }
      const bookmark = options.resume ?? (activeDetail && getBookmark(activeDetail.workId, nextSource))
      const targetLine = preferredLine(loaded.lines, options.line ?? bookmark?.line)
      detailState = { kind: 'ready', value: loaded, line: targetLine?.id }
      const index = targetLine && targetLine.id === bookmark?.line ? episodeIndex(targetLine.episodes, bookmark) : -1
      if (index >= 0) resumeUnavailable = false
      if (options.resume && index >= 0) play(index, undefined, true)
      else if (options.resume) resumeUnavailable = true
    } catch (error) {
      if (!visit.signal.aborted && detailState === pending) {
        console.info('详情读取失败', nextSource.site.name, error)
        detailState = { kind: 'failed', source: nextSource, previous }
        if (options.resume) resumeUnavailable = true
      }
    }
  }

  function chooseSource(item: Source) {
    if (route.page !== 'detail' || !item.site.gateway) return
    selected = visibleWork
    replaceDetail({ ...route, source: { gateway: item.site.gateway, id: item.id }, line: undefined })
    resumeUnavailable = false
    void loadDetail(item)
  }

  function chooseLine(value: string) {
    if (route.page !== 'detail' || detailState?.kind !== 'ready') return
    detailState = { ...detailState, line: value }
    resumeUnavailable = false
    replaceDetail({ ...route, line: value })
  }

  function replaceDetail(entry: DetailRoute) {
    window.history.replaceState(entry, '')
    route = entry
  }
  function sameSource(a: Source, b?: Source) {
    if (!b) return false
    if (sourceKey(a) === sourceKey(b)) return true
    if (a.id !== b.id || !a.site.name || a.site.name !== b.site.name) return false
    return Boolean(a.site.gateway) !== Boolean(b.site.gateway) && !a.site.ambiguousName && !b.site.ambiguousName
  }
  function identifyEpisode(work: Work, source: Source, line: Detail['lines'][number], index: number): Selection {
    const episode = line.episodes[index].name
    return { work, source, line: line.id, episode, index }
  }

  const warmupUrl = $derived(page === 'detail' ? line?.episodes[Math.max(resumeIndex, 0)]?.url : undefined)
  const activePlayUrl = $derived(page === 'play' && playback ? webUrl(playback.episodes[playback.selection.index]?.url ?? '') : '')
  $effect(() => {
    warmup.sync(warmupUrl, activePlayUrl, settings.filterAds)
  })

  async function open(work: Work, trigger: string, resume?: Recent) {
    warmup.preload()
    const previous = resume ?? recentById.get(work.id)
    const available = work.sources.filter(item => {
      const key = sourceKey(item)
      return details.state(key) !== 'failed' && details.cached(key)?.lines.length !== 0
    })
    const choice = resume?.source ?? preferredResource(work, available, previous?.source, recent[0]?.source.site)
    if (!choice) return
    let gateway = choice.site.gateway
    if (!gateway) {
      const entry = route.id
      const catalog = await gatewayConfig().catch(() => undefined)
      if (route.id !== entry) return
      gateway = catalog?.sites.find(site => site.name === choice.site.name && !site.ambiguousName)?.gateway
    }
    rememberFocus(trigger)
    const entry: DetailRoute = { page: 'detail', id: newRouteId(), workId: work.id,
      source: { gateway: gateway ?? choice.site.name, id: choice.id }, search: route.page === 'search' ? route : undefined }
    rememberEntry(detailWorks, entry.id, work)
    transition(entry, 'push', resume)
  }

  function choosePlaybackSource() {
    if (route.page !== 'play') return
    resourcePickerFor = route.detail.id
    if (route.fromRecent) transition(route.detail, 'replace')
    else back()
  }

  function rememberPlayback(id: string, value: Playback) {
    const entries = new Map(playbacks)
    rememberEntry(entries, id, value)
    playbacks = entries
  }

  function play(index: number, options?: PlaybackOptions, fromRecent = false) {
    if (route.page === 'play' && playback) {
      const episode = playback.episodes[index]
      if (!episode) return
      playerView?.closeAttempt()
      rememberPlayback(route.id, { ...playback, options, selection: { ...playback.selection, episode: episode.name, index } })
      return
    }
    const work = visibleWork
    const currentLine = line
    const episode = currentLine?.episodes[index]
    if (route.page !== 'detail' || !work || !currentLine || !episode || !readyDetail) return
    const detailRoute = { ...route, line: currentLine.id, focus: episodeFocus(currentLine.id, episode.name, index) }
    const entry: PlayRoute = { page: 'play', id: newRouteId(), detail: detailRoute, fromRecent }
    const selection = identifyEpisode({ ...work, display: cardMetadata(work) }, readyDetail.source, currentLine, index)
    rememberPlayback(entry.id, { selection, episodes: currentLine.episodes, options })
    replaceDetail(detailRoute)
    transition(entry, fromRecent ? 'replace' : 'push')
  }

  function editSetting(key: 'autoNext' | 'rememberSpeed' | 'rememberVolume' | 'filterAds', value: boolean) {
    settings = { ...settings, [key]: value }
    write('settings', settings)
  }
  function openDanmakuSettings(trigger: HTMLElement) {
    settingsDialogTrigger = trigger
    playbackSettingsDialog?.showModal()
  }
  function applyServer(address: string) {
    settings = { ...settings, danmakuServer: address }
    write('settings', settings)
  }
</script>

<svelte:window onpopstate={restorePage}
  ononline={() => { if (!configuredSites.length) void refreshCatalog() }}
  onkeydown={event => {
    if (event.metaKey || event.ctrlKey || event.altKey) return
    focusInteraction++
    pendingFocus = undefined
    keyboardMode = true
  }}
  onpointerdown={() => { focusInteraction++; pendingFocus = undefined; keyboardMode = false }} />
<header class="site-header">
  <div class="shell header-inner">
    <a class="brand" href="./" aria-current={page === 'home' ? 'page' : undefined} onclick={event => { event.preventDefault(); show('home') }}>
      <img src={asset} alt="" width="36" height="36" /><span>小老虎爱看剧</span>
    </a>
    <nav aria-label="主导航" class="site-nav">
      <button type="button" class="nav-link" aria-label="搜索" popovertarget="catalog-search">
        <svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true">
          <circle cx="11" cy="11" r="6" /><path d="m16 16 4 4" />
        </svg>
      </button>
      <a class="nav-link" href="#settings" aria-label="设置" aria-current={page === 'settings' ? 'page' : undefined}
        onclick={event => { event.preventDefault(); show('settings') }}>
        <svg width="24" height="24" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
          <path d="M19.4 13a7.8 7.8 0 0 0 0-2l2-1.6-1.9-3.3-2.4 1a8 8 0 0 0-1.7-1L15 3h-4l-.4 3.1a8 8 0 0 0-1.7 1l-2.4-1-1.9 3.3L6.5 11a7.8 7.8 0 0 0 0 2l-1.9 1.6 1.9 3.3 2.4-1a8 8 0 0 0 1.7 1L11 21h4l.4-3.1a8 8 0 0 0 1.7-1l2.4 1 1.9-3.3zM13 15.5a3.5 3.5 0 1 1 0-7 3.5 3.5 0 0 1 0 7" transform="translate(-1)" />
        </svg>
      </a>
    </nav>
  </div>
  <div id="catalog-search" class="search-panel" popover="auto" bind:this={searchPanel}
    onbeforetoggle={event => { if (event.newState === 'open') query = page === 'search' ? submitted : '' }}>
    <form class="search-form" role="search" onsubmit={event => { event.preventDefault(); if (page !== 'search' || !searchBusy || query.trim() !== submitted) void runSearch() }}>
      <!-- svelte-ignore a11y_autofocus (native popover focuses only when opened) -->
      <input type="search" bind:this={searchInput} bind:value={query} placeholder="搜索电影、剧集或综艺" aria-label="作品名称" enterkeyhint="search" autofocus />
      <button class="primary" disabled={page === 'search' && searchBusy && query.trim() === submitted}>搜索</button>
    </form>
    {#if matchingHistory.length}
      <section aria-labelledby="history-heading" class="history-section">
        <div class="section-heading">
          <h2 id="history-heading">搜索历史</h2>
          <button class="history-clear" onclick={() => { clearHistory(); searchInput?.focus() }}>清空</button>
        </div>
        <ul class="search-history" role="list">
          {#each matchingHistory as item (item)}
            <li>
              <button type="button" class="history-item" onclick={() => void runSearch(item)}>{item}</button>
              <button
                type="button"
                class="history-remove"
                aria-label={`删除搜索历史「${item}」`}
                onclick={() => {
                  const refocus = matchingHistory.length === 1 || keyboardMode
                  removeHistory(item)
                  if (refocus) searchInput?.focus()
                }}
              >
                <svg width="16" height="16" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" aria-hidden="true">
                  <path d="M4 4l8 8M12 4l-8 8" />
                </svg>
              </button>
            </li>
          {/each}
        </ul>
      </section>
    {/if}
  </div>
</header>

<main class="shell page" bind:this={main} tabindex="-1">
  {#if page !== 'play' && update.available}
    <div class="update-banner">
      <p role="status">新版本已就绪</p>
      <button class="quiet" disabled={update.applying} onclick={update.apply}>更新并重新加载</button>
    </div>
  {/if}
  {#if page === 'home'}
    <HomeView
      {recent}
      {hotItems}
      bind:hotVisible
      hotState={recommendations?.kind ?? 'loading'}
      {category}
      {posterCandidates}
      onRememberPoster={rememberPoster}
      onOpenRecent={item => open(item.work, 'recent-' + item.work.id, item)}
      onChooseCategory={chooseCategory}
      onSelectHot={item => runSearch(item.title, 'hot-' + item.id)}
      onRetryHot={() => { hotAttempt += 1 }}
    />
  {:else if page === 'search'}
    <SearchView
      {submitted}
      {searchBusy}
      errorMessage={searchState?.status === 'failed' ? '资源暂不可用'
        : searchState?.status === 'partial' ? '部分资源未查全' : undefined}
      {results}
      bind:resultLimit
      {cardMetadata}
      {posterCandidates}
      onRememberPoster={rememberPoster}
      onRetry={() => { if (searchVisit) startSearch(searchVisit, true) }}
      onOpen={work => open(work, 'result-' + work.id)}
    />
  {:else if page === 'detail'}
    <DetailView
      {visibleWork}
      {source}
      {detail}
      {readyDetail}
      {line}
      {selectedLine}
      {detailBusy}
      {detailError}
      {sourceGroups}
      {resumeIndex}
      {resumesPlayback}
      {resumeUnavailable}
      cachedDetail={details.cached}
      sourceState={details.state}
      onBack={back}
      onPlay={index => play(index)}
      onChooseSource={chooseSource}
      onChooseLine={chooseLine}
      onRetryDetail={() => {
        if (route.page !== 'detail' || detailState?.kind !== 'failed') return
        if (detailState.source) void loadDetail(detailState.source, { line: route.line, refresh: true })
        else void restoreDetail(route)
      }}
      onRetryRestore={() => { if (route.page === 'detail') void restoreDetail(route) }}
    />
  {:else if page === 'play' && playback}
    {#if warmup.Player}
      {@const Player = warmup.Player}
      <Player bind:this={playerView} selection={playback.selection} episode={playback.episodes[playback.selection.index]} {settings} danmakuServer={effectiveDanmakuServer}
        inherited={playback.options} playbackEpisodes={playback.episodes}
        onBack={back} onChooseSource={choosePlaybackSource} onDanmakuSettings={openDanmakuSettings} onSelectEpisode={play} />
      <dialog class="settings-page" bind:this={playbackSettingsDialog} aria-labelledby="player-settings-heading"
        onclose={() => { danmakuForm?.reset(); settingsDialogTrigger?.focus({ preventScroll: true }); settingsDialogTrigger = null }}>
        <form method="dialog" class="dialog-header">
          <h2 id="player-settings-heading">弹幕设置</h2>
          <button class="quiet">关闭</button>
        </form>
        <DanmakuServerForm
          bind:this={danmakuForm}
          inPlayer={true}
          {defaultDanmaku}
          savedServer={settings.danmakuServer}
          onSave={applyServer}
        />
      </dialog>
    {:else if warmup.loadFailed}
      <div class="feedback">
        <p role="alert">播放器加载失败</p>
        <button class="quiet" onclick={back}>← 返回</button>
        {#if update.available}
          <button class="quiet" disabled={update.applying} onclick={update.apply}>更新并重新加载</button>
        {/if}
      </div>
    {:else}<div class="video-surface" aria-busy="true"></div>{/if}
  {:else if page === 'settings'}
    <SettingsView
      {settings}
      {defaultDanmaku}
      onToggleSetting={editSetting}
      onSaveServer={applyServer}
    />
  {/if}
</main>
