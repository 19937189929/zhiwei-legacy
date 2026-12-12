import { useState } from 'react'
import { motion } from 'framer-motion'
import { useMutation, useQuery } from '@tanstack/react-query'
import { toast } from 'sonner'
import { DatabaseZap, FileStack, RefreshCcw, Search } from 'lucide-react'
import { PageHeader } from '@/components/layout/PageHeader'
import { Button } from '@/components/ui/Button'
import { Modal } from '@/components/ui/Modal'
import { Input } from '@/components/ui/Field'
import { Select } from '@/components/ui/Select'
import { Tip } from '@/components/ui/Controls'
import { FileIcon, StatusBadge } from '@/components/ui/Badge'
import { EmptyState, Pagination, SkeletonRows } from '@/components/ui/Feedback'
import { adminApi } from '@/lib/api'
import { ApiError } from '@/lib/http'
import { formatDateTime, formatNumber, formatSize } from '@/lib/format'
import { spring } from '@/lib/motion'
import { useDebounced } from '@/hooks/useUi'
import { usePermission } from '@/store/authz'

const STATUS_OPTIONS = [
  { value: '', label: '全部状态' },
  { value: 'READY', label: '可检索' },
  { value: 'PENDING', label: '排队中' },
  { value: 'PROCESSING', label: '解析中' },
  { value: 'FAILED', label: '失败' },
]

