import { useEffect, useRef, useState } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { AnimatePresence, motion } from 'framer-motion'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { toast } from 'sonner'
import { ArrowLeft, CalendarClock, CloudUpload, Download, Eye, FilePlus2, History, KeyRound, Lock, MessageSquarePlus, MoreHorizontal, RotateCcw, Search, Share2, ShieldCheck, Trash2 } from 'lucide-react'
import { Button } from '@/components/ui/Button'
import { Modal } from '@/components/ui/Modal'
import { Field, Input } from '@/components/ui/Field'
import { Segmented } from '@/components/ui/Segmented'
import { Select } from '@/components/ui/Select'
import { DropdownMenu, type MenuAction } from '@/components/ui/DropdownMenu'
import { ShareDialog, VisibilityBadge } from '@/components/knowledge/Sharing'
import { ParseStatus } from '@/components/knowledge/ParseStatus'
import { EmptyState, Pagination, SkeletonRows } from '@/components/ui/Feedback'
import { Badge, FileIcon, StatusBadge } from '@/components/ui/Badge'
import { Donut } from '@/components/charts/Charts'
import { documentApi, knowledgeApi } from '@/lib/api'
import { ApiError } from '@/lib/http'
import { formatDate, formatDateTime, formatNumber, formatSize, isExpired } from '@/lib/format'
import { spring } from '@/lib/motion'
import { useDebounced } from '@/hooks/useUi'
import { useAuthzStore, useCan } from '@/store/authz'
import type { DocumentSummary, SecurityLevel } from '@/lib/types'

const ALLOWED = ['pdf', 'docx', 'md', 'txt']
const MAX_BYTES = 20 * 1024 * 1024

interface UploadTask {
  id: string
  name: string
  progress: number
  state: 'uploading' | 'done' | 'error'
}

const STATUS_OPTIONS = [
  { value: '', label: '全部状态' },
  { value: 'READY', label: '可检索' },
  { value: 'PENDING', label: '排队中' },
  { value: 'PROCESSING', label: '解析中' },
  { value: 'FAILED', label: '失败' },
  { value: 'SUPERSEDED', label: '已被取代' },
]

const LEVELS: { value: SecurityLevel; label: string; hint: string }[] = [
  { value: 1, label: '公开', hint: '能看到知识库的人都能检索、引用' },
  { value: 2, label: '内部', hint: '默认密级，同上' },
  { value: 3, label: '机密', hint: '仅上传者与"可见机密"的角色可见；每次被引用、下载都会记审计日志' },
]

function levelLabel(level?: number | null): string {
  return LEVELS.find((item) => item.value === level)?.label ?? '内部'
}

/** 有效期在 30 天内到期。 */
function expiringSoon(value?: string | null): boolean {
  if (!value || isExpired(value)) return false
  return new Date(value).getTime() - Date.now() < 30 * 86_400_000
}

/** 文档名称旁的密级 / 版本 / 有效期标记。 */
function DocumentMarks({ doc }: { doc: DocumentSummary }) {
  return (
    <>
      {doc.securityLevel === 3 && <Badge tone="failed"><Lock style={{ width: 11, height: 11 }} />机密</Badge>}
      {doc.securityLevel === 1 && <Badge tone="info">公开</Badge>}
      {(doc.versionNo ?? 1) > 1 && <Badge tone="neutral">v{doc.versionNo}</Badge>}
      {isExpired(doc.expireAt) ? (
        <Badge tone="failed"><CalendarClock style={{ width: 11, height: 11 }} />已过期 · 不再用于回答</Badge>
      ) : expiringSoon(doc.expireAt) ? (
        <Badge tone="pending"><CalendarClock style={{ width: 11, height: 11 }} />{formatDate(doc.expireAt)} 到期</Badge>
      ) : null}
    </>
  )
}

