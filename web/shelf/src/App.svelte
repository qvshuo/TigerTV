<script lang="ts">
  import Check from '@lucide/svelte/icons/check'
  import Settings from '@lucide/svelte/icons/settings'
  import { onMount, tick } from 'svelte'
  import SiteHeader from '../../ui/SiteHeader.svelte'
  import SearchMenu from '../../ui/SearchMenu.svelte'
  import SearchCard from '../../ui/SearchCard.svelte'
  import SourceChoice from '../../ui/SourceChoice.svelte'
  import Poster from '../../ui/Poster.svelte'

  import type { EpisodeStatus, Progress, State, Subscription, Source, Work } from '../../common/shelf.ts'

  type Route =
    | { kind: 'home'; focus?: string; scroll?: number }
    | { kind: 'settings'; focus?: string; scroll?: number }
    | { kind: 'search'; query: string; focus?: string; scroll?: number }
    | { kind: 'preview'; query: string; work: Work; sourceIndex: number; focus?: string; scroll?: number }
    | { kind: 'subscription'; id: number; focus?: string; scroll?: number }

  const episodeStatusLabels: Record<EpisodeStatus, string> = {
    baseline: '未保存',
    pending: '等待中',
    saving: '保存中',
    retry: '待重试',
    missing: '文件缺失',
    saved: '已保存',
  }

  let data = $state.raw<State>()
  let route = $state.raw<Route>({ kind: 'home' })
  let panel = $state<HTMLElement>()
  let removeDialog = $state<HTMLDialogElement>()
  let searching = $state(false)
  let request: AbortController | undefined
  let resultQuery = ''
  let results = $state.raw<Work[]>()
  let preview = $state.raw<string[]>()
  let operation = $state.raw<{ action: string; id?: number }>()
  const busy = $derived(!!operation)
  const checkingId = $derived(operation?.action === 'check' ? operation.id : undefined)
  let offline = $state(false)
  let message = $state('')
  let polling: AbortController | undefined
  let mediaDirDraft = $state('')
  let mediaDirInput = $state<HTMLInputElement>()
  let settingsNotice = $state('')
  let settingsError = $state('')
  let settingsNoticeAt = $state(0)
  const savedMediaDir = $derived(data?.settings.mediaDir ?? '/media')
  const defaultMediaDir = $derived(data?.settings.defaultMediaDir ?? '/media')
  const normalizedMediaDir = $derived(mediaDirDraft.trim())
  const canSaveMediaDir = $derived(!!data && !busy && (normalizedMediaDir || defaultMediaDir) !== savedMediaDir)

  $effect(() => {
    if (!settingsNoticeAt) return
    const timer = window.setTimeout(() => { settingsNoticeAt = 0 }, 2500)
    return () => { window.clearTimeout(timer) }
  })

  const selectedWork = $derived(route.kind === 'preview' ? route.work : undefined)
  const active = $derived.by(() => {
    const current = route
    if (current.kind === 'subscription') return data?.subscriptions.find(item => item.id === current.id)
    if (current.kind === 'preview') return subscriptionForWork(current.work)
  })
  const detail = $derived(active ?? selectedWork)
  const selectedSource = $derived(route.kind === 'preview' ? route.work.sources[route.sourceIndex] ?? route.work.sources[0] : undefined)
  const submitted = $derived(route.kind === 'search' || route.kind === 'preview' ? route.query : '')
  const pageTitle = $derived.by(() => {
    switch (route.kind) {
      case 'home': return '小老虎来追剧'
      case 'settings': return '设置'
      case 'search': return route.query + '的搜索结果'
      case 'preview': return route.work.title
      case 'subscription': return active?.title || '订阅详情'
    }
  })

  function subscriptionForWork(work: Work) {
    return data?.subscriptions.find(item => item.workId === work.id || work.sources.some(src => src.site === item.site && src.vod === item.vod))
  }

  async function api<T>(action: string, body?: object, signal?: AbortSignal): Promise<T> {
    const response = await fetch('/api/' + action, {
      signal,
      ...(body ? {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
      } : { priority: data ? 'low' as const : 'auto' as const }),
    })
    if (response.redirected || response.status === 401) throw new Error('请刷新页面重新登录')
    if (response.status === 403) throw new Error('请求被拒绝，请检查访问地址')
    if (!response.headers.get('content-type')?.includes('application/json')) throw new Error('服务暂不可用')
    const value = await response.json().catch(() => { throw new Error('服务响应异常') })
    if (!response.ok) throw new Error(value?.message || '操作失败')
    return value
  }

  async function refresh(progressOnly = false) {
    if (polling || busy) return
    const controller = new AbortController()
    polling = controller
    const { signal } = controller
    try {
      if (progressOnly && data) {
        const progress = await api<Progress>('progress', undefined, signal)
        if (signal.aborted) return
        if (progress.revision === data.revision && progress.saving?.id === data.saving?.id && progress.saving?.episode === data.saving?.episode) {
          data = { ...data, ...progress }
          offline = false
          return
        }
      }
      const id = active?.id
      const next = await api<State>(id ? 'state/' + id : 'state', undefined, signal)
      if (signal.aborted) return
      const initial = !data
      if (id && data) {
        const updated = next.subscriptions[0]
        next.subscriptions = data.subscriptions.flatMap(item => item.id !== id ? item : updated ?? [])
      }
      data = next
      if (initial) {
        mediaDirDraft = next.settings.mediaDir
        const restored = history.state as Route | null
        applyRoute(restored ?? (location.hash === '#settings' ? { kind: 'settings' } : { kind: 'home' }))
      }
      if (route.kind === 'subscription' && !active) {
        history.replaceState({ kind: 'home' }, '', location.pathname)
        applyRoute({ kind: 'home' })
      }
      offline = false
    } catch {
      if (!signal.aborted) offline = true
    } finally {
      if (polling === controller) polling = undefined
    }
  }

  onMount(() => {
    const previous = history.scrollRestoration
    history.scrollRestoration = 'manual'
    void refresh()
    let lastPoll = Date.now()
    let lastFull = lastPoll
    const timer = setInterval(() => {
      if (document.hidden || busy) return
      const tracking = active && (data?.saving ? data.saving.id === active.id : active.pending > active.retries)
      const now = Date.now()
      if (!tracking && now - lastPoll < 10000) return
      lastPoll = now
      const full = now - lastFull >= 60000
      if (full) lastFull = now
      void refresh(!full)
    }, 1000)
    function restore(event: PopStateEvent) {
      if (data) applyRoute((event.state as Route | null) ?? { kind: 'home' })
    }
    function resume() {
      if (!document.hidden) void refresh()
    }
    document.addEventListener('visibilitychange', resume)
    window.addEventListener('popstate', restore)
    return () => {
      history.scrollRestoration = previous
      clearInterval(timer)
      polling?.abort()
      request?.abort()
      document.removeEventListener('visibilitychange', resume)
      window.removeEventListener('popstate', restore)
    }
  })

  function beginRequest() {
    request?.abort()
    request = new AbortController()
    return request.signal
  }

  async function loadPreview(item: Source) {
    const signal = beginRequest()
    preview = undefined
    message = ''
    try {
      const names = await api<string[]>('episodes', { site: item.site, vod: item.vod }, signal)
      if (!signal.aborted) preview = names
    } catch {
      if (!signal.aborted) message = '选集加载失败'
    }
  }

  async function runSearchRequest(keyword: string) {
    const signal = beginRequest()
    searching = true
    results = undefined
    message = ''
    try {
      const works = await api<Work[]>('search', { query: keyword }, signal)
      if (signal.aborted) return
      results = works
      resultQuery = keyword
    } catch (error) {
      if (!signal.aborted) message = error instanceof Error ? error.message : '搜索失败'
    } finally {
      if (!signal.aborted) searching = false
    }
  }

  function applyRoute(next: Route) {
    panel?.hidePopover()
    request?.abort()
    searching = false
    message = ''
    preview = undefined
    const leavingSubscription = route.kind === 'subscription'
    const id = next.kind === 'subscription' ? next.id : undefined
    if (id !== undefined && !data?.subscriptions.some(item => item.id === id)) {
      next = { kind: 'home' }
      history.replaceState(next, '', location.pathname)
    }
    if (next.kind === 'settings' && data) {
      mediaDirDraft = data.settings.mediaDir
      settingsError = ''
      settingsNotice = ''
      settingsNoticeAt = 0
    }
    route = next
    if (leavingSubscription) {
      polling?.abort()
      polling = undefined
      void refresh()
    }
    if (next.kind === 'preview' && !active) {
      if (selectedSource) void loadPreview(selectedSource)
    } else if (next.kind === 'search' && (!results || resultQuery !== next.query)) {
      void runSearchRequest(next.query)
    }
    void tick().then(() => {
      if (route !== next) return
      const target = next.focus && document.getElementById(next.focus)
      if (target) target.focus({ preventScroll: true })
      else document.querySelector<HTMLElement>('main h1')?.focus({ preventScroll: true })
      window.scrollTo(0, next.scroll ?? 0)
    })
  }

  function hashFor(next: Route) {
    switch (next.kind) {
      case 'settings': return '#settings'
      case 'search': return '#search'
      case 'preview':
      case 'subscription': return '#detail'
      default: return ''
    }
  }

  function navigate(next: Route, focus?: string) {
    history.replaceState({ ...route, focus, scroll: window.scrollY }, '')
    history.pushState(next, '', location.pathname + hashFor(next))
    applyRoute(next)
  }

  function chooseSource(sourceIndex: number) {
    if (route.kind !== 'preview' || route.sourceIndex === sourceIndex) return
    const next: Route = { ...route, sourceIndex }
    route = next
    history.replaceState(next, '')
    if (selectedSource) void loadPreview(selectedSource)
  }

  function runSearch(keyword: string) {
    if (route.kind === 'search' && route.query === keyword) {
      void runSearchRequest(keyword)
      return
    }
    results = undefined
    navigate({ kind: 'search', query: keyword })
  }

  async function mutate(action: string, body: object) {
    if (busy) return
    const origin = route
    request?.abort()
    searching = false
    polling?.abort()
    polling = undefined
    operation = { action, id: 'id' in body && typeof body.id === 'number' ? body.id : undefined }
    message = ''
    try {
      data = await api<State>(action, body)
      offline = false
      if (route !== origin) return
      if (action === 'subscribe' && 'site' in body && 'vod' in body) {
        const added = data.subscriptions.find(item => item.site === body.site && item.vod === body.vod)
        if (!added) throw new Error('未找到订阅')
        route = { kind: 'subscription', id: added.id }
        history.replaceState(route, '')
        preview = undefined
        await tick()
        const heading = document.getElementById('episode-heading')
        heading?.focus({ preventScroll: true })
        if (heading && heading.getBoundingClientRect().top < 0) heading.scrollIntoView({ block: 'start' })
      } else if (action === 'remove') {
        history.back()
      }
    } catch (e) {
      if (route === origin) message = e instanceof Error ? e.message : '操作失败'
    } finally {
      operation = undefined
    }
  }

  function subscribe(episode?: string) {
    if (selectedSource) void mutate('subscribe', { site: selectedSource.site, vod: selectedSource.vod, episode })
  }

  function subscriptionStatus(item: Subscription, current: State) {
    if (current.saving?.id === item.id) {
      const { completed, total, episode } = current.saving
      return (total && completed === total ? '正在整理 ' : '正在保存 ') + episode
    }
    if (item.missing) return item.missing + ' 个文件缺失'
    if (current.checking === item.id || checkingId === item.id) return '正在检查'
    if (item.retries) return '保存失败，待重试'
    if (item.status === 'ended') return item.pending ? item.pending + ' 集待保存' : '已完结'
    if (item.lastError) return '检查失败，稍后重试'
    if (item.pending) return item.pending + ' 集待保存'
    return ''
  }

  function formatTime(seconds: number) {
    return new Date(seconds * 1000).toLocaleString('zh-CN', { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' })
  }

  function formatBytes(bytes: number) {
    if (!Number.isFinite(bytes) || bytes <= 0) return '0 B'
    if (bytes >= 1024 ** 3) return (bytes / 1024 ** 3).toFixed(1) + ' GiB'
    if (bytes >= 1024 ** 2) return (bytes / 1024 ** 2).toFixed(1) + ' MiB'
    if (bytes >= 1024) return (bytes / 1024).toFixed(1) + ' KiB'
    return bytes + ' B'
  }

  async function saveMediaDir(target: string) {
    if (busy || !data) return
    operation = { action: 'settings' }
    settingsError = ''
    settingsNotice = ''
    settingsNoticeAt = 0
    polling?.abort()
    polling = undefined
    try {
      const next = await api<State>('settings', { mediaDir: target })
      data = next
      mediaDirDraft = next.settings.mediaDir
      offline = false
      settingsNotice = target === '' || target === next.settings.defaultMediaDir ? '已恢复默认' : '已保存'
      settingsNoticeAt = Date.now()
    } catch (error) {
      settingsError = error instanceof Error ? error.message : '保存失败'
      mediaDirInput?.focus()
    } finally {
      operation = undefined
    }
  }
</script>

<svelte:head><title>{pageTitle} · TigerShelf</title></svelte:head>
<SiteHeader title="小老虎来追剧" icon="/icon-192.png" home={route.kind === 'home'}
  onHome={() => { if (!busy && route.kind !== 'home') navigate({ kind: 'home' }) }}>
  <SearchMenu bind:panel {submitted} loading={searching} disabled={!data || busy}
    maxlength={100} onSearch={runSearch} />
  <a class="nav-link" title="设置" href="#settings" aria-label="设置"
    aria-current={route.kind === 'settings' ? 'page' : undefined}
    onclick={event => { event.preventDefault(); if (!busy && route.kind !== 'settings') navigate({ kind: 'settings' }) }}>
    <Settings size={24} aria-hidden="true" />
  </a>
</SiteHeader>
<main id="content" class="shell page" tabindex="-1">
  {#if offline}
    <div class="feedback"><p role="alert">无法连接 TigerShelf</p><button class="quiet" onclick={() => refresh()}>重试</button></div>
  {:else if !data}
    <p class="muted inline-status" role="status"><span class="spinner" aria-hidden="true"></span>正在加载订阅</p>
  {/if}
  {#if data}
    {#if route.kind !== 'settings' && (!data.storage.writable || data.storage.lowSpace)}
      <div class="feedback storage-alert">
        <p class="alert" role="alert">
          {!data.storage.writable ? (data.storage.error || '媒体目录不可写，已暂停保存') : `可用空间不足（剩余 ${formatBytes(data.storage.availableBytes)}），已暂停保存`}
        </p>
        <button class="quiet" disabled={busy} onclick={() => navigate({ kind: 'settings' })}>前往设置</button>
      </div>
    {/if}
    {#if route.kind === 'settings'}
      {const storage = $derived(data.storage)}
      {const usedBytes = $derived(Math.max(0, storage.totalBytes - storage.availableBytes))}
      {const statusText = $derived(settingsError || (settingsNoticeAt ? settingsNotice : ''))}
      <div class="settings-page">
        <h1 tabindex="-1">设置</h1>
        <section class="detail-section" aria-labelledby="storage-settings-heading">
          <h2 id="storage-settings-heading" class="catalog-lead">存储</h2>
          <form class="settings-form" onsubmit={event => {
            event.preventDefault()
            if (!canSaveMediaDir) return
            void saveMediaDir(normalizedMediaDir || defaultMediaDir)
          }} novalidate>
            <div class="form-field">
              <label for="media-dir">媒体保存目录</label>
              <div class="search-form">
                <input
                  id="media-dir"
                  type="text"
                  bind:this={mediaDirInput}
                  bind:value={mediaDirDraft}
                  placeholder={defaultMediaDir}
                  disabled={busy}
                  aria-invalid={!!settingsError}
                  aria-describedby={statusText ? 'media-dir-status' : undefined}
                  oninput={() => { settingsError = ''; settingsNoticeAt = 0 }}
                />
                <button class="primary" disabled={!canSaveMediaDir}>保存</button>
                {#if savedMediaDir !== defaultMediaDir}
                  <button type="button" class="quiet" disabled={busy}
                    onclick={() => { void saveMediaDir(defaultMediaDir); mediaDirInput?.focus() }}>恢复默认</button>
                {/if}
              </div>
            </div>
            <p class={settingsError ? 'alert' : 'muted'} role={settingsError ? 'alert' : 'status'} id="media-dir-status" hidden={!statusText}>{statusText}</p>
            <p class="muted storage-hint">修改后新保存的剧集与媒体库扫描将使用新目录，原目录文件保留不自动移动；Docker 部署需确保该路径已在容器中挂载且可写。</p>
          </form>
        </section>
        <section class="detail-section" aria-labelledby="storage-status-heading">
          <h2 id="storage-status-heading">存储状态</h2>
          <div class="storage-row">
            <span>目录状态</span>
            <span class={!storage.writable || storage.lowSpace ? 'alert' : 'muted'}>
              {#if !storage.writable}
                {storage.error || '不可写'}
              {:else if storage.lowSpace}
                空间不足（低于 {formatBytes(storage.minFreeBytes)}）
              {:else}
                正常可写
              {/if}
            </span>
          </div>
          {#if storage.totalBytes > 0}
            <div class="storage-row storage-space">
              <div class="storage-space-meta">
                <span>磁盘空间</span>
                <span class="muted">可用 {formatBytes(storage.availableBytes)} / 共 {formatBytes(storage.totalBytes)}</span>
              </div>
              <progress aria-label="磁盘已用空间" max={storage.totalBytes} value={usedBytes}></progress>
            </div>
          {/if}
          <div class="storage-row">
            <span>暂存缓存</span>
            <span class="muted">{formatBytes(storage.cacheBytes)}</span>
          </div>
        </section>
      </div>
    {:else if message && !detail}<p class="alert status-note" role="alert">{message}</p>{/if}
    {#if route.kind !== 'settings' && detail}
      {const source = $derived(active ?? selectedSource)}
      {const meta = $derived([detail.year === '0' ? '' : detail.year, source?.name].filter(Boolean).join(' · '))}
      <div class="page-actions">
        <button class="quiet" disabled={busy} onclick={() => history.back()}>← 返回</button>
        {#if active}
          <button class="text-action" disabled={busy} aria-haspopup="dialog" onclick={() => removeDialog?.showModal()}>移除订阅</button>
        {/if}
      </div>
      <div class="work-overview">
        {#key detail.poster}
          <Poster title={detail.title} candidates={[detail.poster]} eager priority />
        {/key}
        <div class="work-summary">
          <h1 tabindex="-1">{detail.title}</h1>
          {#if meta}<p class="muted work-meta">{meta}</p>{/if}
          {#if active}
            {const item = $derived(active)}
            {const checking = $derived(data.checking === item.id || checkingId === item.id)}
            <button class="primary hero-action" disabled={busy || (item.status === 'active' && data.checking !== 0)}
              aria-busy={checking} onclick={() => void mutate(item.status === 'ended' ? 'resume' : 'check', { id: item.id })}>
              {checking ? '正在检查' : item.status === 'ended' ? '恢复追更' : '立即检查'}
            </button>
          {:else}
            <button class="primary hero-action" disabled={busy || !selectedSource || !preview?.length}
              aria-busy={busy} onclick={() => subscribe()}>
              {busy ? '正在订阅' : '开始订阅'}
            </button>
          {/if}
          {#if message}<p role="alert" class="alert work-meta">{message}</p>{/if}
        </div>
      </div>
      {#if active}
        {const item = $derived(active)}
        <section class="detail-section" aria-labelledby="episode-heading">
          <div class="section-heading">
            <h2 id="episode-heading" tabindex="-1">保存进度</h2>
            <small>已保存 {item.saved} 项</small>
          </div>
          <div class="progress-summary">
            <span role="status">{subscriptionStatus(item, data) || '追更中'}</span>
            <small>{item.status === 'ended' ? '上次检查' : '下次检查'} {formatTime(item.status === 'ended' ? item.checked : item.due)}</small>
            {#if item.missing}
              <button class="quiet" disabled={busy} onclick={() => void mutate('restore', { id: item.id })}>补存缺失文件</button>
            {/if}
            {#if item.retries}
              <button class="quiet" disabled={busy} onclick={() => void mutate('retry', { id: item.id })}>重试保存</button>
            {/if}
          </div>
          <ul class={['episode-status-grid', { wide: item.episodes.some(ep => ep.name.length > 10) }]}>
            {#each item.episodes as ep (ep.name)}
              <li class="episode-status-item" data-status={ep.status} title={ep.lastError || episodeStatusLabels[ep.status]} aria-label={ep.name + ' ' + episodeStatusLabels[ep.status]}>
                <span class="episode-label">
                  {#if ep.status === 'saved'}
                    <Check size={16} aria-hidden="true" />
                  {:else if ep.status === 'saving'}
                    <span class="spinner" aria-hidden="true"></span>
                  {/if}
                  {ep.name}
                </span>
                {#if ep.status === 'missing' || ep.status === 'retry'}
                  <small>{ep.lastError || episodeStatusLabels[ep.status]}</small>
                {/if}
                {#if ep.status === 'saving' && data.saving}
                  <progress class="save-progress" aria-label={ep.name + ' 保存进度'}
                    max={data.saving.total || 1} value={data.saving.total ? data.saving.completed : undefined}></progress>
                {/if}
              </li>
            {/each}
          </ul>
        </section>
        <dialog bind:this={removeDialog} aria-labelledby="remove-dialog-title">
          <div class="dialog-header">
            <h2 id="remove-dialog-title">移除订阅？</h2>
          </div>
          <p class="dialog-body">《{item.title}》已保存的文件会保留。</p>
          <div class="dialog-actions">
            <button class="quiet" type="button" onclick={() => removeDialog?.close()}>取消</button>
            <button class="danger" disabled={busy}
              onclick={() => { removeDialog?.close(); void mutate('remove', { id: item.id }) }}>移除</button>
          </div>
        </dialog>
      {:else if selectedWork}
        <section class="detail-section" aria-labelledby="resources-heading">
          <h2 id="resources-heading">资源</h2>
          <div class="source-grid">
            {#each selectedWork.sources as item, index (item.site + ':' + item.vod)}
              <SourceChoice label={item.name} active={item === selectedSource} loading={!preview && !message}
                disabled={busy} onSelect={() => chooseSource(index)} />
            {/each}
          </div>
        </section>
        <section class="detail-section" aria-labelledby="episode-heading">
          <div class="section-heading">
            <h2 id="episode-heading">从此集开始保存</h2>
            {#if selectedSource?.remarks}<small>{selectedSource.remarks}</small>{/if}
          </div>
          {#if preview?.length}
            <div class={['episode-grid', { wide: preview.some(name => name.length > 10) }]}>
              {#each preview as name}
                <button class="choice" disabled={busy} title={'从' + name + '开始保存'}
                  onclick={() => subscribe(name)}>
                  {name}
                </button>
              {/each}
            </div>
          {:else if preview}
            <p class="muted" role="status">暂无剧集</p>
          {:else if message && selectedSource}
            <button class="quiet" onclick={() => selectedSource && void loadPreview(selectedSource)}>重试</button>
          {:else}
            <p class="muted inline-status" role="status"><span class="spinner" aria-hidden="true"></span><span>正在加载剧集</span></p>
          {/if}
        </section>
      {/if}
    {:else if route.kind === 'search'}
      <h1 class="catalog-lead search-results-title" tabindex="-1">
        <span>“{route.query}”的搜索结果</span>
        {#if searching}<span class="spinner" role="status" aria-label="正在搜索"></span>{/if}
      </h1>
      {#if results?.length}
        <ul class="poster-grid">
          {#each results as work, index (work.id)}
            {const subscribed = $derived(subscriptionForWork(work))}
            <SearchCard id={work.id} title={work.title} year={work.year} count={work.sources.length}
              status={subscribed ? '已订阅' : work.sources[0]?.remarks} candidates={[work.poster]} {index} disabled={busy}
              onOpen={() => navigate(subscribed ? { kind: 'subscription', id: subscribed.id }
                : { kind: 'preview', query: submitted, work, sourceIndex: 0 }, 'result-' + work.id)} />
          {/each}
        </ul>
      {:else if results}
        <p class="muted status-note" role="status">未找到相关作品</p>
      {:else if !searching}
        <button class="quiet" onclick={() => void runSearchRequest(submitted)}>重试</button>
      {/if}
    {:else if route.kind === 'home'}
      <h1 class="catalog-lead" tabindex="-1">我的订阅</h1>
      {#if !data.subscriptions.length && !offline}
        <p class="muted" role="status">还没有订阅</p>
      {/if}
      {#each ['active', 'ended'] as const as group}
        {const items = $derived(data.subscriptions.filter(item => item.status === group))}
        {#if items.length}
          <section class="catalog-section">
            <div class="section-heading"><h2>{group === 'ended' ? '已完结' : '追更中'}</h2><small>{items.length} 部</small></div>
            <ul class="poster-grid">
              {#each items as item (item.id)}
                {const status = $derived(subscriptionStatus(item, data))}
                <li><button class="poster-card" id={'subscription-' + item.id}
                  onclick={() => navigate({ kind: 'subscription', id: item.id }, 'subscription-' + item.id)}>
                  <Poster title={item.title} candidates={[item.poster]} />
                  <strong>{item.title}</strong>
                  {#if data.saving?.id === item.id}
                    <progress aria-label={item.title + ' 保存进度'} max={data.saving.total || 1}
                      value={data.saving.total ? data.saving.completed : undefined}></progress>
                  {/if}
                  <small>{item.name} · 已保存 {item.saved} 项</small>
                  {#if status && status !== '已完结'}<small>{status}</small>{/if}
                </button></li>
              {/each}
            </ul>
          </section>
        {/if}
      {/each}
    {/if}
  {/if}
</main>

<style>
  .page-actions .text-action { min-height: var(--control-height); }
  .storage-alert { margin-bottom: var(--space-3); }
  .storage-hint { font-size: var(--control-font); line-height: 1.6; }
  .storage-row {
    display: flex; align-items: center; justify-content: space-between; min-height: var(--target-size);
    gap: var(--space-4); border-bottom: 1px solid var(--line); font-size: var(--control-font);
  }
  .storage-space { display: grid; gap: var(--space-2); padding-block: var(--space-3); }
  .storage-space-meta { display: flex; align-items: center; justify-content: space-between; gap: var(--space-4); }
  .storage-space progress { margin-top: 0; }
  .progress-summary {
    display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-2) var(--space-3);
    margin-bottom: var(--space-3); font-size: var(--control-font);
  }
  .episode-status-item {
    position: relative; isolation: isolate; overflow: hidden;
    display: grid; align-content: center; gap: var(--space-1); min-height: var(--control-height);
    padding: var(--space-2); border-radius: var(--radius-control); border: 1px solid var(--line);
    background: var(--surface); color: var(--muted);
    font-size: var(--control-font); text-align: center; overflow-wrap: anywhere;
  }
  .episode-label { display: flex; align-items: center; justify-content: center; gap: var(--space-1); }
  .episode-label :is(:global(svg), .spinner) { flex: none; }
  .episode-status-item[data-status="baseline"] { background: transparent; border-style: dashed; }
  .episode-status-item[data-status="saved"] {
    color: var(--accent); background: var(--selected-fill); border-color: var(--selected-fill); font-weight: var(--label-weight);
  }
  .episode-status-item[data-status="saving"] { color: var(--accent); border-color: var(--accent); }
  .episode-status-item small { color: var(--danger); }
  .save-progress {
    position: absolute; inset: 0; z-index: -1;
    width: 100%; height: 100%; margin: 0; border-radius: 0;
  }
  .save-progress::-webkit-progress-bar { border-radius: 0; }
  .save-progress::-webkit-progress-value { background: var(--control-line); border-radius: 0; }
  .save-progress::-moz-progress-bar { background: var(--control-line); border-radius: 0; }
</style>
