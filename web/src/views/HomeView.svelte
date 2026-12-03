<script lang="ts">
  import Poster from '../Poster.svelte'
  import { categories, doubanPoster, type HotItem, type Work } from '../api.ts'
  import { infiniteScroll } from '../lib/scroll.ts'
  import type { Recent } from '../storage.ts'

  let {
    recent,
    hotItems,
    hotVisible = $bindable(20),
    hotError,
    category,
    posterCandidates,
    onRememberPoster,
    onOpenRecent,
    onChooseCategory,
    onSelectHot,
    onRetryHot,
  }: {
    recent: Recent[]
    hotItems: HotItem[]
    hotVisible: number
    hotError: boolean
    category: string
    posterCandidates: (work: Work) => string[]
    onRememberPoster: (work: Work, url: string) => void
    onOpenRecent: (item: Recent) => void
    onChooseCategory: (id: string) => void
    onSelectHot: (item: HotItem) => void
    onRetryHot: () => void
  } = $props()
</script>

{#if recent.length}
  <section aria-labelledby="recent-heading" class="catalog-section">
    <h2 id="recent-heading" class="catalog-lead">继续观看</h2>
    <ul class="recent-strip">
      {#each recent.slice(0, 4) as item (item.work.id)}
        <li>
          <button class="recent-card" id={'recent-' + item.work.id} onclick={() => onOpenRecent(item)}>
            <Poster
              title={item.work.display.title}
              candidates={posterCandidates(item.work)}
              recent
              onShown={url => onRememberPoster(item.work, url)}
            />
            <span class="recent-card-meta">
              <strong>{item.work.display.title}</strong>
              <small>{item.episode || `第 ${item.index + 1} 集`}</small>
              <progress class="recent-progress" aria-label="观看进度" max="100" value={item.progress ?? 0}></progress>
            </span>
          </button>
        </li>
      {/each}
    </ul>
  </section>
{/if}

<section aria-labelledby="hot-heading" class="catalog-section">
  <h2 id="hot-heading" class="catalog-lead">热门推荐</h2>
  <div class="choices hot-categories" aria-label="热门分类">
    {#each categories as [id, name] (id)}
      <button class="choice" aria-pressed={category === id} onclick={() => onChooseCategory(id)}>{name}</button>
    {/each}
  </div>
  <ul class="poster-grid">
    {#each hotItems.slice(0, hotVisible) as item, index (item.id)}
      <li>
        <button class="poster-card" id={'hot-' + item.id} onclick={() => onSelectHot(item)}>
          <Poster title={item.title} candidates={[doubanPoster(item.poster), item.poster]} eager={index < 5} priority={index === 0} />
          <strong>{item.title}</strong>
          <small>{item.year}{item.rating ? ` · ${item.rating.toFixed(1)}` : ''}</small>
        </button>
      </li>
    {/each}
  </ul>
  {#if hotVisible < hotItems.length}<div use:infiniteScroll={() => { hotVisible += 20 }} aria-hidden="true"></div>{/if}
  {#if hotError}
    <div class="feedback">
      <p role="alert">推荐暂不可用</p>
      <button class="quiet" onclick={onRetryHot}>重试</button>
    </div>
  {/if}
</section>
