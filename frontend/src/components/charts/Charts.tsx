import {
  Area,
  AreaChart,
  Bar,
  BarChart,
  CartesianGrid,
  Cell,
  Pie,
  PieChart,
  ResponsiveContainer,
  Tooltip,
  XAxis,
  YAxis,
} from 'recharts'
import { motion } from 'framer-motion'
import { formatCompact, formatNumber, formatShortDate } from '@/lib/format'

/**
 * 图表统一封装。
 * - 动画交给 Recharts 内置（首次渲染从基线生长），时长与全站 scene 档对齐；
 * - Tooltip 自定义为深色卡片，与站内 tooltip 风格一致；
 * - 坐标轴去掉轴线，只保留虚线网格，减少视觉噪音。
 */

export interface SeriesDef {
  key: string
  label: string
  color: string
}

interface TooltipEntry {
  dataKey?: string | number
  value?: number
  color?: string
  name?: string
}

function ChartTooltip({ active, payload, label, unit }: { active?: boolean; payload?: TooltipEntry[]; label?: string; unit?: string }) {
  if (!active || !payload?.length) return null
  return (
    <div className="chart-tip">
      <div className="chart-tip__label">{label ? formatShortDate(label) : ''}</div>
      {payload.map((entry) => (
        <div key={String(entry.dataKey)} className="chart-tip__row">
          <span className="chart-tip__dot" style={{ background: entry.color }} />
          <span>{entry.name}</span>
          <strong className="num">{formatNumber(entry.value ?? 0)}{unit}</strong>
        </div>
      ))}
    </div>
  )
}

const axisProps = {
  tickLine: false,
  axisLine: false,
  tick: { fill: '#7f8f99', fontSize: 11 },
} as const

export function AreaTrend({
  data,
  series,
  height = 260,
  unit = '',
  dark = false,
}: {
  data: Array<Record<string, number | string>>
  series: SeriesDef[]
  height?: number
  unit?: string
  dark?: boolean
}) {
  return (
    <div style={{ width: '100%', height }}>
      <ResponsiveContainer>
        <AreaChart data={data} margin={{ top: 10, right: 6, left: 0, bottom: 0 }}>
          <defs>
            {series.map((item) => (
              <linearGradient key={item.key} id={`grad-${item.key}`} x1="0" y1="0" x2="0" y2="1">
                <stop offset="0%" stopColor={item.color} stopOpacity={0.32} />
                <stop offset="100%" stopColor={item.color} stopOpacity={0} />
              </linearGradient>
            ))}
          </defs>
          <CartesianGrid vertical={false} strokeDasharray="3 6" stroke={dark ? '#26404b' : '#dbe5e1'} />
          <XAxis dataKey="date" {...axisProps} tickFormatter={formatShortDate} minTickGap={18} />
          <YAxis {...axisProps} tickFormatter={(value) => formatCompact(Number(value))} width={44} />
          <Tooltip
            content={<ChartTooltip unit={unit} />}
            cursor={{ stroke: dark ? '#93a7ae' : '#a9b6bd', strokeDasharray: '4 4' }}
          />
          {series.map((item, index) => (
            <Area
              key={item.key}
              type="monotone"
              dataKey={item.key}
              name={item.label}
              stroke={item.color}
              strokeWidth={2.4}
              fill={`url(#grad-${item.key})`}
              dot={false}
              activeDot={{ r: 5, strokeWidth: 3, stroke: dark ? '#0f1b22' : '#fff' }}
              animationDuration={1100}
              animationBegin={index * 160}
              animationEasing="ease-out"
            />
          ))}
        </AreaChart>
      </ResponsiveContainer>
    </div>
  )
}

export function BarTrend({
  data,
  dataKey,
  label,
  height = 200,
  unit = '',
  highlightLast = true,
  dark = false,
}: {
  data: Array<Record<string, number | string>>
  dataKey: string
  label: string
  height?: number
  unit?: string
  highlightLast?: boolean
  dark?: boolean
}) {
  const base = dark ? '#3cb5a6' : '#1b6d65'
  const accent = dark ? '#f5b94c' : '#f0a72c'
  return (
    <div style={{ width: '100%', height }}>
      <ResponsiveContainer>
        <BarChart data={data} margin={{ top: 10, right: 4, left: 0, bottom: 0 }}>
          <CartesianGrid vertical={false} strokeDasharray="3 6" stroke={dark ? '#26404b' : '#dbe5e1'} />
          <XAxis dataKey="date" {...axisProps} tickFormatter={formatShortDate} minTickGap={14} />
          <YAxis {...axisProps} allowDecimals={false} tickFormatter={(value) => formatCompact(Number(value))} width={40} />
          <Tooltip content={<ChartTooltip unit={unit} />} cursor={{ fill: dark ? 'rgba(60,181,166,0.08)' : 'rgba(27,109,101,0.06)', radius: 8 }} />
          <Bar dataKey={dataKey} name={label} radius={[7, 7, 3, 3]} maxBarSize={26} animationDuration={900} animationEasing="ease-out">
            {data.map((_, index) => (
              <Cell
                key={index}
                fill={highlightLast && index === data.length - 1 ? accent : base}
                fillOpacity={highlightLast && index === data.length - 1 ? 1 : 0.85}
              />
            ))}
          </Bar>
        </BarChart>
      </ResponsiveContainer>
    </div>
  )
}

