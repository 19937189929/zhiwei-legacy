import type { ComponentType } from 'react'
import {
  Activity,
  Bell,
  Bot,
  Building2,
  Circle,
  ClipboardCheck,
  ClipboardList,
  Coins,
  Download,
  FileStack,
  Gauge,
  LayoutDashboard,
  LayoutGrid,
  Library,
  ListTree,
  MessageSquareText,
  MessageSquareWarning,
  MessagesSquare,
  Network,
  Package,
  Receipt,
  ScrollText,
  SearchX,
  ShieldCheck,
  UserRound,
  Users,
} from 'lucide-react'

type IconComponent = ComponentType<{ className?: string }>

/**
 * 后端菜单只存 lucide 图标名。这里显式列出用到的图标（而不是 import *），
 * 保证打包时能 tree-shake；未知名字回落到一个小圆点。
 */
const ICONS: Record<string, IconComponent> = {
  Activity,
  Bell,
  Bot,
  Building2,
  ClipboardCheck,
  ClipboardList,
  Coins,
  Download,
  FileStack,
  Gauge,
  LayoutDashboard,
  LayoutGrid,
  Library,
  ListTree,
  MessageSquareText,
  MessageSquareWarning,
  MessagesSquare,
  Network,
  Package,
  Receipt,
  ScrollText,
  SearchX,
  ShieldCheck,
  UserRound,
  Users,
}

export const MENU_ICON_NAMES = Object.keys(ICONS)

export function menuIcon(name?: string | null): IconComponent {
  return (name && ICONS[name]) || Circle
}

export function MenuIcon({ name, className }: { name?: string | null; className?: string }) {
  const Icon = menuIcon(name)
  return <Icon className={className} />
}
