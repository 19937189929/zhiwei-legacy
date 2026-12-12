import { motion, LayoutGroup } from 'framer-motion'
import clsx from 'clsx'
import { useId, type ReactNode } from 'react'
import { spring } from '@/lib/motion'

export interface SegmentOption<T extends string> {
  value: T
  label: string
  icon?: ReactNode
}

/**
 * 分段控件。选中态背景用 layoutId 在选项间滑动，而不是硬切。
 */
export function Segmented<T extends string>({
  value,
  onChange,
  options,
  ariaLabel,
}: {
  value: T
  onChange: (value: T) => void
  options: SegmentOption<T>[]
  ariaLabel?: string
}) {
  const id = useId()
  return (
    <LayoutGroup id={id}>
      <div className="segmented" role="tablist" aria-label={ariaLabel}>
        {options.map((option) => {
          const active = option.value === value
          return (
            <button
              key={option.value}
              type="button"
              role="tab"
              aria-selected={active}
              className={clsx('segmented__item', active && 'is-active')}
              onClick={() => onChange(option.value)}
            >
              {active && <motion.span layoutId="thumb" className="segmented__thumb" transition={spring.pop} />}
              {option.icon}
              {option.label}
            </button>
          )
        })}
      </div>
    </LayoutGroup>
  )
}
