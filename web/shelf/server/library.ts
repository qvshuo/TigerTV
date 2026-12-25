import productDefaults from '../../../shared/product-defaults.json' with { type: 'json' }
import { accessSync, constants, existsSync, lstatSync, mkdirSync, readdirSync, realpathSync, statfsSync } from 'node:fs'
import { lstat, readdir, readFile, stat } from 'node:fs/promises'
import { extname, join } from 'node:path'
import { isLibraryVideo, makeLibraryEntry, parseFolderDetail, type FolderMetadata } from './folders.ts'
import type { Episode } from '../../common/catalog.ts'
import type { StorageStatus } from '../../common/shelf.ts'
import { hashText } from '../../common/text.ts'

type ShelfItem = { id: number; title: string; year: string; category: string; poster: string; alias?: string }

export const defaultMediaDir = '/media'
let mediaRoot = defaultMediaDir
const categories = ['Movies', 'TV Shows'] as const

export function getMediaRoot() {
  return mediaRoot
}

export function getCacheDir() {
  return join(mediaRoot, '.shelf')
}

export function normalizeMediaDir(raw: string): string | undefined {
  const trimmed = raw.trim()
  if (!trimmed) return defaultMediaDir
  if (/[\u0000-\u001f\u007f]/.test(trimmed) || !trimmed.startsWith('/')) return undefined
  const parts = trimmed.split('/').filter(Boolean)
  if (parts.some(part => part === '.' || part === '..')) return undefined
  return '/' + parts.join('/')
}

export function ensureDirectory(path: string) {
  if (!existsSync(path)) mkdirSync(path)
  if (!lstatSync(path).isDirectory() || realpathSync(path) !== path) throw Error('invalid directory')
}

export function validateMediaDir(dir: string): { ok: true } | { ok: false; error: string } {
  try {
    const info = lstatSync(dir)
    if (info.isSymbolicLink() || !info.isDirectory() || realpathSync(dir) !== dir) {
      return { ok: false, error: '不支持符号链接目录' }
    }
  } catch {
    return { ok: false, error: '目录不存在或不是有效目录' }
  }
  try {
    accessSync(dir, constants.W_OK | constants.X_OK)
    const cache = join(dir, '.shelf')
    ensureDirectory(cache)
    accessSync(cache, constants.W_OK | constants.X_OK)
    return { ok: true }
  } catch {
    return { ok: false, error: '目录无写入权限，请检查容器挂载和权限' }
  }
}

export function setMediaRoot(dir: string) {
  mediaRoot = dir
  index = undefined
  expires = 0
  directories.clear()
  details.clear()
  nfoCache.clear()
}

function directorySize(path: string, depth = 0): number {
  if (depth > 2) return 0
  let total = 0
  try {
    for (const entry of readdirSync(path, { withFileTypes: true })) {
      const full = join(path, entry.name)
      try {
        if (entry.isDirectory()) total += directorySize(full, depth + 1)
        else if (entry.isFile()) total += lstatSync(full).size
      } catch {}
    }
  } catch {}
  return total
}

export function inspectStorage(): StorageStatus {
  const path = getMediaRoot()
  const validation = validateMediaDir(path)
  const minFreeBytes = productDefaults.shelfMinFreeBytes
  let totalBytes = 0
  let availableBytes = 0
  let cacheBytes = 0
  try {
    const stats = statfsSync(path)
    totalBytes = Math.max(0, Number(stats.blocks) * Number(stats.bsize))
    availableBytes = Math.max(0, Number(stats.bavail) * Number(stats.bsize))
  } catch {}
  if (validation.ok) cacheBytes = directorySize(getCacheDir())
  return {
    path,
    writable: validation.ok,
    lowSpace: validation.ok && availableBytes < minFreeBytes,
    error: validation.ok ? '' : validation.error,
    totalBytes,
    availableBytes,
    cacheBytes,
    minFreeBytes,
  }
}

export function reservedFolder(name: string) {
  return name.startsWith('.') || categories.some(category => category.toLowerCase() === name.toLowerCase())
}

type Subscription = { title: string; year: string; poster: string; folder: string }

