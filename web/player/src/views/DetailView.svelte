<script lang="ts">
  import SourceChoice from '../../../ui/SourceChoice.svelte'
  import Poster from '../../../ui/Poster.svelte'
  import { displaySourceName, sourceKey, type Detail, type Line, type Source, type Work } from '../../../common/catalog.ts'
  import { episodeFocus } from '../router.svelte.ts'

  let {
    visibleWork,
    source,
    detail,
    readyDetail,
    line,
    detailBusy,
    detailError,
    sources,
    resumeIndex,
    resumesPlayback,
    resumeUnavailable,
    cachedDetail,
    onBack,
    onPlay,
    onChooseSource,
    onRetryDetail,
    onRetryRestore,
  }: {
    visibleWork?: Work
    source?: Source
    detail?: Detail
    readyDetail?: Detail
    line?: Line
    detailBusy: boolean
    detailError: boolean
    sources: Source[]
    resumeIndex: number
    resumesPlayback: boolean
    resumeUnavailable: boolean
    cachedDetail: (key: string) => Detail | undefined
    onBack: () => void
    onPlay: (index: number) => void
    onChooseSource: (item: Source) => void
    onRetryDetail: () => void
    onRetryRestore: () => void
  } = $props()

  let synopsis = $state<HTMLParagraphElement>()
  let expanded = $state(false)
  let truncated = $state(false)

  $effect(() => {
    void detail?.overview
    expanded = false
  })

  $effect(() => {
    void detail?.overview
    const element = synopsis
    if (!element || expanded) return
    const resize = new ResizeObserver(() => { truncated = element.scrollHeight > element.clientHeight + 1 })
    resize.observe(element)
    return () => resize.disconnect()
  })

  const focusSourceKey = $derived.by(() => {
    const enabled = (item: Source) => {
      const cached = cachedDetail(sourceKey(item))
      return !cached || cached.lines.length > 0
    }
    const active = source && sources.find(item => sourceKey(item) === sourceKey(source) && enabled(item))
    const target = active ?? sources.find(enabled)
    return target ? sourceKey(target) : undefined
  })
</script>

{#if visibleWork && source}
  {const detailPoster = $derived(readyDetail?.source.poster ?? '')}
  {const year = $derived(detail?.source.year && detail.source.year !== '0' ? detail.source.year : source.year)}
  {const metadata = $derived([year === '0' ? '' : year, detail?.source.category || source.category, detail?.source.area].filter(Boolean).join(' · '))}
  {const playIndex = $derived(Math.max(0, resumeIndex))}
  {const playEpisode = $derived(line ? (line.episodes[playIndex]?.name.trim() || `第 ${playIndex + 1} 集`) : '')}
  <div class="page-actions"><button class="quiet" onclick={onBack}>← 返回</button></div>
  <div class="work-overview">
    {#key sourceKey(source)}
      <Poster title={source.title} candidates={[detailPoster, source.poster]} eager priority />
    {/key}
    <div class="work-summary">
      <h1 data-page-focus tabindex="-1">{detail?.source.title || source.title || visibleWork.display.title}</h1>
      {#if metadata}<p class="muted work-meta">{metadata}</p>{/if}
      <button class="primary hero-action" disabled={detailBusy || !line} onclick={() => onPlay(playIndex)}>
        {[resumesPlayback ? '继续播放' : '播放', playEpisode].filter(Boolean).join(' · ')}
      </button>
      {#if resumeUnavailable}
        <p class="muted work-meta" role="status">找不到上次观看的剧集，可重新选源或选集。</p>
      {/if}
    </div>
  </div>
  {#if detail?.overview}
    <p id="synopsis" class={['synopsis', { collapsed: !expanded }]} bind:this={synopsis}>{detail.overview}</p>
    {#if truncated || expanded}
      <button class="text-action" aria-controls="synopsis" aria-expanded={expanded} onclick={() => { expanded = !expanded }}>{expanded ? '收起' : '展开简介'}</button>
    {/if}
  {/if}
  <section
    class="detail-section"
    id={focusSourceKey ? undefined : 'detail-resources-focus'}
    tabindex="-1"
    aria-labelledby="resources-heading"
  >
    <h2 id="resources-heading">资源</h2>
    <div class="source-grid">
      {#each sources as item (sourceKey(item))}
        {const key = $derived(sourceKey(item))}
        {const active = $derived(key === sourceKey(source))}
        {const cached = $derived(cachedDetail(key))}
        {const duplicate = $derived(sources.some(other => other !== item && other.site.name === item.site.name))}
        {const suffix = $derived(item.site.ambiguousName ? ' · ' + item.site.gateway + ' · ' + item.id : duplicate ? ' · ' + item.id : '')}
        <SourceChoice id={key === focusSourceKey ? 'detail-resources-focus' : undefined}
          label={displaySourceName(item.site.name) + suffix} {active} loading={detailBusy}
          disabled={!!cached && !cached.lines.length} onSelect={() => onChooseSource(item)} />
      {/each}
    </div>
  </section>
  <section class="detail-section" aria-labelledby="episode-heading">
    <h2 id="episode-heading">选集</h2>
    {#if detailBusy}
      <p class="muted inline-status" role="status"><span class="spinner" aria-hidden="true"></span><span>正在加载剧集</span></p>
    {:else if detailError}
      <div class="feedback">
        <p role="alert">资源加载失败</p>
        <button class="quiet" onclick={onRetryDetail}>重试</button>
      </div>
    {:else if !line}
      <p class="muted">暂无剧集</p>
    {:else}
      <div class={['episode-grid', { wide: line.episodes.some(item => item.name.length > 10) }]}>
        {#each line.episodes as item, index (index)}
          <button
            class="choice"
            id={episodeFocus(line.id, item.name, index)}
            aria-current={index === resumeIndex ? 'true' : undefined}
            onclick={() => onPlay(index)}
          >{item.name || `第 ${index + 1} 集`}</button>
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
      <p role="alert">资源加载失败</p>
      <button class="quiet" onclick={onRetryRestore}>重试</button>
    </div>
  {:else}<p class="muted inline-status" role="status"><span class="spinner" aria-hidden="true"></span><span>正在加载资源</span></p>{/if}
{/if}
