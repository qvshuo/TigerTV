import { button, el, feedback, icon, loading } from '../../../ui/dom.js'
import { poster, posterCard, searchCard, searchHeading } from '../../../ui/catalog.js'
import { categories, doubanPoster } from '../api.ts'
import { cachedRecentPoster, rememberRecentPoster } from '../recent-posters.ts'

const recentCache = { read: cachedRecentPoster, write: rememberRecentPoster }

function pagedGrid(root, limit, step, create, rememberLimit) {
  const grid = el('ul', { class: 'poster-grid', role: 'list' })
  const more = button('quiet load-more', '加载更多', () => {
    const first = limit
    extend()
    grid.children[first]?.firstChild.focus()
  })
  let items = []
  let cards = new Map()
  let frame
  const observer = globalThis.IntersectionObserver && new IntersectionObserver(entries => {
    if (!entries[0]?.isIntersecting || document.activeElement === more || !more.isConnected) return
    observer.unobserve(more)
    extend()
    frame = requestAnimationFrame(() => { if (more.isConnected) observer.observe(more) })
  }, { rootMargin: '200px' })

  function extend() {
    rememberLimit(limit + step)
    update(items, limit + step)
  }

  function update(next, visible) {
    const append = items === next && visible >= limit
    const kept = append ? cards : new Map()
    items = next
    limit = visible
    for (let index = kept.size; index < Math.min(items.length, limit); index++) {
      const item = items[index]
      const old = cards.get(item.id)
      const node = old?.item === item ? old.node : create(item, index)
      kept.set(item.id, { item, node })
      const before = grid.children[index] ?? null
      if (node === before) continue
      const focus = old?.node.contains(document.activeElement)
      if (node.isConnected && grid.moveBefore) grid.moveBefore(node, before)
      else grid.insertBefore(node, before)
      if (focus) node.firstChild.focus({ preventScroll: true })
    }
    while (grid.childElementCount > kept.size) grid.lastChild.remove()
    cards = kept
    if (limit < items.length) {
      if (!more.parentNode) {
        grid.after(more)
        observer?.observe(more)
      }
    } else {
      observer?.unobserve(more)
      more.remove()
    }
  }
  root.append(grid)
  return { update, destroy() { observer?.disconnect(); cancelAnimationFrame(frame) } }
}

export function homeView(main, home, { candidates, remember, open, remove, choose, search }) {
  const strip = el('ul', { class: 'recent-strip', role: 'list' })
  const recentSection = el('section', { class: 'catalog-section', 'aria-labelledby': 'recent-heading' },
    el('h2', { id: 'recent-heading', class: 'catalog-lead' }, '继续观看'), strip)
  const bar = el('div', { class: 'choices hot-categories', role: 'group', 'aria-label': '热门分类' },
    categories.map(([id, name]) => button('choice', name, () => choose(id))))
  const hot = el('section', { class: 'catalog-section', 'aria-labelledby': 'hot-heading' },
    el('h2', { id: 'hot-heading', class: 'catalog-lead', 'data-page-focus': true, tabindex: -1 }, '热门推荐'), bar)
  main.replaceChildren(el('h1', 'sr-only', '小老虎爱看剧'), hot)
  const grid = pagedGrid(hot, home.visible, 20, (item, index) => {
    const id = 'hot-' + item.id
    const meta = [item.year, item.rating && item.rating.toFixed(1)].filter(Boolean).join(' · ')
    return posterCard(id, item.title,
      poster(item.title, [doubanPoster(item.poster), item.poster], { eager: index < 5, priority: index === 0 }),
      () => search(item.title, id), meta && el('small', null, meta), item.status && el('small', null, item.status))
  }, value => { home.visible = value })
  let lastRecent, lastCategory, status

  function recentCard(item) {
    const { work } = item
    const title = work.display.title
    const id = 'recent-' + work.id
    return el('li', null, button('recent-card', [
      poster(title, candidates(work), { cache: recentCache, onShown: url => remember(work, url) }),
      el('span', 'recent-card-meta', el('strong', null, title), el('small', null, item.episode || '第 ' + (item.index + 1) + ' 集'),
        el('progress', { class: 'recent-progress', 'aria-label': '观看进度', max: 100, value: item.progress ?? 0 })),
    ], () => open(work, id, item), { id }),
    button('recent-remove', icon('close'), () => remove(item), { 'aria-label': '从继续观看移除《' + title + '》', title: '移除' }))
  }

  function update(recent) {
    if (lastRecent !== recent) {
      lastRecent = recent
      strip.replaceChildren(...recent.slice(0, 4).map(recentCard))
      if (!recent.length) recentSection.remove()
      else if (!recentSection.isConnected) hot.before(recentSection)
    }
    if (lastCategory !== home.category) {
      lastCategory = home.category
      categories.forEach(([id], index) => bar.children[index].setAttribute('aria-pressed', id === home.category))
      const selected = bar.querySelector('[aria-pressed="true"]')
      if (selected && bar.scrollWidth > bar.clientWidth) {
        bar.scrollLeft += selected.getBoundingClientRect().left - bar.getBoundingClientRect().left - (bar.clientWidth - selected.clientWidth) / 2
      }
    }
    grid.update(home.items, home.visible)
    status?.remove()
    if (!home.items.length) {
      status = home.kind === 'failed' ? feedback('推荐暂不可用', () => choose(home.category, true))
        : home.kind === 'loading' ? loading('正在加载推荐') : el('p', { class: 'muted status-note', role: 'status' }, '暂无推荐')
      hot.append(status)
    }
  }
  return { update, destroy: grid.destroy }
}

export function searchView(main, query, { metadata, candidates, remember, open, rememberLimit, retry }) {
  const heading = searchHeading(query)
  const status = el('p', { class: 'muted status-note', role: 'status' })
  const indicator = loading('正在搜索')
  const retryButton = button('quiet', '重试', retry)
  main.replaceChildren(heading)
  const grid = pagedGrid(main, 16, 16, (work, index) => {
    const display = metadata(work)
    return searchCard(work, index, display, display.remarks, candidates(work),
      () => open(work, 'result-' + work.id), url => remember(work, url))
  }, rememberLimit)
  function update(state, limit) {
    if (state.status !== 'loading') indicator.remove()
    else if (!indicator.isConnected) heading.append(indicator)
    if (state.status !== 'loading' && !state.works.length) {
      if (state.status === 'failed') {
        if (!status.contains(retryButton)) status.replaceChildren('资源暂不可用 ', retryButton)
      } else status.textContent = '未找到相关作品'
      heading.after(status)
    } else status.remove()
    grid.update(state.works, limit)
  }
  return { update, destroy: grid.destroy }
}
