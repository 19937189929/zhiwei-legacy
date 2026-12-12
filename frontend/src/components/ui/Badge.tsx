import clsx from 'clsx'
import { statusLabel } from '@/lib/format'

const TONES: Record<string, string> = {
  READY: 'ready',
  DONE: 'ready',
  PENDING: 'pending',
  PROCESSING: 'pending',
  STREAMING: 'pending',
  RUNNING: 'pending',
  FAILED: 'failed',
}

const LIVE = new Set(['PENDING', 'PROCESSING', 'STREAMING', 'RUNNING'])

export function StatusBadge({ status, label }: { status: string; label?: string }) {
  const tone = TONES[status] ?? 'neutral'
  return (
    <span className={clsx('badge', `badge--${tone}`, LIVE.has(status) && 'badge--live')}>
      <span className="badge__dot" />
      {label ?? statusLabel(status)}
    </span>
  )
}

export function Badge({ tone = 'neutral', children }: { tone?: 'neutral' | 'ready' | 'pending' | 'failed' | 'info'; children: React.ReactNode }) {
  return <span className={clsx('badge', `badge--${tone}`)}>{children}</span>
}

export function FileIcon({ type }: { type: string }) {
  const kind = ['pdf', 'docx', 'md', 'txt'].includes(type) ? type : 'txt'
  return <span className={`file-icon file-icon--${kind}`}>{kind.toUpperCase()}</span>
}
