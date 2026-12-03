export class LruCache<V> {
  private entries = new Map<string, { value: V; expiresAt?: number }>()

  constructor(private limit: number, private ttlMs?: number) {}

  get size() { return this.entries.size }

  get(key: string): V | undefined {
    const entry = this.entries.get(key)
    if (!entry) return undefined
    this.entries.delete(key)
    if (entry.expiresAt !== undefined && entry.expiresAt <= Date.now()) return undefined
    this.entries.set(key, entry)
    return entry.value
  }

  set(key: string, value: V, expiresAt = this.ttlMs !== undefined ? Date.now() + this.ttlMs : undefined) {
    this.entries.delete(key)
    this.entries.set(key, { value, expiresAt })
    if (this.entries.size > this.limit) this.entries.delete(this.entries.keys().next().value!)
  }

  delete(key: string) {
    return this.entries.delete(key)
  }

  clear() {
    this.entries.clear()
  }
}
