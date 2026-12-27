import productDefaults from '../../shared/product-defaults.json' with { type: 'json' }

const integerFields = new Set(['code', 'pagecount', 'vod_id'])

export class HttpStatusError extends Error {
  readonly status: number
  readonly errorKind?: string
  readonly retryable?: boolean
  readonly retryAfterMs?: number

  constructor(status: number, errorKind?: string, retryable?: boolean, retryAfterMs?: number) {
    super(`HTTP ${status}`)
    this.name = 'HttpStatusError'
    this.status = status
    this.errorKind = errorKind
    this.retryable = retryable
    this.retryAfterMs = retryAfterMs
  }
}

export function object(value: unknown): Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : {}
}

export function parseJson(text: string, fields = integerFields): unknown {
  return JSON.parse(text, (key: string, value: unknown, context?: { source?: string }) =>
    typeof value === 'number' && fields.has(key) && context?.source ? context.source : value)
}

function retryAfterMs(response: Response) {
  const value = response.headers.get('Retry-After')
  if (!value) return
  if (/^\d+$/.test(value)) return Number(value) * 1000
  const time = Date.parse(value)
  if (Number.isFinite(time)) return Math.max(0, time - Date.now())
}

export async function readBounded<T>(response: Response, limit: number, consume: (bytes: Uint8Array) => void | Promise<void>, result: (size: number) => T): Promise<T> {
  if (!response.ok || Number(response.headers.get('Content-Length')) > limit) {
    void response.body?.cancel().catch(() => {})
    if (!response.ok) throw new HttpStatusError(
      response.status,
      response.headers.get('X-TigerTV-Error') ?? undefined,
      response.headers.get('X-TigerTV-Retryable') === '1',
      response.status === 429 ? retryAfterMs(response) : undefined,
    )
    throw new Error('响应过大')
  }
  const reader = response.body?.getReader()
  if (!reader) throw new Error('响应为空')
  let bytes = 0
  try {
    for (;;) {
      const { value, done } = await reader.read()
      if (done) break
      bytes += value.byteLength
      if (bytes > limit) throw new Error('响应过大')
      const pending = consume(value)
      if (pending) await pending
    }
    return result(bytes)
  } finally {
    void reader.cancel().catch(() => {})
    reader.releaseLock()
  }
}

export function readBytes(response: Response, limit: number, progress?: (size: number) => void): Promise<Uint8Array<ArrayBuffer>> {
  const chunks: Uint8Array[] = []
  return readBounded(response, limit, bytes => {
    chunks.push(bytes)
    progress?.(bytes.byteLength)
  }, totalBytes => {
    const first = chunks[0]
    if (chunks.length === 1 && first.buffer instanceof ArrayBuffer && first.buffer.byteLength === totalBytes) {
      return new Uint8Array(first.buffer)
    }
    const joined = new Uint8Array(totalBytes)
    let offset = 0
    for (const chunk of chunks) {
      joined.set(chunk, offset)
      offset += chunk.byteLength
    }
    return joined
  })
}

export function readText(response: Response, limit = productDefaults.maxResponseBytes) {
  const decoder = new TextDecoder()
  let text = ''
  return readBounded(response, limit, bytes => { text += decoder.decode(bytes, { stream: true }) },
    () => text + decoder.decode())
}
