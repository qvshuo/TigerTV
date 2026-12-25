<script lang="ts">
  import Search from '@lucide/svelte/icons/search'
  import X from '@lucide/svelte/icons/x'
  import productDefaults from '../../shared/product-defaults.json' with { type: 'json' }

  let {
    panel = $bindable(), enabledShortcut = true, submitted = '', disabled = false, loading = false, maxlength, onSearch,
  }: {
    panel?: HTMLElement
    enabledShortcut?: boolean
    submitted?: string
    disabled?: boolean
    loading?: boolean
    maxlength?: number
    onSearch: (keyword: string, trigger?: string) => void
  } = $props()

  const key = 'tigertv:v1:search-history'
  const limit = productDefaults.searchHistoryLimit
  let query = $state('')
  let input: HTMLInputElement
  let historyItems = $state.raw<string[]>(loadHistory())
  const matchingHistory = $derived(historyItems.filter(item => item.includes(query.trim())))

  function loadHistory(): string[] {
    try {
      const saved = JSON.parse(localStorage.getItem(key) ?? '[]')
      if (Array.isArray(saved)) return saved.filter(item => typeof item === 'string' && item.trim()).slice(0, limit)
    } catch {}
    return []
  }

  function saveHistory(items: string[]) {
    historyItems = items
    try { localStorage.setItem(key, JSON.stringify(items)) } catch {}
  }

  export function submit(value: string, trigger?: string) {
    const keyword = value.trim()
    if (!keyword || disabled || (loading && keyword === submitted)) return
    panel?.hidePopover()
    saveHistory([keyword, ...historyItems.filter(item => item !== keyword)].slice(0, limit))
    onSearch(keyword, trigger)
  }

  const pending = $derived(loading && query.trim() === submitted)
</script>

<svelte:window onkeydown={event => {
  if (!enabledShortcut || disabled || event.key !== '/' || event.repeat || event.isComposing || event.defaultPrevented ||
      event.ctrlKey || event.metaKey || event.altKey || document.querySelector(':modal, :popover-open')) return
  if (event.target instanceof Element && event.target.closest('input, textarea, select, [contenteditable]')) return
  event.preventDefault()
  panel?.showPopover()
}} />

<button type="button" class="nav-link" title="搜索" aria-keyshortcuts={enabledShortcut ? '/' : undefined} aria-label="搜索" {disabled} popovertarget="catalog-search">
  <Search size={24} aria-hidden="true" />
</button>
<div id="catalog-search" class="search-panel" popover="auto" bind:this={panel}
  onbeforetoggle={event => { if (event.newState === 'open') query = submitted }}>
  <form class="search-form" role="search" onsubmit={event => { event.preventDefault(); submit(query) }}>
    <!-- svelte-ignore a11y_autofocus (native popover focuses only when opened) -->
    <input type="search" {maxlength} bind:this={input} bind:value={query} placeholder="搜索电影、剧集或综艺" aria-label="作品名称" enterkeyhint="search" autofocus />
    <button class="primary" disabled={disabled || pending || !query.trim()}>搜索</button>
    <button class="quiet" type="button" popovertarget="catalog-search" popovertargetaction="hide">取消</button>
  </form>
  {#if matchingHistory.length}
    <section aria-labelledby="history-heading" class="history-section">
      <div class="section-heading">
        <h2 id="history-heading">搜索历史</h2>
        <button class="history-clear" onclick={() => { saveHistory([]); input?.focus() }}>清空</button>
      </div>
      <ul class="search-history" role="list">
        {#each matchingHistory as item (item)}
          <li>
            <button type="button" class="history-item" onclick={() => submit(item)}>{item}</button>
            <button
              type="button"
              class="history-remove"
              aria-label={`删除搜索历史「${item}」`}
              onclick={event => {
                const refocus = matchingHistory.length === 1 || event.detail === 0
                saveHistory(historyItems.filter(value => value !== item))
                if (refocus) input?.focus()
              }}
            >
              <X size={16} aria-hidden="true" />
            </button>
          </li>
        {/each}
      </ul>
    </section>
  {/if}
</div>
