<script lang="ts">
  import Check from '@lucide/svelte/icons/check'
  import ChevronDown from '@lucide/svelte/icons/chevron-down'
  let { label, value, items, onSelect }: {
    label: string; value: number; items: { id: number; label: string }[]; onSelect: (id: number) => void
  } = $props()

  const id = $props.id()
  let trigger: HTMLButtonElement
  let list: HTMLDivElement
  let expanded = $state(false)
  const selected = $derived(items.find(item => item.id === value))

  $effect(() => {
    if (!expanded) return
    const parent = trigger.closest('dialog')
    parent?.addEventListener('scroll', position)
    window.addEventListener('resize', position)
    return () => {
      parent?.removeEventListener('scroll', position)
      window.removeEventListener('resize', position)
    }
  })

  function position() {
    const rect = trigger.getBoundingClientRect()
    const above = rect.top
    const below = window.innerHeight - rect.bottom
    const up = below < 240 && above > below
    list.style.width = rect.width + 'px'
    list.style.left = rect.left + 'px'
    list.style.top = up ? 'auto' : rect.bottom + 4 + 'px'
    list.style.bottom = up ? window.innerHeight - rect.top + 4 + 'px' : 'auto'
    list.style.maxHeight = Math.min(320, (up ? above : below) - 16) + 'px'
  }

  function focusItem(index: number) {
    const item = list.children[index] as HTMLElement
    item?.focus({ preventScroll: true })
    item?.scrollIntoView({ block: 'nearest' })
  }

  function navigate(event: KeyboardEvent) {
    const index = Array.from(list.children).indexOf(event.target as Element)
    const last = items.length - 1
    switch (event.key) {
      case 'ArrowDown': focusItem(Math.min(index + 1, last)); break
      case 'ArrowUp': focusItem(Math.max(index - 1, 0)); break
      case 'Home': focusItem(0); break
      case 'End': focusItem(last); break
      case 'Escape': event.preventDefault(); list.hidePopover(); trigger.focus(); return
      case 'Tab': list.hidePopover(); trigger.focus(); return
      default: return
    }
    event.preventDefault()
  }
</script>

<div class="picker-field">
  <label for={id}>{label}</label>
  <button type="button" class="picker-trigger" {id} bind:this={trigger} popovertarget={id + '-list'}
    aria-haspopup="listbox" aria-expanded={expanded} aria-controls={id + '-list'} disabled={!items.length}
    onkeydown={event => {
      if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
        event.preventDefault()
        list.showPopover()
      }
    }}>
    <span>{selected?.label || '请选择'}</span>
    <ChevronDown size={18} aria-hidden="true" />
  </button>
  <div bind:this={list} id={id + '-list'} role="listbox" aria-label={label} popover="auto" tabindex="-1"
    onbeforetoggle={event => { if (event.newState === 'open') position() }}
    ontoggle={event => {
      expanded = event.newState === 'open'
      if (expanded) focusItem(Math.max(0, items.findIndex(item => item.id === value)))
    }}
    onkeydown={navigate}>
    {#each items as item (item.id)}
      <button type="button" role="option" aria-selected={item.id === value} tabindex="-1"
        onclick={() => { list.hidePopover(); trigger.focus(); onSelect(item.id) }}>
        {item.label}
        {#if item.id === value}<Check size={16} aria-hidden="true" />{/if}
      </button>
    {/each}
  </div>
</div>

<style>
  .picker-field { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-2); margin-top: var(--space-4); }
  .picker-trigger { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: var(--space-2); align-items: center; text-align: start; }
  .picker-trigger span { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  [role="listbox"] {
    position: fixed; inset: auto; margin: 0; padding: var(--space-1); overflow-y: auto; overscroll-behavior: contain;
    border: 1px solid var(--control-line); border-radius: var(--radius-control); color: var(--accent);
    background: var(--surface); box-shadow: 0 .5rem 2rem var(--backdrop); font-size: var(--control-font);
  }
  [role="option"] {
    display: flex; justify-content: space-between; align-items: center; gap: var(--space-2); width: 100%; text-align: start; padding: var(--space-2) var(--space-3); overflow-wrap: anywhere;
    min-height: var(--control-height); border-radius: var(--radius-control);
  }
  [role="option"][aria-selected="true"] { background: var(--selected-fill); font-weight: var(--label-weight); }
  [role="option"]:hover { background: var(--hover); }
  [role="option"]:focus-visible { background: var(--hover); }
</style>
