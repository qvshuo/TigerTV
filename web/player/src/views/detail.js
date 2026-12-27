import { button, el, loading, feedback, backButton, section, replaceContent } from '../../../ui/dom.js'
import { episodeLabel, fillEpisodeGrid, sourceChoice, workOverview } from '../../../ui/catalog.js'
import { labelSources, sourceKey } from '../../../common/catalog.ts'
import { episodeFocus } from '../router.ts'

export function detailView(main, { play, chooseSource, retry, cached }) {
  const actions = el('div', 'page-actions', backButton())
  const synopsis = el('p', { id: 'synopsis', class: 'synopsis collapsed' })
  const description = section('synopsis-heading', '简介', synopsis)
  const expandLabel = '展开全文'
  const expand = button('text-action', expandLabel, () => {
    const collapsed = synopsis.classList.toggle('collapsed')
    expand.textContent = collapsed ? expandLabel : '收起'
    expand.setAttribute('aria-expanded', !collapsed)
  }, { 'aria-controls': 'synopsis', 'aria-expanded': false })
  const resize = new ResizeObserver(() => {
    if (!synopsis.isConnected || !synopsis.classList.contains('collapsed')) return
    if (synopsis.scrollHeight > synopsis.clientHeight + 1) synopsis.after(expand)
    else expand.remove()
  })
  const grid = el('div', 'source-grid')
  const resources = section('resources-heading', '资源', grid)
  resources.tabIndex = -1
  let previous, previousWork

  function updateSources(sources, source, busy) {
    const activeKey = sourceKey(source)
    const labels = labelSources(sources)
    const buttons = sources.map((item, index) => {
      const key = sourceKey(item)
      return sourceChoice(labels[index], key === activeKey, busy,
        cached(key)?.lines.length === 0, () => chooseSource(item), { 'data-focus': key })
    })
    const target = buttons.find(b => !b.disabled && b.getAttribute('aria-pressed') === 'true') ?? buttons.find(b => !b.disabled)
    resources.removeAttribute('id')
    const focus = target ?? resources
    focus.id = 'detail-resources-focus'
    replaceContent(grid, buttons)
  }

  function update({ work, source, state, line, resumeIndex, resumesPlayback, resumeUnavailable }) {
    const busy = state?.kind === 'loading'
    const failed = state?.kind === 'failed'
    const error = () => feedback('资源加载失败', retry)
    if (!work || !source) {
      main.replaceChildren(actions, failed ? error() : loading('正在加载资源'))
      previous = undefined
      return
    }
    const changed = previous !== state || previousWork !== work
    previous = state
    previousWork = work
    if (!changed) {
      const stale = Array.from(grid.children).some(button =>
        button.disabled !== (cached(button.dataset.focus)?.lines.length === 0))
      if (stale) updateSources(work.sources, source, busy)
      return
    }
    updateSources(work.sources, source, busy)
    const ready = state?.kind === 'ready' ? state.value : undefined
    const detail = ready ?? state?.previous
    const year = detail?.source.year && detail.source.year !== '0' ? detail.source.year : source.year
    const meta = [year === '0' ? '' : year, detail?.source.category || source.category, detail?.source.area].filter(Boolean).join(' · ')
    const index = Math.max(0, resumeIndex)
    const episode = line ? episodeLabel(line.episodes[index]?.name ?? '', index) : ''
    const label = [resumesPlayback ? '继续播放' : '播放', episode].filter(Boolean).join(' · ')
    const summary = workOverview(detail?.source.title || source.title || work.display.title,
      [ready?.source.poster, source.poster], meta,
      button('primary hero-action', label, () => play(index), { disabled: busy || !line, 'aria-busy': busy, 'data-focus': 'play' }),
      resumeUnavailable && el('p', { class: 'muted work-meta', role: 'status' }, '找不到上次观看的剧集，可重新选源或选集。'))
    const overview = detail?.overview || ''
    if (overview !== synopsis.textContent) {
      synopsis.textContent = overview
      synopsis.classList.add('collapsed')
      expand.textContent = expandLabel
      expand.setAttribute('aria-expanded', false)
      expand.remove()
    }
    resize.disconnect()
    if (overview) resize.observe(synopsis)
    const episodes = busy ? loading('正在加载剧集') : failed ? error()
      : !line ? el('p', { class: 'muted', role: 'status' }, work.sources.length > 1 ? '暂无剧集，请切换资源' : '暂无剧集')
      : fillEpisodeGrid(el('div', 'episode-grid'), line.episodes, (item, i) =>
        button('choice', episodeLabel(item.name, i), () => play(i),
          { id: episodeFocus(line.id, item.name, i), 'aria-current': i === resumeIndex ? 'true' : undefined }))
    replaceContent(main, actions, summary, resources,
      section('episode-heading', '选集', episodes), overview && description)
  }
  return { update, destroy: () => resize.disconnect() }
}
