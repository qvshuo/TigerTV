import { existsSync, linkSync, lstatSync, readdirSync, rmSync } from 'node:fs'
import type { Progress, SubscriptionRow } from '../../common/shelf.ts'
import { hashText } from '../../common/text.ts'
import { fetchCatalogDetail } from './catalog.ts'
import { db, getSubscription } from './database.ts'
import { invalidateLibrary } from './library.ts'
import { acquireVideo, verifyExistingVideo } from './media.ts'
import { ensureWorkFolder, episodePath, filePresent, getCacheDir, getMediaRoot, inspectStorage, pathPart, readableDirectory, requireSameWork } from './storage.ts'

export const hour = 3600
const week = 7 * 24 * hour
const subscriptionStatus = (time: number, lastNew: number) => time - lastNew >= week ? 'ended' : 'active'
export const now = () => Math.floor(Date.now() / 1000)
let checking: { id: number; cancel: AbortController } | undefined
let saving: { progress: NonNullable<Progress['saving']>; cancel: AbortController } | undefined

function retryDelaySeconds(attempts: number, random = Math.random()): number {
  const steps = [300, 900, 3600, 10800, 21600]
  const base = steps[Math.min(Math.max(0, attempts), steps.length - 1)]
  const factor = 0.85 + Math.min(1, Math.max(0, random)) * 0.3
  return Math.round(base * factor)
}

const changes = db.query<{ count: number }, []>('SELECT total_changes() AS count')
const started = Date.now()

export function progress(): Progress {
  return { saving: saving && !saving.cancel.signal.aborted ? { ...saving.progress } : null,
    checking: checking?.id ?? 0, revision: started + ':' + changes.get()!.count }
}

export async function checkSubscription(id: number): Promise<string | undefined> {
  if (checking) return '正在检查其他订阅，请稍候'
  const row = getSubscription.get(id)
  if (!row) return
  const cancel = new AbortController()
  checking = { id, cancel }
  try {
    const info = await fetchCatalogDetail(row.site, row.vod, cancel.signal)
    if (cancel.signal.aborted) return
    requireSameWork(row, info)
    const time = now()
    db.transaction(() => {
      const existing = db.query<{ name: string; position: number }, [number]>(
        'SELECT name, position FROM episodes WHERE subscription=?',
      ).all(row.id)
      const seen = new Set(existing.map(item => item.name))
      let nextPos = existing.reduce((max, item) => Math.max(max, item.position + 1), 0)
      const added = info.episodes.filter(name => !seen.has(name))
      if (new Set([...seen, ...added].map(pathPart)).size !== seen.size + added.length) throw Error('file conflict')
      const insertEp = db.query(
        `INSERT OR IGNORE INTO episodes(subscription, name, position, status) VALUES(?, ?, ?, 'pending')`,
      )
      for (const name of added) insertEp.run(row.id, name, nextPos++)
      const lastNew = added.length ? time : row.lastNew
      const status = subscriptionStatus(time, lastNew)
      db.run(
        `UPDATE subscriptions SET title=?, year=?, poster=?, last_new=?, checked=?, due=?, status=?, last_error='' WHERE id=?`,
        [info.title, info.year || row.year, info.poster || row.poster, lastNew, time, time + hour, status, row.id],
      )
    })()
    if (info.title !== row.title || info.poster !== row.poster || info.year !== row.year) invalidateLibrary(row.folder)
    void saveNext()
  } catch (error) {
    if (cancel.signal.aborted) return
    const time = now()
    const message = error instanceof Error && error.message === 'work changed' ? '来源作品已变更' : '检查失败'
    db.run(
      `UPDATE subscriptions SET last_error=?, checked=?, due=? WHERE id=?`,
      [message, time, time + hour, row.id],
    )
  } finally {
    checking = undefined
  }
}

async function checkDue(): Promise<void> {
  if (checking) return
  const row = db.query<{ id: number }, [number]>(
    `SELECT id FROM subscriptions WHERE status='active' AND due<=? ORDER BY due, id LIMIT 1`,
  ).get(now())
  if (row) await checkSubscription(row.id)
}

