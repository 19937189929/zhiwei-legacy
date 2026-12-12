import { useState } from 'react'
import { motion } from 'framer-motion'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Link } from 'react-router-dom'
import { toast } from 'sonner'
import { AlertTriangle, CheckCircle2, ClipboardCheck, ClipboardList, Clock3, PlayCircle, ScanSearch, XCircle } from 'lucide-react'
import { PageHeader } from '@/components/layout/PageHeader'
import { Button } from '@/components/ui/Button'
import { Modal } from '@/components/ui/Modal'
import { Field, Textarea } from '@/components/ui/Field'
import { Badge } from '@/components/ui/Badge'
import { Segmented } from '@/components/ui/Segmented'
import { EmptyState, Pagination, SkeletonRows } from '@/components/ui/Feedback'
import { lifecycleApi } from '@/lib/api'
import { ApiError } from '@/lib/http'
import { formatDate, formatDateTime } from '@/lib/format'
import { useAuthzStore, useCan } from '@/store/authz'
import type { RevisionTask, TaskStatus } from '@/lib/types'

const PAGE_SIZE = 12

type StatusFilter = 'ACTIVE' | 'OPEN' | 'IN_PROGRESS' | 'DONE' | 'CLOSED' | 'ALL'

const STATUS_OPTIONS: { value: StatusFilter; label: string }[] = [
  { value: 'ACTIVE', label: '待处理' },
  { value: 'DONE', label: '已完成' },
  { value: 'CLOSED', label: '已关闭' },
  { value: 'ALL', label: '全部' },
]

const REASON_LABEL: Record<string, string> = {
  NEGATIVE_FEEDBACK: '差评率高',
  EXPIRING: '即将过期',
  EXPIRED: '已过期',
  KNOWLEDGE_GAP: '知识缺口',
}

/** 扫描结果各项的含义（后端返回 negative / expiring / expired / escalated）。 */
const SCAN_LABEL: Record<string, string> = {
  negative: '差评任务',
  expiring: '即将过期',
  expired: '已过期',
  escalated: '超期升级',
}

const STATUS_META: Record<TaskStatus, { label: string; tone: 'pending' | 'info' | 'ready' | 'neutral' }> = {
  OPEN: { label: '待处理', tone: 'pending' },
  IN_PROGRESS: { label: '处理中', tone: 'info' },
  DONE: { label: '已完成', tone: 'ready' },
  CLOSED: { label: '已关闭', tone: 'neutral' },
}

type Action = { task: RevisionTask; status: 'DONE' | 'CLOSED' }

/**
 * 修订任务列表。mine=true 是工作台的"我的任务"（只看分配给自己的），
 * 否则是控制台视角（按数据范围看全部，可手动触发一轮扫描）。
 */
