import * as Dialog from '@radix-ui/react-dialog'
import { X } from 'lucide-react'
import clsx from 'clsx'
import type { ReactNode } from 'react'

interface Props {
  open: boolean
  onOpenChange: (open: boolean) => void
  title: string
  description?: string
  icon?: ReactNode
  tone?: 'default' | 'danger'
  variant?: 'dialog' | 'sheet'
  wide?: boolean
  footer?: ReactNode
  children?: ReactNode
}

/**
 * 模态层。dialog 居中弹出（弹簧放大），sheet 从右侧滑入。
 * 关闭动画由 data-state=closed 驱动，Radix 会等动画结束再卸载。
 */
export function Modal({
  open,
  onOpenChange,
  title,
  description,
  icon,
  tone = 'default',
  variant = 'dialog',
  wide,
  footer,
  children,
}: Props) {
  return (
    <Dialog.Root open={open} onOpenChange={onOpenChange}>
      <Dialog.Portal>
        <Dialog.Overlay className="overlay" />
        <Dialog.Content
          className={clsx(variant === 'sheet' ? 'sheet' : 'dialog', wide && 'dialog--wide')}
          aria-describedby={description ? undefined : undefined}
        >
          <div className="modal__head">
            {icon && <span className={clsx('modal__icon', tone === 'danger' && 'modal__icon--danger')}>{icon}</span>}
            <div>
              <Dialog.Title className="modal__title">{title}</Dialog.Title>
              {description ? (
                <Dialog.Description className="modal__desc">{description}</Dialog.Description>
              ) : (
                <Dialog.Description className="sr-only">{title}</Dialog.Description>
              )}
            </div>
            <Dialog.Close className="modal__close" aria-label="关闭">
              <X />
            </Dialog.Close>
          </div>
          {children && <div className="modal__body">{children}</div>}
          {footer && <div className="modal__foot">{footer}</div>}
        </Dialog.Content>
      </Dialog.Portal>
    </Dialog.Root>
  )
}
