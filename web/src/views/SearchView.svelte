<script lang="ts">
  import { tick } from 'svelte'
  import Poster from '../Poster.svelte'
  import type { Source, Work } from '../api.ts'
  import { infiniteScroll } from '../lib/scroll.ts'

  let {
    submitted,
    searchBusy,
    errorMessage,
    results,
    resultLimit = $bindable(16),
    cardMetadata,
    posterCandidates,
    onRememberPoster,
    onRetry,
    onOpen,
  }: {
    submitted: string
    searchBusy: boolean
    errorMessage?: string
    results: Work[]
    resultLimit: number
    cardMetadata: (work: Work) => Source
    posterCandidates: (work: Work) => string[]
    onRememberPoster: (work: Work, url: string) => void
    onRetry: () => void
    onOpen: (work: Work) => void
  } = $props()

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
  {#if errorMessage}
    <div class="feedback">
      <p role="alert">{errorMessage}</p>
      <button class="quiet" onclick={onRetry}>重试</button>
    </div>
  {:else if !searchBusy && !results.length}
    <p class="muted status-note" role="status">未找到相关作品</p>
  {/if}
  <ul class="poster-grid">
    {#each results.slice(0, resultLimit) as work, index (work.id)}
      {@const display = cardMetadata(work)}
      {@const meta = [display.year === '0' ? '' : display.year, `${work.sources.length} 个资源`, display.remarks].filter(Boolean).join(' · ')}
      <li>
        <button class="poster-card" id={'result-' + work.id} onclick={() => onOpen(work)}>
          <Poster
            title={display.title}
            candidates={posterCandidates(work)}
            eager={index < 4}
            priority={index === 0}
            onShown={url => onRememberPoster(work, url)}
          />
          <strong>{display.title || '未命名作品'}</strong>
          <small>{meta}</small>
        </button>
      </li>
    {/each}
  </ul>
  {#if resultLimit < results.length}
    <button type="button" class="quiet" use:infiniteScroll={() => { resultLimit += 16 }} onclick={loadMore}>加载更多</button>
  {/if}
{/if}
