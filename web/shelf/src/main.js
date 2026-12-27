import './app.css'
import { api, formatBytes } from './api.ts'
import { siteHeader } from '../../ui/header.js'
import { button, el, icon, spinner, loading, feedback, backButton, section, replaceContent } from '../../ui/dom.js'
import { fillEpisodeGrid, poster, posterCard, searchCard, searchHeading, sourceChoice, workOverview } from '../../ui/catalog.js'
import { storageSettings } from './settings.js'

const header = siteHeader({
  title: '小老虎来追剧', logo: '/icon-192.png', maxlength: 100, onSearch: runSearch,
  onHome: () => { if (route.kind !== 'home') navigate({ kind: 'home' }) },
  onSettings: () => { if (route.kind !== 'settings') navigate({ kind: 'settings' }) },
})
const { main } = header
let route = { kind: 'home' }
let data, request, polling, search, preview, operation, settings
let offline = false
let message = ''

function active() {
  if (route.kind === 'subscription') return data?.byId.get(route.id)
  if (route.kind === 'preview') return subscriptionForWork(route.work)
}

function selectedSource() {
  if (route.kind === 'preview') return route.work.sources[route.sourceIndex] ?? route.work.sources[0]
}

function indexedState(state) {
  const { subscriptions } = state
  const byId = new Map()
  const byWork = new Map()
  const bySite = new Map()
  for (let i = subscriptions.length - 1; i >= 0; i--) {
    const item = subscriptions[i]
    byId.set(item.id, item)
    byWork.set(item.workId, i)
    if (!bySite.has(item.site)) bySite.set(item.site, new Map())
    bySite.get(item.site).set(item.vod, i)
  }
  return { ...state, byId, byWork, bySite }
}

function subscriptionForWork(work) {
  if (!data) return
  let first = data.byWork.get(work.id) ?? Infinity
  for (const { site, vod } of work.sources) {
    const index = data.bySite.get(site)?.get(vod)
    if (index < first) first = index
  }
  return data.subscriptions[first]
}

async function refresh(progressOnly = false) {
  if (polling || operation) return
  const controller = new AbortController()
  polling = controller
  const { signal } = controller
  try {
    const item = active()
    if (progressOnly && data && (!item || item.episodes)) {
      const progress = await api('progress', undefined, signal)
      if (signal.aborted) return
      if (progress.revision === data.revision && progress.saving?.id === data.saving?.id &&
          progress.saving?.episode === data.saving?.episode) {
        const previous = data
        data = { ...data, ...progress }
        const reconnect = offline
        offline = false
        if (reconnect) render()
        else refreshProgress(previous)
        return
      }
    }
    const id = item?.id
    const next = await api(id ? 'state/' + id : 'state', undefined, signal)
    if (signal.aborted) return
    const initial = !data
    if (id && data) {
      const updated = next.subscriptions[0]
      const summaries = next.revision === data.revision ? data : await api('state', undefined, signal)
      if (signal.aborted) return
      next.subscriptions = summaries.subscriptions.flatMap(item => item.id !== id ? item : updated ?? [])
    }
    const unchanged = !offline && data?.revision === next.revision &&
      data.storage.writable === next.storage.writable && data.storage.lowSpace === next.storage.lowSpace &&
      data.storage.error === next.storage.error
    data = indexedState(next)
    offline = false
    if (unchanged && (route.kind === 'search' || (route.kind === 'preview' && !active()))) {
      return
    }
    if (initial) {
      applyRoute(history.state ?? (location.hash === '#settings' ? { kind: 'settings' } : { kind: 'home' }))
    } else if (route.kind === 'subscription' && !active()) {
      history.replaceState({ kind: 'home' }, '', location.pathname)
      applyRoute({ kind: 'home' })
    } else render()
  } catch (error) {
    if (!signal.aborted) {
      offline = true
      render()
    }
  } finally {
    if (polling === controller) polling = undefined
  }
}

