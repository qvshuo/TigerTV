type InFlightEntry<T> = { promise: Promise<T>; controller: AbortController; waiters: number; fresh: boolean }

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

  function join<V = T>(key: string, signal: AbortSignal, fresh = false): Promise<V> | undefined {
    const entry = inFlight.get(key) as InFlightEntry<V> | undefined
    if (entry && (!fresh || entry.fresh) && !entry.controller.signal.aborted) return wait(key, entry, signal)
  }

  function dedupe<V = T>(
    key: string, signal: AbortSignal,
    start: (shared: AbortSignal, isCurrent: () => boolean) => Promise<V>,
    fresh = false,
  ): Promise<V> {
    if (signal.aborted) return Promise.reject(signal.reason)
    const pending = join<V>(key, signal, fresh)
    if (pending) return pending
    const controller = new AbortController()
    const isCurrent = () => inFlight.get(key)?.controller === controller
    const promise = start(controller.signal, isCurrent).finally(() => {
      if (isCurrent()) inFlight.delete(key)
    })
    promise.catch(() => {})
    const entry = { controller, waiters: 0, promise, fresh }
    inFlight.set(key, entry)
    return wait(key, entry, signal)
  }

  return { join, dedupe }
}

export const { join: joinRequest, dedupe: dedupeRequest } = createInFlightDeduper()
