type InFlightEntry<T> = { promise: Promise<T>; controller: AbortController; waiters: number }

export function createInFlightDeduper<T = unknown>() {
  const inFlight = new Map<string, InFlightEntry<unknown>>()

  function wait<V>(key: string, entry: InFlightEntry<V>, signal: AbortSignal): Promise<V> {
    if (signal.aborted) return Promise.reject(signal.reason)
    entry.waiters++
    return new Promise<V>((resolve, reject) => {
      let settled = false
      const finish = () => {
        if (settled) return false
        signal.removeEventListener('abort', onAbort)
        settled = true
        entry.waiters--
        return true
      }
      const onAbort = () => {
        if (!finish()) return
        if (entry.waiters === 0) {
          if (inFlight.get(key) === entry) inFlight.delete(key)
          entry.controller.abort()
        }
        reject(signal.reason)
      }
      signal.addEventListener('abort', onAbort, { once: true })
      entry.promise.then(
        value => { if (finish()) resolve(value) },
        error => { if (finish()) reject(error) },
      )
    })
  }

  return {
    join<V = T>(key: string, signal: AbortSignal): Promise<V> | undefined {
      const entry = inFlight.get(key) as InFlightEntry<V> | undefined
      if (entry && !entry.controller.signal.aborted) return wait(key, entry, signal)
    },
    dedupe<V = T>(key: string, signal: AbortSignal, start: (shared: AbortSignal) => Promise<V>): Promise<V> {
      if (signal.aborted) return Promise.reject(signal.reason)
      const existing = inFlight.get(key) as InFlightEntry<V> | undefined
      let entry = existing && !existing.controller.signal.aborted ? existing : undefined
      if (!entry) {
        const controller = new AbortController()
        const promise = start(controller.signal).finally(() => {
          if (inFlight.get(key) === entry) inFlight.delete(key)
        })
        promise.catch(() => {})
        entry = { controller, waiters: 0, promise }
        inFlight.set(key, entry as InFlightEntry<unknown>)
      }
      return wait(key, entry, signal)
    },
  }
}

const sharedDeduper = createInFlightDeduper()

export function joinRequest<T>(key: string, signal: AbortSignal) {
  return sharedDeduper.join<T>(key, signal)
}

export function dedupeRequest<T>(key: string, signal: AbortSignal, start: (shared: AbortSignal) => Promise<T>): Promise<T> {
  return sharedDeduper.dedupe(key, signal, start)
}
