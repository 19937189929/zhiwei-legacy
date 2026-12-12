import * as RadixSelect from '@radix-ui/react-select'
import { Check, ChevronDown, ChevronUp } from 'lucide-react'
import clsx from 'clsx'

export interface SelectOption {
  value: string
  label: string
}

interface Props {
  value: string
  onChange: (value: string) => void
  options: SelectOption[]
  placeholder?: string
  block?: boolean
  ariaLabel?: string
  id?: string
}

/**
 * 下拉选择。Radix 负责键盘与无障碍，样式与动画自定义。
 * Radix Select 不允许空字符串作为值，这里用 "__all__" 代替"全部"。
 * 选项多时面板限高滚动（见 components.css 的 .popover-panel--select），上下各有一个滚动提示按钮，
 * 悬停即滚动，键盘上下键也会自动滚到高亮项。
 */
const EMPTY = '__all__'

export function Select({ value, onChange, options, placeholder, block, ariaLabel, id }: Props) {
  return (
    <RadixSelect.Root
      value={value === '' ? EMPTY : value}
      onValueChange={(next) => onChange(next === EMPTY ? '' : next)}
    >
      <RadixSelect.Trigger id={id} className={clsx('select-trigger', block && 'select-trigger--block')} aria-label={ariaLabel}>
        <RadixSelect.Value placeholder={placeholder} />
        <RadixSelect.Icon asChild>
          <ChevronDown />
        </RadixSelect.Icon>
      </RadixSelect.Trigger>
      <RadixSelect.Portal>
        <RadixSelect.Content className="popover-panel popover-panel--select" position="popper" sideOffset={6} collisionPadding={12}>
          <RadixSelect.ScrollUpButton className="select-scroll-btn">
            <ChevronUp />
          </RadixSelect.ScrollUpButton>
          <RadixSelect.Viewport className="select-viewport">
            {options.map((option) => (
              <RadixSelect.Item
                key={option.value || EMPTY}
                value={option.value === '' ? EMPTY : option.value}
                className="select-item"
              >
                <RadixSelect.ItemText>{option.label}</RadixSelect.ItemText>
                <RadixSelect.ItemIndicator>
                  <Check className="select-item__check" />
                </RadixSelect.ItemIndicator>
              </RadixSelect.Item>
            ))}
          </RadixSelect.Viewport>
          <RadixSelect.ScrollDownButton className="select-scroll-btn">
            <ChevronDown />
          </RadixSelect.ScrollDownButton>
        </RadixSelect.Content>
      </RadixSelect.Portal>
    </RadixSelect.Root>
  )
}
