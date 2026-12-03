<script lang="ts">
  import Poster from '../Poster.svelte'
  import type { Source, Work } from '../api.ts'
  import { infiniteScroll } from '../lib/scroll.ts'

  let {
    submitted,
    searchBusy,
    errorMessage,
    failedSites,
    results,
    resultLimit = $bindable(16),
    resultsHeading = $bindable<HTMLElement | undefined>(),
    cardMetadata,
    posterCandidates,
    onRememberPoster,
    onRetry,
    onOpen,
  }: {
    submitted: string
    searchBusy: boolean
    errorMessage?: string
    failedSites: number
    results: Work[]
    resultLimit: number
    resultsHeading?: HTMLElement
    cardMetadata: (work: Work) => Source
    posterCandidates: (work: Work) => string[]
    onRememberPoster: (work: Work, url: string) => void
    onRetry: () => void
    onOpen: (work: Work) => void
  } = $props()
</script>

{#if submitted}
  <h1 class="catalog-lead search-results-title" bind:this={resultsHeading} tabindex="-1">
    <span>“{submitted}”的搜索结果</span>
    {#if searchBusy}<span class="spinner" role="status" aria-label="正在搜索"></span>{/if}
  </h1>
  {#if errorMessage}
    <div class="feedback">
      <p role="status">{errorMessage}</p>
      <button class="quiet" onclick={onRetry}>重试</button>
    </div>
  {:else if !searchBusy}
    {#if !results.length}
      <p class="muted status-note" role="status">未找到相关作品</p>
    {:else if failedSites}
      <p class="muted status-note" role="status">部分资源暂不可用</p>
    {/if}
  {/if}
  <ul class="poster-grid">
    {#each results.slice(0, resultLimit) as work, index (work.id)}
      {@const display = cardMetadata(work)}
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
          <small>{display.year === '0' ? '' : display.year} {display.remarks}</small>
        </button>
      </li>
    {/each}
  </ul>
  {#if resultLimit < results.length}<div use:infiniteScroll={() => { resultLimit += 16 }} aria-hidden="true"></div>{/if}
{/if}
