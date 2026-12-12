import { useState } from 'react'
import { AnimatePresence, motion } from 'framer-motion'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { toast } from 'sonner'
import { Bot, CheckCircle2, MessageCircleQuestion, MessageSquareText, ThumbsDown, ThumbsUp } from 'lucide-react'
import { PageHeader } from '@/components/layout/PageHeader'
import { Button } from '@/components/ui/Button'
import { Modal } from '@/components/ui/Modal'
import { Textarea } from '@/components/ui/Field'
import { Segmented } from '@/components/ui/Segmented'
import { Badge } from '@/components/ui/Badge'
import { EmptyState, Pagination, SkeletonRows } from '@/components/ui/Feedback'
import { adminApi } from '@/lib/api'
import { ApiError } from '@/lib/http'
import { formatDateTime, initialOf } from '@/lib/format'
import { spring } from '@/lib/motion'
import type { Feedback } from '@/lib/types'
import { usePermission } from '@/store/authz'

type Filter = 'open' | 'handled' | 'all'

const NOTES = ['已补充知识库文档', '属于模型能力边界', '已调整提示词', '用户问题超出知识库范围']

export function AdminFeedbackPage() {
  const queryClient = useQueryClient()
  const [filter, setFilter] = useState<Filter>('open')
  const [page, setPage] = useState(1)
  const [active, setActive] = useState<Feedback | null>(null)
  const [note, setNote] = useState('')
  const canHandle = usePermission('console:feedback:handle')

  const query = useQuery({
    queryKey: ['admin', 'feedback', filter, page],
    queryFn: () => adminApi.feedback(page, 8, filter === 'all' ? undefined : filter === 'handled'),
  })

  const handle = useMutation({
    mutationFn: () => adminApi.handleFeedback(active!.id, note.trim()),
    onSuccess: () => {
      toast.success('已标记为处理完成')
      setActive(null)
      queryClient.invalidateQueries({ queryKey: ['admin', 'feedback'] })
      queryClient.invalidateQueries({ queryKey: ['admin', 'dashboard'] })
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '处理失败'),
  })

  const records = query.data?.records ?? []

  return (
    <>
      <PageHeader
        eyebrow="用户反馈"
        icon={<MessageSquareText />}
        title="反馈处理"
        actions={
          <Segmented<Filter>
            value={filter}
            onChange={(value) => { setFilter(value); setPage(1) }}
            options={[
              { value: 'open', label: '待处理' },
              { value: 'handled', label: '已处理' },
              { value: 'all', label: '全部' },
            ]}
          />
        }
      />

      {query.isLoading ? (
        <div className="card card--pad"><SkeletonRows rows={4} /></div>
      ) : records.length === 0 ? (
        <div className="card">
          <EmptyState title={filter === 'open' ? '没有待处理的反馈' : '暂无反馈'} description="用户标记回答后会出现在这里。" />
        </div>
      ) : (
        <div className="stack">
          <AnimatePresence mode="popLayout">
            {records.map((item, index) => (
              <motion.article
                key={item.id}
                layout
                className="card feedback-card"
                initial={{ opacity: 0, y: 12 }}
                animate={{ opacity: 1, y: 0 }}
                exit={{ opacity: 0, x: 30 }}
                transition={{ ...spring.soft, delay: Math.min(index, 6) * 0.04 }}
              >
                <div className="feedback-card__head">
                  <span className="avatar" style={{ width: 28, height: 28, borderRadius: 9, fontSize: 12 }}>{initialOf(item.username)}</span>
                  <strong style={{ color: 'var(--ink)' }}>{item.username || item.userId}</strong>
                  <span>{formatDateTime(item.createdAt)}</span>
                  <span style={{ marginLeft: 'auto', display: 'flex', gap: 8 }}>
                    {item.rating === 1
                      ? <Badge tone="ready"><ThumbsUp style={{ width: 12, height: 12 }} />有帮助</Badge>
                      : <Badge tone="failed"><ThumbsDown style={{ width: 12, height: 12 }} />没帮助</Badge>}
                    {item.handled ? <Badge tone="info">已处理</Badge> : <Badge tone="pending"><span className="badge__dot" />待处理</Badge>}
                  </span>
                </div>
                <div className="feedback-card__q"><MessageCircleQuestion />{item.question || '（未记录问题）'}</div>
                <div className="feedback-card__a"><Bot /><p>{item.answerPreview || '（无回答快照）'}</p></div>
                {item.comment && <div className="feedback-card__note">用户补充：{item.comment}</div>}
                {item.handleNote && (
                  <div className="feedback-card__note" style={{ background: 'var(--jade-mist)', color: 'var(--jade-strong)' }}>
                    处理备注：{item.handleNote}
                  </div>
                )}
                <div className="feedback-card__foot">
                  <Button
                    size="sm"
                    variant={item.handled || !canHandle ? 'ghost' : 'primary'}
                    icon={<CheckCircle2 />}
                    onClick={() => { setActive(item); setNote(item.handleNote ?? '') }}
                  >
                    {!canHandle ? '查看详情' : item.handled ? '查看与修改' : '处理'}
                  </Button>
                </div>
              </motion.article>
            ))}
          </AnimatePresence>
          <Pagination page={page} size={8} total={query.data?.total ?? 0} onChange={setPage} />
        </div>
      )}

      <Modal
        open={!!active}
        onOpenChange={(open) => !open && setActive(null)}
        variant="sheet"
        title={canHandle ? '处理反馈' : '反馈详情'}
        description={active ? `${active.username || active.userId} · ${formatDateTime(active.createdAt)}` : ''}
        icon={<CheckCircle2 />}
        footer={
          canHandle ? (
            <>
              <Button variant="ghost" onClick={() => setActive(null)}>取消</Button>
              <Button variant="primary" loading={handle.isPending} onClick={() => handle.mutate()}>标记已处理</Button>
            </>
          ) : (
            <Button variant="ghost" onClick={() => setActive(null)}>关闭</Button>
          )
        }
      >
        {active && (
          <dl className="detail-list">
            <div><dt>用户问题</dt><dd>{active.question || '—'}</dd></div>
            <div><dt>回答快照</dt><dd>{active.answerPreview || '—'}</dd></div>
            <div><dt>用户补充</dt><dd>{active.comment || '—'}</dd></div>
            {!canHandle ? (
              <div><dt>处理备注</dt><dd>{active.handleNote || '—'}</dd></div>
            ) : (
            <div>
              <dt>处理备注</dt>
              <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6, marginBottom: 10 }}>
                {NOTES.map((preset) => (
                  <button
                    key={preset}
                    type="button"
                    className={`badge ${note === preset ? 'badge--ready' : 'badge--neutral'}`}
                    style={{ height: 28, cursor: 'pointer' }}
                    onClick={() => setNote(preset)}
                  >
                    {preset}
                  </button>
                ))}
              </div>
              <Textarea value={note} onChange={(event) => setNote(event.target.value)} maxLength={500} placeholder="记录处理方式，便于复盘" />
            </div>
            )}
          </dl>
        )}
      </Modal>
    </>
  )
}
