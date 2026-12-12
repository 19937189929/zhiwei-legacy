import { animate, useInView, useMotionValue, useTransform, motion } from 'framer-motion'
import { useEffect, useRef } from 'react'
import { formatNumber } from '@/lib/format'

/**
 * 数字滚动。进入视口后从 0 弹到目标值；值变化时从当前值过渡，不会归零重播。
 */
export function CountUp({ value, duration = 1.1, format = formatNumber }: { value: number; duration?: number; format?: (value: number) => string }) {
  const ref = useRef<HTMLSpanElement>(null)
  const inView = useInView(ref, { once: true, margin: '-40px' })
  const motionValue = useMotionValue(0)
  const text = useTransform(motionValue, (latest) => format(Math.round(latest)))

  useEffect(() => {
    if (!inView) return
    const controls = animate(motionValue, value, { duration, ease: [0.16, 1, 0.3, 1] })
    return () => controls.stop()
  }, [inView, value, duration, motionValue])

  return <motion.span ref={ref} className="num">{text}</motion.span>
}
