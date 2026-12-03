import productDefaults from '../../shared/product-defaults.json' with { type: 'json' }
import { sourceIdentity, type Source, type Work } from './api.ts'
import type { SavedDanmakuEpisode } from './danmaku/selection.ts'
import { hashText } from './lib/text.ts'

export const defaults = {
  autoNext: productDefaults.autoNext,
  rememberSpeed: productDefaults.rememberSpeed,
  rememberVolume: true,
  filterAds: productDefaults.filterAds,
  danmakuServer: '',
}
export type Settings = typeof defaults
export type PlaybackOptions = { volume: number; muted: boolean; danmakuEnabled: boolean }
export type Selection = { work: Work; source: Source; line: string; episode: string; index: number }
export type Bookmark = Pick<Selection, 'line' | 'episode' | 'index'>
export type Recent = Selection & { at: number; progress?: number }

const prefix = 'tigertv:v1:'
const maxPositionEntries = 200
const maxDanmakuEntries = 200

type StorageCache = { values: Map<string, unknown>; groups: Map<string, string[]> }
const caches = new WeakMap<object, StorageCache>()
let fallbackCache: StorageCache | undefined

function currentStorage(): Storage | undefined {
  try { return globalThis.localStorage } catch { return undefined }
}

function cacheFor(store: Storage | undefined): StorageCache {
  if (!store) return fallbackCache ??= { values: new Map(), groups: new Map() }
  let state = caches.get(store)
  if (!state) {
    state = { values: new Map(), groups: new Map() }
    caches.set(store, state)
  }
  return state
}

if (typeof globalThis.addEventListener === 'function') {
  globalThis.addEventListener('storage', (event: StorageEvent) => {
    const state = event.storageArea ? caches.get(event.storageArea) : undefined
    if (!state) return
    if (event.key === null) {
      state.values.clear()
      state.groups.clear()
      return
    }
    if (event.key.startsWith(prefix)) {
      state.values.delete(event.key.slice(prefix.length))
      state.groups.clear()
    }
  })
}

function groupKeys(matchPrefix: string) {
  const store = currentStorage()
  const state = cacheFor(store)
  let keys = state.groups.get(matchPrefix)
  if (keys) return keys
  keys = []
  try {
    const length = typeof store?.length === 'number' ? store.length : 0
    for (let i = 0; i < length; i++) {
      const key = store?.key?.(i)
      if (key?.startsWith(prefix + matchPrefix)) keys.push(key)
    }
  } catch { }
  state.groups.set(matchPrefix, keys)
  return keys
}

function trimKeyGroup(matchPrefix: string, limit: number) {
  const store = currentStorage()
  const state = cacheFor(store)
  const keys = groupKeys(matchPrefix)
  while (keys.length >= limit) {
    const evicted = keys.shift()!
    state.values.delete(evicted.slice(prefix.length))
    try { store?.removeItem?.(evicted) } catch { }
  }
}

function trackGroupKey(key: string) {
  const store = currentStorage()
  const state = cacheFor(store)
  const fullKey = prefix + key
  for (const [matchPrefix, keys] of state.groups) {
    if (key.startsWith(matchPrefix) && !keys.includes(fullKey)) keys.push(fullKey)
  }
}

function evictOnQuota(excludeKey: string) {
  const store = currentStorage()
  if (store) {
    for (let i = 0; i < store.length; i++) {
      const fullKey = store.key(i)
      if (fullKey?.startsWith('tigertv:hot:all:')) {
        try { store.removeItem(fullKey) } catch { }
        return true
      }
    }
  }
  const state = cacheFor(store)
  for (const group of ['position:', 'danmaku-episode:', 'danmaku-display:', 'danmaku-title:', 'bookmark:']) {
    const keys = groupKeys(group)
    for (let i = 0; i < keys.length; i++) {
      const fullKey = keys[i]
      if (fullKey !== prefix + excludeKey) {
        keys.splice(i, 1)
        state.values.delete(fullKey.slice(prefix.length))
        try { store?.removeItem?.(fullKey) } catch { }
        return true
      }
    }
  }
  return false
}

export function read<T>(key: string, fallback: T): T {
  const store = currentStorage()
  const state = cacheFor(store)
  if (state.values.has(key)) return state.values.get(key) as T
  try {
    const raw = store?.getItem(prefix + key)
    if (raw == null) return fallback
    const parsed = JSON.parse(raw)
    if (parsed === null) return fallback
    state.values.set(key, parsed)
    return parsed
  } catch { return fallback }
}

export function write(key: string, value: unknown) {
  const store = currentStorage()
  const state = cacheFor(store)
  const payload = JSON.stringify(value)
  const cachedValue = payload === undefined ? undefined : JSON.parse(payload)
  state.values.set(key, cachedValue)
  trackGroupKey(key)
  try {
    store?.setItem(prefix + key, payload)
  } catch {
    while (evictOnQuota(key)) {
      try {
        store?.setItem(prefix + key, payload)
        break
      } catch { }
    }
  }
}

