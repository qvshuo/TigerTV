<script lang="ts">
  import Poster from './Poster.svelte'

  let { id, title, year, count, status, candidates, index, disabled = false, onShown, onOpen }: {
    id: string; title: string; year: string; count: number; status?: string; candidates: string[]
    index: number; disabled?: boolean; onShown?: (url: string) => void; onOpen: () => void
  } = $props()
</script>

<li>
  <button class="poster-card" id={'result-' + id} {disabled} onclick={onOpen}>
    <Poster {title} {candidates} eager={index < 4} priority={index === 0} {onShown} />
    <strong>{title || '未命名作品'}</strong>
    <small>{[year && year !== '0' ? year : '', `${count} 个资源`].filter(Boolean).join(' · ')}</small>
    {#if status}<small>{status}</small>{/if}
  </button>
</li>
