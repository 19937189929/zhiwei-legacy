import { useState } from 'react'
import { motion } from 'framer-motion'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { toast } from 'sonner'
import { CalendarRange, Download, FileSpreadsheet, Play } from 'lucide-react'
import { PageHeader } from '@/components/layout/PageHeader'
import { Button } from '@/components/ui/Button'
import { Field, Input } from '@/components/ui/Field'
import { Segmented } from '@/components/ui/Segmented'
import { StatusBadge } from '@/components/ui/Badge'
import { EmptyState, Pagination, SkeletonRows } from '@/components/ui/Feedback'
import { adminApi } from '@/lib/api'
import { ApiError } from '@/lib/http'
import { formatDateTime } from '@/lib/format'
import { spring } from '@/lib/motion'
import { usePermission } from '@/store/authz'

function isoDate(offset = 0) {
  const date = new Date()
  date.setDate(date.getDate() + offset)
  return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, '0')}-${String(date.getDate()).padStart(2, '0')}`
}

type Preset = '7' | '30' | '90' | 'custom'

export function AdminExportsPage() {
  const queryClient = useQueryClient()
  const [page, setPage] = useState(1)
  const [preset, setPreset] = useState<Preset>('30')
  const [range, setRange] = useState({ start: isoDate(-29), end: isoDate() })
  const canCreate = usePermission('console:export:create')

  const choose = (value: Preset) => {
    setPreset(value)
    if (value !== 'custom') setRange({ start: isoDate(-(Number(value) - 1)), end: isoDate() })
  }

  const query = useQuery({
    queryKey: ['admin', 'exports', page],
    queryFn: () => adminApi.exports(page, 10),
    refetchInterval: (q) => ((q.state.data?.records ?? []).some((task) => task.status === 'PENDING' || task.status === 'RUNNING') ? 2000 : false),
  })

  const create = useMutation({
    mutationFn: () => adminApi.createExport(range.start, range.end),
    onSuccess: () => {
      toast.success('导出任务已提交，完成后可下载')
      queryClient.invalidateQueries({ queryKey: ['admin', 'exports'] })
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '提交失败'),
  })

  const records = query.data?.records ?? []

  return (
    <>
      <PageHeader
        eyebrow="数据导出"
        icon={<Download />}
        title="用量报表"
      />

      {canCreate && (
      <motion.section className="card card--pad" style={{ marginBottom: 18 }} initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={spring.soft}>
        <div className="card__head">
          <div>
            <div className="card__title"><CalendarRange />新建导出</div>
            
          </div>
        </div>
        <div style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'flex-end', gap: 16 }}>
          <div className="field">
            <div className="field__label">时间范围</div>
            <Segmented<Preset>
              value={preset}
              onChange={choose}
              options={[
                { value: '7', label: '近 7 天' },
                { value: '30', label: '近 30 天' },
                { value: '90', label: '近 90 天' },
                { value: 'custom', label: '自定义' },
              ]}
            />
          </div>
          <div style={{ width: 170 }}>
            <Field label="开始" htmlFor="ex-start">
              <Input id="ex-start" type="date" value={range.start} onChange={(event) => { setPreset('custom'); setRange({ ...range, start: event.target.value }) }} />
            </Field>
          </div>
          <div style={{ width: 170 }}>
            <Field label="结束" htmlFor="ex-end">
              <Input id="ex-end" type="date" value={range.end} onChange={(event) => { setPreset('custom'); setRange({ ...range, end: event.target.value }) }} />
            </Field>
          </div>
          <Button variant="primary" icon={<Play />} loading={create.isPending} onClick={() => create.mutate()} style={{ height: 44 }}>
            生成报表
          </Button>
        </div>
      </motion.section>
      )}

      <motion.section className="card card--pad" initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.08 }}>
        <div className="card__head"><div className="card__title"><FileSpreadsheet />导出记录</div></div>
        {query.isLoading ? (
          <SkeletonRows rows={4} />
        ) : records.length === 0 ? (
          <EmptyState title="还没有导出记录" description={canCreate ? '选择时间范围后点击“生成报表”。' : '有导出权限的同事生成报表后会出现在这里。'} />
        ) : (
          <>
            <div className="table-wrap">
              <table className="table">
                <thead>
                  <tr>
                    <th>任务</th>
                    <th>状态</th>
                    <th>创建时间</th>
                    <th>完成时间</th>
                    <th className="right">操作</th>
                  </tr>
                </thead>
                <motion.tbody initial="initial" animate="enter" variants={{ enter: { transition: { staggerChildren: 0.04 } } }}>
                  {records.map((task) => (
                    <motion.tr key={task.id} variants={{ initial: { opacity: 0, y: 6 }, enter: { opacity: 1, y: 0 } }}>
                      <td>
                        <div className="cell-main">
                          <span className="file-icon file-icon--md" style={{ background: 'linear-gradient(160deg,#4aa86f,#2b7a4d)' }}>CSV</span>
                          <div>
                            <div className="cell-title">用量报表</div>
                            <div className="cell-sub mono-cell">#{task.id}</div>
                          </div>
                        </div>
                      </td>
                      <td>
                        <StatusBadge status={task.status} />
                        {task.errorMessage && <div className="cell-sub" style={{ color: 'var(--rouge)' }}>{task.errorMessage}</div>}
                      </td>
                      <td className="faint">{formatDateTime(task.createdAt)}</td>
                      <td className="faint">{formatDateTime(task.finishedAt)}</td>
                      <td>
                        <div className="cell-actions">
                          <Button size="sm" icon={<Download />} disabled={task.status !== 'DONE'} onClick={() => void adminApi.downloadExport(task.id)}>
                            下载
                          </Button>
                        </div>
                      </td>
                    </motion.tr>
                  ))}
                </motion.tbody>
              </table>
            </div>
            <Pagination page={page} size={10} total={query.data?.total ?? 0} onChange={setPage} />
          </>
        )}
      </motion.section>
    </>
  )
}
