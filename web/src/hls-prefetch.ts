import Hls, { type Fragment, type FragmentLoaderContext, type HlsConfig, type LoaderCallbacks, type LoaderConfiguration } from 'hls.js'

const maxBytes = 8 * 1024 * 1024

type Progress = { start: number; first: number; loaded: number; total: number; update?: () => void }

async function download(url: string, controller: AbortController, progress: Progress) {
  const timeout = setTimeout(() => controller.abort(), 8_000)
  try {
    const response = await fetch(url, { priority: 'low', signal: controller.signal })
    const length = Number(response.headers.get('Content-Length'))
    if (response.status !== 200 || !response.body || length > maxBytes) {
      controller.abort()
      return
    }
    const reader = response.body.getReader()
    const chunks: Uint8Array[] = []
    progress.total = length
    while (true) {
      const { done, value } = await reader.read()
      if (done) break
      if (progress.loaded + value.byteLength > maxBytes) {
        controller.abort()
        return
      }
      chunks.push(value)
      progress.first ||= performance.now()
      progress.loaded += value.byteLength
      progress.update?.()
    }
    if (!progress.loaded) return
    const data = new Uint8Array(progress.loaded)
    let offset = 0
    for (const chunk of chunks) {
      data.set(chunk, offset)
      offset += chunk.byteLength
    }
    return { data: data.buffer, url: response.url, end: performance.now() }
  } catch {
    return undefined
  } finally {
    clearTimeout(timeout)
  }
}

function wholeFragment(frag: Fragment | undefined): frag is Fragment & { sn: number } {
  return !!frag && typeof frag.sn === 'number' && !frag.byteRange.length && !frag.gap && !frag.initSegment &&
    (!frag.encrypted || frag.decryptdata?.method === 'AES-128') && /^https?:\/\//i.test(frag.url)
}

type WarmedSegment = {
  controller: AbortController
  progress: Progress
  result: Promise<{ data: ArrayBuffer; url: string; end: number } | undefined>
  expiresAt: number
}
const warmedSegments = new Map<string, WarmedSegment>()

export function warmSegment(url: string, signal?: AbortSignal) {
  if (!/^https?:\/\//i.test(url)) return
  const existing = warmedSegments.get(url)
  if (existing && existing.expiresAt > Date.now()) return
  for (const [, entry] of warmedSegments) entry.controller.abort()
  warmedSegments.clear()
  const controller = new AbortController()
  const onAbort = () => controller.abort()
  signal?.addEventListener('abort', onAbort, { once: true })
  const progress: Progress = { start: performance.now(), first: 0, loaded: 0, total: 0 }
  const result = download(url, controller, progress).finally(() => signal?.removeEventListener('abort', onAbort))
  warmedSegments.set(url, { controller, progress, result, expiresAt: Date.now() + 60_000 })
}

export function fragmentLoader(engine: () => Hls | null, media: EventTarget, signal: AbortSignal) {
  const Base = Hls.DefaultConfig.loader as NonNullable<HlsConfig['fLoader']>
  type Prefetch = { url: string; level: number; sn: number; controller: AbortController; progress: Progress; result: ReturnType<typeof download> }
  const pending = new Map<string, Prefetch>()
  let inFlight = 0
  const keyOf = (level: number, sn: number, url: string) => `${level}:${sn}:${url}`
  function cancelPending() {
    for (const entry of pending.values()) entry.controller.abort()
    pending.clear()
  }
  media.addEventListener('seeking', cancelPending, { signal })
  signal.addEventListener('abort', cancelPending, { once: true })

  return class extends Base {
    private waiting?: { cancel: () => void; onAbort: () => void }

    override load(context: FragmentLoaderContext, config: LoaderConfiguration, callbacks: LoaderCallbacks<FragmentLoaderContext>) {
      const frag = context.frag
      if (signal.aborted || frag.type !== 'main') return super.load(context, config, callbacks)
      const details = engine()?.levels[frag.level]?.details
      if (!details || details.live || context.part || context.rangeEnd || !wholeFragment(frag)) {
        cancelPending()
        return super.load(context, config, callbacks)
      }
      const key = keyOf(frag.level, frag.sn, context.url)
      let cached: { controller: AbortController; progress: Progress; result: ReturnType<typeof download> } | undefined = pending.get(key)
      if (cached) {
        pending.delete(key)
      } else {
        cancelPending()
        const warmed = warmedSegments.get(context.url)
        if (warmed) {
          warmedSegments.delete(context.url)
          if (warmed.expiresAt > Date.now()) cached = warmed
          else warmed.controller.abort()
        }
      }

      for (const offset of [1, 2]) {
        const next = details.fragments[frag.sn - details.startSN + offset]
        if (!wholeFragment(next) || next.url === context.url) continue
        const nextKey = keyOf(frag.level, next.sn, next.url)
        if (pending.has(nextKey) || pending.size >= 2 || inFlight >= (cached ? 3 : 2)) continue
        const controller = new AbortController()
        const progress: Progress = { start: performance.now(), first: 0, loaded: 0, total: 0 }
        inFlight++
        const result = download(next.url, controller, progress).finally(() => inFlight--)
        pending.set(nextKey, { url: next.url, sn: next.sn, level: frag.level, controller, progress, result })
      }
      if (!cached) return super.load(context, config, callbacks)

      this.context = context
      const { progress } = cached
      const stats = this.stats
      progress.update = () => {
        stats.loading.first = progress.first
        stats.loaded = progress.loaded
        stats.total = progress.total
      }
      stats.loading.start = progress.start
      progress.update()
      const cancel = () => {
        progress.update = undefined
        cached.controller.abort()
      }
      this.waiting = { cancel, onAbort: () => callbacks.onAbort?.(this.stats, context, null) }
      signal.addEventListener('abort', cancel, { once: true })
      void cached.result.then(result => {
        signal.removeEventListener('abort', cancel)
        if (this.waiting?.cancel !== cancel || signal.aborted) return
        this.waiting = undefined
        progress.update = undefined
        if (!result) {
          stats.loading.start = stats.loading.first = stats.loaded = stats.total = 0
          return super.load(context, config, callbacks)
        }
        const { data, url, end } = result
        stats.loaded = stats.total = data.byteLength
        stats.loading.end = end
        callbacks.onSuccess({ url, data, code: 200 }, stats, context, null)
      })
    }

    override abort() {
      const waiting = this.waiting
      if (!waiting) return super.abort()
      waiting.cancel()
      this.waiting = undefined
      this.stats.aborted = true
      waiting.onAbort()
    }

    override destroy() {
      this.waiting?.cancel()
      this.waiting = undefined
      super.destroy()
    }
  }
}
