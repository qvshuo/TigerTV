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

function isRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
}

function isPositiveInt(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value > 0
}

function isValidSite(value: unknown): value is Source['site'] {
  return isRecord(value) && typeof value.name === 'string' &&
    (value.gateway === undefined || typeof value.gateway === 'string') &&
    (value.ambiguousName === undefined || typeof value.ambiguousName === 'boolean')
}

function isValidSource(value: unknown): value is Source {
  return isRecord(value) && isValidSite(value.site) && isPositiveInt(value.id)
}

function isValidBookmark(value: unknown): value is Bookmark {
  return isRecord(value) && typeof value.line === 'string' && typeof value.episode === 'string' &&
    typeof value.index === 'number' && Number.isInteger(value.index) && value.index >= 0
}

function isValidRecent(value: unknown): value is Recent {
  return isRecord(value) && isValidSource(value.source) &&
    typeof value.at === 'number' && Number.isFinite(value.at) &&
    isRecord(value.work) && typeof value.work.id === 'string' && Boolean(value.work.id) &&
    isValidSource(value.work.display) && Array.isArray(value.work.sources) &&
    value.work.sources.every(isValidSource) &&
    (value.progress === undefined || (typeof value.progress === 'number' && Number.isFinite(value.progress))) &&
    isValidBookmark(value)
}

function isValidDanmakuEpisode(value: unknown): value is SavedDanmakuEpisode {
  return isRecord(value) && isPositiveInt(value.title) && isPositiveInt(value.id)
}

function timestampOf(value: unknown): number {
  if (!isRecord(value)) return 0
  if (typeof value.at === 'number' && Number.isFinite(value.at)) return value.at
  if (typeof value.savedAt === 'number' && Number.isFinite(value.savedAt)) return value.savedAt
  return 0
}

function writeBounded(group: string, key: string, value: unknown, limit: number) {
  const keys = groupKeys(group)
  if (write(key, value) && keys.length > limit) {
    const fullKey = prefix + key
    const candidates = keys
      .filter(item => item !== fullKey)
      .map(item => ({ key: item.slice(prefix.length), at: timestampOf(read<unknown>(item.slice(prefix.length), undefined)) }))
      .sort((a, b) => a.at - b.at)
    for (const expired of candidates.slice(0, keys.length - limit)) remove(expired.key)
  }
}

export function getSettings(): Settings {
  const raw = read<unknown>('settings', {})
  if (!isRecord(raw)) return { ...defaults }
  return {
    autoNext: typeof raw.autoNext === 'boolean' ? raw.autoNext : defaults.autoNext,
    rememberSpeed: typeof raw.rememberSpeed === 'boolean' ? raw.rememberSpeed : defaults.rememberSpeed,
    rememberVolume: typeof raw.rememberVolume === 'boolean' ? raw.rememberVolume : defaults.rememberVolume,
    filterAds: typeof raw.filterAds === 'boolean' ? raw.filterAds : defaults.filterAds,
    danmakuServer: typeof raw.danmakuServer === 'string' ? raw.danmakuServer : defaults.danmakuServer,
  }
}

const recentKey = (work: string) => 'recent:' + work

export function getRecent(): Recent[] {
  return groupKeys('recent:')
    .map(key => read<unknown>(key.slice(prefix.length), undefined))
    .filter(isValidRecent)
    .sort((a, b) => b.at - a.at)
}

const resource = (work: string, source: Source) => [work, ...sourceIdentity(source)] as const
const legacyResource = (work: string, source: Source) =>
  source.site.gateway && !source.site.ambiguousName && source.site.name
    ? [work, source.site.name, source.id] as const
    : undefined
const bookmarkKey = (identity: ReturnType<typeof resource>) => 'bookmark:' + JSON.stringify(identity)

export function getBookmark(work: string, source: Source): Bookmark | undefined {
  const primary = read<unknown>(bookmarkKey(resource(work, source)), undefined)
  if (isValidBookmark(primary)) return primary
  const legacy = legacyResource(work, source)
  if (!legacy) return undefined
  const fallback = read<unknown>(bookmarkKey(legacy), undefined)
  return isValidBookmark(fallback) ? fallback : undefined
}

function cleanupWork(workId: string) {
  remove(recentKey(workId))
  remove('speed:' + workId)
  const prefixTag = `[${JSON.stringify(workId)},`
  for (const group of ['bookmark:', 'position:']) {
    for (const fullKey of [...groupKeys(group)]) {
      if (fullKey.startsWith(prefix + group + prefixTag)) remove(fullKey.slice(prefix.length))
    }
  }
}

export function recordStarted(selection: Selection, at = Date.now()) {
  const { source, work, line, episode, index } = selection
  const key = recentKey(work.id)
  const rawPrevious = read<unknown>(key, undefined)
  const previous = isValidRecent(rawPrevious) ? rawPrevious : undefined
  const keys = groupKeys('recent:')
  const bookmark = bookmarkKey(resource(work.id, source))
  writeBounded('bookmark:', bookmark, { line, episode, index, at }, maxPositionEntries)
  const saved = write(key, {
    ...selection,
    at,
    progress: previous && positionKey(previous) === positionKey(selection) ? previous.progress : undefined,
    work: previous ? { ...selection.work, display: previous.work.display } : selection.work,
  })
  if (saved && keys.length > productDefaults.maxWorkRecords) {
    for (const record of getRecent().slice(productDefaults.maxWorkRecords)) cleanupWork(record.work.id)
  }
}

