import selectionRules from '../../../shared/danmaku-selection.json' with { type: 'json' }
import { LruCache } from '../lib/lru-cache.ts'
import { hashText } from '../lib/text.ts'
import type { DanmakuEpisode, Title, Track } from './client.ts'

const { directoryTtlMs, trackTtlMs, directoryCacheEntries, trackMemoryCacheEntries, diskCacheEntries } = selectionRules
const dbName = 'tigertv-danmaku-v1'
const storeName = 'tracks'
const idbTimeoutMs = 2000

const searchCache = new LruCache<Title[]>(directoryCacheEntries, directoryTtlMs)
const episodesCache = new LruCache<DanmakuEpisode[]>(directoryCacheEntries, directoryTtlMs)
const trackCache = new LruCache<Track>(trackMemoryCacheEntries, trackTtlMs)

export const cachedSearch = (url: string) => searchCache.get(url)
export const putSearch = (url: string, value: Title[]) => { if (value.length) searchCache.set(url, value) }
export const cachedEpisodes = (url: string) => episodesCache.get(url)
export const putEpisodes = (url: string, value: DanmakuEpisode[]) => { if (value.length) episodesCache.set(url, value) }
export const cachedTrack = (url: string) => trackCache.get(url)
export const putTrackMemory = (url: string, value: Track) => { if (value.comments.length) trackCache.set(url, value) }

function withIdbTimeout<T>(promise: Promise<T>, fallback: T, op: string): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined
  return Promise.race([
    promise,
    new Promise<T>(resolve => {
      timer = setTimeout(() => {
        console.warn('[danmaku:cache]', op, 'timeout')
        resolve(fallback)
      }, idbTimeoutMs)
    }),
  ]).finally(() => clearTimeout(timer))
}

let dbPromise: Promise<IDBDatabase | undefined> | undefined
function openDb(): Promise<IDBDatabase | undefined> {
  if (typeof indexedDB === 'undefined') return Promise.resolve(undefined)
  if (dbPromise) return dbPromise
  const opening = new Promise<IDBDatabase | undefined>(resolve => {
    try {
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
        dbPromise = undefined
        resolve(undefined)
      }
      request.onsuccess = () => {
        const db = request.result
        db.onclose = () => { dbPromise = undefined }
        db.onversionchange = () => { db.close(); dbPromise = undefined }
        resolve(db)
      }
      request.onerror = () => {
        console.warn('[danmaku:cache]', 'open', request.error?.name ?? 'error')
        dbPromise = undefined
        resolve(undefined)
      }
    } catch (error) {
      console.warn('[danmaku:cache]', 'open', error instanceof Error ? error.name : 'error')
      dbPromise = undefined
      resolve(undefined)
    }
  })
  dbPromise = withIdbTimeout(opening, undefined, 'open').then(db => {
    if (!db) dbPromise = undefined
    return db
  })
  return dbPromise
}

async function trackKey(url: string): Promise<string> {
  if (typeof crypto !== 'undefined' && crypto.subtle) {
    try {
      const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(url))
      return [...new Uint8Array(digest)].map(b => b.toString(16).padStart(2, '0')).join('')
    } catch { }
  }
  return hashText(url)
}

type StoredTrack = { key: string; storedAt: number; track: Track }

async function touchStoredTrack(db: IDBDatabase, key: string, track: Track) {
  try {
    await new Promise<void>(resolve => {
      const tx = db.transaction(storeName, 'readwrite')
      tx.objectStore(storeName).put({ key, storedAt: Date.now(), track } satisfies StoredTrack)
      tx.oncomplete = () => resolve()
      tx.onerror = () => resolve()
      tx.onabort = () => resolve()
    })
  } catch { }
}

export async function readStoredTrack(url: string): Promise<Track | undefined> {
  try {
    const db = await openDb()
    if (!db) return undefined
    const key = await trackKey(url)
    const row = await withIdbTimeout(new Promise<StoredTrack | undefined>(resolve => {
      const tx = db.transaction(storeName, 'readonly')
      const req = tx.objectStore(storeName).get(key)
      req.onsuccess = () => resolve(req.result as StoredTrack | undefined)
      req.onerror = () => resolve(undefined)
      tx.onabort = () => resolve(undefined)
    }), undefined, 'read')
    if (!row) return undefined
    const age = Date.now() - row.storedAt
    if (age < 0 || age >= trackTtlMs) {
      try {
        const tx = db.transaction(storeName, 'readwrite')
        tx.objectStore(storeName).delete(key)
      } catch { }
      return undefined
    }
    if (age >= 60_000) void touchStoredTrack(db, key, row.track)
    trackCache.set(url, row.track)
    return row.track
  } catch (error) {
    console.warn('[danmaku:cache]', 'read', error instanceof Error ? error.name : 'error')
    return undefined
  }
}

export async function writeStoredTrack(url: string, track: Track): Promise<void> {
  if (!track.comments.length) return
  try {
    const db = await openDb()
    if (!db) return
    const key = await trackKey(url)
    await withIdbTimeout(new Promise<void>(resolve => {
      const tx = db.transaction(storeName, 'readwrite')
      const store = tx.objectStore(storeName)
      store.put({ key, storedAt: Date.now(), track } satisfies StoredTrack)
      const countReq = store.count()
      countReq.onsuccess = () => {
        let excess = countReq.result - diskCacheEntries
        if (excess <= 0) return
        const cursorReq = store.index('storedAt').openCursor()
        cursorReq.onsuccess = () => {
          const cursor = cursorReq.result
          if (!cursor || excess <= 0) return
          cursor.delete()
          excess--
          cursor.continue()
        }
      }
      tx.oncomplete = () => resolve()
      tx.onerror = () => resolve()
      tx.onabort = () => resolve()
    }), undefined, 'write')
  } catch (error) {
    console.warn('[danmaku:cache]', 'write', error instanceof Error ? error.name : 'error')
  }
}
