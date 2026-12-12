import { useState } from 'react'
import { motion } from 'framer-motion'
import { useQuery } from '@tanstack/react-query'
import { Globe, ScrollText } from 'lucide-react'
import { PageHeader } from '@/components/layout/PageHeader'
import { Badge } from '@/components/ui/Badge'
import { Tip } from '@/components/ui/Controls'
import { EmptyState, Pagination, SkeletonRows } from '@/components/ui/Feedback'
import { adminApi } from '@/lib/api'
import { formatDateTime, initialOf, truncate } from '@/lib/format'

export function AdminLogsPage() {
  const [page, setPage] = useState(1)
  const query = useQuery({ queryKey: ['admin', 'logs', page], queryFn: () => adminApi.logs(page, 12) })
  const records = query.data?.records ?? []

  return (
    <>
      <PageHeader
        eyebrow="审计"
        icon={<ScrollText />}
        title="操作日志"
      />
      <section className="card card--pad">
        {query.isLoading ? (
          <SkeletonRows rows={5} />
        ) : records.length === 0 ? (
          <EmptyState title="还没有操作记录" />
        ) : (
          <>
            <div className="table-wrap">
              <table className="table">
                <thead>
                  <tr>
                    <th>时间</th>
                    <th>操作人</th>
                    <th>动作</th>
                    <th>接口</th>
                    <th>参数摘要</th>
                    <th className="right">来源</th>
                  </tr>
                </thead>
                <motion.tbody initial="initial" animate="enter" variants={{ enter: { transition: { staggerChildren: 0.03 } } }}>
                  {records.map((log) => (
                    <motion.tr key={log.id} variants={{ initial: { opacity: 0, y: 6 }, enter: { opacity: 1, y: 0 } }}>
                      <td className="faint" style={{ whiteSpace: 'nowrap' }}>{formatDateTime(log.createdAt)}</td>
                      <td>
                        <div className="user-cell">
                          <span className="avatar" style={{ width: 28, height: 28, borderRadius: 9, fontSize: 12 }}>{initialOf(log.operatorName)}</span>
                          {log.operatorName || '—'}
                        </div>
                      </td>
                      <td><Badge tone="info">{log.action}</Badge></td>
                      <td className="mono-cell">{log.target || '—'}</td>
                      <td className="mono-cell" style={{ maxWidth: 360 }}>
                        <Tip content={<span style={{ maxWidth: 420, display: 'block', wordBreak: 'break-all' }}>{log.detail}</span>}>
                          <span style={{ cursor: 'help' }}>{truncate(log.detail || '—', 48)}</span>
                        </Tip>
                      </td>
                      <td className="right mono-cell"><Globe style={{ width: 12, height: 12, display: 'inline', verticalAlign: -2, marginRight: 4 }} />{log.ip || '—'}</td>
                    </motion.tr>
                  ))}
                </motion.tbody>
              </table>
            </div>
            <Pagination page={page} size={12} total={query.data?.total ?? 0} onChange={setPage} />
          </>
        )}
      </section>
    </>
  )
}
