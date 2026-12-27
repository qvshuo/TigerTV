import productDefaults from '../../../shared/product-defaults.json' with { type: 'json' }
import { type Stats, accessSync, constants, existsSync, lstatSync, mkdirSync, readFileSync, realpathSync, statfsSync, writeFileSync } from 'node:fs'
import { lstat } from 'node:fs/promises'
import { join } from 'node:path'
import { workId } from '../../common/catalog.ts'
import type { StorageStatus, SubscriptionRow } from '../../common/shelf.ts'

export const defaultMediaDir = '/media'
let mediaRoot = defaultMediaDir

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

export function readableDirectory(dir: string): { ok: true } | { ok: false; error: string } {
  try {
    const info = lstatSync(dir)
    if (info.isSymbolicLink() || !info.isDirectory() || realpathSync(dir) !== dir) {
      return { ok: false, error: '不支持符号链接目录' }
    }
  } catch {
    return { ok: false, error: '目录不存在或不是有效目录' }
  }
  try {
    accessSync(dir, constants.R_OK | constants.X_OK)
    return { ok: true }
  } catch {
    return { ok: false, error: '目录不可读' }
  }
}

export function validateMediaDir(dir: string): { ok: true } | { ok: false; error: string } {
  const readable = readableDirectory(dir)
  if (!readable.ok) return readable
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
}

export function inspectStorage(): StorageStatus {
  const path = getMediaRoot()
  const validation = validateMediaDir(path)
  const minFreeBytes = productDefaults.shelfMinFreeBytes
  let totalBytes = 0
  let availableBytes = 0
  try {
    const stats = statfsSync(path)
    totalBytes = Math.max(0, Number(stats.blocks) * Number(stats.bsize))
    availableBytes = Math.max(0, Number(stats.bavail) * Number(stats.bsize))
  } catch {}
  return {
    writable: validation.ok,
    lowSpace: validation.ok && availableBytes < minFreeBytes,
    error: validation.ok ? '' : validation.error,
    totalBytes,
    availableBytes,
    minFreeBytes,
  }
}

export function pathPart(value: string): string {
  const cleaned = value.replace(/\//g, '／').replace(/\\/g, '＼').replace(/[\u0000-\u001f\u007f]/g, ' ').trim()
  if (!cleaned || cleaned === '.' || cleaned === '..') throw new Error('invalid path')
  return cleaned
}

type WorkRef = Pick<SubscriptionRow, 'title' | 'year' | 'site' | 'vod'>

export function identity(item: WorkRef) {
  return workId({ title: item.title, year: item.year, site: { name: '', gateway: item.site }, id: item.vod })
}

export function requireSameWork(work: WorkRef, detail: Pick<WorkRef, 'title' | 'year'>) {
  if (identity({ ...work, title: detail.title, year: detail.year || work.year }) !== identity(work)) {
    throw Error('work changed')
  }
}

const ownerFile = '.shelf'

export function folderOwner(root: string, folder: string): string | null | undefined {
  const dir = join(root, pathPart(folder))
  if (!existsSync(dir)) return
  try {
    if (realpathSync(dir) !== dir) return null
    const file = join(dir, ownerFile)
    if (lstatSync(file).isFile()) return readFileSync(file, 'utf8')
  } catch {}
  return null
}

export function ensureWorkFolder(folder: string, work: WorkRef) {
  const dir = join(mediaRoot, pathPart(folder))
  const key = identity(work)
  if (!existsSync(dir)) {
    mkdirSync(dir)
    writeFileSync(join(dir, ownerFile), key, { flag: 'wx' })
  } else if (folderOwner(mediaRoot, folder) !== key) throw Error('file conflict')
}

export function markExistingFolder(item: SubscriptionRow) {
  const dir = join(mediaRoot, pathPart(item.folder))
  if (folderOwner(mediaRoot, item.folder) !== null || realpathSync(dir) !== dir) return
  writeFileSync(join(dir, ownerFile), identity(item), { flag: 'wx' })
}

export function episodePath(folder: string, name: string) {
  return join(mediaRoot, pathPart(folder), pathPart(name) + '.mkv')
}

export async function readBatch<T, R>(items: T[], limit: number, read: (item: T) => Promise<R>): Promise<R[]> {
  const results: R[] = []
  for (let i = 0; i < items.length; i += limit) {
    results.push(...await Promise.all(items.slice(i, i + limit).map(read)))
  }
  return results
}

function unavailable(error: unknown) {
  const code = (error as NodeJS.ErrnoException).code
  if (code === 'ENOENT' || code === 'EACCES' || code === 'ENOTDIR') return false
  throw error
}

function validFile(file: Stats) {
  return file.isFile() && file.size > 0
}

export function checkFile(path: string) {
  return lstat(path).then(validFile, unavailable)
}

export function filePresent(path: string) {
  try {
    return validFile(lstatSync(path))
  } catch (error) { return unavailable(error) }
}
