import './app.css'
import { api, formatBytes } from './api.ts'
import { siteHeader } from '../../ui/header.js'
import { button, el, icon, spinner, loading, feedback, backButton, section, replaceContent } from '../../ui/dom.js'
import { fillEpisodeGrid, poster, posterCard, searchCard, searchHeading, sourceChoice, updateWorkOverview, workOverview } from '../../ui/catalog.js'
import { storageSettings } from './settings.js'

const header = siteHeader({
  title: '小老虎来追剧', logo: '/icon-192.png', maxlength: 100, onSearch: runSearch,
  onHome: () => { if (route.kind !== 'home') navigate({ kind: 'home' }) },
  onSettings: () => { if (route.kind !== 'settings') navigate({ kind: 'settings' }) },
})
const { main } = header
let route = { kind: 'home' }
let data, request, polling, search, preview, operation, settings, detailView
let offline = false
let message = ''

function active() {
  if (route.kind === 'detail') return route.work ? subscriptionForWork(route.work) : data?.byId.get(route.id)
}

function selectedSource() {
  return route.work?.sources[route.sourceIndex]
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
      if (summaries.revision !== next.revision) return
      next.subscriptions = summaries.subscriptions.flatMap(item => item.id !== id ? item : updated ?? [])
    }
    const unchanged = !offline && data?.revision === next.revision &&
      data.storage.writable === next.storage.writable && data.storage.lowSpace === next.storage.lowSpace &&
      data.storage.error === next.storage.error
    data = indexedState(next)
    offline = false
    if (unchanged && (route.kind === 'search' || (route.work && !active()))) {
      return
    }
    if (initial) {
      applyRoute(history.state ?? (location.hash === '#settings' ? { kind: 'settings' } : { kind: 'home' }))
    } else if (route.kind === 'detail' && !route.work && !active()) {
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
    if (!signal.aborted) preview = { kind: 'ready', names, start: 0 }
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
  if (!signal.aborted) render()
}

function applyRoute(next) {
  if (removeDialog.open) removeDialog.close()
  header.panel.hidePopover()
  request?.abort()
  if (search?.kind === 'loading') search = undefined
  message = ''
  preview = undefined
  detailView = undefined
  const leavingSubscription = !!active()
  if (next.kind === 'detail' && !next.work && !data.byId.has(next.id)) {
    next = { kind: 'home' }
    history.replaceState(next, '', location.pathname)
  }
  route = next
  if (leavingSubscription || active()) {
    polling?.abort()
    polling = undefined
    void refresh()
  }
  if (next.work && !active()) {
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
    case 'detail': return '#detail'
    default: return ''
  }
}

function navigate(next, focus) {
  history.replaceState({ ...route, focus, scroll: window.scrollY }, '')
  history.pushState(next, '', location.pathname + hashFor(next))
  applyRoute(next)
}

function chooseSource(sourceIndex) {
  if (!route.work || route.sourceIndex === sourceIndex) return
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
  const origin = route
  operation = { action, id: 'id' in body && typeof body.id === 'number' ? body.id : undefined }
  render()
  try {
    const next = await api(action, body)
    data = indexedState(next)
    offline = false
    if (route === origin && action === 'subscribe' && 'site' in body && 'vod' in body) {
      const added = data.subscriptions[data.bySite.get(body.site)?.get(body.vod)]
      if (!added) throw new Error('未找到订阅')
      route = { kind: 'detail', id: added.id }
      history.replaceState(route, '')
      preview = undefined
    }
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
    if (action === 'remove') history.back()
  } catch (e) {
    if (route === origin) {
      message = e instanceof Error ? e.message : '操作失败'
      render()
    }
  }
}

function subscribe() {
  const source = selectedSource()
  if (source && preview?.names?.length) {
    void mutate('subscribe', { site: source.site, vod: source.vod, episode: preview.names[preview.start] })
  }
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
        () => navigate({ kind: 'detail', id: item.id }, id),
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
      () => navigate(item ? { kind: 'detail', id: item.id } : { kind: 'detail', query, work, sourceIndex: 0 }, 'result-' + work.id))
  }))]
}

function episodeStatus(ep) {
  const { name, status } = ep
  const issue = status === 'missing' || status === 'retry'
  const title = issue && ep.lastError ? labels[status] + ' · ' + ep.lastError : labels[status]
  return el('li', { class: 'episode-status-item', 'data-status': status, title, 'aria-label': name + ' ' + title },
    el('span', 'episode-label', status === 'saved' ? icon('check') : status === 'saving' && spinner(), name),
    issue && el('small', null, labels[status]),
    status === 'saving' && data.saving && progressBar(name, 'save-progress'))
}

function savedEpisodeGrid(episodes) {
  const { grid, previous } = detailView
  if (!previous || previous.length !== episodes.length || episodes.some((ep, i) => ep.name !== previous[i].name)) {
    fillEpisodeGrid(grid, episodes, episodeStatus)
  } else {
    episodes.forEach((ep, i) => {
      if (ep.status !== previous[i].status || ep.lastError !== previous[i].lastError) {
        grid.children[i].replaceWith(episodeStatus(ep))
      }
    })
  }
  detailView.previous = episodes
  return grid
}

