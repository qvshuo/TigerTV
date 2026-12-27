import { putBounded, requestResult } from '../indexed-db.ts'
import selectionRules from '../../../../shared/danmaku-selection.json' with { type: 'json' }
import { dedupeRequest } from '../../../common/in-flight.ts'
import { LruCache } from '../../../common/lru.ts'
import { hashText } from '../../../common/text.ts'
import type { DanmakuEpisode, Title, Track } from './client.ts'

const { directoryTtlMs, trackTtlMs, directoryCacheEntries, trackMemoryCacheEntries, diskCacheEntries } = selectionRules
const dbName = 'tigertv-danmaku-v1'
const storeName = 'tracks'
const idbTimeoutMs = 2000

const searchCache = new LruCache<Title[]>(directoryCacheEntries, directoryTtlMs)
const episodesCache = new LruCache<DanmakuEpisode[]>(directoryCacheEntries, directoryTtlMs)
const trackCache = new LruCache<Track>(trackMemoryCacheEntries, trackTtlMs)

export const cachedSearch = (url: string) => searchCache.get(url)
export const putSearch = (url: string, value: Title[], savedAt: number) => {
  if (value.length) searchCache.set(url, value, savedAt + directoryTtlMs)
}
export const cachedEpisodes = (url: string) => episodesCache.get(url)
export const putEpisodes = (url: string, value: DanmakuEpisode[], savedAt: number) => {
  if (value.length) episodesCache.set(url, value, savedAt + directoryTtlMs)
}
export const cachedTrack = (url: string) => trackCache.get(url)

function withIdbTimeout<T>(promise: Promise<T>, op: string): Promise<T | undefined> {
  let timer: ReturnType<typeof setTimeout> | undefined
  return Promise.race([
    promise,
    new Promise<undefined>(resolve => {
      timer = setTimeout(() => {
        console.warn('[danmaku:cache]', op, 'timeout')
        resolve(undefined)
      }, idbTimeoutMs)
    }),
  ]).finally(() => clearTimeout(timer))
}

let dbPromise: Promise<IDBDatabase | undefined> | undefined
function openDb(): Promise<IDBDatabase | undefined> {
  if (typeof indexedDB === 'undefined') return Promise.resolve(undefined)
  if (dbPromise) return dbPromise
  const opening = new Promise<IDBDatabase | undefined>((resolve, reject) => {
    const request = indexedDB.open(dbName, 1)
    request.onupgradeneeded = () => {
      const db = request.result
      if (!db.objectStoreNames.contains(storeName)) {
        const store = db.createObjectStore(storeName, { keyPath: 'key' })
        store.createIndex('storedAt', 'storedAt')
      }
    }
    request.onblocked = () => {
      console.warn('[danmaku:cache]', 'open', 'blocked')
      resolve(undefined)
    }
    request.onsuccess = () => {
      const db = request.result
      db.onclose = () => { dbPromise = undefined }
      db.onversionchange = () => { db.close(); dbPromise = undefined }
      resolve(db)
    }
    request.onerror = () => reject(request.error)
  }).catch(error => {
    console.warn('[danmaku:cache]', 'open', error instanceof Error ? error.name : 'error')
    return undefined
  })
  dbPromise = withIdbTimeout(opening, 'open').then(db => {
    if (!db) dbPromise = undefined
    return db
  })
  return dbPromise
}

const trackKey = (url: string) => hashText(url)

type StoredTrack = { key: string; storedAt: number; createdAt?: number; track: Track }

export function readStoredTrack(url: string, signal: AbortSignal) {
  return dedupeRequest('track-disk:' + url, signal, () => readDisk(url))
}

async function readDisk(url: string): Promise<Track | undefined> {
  try {
    const db = await openDb()
    if (!db) return undefined
    const key = trackKey(url)
    const store = db.transaction(storeName).objectStore(storeName)
    const row: StoredTrack | undefined = await withIdbTimeout(requestResult(store.get(key)), 'read')
    const current = trackCache.get(url)
    if (current) return current
    if (!row?.track?.comments?.length) return undefined
    const createdAt = row.createdAt ?? row.storedAt
    const age = Date.now() - createdAt
    if (!(age >= 0 && age < trackTtlMs)) return undefined
    trackCache.set(url, row.track, createdAt + trackTtlMs)
    return row.track
  } catch (error) {
    console.warn('[danmaku:cache]', 'read', error instanceof Error ? error.name : 'error')
    return undefined
  }
}

export async function cacheTrack(url: string, track: Track, savedAt: number): Promise<void> {
  if (!track.comments.length || Date.now() - savedAt >= trackTtlMs) return
  trackCache.set(url, track, savedAt + trackTtlMs)
  try {
    const db = await openDb()
    if (!db) return
    const key = trackKey(url)
    const row: StoredTrack = { key, storedAt: savedAt, track }
    await withIdbTimeout(putBounded(db, storeName, row, 'storedAt', diskCacheEntries), 'write')
  } catch (error) {
    console.warn('[danmaku:cache]', 'write', error instanceof Error ? error.name : 'error')
  }
}
