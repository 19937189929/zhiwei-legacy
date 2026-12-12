import * as Menu from '@radix-ui/react-dropdown-menu'
import clsx from 'clsx'
import type { ReactNode } from 'react'

export interface MenuAction {
  label: string
  icon?: ReactNode
  danger?: boolean
  disabled?: boolean
  onSelect: () => void
  separatorBefore?: boolean
}

export function DropdownMenu({
  trigger,
  actions,
  align = 'end',
  header,
}: {
  trigger: ReactNode
  actions: MenuAction[]
  align?: 'start' | 'end'
  /** 菜单顶部的说明区（如当前企业、部门、角色），不可选中。 */
  header?: ReactNode
}) {
  return (
    <Menu.Root>
      <Menu.Trigger asChild>{trigger}</Menu.Trigger>
      <Menu.Portal>
        <Menu.Content className="popover-panel popover-panel--menu" align={align} sideOffset={6} collisionPadding={12} style={{ minWidth: 168 }}>
          {header && (
            <>
              <Menu.Label className="menu-header">{header}</Menu.Label>
              <Menu.Separator className="menu-sep" />
            </>
          )}
          {actions.map((action) => (
            <div key={action.label}>
              {action.separatorBefore && <Menu.Separator className="menu-sep" />}
              <Menu.Item
                className={clsx('menu-item', action.danger && 'menu-item--danger')}
                disabled={action.disabled}
                onSelect={action.onSelect}
              >
                {action.icon}
                {action.label}
              </Menu.Item>
            </div>
          ))}
        </Menu.Content>
      </Menu.Portal>
    </Menu.Root>
  )
}
