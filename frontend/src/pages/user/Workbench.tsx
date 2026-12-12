import { useState } from 'react'
import { Link, useNavigate } from 'react-router-dom'
import { motion } from 'framer-motion'
import { useQuery } from '@tanstack/react-query'
import {
  ArrowRight,
  ArrowUpRight,
  BookOpenText,
  ChevronRight,
  Coins,
  FileText,
  Library,
  MessageCircleQuestion,
  MessagesSquare,
  Plus,
  Sparkles,
  TrendingUp,
  Upload,
} from 'lucide-react'
import { AreaTrend, RadialProgress, Sparkline } from '@/components/charts/Charts'
import { CountUp } from '@/components/ui/CountUp'
import { EmptyState, SkeletonRows } from '@/components/ui/Feedback'
import { FileIcon, StatusBadge } from '@/components/ui/Badge'
import { Button } from '@/components/ui/Button'
import { chatApi, documentApi, knowledgeApi, userApi } from '@/lib/api'
import { formatCompact, formatDateTime, formatNumber, formatPercent, modeLabel, timeOfDay } from '@/lib/format'
import { itemVariants, listVariants, spring } from '@/lib/motion'
import { useAuthStore } from '@/store/auth'
import { useAuthzStore, useCan } from '@/store/authz'

const SUGGESTIONS = ['差旅住宿标准是多少？', '报销需要哪些材料？', '总结产品手册的核心功能']

