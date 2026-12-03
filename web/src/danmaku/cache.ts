import selectionRules from '../../../shared/danmaku-selection.json' with { type: 'json' }
import { LruCache } from '../lib/lru-cache.ts'
import { hashText } from '../lib/text.ts'
import type { DanmakuEpisode, Title, Track } from './client.ts'

const { directoryTtlMs, trackTtlMs, directoryCacheEntries, trackMemoryCacheEntries, diskCacheEntries } = selectionRules
const dbName = 'tigertv-danmaku-v1'
const storeName = 'tracks'

const searchCache = new LruCache<Title[]>(directoryCacheEntries, directoryTtlMs)
const episodesCache = new LruCache<DanmakuEpisode[]>(directoryCacheEntries, directoryTtlMs)
const trackCache = new LruCache<Track>(trackMemoryCacheEntries, trackTtlMs)

export const cachedSearch = (url: string) => searchCache.get(url)
export const putSearch = (url: string, value: Title[]) => { if (value.length) searchCache.set(url, value) }
export const cachedEpisodes = (url: string) => episodesCache.get(url)
export const putEpisodes = (url: string, value: DanmakuEpisode[]) => { if (value.length) episodesCache.set(url, value) }
export const cachedTrack = (url: string) => trackCache.get(url)
export const putTrackMemory = (url: string, value: Track) => { if (value.comments.length) trackCache.set(url, value) }

let dbPromise: Promise<IDBDatabase | undefined> | undefined
function openDb(): Promise<IDBDatabase | undefined> {
  if (typeof indexedDB === 'undefined') return Promise.resolve(undefined)
  return dbPromise ??= new Promise<IDBDatabase | undefined>(resolve => {
    try {
      const request = indexedDB.open(dbName, 1)
      request.onupgradeneeded = () => {
        const db = request.result
        if (!db.objectStoreNames.contains(storeName)) {
          const store = db.createObjectStore(storeName, { keyPath: 'key' })
          store.createIndex('storedAt', 'storedAt')
        }
      }
      request.onsuccess = () => resolve(request.result)
      request.onerror = () => { dbPromise = undefined; resolve(undefined) }
    } catch {
      dbPromise = undefined
      resolve(undefined)
    }
  })
}

async function trackKey(url: string): Promise<string> {
  if (typeof crypto !== 'undefined' && crypto.subtle) {
    const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(url))
    return [...new Uint8Array(digest)].map(b => b.toString(16).padStart(2, '0')).join('')
  }
  return hashText(url)
}

type StoredTrack = { key: string; storedAt: number; track: Track }

export async function readStoredTrack(url: string): Promise<Track | undefined> {
  try {
    const db = await openDb()
    if (!db) return undefined
    const key = await trackKey(url)
    const row = await new Promise<StoredTrack | undefined>(resolve => {
      const tx = db.transaction(storeName, 'readonly')
      const req = tx.objectStore(storeName).get(key)
      req.onsuccess = () => resolve(req.result as StoredTrack | undefined)
      req.onerror = () => resolve(undefined)
    })
    if (!row) return undefined
    if (Date.now() - row.storedAt >= trackTtlMs) {
      const tx = db.transaction(storeName, 'readwrite')
      tx.objectStore(storeName).delete(key)
      return undefined
    }
    trackCache.set(url, row.track)
    return row.track
  } catch {
    return undefined
  }
}

export async function writeStoredTrack(url: string, track: Track): Promise<void> {
  if (!track.comments.length) return
  try {
    const db = await openDb()
    if (!db) return
    const key = await trackKey(url)
    await new Promise<void>(resolve => {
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
    })
  } catch { }
}
