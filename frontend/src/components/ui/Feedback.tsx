import { motion } from 'framer-motion'
import { ChevronLeft, ChevronRight } from 'lucide-react'
import type { ReactNode } from 'react'
import { spring } from '@/lib/motion'
import { Button } from './Button'

/* ---------------- 分页 ---------------- */
export function Pagination({ page, size, total, onChange }: { page: number; size: number; total: number; onChange: (page: number) => void }) {
  const pages = Math.max(1, Math.ceil(total / size))
  const visible = pageWindow(page, pages)
  return (
    <div className="pager">
      <span>
        共 <span className="num">{total}</span> 条
      </span>
      <div className="pager__pages">
        <button className="pager__btn" disabled={page <= 1} onClick={() => onChange(page - 1)} aria-label="上一页">
          <ChevronLeft />
        </button>
        {visible.map((item, index) =>
          item === '…' ? (
            <span key={`gap-${index}`} className="pager__btn">…</span>
          ) : (
            <button
              key={item}
              className={`pager__btn${item === page ? ' is-active' : ''}`}
              onClick={() => onChange(item)}
            >
              {item}
            </button>
          ),
        )}
        <button className="pager__btn" disabled={page >= pages} onClick={() => onChange(page + 1)} aria-label="下一页">
          <ChevronRight />
        </button>
      </div>
    </div>
  )
}

function pageWindow(page: number, pages: number): Array<number | '…'> {
  if (pages <= 7) return Array.from({ length: pages }, (_, i) => i + 1)
  const result: Array<number | '…'> = [1]
  const start = Math.max(2, page - 1)
  const end = Math.min(pages - 1, page + 1)
  if (start > 2) result.push('…')
  for (let i = start; i <= end; i += 1) result.push(i)
  if (end < pages - 1) result.push('…')
  result.push(pages)
  return result
}

/* ---------------- 骨架 ---------------- */
export function Skeleton({ width = '100%', height = 14, radius }: { width?: number | string; height?: number; radius?: number }) {
  return <span className="skeleton" style={{ display: 'block', width, height, borderRadius: radius }} />
}

export function SkeletonRows({ rows = 4 }: { rows?: number }) {
  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16, padding: '8px 4px' }}>
      {Array.from({ length: rows }).map((_, index) => (
        <div key={index} style={{ display: 'flex', alignItems: 'center', gap: 14 }}>
          <Skeleton width={38} height={38} radius={10} />
          <div style={{ flex: 1, display: 'flex', flexDirection: 'column', gap: 8 }}>
            <Skeleton width={`${62 - index * 7}%`} height={12} />
            <Skeleton width={`${38 - index * 4}%`} height={10} />
          </div>
        </div>
      ))}
    </div>
  )
}

/* ---------------- 空态 ---------------- */
/**
 * 空态插画：一片"镜片"聚焦几张散落的纸。与品牌意象一致，而不是通用的空盒子。
 */
export function EmptyState({ title, description, action }: { title: string; description?: string; action?: ReactNode }) {
  return (
    <motion.div
      className="empty"
      initial={{ opacity: 0, y: 10 }}
      animate={{ opacity: 1, y: 0 }}
      transition={spring.soft}
    >
      <svg className="empty__art" viewBox="0 0 132 104" fill="none" aria-hidden="true">
        <motion.rect
          x="18" y="22" width="44" height="56" rx="8" fill="#fff" stroke="#c6d4cf"
          initial={{ rotate: -14, x: -6, opacity: 0 }}
          animate={{ rotate: -10, x: 0, opacity: 1 }}
          transition={{ ...spring.bouncy, delay: 0.05 }}
          style={{ transformOrigin: '40px 50px' }}
        />
        <motion.rect
          x="70" y="16" width="44" height="56" rx="8" fill="#fff" stroke="#c6d4cf"
          initial={{ rotate: 16, x: 6, opacity: 0 }}
          animate={{ rotate: 9, x: 0, opacity: 1 }}
          transition={{ ...spring.bouncy, delay: 0.1 }}
          style={{ transformOrigin: '92px 44px' }}
        />
        <motion.g
          initial={{ scale: 0.6, opacity: 0 }}
          animate={{ scale: 1, opacity: 1 }}
          transition={{ ...spring.bouncy, delay: 0.2 }}
          style={{ transformOrigin: '64px 56px' }}
        >
          <circle cx="62" cy="54" r="22" fill="#ecf6f3" stroke="#1b6d65" strokeWidth="3" />
          <path d="M53 52h18M53 59h11" stroke="#1b6d65" strokeWidth="3" strokeLinecap="round" />
          <path d="M78 70l14 14" stroke="#1b6d65" strokeWidth="5" strokeLinecap="round" />
          <circle cx="71" cy="45" r="4" fill="#f0a72c" />
        </motion.g>
      </svg>
      <h3>{title}</h3>
      {description && <p>{description}</p>}
      {action}
    </motion.div>
  )
}

export function InlineLoader({ text = '加载中' }: { text?: string }) {
  return (
    <div className="row" style={{ gap: 10, padding: '24px 4px', color: 'var(--ink-3)', fontSize: 13 }}>
      <span className="btn__spinner" style={{ color: 'var(--jade)' }} />
      {text}
    </div>
  )
}

export { Button }
