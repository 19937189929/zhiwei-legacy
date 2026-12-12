import { motion } from 'framer-motion'
import type { ReactNode } from 'react'
import { spring } from '@/lib/motion'

/**
 * 页面标题。顶栏已有面包屑，这里只保留标题、图标和操作按钮；
 * 小标题（eyebrow）与标题相同时不再重复显示。
 */
export function PageHeader({
  eyebrow,
  icon,
  title,
  description,
  actions,
}: {
  eyebrow: string
  icon?: ReactNode
  title: string
  description?: string
  actions?: ReactNode
}) {
  return (
    <header className="page-head">
      <div className="page-head__main">
        {icon && (
          <motion.span
            className="page-head__icon"
            initial={{ opacity: 0, scale: 0.6, rotate: -12 }}
            animate={{ opacity: 1, scale: 1, rotate: 0 }}
            transition={spring.pop}
          >
            {icon}
          </motion.span>
        )}
        <div>
          {eyebrow !== title && (
            <motion.div
              className="page-head__eyebrow"
              initial={{ opacity: 0, x: -8 }}
              animate={{ opacity: 1, x: 0 }}
              transition={{ ...spring.soft, delay: 0.04 }}
            >
              {eyebrow}
            </motion.div>
          )}
          <motion.h1 initial={{ opacity: 0, y: 10 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.06 }}>
            {title}
          </motion.h1>
          {description && (
            <motion.p initial={{ opacity: 0 }} animate={{ opacity: 1 }} transition={{ duration: 0.4, delay: 0.16 }}>
              {description}
            </motion.p>
          )}
        </div>
      </div>
      {actions && (
        <motion.div
          className="page-head__actions"
          initial={{ opacity: 0, y: 8 }}
          animate={{ opacity: 1, y: 0 }}
          transition={{ ...spring.soft, delay: 0.12 }}
        >
          {actions}
        </motion.div>
      )}
    </header>
  )
}
