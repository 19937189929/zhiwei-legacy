import { useEffect, useMemo, useRef, useState } from 'react'
import { Link, useNavigate, useParams, useSearchParams } from 'react-router-dom'
import { AnimatePresence, motion } from 'framer-motion'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { toast } from 'sonner'
import {
  Archive,
  ArrowUp,
  BookMarked,
  FileSearch,
  Lightbulb,
  ListChecks,
  MessagesSquare,
  MoreHorizontal,
  NotebookPen,
  PanelRightClose,
  Pencil,
  Plus,
  Search,
  Square,
  ThumbsDown,
  Trash2,
} from 'lucide-react'
import { BrandMark } from '@/components/brand/BrandMark'
import { MessageBlock, type AgentStep } from '@/components/chat/MessageBlock'
import { Badge } from '@/components/ui/Badge'
import { Button } from '@/components/ui/Button'
import { DropdownMenu } from '@/components/ui/DropdownMenu'
import { Field, Input, Textarea } from '@/components/ui/Field'
import { Modal } from '@/components/ui/Modal'
import { Segmented } from '@/components/ui/Segmented'
import { Select } from '@/components/ui/Select'
import { Skeleton } from '@/components/ui/Feedback'
import { chatApi, knowledgeApi } from '@/lib/api'
import { ApiError } from '@/lib/http'
import { streamChat } from '@/lib/sse'
import { formatDateTime, modeLabel } from '@/lib/format'
import { spring } from '@/lib/motion'
import { useDebounced } from '@/hooks/useUi'
import { useAuthStore } from '@/store/auth'
import { useCan } from '@/store/authz'
import type { AgentMode, ChatMessage, Citation, Conversation } from '@/lib/types'

const TOOL_LABELS: Record<string, string> = {
  knowledge_search: '知识检索',
  workspace_usage: '用量查询',
  document_lookup: '文档查找',
}

const PROMPTS = [
  { icon: ListChecks, text: '把报销流程整理成步骤，并标注每一步的出处。' },
  { icon: FileSearch, text: '这些文档里提到了哪些金额标准？分别是多少？' },
  { icon: Lightbulb, text: '总结产品手册的核心概念，适合新同事快速上手。' },
]

function groupByDay(conversations: Conversation[]) {
  const today = new Date()
  const startOfToday = new Date(today.getFullYear(), today.getMonth(), today.getDate()).getTime()
  const groups: Array<{ label: string; items: Conversation[] }> = [
    { label: '今天', items: [] },
    { label: '最近 7 天', items: [] },
    { label: '更早', items: [] },
  ]
  conversations.forEach((conversation) => {
    const time = conversation.lastMessageAt ? new Date(conversation.lastMessageAt).getTime() : 0
    if (time >= startOfToday) groups[0].items.push(conversation)
    else if (time >= startOfToday - 6 * 86_400_000) groups[1].items.push(conversation)
    else groups[2].items.push(conversation)
  })
  return groups.filter((group) => group.items.length)
}

