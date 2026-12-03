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

export function routePath(next: Route) {
  return location.pathname + location.search + (next.page === 'home' ? '' : '#' + next.page)
}

export function historyRoute(raw: unknown): Route | undefined {
  if (!raw || typeof raw !== 'object' || !('id' in raw) || typeof raw.id !== 'string' || !('page' in raw)) return
  switch (raw.page) {
    case 'home':
    case 'settings':
    case 'search':
    case 'detail':
    case 'play':
      return raw as Route
  }
}

export function rememberEntry<T>(map: Map<string, T>, id: string, value: T, limit = 24) {
  map.set(id, value)
  if (map.size > limit) map.delete(map.keys().next().value!)
}
