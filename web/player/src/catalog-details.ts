import productDefaults from '../../../shared/product-defaults.json' with { type: 'json' }
import { gatewayConfig, getDetail } from './api.ts'
import { preferredLine, sourceKey, type Detail, type Site, type Source, type Work } from '../../common/catalog.ts'
import { episodeIndex, identifyEpisode } from './playback.ts'
import { getBookmark, getPosition, type Recent } from './storage.ts'
import type { DetailRoute } from './router.ts'
import { LruCache } from '../../common/lru.ts'

export function matchesSource(candidate: Source, saved?: Source) {
  if (!saved) return false
  if (sourceKey(candidate) === sourceKey(saved)) return true
  if (candidate.id !== saved.id || !candidate.site.name || candidate.site.name !== saved.site.name) return false
  return Boolean(candidate.site.gateway) !== Boolean(saved.site.gateway) &&
    !candidate.site.ambiguousName && !saved.site.ambiguousName
}

export function preferredResource(
  work: Work,
  candidates: Source[],
  previous?: Source,
  lastSite?: Pick<Site, 'gateway' | 'name'>,
  orderDefault?: (items: Source[]) => Source[],
): Source | undefined {
  const byLastSite = lastSite?.gateway
    ? candidates.find(item => item.site.gateway === lastSite.gateway)
    : lastSite?.name
      ? candidates.find(item => !item.site.ambiguousName && item.site.name === lastSite.name)
      : undefined
  const ordered = orderDefault ? orderDefault(candidates) : candidates
  return (previous ? candidates.find(item => matchesSource(item, previous)) : undefined) ??
    byLastSite ??
    ordered[0] ?? work.sources[0]
}

