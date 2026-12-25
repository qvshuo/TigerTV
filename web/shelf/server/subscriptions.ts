import type { EpisodeStatus, State, Progress, SubscriptionRow } from '../../common/shelf.ts'
import { workId } from '../../common/catalog.ts'
import { Database } from 'bun:sqlite'
import { existsSync, linkSync, lstatSync, mkdirSync, readdirSync, rmSync } from 'node:fs'
import { hashText } from '../../common/text.ts'
import { fetchCatalogDetail } from './catalog.ts'
import { acquireVideo, verifyExistingVideo } from './media.ts'
import { defaultMediaDir, ensureDirectory, getCacheDir, getMediaRoot, inspectStorage, invalidateLibrary, normalizeMediaDir, reservedFolder, setMediaRoot, validateMediaDir } from './library.ts'

const hour = 3600
const week = 7 * 24 * hour
const subscriptionStatus = (time: number, lastNew: number) => time - lastNew >= week ? 'ended' : 'active'
const now = () => Math.floor(Date.now() / 1000)
const dataDir = '/data'
mkdirSync(dataDir, { recursive: true })

type EpisodeRow = {
  subscription: number
  name: string
  status: 'baseline' | 'pending' | 'saved'
  attempts: number
  last_error: string
}

const db = new Database(`${dataDir}/shelf.db`)
db.exec(`
  PRAGMA busy_timeout=5000;
  PRAGMA journal_mode=WAL;
  PRAGMA foreign_keys=ON;
  CREATE TABLE IF NOT EXISTS library(id INTEGER PRIMARY KEY CHECK(id=1), namespace TEXT NOT NULL);
  INSERT OR IGNORE INTO library VALUES(1, hex(randomblob(16)));
  CREATE TABLE IF NOT EXISTS settings(key TEXT PRIMARY KEY, value TEXT NOT NULL);
  CREATE TABLE IF NOT EXISTS subscriptions(
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    site TEXT NOT NULL,
    vod INTEGER NOT NULL,
    title TEXT NOT NULL,
    year TEXT NOT NULL,
    folder TEXT NOT NULL,
    name TEXT NOT NULL,
    poster TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'active',
    last_new INTEGER NOT NULL,
    checked INTEGER NOT NULL,
    due INTEGER NOT NULL,
    last_error TEXT NOT NULL DEFAULT '',
    UNIQUE(site, vod)
  );
  CREATE TABLE IF NOT EXISTS episodes(
    subscription INTEGER NOT NULL REFERENCES subscriptions(id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    position INTEGER NOT NULL,
    status TEXT NOT NULL,
    retry_at INTEGER NOT NULL DEFAULT 0,
    attempts INTEGER NOT NULL DEFAULT 0,
    last_error TEXT NOT NULL DEFAULT '',
    PRIMARY KEY(subscription, name)
  );
  CREATE INDEX IF NOT EXISTS episode_order ON episodes(subscription, position);
  CREATE INDEX IF NOT EXISTS active_subscriptions ON subscriptions(due, id) WHERE status='active';
  CREATE INDEX IF NOT EXISTS pending_episodes ON episodes(retry_at, subscription, position) WHERE status='pending';
`)

export const { namespace } = db.query<{ namespace: string }, []>('SELECT namespace FROM library').get()!
const savedMediaDir = db.query<{ value: string }, []>("SELECT value FROM settings WHERE key='media_dir'").get()?.value
setMediaRoot((savedMediaDir && normalizeMediaDir(savedMediaDir)) || defaultMediaDir)
const subscriptionFields = 'id, site, vod, title, year, folder, name, poster, status, last_new AS lastNew, checked, due, last_error AS lastError'
const episodeFields = 'subscription, name, status, attempts, last_error'
const listSubscriptions = db.query<SubscriptionRow, []>(
  `SELECT ${subscriptionFields} FROM subscriptions ORDER BY status = 'ended', last_new DESC, id DESC`,
)
const listAllEpisodes = db.query<EpisodeRow, []>(
  `SELECT ${episodeFields} FROM episodes ORDER BY subscription, position`,
)
const listEpisodes = db.query<EpisodeRow, [number]>(
  `SELECT ${episodeFields} FROM episodes WHERE subscription=? ORDER BY position`,
)
const savedEpisodes = db.query<{ name: string }, [number]>(
  "SELECT name FROM episodes WHERE subscription=? AND status='saved'",
)
const getSubscription = db.query<SubscriptionRow, [number]>(
  `SELECT ${subscriptionFields} FROM subscriptions WHERE id=?`,
)

let checking: { id: number; cancel: AbortController } | undefined
let saving: { progress: NonNullable<Progress['saving']>; cancel: AbortController } | undefined