export const episodeIdentity = (s: Selection) => [s.line, s.episode, s.index] as const

export function positionKey(s: Selection) {
  return 'position:' + JSON.stringify([s.work.id, ...sourceIdentity(s.source), ...episodeIdentity(s)])
}

function positionLineGroup(s: Selection) {
  return 'position:' + JSON.stringify([s.work.id, ...sourceIdentity(s.source), s.line]).slice(0, -1) + ','
}

function readPositionValue(raw: unknown): number | undefined {
  const value = typeof raw === 'number' ? raw : isRecord(raw) ? raw.v : undefined
  return typeof value === 'number' && Number.isFinite(value) && value >= 0 ? value : undefined
}

export function getPosition(s: Selection) {
  const primary = readPositionValue(read<unknown>(positionKey(s), undefined))
  if (primary !== undefined) return primary
  const legacy = legacyResource(s.work.id, s.source)
  if (!legacy) return 0
  const legacyKey = 'position:' + JSON.stringify([...legacy, ...episodeIdentity(s)])
  return readPositionValue(read<unknown>(legacyKey, undefined)) ?? 0
}

export function savePosition(s: Selection, position: number, progress?: number) {
  if (!Number.isFinite(position) || position < 0) return
  const key = positionKey(s)
  writeBounded(positionLineGroup(s), key, { v: position, at: Date.now() }, maxPositionEntries)
  const recentRecordKey = recentKey(s.work.id)
  const recent = read<unknown>(recentRecordKey, undefined)
  if (isValidRecent(recent) && positionKey(recent) === key && (progress !== undefined ? recent.progress !== progress : 'progress' in recent)) {
    const updated = { ...recent }
    if (progress === undefined) delete updated.progress
    else updated.progress = progress
    write(recentRecordKey, updated)
  }
}

export function getSpeed(work: string, remember: boolean) {
  if (!remember) return 1
  const raw = read<unknown>('speed:' + work, 1)
  const value = typeof raw === 'number' ? raw : isRecord(raw) ? raw.v : undefined
  return typeof value === 'number' && Number.isFinite(value) && value > 0 && value <= 16 ? value : 1
}

export function saveSpeed(work: string, speed: number, remember: boolean) {
  if (!remember || !Number.isFinite(speed) || speed <= 0) return
  const key = 'speed:' + work
  writeBounded('speed:', key, { v: speed, at: Date.now() }, productDefaults.maxWorkRecords)
}

export function getVolume(remember: boolean) {
  if (!remember) return { volume: 1, muted: false }
  const raw = read<unknown>('volume', undefined)
  if (!isRecord(raw)) return { volume: 1, muted: false }
  const volume = typeof raw.volume === 'number' && Number.isFinite(raw.volume) && raw.volume >= 0 && raw.volume <= 1 ? raw.volume : 1
  const muted = typeof raw.muted === 'boolean' ? raw.muted : false
  return { volume, muted }
}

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
  const raw = read<unknown>(danmakuDisplayKey(resource(selection.work.id, selection.source), selection), undefined)
  if (typeof raw === 'boolean') return raw
  return isRecord(raw) && typeof raw.v === 'boolean' ? raw.v : undefined
}

export function saveDanmakuEnabled(selection: Selection, enabled: boolean) {
  const key = danmakuDisplayKey(resource(selection.work.id, selection.source), selection)
  writeBounded('danmaku-display:', key, { v: enabled, at: Date.now() }, maxDanmakuEntries)
}

export function getDanmakuChoice(selection: Selection, server: string) {
  const identity = resource(selection.work.id, selection.source)
  const title = danmakuTitleKey(server, identity)
  const autoKey = danmakuAutoKey(server, identity, selection)
  const rawTitle = read<unknown>(title, undefined)
  const titleId = isPositiveInt(rawTitle) ? rawTitle : isRecord(rawTitle) && isPositiveInt(rawTitle.v) ? rawTitle.v : undefined
  const rawEpisode = read<unknown>(danmakuEpisodeKey(title, selection), undefined)
  const savedAuto = read<unknown>(autoKey, undefined)
  const validAuto = isValidDanmakuEpisode(savedAuto) ? savedAuto : undefined
  const autoAge = validAuto?.savedAt ? Date.now() - validAuto.savedAt : -1
  const autoEpisode = validAuto && autoAge >= 0 && autoAge < danmakuSelection.trackTtlMs ? validAuto : undefined
  if (savedAuto !== undefined && !autoEpisode) remove(autoKey)
  return {
    title: titleId,
    episode: isValidDanmakuEpisode(rawEpisode) ? rawEpisode : undefined,
    autoEpisode,
  }
}

export function saveDanmakuChoice(selection: Selection, server: string, choice: SavedDanmakuEpisode) {
  const now = Date.now()
  const title = danmakuTitleKey(server, resource(selection.work.id, selection.source))
  writeBounded('danmaku-title:', title, { v: choice.title, at: now }, maxDanmakuEntries)
  const episodeKey = danmakuEpisodeKey(title, selection)
  writeBounded('danmaku-episode:', episodeKey, { ...choice, savedAt: now }, maxDanmakuEntries)
}

export function saveAutoDanmakuChoice(selection: Selection, server: string, choice: SavedDanmakuEpisode) {
  const key = danmakuAutoKey(server, resource(selection.work.id, selection.source), selection)
  writeBounded('danmaku-auto:', key, { ...choice, savedAt: Date.now() }, maxDanmakuEntries)
}
