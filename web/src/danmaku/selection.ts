import selectionRules from '../../../shared/danmaku-selection.json' with { type: 'json' }
import { classifyDanmakuError, type DanmakuClient, type DanmakuEpisode, type DanmakuErrorKind, type Title, type Track } from './client.ts'
import { danmakuSearchKeyword, matchingEpisode, season, titleCandidates } from './matching.ts'

export type DanmakuMatch = { title: Title; episode: DanmakuEpisode; episodes: DanmakuEpisode[]; episodesIncomplete?: boolean }
export type SavedDanmakuEpisode = { title: number; id: number; titleItem?: Title; episodeItem?: DanmakuEpisode; savedAt?: number }

const { platformPriority, durationDivisor, minimumToleranceMs, maximumToleranceMs, minimumCountRatio } = selectionRules
const priority = (source: string) => {
  const index = platformPriority.findIndex(group => group.includes(source.toLowerCase()))
  return index < 0 ? platformPriority.length : index
}
const scrollingCount = (track: Track) => track.comments.reduce((count, item) => count + Number(item.mode === 1), 0)
const errorSeverity = (kind: DanmakuErrorKind) => {
  switch (kind) {
    case 'restricted': return 4
    case 'timeout': return 3
    case 'unreachable': return 2
    case 'service': return 1
    case 'notFound': return 0
  }
}

export function shouldUpgrade(current: Track, next: Track) {
  const currentCount = scrollingCount(current)
  const currentMs = Math.round(current.duration * 1000)
  const nextMs = Math.round(next.duration * 1000)
  const tolerance = Math.min(maximumToleranceMs,
    Math.max(minimumToleranceMs, Math.floor(Math.min(currentMs, nextMs) / durationDivisor)))
  return currentCount > 0 && currentMs > 0 && nextMs > 0 &&
    Math.abs(currentMs - nextMs) <= tolerance && scrollingCount(next) >= currentCount * minimumCountRatio
}

export function shouldReplace(current: Track | undefined, currentPriority: number, incoming: Track, incomingPriority: number) {
  if (!current) return true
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
  async function loadTrack(episodeId: number, manual = false) {
    try {
      const cached = await client.cachedTrack(episodeId)
      if (cached && scrollingCount(cached)) return cached
      if (!budget || blocked) return undefined
      budget--
      const track = await client.track(episodeId, undefined, manual, true)
      if (scrollingCount(track)) return track
    } catch (error) {
      failed(error)
    }
  }
  async function publishSaved(saved: SavedDanmakuEpisode, manual: boolean) {
    const track = await loadTrack(saved.id, manual)
    if (!track) return false
    const titleItem = saved.titleItem ?? { id: saved.title, title: query, source: '' }
    const episodeItem = saved.episodeItem ?? { id: saved.id, title: episodeName, number: '' }
    const cachedEps = client.cachedEpisodes(titleItem.id)
    const episodes = cachedEps?.length ? cachedEps : [episodeItem]
    publish(track, { title: titleItem, episode: episodeItem, episodes, episodesIncomplete: !cachedEps?.length })
    return true
  }
  if (memory.episode && await publishSaved(memory.episode, true)) return
  if (memory.autoEpisode && !blocked &&
    memory.autoEpisode.id !== memory.episode?.id &&
    (memory.title === undefined || memory.autoEpisode.title === memory.title) &&
    await publishSaved(memory.autoEpisode, false)) return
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
    let bestRank: number | undefined
    let index = 0
    while (index < candidates.length && budget && !blocked) {
      const { rank } = candidates[index]
      if (bestRank !== undefined && rank > bestRank) break
      const tasks: Promise<void>[] = []
      let downloads = 0
      while (downloads < 2 && !blocked && candidates[index]?.rank === rank) {
        const cachedWave: { candidate: (typeof candidates)[number]; match: DanmakuMatch | undefined }[] = []
        const networkWave: typeof candidates = []
        while (cachedWave.length + networkWave.length < 2 - downloads && candidates[index]?.rank === rank) {
          const item = candidates[index]
          const cached = client.cachedEpisodes(item.item.id)
          if (cached) {
            index++
            const episode = matchingEpisode(cached, episodeName, expectedSeason)
            cachedWave.push({
              candidate: item,
              match: episode ? { title: item.item, episode, episodes: cached } satisfies DanmakuMatch : undefined,
            })
          } else if (budget) {
            budget--
            index++
            networkWave.push(item)
          } else {
            break
          }
        }
        if (!cachedWave.length && !networkWave.length) break
        const networkResolved = await Promise.all(networkWave.map(async candidate => ({
          candidate,
          match: await client.episodes(candidate.item.id).then(episodes => {
            const episode = matchingEpisode(episodes, episodeName, expectedSeason)
            return episode ? { title: candidate.item, episode, episodes } satisfies DanmakuMatch : undefined
          }).catch(error => {
            failed(error)
            return undefined
          }),
        })))
        signal.throwIfAborted()
        for (const { candidate, match } of [...cachedWave, ...networkResolved]) {
          if (!match) continue
          const candidatePriority = priority(candidate.item.source)
          const cachedTrack = await client.cachedTrack(match.episode.id)
          if (cachedTrack && scrollingCount(cachedTrack)) {
            downloads++
            if (!signal.aborted && shouldReplace(best, bestPriority, cachedTrack, candidatePriority)) {
              best = cachedTrack
              bestPriority = candidatePriority
              bestRank = rank
              onAutoMatch?.({ title: match.title.id, id: match.episode.id, titleItem: match.title, episodeItem: match.episode })
              publish(cachedTrack, match)
            }
            if (downloads >= 2) break
            continue
          }
          if (!budget || (blocked && (downloads > 0 || best !== undefined))) continue
          budget--
          downloads++
          tasks.push(client.track(match.episode.id, undefined, false, true).then(track => {
            if (!signal.aborted && scrollingCount(track) && shouldReplace(best, bestPriority, track, candidatePriority)) {
              best = track
              bestPriority = candidatePriority
              bestRank = rank
              onAutoMatch?.({ title: match.title.id, id: match.episode.id, titleItem: match.title, episodeItem: match.episode })
              publish(track, match)
            }
          }).catch(failed))
          if (downloads >= 2) break
        }
      }
      await Promise.allSettled(tasks)
      signal.throwIfAborted()
    }
    if (best) return
  }
  if (loadError) throw loadError
}
