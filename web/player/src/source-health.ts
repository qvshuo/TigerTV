import productDefaults from '../../../shared/product-defaults.json' with { type: 'json' }

type HealthRecord = {
  consecutiveFailures: number
  cooldownUntilMs: number
  ewmaFirstFrameMs?: number
  updatedAtMs: number
}

export function createSourceHealth(now: () => number = () => Date.now()) {
  const records = new Map<string, HealthRecord>()

  function current(siteId: string, time: number): HealthRecord | undefined {
    const record = records.get(siteId)
    if (!record) return undefined
    if (time - record.updatedAtMs > productDefaults.sourceHealthTtlMs) {
      records.delete(siteId)
      return undefined
    }
    return record
  }

  function recordSuccess(siteId: string, firstFrameMs?: number) {
    if (!siteId) return
    const time = now()
    const previous = current(siteId, time)
    const sample = typeof firstFrameMs === 'number' && Number.isFinite(firstFrameMs) && firstFrameMs > 0
      ? firstFrameMs : undefined
    const ewmaFirstFrameMs = sample === undefined
      ? previous?.ewmaFirstFrameMs
      : previous?.ewmaFirstFrameMs === undefined
        ? sample
        : Math.round(0.3 * sample + 0.7 * previous.ewmaFirstFrameMs)
    records.set(siteId, {
      consecutiveFailures: 0,
      cooldownUntilMs: 0,
      ewmaFirstFrameMs,
      updatedAtMs: time,
    })
  }

  function recordFailure(siteId: string) {
    if (!siteId) return
    const time = now()
    const previous = current(siteId, time)
    const consecutiveFailures = (previous?.consecutiveFailures ?? 0) + 1
    const cooldownUntilMs = consecutiveFailures >= productDefaults.sourceFailureThreshold
      ? time + productDefaults.sourceCooldownMs
      : 0
    records.set(siteId, {
      consecutiveFailures,
      cooldownUntilMs,
      ewmaFirstFrameMs: previous?.ewmaFirstFrameMs,
      updatedAtMs: time,
    })
  }

  function isCoolingDown(siteId: string): boolean {
    const time = now()
    const record = current(siteId, time)
    return Boolean(record && record.cooldownUntilMs > time)
  }

  function orderCandidates<T>(items: T[], keyOf: (item: T) => string): T[] {
    if (items.length <= 1) return items
    const time = now()
    const tier = (item: T) => {
      const record = current(keyOf(item), time)
      if (!record) return 0
      if (record.cooldownUntilMs > time) return 2
      return record.consecutiveFailures > 0 ? 1 : 0
    }
    return items
      .map((item, index) => ({ item, index, rank: tier(item) }))
      .sort((a, b) => a.rank - b.rank || a.index - b.index)
      .map(entry => entry.item)
  }

  return { recordSuccess, recordFailure, isCoolingDown, orderCandidates }
}
