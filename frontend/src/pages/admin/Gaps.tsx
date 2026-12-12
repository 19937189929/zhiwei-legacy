import { useState } from 'react'
import { motion } from 'framer-motion'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Link } from 'react-router-dom'
import { toast } from 'sonner'
import { ClipboardPlus, EyeOff, SearchX, ThumbsDown } from 'lucide-react'
import { PageHeader } from '@/components/layout/PageHeader'
import { Button } from '@/components/ui/Button'
import { Badge } from '@/components/ui/Badge'
import { Segmented } from '@/components/ui/Segmented'
import { EmptyState, Pagination, SkeletonRows } from '@/components/ui/Feedback'
import { lifecycleApi } from '@/lib/api'
import { ApiError } from '@/lib/http'
import { formatDateTime } from '@/lib/format'
import { useCan } from '@/store/authz'

const PAGE_SIZE = 15

type GapFilter = 'OPEN' | 'TASKED' | 'IGNORED'

const FILTERS: { value: GapFilter; label: string }[] = [
  { value: 'OPEN', label: '待处理' },
  { value: 'TASKED', label: '已转任务' },
  { value: 'IGNORED', label: '已忽略' },
]

export function AdminGapsPage() {
  const queryClient = useQueryClient()
  const can = useCan()
  const canHandle = can('console:gap:handle')
  const [filter, setFilter] = useState<GapFilter>('OPEN')
  const [page, setPage] = useState(1)

  const query = useQuery({
    queryKey: ['lifecycle', 'gaps', filter, page],
    queryFn: () => lifecycleApi.gaps({ page, size: PAGE_SIZE, status: filter }),
    placeholderData: (previous) => previous,
  })
  const records = query.data?.records ?? []

  const onError = (error: unknown) => toast.error(error instanceof ApiError ? error.message : '操作失败')
  const invalidate = () => queryClient.invalidateQueries({ queryKey: ['lifecycle'] })

  const toTask = useMutation({
    mutationFn: (id: string) => lifecycleApi.gapToTask(id),
    onSuccess: () => { toast.success('已生成补充任务，分配给知识库负责人'); invalidate() },
    onError,
  })
  const ignore = useMutation({
    mutationFn: (id: string) => lifecycleApi.ignoreGap(id),
    onSuccess: () => { toast.success('已忽略'); invalidate() },
    onError,
  })

  return (
    <>
      <PageHeader
        eyebrow="知识运营"
        icon={<SearchX />}
        title="知识缺口"
      />

      <section className="card card--pad">
        <div className="toolbar">
          <div className="toolbar__left">
            <Segmented value={filter} onChange={(value) => { setFilter(value); setPage(1) }} options={FILTERS} ariaLabel="缺口状态" />
          </div>
        </div>

        {query.isLoading ? (
          <SkeletonRows rows={6} />
        ) : records.length === 0 ? (
          <EmptyState title={filter === 'OPEN' ? '暂时没有知识缺口' : '没有记录'} description={filter === 'OPEN' ? '用户的问题都能在知识库里找到依据。' : undefined} />
        ) : (
          <>
            <div className="table-wrap">
              <table className="table">
                <thead>
                  <tr>
                    <th>问题</th>
                    <th>知识库</th>
                    <th>来源</th>
                    <th className="right">被问次数</th>
                    <th className="right">最近一次</th>
                    <th style={{ width: 190 }} />
                  </tr>
                </thead>
                <motion.tbody initial="initial" animate="enter" variants={{ enter: { transition: { staggerChildren: 0.03 } } }}>
                  {records.map((gap) => (
                    <motion.tr key={gap.id} variants={{ initial: { opacity: 0, y: 4 }, enter: { opacity: 1, y: 0 } }}>
                      <td>
                        <div className="cell-title">{gap.question}</div>
                        <div className="cell-sub">首次 {formatDateTime(gap.firstAskedAt)}</div>
                      </td>
                      <td><Link to={`/app/knowledge/${gap.kbId}`}>{gap.kbName ?? gap.kbId}</Link></td>
                      <td>
                        {gap.reason === 'NEGATIVE'
                          ? <Badge tone="failed"><ThumbsDown style={{ width: 12, height: 12 }} />无引用被点踩</Badge>
                          : <Badge tone="info"><SearchX style={{ width: 12, height: 12 }} />未检索到</Badge>}
                      </td>
                      <td className="right num"><strong>{gap.askCount}</strong></td>
                      <td className="right faint">{formatDateTime(gap.lastAskedAt)}</td>
                      <td>
                        <div className="cell-actions">
                          {canHandle && gap.status === 'OPEN' && (
                            <>
                              <Button variant="ghost" size="sm" icon={<ClipboardPlus />} loading={toTask.isPending && toTask.variables === gap.id} onClick={() => toTask.mutate(gap.id)}>转任务</Button>
                              <Button variant="ghost" size="sm" icon={<EyeOff />} loading={ignore.isPending && ignore.variables === gap.id} onClick={() => ignore.mutate(gap.id)}>忽略</Button>
                            </>
                          )}
                          {gap.status === 'TASKED' && <Badge tone="ready">已生成任务</Badge>}
                        </div>
                      </td>
                    </motion.tr>
                  ))}
                </motion.tbody>
              </table>
            </div>
            <Pagination page={page} size={PAGE_SIZE} total={query.data?.total ?? 0} onChange={setPage} />
          </>
        )}
      </section>
    </>
  )
}