async function listDirectory(path: string) {
  return (await readdir(path, { withFileTypes: true })).filter(file => !file.name.startsWith('.'))
}

type Rows = Awaited<ReturnType<typeof listDirectory>>
const directories = new Map<string, { modified: number; rows: Rows }>()
async function children(path: string): Promise<Rows> {
  try {
    if (realpathSync(path) !== path) return []
    const modified = (await stat(path)).mtimeMs
    const cached = directories.get(path)
    if (cached?.modified === modified) return cached.rows
    const rows = await listDirectory(path)
    directories.set(path, { modified, rows })
    return rows
  } catch (error) {
    if (path === mediaRoot) throw error
    return []
  }
}

const nfoCache = new Map<string, { stamp: string; value: FolderMetadata }>()
async function metadata(path: string): Promise<FolderMetadata | undefined> {
  try {
    const info = await lstat(path)
    if (!info.isFile() || info.size > 1048576) return
    const stamp = [info.ino, info.size, info.mtimeMs, info.ctimeMs].join(':')
    const cached = nfoCache.get(path)
    if (cached?.stamp === stamp) return cached.value
    const xml = await readFile(path, 'utf8')
    if (/<!DOCTYPE/i.test(xml)) return
    const value = (tag: string) => new RegExp('<' + tag + '>([^<]*)</' + tag + '>', 'i').exec(xml)?.[1].trim() ?? ''
    const result = { title: value('title'), original: value('originaltitle'), year: value('year') }
    nfoCache.set(path, { stamp, value: result })
    return result
  } catch { return }
}

async function scan(namespace: string, subscriptions: Subscription[]) {
  const sources = new Map(subscriptions.map(item => [item.folder, item]))
  const items: ShelfItem[] = []
  const folders = new Map<number, ReturnType<typeof makeLibraryEntry>>()
  const visited = new Set<string>()
  const read = (path: string) => {
    visited.add(path)
    return children(path)
  }
  for (const section of [null, ...categories] as const) {
    const parent = section ? join(mediaRoot, section) : mediaRoot
    const category = section ?? 'TV Shows'
    for (const folder of await read(parent)) {
      if (!folder.isDirectory() || (!section && categories.some(name => name === folder.name))) continue
      const dir = join(parent, folder.name)
      const rows = await read(dir)
      const sub = section ? undefined : sources.get(folder.name)
      const nfo = rows.find(file => file.isFile() && file.name.toLowerCase() === (category === 'Movies' ? 'movie.nfo' : 'tvshow.nfo'))
      if (nfo && !sub) visited.add(join(dir, nfo.name))
      const info = sub ? { title: sub.title, year: sub.year, original: '' } : nfo && await metadata(join(dir, nfo.name))
      function collect(path: string, entries: typeof rows, season?: number) {
        if (!entries.some(row => row.isFile() && isLibraryVideo(row.name))) return
        const flat = category === 'TV Shows' && season === undefined
        const entry = makeLibraryEntry(namespace, category, folder.name, path, season, flat, info)
        const { id, title, year } = entry.source
        if (folders.has(id)) throw Error('duplicate media id')
        folders.set(id, entry)
        items.push({ id, title, year, category, poster: sub?.poster ?? '', alias: entry.alias })
      }
      collect(dir, rows)
      if (category === 'Movies') continue
      for (const child of rows) {
        if (!child.isDirectory()) continue
        const match = /^Season\s*(\d+)$/i.exec(child.name)
        const season = match ? Number(match[1]) : /^Specials$/i.test(child.name) ? 0 : undefined
        if (season === undefined) continue
        const path = join(dir, child.name)
        collect(path, await read(path), season)
      }
    }
  }
  for (const path of nfoCache.keys()) if (!visited.has(path)) nfoCache.delete(path)
  for (const path of directories.keys()) if (!visited.has(path)) {
    directories.delete(path)
    details.delete(path)
  }
  return { items, folders }
}

let index: ReturnType<typeof scan> | undefined
let expires = 0
const details = new Map<string, { rows: Rows; episodes: Episode[]; files: Map<string, string> }>()