export function catalogDetails(
  resumePlayback: (index: number) => void,
  changed: () => void,
  orderSources: (items: Source[]) => Source[],
  replaceSource: (source: Source) => void,
) {
  type DetailState =
    | { kind: 'loading' | 'failed'; source?: Source; previous?: Detail; resume?: Recent }
    | { kind: 'ready'; value: Detail; line?: string; missingEpisode?: boolean }
  let detailVisitId: string | undefined
  let selected: Work | undefined
  let detailState: DetailState | undefined

  const detailCache = new LruCache<Detail>(productDefaults.detailCacheMaxEntries, productDefaults.detailCacheTtlMs)
  type Request = { promise: Promise<Detail>; cancel: AbortController; refresh: boolean }
  const requests = new Map<string, Request>()
  const failed = new Set<string>()
  let detailVisit: AbortController | undefined

  function ensureDetailVisit() {
    if (!detailVisit || detailVisit.signal.aborted) {
      detailVisit = new AbortController()
      requests.clear()
    }
    return detailVisit
  }

  function cachedDetail(key: string) {
    return detailCache.get(key)
  }

  function requestDetail(item: Source, visit = ensureDetailVisit(), refresh = false, priority?: RequestPriority) {
    const key = sourceKey(item)
    const pending = requests.get(key)
    failed.delete(key)
    if (pending?.refresh) return pending.promise
    if (refresh) {
      pending?.cancel.abort()
      detailCache.delete(key)
    } else {
      const cached = cachedDetail(key)
      if (cached) return Promise.resolve(cached)
      if (pending) return pending.promise
    }
    const cancel = new AbortController()
    const signal = AbortSignal.any([visit.signal, cancel.signal])
    const promise = getDetail(item, signal, priority, refresh).then(value => {
      if (!signal.aborted) {
        detailCache.set(key, value)
        if (priority === 'low') changed()
      }
      return value
    }).catch(error => {
      if (!signal.aborted && requests.get(key) === request) {
        failed.add(key)
      }
      throw error
    }).finally(() => {
      if (requests.get(key) === request) {
        requests.delete(key)
      }
    })
    const request = { promise, cancel, refresh }
    requests.set(key, request)
    return promise
  }

  let queued: Source[] = []
  let background = 0

  function prefetch() {
    const visit = detailVisit
    while (visit && !visit.signal.aborted && queued.length && background < productDefaults.detailPrefetchConcurrency) {
      const item = queued.shift()!
      const key = sourceKey(item)
      if (failed.has(key) || requests.has(key) || cachedDetail(key)) continue
      background++
      void requestDetail(item, visit, false, 'low').catch(() => {}).finally(() => {
        background--
        prefetch()
      })
    }
  }

  function updateWork(work?: Work) {
    if (!work || !detailState) return
    selected = work
    if (detailState.kind === 'loading') return
    const source = detailState.kind === 'ready' ? detailState.value.source : detailState.source
    queued = work.sources.filter(item => !matchesSource(item, source))
    prefetch()
  }

  function detailInfo(work: Work | undefined, ref: DetailRoute['source'], saved?: Recent) {
    const state = detailState
    let source = state?.kind === 'ready' ? state.value.source : state?.source
    if (!source && state?.kind === 'failed' && work) {
      const { gateway, id } = ref
      const { title, year } = work.display
      source = { site: { name: '', gateway }, id, title, year, poster: '', remarks: '' }
    }
    const line = state?.kind === 'ready' ? state.value.lines.find(item => item.id === state.line) : undefined
    const bookmark = saved && source && matchesSource(source, saved.source) ? saved : work && source && getBookmark(work.id, source)
    const resumeIndex = line && bookmark?.line === line.id ? episodeIndex(line.episodes, bookmark) : -1
    const selection = work && source && line?.episodes.length && identifyEpisode(work, source, line, Math.max(0, resumeIndex))
    return { work, source, state, line, resumeIndex, resumesPlayback: selection && getPosition(selection) > 0,
      resumeUnavailable: state?.kind === 'ready' && state.missingEpisode }
  }

  function availableSource(item: Source) {
    const key = sourceKey(item)
    return !failed.has(key) && cachedDetail(key)?.lines.length !== 0
  }

  function preferred(work: Work, previous?: Source, lastSite?: Site) {
    const available = work.sources.filter(availableSource)
    return preferredResource(work, available, previous, lastSite, orderSources)
  }

  async function restoreDetail(entry: DetailRoute, work?: Work, resume?: Recent, defaultChoice = false) {
    const visit = ensureDetailVisit()
    detailVisitId = entry.id
    selected = work
    queued = []
    const { gateway, id } = entry.source
    let resource = work?.sources.find(item => item.site.gateway === gateway && item.id === id)
    if (!resource) {
      const pending = { kind: 'loading' } as const
      detailState = pending
      changed()
      const catalog = await gatewayConfig().catch(() => undefined)
      if (visit.signal.aborted || detailVisitId !== entry.id || detailState !== pending) return
      const site = catalog?.sites.find(item => item.gateway === gateway)
      if (site) resource = { site, id, title: '', year: '', poster: '', remarks: '' }
    }
    if (!resource) {
      detailState = { kind: 'failed', resume }
      changed()
      return
    }
    selected ??= { id: entry.workId, display: resource, sources: [resource] }
    void loadDetail(resource, { line: entry.line, resume, refresh: !!resume, tried: defaultChoice ? new Set() : undefined })
  }

  async function loadDetail(nextSource: Source, options: { resume?: Recent; refresh?: boolean; line?: string; tried?: Set<string> } = {}) {
    const visit = ensureDetailVisit()
    queued = []
    const previous = detailState?.kind === 'ready' ? detailState.value : detailState?.previous
    const pending = { kind: 'loading', source: nextSource, previous } as const
    detailState = pending
    changed()
    function tryAlternative() {
      const { tried } = options
      if (!tried || !selected) return false
      tried.add(sourceKey(nextSource))
      const other = orderSources(selected.sources.filter(item => !tried.has(sourceKey(item)) && availableSource(item)))[0]
      if (!other?.site.gateway) return false
      replaceSource(other)
      void loadDetail(other, { tried })
      return true
    }
    try {
      const response = await requestDetail(nextSource, visit, options.refresh)
      if (visit.signal.aborted || detailState !== pending) return
      if (!response.lines.length && tryAlternative()) return
      const loaded = { ...response, source: { ...response.source,
        title: response.source.title || nextSource.title,
        year: /^(19|20)\d{2}$/.test(response.source.year) ? response.source.year : nextSource.year,
      } }
      if (selected && !selected.display.title) {
        selected = { ...selected, display: loaded.source, sources: [loaded.source] }
      }
      const bookmark = options.resume ?? (selected && getBookmark(selected.id, nextSource))
      const targetLine = preferredLine(loaded.lines, options.line ?? bookmark?.line)
      const index = targetLine && targetLine.id === bookmark?.line ? episodeIndex(targetLine.episodes, bookmark) : -1
      detailState = { kind: 'ready', value: loaded, line: targetLine?.id, missingEpisode: !!options.resume && index < 0 }
      if (options.resume && index >= 0) resumePlayback(index)
      else updateWork(selected)
      changed()
    } catch (error) {
      if (!visit.signal.aborted && detailState === pending) {
        if (tryAlternative()) return
        console.info('详情读取失败', nextSource.site.name, error)
        detailState = { kind: 'failed', source: nextSource, previous, resume: options.resume }
        updateWork(selected)
        changed()
      }
    }
  }

  function useLine(work: Work, value: Detail, line: string) {
    selected = work
    detailState = { kind: 'ready', value, line }
    queued = []
  }

  return {
    get id() { return detailVisitId },
    get work() { return selected },
    get resource() { return detailState },
    info: detailInfo,
    preferred,
    updateWork,
    pausePrefetch() { queued = [] },
    restore: restoreDetail,
    select(work: Work, item: Source) {
      selected = work
      void loadDetail(item)
    },
    retry(line?: string) {
      if (detailState?.kind === 'failed' && detailState.source) {
        void loadDetail(detailState.source, { line, refresh: true, resume: detailState.resume })
      }
    },
    useLine,
    enter: ensureDetailVisit,
    leave() {
      detailVisitId = undefined
      selected = undefined
      detailState = undefined
      queued = []
      detailVisit?.abort()
      detailVisit = undefined
      requests.clear()
    },
    clearFailed() {
      failed.clear()
    },
    cached: cachedDetail,
    request: requestDetail,
  }
}
