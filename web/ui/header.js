import productDefaults from '../../shared/product-defaults.json' with { type: 'json' }
import { button, el, icon } from './dom.js'

const key = 'tigertv:v1:search-history'
const limit = productDefaults.searchHistoryLimit

function loadHistory() {
  try {
    const saved = JSON.parse(localStorage.getItem(key) ?? '[]')
    if (Array.isArray(saved)) return saved.filter(item => typeof item === 'string' && item.trim()).slice(0, limit)
  } catch {}
  return []
}

export function siteHeader(options) {
  const { title, logo, onHome, onSettings, onSearch, maxlength } = options
  let historyItems = loadHistory()
  let submitted = ''
  let loading = false
  const main = el('main', { id: 'content', class: 'shell page', tabindex: -1 })
  const skip = el('a', { class: 'skip-link primary', href: '#content', onclick(event) {
    event.preventDefault()
    main.focus()
  } }, '跳至正文')
  const brand = el('a', { class: 'brand', href: './', 'aria-label': title, onclick(event) {
    event.preventDefault()
    onHome()
  } }, el('img', { src: logo, alt: '', width: 36, height: 36 }), el('span', null, title))
  const settings = el('a', { class: 'nav-link', title: '设置', href: '#settings', 'aria-label': '设置', onclick(event) {
    event.preventDefault()
    onSettings()
  } }, icon('settings', 24))
  const search = button('nav-link', icon('search', 24), null, { title: '搜索', 'aria-label': '搜索', popovertarget: 'catalog-search' })
  const input = el('input', { type: 'search', maxlength, placeholder: '搜索电影、剧集或综艺', 'aria-label': '作品名称',
    enterkeyhint: 'search', autofocus: true, oninput: renderHistory })
  const send = el('button', 'primary', '搜索')
  const form = el('form', { class: 'search-form', role: 'search', onsubmit(event) {
    event.preventDefault()
    submit(input.value)
  } }, input, send, button('quiet', '取消', null, { popovertarget: 'catalog-search', popovertargetaction: 'hide' }))
  const list = el('ul', { class: 'search-history', role: 'list' })
  const historySection = el('section', { class: 'history-section', 'aria-labelledby': 'history-heading' },
    el('div', 'section-heading', el('h2', { id: 'history-heading' }, '搜索历史'),
      button('history-clear', '清空', () => { saveHistory([]); input.focus() })), list)
  const panel = el('div', { id: 'catalog-search', class: 'search-panel', popover: 'auto', onbeforetoggle(event) {
    if (event.newState === 'open') {
      input.value = submitted
      renderHistory()
    }
  } }, form)
  const nav = el('nav', { class: 'site-nav', 'aria-label': '主导航' }, search, panel, settings)
  document.body.append(skip, el('header', 'site-header', el('div', 'shell header-inner', brand, nav)), main)

  window.addEventListener('keydown', event => {
    if (!search.hasAttribute('aria-keyshortcuts') || search.disabled || event.key !== '/' || event.repeat ||
        event.isComposing || event.defaultPrevented || event.ctrlKey || event.metaKey || event.altKey ||
        document.querySelector(':modal, :popover-open')) return
    if (event.target instanceof Element && event.target.closest('input, textarea, select, [contenteditable]')) return
    event.preventDefault()
    panel.showPopover()
  })

  function saveHistory(items) {
    historyItems = items
    try { localStorage.setItem(key, JSON.stringify(items)) } catch {}
    renderHistory()
  }

  function submit(value, trigger) {
    const keyword = value.trim()
    if (!keyword || search.disabled || (loading && keyword === submitted)) return
    panel.hidePopover()
    saveHistory([keyword, ...historyItems.filter(item => item !== keyword)].slice(0, limit))
    onSearch(keyword, trigger)
  }

  function updateButton() {
    const query = input.value.trim()
    send.disabled = search.disabled || !query || (loading && query === submitted)
  }

  function renderHistory() {
    updateButton()
    const matches = historyItems.filter(item => item.includes(input.value.trim()))
    list.replaceChildren(...matches.map((item, index) => el('li', null,
      button('history-item', item, () => submit(item)),
      button('history-remove', icon('close'), () => {
        saveHistory(historyItems.filter(value => value !== item))
        const adjacent = list.children[index] ?? list.lastElementChild
        const target = adjacent?.querySelector('.history-remove') ?? input
        target.focus()
      }, { 'aria-label': '删除搜索历史「' + item + '」' }))))
    if (!matches.length) historySection.remove()
    else if (!historySection.isConnected) panel.append(historySection)
  }

  function update(page, query = '', busy = false, disabled = false) {
    submitted = query
    loading = busy
    search.disabled = disabled
    brand.ariaCurrent = page === 'home' ? 'page' : null
    settings.ariaCurrent = page === 'settings' ? 'page' : null
    search.ariaKeyShortcuts = page === 'play' ? null : '/'
    updateButton()
  }

  return { main, panel, submit, update }
}
