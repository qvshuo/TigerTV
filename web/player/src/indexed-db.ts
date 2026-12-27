export function requestResult<T>(request: IDBRequest<T>): Promise<T> {
  return new Promise((resolve, reject) => {
    request.onsuccess = () => resolve(request.result)
    request.onerror = () => reject(request.error)
  })
}

export function putBounded(db: IDBDatabase, name: string, value: unknown, index: string, limit: number) {
  return new Promise<void>((resolve, reject) => {
    const tx = db.transaction(name, 'readwrite')
    tx.oncomplete = () => resolve()
    tx.onabort = () => reject(tx.error)
    const store = tx.objectStore(name)
    store.put(value)
    const keys = store.index(index).getAllKeys()
    keys.onsuccess = () => {
      for (let i = 0; i < keys.result.length - limit; i++) store.delete(keys.result[i])
    }
  })
}
