import productDefaults from '../../../shared/product-defaults.json' with { type: 'json' }

export function createSourceHealth(now: () => number = () => Date.now()) {
  const records = new Map<string, { failures: number; updatedAtMs: number }>()

  function current(siteId: string, time: number) {
    const record = records.get(siteId)
    if (!record) return undefined
    if (time - record.updatedAtMs > productDefaults.sourceHealthTtlMs) {
      records.delete(siteId)
      return undefined
    }
    return record
  }

  function recordSuccess(siteId: string) {
    records.delete(siteId)
  }

  function recordFailure(siteId: string) {
    if (!siteId) return
    const time = now()
    records.set(siteId, { failures: (current(siteId, time)?.failures ?? 0) + 1, updatedAtMs: time })
  }

  function orderCandidates<T>(items: T[], keyOf: (item: T) => string): T[] {
    const time = now()
    const rank = (item: T) => {
      const record = current(keyOf(item), time)
      if (!record) return 0
      return record.failures >= productDefaults.sourceFailureThreshold &&
        time - record.updatedAtMs < productDefaults.sourceCooldownMs ? 2 : 1
    }
    return [...items].sort((a, b) => rank(a) - rank(b))
  }

  return { recordSuccess, recordFailure, orderCandidates }
}
