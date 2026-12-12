import { motion } from 'framer-motion'
import { formatPercent } from '@/lib/format'

/** 用量条：limit 为 0 / 空表示不限，此时只显示已用量；90% 以上转红、70% 以上转琥珀。 */
export function UsageBar({ used, limit, format }: { used: number; limit?: number | null; format: (value: number) => string }) {
  const percent = limit ? formatPercent(used, limit) : 0
  const color = percent >= 90 ? 'var(--rouge)' : percent >= 70 ? 'var(--amber)' : 'var(--jade)'
  return (
    <div className="usage-bar">
      <div className="usage-bar__track">
        <motion.span
          initial={{ width: 0 }}
          animate={{ width: limit ? `${Math.max(2, percent)}%` : '0%' }}
          transition={{ duration: 0.9, ease: [0.16, 1, 0.3, 1] }}
          style={{ background: color }}
        />
      </div>
      <div className="usage-bar__text">
        <span className="num">{format(used)} / {limit ? format(limit) : '不限'}</span>
        {!!limit && <span className="num">{percent}%</span>}
      </div>
    </div>
  )
}