function pathPart(value: string): string {
  const cleaned = value.replace(/\//g, '／').replace(/\\/g, '＼').replace(/[\u0000-\u001f\u007f]/g, ' ').trim()
  if (!cleaned || cleaned === '.' || cleaned === '..') throw new Error('invalid path')
  return cleaned
}

function chooseFolder(title: string, year: string, vod: number, items: SubscriptionRow[]): string {
  const name = pathPart(title)
  const base = reservedFolder(name) ? '_' + name : name
  const occupied = new Set(items.map(item => item.folder))
  if (!occupied.has(base)) return base
  const dated = base + ' (' + year + ')'
  if (/^\d{4}$/.test(year) && !occupied.has(dated)) return dated
  let suffix = vod
  while (occupied.has(base + ' (' + suffix + ')')) suffix++
  return base + ' (' + suffix + ')'
}

function episodePath(folder: string, name: string) {
  return getMediaRoot() + '/' + pathPart(folder) + '/' + pathPart(name) + '.mkv'
}

export function retryDelaySeconds(attempts: number, random = Math.random()): number {
  const steps = [300, 900, 3600, 10800, 21600]
  const base = steps[Math.min(Math.max(0, attempts), steps.length - 1)]
  const factor = 0.85 + Math.min(1, Math.max(0, random)) * 0.3
  return Math.round(base * factor)
}

function filePresent(path: string) {
  try {
    const file = lstatSync(path)
    return file.isFile() && file.size > 0
  } catch (error) {
    const code = (error as NodeJS.ErrnoException).code
    if (code === 'ENOENT' || code === 'EACCES' || code === 'ENOTDIR') return false
    throw error
  }
}

function identity(item: Pick<SubscriptionRow, 'title' | 'year' | 'site' | 'vod'>) {
  return workId({ title: item.title, year: item.year, site: { name: '', gateway: item.site }, id: item.vod })
}

const changes = db.query<{ count: number }, []>('SELECT total_changes() AS count')
const started = Date.now()

export function progress(): Progress {
  return { saving: saving && !saving.cancel.signal.aborted ? { ...saving.progress } : null,
    checking: checking?.id ?? 0, revision: started + ':' + changes.get()!.count }
}

export function subscriptions() {
  return listSubscriptions.all()
}

export async function state(id?: number): Promise<State> {
  const snapshot: State = {
    ...progress(),
    settings: { mediaDir: getMediaRoot(), defaultMediaDir },
    storage: inspectStorage(),
    subscriptions: [],
  }
  const items = id === undefined ? subscriptions() : [getSubscription.get(id)]
  const allRows = id === undefined ? listAllEpisodes.all() : listEpisodes.all(id)
  for (const item of items) {
    if (!item) continue
    snapshot.subscriptions.push({
      ...item, workId: identity(item),
      latest: 0, saved: 0, pending: 0, missing: 0, retries: 0, episodes: [],
    })
  }
  const byId = new Map(snapshot.subscriptions.map(item => [item.id, item]))
  let checked = 0
  for (const row of allRows) {
    const item = byId.get(row.subscription)!
    let status: EpisodeStatus = row.status
    if (row.status === 'saved') {
      if (++checked % 256 === 0) await new Promise<void>(resolve => setImmediate(resolve))
      if (filePresent(episodePath(item.folder, row.name))) item.saved++
      else {
        status = 'missing'
        item.missing++
      }
    } else if (row.status === 'pending') {
      item.pending++
      if (snapshot.saving?.id === item.id && snapshot.saving.episode === row.name) status = 'saving'
      else if (row.attempts > 0) {
        status = 'retry'
        item.retries++
      }
    }
    item.latest++
    item.episodes.push({ name: row.name, status, lastError: row.last_error })
  }
  return snapshot
}

async function checkSubscription(id: number): Promise<void> {
  if (checking) return
  const row = getSubscription.get(id)
  if (!row) return
  const cancel = new AbortController()
  checking = { id, cancel }
  try {
    const info = await fetchCatalogDetail(row.site, row.vod, cancel.signal)
    if (cancel.signal.aborted) return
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
  } catch {
    if (cancel.signal.aborted) return
    const time = now()
    const status = subscriptionStatus(time, row.lastNew)
    db.run(
      `UPDATE subscriptions SET last_error=?, checked=?, due=?, status=? WHERE id=?`,
      ['检查失败', time, time + hour, status, row.id],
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

async function saveNext(): Promise<void> {
  if (saving) return
  const storage = inspectStorage()
  if (!storage.writable || storage.lowSpace) return
  const job = db.query<Pick<SubscriptionRow, 'id' | 'site' | 'vod' | 'folder'> & { episode: string; attempts: number }, [number]>(
    `SELECT s.id, s.site, s.vod, s.folder, e.name AS episode, e.attempts FROM episodes e
     JOIN subscriptions s ON s.id=e.subscription
     WHERE e.status='pending' AND e.retry_at<=?
     ORDER BY e.retry_at, e.subscription, e.position LIMIT 1`,
  ).get(now())
  if (!job) return
  const progress = { id: job.id, episode: job.episode, completed: 0, total: 0 }
  const cancel = new AbortController()
  const { signal } = cancel
  saving = { progress, cancel }
  const cacheFile = `${getCacheDir()}/sub-${job.id}-${hashText(JSON.stringify([job.site, job.vod, job.episode]))}.mkv`
  try {
    const folder = getMediaRoot() + '/' + pathPart(job.folder)
    ensureDirectory(folder)
    const target = episodePath(job.folder, job.episode)
    if (existsSync(target)) {
      if (!filePresent(target)) throw Error('file conflict')
      await verifyExistingVideo(target, signal).catch(() => { throw Error('file conflict') })
    } else {
      if (!existsSync(cacheFile)) {
        const info = await fetchCatalogDetail(job.site, job.vod, signal)
        const candidates = info.episodesByName.get(job.episode)
        if (!candidates?.length) throw new Error('episode missing')
        await acquireVideo(candidates, cacheFile, (completed, total) => {
          progress.completed = completed
          progress.total = total
        }, signal)
      }
      signal.throwIfAborted()
      ensureDirectory(folder)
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
    const message = error instanceof Error && error.message === 'file conflict' ? '同名文件不可用' : '保存失败'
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
  const prefix = 'sub-' + id + '-'
  const dir = getCacheDir()
  try {
    for (const name of readdirSync(dir)) {
      if (name.startsWith(prefix)) rmSync(dir + '/' + name, { recursive: true, force: true })
    }
  } catch {}
}

export function updateSettings(input: { mediaDir?: unknown }): string | undefined {
  if (saving) return '正在保存剧集，请稍后再修改目录'
  if (typeof input.mediaDir !== 'string') return '请输入有效的目录路径'
  const normalized = normalizeMediaDir(input.mediaDir)
  if (!normalized) return '请输入有效的绝对路径'
  const check = validateMediaDir(normalized)
  if (!check.ok) return check.error
  db.run("INSERT OR REPLACE INTO settings(key, value) VALUES('media_dir', ?)", [normalized])
  setMediaRoot(normalized)
  queueMicrotask(() => void saveNext())
}

export type Command = { site?: string; vod?: number; id?: number; episode?: string }

export async function updateSubscription(action: string, input: Command): Promise<string | undefined> {
  if (action !== 'subscribe' && !Number.isSafeInteger(input.id)) return '请选择订阅'
  switch (action) {
    case 'subscribe': {
      if (typeof input.site !== 'string' || !input.site || !Number.isSafeInteger(input.vod)) return '请选择资源'
      const info = await fetchCatalogDetail(input.site, input.vod!).catch(() => null)
      if (!info) return '未获取到选集，请稍后重试'
      const time = now()
      const start = input.episode === undefined ? 0 : info.episodes.indexOf(input.episode)
      if (start < 0) return '选集已变更，请重新选择'
      const key = identity({ ...info, site: input.site, vod: input.vod! })
      const existing = subscriptions()
      if (existing.some(item => (item.site === input.site && item.vod === input.vod) || identity(item) === key)) return '已订阅该剧'
      const folder = chooseFolder(info.title, info.year, input.vod!, existing)
      if (new Set(info.episodes.map(pathPart)).size !== info.episodes.length) return '集名冲突'
      db.transaction(() => {
        const result = db.run(
          `INSERT INTO subscriptions(site, vod, title, year, folder, name, poster, last_new, checked, due)
           VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
          [input.site!, input.vod!, info.title, info.year, folder, info.name, info.poster, time, time, time + hour],
        )
        const id = Number(result.lastInsertRowid)
        const insert = db.query('INSERT INTO episodes(subscription, name, position, status) VALUES(?, ?, ?, ?)')
        info.episodes.forEach((name, position) => insert.run(id, name, position, position < start ? 'baseline' : 'pending'))
      })()
      invalidateLibrary(folder)
      queueMicrotask(() => void saveNext())
      break
    }
    case 'check': {
      if (checking) return '正在检查其他订阅，请稍候'
      await checkSubscription(input.id!)
      break
    }
    case 'restore': {
      const item = getSubscription.get(input.id!)
      if (!item) return '订阅已移除'
      const rows = savedEpisodes.all(item.id)
      db.transaction(() => {
        for (const { name } of rows) {
          if (!filePresent(episodePath(item.folder, name))) {
            db.run("UPDATE episodes SET status='pending', attempts=0, retry_at=0 WHERE subscription=? AND name=?", [item.id, name])
          }
        }
      })()
      void saveNext()
      break
    }
    case 'retry': {
      db.run(
        `UPDATE episodes SET retry_at=0, attempts=0, last_error='' WHERE subscription=? AND status='pending'`,
        [input.id!],
      )
      void saveNext()
      break
    }
    case 'resume': {
      const time = now()
      db.run(
        `UPDATE subscriptions SET status='active', last_new=?, due=?, last_error='' WHERE id=?`,
        [time, time, input.id!],
      )
      if (!checking) void checkSubscription(input.id!)
      break
    }
    case 'remove': {
      const id = input.id!
      db.run('DELETE FROM subscriptions WHERE id=?', [id])
      if (checking?.id === id) checking.cancel.abort()
      if (saving?.progress.id === id) saving.cancel.abort()
      else clearTemporaryFiles(id)
      invalidateLibrary()
      break
    }
    default: return '未知操作'
  }
}

export function tick() {
  void checkDue()
  void saveNext()
}
