import { HttpStatusError, object } from '../../common/http.ts'
import { dedupeRequest } from '../../common/in-flight.ts'
import selectionRules from '../../../shared/danmaku-selection.json' with { type: 'json' }
import { getJson, scalar } from '../api.ts'
import { cachedEpisodes, cachedSearch, cachedTrack, putEpisodes, putSearch, putTrackMemory, readStoredTrack, writeStoredTrack } from './cache.ts'
import { season } from './matching.ts'

export type Title = { id: number; title: string; source: string }
export type DanmakuEpisode = { id: number; title: string; number: string; season?: number; seasonId?: string }
export type Comment = { time: number; mode: number; color: number; text: string }
export type Track = { duration: number; comments: Comment[] }

function rows(input: unknown) { return Array.isArray(input) ? input.map(object) : [] }
function id(value: unknown) { const result = Number(scalar(value)); return Number.isSafeInteger(result) && result > 0 ? result : 0 }

export type DanmakuPhase = 'search' | 'episodes' | 'track'
export type DanmakuErrorKind = keyof typeof selectionRules.errors

export const danmakuLoading: Record<DanmakuPhase, string> = selectionRules.loading

export function danmakuErrorMessage(kind: DanmakuErrorKind): string {
  return selectionRules.errors[kind]
}

class DanmakuServiceError extends Error {
  constructor(message: string) {
    super(message)
    this.name = 'DanmakuServiceError'
  }
}

export function classifyDanmakuError(error: unknown, callerSignal?: AbortSignal): DanmakuErrorKind {
  if (error instanceof HttpStatusError) {
    if (error.errorKind && error.errorKind in selectionRules.errors) {
      return error.errorKind as DanmakuErrorKind
    }
    if (error.status === 401 || error.status === 403 || error.status === 429) return 'restricted'
    if (error.status === 408 || error.status === 504) return 'timeout'
    return 'service'
  }
  if (error instanceof DOMException) {
    if (error.name === 'TimeoutError') return 'timeout'
    if (error.name === 'AbortError' && !callerSignal?.aborted) return 'timeout'
  }
  if (error instanceof SyntaxError || (error instanceof Error && (error.name === 'DanmakuServiceError' || error.message === '响应过大' || error.message === '响应为空'))) {
    return 'service'
  }
  return 'unreachable'
}

export function isTransientDanmakuError(error: unknown, callerSignal?: AbortSignal): boolean {
  if (callerSignal?.aborted) return false
  if (error instanceof HttpStatusError) {
    if (error.retryable) return true
    if (error.errorKind) return error.errorKind === 'timeout' || error.errorKind === 'unreachable'
    return error.status === 408 || error.status >= 500
  }
  if (error instanceof SyntaxError || (error instanceof Error && error.name === 'DanmakuServiceError')) return false
  const kind = classifyDanmakuError(error, callerSignal)
  return kind === 'timeout' || kind === 'unreachable'
}

function waitAbortable(ms: number, signal: AbortSignal): Promise<void> {
  if (ms <= 0) return Promise.resolve()
  return new Promise((resolve, reject) => {
    if (signal.aborted) { reject(signal.reason); return }
    const timer = setTimeout(() => {
      signal.removeEventListener('abort', onAbort)
      resolve()
    }, ms)
    const onAbort = () => {
      clearTimeout(timer)
      reject(signal.reason)
    }
    signal.addEventListener('abort', onAbort, { once: true })
  })
}

async function withRetry<T>(route: string, signal: AbortSignal, fn: () => Promise<T>): Promise<T> {
  const maxRetries = Math.max(0, selectionRules.retryAttempts)
  let attempt = 0
  for (;;) {
    try {
      return await fn()
    } catch (error) {
      if (signal.aborted) throw error
      const kind = classifyDanmakuError(error, signal)
      console.warn('[danmaku]', `${route}#${attempt + 1}`, kind)
      if (attempt >= maxRetries || !isTransientDanmakuError(error, signal)) throw error
      attempt++
      await waitAbortable(selectionRules.retryDelayMs, signal)
    }
  }
}

const searchGenerations = new Map<string, number>()
function nextSearchGeneration(url: string) {
  const next = (searchGenerations.get(url) ?? 0) + 1
  searchGenerations.delete(url)
  searchGenerations.set(url, next)
  if (searchGenerations.size > selectionRules.directoryCacheEntries * 4) {
    searchGenerations.delete(searchGenerations.keys().next().value!)
  }
  return next
}

export class DanmakuClient {
  private base: string
  private signal: AbortSignal

