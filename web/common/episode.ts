import seasons from '../../shared/seasons.json' with { type: 'json' }

const numberedEpisode = new RegExp(seasons.episodePattern)

export const episodeNumber = (name: string) => {
  const raw = numberedEpisode.exec(name.split(' · ')[0])?.[1]
  return raw ? Number(raw) : undefined
}
