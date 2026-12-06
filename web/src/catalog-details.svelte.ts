import productDefaults from '../../shared/product-defaults.json' with { type: 'json' }
import { getDetail, type Detail, type Source } from './api.ts'
import { LruCache } from './lib/lru-cache.ts'

export const sourceKey = (item: Source) => JSON.stringify([item.site.gateway ?? item.site.name, item.id])

export function catalogDetails() {
  const detailCache = new LruCache<Detail>(productDefaults.detailCacheMaxEntries, productDefaults.detailCacheTtlMs)
  let version = $state(0)
  type Request = { promise: Promise<Detail>; cancel: AbortController }
  let requests = $state.raw(new Map<string, Request | 'failed'>())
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
    if (refresh) {
      if (pending && pending !== 'failed') pending.cancel.abort()
      if (detailCache.delete(key)) version++
    } else {
      const cached = cachedDetail(key)
      if (cached) return Promise.resolve(cached)
      if (pending && pending !== 'failed') return pending.promise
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
      if (!signal.aborted && requests.get(key) === request) requests = new Map(requests).set(key, 'failed')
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
    leave: () => detailVisit?.abort(),
    cached: cachedDetail,
    request: requestDetail,
    state: (key: string) => {
      const request = requests.get(key)
      return request === 'failed' ? request : request && 'loading'
    },
  }
}