export const getSettings = (): Settings => ({ ...defaults, ...read('settings', {}) })

const recentRecords = () => read<Record<string, Recent>>('recent', {})

export function getRecent(): Recent[] {
  return Object.values(recentRecords()).sort((a, b) => b.at - a.at)
}

const resource = (work: string, source: Source) => [work, ...sourceIdentity(source)] as const
const bookmarkKey = (identity: ReturnType<typeof resource>) => 'bookmark:' + JSON.stringify(identity)

export function getBookmark(work: string, source: Source) {
  return read<Bookmark | undefined>(bookmarkKey(resource(work, source)), undefined)
}

export function recordStarted(selection: Selection, at = Date.now()) {
  const { source, work, line, episode, index } = selection
  const records = recentRecords()
  const previous = records[work.id]
  write(bookmarkKey(resource(work.id, source)), { line, episode, index })
  records[work.id] = {
    ...selection,
    at,
    progress: previous && positionKey(previous) === positionKey(selection) ? previous.progress : undefined,
    work: previous ? { ...selection.work, display: previous.work.display } : selection.work,
  }
  const ids = Object.keys(records)
  if (ids.length > 100) {
    ids.sort((a, b) => records[b].at - records[a].at)
    for (let i = 100; i < ids.length; i++) delete records[ids[i]]
  }
  write('recent', records)
}

export const episodeIdentity = (s: Selection) => [s.line, s.episode, s.index] as const

export function positionKey(s: Selection) {
  return 'position:' + JSON.stringify([s.work.id, ...sourceIdentity(s.source), ...episodeIdentity(s)])
}

export function getPosition(s: Selection) {
  return read<number>(positionKey(s), 0)
}

export function savePosition(s: Selection, position: number, progress?: number) {
  if (!Number.isFinite(position) || position < 0) return
  const key = positionKey(s)
  if (read<number | undefined>(key, undefined) === undefined) trimKeyGroup('position:', maxPositionEntries)
  write(key, position)
  const records = recentRecords()
  const recent = records[s.work.id]
  if (recent && positionKey(recent) === key && (progress !== undefined ? recent.progress !== progress : 'progress' in recent)) {
    write('recent', { ...records, [s.work.id]: { ...recent, progress } })
  }
}

export function getSpeed(work: string, remember: boolean) {
  return remember ? read('speed:' + work, 1) : 1
}

export function saveSpeed(work: string, speed: number, remember: boolean) {
  if (remember) write('speed:' + work, speed)
}

export const getVolume = (remember: boolean) => remember
  ? read('volume', { volume: 1, muted: false }) : { volume: 1, muted: false }

export function saveVolume(volume: number, muted: boolean, remember: boolean) {
  if (remember) write('volume', { volume, muted })
}

const serverHash = (server: string) => hashText(server.trim().replace(/\/+$/, ''))
const danmakuTitleKey = (server: string, identity: ReturnType<typeof resource>) =>
  'danmaku-title:' + serverHash(server) + ':' + JSON.stringify(identity)
const danmakuEpisodeKey = (title: string, selection: Selection) =>
  'danmaku-episode:' + JSON.stringify([title, ...episodeIdentity(selection)])
const danmakuDisplayKey = (identity: ReturnType<typeof resource>, selection: Selection) =>
  'danmaku-display:' + JSON.stringify([...identity, ...episodeIdentity(selection)])

export function getSavedDanmakuEnabled(selection: Selection): boolean | undefined {
  return read<boolean | undefined>(danmakuDisplayKey(resource(selection.work.id, selection.source), selection), undefined)
}

export function saveDanmakuEnabled(selection: Selection, enabled: boolean) {
  const key = danmakuDisplayKey(resource(selection.work.id, selection.source), selection)
  if (read<boolean | undefined>(key, undefined) === undefined) trimKeyGroup('danmaku-display:', maxDanmakuEntries)
  write(key, enabled)
}

export function getDanmakuChoice(selection: Selection, server: string) {
  const title = danmakuTitleKey(server, resource(selection.work.id, selection.source))
  return {
    title: read<number | undefined>(title, undefined),
    episode: read<SavedDanmakuEpisode | undefined>(danmakuEpisodeKey(title, selection), undefined),
  }
}

export function saveDanmakuChoice(selection: Selection, server: string, choice: SavedDanmakuEpisode) {
  const title = danmakuTitleKey(server, resource(selection.work.id, selection.source))
  if (read<number | undefined>(title, undefined) === undefined) trimKeyGroup('danmaku-title:', maxDanmakuEntries)
  write(title, choice.title)
  const episodeKey = danmakuEpisodeKey(title, selection)
  if (read<SavedDanmakuEpisode | undefined>(episodeKey, undefined) === undefined) trimKeyGroup('danmaku-episode:', maxDanmakuEntries)
  write(episodeKey, choice)
}
