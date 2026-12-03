type InFlightEntry<T> = { promise: Promise<T>; controller: AbortController; waiters: number }
const inFlight = new Map<string, InFlightEntry<unknown>>()

export function joinRequest<T>(key: string, signal: AbortSignal) {
  const entry = inFlight.get(key) as InFlightEntry<T> | undefined
  if (entry && !entry.controller.signal.aborted) return waitForRequest(key, entry, signal)
}

export function dedupeRequest<T>(key: string, signal: AbortSignal, start: (shared: AbortSignal) => Promise<T>): Promise<T> {
  if (signal.aborted) return Promise.reject(signal.reason)
  const existing = inFlight.get(key) as InFlightEntry<T> | undefined
  let entry = existing && !existing.controller.signal.aborted ? existing : undefined
  if (!entry) {
    const controller = new AbortController()
    const created: InFlightEntry<T> = {
      controller,
      waiters: 0,
      promise: start(controller.signal).finally(() => {
        if (inFlight.get(key) === created) inFlight.delete(key)
      }),
    }
    inFlight.set(key, created as InFlightEntry<unknown>)
    entry = created
  }
  return waitForRequest(key, entry, signal)
}

function waitForRequest<T>(key: string, entry: InFlightEntry<T>, signal: AbortSignal): Promise<T> {
  if (signal.aborted) return Promise.reject(signal.reason)
  entry.waiters++
  return new Promise<T>((resolve, reject) => {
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