export async function saveNext(): Promise<void> {
  if (saving) return
  const job = db.query<Pick<SubscriptionRow, 'id' | 'site' | 'vod' | 'folder' | 'title' | 'year'> & { episode: string; attempts: number }, [number]>(
    `SELECT s.id, s.site, s.vod, s.title, s.year, s.folder, e.name AS episode, e.attempts FROM episodes e
     JOIN subscriptions s ON s.id=e.subscription
     WHERE e.status='pending' AND e.retry_at<=?
     ORDER BY e.retry_at, e.subscription, e.position LIMIT 1`,
  ).get(now())
  if (!job) return
  const storage = inspectStorage()
  if (!storage.writable || storage.lowSpace) return
  const progress = { id: job.id, episode: job.episode, completed: 0, total: 0 }
  const cancel = new AbortController()
  const { signal } = cancel
  saving = { progress, cancel }
  const cacheFile = `${getCacheDir()}/sub-${job.id}-${hashText(JSON.stringify([job.site, job.vod, job.episode]))}.mkv`
  try {
    ensureWorkFolder(job.folder, job)
    const target = episodePath(job.folder, job.episode)
    if (existsSync(target)) {
      if (!filePresent(target)) throw Error('file conflict')
      await verifyExistingVideo(target, signal).catch(() => { throw Error('file conflict') })
    } else {
      if (!existsSync(cacheFile)) {
        const info = await fetchCatalogDetail(job.site, job.vod, signal)
        requireSameWork(job, info)
        const candidates = info.episodesByName.get(job.episode)
        if (!candidates) throw new Error('episode missing')
        if (!candidates.length) throw new Error('episode conflict')
        await acquireVideo(candidates, cacheFile, (completed, total) => {
          progress.completed = completed
          progress.total = total
        }, signal)
      }
      signal.throwIfAborted()
      ensureWorkFolder(job.folder, job)
      const cached = lstatSync(cacheFile)
      if (!cached.isFile() || !cached.size) throw Error('invalid file')
      linkSync(cacheFile, target)
      rmSync(cacheFile)
    }
    signal.throwIfAborted()
    if (!filePresent(target)) throw Error('file conflict')
    invalidateLibrary(job.folder)
    db.run(
      `UPDATE episodes SET status='saved', retry_at=0, last_error='' WHERE subscription=? AND name=?`,
      [job.id, job.episode],
    )
  } catch (error) {
    if (signal.aborted) return
    const storage = inspectStorage()
    if (!storage.writable || storage.lowSpace) return
    const reason = error instanceof Error ? error.message : ''
    const message = reason === 'file conflict' ? '同名文件不可用'
      : reason === 'work changed' ? '来源作品已变更'
      : reason === 'episode conflict' ? '集名重复，无法确定视频' : '保存失败'
    db.run(
      `UPDATE episodes SET retry_at=?, attempts=attempts+1, last_error=? WHERE subscription=? AND name=?`,
      [now() + retryDelaySeconds(job.attempts), message, job.id, job.episode],
    )
  } finally {
    saving = undefined
    if (signal.aborted) clearTemporaryFiles(job.id)
    queueMicrotask(() => void saveNext())
  }
}

function clearTemporaryFiles(id: number) {
  if (!readableDirectory(getMediaRoot()).ok) return
  const prefix = 'sub-' + id + '-'
  const dir = getCacheDir()
  try {
    for (const name of readdirSync(dir)) {
      if (name.startsWith(prefix)) rmSync(dir + '/' + name, { recursive: true, force: true })
    }
  } catch {}
}

export function cancelSubscription(id: number) {
  if (checking?.id === id) checking.cancel.abort()
  if (saving?.progress.id === id) saving.cancel.abort()
  else clearTemporaryFiles(id)
}

export function isSaving() {
  return saving !== undefined
}

export function tick() {
  void checkDue()
  void saveNext()
}
