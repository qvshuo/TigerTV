import productDefaults from '../../shared/product-defaults.json' with { type: 'json' }

const integerFields = new Set(['code', 'pagecount', 'vod_id'])

export class HttpStatusError extends Error {
  readonly status: number
  readonly errorKind?: string
  readonly retryable?: boolean

  constructor(status: number, errorKind?: string, retryable?: boolean) {
    super(`HTTP ${status}`)
    this.name = 'HttpStatusError'
    this.status = status
    this.errorKind = errorKind
    this.retryable = retryable
  }
}

export function object(value: unknown): Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : {}
}

export function parseJson(text: string, fields = integerFields): unknown {
  return JSON.parse(text, (key: string, value: unknown, context?: { source?: string }) =>
    typeof value === 'number' && fields.has(key) && context?.source ? context.source : value)
}

export async function readBounded<T>(response: Response, limit: number, consume: (bytes: Uint8Array) => void, result: () => T): Promise<T> {
  if (!response.ok || Number(response.headers.get('Content-Length')) > limit) {
    void response.body?.cancel().catch(() => {})
    if (!response.ok) throw new HttpStatusError(
      response.status,
      response.headers.get('X-TigerTV-Error') ?? undefined,
      response.headers.get('X-TigerTV-Retryable') === '1',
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
      consume(value)
    }
    return result()
  } finally {
    void reader.cancel().catch(() => {})
    reader.releaseLock()
  }
}


export function readBytes(response: Response, limit: number): Promise<Uint8Array<ArrayBuffer>> {
  const chunks: Uint8Array[] = []
  let totalBytes = 0
  return readBounded(response, limit, bytes => {
    chunks.push(bytes)
    totalBytes += bytes.byteLength
  }, () => {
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
