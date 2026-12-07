import danmakuSelection from '../../shared/danmaku-selection.json' with { type: 'json' }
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
const maxPositionEntries = productDefaults.maxEpisodePositions
const maxDanmakuEntries = productDefaults.maxDanmakuEntries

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
  if (!store) return false
  try {
    for (let i = 0; i < store.length; i++) {
      const key = store.key(i)
      if (key?.startsWith('tigertv:hot:all:')) {
        store.removeItem(key)
        return true
      }
    }
    const key = groupKeys('danmaku-auto:').find(key => key !== prefix + excludeKey)
    if (key) {
      store.removeItem(key)
      removeCached(key.slice(prefix.length))
      return true
    }
  } catch { }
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

function removeCached(key: string) {
  const state = cacheFor(currentStorage())
  state.values.delete(key)
  const fullKey = prefix + key
  for (const [matchPrefix, keys] of state.groups) {
    if (key.startsWith(matchPrefix)) {
      const index = keys.indexOf(fullKey)
      if (index >= 0) keys.splice(index, 1)
    }
  }
}

export function remove(key: string) {
  removeCached(key)
  try { currentStorage()?.removeItem(prefix + key) } catch { }
}

export function write(key: string, value: unknown) {
  const store = currentStorage()
  const state = cacheFor(store)
  const payload = JSON.stringify(value)
  const cachedValue = typeof value === 'boolean' || typeof value === 'string' ||
    (typeof value === 'number' && Number.isFinite(value))
    ? value === 0 ? 0 : value
    : payload === undefined ? undefined : JSON.parse(payload)
  state.values.set(key, cachedValue)
  trackGroupKey(key)
  try {
    store?.setItem(prefix + key, payload)
    return true
  } catch (error) {
    while (error instanceof DOMException && error.name === 'QuotaExceededError' && evictOnQuota(key)) {
      try {
        store?.setItem(prefix + key, payload)
        return true
      } catch (next) { error = next }
    }
  }
  return false
}

function writeBounded(group: string, key: string, value: unknown, limit: number) {
  const keys = groupKeys(group)
  if (write(key, value) && keys.length > limit) {
    for (const expired of keys.slice(0, keys.length - limit)) remove(expired.slice(prefix.length))
  }
}

export const getSettings = (): Settings => ({ ...defaults, ...read('settings', {}) })

const recentKey = (work: string) => 'recent:' + work

export function getRecent(): Recent[] {
  return groupKeys('recent:')
    .map(key => read<Recent | undefined>(key.slice(prefix.length), undefined))
    .filter((record): record is Recent => record !== undefined)
    .sort((a, b) => b.at - a.at)
}

const resource = (work: string, source: Source) => [work, ...sourceIdentity(source)] as const
const bookmarkKey = (identity: ReturnType<typeof resource>) => 'bookmark:' + JSON.stringify(identity)

export function getBookmark(work: string, source: Source) {
  return read<Bookmark | undefined>(bookmarkKey(resource(work, source)), undefined)
}

export function recordStarted(selection: Selection, at = Date.now()) {
  const { source, work, line, episode, index } = selection
  const key = recentKey(work.id)
  const previous = read<Recent | undefined>(key, undefined)
  const keys = groupKeys('recent:')
  const bookmark = bookmarkKey(resource(work.id, source))
  writeBounded('bookmark:', bookmark, { line, episode, index }, maxPositionEntries)
  const saved = write(key, {
    ...selection,
    at,
    progress: previous && positionKey(previous) === positionKey(selection) ? previous.progress : undefined,
    work: previous ? { ...selection.work, display: previous.work.display } : selection.work,
  })
  if (saved && keys.length > productDefaults.maxWorkRecords) {
    for (const record of getRecent().slice(productDefaults.maxWorkRecords)) remove(recentKey(record.work.id))
  }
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
  writeBounded('position:', key, position, maxPositionEntries)
  const recentRecordKey = recentKey(s.work.id)
  const recent = read<Recent | undefined>(recentRecordKey, undefined)
  if (recent && positionKey(recent) === key && (progress !== undefined ? recent.progress !== progress : 'progress' in recent)) {
    write(recentRecordKey, { ...recent, progress })
  }
}

export function getSpeed(work: string, remember: boolean) {
  return remember ? read('speed:' + work, 1) : 1
}

export function saveSpeed(work: string, speed: number, remember: boolean) {
  if (!remember) return
  const key = 'speed:' + work
  writeBounded('speed:', key, speed, productDefaults.maxWorkRecords)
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
const danmakuAutoKey = (server: string, identity: ReturnType<typeof resource>, selection: Selection) =>
  'danmaku-auto:' + JSON.stringify([serverHash(server), ...identity, ...episodeIdentity(selection)])
const danmakuDisplayKey = (identity: ReturnType<typeof resource>, selection: Selection) =>
  'danmaku-display:' + JSON.stringify([...identity, ...episodeIdentity(selection)])

export function getSavedDanmakuEnabled(selection: Selection): boolean | undefined {
  return read<boolean | undefined>(danmakuDisplayKey(resource(selection.work.id, selection.source), selection), undefined)
}

export function saveDanmakuEnabled(selection: Selection, enabled: boolean) {
  const key = danmakuDisplayKey(resource(selection.work.id, selection.source), selection)
  writeBounded('danmaku-display:', key, enabled, maxDanmakuEntries)
}

export function getDanmakuChoice(selection: Selection, server: string) {
  const identity = resource(selection.work.id, selection.source)
  const title = danmakuTitleKey(server, identity)
  const autoKey = danmakuAutoKey(server, identity, selection)
  const savedAuto = read<SavedDanmakuEpisode | undefined>(autoKey, undefined)
  const autoAge = savedAuto?.savedAt ? Date.now() - savedAuto.savedAt : -1
  const autoEpisode = savedAuto && autoAge >= 0 && autoAge < danmakuSelection.trackTtlMs ? savedAuto : undefined
  if (savedAuto && !autoEpisode) remove(autoKey)
  return {
    title: read<number | undefined>(title, undefined),
    episode: read<SavedDanmakuEpisode | undefined>(danmakuEpisodeKey(title, selection), undefined),
    autoEpisode,
  }
}

export function saveDanmakuChoice(selection: Selection, server: string, choice: SavedDanmakuEpisode) {
  const title = danmakuTitleKey(server, resource(selection.work.id, selection.source))
  writeBounded('danmaku-title:', title, choice.title, maxDanmakuEntries)
  const episodeKey = danmakuEpisodeKey(title, selection)
  writeBounded('danmaku-episode:', episodeKey, choice, maxDanmakuEntries)
}

export function saveAutoDanmakuChoice(selection: Selection, server: string, choice: SavedDanmakuEpisode) {
  const key = danmakuAutoKey(server, resource(selection.work.id, selection.source), selection)
  writeBounded('danmaku-auto:', key, { ...choice, savedAt: Date.now() }, maxDanmakuEntries)
}
