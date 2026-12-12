import { memo, useState, type ReactNode } from 'react'
import ReactMarkdown from 'react-markdown'
import remarkGfm from 'remark-gfm'
import { AnimatePresence, motion } from 'framer-motion'
import {
  AlertTriangle,
  Check,
  Clock3,
  Coins,
  Copy,
  Loader2,
  Search,
  ThumbsDown,
  ThumbsUp,
  UserRound,
  Wrench,
  X,
} from 'lucide-react'
import { BrandMark } from '@/components/brand/BrandMark'
import { Tip } from '@/components/ui/Controls'
import type { ChatMessage } from '@/lib/types'
import { formatNumber } from '@/lib/format'
import { spring } from '@/lib/motion'
import { initialOf } from '@/lib/format'

export interface AgentStep {
  key: string
  label: string
  status: 'running' | 'done' | 'error'
  detail?: string
  kind: 'retrieval' | 'tool' | 'answer'
}

interface Props {
  message: ChatMessage
  streaming?: boolean
  steps?: AgentStep[]
  userName?: string
  onCite?: (index: number) => void
  onFeedback?: (message: ChatMessage, rating: number) => void
}

/**
 * 把正文里的 [1] [2] 换成可点击的角标。
 * 在 Markdown 渲染层处理字符串子节点，代码块等非文本节点保持原样。
 */
function withCitations(children: ReactNode, onCite?: (index: number) => void): ReactNode {
  const transform = (node: ReactNode): ReactNode => {
    if (typeof node === 'string') {
      const parts = node.split(/(\[\d+\])/g)
      if (parts.length === 1) return node
      return parts.map((part, index) => {
        const match = part.match(/^\[(\d+)\]$/)
        if (!match) return part
        const number = Number(match[1])
        return (
          <button key={index} type="button" className="cite-mark" onClick={() => onCite?.(number - 1)} aria-label={`查看引用 ${number}`}>
            {number}
          </button>
        )
      })
    }
    if (Array.isArray(node)) return node.map((child, index) => <span key={index}>{transform(child)}</span>)
    return node
  }
  return transform(children)
}

const STEP_ICON = {
  retrieval: Search,
  tool: Wrench,
  answer: Loader2,
}

