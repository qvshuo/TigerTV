import danmakuRules from '../../../../shared/danmaku-selection.json' with { type: 'json' }
import productDefaults from '../../../../shared/product-defaults.json' with { type: 'json' }
import { sourceKey } from '../../../common/catalog.ts'
import { getDanmakuChoice, getSavedDanmakuEnabled, saveAutoDanmakuChoice, saveDanmakuChoice, saveDanmakuEnabled, type Selection } from '../storage.ts'
import { classifyDanmakuError, scrollingCount, DanmakuClient, danmakuErrorMessage, danmakuLoading, type DanmakuEpisode, type Title, type Track } from './client.ts'
import { matchingEpisode, season } from './matching.ts'
import { autoMatch, type DanmakuMatch } from './selection.ts'

const emptyDraft = { title: 0, episode: 0, episodes: [] as DanmakuEpisode[] }

export function danmakuSession(
  changed: () => void,
  isPickerOpen: () => boolean,
  closePicker: () => void,
  nextSelection: () => Selection | undefined,
  playbackDuration: () => number,
) {
  let selection: Selection
  let server: string
  let title: string
  let timer: number | undefined
  let enabled = productDefaults.danmakuEnabled
  let keyword = ''
  let titles: Title[] = []
  let draft = emptyDraft
  let activeDanmaku: { match: DanmakuMatch; track: Track } | undefined
  let danmakuStatus: { message: string; transient: boolean; manual: boolean } | undefined
  let request: { controller: AbortController; mode: 'auto' | 'manual' } | undefined
  let hydrateController: AbortController | undefined
  let prefetchState: { server: string; from: Selection; controller: AbortController } | undefined

  function destroy() {
    request?.controller.abort()
    hydrateController?.abort()
    window.clearTimeout(timer)
    prefetchState?.controller.abort()
    prefetchState = undefined
  }

  function setDanmakuStatus(message: string, transient = false, manual = false) {
    danmakuStatus = message ? { message, transient, manual } : undefined
    changed()
  }
  function manualProblem(message: string) {
    setDanmakuStatus(message, true, true)
  }

  function start(session: Selection, address: string, inheritedEnabled?: boolean) {
    request?.controller.abort()
    request = undefined
    hydrateController?.abort()
    hydrateController = undefined
    selection = session
    server = address
    title = (selection.source.title || selection.work.display.title).trim()
    enabled = getSavedDanmakuEnabled(session) ?? inheritedEnabled ?? productDefaults.danmakuEnabled
    closePicker()
    keyword = title
    titles = []
    draft = emptyDraft
    activeDanmaku = undefined
    setDanmakuStatus('')
    prefetch()
    if (server && enabled) startDanmaku(server, session)
  }

  function owns(controller: AbortController, session: Selection, address: string) {
    return request?.controller === controller && !controller.signal.aborted && session === selection && address === server
  }

  function startDanmaku(server: string, session: Selection) {
    const controller = new AbortController()
    const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(danmakuRules.autoTimeoutMs)])
    request = { controller, mode: 'auto' }
    void autoMatch(new DanmakuClient(server, signal, phase => {
      if (!signal.aborted && owns(controller, session, server) && !activeDanmaku) setDanmakuStatus(danmakuLoading[phase])
    }), title, session.source.year, session.episode, getDanmakuChoice(session, server),
      (result, match) => {
        if (signal.aborted || !owns(controller, session, server)) return
        activeDanmaku = { match, track: result }
        prefetch()
        if (isPickerOpen()) restoreDanmakuChoice()
        setDanmakuStatus('')
      }, signal,
      candidates => {
        if (!owns(controller, session, server) || signal.aborted) return
        titles = [...new Map([...titles, ...candidates].map(candidate => [candidate.id, candidate])).values()]
        changed()
      },
      choice => {
        if (!signal.aborted && owns(controller, session, server)) saveAutoDanmakuChoice(session, server, choice)
      }, playbackDuration)
      .then(() => { if (owns(controller, session, server) && !activeDanmaku) setDanmakuStatus(danmakuErrorMessage('notFound'), true) })
      .catch(error => {
        if (!owns(controller, session, server) || activeDanmaku) return
        const kind = classifyDanmakuError(error, controller.signal)
        console.warn('[danmaku:session]', 'auto', kind)
        setDanmakuStatus(danmakuErrorMessage(kind), true)
      })
      .finally(() => {
        if (request?.controller === controller) request = undefined
      })
  }
  function setDanmakuEnabled(value: boolean) {
    enabled = value
    saveDanmakuEnabled(selection, enabled)
    changed()
    prefetch()
    if (!enabled && request?.mode === 'auto') {
      request.controller.abort()
      request = undefined
      setDanmakuStatus('')
    } else if (enabled && !activeDanmaku && !request && server) {
      setDanmakuStatus('')
      startDanmaku(server, selection)
    }
  }
  async function manual<T>(work: (client: DanmakuClient) => Promise<T>, apply: (value: T) => void) {
    request?.controller.abort()
    hydrateController?.abort()
    hydrateController = undefined
    setDanmakuStatus('')
    const session = selection
    const address = server
    const controller = new AbortController()
    request = { controller, mode: 'manual' }
    try {
      const result = await work(new DanmakuClient(address, controller.signal, phase => {
        if (owns(controller, session, address)) {
          setDanmakuStatus(danmakuLoading[phase], false, true)
        }
      }))
      if (owns(controller, session, address)) {
        setDanmakuStatus('')
        apply(result)
      }
    } catch (error) {
      if (owns(controller, session, address)) {
        const kind = classifyDanmakuError(error, controller.signal)
        console.warn('[danmaku:session]', 'manual', kind)
        manualProblem(danmakuErrorMessage(kind))
      }
    } finally {
      if (request?.controller === controller) request = undefined
    }
  }
  function chooseTitle(id: number) {
    draft = { ...emptyDraft, title: id }
    if (id) void manual(client => client.episodes(id), value => {
      draft = { ...draft, episodes: value }
      if (!value.length) manualProblem('暂无剧集')
    })
  }
  function chooseEpisode(id: number) {
    const title = titles.find(item => item.id === draft.title)
    const episode = draft.episodes.find(item => item.id === id)
    if (!title || !episode) return
    const match = { title, episode, episodes: draft.episodes }
    const session = selection
    const address = server
    void manual(client => client.track(id, danmakuRules.manualTrackTimeoutMs, true), value => {
      if (!scrollingCount(value)) { manualProblem(danmakuErrorMessage('notFound')); return }
      draft = { ...draft, episode: id }
      activeDanmaku = { match, track: value }
      prefetch()
      saveDanmakuChoice(session, address, { title: title.id, id, titleItem: title, episodeItem: episode })
      closePicker()
    })
  }
  function restoreDanmakuChoice() {
    if (request?.mode === 'manual') return
    const match = activeDanmaku?.match
    if (match && !titles.some(item => item.id === match.title.id)) titles = [match.title, ...titles]
    draft = match ? { title: match.title.id, episode: match.episode.id, episodes: match.episodes } : emptyDraft
    const address = server
    if (match?.episodesIncomplete && address) {
      hydrateController?.abort()
      const controller = new AbortController()
      hydrateController = controller
      const session = selection
      void new DanmakuClient(address, controller.signal).episodes(match.title.id).then(value => {
        if (controller.signal.aborted || session !== selection || address !== server || !value.length) return
        const merged = value.some(item => item.id === match.episode.id) ? value : [match.episode, ...value]
        if (activeDanmaku?.match === match) {
          activeDanmaku = { match: { ...match, episodes: merged, episodesIncomplete: false }, track: activeDanmaku.track }
        }
        if (draft.title === match.title.id) {
          draft = { ...draft, episodes: merged }
          changed()
        }
      }).catch(() => {}).finally(() => {
        if (hydrateController === controller) hydrateController = undefined
      })
    }
  }

  function search() {
    draft = emptyDraft
    if (keyword.trim()) void manual(client => client.search(keyword.trim(), true), value => {
      titles = value
      if (!value.length) manualProblem('未找到匹配作品')
    })
  }

  function prefetch() {
    window.clearTimeout(timer)
    const next = nextSelection()
    const nextName = next?.episode
    const match = activeDanmaku?.match
    const address = server
    const from = selection
    const previous = prefetchState?.from
    const canKeep = previous && previous.work.id === from.work.id && sourceKey(previous.source) === sourceKey(from.source) &&
      previous.line === from.line && (previous.index === from.index || previous.index + 1 === from.index)
    if (prefetchState && (!enabled || (!nextName && previous?.index === from.index) || prefetchState.server !== address || !canKeep)) {
      prefetchState.controller.abort()
      prefetchState = undefined
    }
    if (!enabled || !match || !address || !next || !nextName) return
    timer = window.setTimeout(() => {
      prefetchState?.controller.abort()
      const controller = new AbortController()
      prefetchState = { server: address, from, controller }
      const client = new DanmakuClient(address, controller.signal, undefined, 'low')
      void (async () => {
        const saved = getDanmakuChoice(next, address)
        const known = saved.episode ?? saved.autoEpisode
        if (known && (saved.episode || !saved.title || saved.title === known.title)) {
          await client.track(known.id)
          return
        }
        if (saved.title && saved.title !== match.title.id) return
        const available = !match.episodesIncomplete ? match.episodes : await client.episodes(match.title.id)
        const nextEpisode = matchingEpisode(available, nextName, season(title) ?? season(nextName))
        if (!nextEpisode || nextEpisode.id === match.episode.id) return
        const track = await client.track(nextEpisode.id)
        if (!scrollingCount(track) || controller.signal.aborted ||
            (selection === from && activeDanmaku?.match !== match) || getDanmakuChoice(next, address).episode) return
        saveAutoDanmakuChoice(next, address, {
          title: match.title.id, id: nextEpisode.id, titleItem: match.title, episodeItem: nextEpisode,
        })
      })().catch(error => {
        if (!controller.signal.aborted) {
          console.warn('[danmaku:prefetch]', classifyDanmakuError(error, controller.signal))
        }
      }).finally(() => {
        if (prefetchState?.controller === controller) prefetchState = undefined
      })
    }, 5000)
  }

  return {
    start, destroy,
    get track() { return activeDanmaku?.track },
    get enabled() { return enabled },
    get status() { return danmakuStatus },
    clearStatus: () => setDanmakuStatus(''),
    get manualStatus() { return danmakuStatus?.manual ? danmakuStatus.message : '' },
    get titles() { return titles },
    get episodes() { return draft.episodes },
    get manualTitle() { return draft.title },
    get manualEpisode() { return draft.episode },
    get keyword() { return keyword },
    set keyword(value: string) { keyword = value },
    chooseTitle, chooseEpisode, search, restoreDanmakuChoice, setDanmakuEnabled,
  }
}
