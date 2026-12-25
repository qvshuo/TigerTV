<script lang="ts">
  import { tick } from 'svelte'
  import SearchCard from '../../../ui/SearchCard.svelte'
  import type { Source, Work } from '../../../common/catalog.ts'
  import { infiniteScroll } from '../lib/scroll.ts'

  let {
    submitted,
    searchBusy,
    failed,
    results,
    resultLimit = $bindable(16),
    cardMetadata,
    posterCandidates,
    onRememberPoster,
    onOpen,
  }: {
    submitted: string
    searchBusy: boolean
    failed: boolean
    results: Work[]
    resultLimit: number
    cardMetadata: (work: Work) => Source
    posterCandidates: (work: Work) => string[]
    onRememberPoster: (work: Work, url: string) => void
    onOpen: (work: Work) => void
  } = $props()

  function showMore() {
    resultLimit += 16
  }

  async function loadMore() {
    const first = results[resultLimit]
    if (!first) return
    resultLimit += 16
    await tick()
    document.getElementById('result-' + first.id)?.focus()
  }
</script>

{#if submitted}
  <h1 class="catalog-lead search-results-title" data-page-focus tabindex="-1">
    <span>“{submitted}”的搜索结果</span>
    {#if searchBusy}<span class="spinner" role="status" aria-label="正在搜索"></span>{/if}
  </h1>
  {#if !searchBusy && !results.length}
    <p class="muted status-note" role="status">{failed ? '资源暂不可用' : '未找到相关作品'}</p>
  {/if}
  <ul class="poster-grid" role="list">
    {#each results.slice(0, resultLimit) as work, index (work.id)}
      {const display = $derived(cardMetadata(work))}
      <SearchCard id={work.id} title={display.title} year={display.year} count={work.sources.length}
        status={display.remarks} candidates={posterCandidates(work)} {index}
        onShown={url => onRememberPoster(work, url)} onOpen={() => onOpen(work)} />
    {/each}
  </ul>
  {#if resultLimit < results.length}
    <button type="button" class="quiet load-more" {@attach infiniteScroll(showMore)} onclick={loadMore}>加载更多</button>
  {/if}
{/if}
