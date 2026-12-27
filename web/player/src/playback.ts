import { sourceKey, type Detail, type Episode, type Line, type Source, type Work } from '../../common/catalog.ts'
import { rememberEntry } from './router.ts'
import { episodeNumber } from '../../common/episode.ts'
import type { Bookmark, PlaybackOptions, Selection } from './storage.ts'

export type Playback = {
  selection: Selection
  episodes: Episode[]
  options?: PlaybackOptions
  tried?: Set<string>
  resumeAt?: number
}

export function episodeIndex(items: Episode[], bookmark: Bookmark) {
  if (typeof bookmark.episode !== 'string' || !Number.isInteger(bookmark.index) || bookmark.index < 0) return -1
  if (items[bookmark.index]?.name === bookmark.episode) return bookmark.index
  if (!bookmark.episode.trim() || bookmark.unique !== true) return -1
  const first = items.findIndex(item => item.name === bookmark.episode)
  return first === items.findLastIndex(item => item.name === bookmark.episode) ? first : -1
}

export function identifyEpisode(work: Work, source: Source, line: Pick<Line, 'id' | 'episodes'>, index: number): Selection {
  const episode = line.episodes[index].name
  const unique = !!episode.trim() && line.episodes.every((item, i) => i === index || item.name !== episode)
  return { work, source, line: line.id, episode, index, unique }
}

export function fallbackEpisode(label: string, lines: Line[]): { line: Line; index: number; episode: Episode } | undefined {
  if (!label.trim()) return
  const cleanLabel = label.split(' · ')[0]
  const target = episodeNumber(cleanLabel)
  for (const line of lines) {
    const exact = line.episodes.filter(item => item.name === label)
    if (exact.length > 1) continue
    const matched = exact[0] ?? (cleanLabel === '正片' && line.episodes.length === 1 ? line.episodes[0] : undefined)
    const candidates = matched ? [matched] : line.episodes.filter(item =>
      item.name === cleanLabel || (target !== undefined && episodeNumber(item.name) === target))
    if (candidates.length !== 1) continue
    const index = line.episodes.indexOf(candidates[0])
    return { line, index, episode: candidates[0] }
  }
}

const attemptKey = (item: Source, line: string) => JSON.stringify([sourceKey(item), line])

export async function findAlternative(
  current: Playback, work: Work,
  load: (source: Source) => Promise<Detail>, stale: () => boolean,
  orderAlternatives?: (items: Source[]) => Source[],
) {
  const { selection } = current
  const tried = new Set(current.tried).add(attemptKey(selection.source, selection.line))
  const selectedKey = sourceKey(selection.source)
  const others = work.sources.filter(item => sourceKey(item) !== selectedKey)
  const candidates = [selection.source, ...(orderAlternatives ? orderAlternatives(others) : others)]
  for (const candidate of candidates) {
    if (stale()) return
    const loaded = await load(candidate).catch(() => undefined)
    if (stale()) return
    if (!loaded) continue
    const lines = loaded.lines.filter(line => !tried.has(attemptKey(candidate, line.id)))
    const match = fallbackEpisode(selection.episode, lines)
    if (!match) continue
    const target = identifyEpisode(work, loaded.source, match.line, match.index)
    return { loaded, target, episodes: match.line.episodes, tried }
  }
}

export function playbackHistory(changed: () => void) {
  const entries = new Map<string, Playback>()

  function start(id: string, attempt: Playback) {
    rememberEntry(entries, id, attempt)
    changed()
  }

  function select(id: string, index: number, options?: PlaybackOptions) {
    const current = entries.get(id)
    if (!current?.episodes[index]) return
    const { selection, episodes } = current
    const target = identifyEpisode(selection.work, selection.source, { id: selection.line, episodes }, index)
    start(id, { episodes, options, selection: target })
  }

  return {
    start, select,
    get: (id: string) => entries.get(id),
    leave(id: string) {
      const current = entries.get(id)
      if (current) entries.set(id, { selection: current.selection, episodes: current.episodes })
    },
    restart(id: string, current: Playback, position: number, options: PlaybackOptions) {
      if (entries.get(id) !== current) return
      const { selection, episodes } = current
      start(id, { selection, episodes, options, resumeAt: position })
    },
  }
}