/**
 * 环形占比。中心数字跟随动画；扇区按顺序展开。
 */
export function Donut({
  data,
  size = 180,
  centerLabel,
  centerValue,
  dark = false,
}: {
  data: Array<{ name: string; value: number; color: string }>
  size?: number
  centerLabel: string
  centerValue: string
  dark?: boolean
}) {
  const total = data.reduce((sum, item) => sum + item.value, 0)
  const safe = total > 0 ? data : [{ name: '暂无数据', value: 1, color: dark ? '#26404b' : '#dbe5e1' }]
  return (
    <div className="donut" style={{ width: size, height: size }}>
      <ResponsiveContainer>
        <PieChart>
          <Pie
            data={safe}
            dataKey="value"
            nameKey="name"
            innerRadius="72%"
            outerRadius="100%"
            paddingAngle={total > 0 ? 3 : 0}
            cornerRadius={6}
            stroke="none"
            startAngle={90}
            endAngle={-270}
            animationDuration={1100}
            animationEasing="ease-out"
          >
            {safe.map((item) => (
              <Cell key={item.name} fill={item.color} />
            ))}
          </Pie>
        </PieChart>
      </ResponsiveContainer>
      <div className="donut__center">
        <motion.strong
          className="num"
          initial={{ opacity: 0, scale: 0.8 }}
          animate={{ opacity: 1, scale: 1 }}
          transition={{ delay: 0.4, type: 'spring', stiffness: 260, damping: 20 }}
        >
          {centerValue}
        </motion.strong>
        <span>{centerLabel}</span>
      </div>
    </div>
  )
}

/**
 * 径向进度：用于额度。SVG 描边动画，比 div 进度条更有分量。
 */
export function RadialProgress({ percent, size = 150, stroke = 12, color: fixedColor, children }: { percent: number; size?: number; stroke?: number; color?: string; children?: React.ReactNode }) {
  const radius = (size - stroke) / 2
  const circumference = 2 * Math.PI * radius
  const clamped = Math.max(0, Math.min(100, percent))
  // 默认按"已使用"语义着色：越满越警示；传入 color 时使用固定颜色（例如展示剩余额度）
  const color = fixedColor ?? (clamped >= 90 ? '#d2425a' : clamped >= 70 ? '#f0a72c' : '#1b6d65')
  return (
    <div className="radial" style={{ width: size, height: size }}>
      <svg width={size} height={size} viewBox={`0 0 ${size} ${size}`}>
        <circle cx={size / 2} cy={size / 2} r={radius} stroke="#e3ece9" strokeWidth={stroke} fill="none" />
        <motion.circle
          cx={size / 2}
          cy={size / 2}
          r={radius}
          stroke={color}
          strokeWidth={stroke}
          strokeLinecap="round"
          fill="none"
          strokeDasharray={circumference}
          initial={{ strokeDashoffset: circumference }}
          animate={{ strokeDashoffset: circumference * (1 - clamped / 100) }}
          transition={{ duration: 1.3, ease: [0.16, 1, 0.3, 1], delay: 0.15 }}
          style={{ rotate: -90, transformOrigin: '50% 50%' }}
        />
      </svg>
      <div className="radial__center">{children}</div>
    </div>
  )
}

/**
 * 迷你折线：指标卡里的趋势暗示，不带坐标轴。
 */
export function Sparkline({ values, color = '#1b6d65', height = 40 }: { values: number[]; color?: string; height?: number }) {
  const data = values.map((value, index) => ({ index, value }))
  const id = `spark-${color.replace('#', '')}`
  return (
    <div style={{ width: '100%', height }}>
      <ResponsiveContainer>
        <AreaChart data={data} margin={{ top: 4, right: 0, left: 0, bottom: 0 }}>
          <defs>
            <linearGradient id={id} x1="0" y1="0" x2="0" y2="1">
              <stop offset="0%" stopColor={color} stopOpacity={0.35} />
              <stop offset="100%" stopColor={color} stopOpacity={0} />
            </linearGradient>
          </defs>
          <Area type="monotone" dataKey="value" stroke={color} strokeWidth={2} fill={`url(#${id})`} dot={false} animationDuration={1200} />
        </AreaChart>
      </ResponsiveContainer>
    </div>
  )
}
