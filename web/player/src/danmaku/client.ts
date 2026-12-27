import { HttpStatusError, object, parseJson, readText } from '../../../common/http.ts'
import { dedupeRequest } from '../../../common/in-flight.ts'
import selectionRules from '../../../../shared/danmaku-selection.json' with { type: 'json' }
import { getResponse } from '../api.ts'
import { scalar } from '../../../common/catalog.ts'
import { cachedEpisodes, cachedSearch, cachedTrack, putEpisodes, putSearch, cacheTrack, readStoredTrack } from './cache.ts'
import { season } from './matching.ts'
import {
  classifyDanmakuError,
  danmakuErrorMessage,
  DanmakuServiceError,
  isTransientDanmakuError,
  type DanmakuErrorKind,
} from '../../../common/danmaku-errors.ts'
export { classifyDanmakuError, danmakuErrorMessage, type DanmakuErrorKind }

export type Title = { id: number; title: string; source: string }
export type DanmakuEpisode = { id: number; title: string; number: string; season?: number; seasonId?: string }
export type Comment = { time: number; mode: number; color: number; text: string }
export type Track = { duration: number; comments: Comment[] }

const counts = new WeakMap<Track, number>()
export function scrollingCount(track: Track) {
  let count = counts.get(track)
  if (count === undefined) {
    count = track.comments.reduce((n, item) => n + Number(item.mode === 1), 0)
    counts.set(track, count)
  }
  return count
}

function rows(input: unknown) { return Array.isArray(input) ? input.map(object) : [] }
function id(value: unknown) { const result = Number(scalar(value)); return Number.isSafeInteger(result) && result > 0 ? result : 0 }

export type DanmakuPhase = 'search' | 'episodes' | 'track'

export const danmakuLoading: Record<DanmakuPhase, string> = selectionRules.loading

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

export class DanmakuClient {
  private base: string
  private signal: AbortSignal
  private retriedLimit = false
  private retryAt = 0

  constructor(base: string, signal: AbortSignal, private onPhase?: (phase: DanmakuPhase) => void, private priority?: RequestPriority) {
    this.base = base.trim().replace(/\/+$/, '')
    this.signal = signal
  }
  private async withRetry<T>(route: string, signal: AbortSignal, fn: () => Promise<T>): Promise<T> {
    for (let attempt = 0; ; attempt++) {
      while (this.retryAt > Date.now()) {
        const remaining = this.retryAt - Date.now()
        if (remaining > selectionRules.searchTimeoutMs) throw new HttpStatusError(429)
        await waitAbortable(remaining, signal)
      }
      try {
        return await fn()
      } catch (error) {
        signal.throwIfAborted()
        console.warn('[danmaku]', `${route}#${attempt + 1}`, classifyDanmakuError(error, signal))
        if (error instanceof HttpStatusError && error.status === 429) {
          const delay = error.retryAfterMs ?? 3000
          this.retryAt = Math.max(this.retryAt, Date.now() + delay)
          if (attempt >= selectionRules.retryAttempts || this.priority === 'low' || this.retriedLimit) throw error
          this.retriedLimit = true
        } else {
          if (attempt >= selectionRules.retryAttempts || !isTransientDanmakuError(error, signal)) throw error
          await waitAbortable(selectionRules.retryDelayMs, signal)
        }
      }
    }
  }

  private async request(url: string, signal: AbortSignal, timeout: number, parse: (text: string) => unknown = parseJson, headers?: HeadersInit) {
    const response = await getResponse(url, signal, timeout, this.priority, headers)
    const age = Number(response.headers.get('Age'))
    const savedAt = Date.now() - (Number.isSafeInteger(age) && age > 0 ? age * 1000 : 0)
    const raw = object(parse(await readText(response)))
    signal.throwIfAborted()
    return { raw, savedAt }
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
    return cachedTrack(url) ?? readStoredTrack(url, this.signal)
  }
  async search(keyword: string, fresh = false) {
    this.onPhase?.('search')
    this.signal.throwIfAborted()
    const url = this.searchUrl(keyword)
    const cached = fresh ? undefined : cachedSearch(url)
    if (cached) return cached
    return dedupeRequest('search:' + url, this.signal, async (shared, isCurrent) => {
      const sameOrigin = typeof location !== 'undefined' && new URL(url, location.href).origin === location.origin
      const headers = fresh && sameOrigin ? { 'Cache-Control': 'no-cache' } : undefined
      const { raw, savedAt } = await this.withRetry('search', shared, () =>
        this.request(url, shared, selectionRules.searchTimeoutMs, parseJson, headers))
      if (raw.success !== true) throw new DanmakuServiceError('弹幕搜索失败')
      const items = rows(raw.animes).map(item => ({ id: id(item.animeId), title: scalar(item.animeTitle), source: scalar(item.source) })).filter(item => item.id)
      if (isCurrent()) putSearch(url, items, savedAt)
      return items
    }, fresh)
  }
  async episodes(titleId: number) {
    this.onPhase?.('episodes')
    this.signal.throwIfAborted()
    const url = this.episodesUrl(titleId)
    const cached = cachedEpisodes(url)
    if (cached) return cached
    return dedupeRequest('episodes:' + url, this.signal, async shared => {
      const { raw, savedAt } = await this.withRetry(`bangumi/${titleId}`, shared, () =>
        this.request(url, shared, selectionRules.episodesTimeoutMs))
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
      putEpisodes(url, items, savedAt)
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
        const stored = await readStoredTrack(url, shared)
        if (stored) return stored
      }
      shared.throwIfAborted()
      const { raw, savedAt } = await this.withRetry(`comment/${episodeId}`, shared, () =>
        this.request(url, shared, timeout, JSON.parse))
      shared.throwIfAborted()
      const comments: Comment[] = []
      let sorted = true
      let lastTime = -1
      for (const item of Array.isArray(raw.comments) ? raw.comments : []) {
        const row = object(item)
        const p = scalar(row.p)
        const first = p.indexOf(',')
        if (first <= 0) continue
        const second = p.indexOf(',', first + 1)
        if (second <= first + 1) continue
        const third = p.indexOf(',', second + 1)
        const modeRaw = p.slice(first + 1, second).trim()
        if (modeRaw !== '1') continue
        const text = scalar(row.m)
        if (!text.trim()) continue
        const colorRaw = p.slice(second + 1, third >= 0 ? third : p.length).trim()
        const time = Number(p.slice(0, first))
        const color = colorRaw ? Number(colorRaw) : NaN
        if (!Number.isFinite(time) || time < 0 || time > 604800 ||
          !Number.isInteger(color) || color < 0 || color > 0xffffff) continue
        if (time < lastTime) sorted = false
        lastTime = time
        comments.push({ time, mode: 1, color, text })
      }
      if (!sorted) comments.sort((a, b) => a.time - b.time)
      const duration = Number(raw.videoDuration)
      const track = { comments, duration: Number.isFinite(duration) && duration > 0 && duration <= 604800 ? duration : 0 }
      counts.set(track, comments.length)
      void cacheTrack(url, track, savedAt)
      return track
    })
  }
}
