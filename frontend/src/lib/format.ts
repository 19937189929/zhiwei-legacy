const dateTime = new Intl.DateTimeFormat('zh-CN', {
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit',
})

const dateOnly = new Intl.DateTimeFormat('zh-CN', {
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
})

export function formatDateTime(value?: string | null): string {
  if (!value) return '—'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return '—'
  return dateTime.format(date)
}

export function formatDate(value?: string | null): string {
  if (!value) return '—'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return '—'
  return dateOnly.format(date)
}

export function formatShortDate(value?: string | null): string {
  if (!value) return '—'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return '—'
  return `${String(date.getMonth() + 1).padStart(2, '0')}/${String(date.getDate()).padStart(2, '0')}`
}

export function formatNumber(value?: number | null): string {
  if (value === undefined || value === null || Number.isNaN(value)) return '0'
  return new Intl.NumberFormat('zh-CN').format(value)
}

export function formatCompact(value?: number | null): string {
  if (value === undefined || value === null || Number.isNaN(value)) return '0'
  if (value >= 10_000) return `${(value / 10_000).toFixed(1)}万`
  return formatNumber(value)
}

export function formatSize(bytes?: number | null): string {
  if (!bytes) return '—'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`
}

/** 存储容量（含 GB），0 显示为 "0 B"。 */
export function formatBytes(bytes?: number | null): string {
  if (!bytes) return '0 B'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 ** 2) return `${(bytes / 1024).toFixed(1)} KB`
  if (bytes < 1024 ** 3) return `${+(bytes / 1024 ** 2).toFixed(1)} MB`
  return `${+(bytes / 1024 ** 3).toFixed(2)} GB`
}

export function isExpired(value?: string | null): boolean {
  if (!value) return false
  const time = new Date(value).getTime()
  return !Number.isNaN(time) && time < Date.now()
}

/**
 * 额度上限的展示：null 表示不限（产品不计费，额度是企业内部管控，默认不限）。
 * Token 上限为 0 表示管理员暂停了该成员提问。
 */
export function formatLimit(limit: number | null | undefined, format: (value: number) => string = formatCompact,
                            zeroLabel?: string): string {
  if (limit == null) return '不限'
  if (limit === 0 && zeroLabel) return zeroLabel
  return format(limit)
}

export function formatPercent(used: number, total: number): number {
  if (!total) return 0
  return Math.min(100, Math.round((used / total) * 100))
}

export function timeOfDay(): string {
  const hour = new Date().getHours()
  if (hour < 6) return '夜深了'
  if (hour < 11) return '早上好'
  if (hour < 14) return '中午好'
  if (hour < 18) return '下午好'
  return '晚上好'
}

export function statusLabel(status: string): string {
  const map: Record<string, string> = {
    PENDING: '排队中',
    PROCESSING: '解析中',
    READY: '可检索',
    FAILED: '失败',
    SUPERSEDED: '已被取代',
    DONE: '完成',
    STREAMING: '生成中',
    RUNNING: '执行中',
    UNKNOWN: '未知',
  }
  return map[status] ?? status
}

export function modeLabel(mode: string): string {
  const map: Record<string, string> = {
    QA: '问答',
    ANALYZE: '分析',
    REPORT: '报告',
  }
  return map[mode] ?? mode
}

export function initialOf(name?: string | null): string {
  return (name ?? '知').trim().slice(0, 1)
}

export function truncate(value: string, length: number): string {
  return value.length > length ? `${value.slice(0, length)}…` : value
}