function TaskBoard({ mine }: { mine: boolean }) {
  const queryClient = useQueryClient()
  const can = useCan()
  const myId = useAuthzStore((state) => state.me?.user.id)
  const canHandle = can('console:task:handle')
  const [filter, setFilter] = useState<StatusFilter>('ACTIVE')
  const [page, setPage] = useState(1)
  const [action, setAction] = useState<Action | null>(null)
  const [resolution, setResolution] = useState('')

  // "待处理" = OPEN + IN_PROGRESS，由后端按 ACTIVE 筛选（不能先分页再在前端过滤）
  const status = filter === 'ALL' ? undefined : filter
  const query = useQuery({
    queryKey: ['lifecycle', 'tasks', mine, filter, page],
    queryFn: () => (mine ? lifecycleApi.myTasks : lifecycleApi.tasks)({ page, size: PAGE_SIZE, status }),
    placeholderData: (previous) => previous,
  })
  const records = query.data?.records ?? []

  const onError = (error: unknown) => toast.error(error instanceof ApiError ? error.message : '操作失败')
  const invalidate = () => queryClient.invalidateQueries({ queryKey: ['lifecycle'] })

  const transition = useMutation({
    mutationFn: ({ task, status, note }: { task: RevisionTask; status: 'IN_PROGRESS' | 'DONE' | 'CLOSED'; note?: string }) =>
      lifecycleApi.transition(task.id, status, note),
    onSuccess: (_, { status }) => {
      toast.success(status === 'IN_PROGRESS' ? '已开始处理' : status === 'DONE' ? '任务已完成' : '任务已关闭')
      setAction(null)
      invalidate()
    },
    onError,
  })

  const scan = useMutation({
    mutationFn: lifecycleApi.scan,
    onSuccess: (result) => {
      if (!Object.keys(result).length) {
        toast.info('另一轮扫描正在进行，请稍后再试')
      } else {
        const parts = Object.entries(SCAN_LABEL).filter(([key]) => result[key]).map(([key, label]) => `${label} ${result[key]}`)
        toast.success(parts.length ? `扫描完成：${parts.join('，')}` : '扫描完成，没有新任务')
      }
      invalidate()
    },
    onError,
  })

  const operable = (task: RevisionTask) => task.assigneeId === myId || canHandle

  return (
    <>
      <PageHeader
        eyebrow={mine ? '工作台' : '知识运营'}
        icon={mine ? <ClipboardList /> : <ClipboardCheck />}
        title={mine ? '我的任务' : '修订任务'}
        actions={!mine && canHandle ? (
          <Button icon={<ScanSearch />} loading={scan.isPending} onClick={() => scan.mutate()}>立即扫描</Button>
        ) : undefined}
      />

      <section className="card card--pad">
        <div className="toolbar">
          <div className="toolbar__left">
            <Segmented value={filter} onChange={(value) => { setFilter(value); setPage(1) }} options={STATUS_OPTIONS} ariaLabel="任务状态" />
          </div>
        </div>

        {query.isLoading ? (
          <SkeletonRows rows={5} />
        ) : records.length === 0 ? (
          <EmptyState title={filter === 'ACTIVE' ? '没有待处理的任务' : '没有任务'} description={filter === 'ACTIVE' ? '知识库状态良好。' : undefined} />
        ) : (
          <>
            <div className="table-wrap">
              <table className="table">
                <thead>
                  <tr>
                    <th>任务</th>
                    <th>原因</th>
                    {!mine && <th>负责人</th>}
                    <th>状态</th>
                    <th>期限</th>
                    <th style={{ width: 200 }} />
                  </tr>
                </thead>
                <motion.tbody initial="initial" animate="enter" variants={{ enter: { transition: { staggerChildren: 0.03 } } }}>
                  {records.map((task) => {
                    const meta = STATUS_META[task.status] ?? STATUS_META.OPEN
                    const active = task.status === 'OPEN' || task.status === 'IN_PROGRESS'
                    return (
                      <motion.tr key={task.id} variants={{ initial: { opacity: 0, y: 4 }, enter: { opacity: 1, y: 0 } }}>
                        <td>
                          <div className="cell-title">{task.title}</div>
                          <div className="cell-sub">
                            <Link to={`/app/knowledge/${task.kbId}`}>{task.kbName ?? '知识库'}</Link>
                            {task.detail && <> · {task.detail}</>}
                          </div>
                          {task.resolution && <div className="cell-sub">处理说明：{task.resolution}</div>}
                        </td>
                        <td><Badge tone={task.reason === 'EXPIRED' || task.reason === 'NEGATIVE_FEEDBACK' ? 'failed' : 'info'}>{REASON_LABEL[task.reason] ?? task.reason}</Badge></td>
                        {!mine && (
                          <td>
                            {task.assigneeName ?? <span className="faint">—</span>}
                            {task.escalated && <div className="cell-sub" style={{ color: 'var(--amber-ink)' }}>已升级给部门负责人</div>}
                          </td>
                        )}
                        <td><Badge tone={meta.tone}><span className="badge__dot" />{meta.label}</Badge></td>
                        <td>
                          {active && task.dueAt ? (
                            task.overdue ? (
                              <Badge tone="failed"><AlertTriangle style={{ width: 12, height: 12 }} />已超期</Badge>
                            ) : (
                              <span className="num faint" style={{ display: 'inline-flex', alignItems: 'center', gap: 4, whiteSpace: 'nowrap' }}><Clock3 style={{ width: 12, height: 12 }} />{formatDate(task.dueAt)}</span>
                            )
                          ) : task.finishedAt ? (
                            <span className="faint">{formatDateTime(task.finishedAt)}</span>
                          ) : <span className="faint">—</span>}
                        </td>
                        <td>
                          <div className="cell-actions">
                            {active && operable(task) && (
                              <>
                                {task.status === 'OPEN' && (
                                  <Button variant="ghost" size="sm" icon={<PlayCircle />} loading={transition.isPending && transition.variables?.task.id === task.id}
                                    onClick={() => transition.mutate({ task, status: 'IN_PROGRESS' })}>开始</Button>
                                )}
                                <Button variant="ghost" size="sm" icon={<CheckCircle2 />} onClick={() => { setResolution(''); setAction({ task, status: 'DONE' }) }}>完成</Button>
                                <Button variant="ghost" size="sm" icon={<XCircle />} onClick={() => { setResolution(''); setAction({ task, status: 'CLOSED' }) }}>关闭</Button>
                              </>
                            )}
                          </div>
                        </td>
                      </motion.tr>
                    )
                  })}
                </motion.tbody>
              </table>
            </div>
            <Pagination page={page} size={PAGE_SIZE} total={query.data?.total ?? 0} onChange={setPage} />
          </>
        )}
      </section>

      <Modal
        open={!!action}
        onOpenChange={(open) => !open && setAction(null)}
        title={action?.status === 'DONE' ? '完成任务' : '关闭任务'}
        description={action?.task.title}
        icon={action?.status === 'DONE' ? <CheckCircle2 /> : <XCircle />}
        footer={
          <>
            <Button variant="ghost" onClick={() => setAction(null)}>取消</Button>
            <Button
              variant="primary"
              loading={transition.isPending}
              disabled={action?.status === 'CLOSED' && !resolution.trim()}
              onClick={() => action && transition.mutate({ task: action.task, status: action.status, note: resolution.trim() || undefined })}
            >
              确认
            </Button>
          </>
        }
      >
        <Field label="处理说明" hint={action?.status === 'CLOSED' ? '关闭需要说明原因' : '可选'} htmlFor="task-note">
          <Textarea id="task-note" rows={3} maxLength={500} value={resolution} onChange={(event) => setResolution(event.target.value)}
            placeholder={action?.status === 'DONE' ? '例如：已更新第三章报销标准' : '例如：差评来自理解偏差，文档内容无误'} />
        </Field>
      </Modal>
    </>
  )
}

export function AdminTasksPage() {
  return <TaskBoard mine={false} />
}

export function MyTasksPage() {
  return <TaskBoard mine />
}
