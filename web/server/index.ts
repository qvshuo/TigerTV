import { createHash } from 'node:crypto'
import { readdir, readFile } from 'node:fs/promises'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { gzip } from 'node:zlib'
import { promisify } from 'node:util'
import { configuredMetadata, metadataPrefix } from './metadata.ts'

const gzipAsync = promisify(gzip)
const dist = Bun.env.TIGERTV_WEB_DIR || fileURLToPath(new URL('../dist/', import.meta.url))
const assetTypes = new Map([
  ['.html', 'text/html; charset=utf-8'], ['.js', 'text/javascript; charset=utf-8'],
  ['.css', 'text/css; charset=utf-8'], ['.webmanifest', 'application/manifest+json'], ['.png', 'image/png'],
])
const compressible = new Set(['.html', '.js', '.css', '.webmanifest'])
type StaticAsset = {
  raw: Uint8Array
  gzip?: Uint8Array
  etag: string
  gzipEtag?: string
  headers: Record<string, string>
  gzipHeaders?: Record<string, string>
}
const assets = new Map<string, StaticAsset>()
for (const folder of ['', 'assets/']) {
  for (const entry of await readdir(join(dist, folder), { withFileTypes: true })) {
    const ext = entry.name.slice(entry.name.lastIndexOf('.'))
    const type = assetTypes.get(ext)
    if (!entry.isFile() || !type) continue
    const raw = await readFile(join(dist, folder, entry.name))
    const hash = createHash('sha256').update(raw).digest('base64url').slice(0, 16)
    const etag = `"${hash}"`
    const baseHeaders: Record<string, string> = {
      'Content-Type': type,
      'Cache-Control': folder ? 'public, max-age=31536000, immutable' : 'no-cache',
      'Cross-Origin-Resource-Policy': 'same-origin',
      'ETag': etag,
      'Vary': 'Accept-Encoding',
      'X-Content-Type-Options': 'nosniff',
      'X-Robots-Tag': 'noindex, nofollow',
    }
    let gzipBytes: Uint8Array | undefined
    let gzipEtag: string | undefined
    let gzipHeaders: Record<string, string> | undefined
    if (compressible.has(ext) && raw.byteLength >= 512) {
      gzipBytes = await gzipAsync(raw)
      gzipEtag = `"${hash}-gz"`
      gzipHeaders = { ...baseHeaders, 'ETag': gzipEtag, 'Content-Encoding': 'gzip' }
    }
    assets.set('/' + folder + entry.name, { raw, gzip: gzipBytes, etag, gzipEtag, headers: baseHeaders, gzipHeaders })
  }
}
if (!assets.has('/index.html')) throw new Error('Build Web before starting TigerTV')

function etagMatches(header: string | null, etag: string): boolean {
  if (!header) return false
  return header.split(',').some(part => {
    const token = part.trim()
    return token === '*' || token === etag || token === 'W/' + etag
  })
}

const metadata = await configuredMetadata()
const server = Bun.serve({
  hostname: Bun.env.TIGERTV_BIND || '0.0.0.0',
  port: Number(Bun.env.PORT || 8080),
  idleTimeout: 120,
  maxRequestBodySize: 8192,
  development: false,
  fetch(request) {
    const path = new URL(request.url).pathname
    if (path.startsWith(metadataPrefix)) return metadata(request)
    if (request.method !== 'GET') return Response.json({ error: 'GET required' }, { status: 405, headers: { 'X-Robots-Tag': 'noindex, nofollow' } })
    const asset = assets.get(path === '/' ? '/index.html' : path)
    if (!asset) return Response.json({ error: 'Unknown route' }, { status: 404, headers: { 'X-Robots-Tag': 'noindex, nofollow' } })
    const useGzip = Boolean(asset.gzip && asset.gzipHeaders && request.headers.get('Accept-Encoding')?.toLowerCase().includes('gzip'))
    const activeEtag = useGzip && asset.gzipEtag ? asset.gzipEtag : asset.etag
    const activeHeaders = useGzip && asset.gzipHeaders ? asset.gzipHeaders : asset.headers
    if (etagMatches(request.headers.get('If-None-Match'), activeEtag)) return new Response(null, { status: 304, headers: activeHeaders })
    if (useGzip && asset.gzip) return new Response(asset.gzip as BodyInit, { headers: activeHeaders })
    return new Response(asset.raw as BodyInit, { headers: activeHeaders })
  },
})
console.info(`TigerTV listening on ${server.hostname}:${server.port}`)
