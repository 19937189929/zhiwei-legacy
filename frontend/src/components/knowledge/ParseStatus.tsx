import { motion } from 'framer-motion'
import { StatusBadge } from '@/components/ui/Badge'
import type { DocumentSummary } from '@/lib/types'

/** 自动重试的总次数，与后端 MqConstants.MAX_INGEST_ATTEMPTS 一致。 */
const MAX_ATTEMPTS = 3
/** 超过这么久没有新的进度上报，提示"等待中"，避免进度条停在某一格让人以为卡死了还在动。 */
const STALE_MS = 20_000

/**
 * 文档的解析状态：排队 / 解析中显示进度条和当前阶段（下载、识别扫描页第几页、切分、向量化、写入），
 * 自动重试的间隙显示"等待第 n 次重试"，其余状态只显示状态徽标。
 */
export function ParseStatus({ doc }: { doc: DocumentSummary }) {
  const active = doc.status === 'PENDING' || doc.status === 'PROCESSING'
  if (!active) return <StatusBadge status={doc.status} />

  const progress = doc.progress
  const fresh = progress && Date.now() - progress.updatedAt < STALE_MS
  let detail: string
  let percent: number
  if (progress) {
    detail = fresh ? progress.detail || '解析中' : `${progress.detail || '解析中'}…`
    percent = progress.percent
  } else if (doc.status === 'PENDING' && doc.attempts > 0) {
    // 临时故障（下载超时等）的自动重试：失败原因显示在标题下方，这里说明还会再试
    detail = `等待第 ${doc.attempts + 1}/${MAX_ATTEMPTS} 次自动重试`
    percent = 0
  } else {
    detail = doc.status === 'PENDING' ? '排队中' : '解析中'
    percent = doc.status === 'PENDING' ? 0 : 3
  }

  return (
    <div className="parse-status">
      <StatusBadge status={doc.status} />
      <div className="parse-status__bar" role="progressbar" aria-valuenow={percent} aria-valuemin={0} aria-valuemax={100}>
        <motion.span initial={false} animate={{ width: `${Math.max(3, percent)}%` }} transition={{ ease: 'easeOut', duration: 0.4 }} />
      </div>
      <span className="parse-status__text">{detail}</span>
    </div>
  )
}
