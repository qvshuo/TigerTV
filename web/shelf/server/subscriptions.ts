import type { EpisodeStatus, State, Subscription, SubscriptionRow } from '../../common/shelf.ts'
import { fetchCatalogDetail } from './catalog.ts'
import { db, getSubscription, listSubscriptions } from './database.ts'
import { changeMediaRoot, invalidateLibrary, reservedFolder } from './library.ts'
import { cancelSubscription, checkSubscription, hour, isSaving, now, progress, saveNext } from './queue.ts'
import { folderOwner, identity, markExistingFolder, readBatch, checkFile, defaultMediaDir, episodePath, filePresent, getMediaRoot, inspectStorage, normalizeMediaDir, pathPart, validateMediaDir } from './storage.ts'

type EpisodeRow = {
  name: string
  status: 'baseline' | 'pending' | 'saved'
  attempts: number
  last_error: string
}

const savedMediaDir = db.query<{ value: string }, []>("SELECT value FROM settings WHERE key='media_dir'").get()?.value
changeMediaRoot((savedMediaDir && normalizeMediaDir(savedMediaDir)) || defaultMediaDir)
function markSubscribedFolders() {
  const saved = db.query<{ value: string }, []>("SELECT value FROM settings WHERE key='folder_migration'").get()
  if (saved?.value === 'done') return
  const root = getMediaRoot()
  const rows = listSubscriptions.all()
  const pending: { root: string; ids: number[] } = saved
    ? JSON.parse(saved.value)
    : { root, ids: rows.map(row => row.id) }
  if (pending.root !== root) return
  const ids = new Set(pending.ids)
  const failed: number[] = []
  for (const row of rows) {
    if (!ids.has(row.id)) continue
    try {
      markExistingFolder(row)
    } catch {
      failed.push(row.id)
    }
  }
  const value = failed.length ? JSON.stringify({ root, ids: failed }) : 'done'
  db.run("INSERT OR REPLACE INTO settings(key, value) VALUES('folder_migration', ?)", [value])
}

markSubscribedFolders()

const pendingCounts = db.query<{ subscription: number; pending: number; retries: number }, []>(
  `SELECT subscription, count(*) AS pending, sum(attempts > 0) AS retries
   FROM episodes WHERE status='pending' GROUP BY subscription`,
)
const listEpisodes = db.query<EpisodeRow, [number]>(
  'SELECT name, status, attempts, last_error FROM episodes WHERE subscription=? ORDER BY position',
)
const savedEpisodes = db.query<{ name: string }, [number]>(
  "SELECT name FROM episodes WHERE subscription=? AND status='saved'",
)

function chooseFolder(title: string, year: string, key: string, items: SubscriptionRow[]): string {
  const name = pathPart(title)
  const base = reservedFolder(name) ? '_' + name : name
  const occupied = new Set(items.map(item => item.folder))
  const dated = /^\d{4}$/.test(year) ? base + ' (' + year + ')' : base
  let available: string | undefined
  for (const folder of new Set([base, dated])) {
    if (occupied.has(folder)) continue
    const owner = folderOwner(getMediaRoot(), folder)
    if (owner === key) return folder
    if (owner === undefined) available ??= folder
  }
  if (available) return available
  for (let n = 2; ; n++) {
    const folder = dated + ' (' + n + ')'
    if (occupied.has(folder)) continue
    const owner = folderOwner(getMediaRoot(), folder)
    if (owner === undefined || owner === key) return folder
  }
}

const missingFiles = new Map<number, { checked: number; count: number }>()

const reading = new Map<number | undefined, { revision: string; result: Promise<State> }>()

export function state(id?: number, changed?: Command): Promise<State> {
  const current = progress()
  if (changed) return readState(current, id, changed)
  const revision = JSON.stringify(current)
  const pending = reading.get(id)
  if (pending?.revision === revision) return pending.result
  const result = readState(current, id).finally(() => {
    if (reading.get(id)?.result === result) reading.delete(id)
  })
  reading.set(id, { revision, result })
  return result
}

