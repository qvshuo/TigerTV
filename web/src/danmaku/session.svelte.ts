import { untrack } from 'svelte'
import danmakuRules from '../../../shared/danmaku-selection.json' with { type: 'json' }
import productDefaults from '../../../shared/product-defaults.json' with { type: 'json' }
import { getDanmakuChoice, getSavedDanmakuEnabled, saveDanmakuChoice, saveDanmakuEnabled, type Selection } from '../storage.ts'
import { DanmakuClient, danmakuLoading, type DanmakuEpisode, type Title, type Track } from './client.ts'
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

  function setDanmakuStatus(message: string, transient = false) {
    danmakuStatus = message ? { message, transient } : undefined
  }
  function manualProblem(message: string) {
    manualStatus = message
    setDanmakuStatus(message, true)
  }

  const title = $derived(selection.source.title || selection.work.display.title)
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
    return () => { request?.controller.abort(); request = undefined }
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
      })
      .then(() => { if (owns(controller, session, server) && !activeDanmaku) setDanmakuStatus('未找到本集弹幕', true) })
      .catch(() => { if (owns(controller, session, server) && !activeDanmaku) setDanmakuStatus('无法加载弹幕', true) })
      .finally(() => {
        if (request?.controller === controller) request = undefined
      })
  }
  function setDanmakuEnabled(value: boolean) {
    enabled = value
    saveDanmakuEnabled(selection, enabled)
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
    } catch {
      if (owns(controller, session, server)) manualProblem('无法加载弹幕')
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
    void manual(client => client.track(id, danmakuRules.manualTrackTimeoutMs), value => {
      if (!value.comments.some(comment => comment.mode === 1)) { manualProblem('未找到本集弹幕'); return }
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
  }

  function search() {
    draft = emptyDraft
    if (keyword.trim()) void manual(client => client.search(keyword.trim(), true), value => {
      titles = value
      if (!value.length) manualProblem('未找到本集弹幕')
    })
  }

  $effect(() => {
    const nextName = nextEpisodeName?.()
    const match = activeDanmaku?.match
    if (!enabled || !match || !server || !nextName) return
    const nextEpisode = matchingEpisode(match.episodes, nextName, season(title) ?? season(nextName))
    if (!nextEpisode || nextEpisode.id === match.episode.id) return
    const controller = new AbortController()
    const timer = window.setTimeout(() => {
      void new DanmakuClient(server, controller.signal).track(nextEpisode.id).catch(() => {})
    }, 5000)
    return () => {
      window.clearTimeout(timer)
      controller.abort()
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
