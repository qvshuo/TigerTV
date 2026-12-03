import { dedupeRequest } from '../../common/in-flight.ts'
import selectionRules from '../../../shared/danmaku-selection.json' with { type: 'json' }
import { getJson, object, scalar } from '../api.ts'
import { cachedEpisodes, cachedSearch, cachedTrack, putEpisodes, putSearch, putTrackMemory, readStoredTrack, writeStoredTrack } from './cache.ts'
import { season } from './matching.ts'

export type Title = { id: number; title: string; source: string }
export type DanmakuEpisode = { id: number; title: string; number: string; season?: number; seasonId?: string }
export type Comment = { time: number; mode: number; color: number; text: string }
export type Track = { duration: number; comments: Comment[] }

function rows(input: unknown) { return Array.isArray(input) ? input.map(object) : [] }
function id(value: unknown) { const result = Number(scalar(value)); return Number.isSafeInteger(result) && result > 0 ? result : 0 }

export type DanmakuPhase = 'search' | 'episodes' | 'track'

export const danmakuLoading: Record<DanmakuPhase, string> = {
  search: '正在匹配弹幕…',
  episodes: '正在匹配弹幕…',
  track: '正在加载弹幕…',
}

export class DanmakuClient {
  private base: string
  private signal: AbortSignal

  constructor(base: string, signal: AbortSignal, private onPhase?: (phase: DanmakuPhase) => void) {
    this.base = base.trim().replace(/\/+$/, '')
    this.signal = signal
  }
  async search(keyword: string, fresh = false) {
    this.onPhase?.('search')
    this.signal.throwIfAborted()
    const url = `${this.base}/api/v2/search/anime?${new URLSearchParams({ keyword })}`
    if (!fresh) {
      const cached = cachedSearch(url)
      if (cached) return cached
    }
    return dedupeRequest('search:' + url, this.signal, async shared => {
      const raw = object(await getJson(url, shared, selectionRules.searchTimeoutMs))
      if (raw.success !== true) throw new Error('弹幕搜索失败')
      const items = rows(raw.animes).map(item => ({ id: id(item.animeId), title: scalar(item.animeTitle), source: scalar(item.source) })).filter(item => item.id)
      putSearch(url, items)
      return items
    })
  }
  async episodes(titleId: number) {
    this.onPhase?.('episodes')
    this.signal.throwIfAborted()
    const url = `${this.base}/api/v2/bangumi/${titleId}`
    const cached = cachedEpisodes(url)
    if (cached) return cached
    return dedupeRequest('episodes:' + url, this.signal, async shared => {
      const raw = object(await getJson(url, shared, selectionRules.episodesTimeoutMs))
      if (raw.success !== true) throw new Error('弹幕选集加载失败')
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
  async track(episodeId: number, timeout = selectionRules.trackTimeoutMs): Promise<Track> {
    this.onPhase?.('track')
    this.signal.throwIfAborted()
    const url = `${this.base}/api/v2/comment/${episodeId}?format=json&duration=true`
    const cached = cachedTrack(url)
    if (cached) return cached
    return dedupeRequest('track:' + url, this.signal, async shared => {
      const stored = await readStoredTrack(url)
      if (stored) return stored
      shared.throwIfAborted()
      const raw = object(await getJson(url, shared, timeout, JSON.parse))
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
