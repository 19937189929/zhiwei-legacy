import { motion } from 'framer-motion'

/**
 * 品牌标识：一枚"镜片"——外环是聚焦，内部三道横线是被读懂的文字，右上角的藤黄点是被高亮的那一句。
 */
export function BrandMark({ size = 34, tone = 'light' }: { size?: number; tone?: 'light' | 'dark' }) {
  const ring = tone === 'dark' ? '#e6eeeb' : '#1b6d65'
  const fill = tone === 'dark' ? '#1d313b' : '#ecf6f3'
  return (
    <svg width={size} height={size} viewBox="0 0 40 40" fill="none" aria-hidden="true">
      <circle cx="18" cy="18" r="13" fill={fill} stroke={ring} strokeWidth="3" />
      <path d="M12 15h12M12 20.5h8" stroke={ring} strokeWidth="2.6" strokeLinecap="round" />
      <path d="M27.5 27.5L35 35" stroke={ring} strokeWidth="4" strokeLinecap="round" />
      <motion.circle
        cx="25"
        cy="11"
        r="3.4"
        fill="#f0a72c"
        initial={{ scale: 0 }}
        animate={{ scale: [0, 1.25, 1] }}
        transition={{ duration: 0.6, delay: 0.2 }}
      />
    </svg>
  )
}

export function BrandWordmark({ tone = 'light' }: { tone?: 'light' | 'dark' }) {
  return (
    <span className="wordmark" data-tone={tone}>
      <BrandMark size={32} tone={tone} />
      <span className="wordmark__text">
        <strong>知微</strong>
        <small>ZHIWEI</small>
      </span>
    </span>
  )
}
