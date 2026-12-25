<script lang="ts">
  let { id, label, active, loading, disabled, onSelect }: {
    id?: string
    label: string
    active: boolean
    loading: boolean
    disabled: boolean
    onSelect: () => void
  } = $props()
</script>

<button {id} class="choice source-choice" aria-pressed={active} aria-busy={active && loading} {disabled}
  onclick={() => { if (!active) onSelect() }}>
  <span>{label}</span>
  {#if active && loading}<span class="spinner" aria-hidden="true"></span>{/if}
</button>