export const MessageBlock = memo(function MessageBlock({ message, streaming, steps = [], userName, onCite, onFeedback }: Props) {
  const [copied, setCopied] = useState(false)

  if (message.role === 'user') {
    return (
      <motion.div className="msg msg--user" initial={{ opacity: 0, y: 12, scale: 0.98 }} animate={{ opacity: 1, y: 0, scale: 1 }} transition={spring.pop}>
        <span className="avatar msg__avatar" style={{ fontSize: 14 }}>{initialOf(userName) || <UserRound />}</span>
        <div className="msg__content">
          <div className="msg__bubble">{message.content}</div>
        </div>
      </motion.div>
    )
  }

  const cited = new Set(Array.from(message.content.matchAll(/\[(\d+)\]/g)).map((match) => Number(match[1])))
  const sources = message.citations
    .map((citation, index) => ({ citation, number: index + 1 }))
    .filter(({ number }) => cited.size === 0 || cited.has(number))

  const copy = async () => {
    try {
      await navigator.clipboard.writeText(message.content)
      setCopied(true)
      window.setTimeout(() => setCopied(false), 1400)
    } catch {
      // 剪贴板不可用时静默
    }
  }

  const markdown = {
    p: ({ children }: { children?: ReactNode }) => <p>{withCitations(children, onCite)}</p>,
    li: ({ children }: { children?: ReactNode }) => <li>{withCitations(children, onCite)}</li>,
    td: ({ children }: { children?: ReactNode }) => <td>{withCitations(children, onCite)}</td>,
  }

  return (
    <motion.div className="msg msg--assistant" initial={{ opacity: 0, y: 12 }} animate={{ opacity: 1, y: 0 }} transition={spring.soft}>
      <span className="msg__avatar"><BrandMark size={22} tone="dark" /></span>
      <div className="msg__content" style={{ flex: 1 }}>
        <div className="msg__card">
          <div className="msg__meta">
            <strong>知微</strong>
            {message.model && <span>{message.model}</span>}
            {streaming && (
              <span className="badge badge--pending badge--live" style={{ height: 20 }}>
                <span className="badge__dot" />生成中
              </span>
            )}
          </div>

          <AnimatePresence>
            {streaming && steps.length > 0 && (
              <motion.div className="steps" initial={{ opacity: 0, height: 0 }} animate={{ opacity: 1, height: 'auto' }} exit={{ opacity: 0, height: 0 }} transition={spring.soft}>
                {steps.map((step) => {
                  const Icon = step.status === 'done' ? Check : step.status === 'error' ? X : STEP_ICON[step.kind]
                  return (
                    <motion.div key={step.key} className={`step step--${step.status}`} initial={{ opacity: 0, x: -8 }} animate={{ opacity: 1, x: 0 }} transition={spring.soft}>
                      <span className="step__icon">
                        <Icon style={step.status === 'running' ? { animation: 'spin 900ms linear infinite' } : undefined} />
                      </span>
                      <span>{step.label}</span>
                      {step.detail && <span className="step__detail">· {step.detail}</span>}
                    </motion.div>
                  )
                })}
              </motion.div>
            )}
          </AnimatePresence>

          <div className="prose">
            {message.content ? (
              <ReactMarkdown remarkPlugins={[remarkGfm]} components={markdown}>{message.content}</ReactMarkdown>
            ) : streaming ? (
              <span className="thinking">
                <span className="progress-dots" style={{ color: 'var(--jade)' }}><i /><i /><i /></span>
                正在检索资料并组织回答
              </span>
            ) : message.status === 'STREAMING' ? (
              // 服务端仍在生成，但不是本页发起的流（另一个标签页、或本页连接已中断）：页面会定时刷新
              <span className="thinking">
                <span className="progress-dots" style={{ color: 'var(--jade)' }}><i /><i /><i /></span>
                回答仍在生成中，完成后会自动刷新
              </span>
            ) : null}
            {streaming && message.content && <span className="caret" aria-hidden="true" />}
          </div>

          {message.errorMessage && (
            <div className="msg__error"><AlertTriangle />{message.errorMessage}</div>
          )}

          {sources.length > 0 && (
            <motion.div className="msg__sources" initial={{ opacity: 0 }} animate={{ opacity: 1 }} transition={{ delay: 0.1 }}>
              {sources.map(({ citation, number }, index) => (
                <motion.button
                  key={`${citation.documentId}-${number}`}
                  type="button"
                  className="source-chip"
                  onClick={() => onCite?.(number - 1)}
                  initial={{ opacity: 0, y: 6 }}
                  animate={{ opacity: 1, y: 0 }}
                  transition={{ ...spring.soft, delay: index * 0.05 }}
                >
                  <span className="source-chip__n">{number}</span>
                  <span className="source-chip__t">{citation.title}</span>
                </motion.button>
              ))}
            </motion.div>
          )}
        </div>

        {message.status === 'DONE' && !streaming && (
          <div className="msg__foot">
            <span className="stat-chip"><Coins />{formatNumber(message.tokensIn + message.tokensOut)} tokens</span>
            <span className="stat-chip"><Clock3 />{(message.latencyMs / 1000).toFixed(1)}s</span>
            <span className="spacer" />
            <Tip content={copied ? '已复制' : '复制回答'}>
              <button className="react-btn" onClick={copy} aria-label="复制回答">{copied ? <Check /> : <Copy />}</button>
            </Tip>
            {onFeedback && (
              <>
                <Tip content="有帮助">
                  <motion.button whileTap={{ scale: 0.8 }} className={`react-btn${message.feedbackRating === 1 ? ' is-on' : ''}`} onClick={() => onFeedback(message, 1)} aria-label="有帮助">
                    <ThumbsUp />
                  </motion.button>
                </Tip>
                <Tip content="没帮助">
                  <motion.button whileTap={{ scale: 0.8 }} className={`react-btn${message.feedbackRating === -1 ? ' is-on is-down' : ''}`} onClick={() => onFeedback(message, -1)} aria-label="没帮助">
                    <ThumbsDown />
                  </motion.button>
                </Tip>
              </>
            )}
          </div>
        )}
      </div>
    </motion.div>
  )
})