export function WorkbenchPage() {
  const user = useAuthStore((state) => state.user)
  const navigate = useNavigate()
  const [question, setQuestion] = useState('')
  const can = useCan()
  const paths = useAuthzStore((state) => state.paths)
  const canCreateKb = paths.has('/app/knowledge') && can('knowledge:base:create')
  const canChat = paths.has('/app/chat') && can('chat:message:send')

  const quotaQuery = useQuery({ queryKey: ['quota'], queryFn: userApi.quota })
  const usageQuery = useQuery({ queryKey: ['usage', 14], queryFn: () => chatApi.usage(14) })
  const convQuery = useQuery({ queryKey: ['conversations', 'recent'], queryFn: () => chatApi.conversations({ page: 1, size: 5 }) })
  const docsQuery = useQuery({ queryKey: ['documents', 'recent'], queryFn: () => documentApi.list({ page: 1, size: 5, scope: 'readable' }) })
  const basesQuery = useQuery({ queryKey: ['knowledge-bases', 'all'], queryFn: () => knowledgeApi.list('all') })

  const quota = quotaQuery.data
  const usedPercent = formatPercent(quota?.usedTokens ?? 0, quota?.monthlyLimit ?? 0)
  const points = usageQuery.data?.points ?? []
  const trend = points.map((point) => ({
    date: point.date,
    input: point.tokensIn,
    output: point.tokensOut,
  }))

  const ask = (text: string) => {
    const value = text.trim()
    if (!value) {
      navigate('/app/chat')
      return
    }
    navigate(`/app/chat?q=${encodeURIComponent(value)}`)
  }

  const now = new Date()
  const totalDocs = basesQuery.data?.reduce((sum, base) => sum + base.documentCount, 0) ?? 0

  const stats = [
    {
      label: '知识库',
      value: basesQuery.data?.length ?? 0,
      unit: '个',
      icon: <Library />,
      tone: '',
      spark: [1, 2, 2, 3, 3, 4, basesQuery.data?.length ?? 0],
      color: '#1b6d65',
    },
    {
      label: '文档',
      value: totalDocs,
      unit: '份',
      icon: <FileText />,
      tone: 'slate',
      spark: [0, 1, 1, 2, 3, 3, totalDocs],
      color: '#3f5d78',
    },
    {
      label: '近 14 天回答',
      value: usageQuery.data?.messages ?? 0,
      unit: '条',
      icon: <MessagesSquare />,
      tone: 'amber',
      spark: points.map((point) => point.messages),
      color: '#f0a72c',
    },
    {
      label: '近 14 天 Tokens',
      value: (usageQuery.data?.tokensIn ?? 0) + (usageQuery.data?.tokensOut ?? 0),
      unit: '',
      icon: <Coins />,
      tone: 'rouge',
      spark: points.map((point) => point.tokensIn + point.tokensOut),
      color: '#d2425a',
    },
  ]

  return (
    <>
      <motion.section className="hero-card" initial={{ opacity: 0, y: 16 }} animate={{ opacity: 1, y: 0 }} transition={spring.soft}>
        <div style={{ position: 'relative' }}>
          <div className="hero-card__date">
            {now.getMonth() + 1} 月 {now.getDate()} 日 · {['周日', '周一', '周二', '周三', '周四', '周五', '周六'][now.getDay()]}
          </div>
          <h1>{timeOfDay()}，{user?.nickname || user?.username}</h1>
          <p>今天想从哪份文档里找答案？</p>

          <form
            className="hero-ask"
            onSubmit={(event) => {
              event.preventDefault()
              ask(question)
            }}
          >
            <Sparkles />
            <input
              value={question}
              onChange={(event) => setQuestion(event.target.value)}
              placeholder="直接提问，例如：一线城市住宿标准是多少？"
              aria-label="快速提问"
            />
            <Button type="submit" variant="primary">
              提问
              <ArrowRight />
            </Button>
          </form>
          <div className="hero-chips">
            {SUGGESTIONS.map((item, index) => (
              <motion.button
                key={item}
                type="button"
                className="hero-chip"
                onClick={() => ask(item)}
                initial={{ opacity: 0, y: 8 }}
                animate={{ opacity: 1, y: 0 }}
                transition={{ ...spring.soft, delay: 0.25 + index * 0.06 }}
              >
                {item}
              </motion.button>
            ))}
          </div>
        </div>

        <div className="hero-card__quota">
          {quota && quota.monthlyLimit == null ? (
            <>
              <RadialProgress percent={0} size={168} stroke={14} color="#f5b94c">
                <strong className="num">{formatCompact(quota.usedTokens)}</strong>
                <span>本月已用 tokens</span>
              </RadialProgress>
              <div className="hero-card__quota-note">个人额度不限</div>
            </>
          ) : (
            <>
              <RadialProgress percent={100 - usedPercent} size={168} stroke={14} color={usedPercent >= 90 ? '#ef6b80' : '#f5b94c'}>
                <strong className="num">{100 - usedPercent}%</strong>
                <span>本月额度剩余</span>
              </RadialProgress>
              <div className="hero-card__quota-note">
                剩余 {formatCompact(quota?.remaining ?? 0)} / {formatCompact(quota?.monthlyLimit ?? 0)} tokens
              </div>
            </>
          )}
        </div>
      </motion.section>

      <motion.div className="stat-grid" style={{ marginTop: 18 }} variants={listVariants} initial="initial" animate="enter">
        {stats.map((stat) => (
          <motion.div key={stat.label} className="card stat card--hover" variants={itemVariants} whileHover={{ y: -3 }}>
            <div className="stat__head">
              <span className={`stat__icon${stat.tone ? ` stat__icon--${stat.tone}` : ''}`}>{stat.icon}</span>
              <span className="stat__trend">
                <TrendingUp />
                14 天
              </span>
            </div>
            <div className="stat__label">{stat.label}</div>
            <div className="stat__value">
              <CountUp value={stat.value} format={stat.label.includes('Tokens') ? formatCompact : formatNumber} />
              {stat.unit && <small>{stat.unit}</small>}
            </div>
            <div className="stat__spark">
              <Sparkline values={stat.spark.length ? stat.spark : [0, 0]} color={stat.color} height={44} />
            </div>
          </motion.div>
        ))}
      </motion.div>

      <div className="grid-main">
        <div className="stack">
          <motion.section className="card card--pad" initial={{ opacity: 0, y: 16 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.12 }}>
            <div className="card__head">
              <div>
                <div className="card__title"><TrendingUp />Token 消耗趋势</div>
                <div className="card__sub">近 14 天每日输入与输出</div>
              </div>
              <div className="chart-legend">
                <span><i style={{ background: '#1b6d65' }} />输入</span>
                <span><i style={{ background: '#f0a72c' }} />输出</span>
              </div>
            </div>
            <AreaTrend
              data={trend}
              height={250}
              unit=" tokens"
              series={[
                { key: 'input', label: '输入', color: '#1b6d65' },
                { key: 'output', label: '输出', color: '#f0a72c' },
              ]}
            />
          </motion.section>

          <motion.section className="card card--pad" initial={{ opacity: 0, y: 16 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.18 }}>
            <div className="card__head">
              <div className="card__title"><FileText />最近文档</div>
              <Link to="/app/knowledge" className="btn btn--ghost btn--sm">
                全部知识库
                <ChevronRight />
              </Link>
            </div>
            {docsQuery.isLoading ? (
              <SkeletonRows rows={3} />
            ) : docsQuery.data?.records.length ? (
              <motion.div variants={listVariants} initial="initial" animate="enter">
                {docsQuery.data.records.map((doc) => (
                  <motion.div key={doc.id} variants={itemVariants}>
                    <Link to={`/app/knowledge/${doc.knowledgeBaseId}`} className="conv-row">
                      <FileIcon type={doc.fileType} />
                      <div className="conv-row__body">
                        <div className="conv-row__title">{doc.title}</div>
                        <div className="conv-row__meta">
                          <span>{doc.knowledgeBaseName}</span>
                          <span>{doc.chunkCount} 个片段</span>
                          <span>{formatDateTime(doc.createdAt)}</span>
                        </div>
                      </div>
                      <StatusBadge status={doc.status} />
                    </Link>
                  </motion.div>
                ))}
              </motion.div>
            ) : (
              <EmptyState
                title="还没有文档"
                description="你能看到的知识库里还没有文档，新建一个知识库上传第一份资料。"
                action={canCreateKb ? <Link to="/app/knowledge?create=1" className="btn btn--primary"><Upload />上传文档</Link> : undefined}
              />
            )}
          </motion.section>
        </div>

        <div className="stack">
          <motion.section className="card card--pad" initial={{ opacity: 0, y: 16 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.15 }}>
            <div className="card__head">
              <div className="card__title"><MessagesSquare />继续对话</div>
              <Link to="/app/chat" className="btn btn--ghost btn--sm">
                全部
                <ChevronRight />
              </Link>
            </div>
            {convQuery.isLoading ? (
              <SkeletonRows rows={3} />
            ) : convQuery.data?.records.length ? (
              <motion.div variants={listVariants} initial="initial" animate="enter">
                {convQuery.data.records.map((conv) => (
                  <motion.div key={conv.id} variants={itemVariants}>
                    <Link to={`/app/chat/${conv.id}`} className="conv-row">
                      <span className="conv-row__icon"><MessageCircleQuestion /></span>
                      <div className="conv-row__body">
                        <div className="conv-row__title">{conv.title}</div>
                        <div className="conv-row__meta">
                          <span>{modeLabel(conv.mode)}</span>
                          <span>{conv.messageCount} 条</span>
                          <span>{formatDateTime(conv.lastMessageAt)}</span>
                        </div>
                      </div>
                      <ArrowUpRight className="conv-row__arrow" />
                    </Link>
                  </motion.div>
                ))}
              </motion.div>
            ) : (
              <EmptyState title="还没有对话" description="在上方输入框直接提问即可开始。" />
            )}
          </motion.section>

          <motion.section className="card card--pad" initial={{ opacity: 0, y: 16 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.21 }}>
            <div className="card__head">
              <div className="card__title"><Sparkles />快捷操作</div>
            </div>
            <div className="quick-actions">
              {canChat && (
                <Link to="/app/chat" className="quick-action">
                  <span className="quick-action__icon"><Plus /></span>
                  <span><strong>新对话</strong><span>在全部知识库里提问</span></span>
                </Link>
              )}
              {canCreateKb && (
                <Link to="/app/knowledge?create=1" className="quick-action">
                  <span className="quick-action__icon"><Library /></span>
                  <span><strong>新建知识库</strong><span>按主题整理资料</span></span>
                </Link>
              )}
              {paths.has('/app/knowledge') && can('knowledge:document:upload') && (
                <Link to="/app/knowledge" className="quick-action">
                  <span className="quick-action__icon"><Upload /></span>
                  <span><strong>上传文档</strong><span>PDF / DOCX / MD</span></span>
                </Link>
              )}
              {paths.has('/app/usage') && (
                <Link to="/app/usage" className="quick-action">
                  <span className="quick-action__icon"><BookOpenText /></span>
                  <span><strong>用量明细</strong><span>按天查看消耗</span></span>
                </Link>
              )}
            </div>
          </motion.section>
        </div>
      </div>
    </>
  )
}
