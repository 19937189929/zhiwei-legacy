import { Link } from 'react-router-dom'
import { motion } from 'framer-motion'
import { useQuery } from '@tanstack/react-query'
import {
  Activity,
  AlertTriangle,
  ArrowRight,
  Bot,
  Coins,
  Download,
  FileStack,
  MessageSquareWarning,
  MessagesSquare,
  RefreshCw,
  Server,
  Sparkles,
  ThumbsDown,
  Timer,
  TrendingUp,
  Users,
} from 'lucide-react'
import { PageHeader } from '@/components/layout/PageHeader'
import { AreaTrend, BarTrend, Donut } from '@/components/charts/Charts'
import { CountUp } from '@/components/ui/CountUp'
import { Button } from '@/components/ui/Button'
import { SkeletonRows } from '@/components/ui/Feedback'
import { adminApi } from '@/lib/api'
import { formatCompact, formatNumber } from '@/lib/format'
import { itemVariants, listVariants, spring } from '@/lib/motion'
import { useAuthzStore } from '@/store/authz'

const SERVICES = ['zhiwei-gateway', 'zhiwei-user', 'zhiwei-knowledge', 'zhiwei-chat', 'ai-service']

export function AdminDashboardPage() {
  // 快捷入口只显示用户拥有的菜单，避免点进去就是 403
  const paths = useAuthzStore((state) => state.paths)
  const query = useQuery({ queryKey: ['admin', 'dashboard'], queryFn: adminApi.dashboard, refetchInterval: 60_000 })
  // 知识质量来自"用户点踩 -> 引用事件 -> 文档差评计数"的闭环，热度榜来自 Redis 的每日 ZSET
  const qualityQuery = useQuery({ queryKey: ['admin', 'knowledge-quality'], queryFn: () => adminApi.knowledgeQuality(6) })
  const hotQuery = useQuery({ queryKey: ['admin', 'knowledge-hot'], queryFn: () => adminApi.hotDocuments(7, 6) })
  const data = query.data

  const trend = (data?.series ?? []).map((point) => ({
    date: point.date,
    input: point.tokensIn,
    output: point.tokensOut,
  }))
  const daily = (data?.series ?? []).map((point) => ({ date: point.date, messages: point.messages, conversations: point.conversations }))

  const kpis = [
    { label: '注册用户', value: data?.totalUsers ?? 0, sub: `近 7 天新增 ${data?.newUsers7d ?? 0}`, icon: <Users />, feature: true },
    { label: '文档总数', value: data?.documents ?? 0, sub: `${data?.knowledgeBases ?? 0} 个知识库 · ${formatCompact(data?.chunks ?? 0)} 片段`, icon: <FileStack />, tone: 'slate' },
    { label: '会话总数', value: data?.totalConversations ?? 0, sub: `近 14 天 ${formatNumber(data?.totalMessages ?? 0)} 条回答`, icon: <MessagesSquare />, tone: '' },
    { label: 'Tokens（14 天）', value: (data?.tokensIn ?? 0) + (data?.tokensOut ?? 0), sub: `平均响应 ${((data?.avgLatencyMs ?? 0) / 1000).toFixed(2)}s`, icon: <Coins />, tone: 'amber', compact: true },
  ]

  return (
    <>
      <PageHeader
        eyebrow="运营总览"
        icon={<Activity />}
        // 看板按登录企业统计（平台超管看到的是运营方自己），跨企业的情况在「租户管理」
        title="企业概览"
        actions={
          <Button icon={<RefreshCw style={query.isFetching ? { animation: 'spin 900ms linear infinite' } : undefined} />} onClick={() => query.refetch()}>
            刷新
          </Button>
        }
      />

      <motion.div className="kpi-grid" variants={listVariants} initial="initial" animate="enter">
        {kpis.map((kpi) => (
          <motion.div key={kpi.label} className={`card stat${kpi.feature ? ' kpi--feature' : ''}`} variants={itemVariants} whileHover={{ y: -3 }}>
            <div className="stat__head">
              <span className={`stat__icon${kpi.tone ? ` stat__icon--${kpi.tone}` : ''}`}>{kpi.icon}</span>
            </div>
            <div className="stat__label">{kpi.label}</div>
            <div className="stat__value" style={kpi.feature ? { fontSize: 40 } : undefined}>
              <CountUp value={kpi.value} format={kpi.compact ? formatCompact : formatNumber} />
            </div>
            <div className="stat__label" style={{ marginTop: 6, marginBottom: 6 }}>{kpi.sub}</div>
          </motion.div>
        ))}
      </motion.div>

      {!!data?.warnings.length && (
        <motion.div className="warn-banner" initial={{ opacity: 0, y: -6 }} animate={{ opacity: 1, y: 0 }}>
          <AlertTriangle />
          {data.warnings.join('；')}
        </motion.div>
      )}

      <div className="admin-grid">
        <motion.section className="card card--pad" initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.1 }}>
          <div className="card__head">
            <div>
              <div className="card__title"><Coins />Token 吞吐</div>
              <div className="card__sub">近 14 天</div>
            </div>
            <div className="chart-legend">
              <span><i style={{ background: '#3cb5a6' }} />输入</span>
              <span><i style={{ background: '#f5b94c' }} />输出</span>
            </div>
          </div>
          {query.isLoading ? <SkeletonRows rows={4} /> : (
            <AreaTrend
              dark
              data={trend}
              height={280}
              unit=" tokens"
              series={[
                { key: 'input', label: '输入', color: '#3cb5a6' },
                { key: 'output', label: '输出', color: '#f5b94c' },
              ]}
            />
          )}
        </motion.section>

        <motion.section className="card card--pad" initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.16 }}>
          <div className="card__head">
            <div>
              <div className="card__title"><FileStack />文档解析状态</div>
              <div className="card__sub">全部知识库</div>
            </div>
          </div>
          <div style={{ display: 'flex', alignItems: 'center', gap: 22 }}>
            <Donut
              dark
              size={170}
              centerValue={formatNumber(data?.documents ?? 0)}
              centerLabel="文档"
              data={[
                { name: '可检索', value: data?.readyDocuments ?? 0, color: '#3cb5a6' },
                { name: '处理中', value: Math.max(0, (data?.documents ?? 0) - (data?.readyDocuments ?? 0) - (data?.failedDocuments ?? 0)), color: '#f5b94c' },
                { name: '失败', value: data?.failedDocuments ?? 0, color: '#ef6b80' },
              ]}
            />
            <ul className="legend-list">
              <li><i style={{ background: '#3cb5a6' }} />可检索<strong>{data?.readyDocuments ?? 0}</strong></li>
              <li><i style={{ background: '#f5b94c' }} />处理中<strong>{Math.max(0, (data?.documents ?? 0) - (data?.readyDocuments ?? 0) - (data?.failedDocuments ?? 0))}</strong></li>
              <li><i style={{ background: '#ef6b80' }} />失败<strong>{data?.failedDocuments ?? 0}</strong></li>
            </ul>
          </div>
        </motion.section>
      </div>

      <div className="admin-grid">
        <motion.section className="card card--pad" initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.2 }}>
          <div className="card__head">
            <div>
              <div className="card__title"><MessagesSquare />每日回答量</div>
              <div className="card__sub">近 14 天</div>
            </div>
          </div>
          <BarTrend dark data={daily} dataKey="messages" label="回答" unit=" 条" height={240} />
        </motion.section>

        <div className="stack">
          <motion.section className="card card--pad" initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.24 }}>
            <div className="card__head"><div className="card__title"><MessageSquareWarning />待处理</div></div>
            <div className="link-list">
              {paths.has('/admin/feedback') && (
              <Link to="/admin/feedback" className="link-row">
                <MessageSquareWarning />负面反馈
                <span className="count">{data?.negativeFeedback ?? 0}</span>
                <ArrowRight className="arrow" />
              </Link>
              )}
              {paths.has('/admin/documents') && (
              <Link to="/admin/documents" className="link-row">
                <FileStack />解析失败文档
                <span className="count">{data?.failedDocuments ?? 0}</span>
                <ArrowRight className="arrow" />
              </Link>
              )}
              {paths.has('/admin/agent') && (
              <Link to="/admin/agent" className="link-row">
                <Bot />Agent 配置
                <span className="count" style={{ fontSize: 12, fontWeight: 500, color: 'var(--ink-3)' }}>调整</span>
                <ArrowRight className="arrow" />
              </Link>
              )}
              {paths.has('/admin/exports') && (
              <Link to="/admin/exports" className="link-row">
                <Download />导出用量报表
                <span className="count" style={{ fontSize: 12, fontWeight: 500, color: 'var(--ink-3)' }}>CSV</span>
                <ArrowRight className="arrow" />
              </Link>
              )}
            </div>
          </motion.section>

          <motion.section className="card card--pad" initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.28 }}>
            <div className="card__head">
              <div className="card__title"><Server />服务状态</div>
              <span className="card__sub"><Timer style={{ width: 12, height: 12, display: 'inline', verticalAlign: -1 }} /> 60s 刷新</span>
            </div>
            <div className="health-list">
              {SERVICES.map((service, index) => {
                const warn = !!data?.warnings.some((warning) => warning.includes(service))
                return (
                  <motion.div key={service} className="health-row" initial={{ opacity: 0, x: -6 }} animate={{ opacity: 1, x: 0 }} transition={{ ...spring.soft, delay: 0.3 + index * 0.04 }}>
                    <span className={`health-row__dot${warn ? ' health-row__dot--warn' : ''}`} />
                    <span className="mono-cell" style={{ color: 'var(--ink)' }}>{service}</span>
                    <span>{query.isError ? '未知' : warn ? '降级' : '正常'}</span>
                  </motion.div>
                )
              })}
            </div>
          </motion.section>
        </div>
      </div>

      <div className="admin-grid">
        <motion.section className="card card--pad" initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.32 }}>
          <div className="card__head">
            <div>
              <div className="card__title"><ThumbsDown />待修订文档</div>
              <div className="card__sub">被引用次数多、差评率高的原文，优先安排修订</div>
            </div>
            <Link to="/admin/feedback" className="card__link">看反馈 <ArrowRight /></Link>
          </div>
          {qualityQuery.isLoading ? <SkeletonRows rows={3} /> : (qualityQuery.data?.length ?? 0) === 0 ? (
            <p className="muted-note">暂无数据</p>
          ) : (
            <ul className="legend-list">
              {(qualityQuery.data ?? []).map((row) => (
                <li key={row.documentId}>
                  <i style={{ background: row.negativeRate >= 30 ? '#ef6b80' : '#f5b94c' }} />
                  <span style={{ flex: 1, minWidth: 0, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                    {row.title}
                  </span>
                  <span className="mono-cell" style={{ marginRight: 10, color: 'var(--ink-3)' }}>
                    {row.citeCount} 次引用
                  </span>
                  <strong style={{ color: row.negativeRate >= 30 ? '#ef6b80' : undefined }}>
                    {row.negativeRate.toFixed(1)}%
                  </strong>
                </li>
              ))}
            </ul>
          )}
        </motion.section>

        <motion.section className="card card--pad" initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.36 }}>
          <div className="card__head">
            <div>
              <div className="card__title"><TrendingUp />近 7 天热门文档</div>
              <div className="card__sub">按被引用次数</div>
            </div>
            <span className="card__sub"><Sparkles style={{ width: 12, height: 12, display: 'inline', verticalAlign: -1 }} /> 实时</span>
          </div>
          {hotQuery.isLoading ? <SkeletonRows rows={3} /> : (hotQuery.data?.length ?? 0) === 0 ? (
            <p className="muted-note">暂无数据</p>
          ) : (
            <ul className="legend-list">
              {(hotQuery.data ?? []).map((row) => (
                <li key={row.documentId}>
                  <i style={{ background: '#3cb5a6' }} />
                  <span style={{ flex: 1, minWidth: 0, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap', color: 'var(--ink)' }}>
                    {row.title || `#${row.documentId}`}
                  </span>
                  <strong>{row.citations}</strong>
                </li>
              ))}
            </ul>
          )}
        </motion.section>
      </div>
    </>
  )
}
