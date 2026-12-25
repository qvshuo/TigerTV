<script lang="ts">
  import type { Snippet } from 'svelte'

  let { title, icon, home, onHome, children }: {
    title: string
    icon: string
    home: boolean
    onHome: () => void
    children: Snippet
  } = $props()
</script>

<a class="skip-link primary" href="#content" onclick={event => {
  event.preventDefault()
  document.getElementById('content')?.focus()
}}>跳至正文</a>
<header class="site-header">
  <div class="shell header-inner">
    <a class="brand" href="./" aria-current={home ? 'page' : undefined} aria-label={title}
      onclick={event => { event.preventDefault(); onHome() }}>
      <img src={icon} alt="" width="36" height="36" /><span>{title}</span>
    </a>
    <nav class="site-nav" aria-label="主导航">
      {@render children()}
    </nav>
  </div>
</header>
