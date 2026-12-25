import type { Attachment } from 'svelte/attachments'

export function infiniteScroll(onReach: () => void): Attachment<HTMLButtonElement> {
  return node => {
    if (!globalThis.IntersectionObserver) return
    let raf = 0
    const observer = new IntersectionObserver(entries => {
      if (!entries[0]?.isIntersecting || document.activeElement === node) return
      onReach()
      observer.unobserve(node)
      cancelAnimationFrame(raf)
      raf = requestAnimationFrame(() => observer.observe(node))
    }, { rootMargin: '200px' })
    observer.observe(node)
    return () => {
      cancelAnimationFrame(raf)
      observer.disconnect()
    }
  }
}
