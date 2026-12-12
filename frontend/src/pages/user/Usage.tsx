import { useState } from 'react'
import { motion } from 'framer-motion'
import { useQuery } from '@tanstack/react-query'
import { CalendarDays, Coins, Gauge, MessagesSquare, ArrowDownToLine, ArrowUpFromLine } from 'lucide-react'
import { PageHeader } from '@/components/layout/PageHeader'
import { AreaTrend, BarTrend, RadialProgress } from '@/components/charts/Charts'
import { CountUp } from '@/components/ui/CountUp'
import { Segmented } from '@/components/ui/Segmented'
import { SkeletonRows } from '@/components/ui/Feedback'
import { chatApi, userApi } from '@/lib/api'
import { formatCompact, formatLimit, formatNumber, formatPercent } from '@/lib/format'
import { itemVariants, listVariants, spring } from '@/lib/motion'

type Range = '7' | '14' | '30'

export function UsagePage() {
  const [range, setRange] = useState<Range>('14')
  const usageQuery = useQuery({ queryKey: ['usage', Number(range)], queryFn: () => chatApi.usage(Number(range)) })
  const quotaQuery = useQuery({ queryKey: ['quota'], queryFn: userApi.quota })

  const usage = usageQuery.data
  const quota = quotaQuery.data
  // 额度默认不限（企业内部管控，管理员单独设了上限才有百分比）
  const unlimited = quota != null && quota.monthlyLimit == null
  const used = formatPercent(quota?.usedTokens ?? 0, quota?.monthlyLimit ?? 0)
  const points = usage?.points ?? []
  const trend = points.map((point) => ({ date: point.date, input: point.tokensIn, output: point.tokensOut }))
  const bars = points.map((point) => ({ date: point.date, messages: point.messages }))
  const avg = usage?.messages ? Math.round((usage.tokensIn + usage.tokensOut) / usage.messages) : 0

  const cards = [
    { label: '回答数', value: usage?.messages ?? 0, icon: <MessagesSquare />, tone: '' },
    { label: '输入 Tokens', value: usage?.tokensIn ?? 0, icon: <ArrowDownToLine />, tone: 'slate' },
    { label: '输出 Tokens', value: usage?.tokensOut ?? 0, icon: <ArrowUpFromLine />, tone: 'amber' },
    { label: '平均每次消耗', value: avg, icon: <Coins />, tone: 'rouge' },
  ]

  return (
    <>
      <PageHeader
        eyebrow="用量与额度"
        icon={<Gauge />}
        title="用量分析"
        actions={
          <Segmented<Range>
            value={range}
            onChange={setRange}
            ariaLabel="时间范围"
            options={[
              { value: '7', label: '7 天' },
              { value: '14', label: '14 天' },
              { value: '30', label: '30 天' },
            ]}
          />
        }
      />

      <div className="usage-top">
        <motion.section className="card card--pad quota-card" initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={spring.soft}>
          <div className="card__head" style={{ width: '100%' }}>
            <div className="card__title"><CalendarDays />本月额度</div>
            <span className="card__sub">{quota?.period}</span>
          </div>
          <RadialProgress percent={unlimited ? 0 : used} size={190} stroke={16}>
            <strong className="num">{unlimited ? formatCompact(quota?.usedTokens ?? 0) : `${used}%`}</strong>
            <span style={{ color: 'var(--ink-3)' }}>{unlimited ? '本月已用 · 不限额' : '已使用'}</span>
          </RadialProgress>
          <div className="quota-card__rows">
            <div><span>已用</span><strong className="num">{formatNumber(quota?.usedTokens ?? 0)}</strong></div>
            <div><span>剩余</span><strong className="num">{quota?.remaining == null ? '不限' : formatNumber(quota.remaining)}</strong></div>
            <div><span>月度上限</span><strong className="num">{formatLimit(quota?.monthlyLimit, formatNumber, '已暂停')}</strong></div>
          </div>
        </motion.section>

        <div className="stack">
          <motion.div className="stat-grid" variants={listVariants} initial="initial" animate="enter" key={range}>
            {cards.map((card) => (
              <motion.div key={card.label} className="card stat" variants={itemVariants}>
                <span className={`stat__icon${card.tone ? ` stat__icon--${card.tone}` : ''}`}>{card.icon}</span>
                <div className="stat__label">{card.label}</div>
                <div className="stat__value"><CountUp value={card.value} format={card.value > 99999 ? formatCompact : formatNumber} /></div>
              </motion.div>
            ))}
          </motion.div>

          <motion.section className="card card--pad" initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.1 }}>
            <div className="card__head">
              <div>
                <div className="card__title"><Coins />Token 消耗</div>
                <div className="card__sub">输入与输出分开统计</div>
              </div>
              <div className="chart-legend">
                <span><i style={{ background: '#3f5d78' }} />输入</span>
                <span><i style={{ background: '#f0a72c' }} />输出</span>
              </div>
            </div>
            {usageQuery.isLoading ? <SkeletonRows rows={3} /> : (
              <AreaTrend
                key={range}
                data={trend}
                height={240}
                unit=" tokens"
                series={[
                  { key: 'input', label: '输入', color: '#3f5d78' },
                  { key: 'output', label: '输出', color: '#f0a72c' },
                ]}
              />
            )}
          </motion.section>
        </div>
      </div>

      <motion.section className="card card--pad" style={{ marginTop: 18 }} initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.16 }}>
        <div className="card__head">
          <div>
            <div className="card__title"><MessagesSquare />每日回答数</div>
            
          </div>
        </div>
        <BarTrend key={range} data={bars} dataKey="messages" label="回答" unit=" 条" height={220} />
      </motion.section>
    </>
  )
}
