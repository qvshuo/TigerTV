export async function api<T>(action: string, body?: object, signal?: AbortSignal): Promise<T> {
  const response = await fetch('/api/' + action, {
    signal,
    ...(body ? {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
    } : { priority: 'low' as const }),
  })
  if (response.redirected || response.status === 401) throw new Error('请刷新页面重新登录')
  if (response.status === 403) throw new Error('请求被拒绝，请检查访问地址')
  if (!response.headers.get('content-type')?.includes('application/json')) throw new Error('服务暂不可用')
  const value = await response.json().catch(() => { throw new Error('服务响应异常') })
  if (!response.ok) throw new Error(value?.message || '操作失败')
  return value
}

export function formatBytes(bytes: number) {
  if (!Number.isFinite(bytes) || bytes <= 0) return '0 B'
  if (bytes >= 1024 ** 3) return (bytes / 1024 ** 3).toFixed(1) + ' GiB'
  if (bytes >= 1024 ** 2) return (bytes / 1024 ** 2).toFixed(1) + ' MiB'
  if (bytes >= 1024) return (bytes / 1024).toFixed(1) + ' KiB'
  return bytes + ' B'
}