  constructor(base: string, signal: AbortSignal, private onPhase?: (phase: DanmakuPhase) => void) {
    this.base = base.trim().replace(/\/+$/, '')
    this.signal = signal
  }
  private searchUrl(keyword: string) {
    return `${this.base}/api/v2/search/anime?${new URLSearchParams({ keyword })}`
  }
  private episodesUrl(titleId: number) {
    return `${this.base}/api/v2/bangumi/${titleId}`
  }
  private trackUrl(episodeId: number) {
    return `${this.base}/api/v2/comment/${episodeId}?format=json&duration=true`
  }
  cachedSearch(keyword: string) {
    return cachedSearch(this.searchUrl(keyword))
  }
  cachedEpisodes(titleId: number) {
    return cachedEpisodes(this.episodesUrl(titleId))
  }
  async cachedTrack(episodeId: number): Promise<Track | undefined> {
    const url = this.trackUrl(episodeId)
    return cachedTrack(url) ?? await readStoredTrack(url)
  }
  async search(keyword: string, fresh = false) {
    this.onPhase?.('search')
    this.signal.throwIfAborted()
    const url = this.searchUrl(keyword)
    const fetchSearch = async (shared: AbortSignal, generation: number, noCache = false) => {
      const sameOrigin = typeof location !== 'undefined' && new URL(url, location.href).origin === location.origin
      const headers = noCache && sameOrigin ? { 'Cache-Control': 'no-cache' } : undefined
      const raw = object(await withRetry('search', shared, () =>
        getJson(url, shared, selectionRules.searchTimeoutMs, undefined, undefined, headers)))
      if (raw.success !== true) throw new DanmakuServiceError('弹幕搜索失败')
      const items = rows(raw.animes).map(item => ({ id: id(item.animeId), title: scalar(item.animeTitle), source: scalar(item.source) })).filter(item => item.id)
      if ((searchGenerations.get(url) ?? 0) === generation) putSearch(url, items)
      return items
    }
    if (fresh) {
      const generation = nextSearchGeneration(url)
      return fetchSearch(this.signal, generation, true)
    }
    const cached = cachedSearch(url)
    if (cached) return cached
    const generation = searchGenerations.get(url) ?? 0
    return dedupeRequest('search:' + url, this.signal, shared => fetchSearch(shared, generation))
  }
  async episodes(titleId: number) {
    this.onPhase?.('episodes')
    this.signal.throwIfAborted()
    const url = this.episodesUrl(titleId)
    const cached = cachedEpisodes(url)
    if (cached) return cached
    return dedupeRequest('episodes:' + url, this.signal, async shared => {
      const raw = object(await withRetry(`bangumi/${titleId}`, shared, () =>
        getJson(url, shared, selectionRules.episodesTimeoutMs)))
      if (raw.success !== true) throw new DanmakuServiceError('弹幕选集加载失败')
      const bangumi = object(raw.bangumi)
      const seasons = rows(bangumi.seasons)
      const workSeason = season(scalar(bangumi.animeTitle))
      const seasonById = new Map(seasons.map(row => {
        const n = season(scalar(row.name))
        return [scalar(row.id), seasons.length === 1 && n === 1 ? workSeason ?? n : n] as const
      }))
      const items = rows(bangumi.episodes).map(row => {
        const seasonId = scalar(row.seasonId)
        return {
          id: id(row.episodeId), title: scalar(row.episodeTitle), number: scalar(row.episodeNumber), seasonId,
          season: seasonId ? seasonById.get(seasonId) : undefined,
        }
      }).filter(item => item.id)
      putEpisodes(url, items)
      return items
    })
  }
  async track(episodeId: number, timeout = selectionRules.trackTimeoutMs, manual = false, diskChecked = false): Promise<Track> {
    this.onPhase?.('track')
    this.signal.throwIfAborted()
    const url = this.trackUrl(episodeId)
    const cached = cachedTrack(url)
    if (cached) return cached
    const flightKey = (manual ? 'track-manual:' : 'track:') + url
    return dedupeRequest(flightKey, this.signal, async shared => {
      if (!diskChecked) {
        const stored = await readStoredTrack(url)
        if (stored) return stored
      }
      shared.throwIfAborted()
      const raw = object(await withRetry(`comment/${episodeId}`, shared, () =>
        getJson(url, shared, timeout, JSON.parse)))
      shared.throwIfAborted()
      const comments: Comment[] = []
      for (const item of Array.isArray(raw.comments) ? raw.comments : []) {
        const row = object(item)
        const fields = scalar(row.p).split(',', 3)
        if (fields.length !== 3 || fields.some(field => !field.trim())) continue
        const time = Number(fields[0]), mode = Number(fields[1]), color = Number(fields[2])
        const text = scalar(row.m)
        if (Number.isFinite(time) && time >= 0 && time <= 604800 && mode === 1 &&
          Number.isInteger(color) && color >= 0 && color <= 0xffffff && text.trim()) comments.push({ time, mode, color, text })
      }
      comments.sort((a, b) => a.time - b.time)
      const duration = Number(raw.videoDuration)
      const track = { comments, duration: Number.isFinite(duration) && duration > 0 && duration <= 604800 ? duration : 0 }
      if (comments.length) {
        putTrackMemory(url, track)
        void writeStoredTrack(url, track)
      }
      return track
    })
  }
}
