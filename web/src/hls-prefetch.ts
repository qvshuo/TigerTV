import Hls, { type Fragment, type FragmentLoaderContext, type HlsConfig, type LoaderCallbacks, type LoaderConfiguration } from 'hls.js'
import heuristics from '../../shared/hls-heuristics.json' with { type: 'json' }
import productDefaults from '../../shared/product-defaults.json' with { type: 'json' }

const maxBytes = heuristics.maxSegmentBytes

type Progress = { start: number; first: number; loaded: number; total: number; update?: () => void }

async function download(url: string, controller: AbortController, progress: Progress, onHeaders?: () => void) {
  const timeout = setTimeout(() => controller.abort(), heuristics.segmentPrefetchTimeoutMs)
  try {
    const response = await fetch(url, {
      priority: 'low',
      credentials: 'omit',
      referrerPolicy: 'no-referrer',
      signal: controller.signal,
    })
    const length = Number(response.headers.get('Content-Length')) || 0
    if (response.status !== 200 || !response.body || length > maxBytes) {
      controller.abort()
      return
    }
    onHeaders?.()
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
  return !!frag && typeof frag.sn === 'number' && !frag.byteRange.length && !frag.gap &&
    (!frag.encrypted || frag.decryptdata?.method === 'AES-128') && /^https?:\/\//i.test(frag.url)
}

type SegmentDownload = {
  controller: AbortController
  progress: Progress
  expiresAt: number
  headersReady: boolean
  onHeadersReady?: () => void
  result: ReturnType<typeof download>
}
type WarmedSegment = SegmentDownload & {
  url: string
  detach: () => void
}
let warmedSegment: WarmedSegment | undefined

export function clearWarmedSegment() {
  const existing = warmedSegment
  if (!existing) return
  warmedSegment = undefined
  existing.detach()
  existing.controller.abort()
}

export function warmSegment(url: string, signal: AbortSignal) {
  if (signal.aborted || !/^https?:\/\//i.test(url)) return
  const existing = warmedSegment
  if (existing?.url === url && !existing.controller.signal.aborted && existing.expiresAt > Date.now()) return
  existing?.detach()
  existing?.controller.abort()
  const controller = new AbortController()
  const onAbort = () => {
    controller.abort()
    if (warmedSegment === entry) warmedSegment = undefined
  }
  signal.addEventListener('abort', onAbort, { once: true })
  const detach = () => signal.removeEventListener('abort', onAbort)
  const progress: Progress = { start: performance.now(), first: 0, loaded: 0, total: 0 }
  const entry: WarmedSegment = {
    url, controller, progress, expiresAt: Date.now() + heuristics.warmSegmentTtlMs,
    headersReady: false, detach,
    result: undefined as unknown as ReturnType<typeof download>,
  }
  entry.result = download(url, controller, progress, () => {
    entry.headersReady = true
    entry.onHeadersReady?.()
    entry.onHeadersReady = undefined
  }).then(result => {
    if (!result) {
      detach()
      if (warmedSegment === entry) warmedSegment = undefined
    }
    return result
  })
  warmedSegment = entry
}

export function fragmentLoader(engine: () => Hls | null, media: EventTarget, signal: AbortSignal) {
  const Base = Hls.DefaultConfig.loader as NonNullable<HlsConfig['fLoader']>
  const pending = new Map<string, SegmentDownload>()
  const inFlight = new Set<AbortController>()
  const keyOf = (level: number, sn: number, url: string) => `${level}:${sn}:${url}`
  function cancelPending() {
    for (const { controller } of pending.values()) {
      inFlight.delete(controller)
      controller.abort()
    }
    pending.clear()
  }
  media.addEventListener('seeking', cancelPending, { signal })
  signal.addEventListener('abort', cancelPending, { once: true })

  return class extends Base {
    private waiting?: { cancel: () => void; onAbort: () => void }

    override load(context: FragmentLoaderContext, config: LoaderConfiguration, callbacks: LoaderCallbacks<FragmentLoaderContext>) {
      const frag = context.frag
      if (signal.aborted || frag.type !== 'main' || frag.sn === 'initSegment') return super.load(context, config, callbacks)
      const details = engine()?.levels[frag.level]?.details
      if (!details || details.live || context.part || context.rangeEnd || !wholeFragment(frag)) {
        cancelPending()
        return super.load(context, config, callbacks)
      }
      const key = keyOf(frag.level, frag.sn, context.url)
      const rawQueued = pending.get(key)
      let queued: SegmentDownload | undefined
      if (rawQueued) {
        pending.delete(key)
        if (rawQueued.expiresAt > Date.now() && !rawQueued.controller.signal.aborted) queued = rawQueued
        else rawQueued.controller.abort()
      }
      let cached = queued
      if (!queued) {
        cancelPending()
        const warmed = warmedSegment
        if (warmed?.url === context.url) {
          warmedSegment = undefined
          warmed.detach()
          if (!warmed.controller.signal.aborted && warmed.expiresAt > Date.now()) cached = warmed
          else warmed.controller.abort()
        }
      }

      if (!cached) super.load(context, config, callbacks)
      if (signal.aborted) return
      const pendingBytes = () => {
        let total = 0
        for (const item of pending.values()) total += Math.max(item.progress.loaded, item.progress.total)
        return total
      }
      const lookAhead = productDefaults.hlsPrefetchSegments
      const limit = productDefaults.hlsPrefetchConcurrency - (queued ? 0 : 1)
      for (let offset = 1; offset <= lookAhead; offset++) {
        if (pending.size >= lookAhead || inFlight.size >= limit ||
          pendingBytes() >= heuristics.maxPendingPrefetchBytes) break
        const next = details.fragments[frag.sn - details.startSN + offset]
        if (!wholeFragment(next) || next.url === context.url) continue
        const nextKey = keyOf(frag.level, next.sn, next.url)
        if (pending.has(nextKey)) continue
        const controller = new AbortController()
        const progress: Progress = { start: performance.now(), first: 0, loaded: 0, total: 0 }
        inFlight.add(controller)
        const item: SegmentDownload = {
          controller, progress,
          expiresAt: Date.now() + Math.max(60_000, heuristics.warmSegmentTtlMs),
          headersReady: false,
          result: undefined as unknown as ReturnType<typeof download>,
        }
        item.result = download(next.url, controller, progress, () => {
          item.headersReady = true
          item.onHeadersReady?.()
          item.onHeadersReady = undefined
        }).finally(() => inFlight.delete(controller))
        pending.set(nextKey, item)
      }
      if (!cached) return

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
      let headerTimer: ReturnType<typeof setTimeout> | undefined
      if (!cached.headersReady) {
        headerTimer = setTimeout(() => { cached.controller.abort() }, 4_000)
        cached.onHeadersReady = () => {
          clearTimeout(headerTimer)
          headerTimer = undefined
        }
      }
      const cancel = () => {
        clearTimeout(headerTimer)
        headerTimer = undefined
        cached.onHeadersReady = undefined
        progress.update = undefined
        cached.controller.abort()
      }
      this.waiting = { cancel, onAbort: () => callbacks.onAbort?.(this.stats, context, null) }
      signal.addEventListener('abort', cancel, { once: true })
      void cached.result.then(result => {
        clearTimeout(headerTimer)
        headerTimer = undefined
        cached.onHeadersReady = undefined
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
