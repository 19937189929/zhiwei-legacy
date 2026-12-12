import type { Transition, Variants } from 'framer-motion'

/**
 * 全站动效参数。
 * 进场用弹簧（有质量感），退场用快速 ease-in（不拖泥带水），两者刻意不同。
 * 时长只有三档：micro 140ms / element 240ms / scene 600ms。
 */
export const spring = {
  soft: { type: 'spring', stiffness: 260, damping: 28, mass: 0.9 } satisfies Transition,
  pop: { type: 'spring', stiffness: 420, damping: 30 } satisfies Transition,
  bouncy: { type: 'spring', stiffness: 220, damping: 18 } satisfies Transition,
}

export const easeOut = [0.16, 1, 0.3, 1] as const
export const easeIn = [0.7, 0, 0.84, 0] as const

export const exitFast: Transition = { duration: 0.14, ease: easeIn }

/** 页面切换：轻微上移 + 淡入，退出更快 */
export const pageVariants: Variants = {
  initial: { opacity: 0, y: 14 },
  enter: { opacity: 1, y: 0, transition: { duration: 0.42, ease: easeOut } },
  exit: { opacity: 0, y: -6, transition: exitFast },
}

/** 列表容器：子元素错峰进场，最多错峰 6 个，之后同时出现 */
export const listVariants: Variants = {
  initial: {},
  enter: { transition: { staggerChildren: 0.045, delayChildren: 0.04 } },
}

export const itemVariants: Variants = {
  initial: { opacity: 0, y: 10 },
  enter: { opacity: 1, y: 0, transition: spring.soft },
  exit: { opacity: 0, y: -4, transition: exitFast },
}

export const popVariants: Variants = {
  initial: { opacity: 0, scale: 0.96, y: 8 },
  enter: { opacity: 1, scale: 1, y: 0, transition: spring.pop },
  exit: { opacity: 0, scale: 0.98, y: 4, transition: exitFast },
}
