import { Command } from 'cmdk'
import * as Dialog from '@radix-ui/react-dialog'
import { Search } from 'lucide-react'
import { useNavigate } from 'react-router-dom'
import type { ReactNode } from 'react'

export interface CommandEntry {
  id: string
  label: string
  group: string
  icon: ReactNode
  to?: string
  hint?: string
  run?: () => void
}

/**
 * 命令面板（⌘K）。把导航、常用操作放进同一个入口，键盘即可完成跳转。
 */
export function CommandPalette({ open, onOpenChange, entries }: { open: boolean; onOpenChange: (open: boolean) => void; entries: CommandEntry[] }) {
  const navigate = useNavigate()
  const groups = Array.from(new Set(entries.map((entry) => entry.group)))

  const select = (entry: CommandEntry) => {
    onOpenChange(false)
    if (entry.run) entry.run()
    else if (entry.to) navigate(entry.to)
  }

  return (
    <Dialog.Root open={open} onOpenChange={onOpenChange}>
      <Dialog.Portal>
        <Dialog.Overlay className="overlay" />
        <Dialog.Content className="cmdk" aria-label="命令面板">
          <Dialog.Title className="sr-only">命令面板</Dialog.Title>
          <Dialog.Description className="sr-only">搜索页面或操作</Dialog.Description>
          <Command loop>
            <div className="cmdk__input-wrap">
              <Search />
              <Command.Input className="cmdk__input" placeholder="搜索页面或操作…" autoFocus />
              <span className="kbd">ESC</span>
            </div>
            <Command.List className="cmdk__list">
              <Command.Empty className="cmdk__empty">没有匹配的页面或操作</Command.Empty>
              {groups.map((group) => (
                <Command.Group key={group} heading={group} className="cmdk__group">
                  {entries
                    .filter((entry) => entry.group === group)
                    .map((entry) => (
                      <Command.Item
                        key={entry.id}
                        value={`${entry.label} ${entry.hint ?? ''}`}
                        className="cmdk__item"
                        onSelect={() => select(entry)}
                      >
                        {entry.icon}
                        {entry.label}
                        {entry.hint && <span className="hint">{entry.hint}</span>}
                      </Command.Item>
                    ))}
                </Command.Group>
              ))}
            </Command.List>
            <div className="cmdk__foot">
              <span><span className="kbd">↑↓</span> 选择</span>
              <span><span className="kbd">Enter</span> 打开</span>
            </div>
          </Command>
        </Dialog.Content>
      </Dialog.Portal>
    </Dialog.Root>
  )
}