export function AdminDocumentsPage() {
  const [page, setPage] = useState(1)
  const [status, setStatus] = useState('')
  const [keyword, setKeyword] = useState('')
  const debounced = useDebounced(keyword)
  const [confirmAll, setConfirmAll] = useState(false)
  const [result, setResult] = useState<{ total: number; succeeded: number; failed: number } | null>(null)
  const canReindex = usePermission('console:document:reindex')

  const query = useQuery({
    queryKey: ['admin', 'documents', page, status, debounced],
    queryFn: () => adminApi.documents(page, 10, status || undefined, debounced || undefined),
    refetchInterval: (q) => ((q.state.data?.records ?? []).some((doc) => doc.status === 'PENDING' || doc.status === 'PROCESSING') ? 4000 : false),
  })

  const reindex = useMutation({
    mutationFn: (id: string) => adminApi.reindex(id),
    onSuccess: () => toast.success('索引已重建'),
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '重建失败'),
  })

  const reindexAll = useMutation({
    mutationFn: () => adminApi.reindexAll(),
    onSuccess: (data) => {
      setResult(data)
      toast.success(`重建完成：成功 ${data.succeeded}，失败 ${data.failed}`)
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '重建失败'),
  })

  const records = query.data?.records ?? []

  return (
    <>
      <PageHeader
        eyebrow="文档与索引"
        icon={<FileStack />}
        title="文档索引"
        actions={canReindex
          ? <Button variant="primary" icon={<DatabaseZap />} onClick={() => { setResult(null); setConfirmAll(true) }}>全量重建索引</Button>
          : undefined}
      />

      <section className="card card--pad">
        <div className="toolbar">
          <div className="toolbar__left">
            <div className="search-field">
              <Input icon={<Search />} value={keyword} onChange={(event) => { setKeyword(event.target.value); setPage(1) }} placeholder="按标题搜索" />
            </div>
            <Select value={status} onChange={(value) => { setStatus(value); setPage(1) }} options={STATUS_OPTIONS} ariaLabel="状态" />
          </div>
          <span className="faint" style={{ fontSize: 12.5 }}>共 {query.data?.total ?? 0} 份</span>
        </div>

        {query.isLoading ? (
          <SkeletonRows rows={5} />
        ) : records.length === 0 ? (
          <EmptyState title="没有匹配的文档" />
        ) : (
          <>
            <div className="table-wrap">
              <table className="table">
                <thead>
                  <tr>
                    <th>文档</th>
                    <th>知识库</th>
                    <th>状态</th>
                    <th className="right">片段</th>
                    <th className="right">大小</th>
                    <th className="right">重试</th>
                    <th className="right">上传时间</th>
                    {canReindex && <th style={{ width: 56 }} />}
                  </tr>
                </thead>
                <motion.tbody initial="initial" animate="enter" variants={{ enter: { transition: { staggerChildren: 0.035 } } }}>
                  {records.map((doc) => (
                    <motion.tr key={doc.id} variants={{ initial: { opacity: 0, y: 6 }, enter: { opacity: 1, y: 0 } }}>
                      <td>
                        <div className="cell-main">
                          <FileIcon type={doc.fileType} />
                          <div style={{ minWidth: 0 }}>
                            <div className="cell-title">{doc.title}</div>
                            <div className="cell-sub" style={doc.errorMessage ? { color: 'var(--rouge)' } : undefined}>
                              {doc.errorMessage || doc.fileName}
                            </div>
                          </div>
                        </div>
                      </td>
                      <td>{doc.knowledgeBaseName || '—'}</td>
                      <td><StatusBadge status={doc.status} /></td>
                      <td className="right num">{formatNumber(doc.chunkCount)}</td>
                      <td className="right num">{formatSize(doc.fileSize)}</td>
                      <td className="right num">{doc.attempts}</td>
                      <td className="right faint">{formatDateTime(doc.createdAt)}</td>
                      {canReindex && <td>
                        <div className="cell-actions">
                          <Tip content={doc.status === 'READY' ? '重建该文档索引' : '仅可检索的文档可以重建'}>
                            <span>
                              <Button
                                variant="ghost"
                                size="sm"
                                iconOnly
                                disabled={doc.status !== 'READY'}
                                loading={reindex.isPending && reindex.variables === doc.id}
                                icon={<RefreshCcw />}
                                onClick={() => reindex.mutate(doc.id)}
                              >
                                重建索引
                              </Button>
                            </span>
                          </Tip>
                        </div>
                      </td>}
                    </motion.tr>
                  ))}
                </motion.tbody>
              </table>
            </div>
            <Pagination page={page} size={10} total={query.data?.total ?? 0} onChange={setPage} />
          </>
        )}
      </section>

      <Modal
        open={confirmAll}
        onOpenChange={setConfirmAll}
        title="全量重建索引"
        description="期间检索不会中断。"
        icon={<DatabaseZap />}
        footer={
          result ? (
            <Button variant="primary" onClick={() => setConfirmAll(false)}>完成</Button>
          ) : (
            <>
              <Button variant="ghost" onClick={() => setConfirmAll(false)}>取消</Button>
              <Button variant="primary" loading={reindexAll.isPending} onClick={() => reindexAll.mutate()}>开始重建</Button>
            </>
          )
        }
      >
        {result ? (
          <motion.div style={{ display: 'grid', gridTemplateColumns: 'repeat(3, 1fr)', gap: 12 }} initial={{ opacity: 0, scale: 0.96 }} animate={{ opacity: 1, scale: 1 }} transition={spring.pop}>
            {[
              { label: '总数', value: result.total, color: 'var(--ink)' },
              { label: '成功', value: result.succeeded, color: 'var(--jade)' },
              { label: '失败', value: result.failed, color: 'var(--rouge)' },
            ].map((item) => (
              <div key={item.label} className="card" style={{ padding: 16, textAlign: 'center' }}>
                <div className="num" style={{ fontSize: 28, fontWeight: 760, color: item.color }}>{item.value}</div>
                <div className="faint" style={{ fontSize: 12 }}>{item.label}</div>
              </div>
            ))}
          </motion.div>
        ) : reindexAll.isPending ? (
          <div className="thinking"><span className="progress-dots" style={{ color: 'var(--jade)' }}><i /><i /><i /></span>正在并行重建，请稍候…</div>
        ) : null}
      </Modal>
    </>
  )
}