export function invalidateLibrary(folder?: string) {
  expires = 0
  if (folder) {
    directories.delete(mediaRoot)
    directories.delete(join(mediaRoot, folder))
  }
}

async function loadFolder(entry: ReturnType<typeof makeLibraryEntry>) {
  const rows = await children(entry.folder)
  const cached = details.get(entry.folder)
  if (cached?.rows === rows) return cached
  const files = new Map<string, string>()
  const episodes = parseFolderDetail(entry, rows.filter(row => row.isFile())).lines[0].episodes
  const prefix = '/api/media/' + entry.source.id.toString(16).padStart(8, '0')
  for (const episode of episodes) {
    const file = episode.url
    const url = prefix + hashText(file) + extname(file).toLowerCase()
    if (files.has(url) && files.get(url) !== file) throw Error('duplicate file id')
    files.set(url, file)
    episode.url = url
  }
  const detail = { rows, episodes, files }
  details.set(entry.folder, detail)
  return detail
}

async function serveFile(req: Request, path: string, headers: Headers) {
  if (realpathSync(path) !== path) return new Response(null, { status: 404, headers })
  const info = await stat(path)
  if (!info.isFile() || !info.size) return new Response(null, { status: 404, headers })
  const file = Bun.file(path)
  const size = info.size
  headers.set('Content-Type', path.endsWith('.mkv') ? 'video/x-matroska' : file.type || 'application/octet-stream')
  headers.set('Accept-Ranges', 'bytes')
  let start = 0
  let end = size - 1
  const range = req.headers.get('range')
  if (range) {
    const match = /^bytes=(\d*)-(\d*)$/i.exec(range.trim())
    if (match) {
      start = match[1] ? Number(match[1]) : Math.max(0, size - Number(match[2]))
      if (match[1] && match[2]) end = Math.min(end, Number(match[2]))
    }
    if (!match || (!match[1] && !match[2]) || start > end || start >= size) {
      headers.set('Content-Range', 'bytes */' + size)
      return new Response(null, { status: 416, headers })
    }
    headers.set('Content-Range', `bytes ${start}-${end}/${size}`)
  }
  headers.set('Content-Length', String(end - start + 1))
  const body = req.method === 'HEAD' ? null : file.slice(start, end + 1).stream()
  return new Response(body, { status: range ? 206 : 200, headers })
}

export async function libraryResponse(req: Request, path: string, namespace: string, subscriptions: () => Subscription[]) {
  const origin = req.headers.get('origin')
  if (origin && origin !== new URL(req.url).origin) return new Response(null, { status: 403 })
  const headers = new Headers({ 'Cache-Control': 'private, no-store', 'Cross-Origin-Resource-Policy': 'same-origin' })
  if (req.method !== 'GET' && req.method !== 'HEAD') return new Response(null, { status: 405, headers })
  if (!index || (path === '/api/library' && Date.now() >= expires)) {
    if (!validateMediaDir(mediaRoot).ok) {
      return path === '/api/library' ? Response.json([], { headers }) : new Response(null, { status: 404, headers })
    }
    expires = Date.now() + productDefaults.shelfIndexTtlMs
    const pending: ReturnType<typeof scan> = scan(namespace, subscriptions()).catch(error => {
      if (index === pending) index = undefined
      throw error
    })
    index = pending
  }
  const catalog = await index
  if (path === '/api/library') return Response.json(catalog.items, { headers })
  const media = /^\/api\/media\/([a-f0-9]{8})[a-f0-9]{16}\.[a-z0-9]+$/.exec(path)
  const id = media ? parseInt(media[1], 16) : Number(/^\/api\/library\/(\d+)$/.exec(path)?.[1])
  const folder = catalog.folders.get(id)
  if (!folder) return new Response(null, { status: 404, headers })
  const detail = await loadFolder(folder)
  if (!media) return Response.json(detail.episodes, { headers })
  const file = detail.files.get(path)
  if (file) {
    try {
      return await serveFile(req, file, headers)
    } catch {
      invalidateLibrary()
      return new Response(null, { status: 404, headers })
    }
  }
  return new Response(null, { status: 404, headers })
}
