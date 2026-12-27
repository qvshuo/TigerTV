import selectionRules from '../../../../shared/danmaku-selection.json' with { type: 'json' }
import { classifyDanmakuError, scrollingCount, type DanmakuClient, type DanmakuEpisode, type DanmakuErrorKind, type Title, type Track } from './client.ts'
import { danmakuSearchKeyword, matchingEpisode, season, titleCandidates } from './matching.ts'

export type DanmakuMatch = { title: Title; episode: DanmakuEpisode; episodes: DanmakuEpisode[]; episodesIncomplete?: boolean }
export type SavedDanmakuEpisode = { title: number; id: number; titleItem?: Title; episodeItem?: DanmakuEpisode; savedAt?: number }

const { platformPriority, durationDivisor, minimumToleranceMs, maximumToleranceMs, minimumCountRatio } = selectionRules
const priority = (source: string) => {
  const index = platformPriority.findIndex(group => group.includes(source.toLowerCase()))
  return index < 0 ? platformPriority.length : index
}
const errorSeverity = (kind: DanmakuErrorKind) => {
  switch (kind) {
    case 'restricted': return 4
    case 'timeout': return 3
    case 'unreachable': return 2
    case 'service': return 1
    case 'notFound': return 0
  }
}

function compatible(a: number, b: number) {
  const left = Math.round(a * 1000)
  const right = Math.round(b * 1000)
  const tolerance = Math.min(maximumToleranceMs,
    Math.max(minimumToleranceMs, Math.floor(Math.min(left, right) / durationDivisor)))
  return left > 0 && right > 0 && Math.abs(left - right) <= tolerance
}

export function shouldUpgrade(current: Track, next: Track) {
  const count = scrollingCount(current)
  return count > 0 && compatible(current.duration, next.duration) && scrollingCount(next) >= count * minimumCountRatio
}

export function shouldReplace(current: Track | undefined, currentPriority: number, incoming: Track, incomingPriority: number, duration = 0) {
  if (!current) return true
  if (duration > 0) {
    const aligned = compatible(current.duration, duration)
    const incomingAligned = compatible(incoming.duration, duration)
    if (aligned !== incomingAligned) return incomingAligned
  }
  if (shouldUpgrade(current, incoming)) return true
  return incomingPriority < currentPriority && !shouldUpgrade(incoming, current)
}

export async function autoMatch(
  client: DanmakuClient,
  query: string,
  year: string,
  episodeName: string,
  memory: { title?: number; episode?: SavedDanmakuEpisode; autoEpisode?: SavedDanmakuEpisode },
  publish: (track: Track, match: DanmakuMatch) => void,
  signal: AbortSignal,
  onTitles?: (titles: Title[]) => void,
  onAutoMatch?: (choice: SavedDanmakuEpisode) => void,
  playbackDuration?: () => number,
) {
  let budget = selectionRules.requestBudget
  let loadError: unknown
  let blocked = false
  function failed(error: unknown) {
    if (signal.aborted) return
    const kind = classifyDanmakuError(error, signal)
    if (loadError === undefined || errorSeverity(kind) > errorSeverity(classifyDanmakuError(loadError, signal))) {
      loadError = error
    }
    blocked ||= kind === 'restricted'
  }
  const expectedSeason = season(query) ?? season(episodeName)
  async function resolveEpisode(title: Title): Promise<DanmakuMatch | undefined> {
    try {
      const cached = client.cachedEpisodes(title.id)
      const episodes = cached ?? (() => {
        if (!budget || blocked) return undefined
        budget--
        return client.episodes(title.id)
      })()
      if (!episodes) return undefined
      const resolved = await episodes
      const episode = matchingEpisode(resolved, episodeName, expectedSeason)
      if (episode) return { title, episode, episodes: resolved }
    } catch (error) {
      failed(error)
    }
  }
  async function loadTrack(episodeId: number, finishProbe = false) {
    try {
      const cached = await client.cachedTrack(episodeId)
      if (cached && scrollingCount(cached)) return cached
      if (!budget || (blocked && !finishProbe)) return undefined
      budget--
      const track = await client.track(episodeId, undefined, false, true)
      if (scrollingCount(track)) return track
    } catch (error) {
      failed(error)
    }
  }
  async function publishSaved(saved: SavedDanmakuEpisode) {
    const track = await loadTrack(saved.id)
    if (!track) return false
    const titleItem = saved.titleItem ?? { id: saved.title, title: query, source: '' }
    const episodeItem = saved.episodeItem ?? { id: saved.id, title: episodeName, number: '' }
    const cachedEps = client.cachedEpisodes(titleItem.id)
    const episodes = cachedEps?.length ? cachedEps : [episodeItem]
    publish(track, { title: titleItem, episode: episodeItem, episodes, episodesIncomplete: !cachedEps?.length })
    return true
  }
  if (memory.episode && await publishSaved(memory.episode)) return
  if (memory.autoEpisode && !blocked &&
    memory.autoEpisode.id !== memory.episode?.id &&
    (memory.title === undefined || memory.autoEpisode.title === memory.title) &&
    await publishSaved(memory.autoEpisode)) return
  if (memory.title && !blocked) {
    const match = await resolveEpisode({ id: memory.title, title: query, source: '' })
    const track = match && await loadTrack(match.episode.id)
    if (match && track) {
      onAutoMatch?.({ title: match.title.id, id: match.episode.id, titleItem: match.title, episodeItem: match.episode })
      publish(track, match)
      return
    }
  }
  const seen = new Set(memory.title ? [memory.title] : [])
  const normalized = danmakuSearchKeyword(query)
  for (const keyword of new Set([query, normalized].filter(Boolean))) {
    signal.throwIfAborted()
    if (blocked) break
    let titles: Title[]
    const cachedTitles = client.cachedSearch(keyword)
    if (cachedTitles) {
      if (!blocked) loadError = undefined
      titles = cachedTitles
    } else {
      if (!budget || blocked) break
      budget--
      try {
        titles = await client.search(keyword)
        if (!blocked) loadError = undefined
      } catch (error) {
        failed(error)
        titles = []
      }
    }
    if (!signal.aborted) onTitles?.(titles)
    const candidates = titleCandidates(query, titles.filter(item => {
      if (seen.has(item.id)) return false
      seen.add(item.id)
      return true
    }), year, expectedSeason).sort((a, b) => a.rank - b.rank || priority(a.item.source) - priority(b.item.source))
    let best: Track | undefined
    let bestPriority = Number.POSITIVE_INFINITY
    let index = 0
    async function probe() {
      while (index < candidates.length && budget && !blocked) {
        signal.throwIfAborted()
        const { item } = candidates[index++]
        const match = await resolveEpisode(item)
        if (!match) continue
        signal.throwIfAborted()
        const track = await loadTrack(match.episode.id, !best)
        signal.throwIfAborted()
        const candidatePriority = priority(item.source)
        if (track && shouldReplace(best, bestPriority, track, candidatePriority, playbackDuration?.())) {
          best = track
          bestPriority = candidatePriority
          onAutoMatch?.({ title: item.id, id: match.episode.id, titleItem: item, episodeItem: match.episode })
          publish(track, match)
        }
        return
      }
    }
    while (index < candidates.length && budget && !blocked) {
      await Promise.all([probe(), probe()])
    }
    if (best) return
  }
  if (loadError) throw loadError
}
