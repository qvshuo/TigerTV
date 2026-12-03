<script lang="ts">
  import productDefaults from '../../shared/product-defaults.json' with { type: 'json' }
  import { onMount, tick, untrack } from 'svelte'
  import { catalogDetails, sourceKey } from './catalog-details.svelte.ts'
  import { shellUpdate } from './shell-update.svelte.ts'
  import { cachedHot, categories, defaultDanmakuUrl, gatewayConfig, hot, search, webUrl, workId, type Detail, type Episode, type HotItem, type Site, type Source, type Work } from './api.ts'
  import { getBookmark, getPosition, getRecent, getSettings, read, write, type Bookmark, type PlaybackOptions, type Recent, type Selection } from './storage.ts'
  import { historyRoute, newRouteId, rememberEntry, routePath, type DetailRoute, type Playback, type PlayRoute, type Route, type SearchRoute } from './router.svelte.ts'
  import HomeView from './views/HomeView.svelte'
  import SearchView from './views/SearchView.svelte'
  import DetailView from './views/DetailView.svelte'
  import SettingsView from './views/SettingsView.svelte'
  import DanmakuServerForm from './views/DanmakuServerForm.svelte'
  import type PlayerComponent from './Player.svelte'

  const update = shellUpdate()
  const { searchHistoryLimit } = productDefaults
  let route = $state.raw<Route>({ page: 'home', id: '' })
  const page = $derived(route.page)
  const detailWorks = new Map<string, Work>()
  const playbacks = new Map<string, Playback>()
  let playback = $state.raw<Playback>()
  let playerView = $state<{ closeAttempt(): void }>()
  let playbackSettingsDialog = $state<HTMLDialogElement>()
  let settingsDialogTrigger: HTMLElement | null = null
  let pendingFocus = $state<string>()
  let keyboardMode = false
  let main = $state<HTMLElement>()

  const initialSettings = getSettings()
  let settings = $state(initialSettings)
  let defaultDanmaku = $state(false)
  const effectiveDanmakuServer = $derived(settings.danmakuServer || (defaultDanmaku ? defaultDanmakuUrl() : ''))

  let category = $state<string>(categories[0][0])
  let hotItems = $state.raw<HotItem[]>([])
  let hotVisible = $state(20)
  let hotError = $state(false)
  let hotAttempt = $state(0)
  let recent = $state.raw<Recent[]>(getRecent())
  const recentById = $derived(new Map(recent.map(item => [item.work.id, item])))
  let query = $state('')
  let historyItems = $state(read<string[]>('search-history', []).slice(0, searchHistoryLimit))
  let workPosters = $state.raw(read<Record<string, string>>('work-posters', {}))

  type SearchState =
    | { kind: 'loading'; works: Work[] }
    | { kind: 'ready'; works: Work[] }
    | { kind: 'failed'; works: Work[]; message: string }
  let searchVisit = $state.raw<SearchRoute>()
  let searchState = $state.raw<SearchState>()
  const submitted = $derived(searchVisit?.query ?? '')
  const results = $derived(searchState?.works ?? [])
  const searchBusy = $derived(searchState?.kind === 'loading')
  let searchRequest: AbortController | undefined
  let configuredSites = $state.raw<Site[]>([])
  let resultLimit = $state(16)

  type DetailState =
    | { kind: 'loading' | 'failed'; source?: Source; previous?: Detail }
    | { kind: 'ready'; value: Detail; line?: string }
  let detailVisitId = $state<string>()
  const activeDetail = $derived(route.page === 'detail' ? route : route.page === 'play' ? route.detail : undefined)
  let selected = $state.raw<Work>()
  let detailState = $state.raw<DetailState>()
  const source = $derived(detailState?.kind === 'ready' ? detailState.value.source : detailState?.source)
  const detail = $derived(detailState?.kind === 'ready' ? detailState.value : detailState?.previous)
  const detailBusy = $derived(detailState?.kind === 'loading')
  const detailError = $derived(detailState?.kind === 'failed')
  const details = catalogDetails()
  let detailSelection = 0
  let Player = $state<typeof PlayerComponent>()
  let playerLoadFailed = $state(false)
  let searchInput = $state<HTMLInputElement>()
  let searchPanel = $state<HTMLElement>()

  const readyDetail = $derived(detailState?.kind === 'ready' ? detailState.value : undefined)
  const selectedLine = $derived(detailState?.kind === 'ready' ? detailState.line : undefined)
  const line = $derived(readyDetail?.lines.find(item => item.id === selectedLine))
  const visibleWork = $derived((activeDetail?.search?.id === searchVisit?.id
    ? results.find(work => work.id === selected?.id) : undefined) ?? selected)
  const sourceGroups = $derived([
    { title: '推荐资源', sources: visibleWork?.sources.filter(item => item.site.recommendation) ?? [] },
    { title: '其他资源', sources: visibleWork?.sources.filter(item => !item.site.recommendation) ?? [] },
  ])
  const bookmark = $derived.by(() => {
    const saved = visibleWork ? recentById.get(visibleWork.id) : undefined
    const matched = saved && source && sameSource(source, saved.source) ? saved : undefined
    return matched ?? (visibleWork && source && getBookmark(visibleWork.id, source))
  })
  const resumeIndex = $derived(line && bookmark?.line === line.id && bookmark ? episodeIndex(line.episodes, bookmark) : -1)
  const resumeSelection = $derived(selected && source && line && resumeIndex >= 0
    ? identifyEpisode(selected, source, line, resumeIndex) : undefined)
  const resumesPlayback = $derived.by(() => {
    void recent
    return resumeSelection ? getPosition(resumeSelection) > 0 : false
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
        void tick().then(() => focusAfterNavigation(id))
        return
      }
    }
    const target = focus ? document.getElementById(focus) : undefined
    if (target) {
      pendingFocus = undefined
      target.scrollIntoView({ block: 'nearest' })
      if (keyboardMode) target.focus({ preventScroll: true })
    } else if (allowFallback && keyboardMode) {
      main?.focus({ preventScroll: true })
    }
  }

  function transition(next: Route, historyMode: 'push' | 'replace' | 'restore' = 'push', resume?: Recent) {
    if (historyMode !== 'restore') {
      const path = routePath(next)
      if (historyMode === 'push') window.history.pushState(next, '', path)
      else window.history.replaceState(next, '', path)
    }
    const previous = route
    if (previous.page === 'play' && (next.page !== 'play' || next.id !== previous.id)) {
      playerView?.closeAttempt()
      playback = undefined
      recent = getRecent()
    }
    route = next
    const nextDetail = next.page === 'detail' ? next : next.page === 'play' ? next.detail : undefined
    if (nextDetail?.id !== detailVisitId || !nextDetail) {
      details.leave()
      detailVisitId = undefined
      selected = undefined
      detailState = undefined
    }
    if (next.page === 'home') {
      category = categories.find(([id]) => id === next.category)?.[0] ?? categories[0][0]
      searchRequest?.abort()
      if (searchState?.kind === 'loading') searchState = undefined
    }
    if (next.page === 'search') startSearch(next)
    if (next.page === 'detail' && !detailVisitId) void restoreDetail(next, resume)
    if (next.page === 'play') {
      const saved = playbacks.get(next.id)
      if (saved) {
        playback = saved
        loadPlayer(next.id)
      } else {
        transition(next.detail, 'replace')
        return
      }
    }
    const focus = historyMode === 'restore' ? next.focus : undefined
    pendingFocus = focus
    if (!focus) window.scrollTo({ top: 0 })
    void tick().then(() => { if (pendingFocus === focus) focusAfterNavigation(next.id, true) })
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
    return () => { searchRequest?.abort(); details.leave(); stopWarmup() }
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
    hotVisible = 20
    const cached = cachedHot(id)
    hotItems = cached ?? []
    if (!cached) {
      void import('./douban-snapshot.json').then(({ default: data }) => {
        if (!visit.signal.aborted && !hotItems.length) {
          hotItems = data.categories[id as keyof typeof data.categories] ?? []
        }
      }).catch(() => {})
    }
    hotError = false
    const publish = (items: HotItem[]) => {
      if (!visit.signal.aborted && items.length) hotItems = items
    }
    void hot(id, visit.signal, publish).then(async items => {
      publish(items)
      if (!items.length) return
      for (const [other] of categories) {
        if (visit.signal.aborted) break
        if (other !== id) await hot(other, visit.signal, () => {}, 'low').catch(() => {})
      }
    }).catch(error => {
      if (!visit.signal.aborted) {
        hotError = true
        console.info('豆瓣推荐读取失败', id, attempt, error)
      }
    })
    return () => visit.abort()
  })

  $effect(() => {
    if (page !== 'home' || !hotItems.length || !pendingFocus?.startsWith('hot-')) return
    const index = hotItems.findIndex(item => 'hot-' + item.id === pendingFocus)
    if (index >= 0) {
      hotVisible = Math.max(untrack(() => hotVisible), index + 1)
      const id = route.id
      void tick().then(() => focusAfterNavigation(id))
    }
  })

  function clearHistory() {
    historyItems = []
    write('search-history', [])
  }

  function cardMetadata(work: Work) {
    return recent.find(item => item.work.id === work.id)?.work.display ?? work.display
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
    if (!retry && searchVisit?.id === visit.id && searchState &&
        (searchState.kind !== 'loading' || !searchRequest?.signal.aborted)) return
    searchRequest?.abort()
    const request = new AbortController()
    searchRequest = request
    searchVisit = visit
    const works: Work[] = []
    searchState = { kind: 'loading', works }
    resultLimit = 16
    void refreshCatalog()
    void search(visit.query, request.signal, works => {
      if (request.signal.aborted) return
      searchState = { kind: 'loading', works }
      if (route.id === visit.id && pendingFocus) void tick().then(() => focusAfterNavigation(visit.id))
    }).then(report => {
      if (request.signal.aborted) return
      const { works } = searchState!
      searchState = !works.length && report.failed === report.total
        ? { kind: 'failed', works, message: '资源暂不可用' }
        : { kind: 'ready', works }
    }).catch(error => {
      if (request.signal.aborted) return
      console.info('搜索失败', error)
      const { works } = searchState!
      searchState = { kind: 'failed', works, message: '搜索失败' }
    })
  }

  $effect(() => {
    if (page !== 'detail' || detailBusy || !visibleWork || !details.visit) return
    const visit = details.visit
    const items = visibleWork.sources.filter(item => !sameSource(item, source))
    let active = true
    void untrack(async () => {
      for (const item of items) {
        if (!active || visit.signal.aborted) break
        await details.request(item, visit).catch(() => {})
      }
    })
    return () => { active = false }
  })

  async function restoreDetail(entry: DetailRoute, resume?: Recent) {
    detailVisitId = entry.id
    const work = detailWorks.get(entry.id) ?? recentById.get(entry.workId)?.work
    if (entry.search) startSearch(entry.search)
    const expected = work?.sources.find(item => item.site.gateway === entry.source.gateway && item.id === entry.source.id)
    if (work && expected) {
      selected = work
      void loadDetail(expected, { line: entry.line, resume, refresh: !!resume })
      return
    }
    detailState = { kind: 'loading' }
    try {
      const catalog = await gatewayConfig()
      if (detailVisitId !== entry.id) return
      const site = catalog.sites.find(item => item.gateway === entry.source.gateway)
      if (!site) {
        detailState = { kind: 'failed' }
        return
      }
      const resource = { site, id: entry.source.id, title: '', year: '', poster: '', remarks: '' }
      selected = work ?? { id: entry.workId, display: resource, sources: [resource] }
      void loadDetail(resource, { line: entry.line, resume, refresh: !!resume })
    } catch {
      if (detailVisitId === entry.id) detailState = { kind: 'failed' }
    }
  }

  async function loadDetail(nextSource: Source, options: { resume?: Recent; refresh?: boolean; line?: string } = {}) {
    const visit = details.enter()
    const attempt = ++detailSelection
    const previous = detail
    detailState = { kind: 'loading', source: nextSource, previous }
    try {
      const response = await details.request(nextSource, visit, options.refresh)
      if (visit.signal.aborted || attempt !== detailSelection) return
      const loaded = { ...response, source: { ...response.source,
        title: response.source.title || nextSource.title,
        year: /^(19|20)\d{2}$/.test(response.source.year) ? response.source.year : nextSource.year,
      } }
      if (selected && !selected.display.title) {
        const id = workId(loaded.source)
        selected = { id, display: loaded.source, sources: [loaded.source] }
        if (route.page === 'detail' && route.workId !== id) replaceDetail({ ...route, workId: id })
      }
      const bookmark = options.resume ?? (selected && getBookmark(selected.id, nextSource))
      const rememberedLine = loaded.lines.find(item => item.id === (options.line ?? bookmark?.line))
      const directLine = loaded.lines.find(item => item.episodes.every(episode => /\.(?:m3u8|mp4)$/i.test(episode.url.split(/[?#]/, 1)[0])))
      const targetLine = rememberedLine ?? directLine ?? loaded.lines[0]
      detailState = { kind: 'ready', value: loaded, line: targetLine?.id }
      const index = targetLine && targetLine.id === bookmark?.line ? episodeIndex(targetLine.episodes, bookmark) : -1
      if (options.resume && index >= 0) play(index, undefined, true)
      if (page === 'detail' && pendingFocus) {
        const id = route.id
        void tick().then(() => focusAfterNavigation(id))
      }
    } catch (error) {
      if (!visit.signal.aborted && attempt === detailSelection) {
        console.info('详情读取失败', nextSource.site.name, error)
        detailState = { kind: 'failed', source: nextSource, previous }
      }
    }
  }

  function chooseSource(item: Source) {
    if (route.page !== 'detail' || !item.site.gateway) return
    replaceDetail({ ...route, source: { gateway: item.site.gateway, id: item.id }, line: undefined })
    void loadDetail(item)
  }

  function chooseLine(value: string) {
    if (route.page !== 'detail' || detailState?.kind !== 'ready') return
    detailState = { ...detailState, line: value }
    replaceDetail({ ...route, line: value })
  }

  function replaceDetail(entry: DetailRoute) {
    window.history.replaceState(entry, '')
    route = entry
  }
  function sameSource(a: Source, b?: Source) { return b !== undefined && sourceKey(a) === sourceKey(b) }
  function identifyEpisode(work: Work, source: Source, line: Detail['lines'][number], index: number): Selection {
    const episode = line.episodes[index].name
    return { work, source, line: line.id, episode, index }
  }
  function episodeIndex(items: Episode[], bookmark: Bookmark) {
    if (items[bookmark.index]?.name === bookmark.episode) return bookmark.index
    const matches = items.map((item, index) => item.name === bookmark.episode ? index : -1).filter(index => index >= 0)
    return matches.length === 1 ? matches[0] : -1
  }

  let playerModulePromise: Promise<typeof import('./Player.svelte')> | undefined
  const preconnectedOrigins = new Set<string>()
  function preloadPlayer() {
    playerModulePromise ??= import('./Player.svelte').catch(error => {
      playerModulePromise = undefined
      throw error
    })
    void playerModulePromise.catch(() => {})
    void import('./hls-prefetch-playlist.ts').catch(() => {})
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
  let activeWarmup: { targetUrl: string; filterAds: boolean; controller: AbortController } | undefined
  function stopWarmup() {
    activeWarmup?.controller.abort()
    activeWarmup = undefined
  }
  const warmupUrl = $derived(page === 'detail' ? line?.episodes[Math.max(resumeIndex, 0)]?.url : undefined)
  const activePlayUrl = $derived(page === 'play' && playback ? webUrl(playback.episodes[playback.selection.index]?.url ?? '') : '')
  $effect(() => {
    const rawUrl = warmupUrl
    const playUrl = activePlayUrl
    const filterAds = settings.filterAds
    const targetUrl = rawUrl ? webUrl(rawUrl) : ''
    if (targetUrl) {
      if (activeWarmup && activeWarmup.targetUrl === targetUrl && activeWarmup.filterAds === filterAds && !activeWarmup.controller.signal.aborted) {
        return
      }
      stopWarmup()
      const controller = new AbortController()
      activeWarmup = { targetUrl, filterAds, controller }
      preheatEpisode(rawUrl!, filterAds, controller.signal)
      return
    }
    if (playUrl && activeWarmup && activeWarmup.targetUrl === playUrl && activeWarmup.filterAds === filterAds) return
    stopWarmup()
  })

  function open(work: Work, trigger: string, resume?: Recent) {
    preloadPlayer()
    const previous = resume ?? recentById.get(work.id)
    const available = work.sources.filter(item => {
      const key = sourceKey(item)
      return details.state(key) !== 'failed' && details.cached(key)?.lines.length !== 0
    })
    const last = recent[0]
    const choice = resume?.source ??
      (previous && available.find(item => sameSource(item, previous.source))) ??
      (last && available.find(item => item.site.gateway === last.source.site.gateway)) ??
      available[0] ?? work.sources[0]
    const gateway = choice?.site.gateway ?? configuredSites.find(site => site.name === choice?.site.name && !site.ambiguousName)?.gateway
    if (!choice || !gateway) return
    rememberFocus(trigger)
    const entry: DetailRoute = { page: 'detail', id: newRouteId(), workId: work.id,
      source: { gateway, id: choice.id }, search: route.page === 'search' ? route : undefined }
    rememberEntry(detailWorks, entry.id, work)
    transition(entry, 'push', resume)
  }

  function choosePlaybackSource() {
    if (route.page === 'play' && route.fromRecent) transition(route.detail, 'replace')
    else back()
  }

  function play(index: number, options?: PlaybackOptions, fromRecent = false) {
    if (route.page === 'play' && playback) {
      const episode = playback.episodes[index]
      if (!episode) return
      playerView?.closeAttempt()
      playback = { ...playback, options, selection: { ...playback.selection, episode: episode.name, index } }
      rememberEntry(playbacks, route.id, playback)
      return
    }
    const work = visibleWork
    const currentLine = line
    const episode = currentLine?.episodes[index]
    if (route.page !== 'detail' || !work || !currentLine || !episode || !readyDetail) return
    const detailRoute = { ...route, line: currentLine.id, focus: 'episode-' + index }
    const entry: PlayRoute = { page: 'play', id: newRouteId(), detail: detailRoute, fromRecent }
    const selection = identifyEpisode({ ...work, display: cardMetadata(work) }, readyDetail.source, currentLine, index)
    rememberEntry(playbacks, entry.id, { selection, episodes: currentLine.episodes, options })
    replaceDetail(detailRoute)
    transition(entry, fromRecent ? 'replace' : 'push')
  }

  function loadPlayer(id: string) {
    if (Player) return
    playerLoadFailed = false
    preloadPlayer()
    void playerModulePromise!.then(module => { Player = module.default }).catch(() => {
      if (route.id === id) playerLoadFailed = true
    })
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
  onkeydown={event => { pendingFocus = undefined; if (!event.metaKey && !event.ctrlKey && !event.altKey) keyboardMode = true }}
  onpointerdown={() => { pendingFocus = undefined; keyboardMode = false }} />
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
    onbeforetoggle={event => { if (event.newState === 'open') query = '' }}>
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
            <li><button onclick={() => void runSearch(item)}>{item}</button></li>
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
      {hotError}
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
      errorMessage={searchState?.kind === 'failed' ? searchState.message : undefined}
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
      cachedDetail={details.cached}
      sourceState={details.state}
      onBack={back}
      onPlay={index => play(index)}
      onChooseSource={chooseSource}
      onChooseLine={chooseLine}
      onRetryDetail={() => { if (source) void loadDetail(source, { refresh: true }) }}
      onRetryRestore={() => { if (route.page === 'detail') void restoreDetail(route) }}
    />
  {:else if page === 'play' && playback}
    {#if Player}
      <Player bind:this={playerView} selection={playback.selection} episode={playback.episodes[playback.selection.index]} {settings} danmakuServer={effectiveDanmakuServer}
        inherited={playback.options} playbackEpisodes={playback.episodes}
        onBack={back} onChooseSource={choosePlaybackSource} onDanmakuSettings={openDanmakuSettings} onSelectEpisode={play} />
      <dialog class="settings-page" bind:this={playbackSettingsDialog} aria-labelledby="player-settings-heading"
        onclose={() => { settingsDialogTrigger?.focus({ preventScroll: true }); settingsDialogTrigger = null }}>
        <form method="dialog" class="dialog-header">
          <h2 id="player-settings-heading">弹幕设置</h2>
          <button class="quiet">关闭</button>
        </form>
        <DanmakuServerForm
          inPlayer={true}
          {defaultDanmaku}
          savedServer={settings.danmakuServer}
          onSave={applyServer}
        />
      </dialog>
    {:else if playerLoadFailed}
      <p role="alert">播放器加载失败</p>
      <div class="error-actions">
        <button class="primary" onclick={() => location.reload()}>刷新页面</button>
        <button class="quiet" onclick={back}>← 返回</button>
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
