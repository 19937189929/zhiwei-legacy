import { forwardRef, type ButtonHTMLAttributes, type ReactNode } from 'react'
import clsx from 'clsx'

type Variant = 'primary' | 'secondary' | 'ghost' | 'danger' | 'accent'

interface Props extends ButtonHTMLAttributes<HTMLButtonElement> {
  variant?: Variant
  size?: 'sm' | 'md'
  icon?: ReactNode
  iconOnly?: boolean
  loading?: boolean
  block?: boolean
}

/**
 * 按钮。主按钮带扫光动效，按压时有轻微下沉。
 * loading 时保留宽度、替换图标为旋转环，避免按钮跳动。
 */
export const Button = forwardRef<HTMLButtonElement, Props>(function Button(
  { variant = 'secondary', size = 'md', icon, iconOnly, loading, block, className, children, disabled, ...rest },
  ref,
) {
  return (
    <button
      ref={ref}
      className={clsx(
        'btn',
        `btn--${variant}`,
        size === 'sm' && 'btn--sm',
        iconOnly && 'btn--icon',
        block && 'btn--block',
        'pressable',
        className,
      )}
      disabled={disabled || loading}
      {...rest}
    >
      {loading ? <span className="btn__spinner" aria-hidden="true" /> : icon}
      {!iconOnly && children}
      {iconOnly && <span className="sr-only">{children}</span>}
    </button>
  )
})
