import type { Episode } from './api.ts'
import type { PlaybackOptions, Selection } from './storage.ts'

export type SourceRef = { gateway: string; id: number }
export type HistoryEntry = { id: string; focus?: string }
export type SearchRoute = HistoryEntry & { page: 'search'; query: string }
export type DetailRoute = HistoryEntry & { page: 'detail'; workId: string; source: SourceRef; search?: SearchRoute; line?: string }
export type PlayRoute = HistoryEntry & { page: 'play'; detail: DetailRoute; fromRecent?: boolean }
export type HomeRoute = HistoryEntry & { page: 'home'; category?: string }
export type Route = HomeRoute | (HistoryEntry & { page: 'settings' }) | SearchRoute | DetailRoute | PlayRoute
export type Playback = { selection: Selection; episodes: Episode[]; options?: PlaybackOptions }

let nextRouteId = 0
export const newRouteId = () => Date.now() + ':' + nextRouteId++

export const episodeFocus = (line: string, name: string, index: number) => 'episode-' + JSON.stringify([line, name, index])

export function routePath(next: Route) {
  return location.pathname + location.search + (next.page === 'home' ? '' : '#' + next.page)
}

export function historyRoute(raw: unknown): Route | undefined {
  if (!raw || typeof raw !== 'object' || !('id' in raw) || typeof raw.id !== 'string' || !('page' in raw)) return
  const entry = { id: raw.id, focus: 'focus' in raw && typeof raw.focus === 'string' ? raw.focus : undefined }
  switch (raw.page) {
    case 'home':
      return { ...entry, page: 'home', category: 'category' in raw && typeof raw.category === 'string' ? raw.category : undefined }
    case 'settings':
      return { ...entry, page: 'settings' }
    case 'search':
      if ('query' in raw && typeof raw.query === 'string' && raw.query.trim()) {
        return { ...entry, page: 'search', query: raw.query }
      }
      return
    case 'detail': {
      if (!('workId' in raw) || typeof raw.workId !== 'string' || !('source' in raw)) return
      const { source } = raw
      if (!source || typeof source !== 'object' || !('gateway' in source) || typeof source.gateway !== 'string' ||
          !('id' in source) || typeof source.id !== 'number' || !Number.isInteger(source.id) || source.id <= 0) return
      const parent = 'search' in raw && raw.search && typeof raw.search === 'object' &&
        'page' in raw.search && raw.search.page === 'search' ? historyRoute(raw.search) : undefined
      return { ...entry, page: 'detail', workId: raw.workId, source: { gateway: source.gateway, id: source.id },
        search: parent?.page === 'search' ? parent : undefined,
        line: 'line' in raw && typeof raw.line === 'string' ? raw.line : undefined }
    }
    case 'play': {
      const detail = 'detail' in raw && raw.detail && typeof raw.detail === 'object' &&
        'page' in raw.detail && raw.detail.page === 'detail' ? historyRoute(raw.detail) : undefined
      if (detail?.page === 'detail') {
        return { ...entry, page: 'play', detail, fromRecent: 'fromRecent' in raw && raw.fromRecent === true }
      }
    }
  }
}

export function rememberEntry<T>(map: Map<string, T>, id: string, value: T, limit = 24) {
  map.set(id, value)
  if (map.size > limit) map.delete(map.keys().next().value!)
}