function start() {
  history.scrollRestoration = 'manual'
  void refresh()
  let lastPoll = Date.now()
  let lastFull = lastPoll
  setInterval(() => {
    if (document.hidden || operation) return
    const item = active()
    const tracking = item && (data?.saving ? data.saving.id === item.id : item.pending > item.retries)
    const now = Date.now()
    if (!tracking && now - lastPoll < 10000) return
    lastPoll = now
    const full = now - lastFull >= 60000
    if (full) lastFull = now
    void refresh(!full)
  }, 1000)
  function restore(event) {
    if (data) applyRoute((event.state) ?? { kind: 'home' })
  }
  function resume() {
    if (!document.hidden) void refresh()
  }
  document.addEventListener('visibilitychange', resume)
  window.addEventListener('popstate', restore)
}

function beginRequest() {
  request?.abort()
  request = new AbortController()
  return request.signal
}

async function loadPreview(item) {
  const signal = beginRequest()
  preview = { kind: 'loading' }
  message = ''
  render()
  try {
    const names = await api('episodes', { site: item.site, vod: item.vod }, signal)
    if (!signal.aborted) preview = { kind: 'ready', names }
  } catch (error) {
    if (!signal.aborted) preview = { kind: 'failed', error: error instanceof Error ? error.message : '选集加载失败' }
  } finally {
    if (!signal.aborted) render()
  }
}

async function runSearchRequest(query) {
  const signal = beginRequest()
  search = { kind: 'loading', query }
  render()
  document.getElementById('search-heading')?.focus({ preventScroll: true })
  try {
    const works = await api('search', { query }, signal)
    if (!signal.aborted) search = { kind: 'ready', query, works }
  } catch (error) {
    if (!signal.aborted) search = { kind: 'failed', query, error: error instanceof Error ? error.message : '搜索失败' }
  }
  if (signal.aborted) return
  const focusResults = document.querySelector('#search-heading:focus-visible')
  render()
  if (focusResults) main.querySelector('.poster-card')?.focus()
}

function applyRoute(next) {
  if (removeDialog.open) removeDialog.close()
  header.panel.hidePopover()
  request?.abort()
  if (search?.kind === 'loading') search = undefined
  message = ''
  preview = undefined
  const leavingSubscription = !!active()
  const id = next.kind === 'subscription' ? next.id : undefined
  if (id !== undefined && !data?.byId.has(id)) {
    next = { kind: 'home' }
    history.replaceState(next, '', location.pathname)
  }
  route = next
  if (leavingSubscription || active()) {
    polling?.abort()
    polling = undefined
    void refresh()
  }
  if (next.kind === 'preview' && !active()) {
    const source = selectedSource()
    if (source) void loadPreview(source)
    else render()
  } else if (next.kind === 'search' && (search?.kind !== 'ready' || search.query !== next.query)) {
    void runSearchRequest(next.query)
  } else render()
  queueMicrotask(() => {
    if (route !== next) return
    const target = next.focus && document.getElementById(next.focus)
    if (target) target.focus({ preventScroll: true })
    else main.querySelector('h1')?.focus({ preventScroll: true })
    window.scrollTo(0, next.scroll ?? 0)
  })
}

function hashFor(next) {
  switch (next.kind) {
    case 'settings': return '#settings'
    case 'search': return '#search'
    case 'preview':
    case 'subscription': return '#detail'
    default: return ''
  }
}

function navigate(next, focus) {
  history.replaceState({ ...route, focus, scroll: window.scrollY }, '')
  history.pushState(next, '', location.pathname + hashFor(next))
  applyRoute(next)
}

function chooseSource(sourceIndex) {
  if (route.kind !== 'preview' || route.sourceIndex === sourceIndex) return
  const next = { ...route, sourceIndex }
  route = next
  history.replaceState(next, '')
  const source = selectedSource()
  if (source) void loadPreview(source)
}

function runSearch(keyword) {
  if (route.kind === 'search' && route.query === keyword) {
    void runSearchRequest(keyword)
    return
  }
  navigate({ kind: 'search', query: keyword })
}