function episodeSection(item, source) {
  const hint = el('small', { role: 'status' })
  const heading = el('div', 'section-heading', el('h2', { id: 'episode-heading' }, '选集'), hint)
  const section = el('section', { class: 'detail-section', 'aria-labelledby': 'episode-heading' }, heading)
  if (item) {
    const ended = item.status === 'ended'
    hint.textContent = ended ? '上次检查 ' + formatTime(item.checked) : '下次检查 ' + formatTime(item.due)
    const action = (name, label) => button('quiet', label, () => mutate(name, { id: item.id }), {
      disabled: !!operation, 'data-focus': name,
    })
    const saving = data.saving
    const summary = el('div', 'progress-summary',
      ended && el('span', null, '已停止追更'), item.lastError && el('span', 'alert', item.lastError),
      saving?.id === item.id && finalizing(saving) && el('span', { role: 'status' }, '正在整理 ' + saving.episode),
      item.missing > 0 && action('restore', '补存缺失文件'), item.retries > 0 && action('retry', '重试保存'))
    if (summary.childElementCount) section.append(summary)
    if (item.episodes) section.append(savedEpisodeGrid(item.episodes))
    else if (!offline) section.append(loading('正在加载选集'))
  } else if (preview?.names?.length) {
    const { names } = preview
    const grid = fillEpisodeGrid(el('div', 'episode-grid'), names, (name, index) =>
      button('choice', name, () => select(index), {
        disabled: !!operation, 'data-focus': 'episode-' + name, 'aria-label': '从' + name + '开始保存', 'aria-pressed': false,
      }))
    function select(index) {
      grid.children[preview.start].setAttribute('aria-pressed', 'false')
      preview.start = index
      grid.children[index].setAttribute('aria-pressed', 'true')
      hint.textContent = '从' + names[index] + '开始保存'
    }
    select(preview.start)
    section.append(grid)
  } else if (preview?.kind === 'ready') section.append(el('p', { class: 'muted', role: 'status' }, '暂无剧集'))
  else if (preview?.kind === 'failed' && source) section.append(feedback(preview.error, () => loadPreview(source)))
  else section.append(loading('正在加载剧集'))
  return section
}

function renderDetail(item, warning, alert) {
  const work = item ?? route.work
  if (!detailView) {
    const notices = el('div')
    const controls = el('div')
    const sections = el('div')
    const overview = workOverview(work.title, [work.poster], '', controls)
    main.replaceChildren(notices, el('div', 'page-actions', backButton()), overview, sections)
    detailView = { notices, controls, sections, overview, work, grid: el('ul', 'episode-grid') }
  }
  const { notices, controls, sections, overview, work: previous } = detailView
  updateWorkOverview(overview, previous, work)
  detailView.work = work
  replaceContent(notices, warning, alert)
  const source = item ?? selectedSource()
  const checking = item && (data.checking === item.id || (operation?.action === 'check' && operation.id === item.id))
  const subscribing = operation?.action === 'subscribe'
  const ended = item?.status === 'ended'
  const hero = item
    ? button('primary hero-action', checking ? '正在检查' : ended ? '恢复追更' : '检查更新',
      () => mutate(ended ? 'resume' : 'check', { id: item.id }),
      { disabled: !!operation || (!ended && data.checking !== 0), 'aria-busy': !!checking })
    : button('primary hero-action', subscribing ? '正在订阅' : '订阅并保存', subscribe,
      { disabled: !!operation || !source || !preview?.names?.length, 'aria-busy': subscribing })
  hero.dataset.focus = 'action'
  const remove = item && button('text-action', '移除订阅', () => {
    removeTitle.textContent = '《' + item.title + '》已保存的文件会保留。'
    removeDialog.showModal()
  }, { disabled: !!operation, 'aria-haspopup': 'dialog', 'data-focus': 'remove' })
  const resources = !item && el('div', 'source-grid', work.sources.map((entry, index) =>
    sourceChoice(entry.name, entry === source, preview?.kind === 'loading', subscribing,
      () => chooseSource(index), { 'data-focus': 'source-' + index })))
  const total = item?.episodes?.reduce((count, ep) => ep.status === 'baseline' ? count : count + 1, 0)
  const progress = total && '已保存 ' + (total - item.pending - item.missing) + ' / ' + total + ' 集'
  const meta = [work.year === '0' ? '' : work.year, item ? item.name : source?.remarks, progress].filter(Boolean).join(' · ')
  replaceContent(controls, meta && el('p', 'muted work-meta', meta),
    el('div', 'subscription-actions', hero, remove),
    message && el('p', { role: 'alert', class: 'alert work-meta' }, message))
  replaceContent(sections,
    resources && section('resources-heading', '资源', resources),
    episodeSection(item, source))
}

function finalizing(saving) {
  return !!saving?.total && saving.completed === saving.total
}

function render() {
  const { kind, query } = route
  const item = active()
  const title = kind === 'settings' ? '设置' : kind === 'search' ? query + '的搜索结果'
    : item?.title ?? route.work?.title ?? '小老虎来追剧'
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
  if (item || route.work) renderDetail(item, warning, alert)
  else replaceContent(main, warning, alert, message && el('p', { class: 'alert status-note', role: 'alert' }, message),
    kind === 'search' ? searchPage(query) : kind === 'home' && homePage())
  updateProgress()
}

render()
start()
