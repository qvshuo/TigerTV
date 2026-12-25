import { untrack } from 'svelte'
import danmakuRules from '../../../../shared/danmaku-selection.json' with { type: 'json' }
import productDefaults from '../../../../shared/product-defaults.json' with { type: 'json' }
import { sourceKey } from '../../../common/catalog.ts'
import { getDanmakuChoice, getSavedDanmakuEnabled, saveAutoDanmakuChoice, saveDanmakuChoice, saveDanmakuEnabled, type Selection } from '../storage.ts'
import { classifyDanmakuError, DanmakuClient, danmakuErrorMessage, danmakuLoading, type DanmakuEpisode, type Title, type Track } from './client.ts'
import { matchingEpisode, season } from './matching.ts'
import { autoMatch, type DanmakuMatch } from './selection.ts'

const emptyDraft = { title: 0, episode: 0, episodes: [] as DanmakuEpisode[] }

export function danmakuSession(
  currentSelection: () => Selection,
  serverAddress: () => string,
  inheritedEnabled: () => boolean | undefined,
  isPickerOpen: () => boolean,
  closePicker: () => void,
  nextEpisodeName?: () => string | undefined,
) {
  const selection = $derived(currentSelection())
  const server = $derived(serverAddress())
  let enabled = $state(productDefaults.danmakuEnabled)
  let keyword = $state('')
  let titles = $state.raw<Title[]>([])
  let draft = $state.raw(emptyDraft)
  let activeDanmaku = $state.raw<{ match: DanmakuMatch; track: Track }>()
  let danmakuStatus = $state<{ message: string; transient: boolean }>()
  let manualStatus = $state('')
  let request: { controller: AbortController; mode: 'auto' | 'manual' } | undefined
  let hydrateController: AbortController | undefined
  let prefetchState: { server: string; from: Selection; controller: AbortController } | undefined

  $effect(() => () => {
    prefetchState?.controller.abort()
    prefetchState = undefined
  })

  function setDanmakuStatus(message: string, transient = false) {
    danmakuStatus = message ? { message, transient } : undefined
  }
  function manualProblem(message: string) {
    manualStatus = message
    setDanmakuStatus(message, true)
  }

  const title = $derived((selection.source.title || selection.work.display.title).trim())
  $effect(() => {
    const session = selection
    const showDanmaku = getSavedDanmakuEnabled(session) ?? inheritedEnabled() ?? productDefaults.danmakuEnabled
    enabled = showDanmaku
    untrack(closePicker)
    keyword = title
    titles = []
    draft = emptyDraft
    activeDanmaku = undefined
    setDanmakuStatus('')
    manualStatus = ''
    if (server && showDanmaku) untrack(() => startDanmaku(server, session))
    return () => {
      request?.controller.abort()
      request = undefined
      hydrateController?.abort()
      hydrateController = undefined
    }
  })

  function owns(controller: AbortController, session: Selection, server: string) {
    return request?.controller === controller && !controller.signal.aborted && session === selection && server === serverAddress()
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
        if (isPickerOpen()) restoreDanmakuChoice()
        setDanmakuStatus('')
      }, signal,
      candidates => {
        if (!owns(controller, session, server) || signal.aborted) return
        titles = [...new Map([...titles, ...candidates].map(candidate => [candidate.id, candidate])).values()]
      },
      choice => {
        if (!signal.aborted && owns(controller, session, server)) saveAutoDanmakuChoice(session, server, choice)
      })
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
    if (!enabled) {
      prefetchState?.controller.abort()
      prefetchState = undefined
    }
    if (!enabled && request?.mode === 'auto') {
      request.controller.abort()
      request = undefined
      setDanmakuStatus('')
    } else if (enabled && !activeDanmaku && !request && serverAddress()) {
      setDanmakuStatus('')
      startDanmaku(serverAddress(), selection)
    }
  }
  async function manual<T>(work: (client: DanmakuClient) => Promise<T>, apply: (value: T) => void) {
    request?.controller.abort()
    hydrateController?.abort()
    hydrateController = undefined
    setDanmakuStatus('')
    const session = selection
    const server = serverAddress()
    const controller = new AbortController()
    request = { controller, mode: 'manual' }
    try {
      const result = await work(new DanmakuClient(server, controller.signal, phase => {
        if (owns(controller, session, server)) {
          manualStatus = danmakuLoading[phase]
          setDanmakuStatus(manualStatus)
        }
      }))
      if (owns(controller, session, server)) {
        manualStatus = ''
        setDanmakuStatus('')
        apply(result)
      }
    } catch (error) {
      if (owns(controller, session, server)) {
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
    const address = serverAddress()
    void manual(client => client.track(id, danmakuRules.manualTrackTimeoutMs, true), value => {
      if (!value.comments.some(comment => comment.mode === 1)) { manualProblem(danmakuErrorMessage('notFound')); return }
      draft = { ...draft, episode: id }
      activeDanmaku = { match, track: value }
      saveDanmakuChoice(session, address, { title: title.id, id, titleItem: title, episodeItem: episode })
      closePicker()
    })
  }
  function restoreDanmakuChoice() {
    if (request?.mode === 'manual') return
    const match = activeDanmaku?.match
    if (match && !titles.some(item => item.id === match.title.id)) titles = [match.title, ...titles]
    draft = match ? { title: match.title.id, episode: match.episode.id, episodes: match.episodes } : emptyDraft
    const address = serverAddress()
    if (match?.episodesIncomplete && address) {
      hydrateController?.abort()
      const controller = new AbortController()
      hydrateController = controller
      const session = selection
      void new DanmakuClient(address, controller.signal).episodes(match.title.id).then(value => {
        if (controller.signal.aborted || session !== selection || address !== serverAddress() || !value.length) return
        const merged = value.some(item => item.id === match.episode.id) ? value : [match.episode, ...value]
        if (activeDanmaku?.match === match) {
          activeDanmaku = { match: { ...match, episodes: merged, episodesIncomplete: false }, track: activeDanmaku.track }
        }
        if (draft.title === match.title.id) {
          draft = { ...draft, episodes: merged }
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

  $effect(() => {
    const nextName = nextEpisodeName?.()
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
    if (!enabled || !match || !address || !nextName) return
    const timer = window.setTimeout(() => {
      prefetchState?.controller.abort()
      const controller = new AbortController()
      prefetchState = { server: address, from, controller }
      const client = new DanmakuClient(address, controller.signal, undefined, 'low')
      void (async () => {
        const available = !match.episodesIncomplete ? match.episodes : await client.episodes(match.title.id)
        const nextEpisode = matchingEpisode(available, nextName, season(title) ?? season(nextName))
        if (!nextEpisode || nextEpisode.id === match.episode.id) return
        await client.track(nextEpisode.id)
      })().catch(error => {
        if (!controller.signal.aborted) {
          console.warn('[danmaku:prefetch]', classifyDanmakuError(error, controller.signal))
        }
      }).finally(() => {
        if (prefetchState?.controller === controller) prefetchState = undefined
      })
    }, 5000)
    return () => {
      window.clearTimeout(timer)
    }
  })

  return {
    get track() { return activeDanmaku?.track },
    get enabled() { return enabled },
    get status() { return danmakuStatus },
    clearStatus: () => setDanmakuStatus(''),
    get manualStatus() { return manualStatus },
    get titles() { return titles },
    get episodes() { return draft.episodes },
    get manualTitle() { return draft.title },
    get manualEpisode() { return draft.episode },
    get keyword() { return keyword },
    set keyword(value: string) { keyword = value },
    chooseTitle, chooseEpisode, search, restoreDanmakuChoice, setDanmakuEnabled,
  }
}