async function commit(action, body) {
  if (operation) throw new Error('操作进行中')
  polling?.abort()
  polling = undefined
  operation = { action, id: 'id' in body && typeof body.id === 'number' ? body.id : undefined }
  render()
  try {
    const next = await api(action, body)
    data = indexedState(next)
    offline = false
    return next
  } finally {
    operation = undefined
    render()
    const item = active()
    if (item && !item.episodes) void refresh()
  }
}

async function mutate(action, body) {
  if (operation) return
  const origin = route
  message = ''
  try {
    await commit(action, body)
    if (route !== origin) return
    if (action === 'subscribe' && 'site' in body && 'vod' in body) {
      const added = data.subscriptions[data.bySite.get(body.site)?.get(body.vod)]
      if (!added) throw new Error('未找到订阅')
      route = { kind: 'subscription', id: added.id }
      history.replaceState(route, '')
      preview = undefined
      render()
      const heading = document.getElementById('episode-heading')
      heading?.focus({ preventScroll: true })
      if (heading && heading.getBoundingClientRect().top < 0) heading.scrollIntoView({ block: 'start' })
    } else if (action === 'remove') {
      history.back()
    }
  } catch (e) {
    if (route === origin) {
      message = e instanceof Error ? e.message : '操作失败'
      render()
    }
  }
}

function subscribe(episode) {
  const source = selectedSource()
  if (source) void mutate('subscribe', { site: source.site, vod: source.vod, episode })
}

function subscriptionStatus(item, current) {
  const saving = current.saving?.id === item.id ? current.saving : null
  const checking = current.checking === item.id || (operation?.action === 'check' && operation.id === item.id)
  const status = []
  if (saving) status.push((finalizing(saving) ? '正在整理 ' : '正在保存 ') + saving.episode)
  if (item.missing) status.push(item.missing + ' 个文件缺失')
  if (item.retries) status.push(item.retries + ' 集待重试')
  if (checking) status.push('正在检查')
  else if (item.lastError) status.push(item.lastError)
  if (!saving && item.pending > item.retries) status.push((item.pending - item.retries) + ' 集待保存')
  return status.join(' · ')
}

