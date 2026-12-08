import productDefaults from '../../shared/product-defaults.json' with { type: 'json' }
import { getDetail, sourceKey, type Detail, type Episode, type Line, type Site, type Source, type Work } from './api.ts'
import { LruCache } from './lib/lru-cache.ts'
import type { Bookmark } from './storage.ts'

function matchesSource(candidate: Source, saved: Source) {
  if (sourceKey(candidate) === sourceKey(saved)) return true
  if (candidate.id !== saved.id || !candidate.site.name || candidate.site.name !== saved.site.name) return false
  return Boolean(candidate.site.gateway) !== Boolean(saved.site.gateway) &&
    !candidate.site.ambiguousName && !saved.site.ambiguousName
}

export function preferredResource(work: Work, candidates: Source[], previous?: Source, lastSite?: Pick<Site, 'gateway' | 'name'>): Source | undefined {
  const byLastSite = lastSite?.gateway
    ? candidates.find(item => item.site.gateway === lastSite.gateway)
    : lastSite?.name
      ? candidates.find(item => !item.site.ambiguousName && item.site.name === lastSite.name)
      : undefined
  return (previous ? candidates.find(item => matchesSource(item, previous)) : undefined) ??
    byLastSite ??
    candidates[0] ?? work.sources[0]
}

export function preferredLine(lines: Line[], remembered?: string) {
  return lines.find(item => item.id === remembered) ??
    lines.find(item => item.episodes.length > 0 &&
      item.episodes.every(episode => /\.(?:m3u8|mp4)$/i.test(episode.url.split(/[?#]/, 1)[0]))) ??
    lines[0]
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
  let requests = $state.raw(new Map<string, Request>())
  let failed = $state.raw(new Set<string>())
  let detailVisit = $state.raw<AbortController>()

  function ensureDetailVisit() {
    if (!detailVisit || detailVisit.signal.aborted) {
      detailVisit = new AbortController()
      requests = new Map()
    }
    return detailVisit
  }

  function cachedDetail(key: string) {
    void version
    return detailCache.get(key)
  }

  function requestDetail(item: Source, visit = ensureDetailVisit(), refresh = false) {
    const key = sourceKey(item)
    const pending = requests.get(key)
    if (failed.has(key)) {
      const next = new Set(failed)
      next.delete(key)
      failed = next
    }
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
    const promise = getDetail(item, signal).then(value => {
      if (!signal.aborted) {
        detailCache.set(key, value)
        version++
      }
      return value
    }).catch(error => {
      if (!signal.aborted && requests.get(key) === request) {
        failed = new Set(failed).add(key)
      }
      throw error
    }).finally(() => {
      if (requests.get(key) === request) {
        requests = new Map(requests)
        requests.delete(key)
      }
    })
    const request = { promise, cancel }
    requests = new Map(requests).set(key, request)
    return promise
  }

  return {
    get visit() { return detailVisit },
    enter: ensureDetailVisit,
    leave() {
      detailVisit?.abort()
      detailVisit = undefined
      requests = new Map()
    },
    clearFailed() {
      if (failed.size) failed = new Set()
    },
    cached: cachedDetail,
    request: requestDetail,
    state: (key: string) => {
      if (requests.has(key)) return 'loading'
      if (failed.has(key)) return 'failed'
    },
  }
}
