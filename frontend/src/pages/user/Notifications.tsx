import { useState } from 'react'
import { AnimatePresence, motion } from 'framer-motion'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { toast } from 'sonner'
import { Bell, CheckCheck, CircleAlert, CircleCheck } from 'lucide-react'
import { PageHeader } from '@/components/layout/PageHeader'
import { Button } from '@/components/ui/Button'
import { Segmented } from '@/components/ui/Segmented'
import { EmptyState, Pagination, SkeletonRows } from '@/components/ui/Feedback'
import { noticeApi } from '@/lib/api'
import { formatDateTime } from '@/lib/format'
import { spring } from '@/lib/motion'

type Filter = 'all' | 'unread'

export function NotificationsPage() {
  const queryClient = useQueryClient()
  const [page, setPage] = useState(1)
  const [filter, setFilter] = useState<Filter>('all')

  // 未读筛选交给后端：对分页结果再过滤会让条数、总数、页码对不上
  const listQuery = useQuery({ queryKey: ['notices', page, filter], queryFn: () => noticeApi.page(page, 12, filter === 'unread') })
  const unreadQuery = useQuery({ queryKey: ['notices', 'unread'], queryFn: noticeApi.unreadCount })

  const refresh = () => queryClient.invalidateQueries({ queryKey: ['notices'] })

  const readMutation = useMutation({ mutationFn: (id: string) => noticeApi.read(id), onSuccess: refresh })
  const readAllMutation = useMutation({
    mutationFn: () => noticeApi.readAll(),
    onSuccess: () => {
      toast.success('全部标为已读')
      refresh()
    },
  })

  const records = listQuery.data?.records ?? []

  return (
    <>
      <PageHeader
        eyebrow="通知中心"
        icon={<Bell />}
        title="通知"
        actions={
          <>
            <Segmented<Filter>
              value={filter}
              onChange={(value) => { setFilter(value); setPage(1) }}
              options={[
                { value: 'all', label: '全部' },
                { value: 'unread', label: `未读 ${unreadQuery.data ?? 0}` },
              ]}
            />
            <Button icon={<CheckCheck />} disabled={!unreadQuery.data} loading={readAllMutation.isPending} onClick={() => readAllMutation.mutate()}>
              全部已读
            </Button>
          </>
        }
      />

      <section className="card card--pad">
        {listQuery.isLoading ? (
          <SkeletonRows rows={4} />
        ) : records.length === 0 ? (
          <EmptyState title={filter === 'unread' ? '没有未读通知' : '暂时没有通知'} description="上传文档后，解析结果会出现在这里。" />
        ) : (
          <div className="notice-list">
            <AnimatePresence initial={false}>
              {records.map((notice, index) => {
                const failed = notice.title.includes('失败')
                return (
                  <motion.div
                    key={notice.id}
                    layout
                    className="notice"
                    initial={{ opacity: 0, y: 10 }}
                    animate={{ opacity: 1, y: 0 }}
                    exit={{ opacity: 0, x: 20 }}
                    transition={{ ...spring.soft, delay: Math.min(index, 6) * 0.04 }}
                  >
                    <span className={`notice__icon ${failed ? 'notice__icon--bad' : 'notice__icon--ok'}`}>
                      {failed ? <CircleAlert /> : <CircleCheck />}
                    </span>
                    <div className="notice__body">
                      <div className="notice__title">
                        {notice.title}
                        {!notice.read && <motion.span className="notice__unread" layoutId={`unread-${notice.id}`} />}
                      </div>
                      <div className="notice__text">{notice.content}</div>
                      <div className="notice__time">{formatDateTime(notice.createdAt)}</div>
                    </div>
                    {!notice.read && (
                      <Button variant="ghost" size="sm" onClick={() => readMutation.mutate(notice.id)}>标为已读</Button>
                    )}
                  </motion.div>
                )
              })}
            </AnimatePresence>
          </div>
        )}
        {(listQuery.data?.total ?? 0) > 12 && (
          <Pagination page={page} size={12} total={listQuery.data?.total ?? 0} onChange={setPage} />
        )}
      </section>
    </>
  )
}
