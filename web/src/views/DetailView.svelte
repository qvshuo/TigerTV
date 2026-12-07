<script lang="ts">
  import Poster from '../Poster.svelte'
  import { displaySourceName, sourceKey, type Detail, type Line, type Source, type Work } from '../api.ts'
  import { episodeFocus } from '../router.svelte.ts'

  let {
    visibleWork,
    source,
    detail,
    readyDetail,
    line,
    selectedLine,
    detailBusy,
    detailError,
    sourceGroups,
    resumeIndex,
    resumesPlayback,
    resumeUnavailable,
    openResources,
    onResourcesOpened,
    cachedDetail,
    sourceState,
    onBack,
    onPlay,
    onChooseSource,
    onChooseLine,
    onRetryDetail,
    onRetryRestore,
  }: {
    visibleWork?: Work
    source?: Source
    detail?: Detail
    readyDetail?: Detail
    line?: Line
    selectedLine?: string
    detailBusy: boolean
    detailError: boolean
    sourceGroups: { title: string; sources: Source[] }[]
    resumeIndex: number
    resumesPlayback: boolean
    resumeUnavailable: boolean
    openResources: boolean
    onResourcesOpened: () => void
    cachedDetail: (key: string) => Detail | undefined
    sourceState: (key: string) => 'loading' | 'failed' | undefined
    onBack: () => void
    onPlay: (index: number) => void
    onChooseSource: (item: Source) => void
    onChooseLine: (id: string) => void
    onRetryDetail: () => void
    onRetryRestore: () => void
  } = $props()

  let resourceDialog = $state<HTMLDialogElement>()
  let resourceTrigger = $state<HTMLButtonElement>()
  const activeSource = $derived(source && sourceKey(source))
  const canChooseSource = $derived(sourceGroups.some(group => group.sources.some(item => sourceKey(item) !== activeSource)))

  $effect(() => {
    if (openResources && resourceDialog && canChooseSource) {
      resourceTrigger?.focus({ preventScroll: true })
      resourceDialog.showModal()
      onResourcesOpened()
    }
  })
</script>

{#if visibleWork && source}
  {@const detailPoster = readyDetail?.source.poster ?? ''}
  {@const year = detail?.source.year && detail.source.year !== '0' ? detail.source.year : source.year}
  {@const metadata = [year === '0' ? '' : year, detail?.source.category || source.category, detail?.source.area].filter(Boolean).join(' · ')}
  {@const playIndex = Math.max(0, resumeIndex)}
  {@const playEpisode = line ? (line.episodes[playIndex]?.name.trim() || `第 ${playIndex + 1} 集`) : ''}
  <div class="page-actions"><button class="quiet" onclick={onBack}>← 返回</button></div>
  <div class="work-overview">
    {#key sourceKey(source)}
      <Poster title={source.title} candidates={[detailPoster, source.poster]} eager priority />
    {/key}
    <div class="work-summary">
      <h1 data-page-focus tabindex="-1">{detail?.source.title || source.title || visibleWork.display.title}</h1>
      {#if metadata}<p class="muted work-meta">{metadata}</p>{/if}
      {#if detail?.overview}<p class="synopsis">{detail.overview}</p>{/if}
      <div class="detail-actions">
        <button class="primary hero-play" disabled={detailBusy || !line} onclick={() => onPlay(playIndex)}>
          {[resumesPlayback ? '继续播放' : '播放', playEpisode].filter(Boolean).join(' · ')}
        </button>
        {#if canChooseSource}
          <button type="button" class="quiet" bind:this={resourceTrigger} aria-haspopup="dialog"
            onclick={() => resourceDialog?.showModal()}>换源</button>
        {/if}
      </div>
      {#if source.site.name}<p class="muted work-meta">当前资源 · {displaySourceName(source.site.name)}</p>{/if}
      {#if resumeUnavailable}
        <p class="muted" role="status">找不到上次观看的剧集，可重新选源或选集。</p>
      {/if}
    </div>
  </div>
  <dialog bind:this={resourceDialog} aria-labelledby="resources-heading">
    <form method="dialog" class="dialog-header">
      <h1 id="resources-heading">选择资源</h1>
      <button class="quiet">完成</button>
    </form>
    {#each sourceGroups as group (group.title)}
      {#if group.sources.length}
        <div class="source-group">
          <h3>{group.title}</h3>
          <div class="source-grid">
            {#each group.sources as item (sourceKey(item))}
              {@const key = sourceKey(item)}
              {@const active = key === sourceKey(source)}
              {@const cached = cachedDetail(key)}
              {@const busy = (active && detailBusy) || sourceState(key) === 'loading'}
              {@const duplicate = group.sources.some(other => other !== item && other.site.name === item.site.name)}
              <button
                class="choice source-choice"
                aria-pressed={active}
                aria-busy={busy}
                disabled={!!cached && !cached.lines.length}
                onclick={() => { if (!active) onChooseSource(item) }}
              >
                <span>{displaySourceName(item.site.name)}{item.site.ambiguousName ? ' · ' + item.site.gateway + ' · ' + item.id : duplicate ? ' · ' + item.id : ''}</span>
                {#if busy}<span class="spinner" aria-hidden="true"></span>{/if}
              </button>
            {/each}
          </div>
        </div>
      {/if}
    {/each}
    {#if detailBusy}
      <p class="muted" role="status">正在加载剧集</p>
    {:else if detailError}
      <p role="alert">资源加载失败</p>
      <button class="quiet" onclick={onRetryDetail}>重试</button>
    {:else if !line}
      <p class="muted" role="status">暂无剧集</p>
    {/if}
  </dialog>
  {#if readyDetail && readyDetail.lines.length > 1}
    <section class="detail-section" aria-labelledby="line-heading">
      <h2 id="line-heading">线路</h2>
      <div class="choices">
        {#each readyDetail.lines as option (option.id)}
          <button
            type="button"
            class="choice"
            aria-pressed={option.id === selectedLine}
            onclick={() => onChooseLine(option.id)}
          >{option.name}</button>
        {/each}
      </div>
    </section>
  {/if}
  <section class="detail-section" aria-labelledby="episode-heading">
    <h2 id="episode-heading">选集</h2>
    {#if detailBusy}
      <p class="muted" role="status">正在加载剧集</p>
    {:else if detailError}
      <div class="feedback">
        <p role="alert">资源加载失败</p>
        <button class="quiet" onclick={onRetryDetail}>重试</button>
      </div>
    {:else if !line}
      <p class="muted">暂无剧集</p>
    {:else}
      <div class="choices">
        {#each line.episodes as item, index (index)}
          <button class="choice" id={episodeFocus(line.id, item.name, index)} onclick={() => onPlay(index)}>{item.name || `第 ${index + 1} 集`}</button>
        {/each}
      </div>
    {/if}
  </section>
{:else}
  <div class="page-actions">
    <button class="quiet" onclick={onBack}>← 返回</button>
  </div>
  {#if detailError}
    <div class="feedback">
      <p class="muted" role="alert">资源加载失败</p>
      <button class="quiet" onclick={onRetryRestore}>重试</button>
    </div>
  {:else}<p class="muted" role="status">正在加载资源</p>{/if}
{/if}