export function KnowledgeDetailPage() {
  const { id = '' } = useParams()
  const navigate = useNavigate()
  const queryClient = useQueryClient()
  const inputRef = useRef<HTMLInputElement>(null)
  const [page, setPage] = useState(1)
  const [status, setStatus] = useState('')
  const [keyword, setKeyword] = useState('')
  const debounced = useDebounced(keyword)
  const [dragging, setDragging] = useState(false)
  const [uploads, setUploads] = useState<UploadTask[]>([])
  const [removing, setRemoving] = useState<DocumentSummary | null>(null)
  const [sharing, setSharing] = useState(false)
  const can = useCan()
  const me = useAuthzStore((state) => state.me)
  // 只能把文档设为自己可见范围内的密级（后端同样校验）
  const levelCap: SecurityLevel = me?.superAdmin ? 3 : (me?.maxSecurityLevel ?? 2)
  const levelOptions = LEVELS.filter((item) => item.value <= levelCap).map((item) => ({ value: String(item.value), label: item.label }))
  const [uploadLevel, setUploadLevel] = useState<SecurityLevel>(2)
  const [uploadExpire, setUploadExpire] = useState('')
  const versionInputRef = useRef<HTMLInputElement>(null)
  const [replacing, setReplacing] = useState<DocumentSummary | null>(null)
  const [classifying, setClassifying] = useState<DocumentSummary | null>(null)
  const [classifyLevel, setClassifyLevel] = useState<SecurityLevel>(2)
  const [expiring, setExpiring] = useState<DocumentSummary | null>(null)
  const [expireInput, setExpireInput] = useState('')
  const [history, setHistory] = useState<DocumentSummary | null>(null)
  // 重新解析 PDF 时的弹窗：可以填写打开密码
  const [retrying, setRetrying] = useState<DocumentSummary | null>(null)
  const [retryPassword, setRetryPassword] = useState('')

  const baseQuery = useQuery({ queryKey: ['knowledge-base', id], queryFn: () => knowledgeApi.get(id), enabled: !!id })
  const docsQuery = useQuery({
    queryKey: ['documents', id, page, status, debounced],
    queryFn: () => documentApi.list({ page, size: 8, kbId: id, status: status || undefined, keyword: debounced || undefined }),
    enabled: !!id,
    refetchInterval: (query) =>
      (query.state.data?.records ?? []).some((doc) => doc.status === 'PENDING' || doc.status === 'PROCESSING') ? 2500 : false,
  })
  const allDocsQuery = useQuery({
    queryKey: ['documents', id, 'all'],
    queryFn: () => documentApi.list({ page: 1, size: 100, kbId: id }),
    enabled: !!id,
    refetchInterval: (query) =>
      (query.state.data?.records ?? []).some((doc) => doc.status === 'PENDING' || doc.status === 'PROCESSING') ? 2500 : 5000,
  })

  // 解析有了结果时提示一次：重新解析、上传后不用盯着列表看它什么时候变色
  const lastStatus = useRef<Map<string, string> | null>(null)
  useEffect(() => {
    const docs = allDocsQuery.data?.records
    if (!docs) return
    const previous = lastStatus.current
    if (previous) {
      for (const doc of docs) {
        const before = previous.get(doc.id)
        if (before !== 'PENDING' && before !== 'PROCESSING') continue
        if (doc.status === 'READY') toast.success(`《${doc.title}》解析完成，切分为 ${doc.chunkCount} 个片段`)
        if (doc.status === 'FAILED') toast.error(`《${doc.title}》解析失败：${doc.errorMessage ?? '未知原因'}`)
      }
    }
    lastStatus.current = new Map(docs.map((doc) => [doc.id, doc.status]))
  }, [allDocsQuery.data])

  const invalidate = () => {
    queryClient.invalidateQueries({ queryKey: ['documents'] })
    queryClient.invalidateQueries({ queryKey: ['knowledge-bases'] })
    queryClient.invalidateQueries({ queryKey: ['knowledge-base', id] })
  }

  const removeMutation = useMutation({
    mutationFn: (docId: string) => documentApi.remove(docId),
    onSuccess: () => {
      toast.success('文档已删除')
      setRemoving(null)
      invalidate()
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '删除失败'),
  })

  const retryMutation = useMutation({
    mutationFn: ({ docId, password }: { docId: string; password?: string }) => documentApi.retry(docId, password),
    onSuccess: () => {
      toast.success('已重新加入解析队列，可以在列表里看到进度')
      setRetrying(null)
      invalidate()
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '重试失败'),
  })

  const classifyMutation = useMutation({
    mutationFn: () => documentApi.setSecurityLevel(classifying!.id, classifyLevel),
    onSuccess: () => {
      toast.success(`已调整为“${levelLabel(classifyLevel)}”，检索与对话立即按新密级过滤`)
      setClassifying(null)
      invalidate()
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '调整失败'),
  })

  const expiryMutation = useMutation({
    mutationFn: () => documentApi.setExpiry(expiring!.id, expireInput ? `${expireInput}T23:59:59` : null),
    onSuccess: () => {
      toast.success(expireInput ? `有效期已设为 ${expireInput}` : '已设为长期有效')
      setExpiring(null)
      invalidate()
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '保存失败'),
  })

  const versionsQuery = useQuery({
    queryKey: ['documents', 'versions', history?.id],
    queryFn: () => documentApi.versions(history!.id),
    enabled: !!history,
  })

  /**
   * 上传。fetch 拿不到上传进度，这里用一个"渐近"进度条模拟等待感：
   * 请求未完成时最多走到 90%，完成后补满。文件本身很小时几乎是瞬间完成。
   */
  const upload = async (files: FileList | File[], replace?: DocumentSummary) => {
    for (const file of Array.from(files)) {
      const ext = file.name.split('.').pop()?.toLowerCase() ?? ''
      if (!ALLOWED.includes(ext)) {
        toast.error(`${file.name}：仅支持 PDF / DOCX / MD / TXT`)
        continue
      }
      if (file.size > MAX_BYTES) {
        toast.error(`${file.name}：文件超过 20MB`)
        continue
      }
      const taskId = `${file.name}-${Date.now()}`
      setUploads((current) => [...current, { id: taskId, name: file.name, progress: 8, state: 'uploading' }])
      const timer = window.setInterval(() => {
        setUploads((current) => current.map((task) =>
          task.id === taskId && task.state === 'uploading'
            ? { ...task, progress: Math.min(90, task.progress + (90 - task.progress) * 0.18) }
            : task))
      }, 120)
      try {
        // 新版本沿用旧版本的密级与有效期设置之外的参数：密级默认继承，有效期需要重新设置
        const result = await documentApi.upload(id, file, replace
          ? { replaceDocumentId: replace.id, securityLevel: replace.securityLevel }
          : { securityLevel: uploadLevel, expireAt: uploadExpire ? `${uploadExpire}T23:59:59` : undefined })
        setUploads((current) => current.map((task) => (task.id === taskId ? { ...task, progress: 100, state: 'done' } : task)))
        // 后端按内容 SHA-256 去重：同库已有相同内容时不会再占存储、也不会重复解析
        if (result.duplicated) {
          toast.info(`${file.name} 与已有文档内容相同，已直接复用`)
        } else {
          toast.success(replace
            ? `${file.name} 已作为《${replace.title}》的新版本进入解析队列，解析完成后自动替换旧版本`
            : `${file.name} 已进入解析队列`)
        }
      } catch (error) {
        setUploads((current) => current.map((task) => (task.id === taskId ? { ...task, state: 'error' } : task)))
        toast.error(error instanceof ApiError ? error.message : `${file.name} 上传失败`)
      } finally {
        window.clearInterval(timer)
        window.setTimeout(() => setUploads((current) => current.filter((task) => task.id !== taskId)), 1600)
      }
    }
    if (inputRef.current) inputRef.current.value = ''
    if (versionInputRef.current) versionInputRef.current.value = ''
    setReplacing(null)
    invalidate()
  }

  if (baseQuery.isError) {
    return (
      <div className="card">
        <EmptyState
          title="知识库不存在"
          description="它可能已被删除，或者不属于当前账号。"
          action={<Link to="/app/knowledge" className="btn btn--primary"><ArrowLeft />返回列表</Link>}
        />
      </div>
    )
  }

  const base = baseQuery.data
  // 写权限 = 按钮权限码 ∧ 后端判定的 editable（创建者，或数据范围覆盖其部门的管理者）
  const editable = base?.editable !== false
  const canUpload = editable && can('knowledge:document:upload')
  const canDeleteDoc = editable && can('knowledge:document:delete')
  const canDownload = can('knowledge:document:download')
  const canShare = editable && can('knowledge:base:share')
  const canAsk = can('chat:message:send')
  const canClassify = editable && can('knowledge:document:classify')
  const docActions = (doc: DocumentSummary): MenuAction[] => {
    const actions: MenuAction[] = []
    const current = doc.status !== 'SUPERSEDED'
    if (canDownload) actions.push({ label: '下载原文', icon: <Download />, onSelect: () => void documentApi.download(doc.id, doc.fileName) })
    actions.push({ label: '版本历史', icon: <History />, onSelect: () => setHistory(doc) })
    if (canUpload && doc.status === 'FAILED') {
      actions.push({
        label: doc.needsPassword ? '填写密码并重新解析' : '重新解析',
        icon: doc.needsPassword ? <KeyRound /> : <RotateCcw />,
        // PDF 可能设置了打开密码：先弹窗让用户选择是否填写；其他格式直接重新解析
        onSelect: () => (doc.fileType === 'pdf' ? (setRetrying(doc), setRetryPassword('')) : retryMutation.mutate({ docId: doc.id })),
      })
    }
    if (canUpload && current) {
      actions.push({
        label: '上传新版本', icon: <FilePlus2 />, separatorBefore: true,
        onSelect: () => { setReplacing(doc); window.setTimeout(() => versionInputRef.current?.click(), 0) },
      })
      actions.push({
        label: '设置有效期', icon: <CalendarClock />,
        onSelect: () => { setExpiring(doc); setExpireInput(doc.expireAt ? doc.expireAt.slice(0, 10) : '') },
      })
    }
    if (canClassify && current && (doc.securityLevel ?? 2) <= levelCap) {
      actions.push({ label: '调整密级', icon: <ShieldCheck />, onSelect: () => { setClassifying(doc); setClassifyLevel(doc.securityLevel ?? 2) } })
    }
    if (canDeleteDoc) actions.push({ label: '删除文档', icon: <Trash2 />, danger: true, separatorBefore: actions.length > 0, onSelect: () => setRemoving(doc) })
    return actions
  }
  const allDocs = allDocsQuery.data?.records ?? []
  const readyCount = allDocs.filter((doc) => doc.status === 'READY').length
  const pendingCount = allDocs.filter((doc) => doc.status === 'PENDING' || doc.status === 'PROCESSING').length
  const failedCount = allDocs.filter((doc) => doc.status === 'FAILED').length
  const chunkCount = allDocs.reduce((sum, doc) => sum + doc.chunkCount, 0)
  const charCount = allDocs.reduce((sum, doc) => sum + doc.charCount, 0)
  const records = docsQuery.data?.records ?? []

  return (
    <>
      <Link to="/app/knowledge" className="back-link"><ArrowLeft />全部知识库</Link>

      <motion.section className="card kb-hero" initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={spring.soft}>
        <div style={{ flex: 1, minWidth: 0 }}>
          <h1 style={{ fontSize: 'var(--t-hero)', letterSpacing: '-0.035em' }}>{base?.name ?? '…'}</h1>
          <div className="kb-card__tags" style={{ marginTop: 10 }}>
            {base && <VisibilityBadge value={base.visibility} />}
            {base?.mine === false && <span className="badge badge--info">共享给我</span>}
            {base && !editable && <span className="badge badge--neutral"><Eye style={{ width: 12, height: 12 }} />只读</span>}
            {base?.mine === false && (base.ownerName || base.deptName) && (
              <span className="faint" style={{ fontSize: 12.5 }}>来自 {[base.ownerName, base.deptName].filter(Boolean).join(' · ')}</span>
            )}
          </div>
          <p style={{ marginTop: 8, color: 'var(--ink-3)', maxWidth: '62ch' }}>{base?.description || '还没有描述。'}</p>
          <div className="kb-hero__meta">
            <div><strong className="num">{allDocs.length}</strong><span>文档</span></div>
            <div><strong className="num">{formatNumber(chunkCount)}</strong><span>检索片段</span></div>
            <div><strong className="num">{formatNumber(charCount)}</strong><span>正文字数</span></div>
            <div><strong>{formatDateTime(base?.updatedAt)}</strong><span>最近更新</span></div>
          </div>
          <div className="row" style={{ display: 'flex', gap: 10, marginTop: 22 }}>
            {canUpload && <Button variant="primary" icon={<CloudUpload />} onClick={() => inputRef.current?.click()}>上传文档</Button>}
            {canAsk && (
              <Button icon={<MessageSquarePlus />} onClick={() => navigate(`/app/chat?kb=${id}`)} disabled={readyCount === 0}>
                基于此库提问
              </Button>
            )}
            {canShare && base && <Button variant="ghost" icon={<Share2 />} onClick={() => setSharing(true)}>共享设置</Button>}
          </div>
        </div>
        <div style={{ display: 'flex', alignItems: 'center', gap: 22 }}>
          <Donut
            size={150}
            centerValue={`${allDocs.length ? Math.round((readyCount / allDocs.length) * 100) : 0}%`}
            centerLabel="可检索"
            data={[
              { name: '可检索', value: readyCount, color: '#1b6d65' },
              { name: '处理中', value: pendingCount, color: '#f0a72c' },
              { name: '失败', value: failedCount, color: '#d2425a' },
            ]}
          />
          <ul className="legend-list" style={{ minWidth: 120 }}>
            <li><i style={{ background: '#1b6d65' }} />可检索<strong>{readyCount}</strong></li>
            <li><i style={{ background: '#f0a72c' }} />处理中<strong>{pendingCount}</strong></li>
            <li><i style={{ background: '#d2425a' }} />失败<strong>{failedCount}</strong></li>
          </ul>
        </div>
      </motion.section>

      {canUpload && (
      <motion.label
        className={`dropzone${dragging ? ' is-drag' : ''}`}
        onDragOver={(event) => {
          event.preventDefault()
          setDragging(true)
        }}
        onDragLeave={() => setDragging(false)}
        onDrop={(event) => {
          event.preventDefault()
          setDragging(false)
          void upload(event.dataTransfer.files)
        }}
        animate={{ scale: dragging ? 1.01 : 1 }}
        transition={spring.pop}
      >
        <motion.span className="dropzone__icon" animate={{ y: dragging ? -4 : 0 }} transition={spring.bouncy}>
          <CloudUpload />
        </motion.span>
        <span>
          <strong>{dragging ? '松开即可上传' : '拖拽文件到这里，或点击选择'}</strong>
          <span>支持 PDF、DOCX、Markdown、TXT，单个不超过 20MB。上传后自动解析并建立索引。</span>
        </span>
        <input ref={inputRef} type="file" multiple accept=".pdf,.docx,.md,.txt" onChange={(event) => event.target.files && upload(event.target.files)} />
      </motion.label>
      )}

      {canUpload && (
        <div className="upload-options">
          <div className="upload-options__item">
            <span><ShieldCheck />密级</span>
            <Select value={String(uploadLevel)} onChange={(value) => setUploadLevel(Number(value) as SecurityLevel)} options={levelOptions} ariaLabel="上传密级" />
            <span className="faint">{LEVELS.find((item) => item.value === uploadLevel)?.hint}</span>
          </div>
          <div className="upload-options__item">
            <span><CalendarClock />有效期至</span>
            <Input type="date" value={uploadExpire} onChange={(event) => setUploadExpire(event.target.value)} aria-label="有效期" />
            <span className="faint">{uploadExpire ? '到期后不再用于回答，并提醒负责人修订' : '留空表示长期有效'}</span>
          </div>
        </div>
      )}
      <input
        ref={versionInputRef}
        type="file"
        hidden
        accept=".pdf,.docx,.md,.txt"
        onChange={(event) => event.target.files && replacing && upload([event.target.files[0]], replacing)}
      />

      <AnimatePresence>
        {uploads.length > 0 && (
          <motion.div className="upload-queue" initial={{ opacity: 0, height: 0 }} animate={{ opacity: 1, height: 'auto' }} exit={{ opacity: 0, height: 0 }}>
            {uploads.map((task) => (
              <motion.div key={task.id} className="upload-item" layout initial={{ opacity: 0, x: -10 }} animate={{ opacity: 1, x: 0 }} exit={{ opacity: 0 }}>
                <span style={{ minWidth: 160, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{task.name}</span>
                <div className="upload-item__bar">
                  <motion.span
                    animate={{ width: `${task.progress}%` }}
                    transition={{ ease: 'easeOut', duration: 0.2 }}
                    style={{ background: task.state === 'error' ? 'var(--rouge)' : undefined }}
                  />
                </div>
                <span className="faint" style={{ fontSize: 12, width: 48, textAlign: 'right' }}>
                  {task.state === 'error' ? '失败' : `${Math.round(task.progress)}%`}
                </span>
              </motion.div>
            ))}
          </motion.div>
        )}
      </AnimatePresence>

      <section className="card card--pad">
        <div className="toolbar">
          <div className="toolbar__left">
            <div className="search-field">
              <Input icon={<Search />} value={keyword} onChange={(event) => { setKeyword(event.target.value); setPage(1) }} placeholder="按标题搜索" />
            </div>
            <Select value={status} onChange={(value) => { setStatus(value); setPage(1) }} options={STATUS_OPTIONS} ariaLabel="状态筛选" />
          </div>
          <div className="toolbar__right faint" style={{ fontSize: 12.5 }}>
            {pendingCount > 0 && (
              <span className="badge badge--pending badge--live"><span className="badge__dot" />{pendingCount} 份解析中，自动刷新</span>
            )}
          </div>
        </div>

        {docsQuery.isLoading ? (
          <SkeletonRows rows={4} />
        ) : records.length === 0 ? (
          <EmptyState
            title={keyword || status ? '没有匹配的文档' : '这里还没有文档'}
            description={keyword || status ? '换个关键词或状态再试试。' : canUpload ? '把第一份资料拖进上面的区域。' : '知识库的维护者还没有上传文档。'}
          />
        ) : (
          <>
            <div className="table-wrap">
              <table className="table">
                <thead>
                  <tr>
                    <th>文档</th>
                    <th>状态</th>
                    <th className="right">片段</th>
                    <th className="right">字数</th>
                    <th className="right">大小</th>
                    <th className="right">上传时间</th>
                    <th className="right" style={{ width: 60 }} />
                  </tr>
                </thead>
                <motion.tbody initial="initial" animate="enter" variants={{ enter: { transition: { staggerChildren: 0.04 } } }}>
                  {records.map((doc) => (
                    <motion.tr key={doc.id} variants={{ initial: { opacity: 0, y: 6 }, enter: { opacity: 1, y: 0 } }}>
                      <td>
                        <div className="cell-main">
                          <FileIcon type={doc.fileType} />
                          <div style={{ minWidth: 0 }}>
                            <div className="cell-title doc-title">{doc.title}<DocumentMarks doc={doc} /></div>
                            <div className="cell-sub" style={doc.errorMessage ? { color: 'var(--rouge)' } : undefined}>
                              {doc.errorMessage || doc.fileName}
                            </div>
                          </div>
                        </div>
                      </td>
                      <td><ParseStatus doc={doc} /></td>
                      <td className="right num">{doc.chunkCount}</td>
                      <td className="right num">{formatNumber(doc.charCount)}</td>
                      <td className="right num">{formatSize(doc.fileSize)}</td>
                      <td className="right faint">{formatDateTime(doc.createdAt)}</td>
                      <td>
                        <div className="cell-actions">
                          {docActions(doc).length > 0 && (
                            <DropdownMenu
                              trigger={<Button variant="ghost" size="sm" iconOnly icon={<MoreHorizontal />}>操作</Button>}
                              actions={docActions(doc)}
                            />
                          )}
                        </div>
                      </td>
                    </motion.tr>
                  ))}
                </motion.tbody>
              </table>
            </div>
            <Pagination page={page} size={8} total={docsQuery.data?.total ?? 0} onChange={setPage} />
          </>
        )}
      </section>

      <ShareDialog base={sharing ? base ?? null : null} onClose={() => setSharing(false)} />

      <Modal
        open={!!classifying}
        onOpenChange={(open) => !open && setClassifying(null)}
        title="调整密级"
        description={classifying ? `《${classifying.title}》当前为“${levelLabel(classifying.securityLevel)}”` : ''}
        icon={<ShieldCheck />}
        footer={
          <>
            <Button variant="ghost" onClick={() => setClassifying(null)}>取消</Button>
            <Button variant="primary" loading={classifyMutation.isPending} disabled={classifyLevel === classifying?.securityLevel} onClick={() => classifyMutation.mutate()}>保存</Button>
          </>
        }
      >
        <Segmented
          value={String(classifyLevel)}
          onChange={(value) => setClassifyLevel(Number(value) as SecurityLevel)}
          options={levelOptions}
          ariaLabel="密级"
        />
        <p className="muted-note">{LEVELS.find((item) => item.value === classifyLevel)?.hint}</p>
      </Modal>

      <Modal
        open={!!retrying}
        onOpenChange={(open) => !open && setRetrying(null)}
        title={retrying?.needsPassword ? '填写 PDF 打开密码' : '重新解析'}
        description={retrying ? `《${retrying.title}》` : ''}
        icon={retrying?.needsPassword ? <KeyRound /> : <RotateCcw />}
        footer={
          <>
            <Button variant="ghost" onClick={() => setRetrying(null)}>取消</Button>
            <Button
              variant="primary"
              loading={retryMutation.isPending}
              disabled={!!retrying?.needsPassword && !retryPassword}
              onClick={() => retrying && retryMutation.mutate({ docId: retrying.id, password: retryPassword || undefined })}
            >
              重新解析
            </Button>
          </>
        }
      >
        {retrying?.errorMessage && <p className="muted-note">上次失败：{retrying.errorMessage}</p>}
        <Field
          label="打开密码"
          hint={retrying?.needsPassword ? '这份 PDF 打开时需要密码' : '没有设置打开密码就留空'}
          htmlFor="retry-password"
        >
          <Input
            id="retry-password"
            type="password"
            autoComplete="off"
            autoFocus
            value={retryPassword}
            onChange={(event) => setRetryPassword(event.target.value)}
            onKeyDown={(event) => {
              if (event.key === 'Enter' && retrying && (!retrying.needsPassword || retryPassword)) {
                retryMutation.mutate({ docId: retrying.id, password: retryPassword || undefined })
              }
            }}
          />
        </Field>
        <p className="muted-note">密码只以密文保存，仅用于解析这份文件；扫描件会自动识别文字，页数多时需要几分钟，可以在列表里看到进度。</p>
      </Modal>

      <Modal
        open={!!expiring}
        onOpenChange={(open) => !open && setExpiring(null)}
        title="设置有效期"
        description={expiring ? `《${expiring.title}》` : ''}
        icon={<CalendarClock />}
        footer={
          <>
            <Button variant="ghost" onClick={() => setExpiring(null)}>取消</Button>
            <Button variant="primary" loading={expiryMutation.isPending} onClick={() => expiryMutation.mutate()}>保存</Button>
          </>
        }
      >
        <Field label="有效期至" hint="留空表示长期有效" htmlFor="doc-expire">
          <Input id="doc-expire" type="date" value={expireInput} onChange={(event) => setExpireInput(event.target.value)} />
        </Field>
        <p className="muted-note">到期前 7 天会给负责人生成“即将过期”修订任务；到期后文档不再参与检索与回答，上传新版本即可恢复。</p>
      </Modal>

      <Modal
        open={!!history}
        onOpenChange={(open) => !open && setHistory(null)}
        title="版本历史"
        description={history ? `《${history.title}》的全部版本，新版本解析完成后旧版本自动退出检索` : ''}
        icon={<History />}
      >
        {versionsQuery.isLoading ? (
          <SkeletonRows rows={3} />
        ) : (
          <ol className="version-list">
            {(versionsQuery.data ?? []).map((version) => (
              <li key={version.id} className={version.status === 'SUPERSEDED' ? 'is-old' : undefined}>
                <span className="version-list__no">v{version.versionNo ?? 1}</span>
                <div className="version-list__body">
                  <strong>{version.fileName}</strong>
                  <span>{formatDateTime(version.createdAt)} · {formatSize(version.fileSize)} · {levelLabel(version.securityLevel)}</span>
                </div>
                <StatusBadge status={version.status} />
                {canDownload && (
                  <Button variant="ghost" size="sm" iconOnly icon={<Download />} onClick={() => void documentApi.download(version.id, version.fileName)}>下载</Button>
                )}
              </li>
            ))}
          </ol>
        )}
      </Modal>

      <Modal
        open={!!removing}
        onOpenChange={(open) => !open && setRemoving(null)}
        title="删除文档"
        description={`“${removing?.title}”会从知识库与检索索引中移除，历史回答中的引用快照不受影响。`}
        icon={<Trash2 />}
        tone="danger"
        footer={
          <>
            <Button variant="ghost" onClick={() => setRemoving(null)}>取消</Button>
            <Button variant="danger" loading={removeMutation.isPending} onClick={() => removing && removeMutation.mutate(removing.id)}>删除</Button>
          </>
        }
      />
    </>
  )
}
