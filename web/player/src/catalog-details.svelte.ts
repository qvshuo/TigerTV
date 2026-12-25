import { SvelteMap, SvelteSet } from 'svelte/reactivity'
import productDefaults from '../../../shared/product-defaults.json' with { type: 'json' }
import { getDetail } from './api.ts'
import { sourceKey, type Detail, type Episode, type Site, type Source, type Work } from '../../common/catalog.ts'
import { LruCache } from '../../common/lru.ts'
import type { Bookmark } from './storage.ts'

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

export function episodeIndex(items: Episode[], bookmark: Bookmark) {
  if (typeof bookmark.episode !== 'string' || !Number.isInteger(bookmark.index) || bookmark.index < 0) return -1
  if (items[bookmark.index]?.name === bookmark.episode) return bookmark.index
  const first = items.findIndex(item => item.name === bookmark.episode)
  return first === items.findLastIndex(item => item.name === bookmark.episode) ? first : -1
}

export function catalogDetails() {
  const detailCache = new LruCache<Detail>(productDefaults.detailCacheMaxEntries, productDefaults.detailCacheTtlMs)
  let version = $state(0)
  type Request = { promise: Promise<Detail>; cancel: AbortController }
  const requests = new SvelteMap<string, Request>()
  const failed = new SvelteSet<string>()
  let detailVisit = $state.raw<AbortController>()

  function ensureDetailVisit() {
    if (!detailVisit || detailVisit.signal.aborted) {
      detailVisit = new AbortController()
      requests.clear()
    }
    return detailVisit
  }

  function cachedDetail(key: string) {
    void version
    return detailCache.get(key)
  }

  function requestDetail(item: Source, visit = ensureDetailVisit(), refresh = false, priority?: RequestPriority) {
    const key = sourceKey(item)
    const pending = requests.get(key)
    failed.delete(key)
    if (refresh) {
      pending?.cancel.abort()
      if (detailCache.delete(key)) version++
    } else {
      const cached = cachedDetail(key)
      if (cached) return Promise.resolve(cached)
      if (pending) return pending.promise
    }
    const cancel = new AbortController()
    const signal = AbortSignal.any([visit.signal, cancel.signal])
    const promise = getDetail(item, signal, priority).then(value => {
      if (!signal.aborted) {
        detailCache.set(key, value)
        version++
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
    const request = { promise, cancel }
    requests.set(key, request)
    return promise
  }

  return {
    get visit() { return detailVisit },
    enter: ensureDetailVisit,
    leave() {
      detailVisit?.abort()
      detailVisit = undefined
      requests.clear()
    },
    clearFailed() {
      failed.clear()
    },
    cached: cachedDetail,
    request: requestDetail,
    state: (key: string) => {
      if (requests.has(key)) return 'loading'
      if (failed.has(key)) return 'failed'
    },
  }
}
