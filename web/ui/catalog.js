import { button, el, spinner } from './dom.js'

const posterInitial = title => [...title.trim()][0] || '虎'

export function poster(title, candidates, options) {
  const { eager, priority, cache, onShown } = options ?? {}
  const frame = el('span', { class: 'poster', 'aria-hidden': true },
    el('span', 'poster-fallback', posterInitial(title)))
  const urls = [...new Set(candidates.filter(Boolean))]
  async function load() {
    const url = urls.shift()
    if (!url) return
    const blob = cache && globalThis.indexedDB && await cache.read(url)
    if (blob && !frame.isConnected) return
    const src = blob ? URL.createObjectURL(blob) : url
    const image = el('img', { alt: '', fetchpriority: priority ? 'high' : 'auto',
      loading: eager || blob ? 'eager' : 'lazy', decoding: 'async', referrerpolicy: 'no-referrer',
      onload() {
        if (blob) URL.revokeObjectURL(src)
        if (!frame.isConnected) return
        onShown?.(url)
        if (!blob) cache?.write(url)
      },
      onerror() {
        if (blob) URL.revokeObjectURL(src)
        image.remove()
        if (frame.isConnected) load()
      },
    })
    frame.append(image)
    image.src = src
  }
  load()
  return frame
}

export function posterCard(id, title, image, open, ...details) {
  return el('li', null, button('poster-card', [
    image, el('strong', null, title || '未命名作品'), ...details,
  ], open, { id }))
}

export function workOverview(title, candidates, meta, ...actions) {
  return el('div', 'work-overview',
    poster(title, candidates, { eager: true, priority: true }),
    el('div', 'work-summary',
      el('h1', { 'data-page-focus': true, tabindex: -1 }, title),
      meta && el('p', 'muted work-meta', meta), actions))
}

export function updateWorkOverview(overview, previous, work) {
  if (previous.title !== work.title) {
    overview.querySelector('h1').textContent = work.title
    overview.querySelector('.poster-fallback').textContent = posterInitial(work.title)
  }
  if (previous.poster !== work.poster) {
    overview.querySelector('.poster').replaceWith(poster(work.title, [work.poster], { eager: true, priority: true }))
  }
}

export function fillEpisodeGrid(grid, episodes, render) {
  grid.classList.toggle('wide', episodes.some(item => (item.name ?? item).length > 10))
  grid.replaceChildren(...episodes.map(render))
  return grid
}

export function episodeLabel(name, index) {
  return name.trim() || '第 ' + (index + 1) + ' 集'
}

export function sourceChoice(label, active, loading, disabled, select, attrs) {
  return button('choice source-choice', [el('span', null, label), active && loading && spinner()],
    () => { if (!active) select() }, { 'aria-pressed': active, 'aria-busy': active && loading, disabled, ...attrs })
}

export function searchCard(work, index, display, status, candidates, open, onShown) {
  const { title, year } = display
  const meta = [year && year !== '0' ? year : '', work.sources.length + ' 个资源'].filter(Boolean).join(' · ')
  return posterCard('result-' + work.id, title,
    poster(title, candidates, { eager: index < 4, priority: index === 0, onShown }), open,
    el('small', null, meta), status && el('small', null, status))
}

export function searchHeading(query) {
  return el('h1', { id: 'search-heading', class: 'catalog-lead search-results-title', 'data-page-focus': true, tabindex: -1 },
    el('span', null, '“' + query + '”的搜索结果'))
}