async function readState(current: ReturnType<typeof progress>, id?: number, changed?: Command): Promise<State> {
  const snapshot: State = {
    ...current,
    settings: { mediaDir: getMediaRoot(), defaultMediaDir },
    storage: inspectStorage(),
    subscriptions: [],
  }
  const items = id === undefined ? listSubscriptions.all() : [getSubscription.get(id)]
  const summaries = new Map<number, Subscription>()
  for (const row of items) {
    if (!row) continue
    const item: Subscription = { ...row, workId: identity(row), pending: 0, missing: 0, retries: 0 }
    snapshot.subscriptions.push(item)
    const detail = id === row.id || changed?.id === row.id || (changed?.site === row.site && changed.vod === row.vod)
    if (detail) item.episodes = []
    else {
      summaries.set(item.id, item)
      const cached = missingFiles.get(item.id)
      if (cached && now() - cached.checked < 60) {
        item.missing = cached.count
        continue
      }
    }
    const episodes: (EpisodeRow | { name: string; status?: undefined })[] = detail ? listEpisodes.all(item.id) : savedEpisodes.all(item.id)
    const present = await readBatch(episodes, 64, episode =>
      !episode.status || episode.status === 'saved' ? checkFile(episodePath(item.folder, episode.name)) : Promise.resolve(false))
    if (snapshot.settings.mediaDir !== getMediaRoot()) return state(id, changed)
    for (const [index, episode] of episodes.entries()) {
      let status: EpisodeStatus = episode.status ?? 'saved'
      if (status === 'saved' && !present[index]) {
        status = 'missing'
        item.missing++
      } else if (episode.status === 'pending') {
        item.pending++
        if (current.saving?.id === item.id && current.saving.episode === episode.name) status = 'saving'
        else if (episode.attempts > 0) {
          status = 'retry'
          item.retries++
        }
      }
      if (episode.status) item.episodes?.push({ name: episode.name, status, lastError: episode.last_error })
    }
    missingFiles.set(item.id, { checked: now(), count: item.missing })
  }
  if (summaries.size) {
    for (const row of pendingCounts.iterate()) {
      const item = summaries.get(row.subscription)
      if (!item) continue
      item.pending = row.pending
      item.retries = row.retries
    }
    const saving = snapshot.saving
    const active = saving && summaries.get(saving.id)
    if (active?.retries && saving && db.query(
      "SELECT 1 FROM episodes WHERE subscription=? AND name=? AND status='pending' AND attempts>0",
    ).get(active.id, saving.episode)) active.retries--
  }
  return snapshot
}

export function updateSettings(input: { mediaDir?: unknown }): string | undefined {
  if (isSaving()) return '正在保存剧集，请稍后再修改目录'
  if (typeof input.mediaDir !== 'string') return '请输入有效的目录路径'
  const normalized = normalizeMediaDir(input.mediaDir)
  if (!normalized) return '请输入有效的绝对路径'
  const check = validateMediaDir(normalized)
  if (!check.ok) return check.error
  for (const row of listSubscriptions.all()) {
    const owner = folderOwner(normalized, row.folder)
    if (owner !== undefined && owner !== identity(row)) return '目标目录已有其他作品或无法确认归属：' + row.folder
  }
  db.run("INSERT OR REPLACE INTO settings(key, value) VALUES('media_dir', ?)", [normalized])
  missingFiles.clear()
  changeMediaRoot(normalized)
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
      const existing = listSubscriptions.all()
      if (existing.some(item => (item.site === input.site && item.vod === input.vod) || identity(item) === key)) return '已订阅该剧'
      const folder = chooseFolder(info.title, info.year, key, existing)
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
      return checkSubscription(input.id!)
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
      void checkSubscription(input.id!)
      break
    }
    case 'remove': {
      const id = input.id!
      db.run('DELETE FROM subscriptions WHERE id=?', [id])
      missingFiles.delete(id)
      cancelSubscription(id)
      invalidateLibrary()
      break
    }
    default: return '未知操作'
  }
}