export function ChatPage() {
  const { conversationId } = useParams()
  const [params, setParams] = useSearchParams()
  const navigate = useNavigate()
  const queryClient = useQueryClient()
  const user = useAuthStore((state) => state.user)
  const can = useCan()
  const canSend = can('chat:message:send')
  const canDelete = can('chat:conversation:delete')

  const [selectedId, setSelectedId] = useState(conversationId)
  const [messages, setMessages] = useState<ChatMessage[]>([])
  const [draft, setDraft] = useState('')
  const [mode, setMode] = useState<AgentMode>('QA')
  const [kbId, setKbId] = useState(params.get('kb') ?? '')
  const [keyword, setKeyword] = useState('')
  const debounced = useDebounced(keyword)
  const [streaming, setStreaming] = useState(false)
  const [steps, setSteps] = useState<AgentStep[]>([])
  const [cites, setCites] = useState<{ list: Citation[]; focus: number } | null>(null)
  const [renaming, setRenaming] = useState<Conversation | null>(null)
  const [renameValue, setRenameValue] = useState('')
  const [removing, setRemoving] = useState<Conversation | null>(null)
  const [disliking, setDisliking] = useState<ChatMessage | null>(null)
  const [dislikeNote, setDislikeNote] = useState('')

  const abortRef = useRef<AbortController | null>(null)
  const stoppedRef = useRef(false)
  const streamingRef = useRef(false)
  const scrollRef = useRef<HTMLDivElement>(null)
  const textareaRef = useRef<HTMLTextAreaElement>(null)
  const autoAskedRef = useRef(false)

  useEffect(() => setSelectedId(conversationId), [conversationId])

  const listQuery = useQuery({
    queryKey: ['conversations', debounced],
    queryFn: () => chatApi.conversations({ page: 1, size: 60, keyword: debounced || undefined }),
  })
  const basesQuery = useQuery({ queryKey: ['knowledge-bases', 'all'], queryFn: () => knowledgeApi.list('all') })
  const detailQuery = useQuery({
    queryKey: ['conversation', selectedId],
    queryFn: () => chatApi.detail(selectedId!),
    enabled: !!selectedId,
    // 服务端还有"生成中"的回答（另一个标签页在提问、或本页连接中断而服务端仍在收尾）且本页没在流式接收：
    // 每 3 秒刷新一次，直到它变成完成或失败；否则页面会一直停在一个空白的回答上
    refetchInterval: (query) =>
      !streamingRef.current && query.state.data?.messages.some((message) => message.status === 'STREAMING')
        ? 3000
        : false,
  })

  useEffect(() => {
    if (streamingRef.current) return
    if (detailQuery.data) {
      setMessages(detailQuery.data.messages)
      setMode(detailQuery.data.conversation.mode)
      setKbId(detailQuery.data.conversation.kbId ?? '')
    }
  }, [detailQuery.data])

  useEffect(() => {
    if (streamingRef.current) return
    if (!selectedId) setMessages([])
    setCites(null)
  }, [selectedId])

  // 首页"直接提问"带过来的问题：自动发送一次
  useEffect(() => {
    const question = params.get('q')
    if (question && !autoAskedRef.current && !selectedId) {
      autoAskedRef.current = true
      params.delete('q')
      setParams(params, { replace: true })
      void send(question)
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  useEffect(() => {
    const element = scrollRef.current
    if (!element) return
    const nearBottom = element.scrollHeight - element.scrollTop - element.clientHeight < 260
    if (nearBottom || streaming) element.scrollTo({ top: element.scrollHeight, behavior: 'smooth' })
  }, [messages, steps, streaming])

  useEffect(() => {
    const textarea = textareaRef.current
    if (!textarea) return
    textarea.style.height = 'auto'
    textarea.style.height = `${Math.min(textarea.scrollHeight, 200)}px`
  }, [draft])

  const conversation = useMemo(() => {
    if (selectedId && detailQuery.data?.conversation.id === selectedId) return detailQuery.data.conversation
    return listQuery.data?.records.find((item) => item.id === selectedId)
  }, [selectedId, detailQuery.data, listQuery.data])

  const kbOptions = [
    { value: '', label: '全部知识库' },
    ...(basesQuery.data ?? []).map((base) => ({ value: base.id, label: base.name })),
  ]
  const kbName = basesQuery.data?.find((base) => base.id === (conversation?.kbId ?? kbId))?.name
  // 没有绑定知识库的会话检索可读的全部知识库；绑定的库已删除或不再共享时找不到名字，不能显示成"全部知识库"
  const boundId = conversation ? conversation.kbId : kbId
  const scopeLabel = kbName ?? (boundId ? '知识库已不可用' : '全部知识库')

  const patchLast = (patch: Partial<ChatMessage> | ((message: ChatMessage) => Partial<ChatMessage>)) => {
    setMessages((current) => {
      const index = current.map((message) => message.role).lastIndexOf('assistant')
      if (index < 0) return current
      const next = [...current]
      const value = typeof patch === 'function' ? patch(next[index]) : patch
      next[index] = { ...next[index], ...value }
      return next
    })
  }

  async function send(text: string) {
    const question = text.trim()
    if (!question || streamingRef.current) return
    if (!canSend) {
      toast.error('你没有提问权限，请联系企业管理员')
      return
    }

    const controller = new AbortController()
    abortRef.current = controller
    stoppedRef.current = false
    streamingRef.current = true
    setStreaming(true)
    setSteps([])
    setCites(null)
    setDraft('')

    const now = new Date().toISOString()
    const base = { citations: [], tokensIn: 0, tokensOut: 0, latencyMs: 0, model: null, feedbackRating: 0, createdAt: now }
    setMessages((current) => [
      ...current,
      { ...base, id: `local-${Date.now()}`, role: 'user', content: question, status: 'DONE' },
      { ...base, id: 'pending', role: 'assistant', content: '', status: 'STREAMING' },
    ])

    let activeId = selectedId
    // 是否收到了服务端的结束信号（done / error）。连接被代理或网络掐断时流也会"正常"结束，
    // 这时不能当成功：回答可能只有一半，以服务端落库的结果为准
    let settled = false
    try {
      await streamChat(
        { conversationId: selectedId, kbId: selectedId ? undefined : kbId || undefined, mode, question },
        {
          signal: controller.signal,
          onEvent: (event, data) => {
            switch (event) {
              case 'meta': {
                const id = String(data.conversationId ?? '')
                if (id && id !== selectedId) {
                  activeId = id
                  setSelectedId(id)
                  navigate(`/app/chat/${id}`, { replace: true })
                }
                if (data.messageId) patchLast({ id: String(data.messageId) })
                queryClient.invalidateQueries({ queryKey: ['conversations'] })
                break
              }
              case 'token':
                patchLast((message) => ({ content: message.content + String(data.delta ?? '') }))
                break
              case 'citations':
                patchLast({ citations: Array.isArray(data) ? (data as unknown as Citation[]) : [] })
                break
              case 'usage':
                patchLast({
                  tokensIn: Number(data.tokensIn ?? 0),
                  tokensOut: Number(data.tokensOut ?? 0),
                  latencyMs: Number(data.latencyMs ?? 0),
                  model: data.model ? String(data.model) : null,
                })
                break
              case 'step': {
                const phase = String(data.phase ?? 'answer') as AgentStep['kind']
                const name = data.name ? String(data.name) : ''
                const key = name ? `tool-${name}` : phase
                const label = name ? TOOL_LABELS[name] ?? name : phase === 'retrieval' ? '检索知识库' : '生成回答'
                const status = String(data.status ?? 'running') as AgentStep['status']
                const detail = data.detail ? String(data.detail) : undefined
                setSteps((current) => {
                  const exists = current.some((step) => step.key === key)
                  return exists
                    ? current.map((step) => (step.key === key ? { ...step, status, detail } : step))
                    : [...current, { key, label, status, detail, kind: name ? 'tool' : phase }]
                })
                break
              }
              case 'error':
                settled = true
                patchLast({ status: 'FAILED', errorMessage: String(data.message ?? '生成失败') })
                break
              case 'done':
                settled = true
                patchLast({ status: 'DONE' })
                break
            }
          },
          onError: (error) => {
            settled = true
            patchLast({ status: 'FAILED', errorMessage: error.message })
          },
        },
      )
      if (stoppedRef.current) patchLast({ status: 'FAILED', errorMessage: '已停止生成' })
      else if (!settled) patchLast({ status: 'FAILED', errorMessage: '连接中断，回答可能不完整，正在同步最终结果…' })
    } catch (error) {
      if ((error as Error).name === 'AbortError') {
        patchLast({ status: 'FAILED', errorMessage: '已停止生成' })
      } else {
        const message = error instanceof ApiError ? error.message : '请求失败'
        patchLast({ status: 'FAILED', errorMessage: message })
        toast.error(message)
      }
    } finally {
      streamingRef.current = false
      setStreaming(false)
      setSteps([])
      abortRef.current = null
      queryClient.invalidateQueries({ queryKey: ['conversations'] })
      queryClient.invalidateQueries({ queryKey: ['quota'] })
      queryClient.invalidateQueries({ queryKey: ['usage'] })
      if (activeId) queryClient.invalidateQueries({ queryKey: ['conversation', activeId] })
    }
  }

  const stop = () => {
    stoppedRef.current = true
    abortRef.current?.abort()
  }

  const startNew = () => {
    if (streamingRef.current) return
    setSelectedId(undefined)
    setMessages([])
    setCites(null)
    navigate('/app/chat')
    window.setTimeout(() => textareaRef.current?.focus(), 50)
  }

  const submitFeedback = async (message: ChatMessage, rating: number, comment?: string) => {
    if (message.id === 'pending' || message.id.startsWith('local-')) return
    try {
      await chatApi.feedback(message.id, rating, comment)
      setMessages((current) => current.map((item) => (item.id === message.id ? { ...item, feedbackRating: rating } : item)))
      toast.success(rating === 1 ? '感谢反馈' : '已记录，运营同学会跟进')
    } catch (error) {
      toast.error(error instanceof ApiError ? error.message : '反馈提交失败')
    }
  }

  const renameMutation = useMutation({
    mutationFn: () => chatApi.rename(renaming!.id, renameValue.trim()),
    onSuccess: () => {
      toast.success('已重命名')
      setRenaming(null)
      queryClient.invalidateQueries({ queryKey: ['conversations'] })
      queryClient.invalidateQueries({ queryKey: ['conversation'] })
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '重命名失败'),
  })

  const removeMutation = useMutation({
    mutationFn: (id: string) => chatApi.remove(id),
    onSuccess: (_, id) => {
      toast.success('对话已删除')
      setRemoving(null)
      queryClient.invalidateQueries({ queryKey: ['conversations'] })
      if (id === selectedId) startNew()
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '删除失败'),
  })

  const groups = groupByDay(listQuery.data?.records ?? [])
  const lastAssistant = [...messages].reverse().find((message) => message.role === 'assistant')
  const empty = !selectedId && messages.length === 0

  return (
    <div className="chat">
      <aside className="card chat__list">
        <div className="chat__list-head">
          <h2>对话</h2>
          <Button variant="primary" size="sm" icon={<Plus />} onClick={startNew}>新建</Button>
        </div>
        <div className="chat__search">
          <Input icon={<Search />} value={keyword} onChange={(event) => setKeyword(event.target.value)} placeholder="搜索对话" />
        </div>
        <div className="chat__items">
          {listQuery.isLoading &&
            [0, 1, 2, 3].map((index) => (
              <div key={index} style={{ padding: '10px 12px' }}>
                <Skeleton width="80%" height={12} />
                <div style={{ height: 6 }} />
                <Skeleton width="40%" height={10} />
              </div>
            ))}
          {groups.map((group) => (
            <div key={group.label}>
              <div className="chat__group">{group.label}</div>
              <AnimatePresence initial={false}>
                {group.items.map((item) => (
                  <motion.div key={item.id} layout initial={{ opacity: 0, x: -8 }} animate={{ opacity: 1, x: 0 }} exit={{ opacity: 0, height: 0 }} transition={spring.soft}>
                    <Link to={`/app/chat/${item.id}`} className={`chat-item${item.id === selectedId ? ' is-active' : ''}`}>
                      <div className="chat-item__title">{item.title}</div>
                      <div className="chat-item__meta">
                        <span>{modeLabel(item.mode)}</span>
                        <span>{item.messageCount} 条</span>
                        <span>{formatDateTime(item.lastMessageAt)}</span>
                      </div>
                    </Link>
                  </motion.div>
                ))}
              </AnimatePresence>
            </div>
          ))}
          {!listQuery.isLoading && groups.length === 0 && (
            <p style={{ padding: '24px 10px', fontSize: 12.5, color: 'var(--ink-3)', textAlign: 'center' }}>
              {keyword ? '没有匹配的对话' : '还没有对话记录'}
            </p>
          )}
        </div>
      </aside>

      <section className="card chat__panel">
        <header className="chat__head">
          <span className="chat__head-icon"><MessagesSquare /></span>
          <div style={{ minWidth: 0, flex: 1 }}>
            <h2>{conversation?.title ?? '新的对话'}</h2>
            <div className="chat__head-meta">
              <Badge tone="info">{modeLabel(conversation?.mode ?? mode)}</Badge>
              <Badge tone={kbName ? 'ready' : 'neutral'}>{kbName ? `知识库 · ${kbName}` : scopeLabel}</Badge>
            </div>
          </div>
          {lastAssistant?.citations.length ? (
            <Button variant="ghost" size="sm" icon={<BookMarked />} onClick={() => setCites(cites ? null : { list: lastAssistant.citations, focus: 0 })}>
              引用
            </Button>
          ) : null}
          {conversation && (
            <DropdownMenu
              trigger={<Button variant="ghost" size="sm" iconOnly icon={<MoreHorizontal />}>对话操作</Button>}
              actions={[
                { label: '重命名', icon: <Pencil />, onSelect: () => { setRenaming(conversation); setRenameValue(conversation.title) } },
                { label: '新建对话', icon: <Plus />, onSelect: startNew },
                ...(canDelete
                  ? [{ label: '删除对话', icon: <Trash2 />, danger: true, separatorBefore: true, onSelect: () => setRemoving(conversation) }]
                  : []),
              ]}
            />
          )}
        </header>

        {conversation?.archived && (
          <div className="warn-banner" style={{ margin: '0 18px 12px' }}>
            <Archive />
            该会话绑定的知识库已被删除，会话已归档为只读。历史回答仍可查看，继续提问请新建会话。
            <Button size="sm" onClick={startNew}>新建会话</Button>
          </div>
        )}

        <div className={`chat__body${cites ? ' has-cites' : ''}`}>
          <div style={{ display: 'flex', flexDirection: 'column', minHeight: 0 }}>
            <div className="chat__scroll" ref={scrollRef} style={{ flex: 1 }}>
              <div className="chat__thread">
                {empty ? (
                  <motion.div className="welcome" initial={{ opacity: 0, y: 16 }} animate={{ opacity: 1, y: 0 }} transition={spring.soft}>
                    <motion.div className="welcome__mark" initial={{ scale: 0.6, rotate: -20 }} animate={{ scale: 1, rotate: 0 }} transition={spring.bouncy}>
                      <BrandMark size={42} />
                    </motion.div>
                    <h2>今天想从文档里<span>找什么？</span></h2>
                    <div className="welcome__controls">
                      <Select value={kbId} onChange={setKbId} options={kbOptions} ariaLabel="选择知识库" />
                      <Segmented<AgentMode>
                        value={mode}
                        onChange={setMode}
                        ariaLabel="回答模式"
                        options={[
                          { value: 'QA', label: '问答' },
                          { value: 'ANALYZE', label: '分析' },
                          { value: 'REPORT', label: '报告' },
                        ]}
                      />
                    </div>
                    <div className="prompt-grid">
                      {PROMPTS.map((prompt, index) => (
                        <motion.button
                          key={prompt.text}
                          className="prompt-card"
                          disabled={!canSend}
                          onClick={() => void send(prompt.text)}
                          initial={{ opacity: 0, y: 12 }}
                          animate={{ opacity: 1, y: 0 }}
                          transition={{ ...spring.soft, delay: 0.15 + index * 0.06 }}
                        >
                          <prompt.icon />
                          {prompt.text}
                        </motion.button>
                      ))}
                    </div>
                  </motion.div>
                ) : detailQuery.isLoading && !messages.length ? (
                  <div style={{ display: 'flex', flexDirection: 'column', gap: 20 }}>
                    <Skeleton width="40%" height={44} radius={18} />
                    <Skeleton width="80%" height={120} radius={20} />
                  </div>
                ) : (
                  messages.map((message, index) => (
                    <MessageBlock
                      key={message.id}
                      message={message}
                      userName={user?.nickname || user?.username}
                      streaming={streaming && index === messages.length - 1}
                      steps={index === messages.length - 1 ? steps : []}
                      onCite={(focus) => message.citations.length && setCites({ list: message.citations, focus })}
                      onFeedback={(target, rating) => {
                        if (rating === -1) {
                          setDisliking(target)
                          setDislikeNote('')
                        } else {
                          void submitFeedback(target, rating)
                        }
                      }}
                    />
                  ))
                )}
              </div>
            </div>

            <div className="composer-wrap">
              <form
                className="composer"
                onSubmit={(event) => {
                  event.preventDefault()
                  void send(draft)
                }}
              >
                <textarea
                  ref={textareaRef}
                  value={draft}
                  rows={1}
                  disabled={streaming || conversation?.archived || !canSend}
                  placeholder={!canSend ? '你的角色没有提问权限，可以浏览历史对话'
                    : conversation?.archived ? '会话已归档，请新建会话继续提问'
                    : streaming ? '正在生成，可以随时停止' : '输入你的问题…'}
                  onChange={(event) => setDraft(event.target.value)}
                  onKeyDown={(event) => {
                    if (event.key === 'Enter' && !event.shiftKey && !event.nativeEvent.isComposing) {
                      event.preventDefault()
                      void send(draft)
                    }
                  }}
                />
                <div className="composer__bar">
                  {selectedId ? (
                    <Badge tone={kbName ? 'ready' : 'neutral'}>{scopeLabel}</Badge>
                  ) : !empty ? (
                    <Select value={kbId} onChange={setKbId} options={kbOptions} ariaLabel="选择知识库" />
                  ) : (
                    <span className="composer__hint">Enter 发送 · Shift + Enter 换行</span>
                  )}
                  <span className="spacer" />
                  <span className="composer__hint">{draft.length}/2000</span>
                  {streaming ? (
                    <motion.button type="button" className="send-btn send-btn--stop" onClick={stop} whileTap={{ scale: 0.9 }} aria-label="停止生成">
                      <Square style={{ width: 14, height: 14 }} />
                    </motion.button>
                  ) : (
                    <motion.button type="submit" className="send-btn" disabled={!draft.trim() || !canSend} whileTap={{ scale: 0.9 }} aria-label="发送">
                      <ArrowUp />
                    </motion.button>
                  )}
                </div>
              </form>
            </div>
          </div>

          <AnimatePresence>
            {cites && (
              <motion.aside
                className="cites-panel"
                initial={{ opacity: 0, x: 30 }}
                animate={{ opacity: 1, x: 0 }}
                exit={{ opacity: 0, x: 20, transition: { duration: 0.14 } }}
                transition={spring.soft}
              >
                <div className="cites-panel__head">
                  <h3><NotebookPen />引用原文</h3>
                  <Button variant="ghost" size="sm" iconOnly icon={<PanelRightClose />} onClick={() => setCites(null)}>收起</Button>
                </div>
                <div className="cites-panel__list">
                  {cites.list.map((citation, index) => (
                    <motion.article
                      key={`${citation.documentId}-${index}`}
                      className={`cite-card${index === cites.focus ? ' is-focus' : ''}`}
                      initial={{ opacity: 0, y: 10 }}
                      animate={{ opacity: 1, y: 0 }}
                      transition={{ ...spring.soft, delay: index * 0.05 }}
                      ref={(element) => {
                        if (element && index === cites.focus) element.scrollIntoView({ block: 'nearest', behavior: 'smooth' })
                      }}
                    >
                      <div className="cite-card__head">
                        <span className="source-chip__n">{index + 1}</span>
                        {citation.title}
                      </div>
                      <blockquote>{citation.snippet}</blockquote>
                      <div className="cite-card__score">
                        相关度
                        <span className="bar">
                          <motion.span initial={{ width: 0 }} animate={{ width: `${relativeScore(citation.score, cites.list)}%` }} transition={{ duration: 0.8, delay: 0.2 }} />
                        </span>
                        <span className="num">{citation.score.toFixed(3)}</span>
                      </div>
                    </motion.article>
                  ))}
                </div>
              </motion.aside>
            )}
          </AnimatePresence>
        </div>
      </section>

      <Modal
        open={!!renaming}
        onOpenChange={(open) => !open && setRenaming(null)}
        title="重命名对话"
        icon={<Pencil />}
        footer={
          <>
            <Button variant="ghost" onClick={() => setRenaming(null)}>取消</Button>
            <Button variant="primary" loading={renameMutation.isPending} disabled={!renameValue.trim()} onClick={() => renameMutation.mutate()}>保存</Button>
          </>
        }
      >
        <Field label="标题" htmlFor="rename-input">
          <Input id="rename-input" value={renameValue} maxLength={80} autoFocus onChange={(event) => setRenameValue(event.target.value)} />
        </Field>
      </Modal>

      <Modal
        open={!!removing}
        onOpenChange={(open) => !open && setRemoving(null)}
        title="删除对话"
        description={`“${removing?.title}”会从列表移除，已产生的用量记录保留。`}
        icon={<Trash2 />}
        tone="danger"
        footer={
          <>
            <Button variant="ghost" onClick={() => setRemoving(null)}>取消</Button>
            <Button variant="danger" loading={removeMutation.isPending} onClick={() => removing && removeMutation.mutate(removing.id)}>删除</Button>
          </>
        }
      />

      <Modal
        open={!!disliking}
        onOpenChange={(open) => !open && setDisliking(null)}
        title="哪里没帮上忙？"
        icon={<ThumbsDown />}
        footer={
          <>
            <Button variant="ghost" onClick={() => setDisliking(null)}>取消</Button>
            <Button
              variant="primary"
              onClick={() => {
                if (disliking) void submitFeedback(disliking, -1, dislikeNote.trim() || undefined)
                setDisliking(null)
              }}
            >
              提交反馈
            </Button>
          </>
        }
      >
        <div className="row" style={{ display: 'flex', flexWrap: 'wrap', gap: 8, marginBottom: 14 }}>
          {['答非所问', '引用不准确', '信息不完整', '回答太啰嗦'].map((reason) => (
            <button
              key={reason}
              type="button"
              className={`badge ${dislikeNote.includes(reason) ? 'badge--pending' : 'badge--neutral'}`}
              style={{ height: 30, padding: '0 12px', cursor: 'pointer' }}
              onClick={() => setDislikeNote((current) => (current.includes(reason) ? current.replace(reason, '').trim() : `${current} ${reason}`.trim()))}
            >
              {reason}
            </button>
          ))}
        </div>
        <Textarea value={dislikeNote} onChange={(event) => setDislikeNote(event.target.value)} maxLength={500} placeholder="补充说明（可选）" />
      </Modal>
    </div>
  )
}

/**
 * 相关度条的宽度：按本次回答里最高分归一化。
 * 分数的量纲取决于后端（开启重排时是重排分，否则是 RRF 融合分），绝对值没有意义，只看相对高低。
 */
function relativeScore(score: number, list: Citation[]): number {
  const max = Math.max(...list.map((item) => item.score))
  return max > 0 ? Math.max(8, Math.round((score / max) * 100)) : 0
}
