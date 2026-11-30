import type { DanmakuEpisode, Title, Track } from './client.ts'

const directoryTtlMs = 1_800_000
const trackTtlMs = 86_400_000
const maxStoredTracks = 30
const dbName = 'tigertv-danmaku-v1'
const storeName = 'tracks'

class LruTtlCache<T> {
  private entries = new Map<string, { value: T; expiresAt: number }>()
  constructor(private limit: number, private ttlMs: number) {}

  get(key: string): T | undefined {
    const entry = this.entries.get(key)
    if (!entry) return undefined
    this.entries.delete(key)
    if (entry.expiresAt <= Date.now()) return undefined
    this.entries.set(key, entry)
    return entry.value
  }

  set(key: string, value: T) {
    this.entries.delete(key)
    this.entries.set(key, { value, expiresAt: Date.now() + this.ttlMs })
    if (this.entries.size > this.limit) this.entries.delete(this.entries.keys().next().value!)
  }
}

const searchCache = new LruTtlCache<Title[]>(30, directoryTtlMs)
const episodesCache = new LruTtlCache<DanmakuEpisode[]>(30, directoryTtlMs)
const trackCache = new LruTtlCache<Track>(12, trackTtlMs)

type InFlightEntry<T> = { promise: Promise<T>; controller: AbortController; waiters: number }
const inFlight = new Map<string, InFlightEntry<unknown>>()

export const cachedSearch = (url: string) => searchCache.get(url)
export const putSearch = (url: string, value: Title[]) => { if (value.length) searchCache.set(url, value) }
export const cachedEpisodes = (url: string) => episodesCache.get(url)
export const putEpisodes = (url: string, value: DanmakuEpisode[]) => { if (value.length) episodesCache.set(url, value) }
export const cachedTrack = (url: string) => trackCache.get(url)
export const putTrackMemory = (url: string, value: Track) => { if (value.comments.length) trackCache.set(url, value) }

export function dedupeRequest<T>(key: string, signal: AbortSignal, start: (shared: AbortSignal) => Promise<T>): Promise<T> {
  if (signal.aborted) return Promise.reject(signal.reason)
  const existing = inFlight.get(key) as InFlightEntry<T> | undefined
  let entry = existing && !existing.controller.signal.aborted ? existing : undefined
  if (!entry) {
    const controller = new AbortController()
    const created: InFlightEntry<T> = {
      controller,
      waiters: 0,
      promise: start(controller.signal).finally(() => {
        if (inFlight.get(key) === created) inFlight.delete(key)
      }),
    }
    inFlight.set(key, created as InFlightEntry<unknown>)
    entry = created
  }
  entry.waiters++
  return new Promise<T>((resolve, reject) => {
    let settled = false
    const release = () => {
      if (settled) return
      settled = true
      entry!.waiters--
      if (entry!.waiters === 0) {
        if (inFlight.get(key) === entry) inFlight.delete(key)
        entry!.controller.abort()
      }
    }
    const onAbort = () => {
      release()
      reject(signal.reason)
    }
    signal.addEventListener('abort', onAbort, { once: true })
    entry!.promise.then(
      value => {
        signal.removeEventListener('abort', onAbort)
        if (!settled) {
          settled = true
          entry!.waiters--
          resolve(value)
        }
      },
      error => {
        signal.removeEventListener('abort', onAbort)
        if (!settled) {
          settled = true
          entry!.waiters--
          reject(error)
        }
      },
    )
  })
}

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
  return url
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
        let excess = countReq.result - maxStoredTracks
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