function formatTime(seconds) {
  return new Date(seconds * 1000).toLocaleString('zh-CN', { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' })
}

const labels = { baseline: '未保存', pending: '等待中', saving: '保存中', retry: '待重试', missing: '文件缺失', saved: '已保存' }
const removeTitle = el('p', 'dialog-body')
const removeDialog = el('dialog', { 'aria-labelledby': 'remove-dialog-title' },
  el('div', 'dialog-header', el('h2', { id: 'remove-dialog-title' }, '移除订阅？')),
  removeTitle,
  el('div', 'dialog-actions',
    button('quiet', '取消', () => removeDialog.close()),
    button('danger', '移除', () => {
      removeDialog.close()
      const item = active()
      if (item) mutate('remove', { id: item.id })
    })))
main.after(removeDialog)

function progressBar(label, style = '') {
  return el('progress', { class: style, 'aria-label': label + ' 保存进度', 'data-saving': true })
}

function refreshProgress(previous) {
  const checking = previous.checking !== data.checking
  const finishing = finalizing(previous.saving) !== finalizing(data.saving)
  if (checking || finishing) {
    if (active()) return render()
    if (route.kind === 'home') {
      for (const id of new Set([previous.checking, data.checking, data.saving?.id])) {
        const item = data.byId.get(id)
        if (!item) continue
        const label = document.getElementById('subscription-status-' + id)
        if (!label) continue
        label.textContent = subscriptionStatus(item, data)
        label.hidden = !label.textContent
      }
    }
  }
  updateProgress()
}

function updateProgress() {
  const saving = data?.saving
  if (!saving) return
  const bar = main.querySelector('[data-saving]')
  if (bar) {
    bar.max = saving.total || 1
    if (saving.total) bar.value = saving.completed
    else bar.removeAttribute('value')
  }
}

function homePage() {
  const nodes = [el('h1', { class: 'catalog-lead', tabindex: -1 }, '我的订阅')]
  if (!data.subscriptions.length && !offline) nodes.push(el('div', 'feedback',
    el('p', { role: 'status' }, '还没有订阅'),
    button('primary', '搜索作品', null, { popovertarget: header.panel.id, 'data-focus': 'search' })))
  for (const group of ['active', 'ended']) {
    const items = data.subscriptions.filter(item => item.status === group)
    if (!items.length) continue
    const cards = items.map(item => {
      const status = subscriptionStatus(item, data)
      const id = 'subscription-' + item.id
      return posterCard(id, item.title, poster(item.title, [item.poster]),
        () => navigate({ kind: 'subscription', id: item.id }, id),
        data.saving?.id === item.id && progressBar(item.title),
        el('small', null, item.latestEpisode ? '最近收录 ' + item.latestEpisode + ' · ' + item.name : item.name),
        el('small', { id: 'subscription-status-' + item.id, hidden: !status }, status))
    })
    nodes.push(el('section', 'catalog-section',
      el('div', 'section-heading', el('h2', null, group === 'ended' ? '已停止追更' : '追更中'), el('small', null, items.length + ' 部')),
      el('ul', 'poster-grid', cards)))
  }
  return nodes
}

function searchPage(query) {
  const heading = searchHeading(query)
  if (search?.kind === 'failed') return [heading, feedback(search.error, () => runSearchRequest(query))]
  if (search?.kind !== 'ready') {
    heading.append(loading('正在搜索'))
    return [heading]
  }
  const results = search.works
  if (!results.length) return [heading, el('p', { class: 'muted status-note', role: 'status' }, '未找到相关作品')]
  return [heading, el('ul', 'poster-grid', results.map((work, index) => {
    const item = subscriptionForWork(work)
    return searchCard(work, index, work, item ? '已订阅' : work.sources[0]?.remarks, [work.poster],
      () => navigate(item ? { kind: 'subscription', id: item.id } : { kind: 'preview', query, work, sourceIndex: 0 }, 'result-' + work.id))
  }))]
}

function episodeStatus(ep) {
  const { name, status } = ep
  const title = ep.lastError || labels[status]
  return el('li', { class: 'episode-status-item', 'data-status': status, title, 'aria-label': name + ' ' + title },
    el('span', 'episode-label', status === 'saved' ? icon('check') : status === 'saving' && spinner(), name),
    status !== 'saved' && el('small', null, title),
    status === 'saving' && data.saving && progressBar(name, 'save-progress'))
}

function progressSection(item) {
  const ended = item.status === 'ended'
  const saving = data.saving
  const action = (name, label) => button('quiet', label, () => mutate(name, { id: item.id }), {
    disabled: !!operation, 'data-focus': name,
  })
  const summary = el('div', 'progress-summary',
    ended && el('span', null, '已停止追更'), item.lastError && el('span', 'alert', item.lastError),
    saving?.id === item.id && finalizing(saving) && el('span', { role: 'status' }, '正在整理 ' + saving.episode),
    el('small', null, ended ? '上次检查 ' + formatTime(item.checked) : '下次检查 ' + formatTime(item.due)),
    item.missing > 0 && action('restore', '补存缺失文件'), item.retries > 0 && action('retry', '重试保存'))
  const grid = item.episodes
    ? fillEpisodeGrid(el('ul', 'episode-grid'), item.episodes, episodeStatus)
    : !offline && loading('正在加载选集')
  const result = section('episode-heading', '保存进度', summary, grid)
  result.firstChild.tabIndex = -1
  return result
}

function previewSections(work, source) {
  const choices = work.sources.map((item, index) => sourceChoice(item.name, item === source, preview?.kind === 'loading',
    operation?.action === 'subscribe', () => chooseSource(index), { 'data-focus': 'source-' + index }))
  let episodes
  if (preview?.names?.length) {
    episodes = fillEpisodeGrid(el('div', 'episode-grid'), preview.names, name =>
      button('choice', name, () => subscribe(name), { disabled: !!operation, 'data-focus': 'episode-' + name, title: '从' + name + '开始保存' }))
  } else if (preview?.kind === 'ready') episodes = el('p', { class: 'muted', role: 'status' }, '暂无剧集')
  else if (preview?.kind === 'failed' && source) episodes = feedback(preview.error, () => loadPreview(source))
  else episodes = loading('正在加载剧集')
  return [
    section('resources-heading', '资源', el('div', 'source-grid', choices)),
    el('section', { class: 'detail-section', 'aria-labelledby': 'episode-heading' },
      el('div', 'section-heading', el('h2', { id: 'episode-heading' }, '从此集开始保存'), source?.remarks && el('small', null, source.remarks)),
      episodes),
  ]
}

function detailPage(item) {
  const work = item ?? route.work
  const source = item ?? selectedSource()
  const meta = [work.year === '0' ? '' : work.year, source?.name].filter(Boolean).join(' · ')
  const checking = item && (data.checking === item.id || (operation?.action === 'check' && operation.id === item.id))
  const subscribing = operation?.action === 'subscribe'
  const ended = item?.status === 'ended'
  const hero = item
    ? button('primary hero-action', checking ? '正在检查' : ended ? '恢复追更' : '立即检查',
      () => mutate(ended ? 'resume' : 'check', { id: item.id }),
      { disabled: !!operation || (!ended && data.checking !== 0), 'aria-busy': !!checking })
    : button('primary hero-action', subscribing ? '正在订阅' : '订阅并保存全部', () => subscribe(),
      { disabled: !!operation || !source || !preview?.names?.length, 'aria-busy': subscribing })
  hero.dataset.focus = 'action'
  const remove = item && button('text-action', '移除订阅', () => {
    removeTitle.textContent = '《' + item.title + '》已保存的文件会保留。'
    removeDialog.showModal()
  }, { disabled: !!operation, 'aria-haspopup': 'dialog', 'data-focus': 'remove' })
  return [
    el('div', 'page-actions', backButton(), remove),
    workOverview(work.title, [work.poster], meta, hero,
      message && el('p', { role: 'alert', class: 'alert work-meta' }, message)),
    ...(item ? [progressSection(item)] : previewSections(work, source)),
  ]
}

function finalizing(saving) {
  return !!saving?.total && saving.completed === saving.total
}

function render() {
  const { kind, query } = route
  const item = active()
  const title = kind === 'settings' ? '设置' : kind === 'search' ? query + '的搜索结果'
    : kind === 'preview' ? route.work.title : kind === 'subscription' ? item?.title || '订阅详情' : '小老虎来追剧'
  document.title = title + ' · TigerShelf'
  header.update(kind, query, search?.kind === 'loading', !data)
  const warning = offline ? feedback('无法连接 TigerShelf', () => refresh()) : null
  if (!data) {
    main.replaceChildren(warning ?? loading('正在加载订阅'))
    return
  }
  if (kind === 'settings') {
    settings ??= storageSettings(data, commit)
    settings.update(data, operation?.action)
    if (!settings.root.isConnected) main.replaceChildren(settings.root)
    main.querySelector('.feedback')?.remove()
    if (warning) main.prepend(warning)
    return
  }
  settings?.destroy()
  settings = undefined
  const storage = data.storage
  const alert = (!storage.writable || storage.lowSpace) && el('div', 'feedback storage-alert',
    el('p', { class: 'alert', role: 'alert' }, !storage.writable ? storage.error || '媒体目录不可写，已暂停保存'
      : '可用空间不足（剩余 ' + formatBytes(storage.availableBytes) + '），已暂停保存'),
    button('quiet', '前往设置', () => navigate({ kind: 'settings' })))
  const detail = item || kind === 'preview'
  replaceContent(main, warning, alert, message && !detail && el('p', { class: 'alert status-note', role: 'alert' }, message),
    detail ? detailPage(item) : kind === 'search' ? searchPage(query) : kind === 'home' && homePage())
  updateProgress()
}

render()
start()
