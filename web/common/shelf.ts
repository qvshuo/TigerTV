export type Source = { site: string; vod: number; name: string; remarks: string }
export type Work = { id: string; title: string; year: string; poster: string; sources: Source[] }
export type EpisodeStatus = 'baseline' | 'pending' | 'saving' | 'retry' | 'saved' | 'missing'
export type Episode = { name: string; status: EpisodeStatus; lastError: string }
export type SubscriptionRow = {
  id: number
  site: string
  vod: number
  title: string
  year: string
  folder: string
  name: string
  poster: string
  status: 'active' | 'ended'
  lastNew: number
  checked: number
  due: number
  lastError: string
}
export type Subscription = SubscriptionRow & {
  workId: string
  latest: number
  saved: number
  pending: number
  missing: number
  retries: number
  episodes: Episode[]
}
export type Progress = {
  revision: string
  checking: number
  saving: { id: number; episode: string; completed: number; total: number } | null
}
export type ShelfSettings = {
  mediaDir: string
  defaultMediaDir: string
}
export type StorageStatus = {
  path: string
  writable: boolean
  lowSpace: boolean
  error: string
  totalBytes: number
  availableBytes: number
  cacheBytes: number
  minFreeBytes: number
}
export type State = Progress & {
  settings: ShelfSettings
  storage: StorageStatus
  subscriptions: Subscription[]
}
