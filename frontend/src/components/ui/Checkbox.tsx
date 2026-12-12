import { Check, Minus } from 'lucide-react'
import clsx from 'clsx'
import type { ReactNode } from 'react'

/**
 * 三态复选框。indeterminate 表示"部分选中"（子节点没有全选）。
 * 用 button 实现而不是原生 input，方便统一两套主题下的样式。
 */
export function Checkbox({
  checked,
  indeterminate,
  onChange,
  disabled,
  label,
  className,
}: {
  checked: boolean
  indeterminate?: boolean
  onChange?: (checked: boolean) => void
  disabled?: boolean
  label?: ReactNode
  className?: string
}) {
  const state = indeterminate ? 'mixed' : checked
  return (
    <button
      type="button"
      role="checkbox"
      aria-checked={state}
      disabled={disabled}
      className={clsx('check', checked && !indeterminate && 'is-checked', indeterminate && 'is-mixed', className)}
      onClick={(event) => {
        event.stopPropagation()
        onChange?.(!checked || !!indeterminate)
      }}
    >
      <span className="check__box" aria-hidden="true">
        {indeterminate ? <Minus /> : checked ? <Check /> : null}
      </span>
      {label !== undefined && <span className="check__label">{label}</span>}
    </button>
  )
}
