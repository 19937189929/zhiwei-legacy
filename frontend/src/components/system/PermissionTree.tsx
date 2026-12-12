import { useMemo, useState } from 'react'
import { AnimatePresence, motion } from 'framer-motion'
import { ChevronRight, Search, X } from 'lucide-react'
import clsx from 'clsx'
import { Checkbox } from '@/components/ui/Checkbox'
import { menuIcon } from '@/components/layout/menuIcons'
import { MENU_SCOPE_LABEL, sortMenus } from '@/lib/menus'
import { spring } from '@/lib/motion'
import type { MenuNode } from '@/lib/types'

interface Index {
  byId: Map<string, MenuNode>
  parent: Map<string, string>
  descendants: Map<string, string[]>
  all: string[]
}

function buildIndex(nodes: MenuNode[]): Index {
  const byId = new Map<string, MenuNode>()
  const parent = new Map<string, string>()
  const descendants = new Map<string, string[]>()
  const all: string[] = []
  const walk = (node: MenuNode, parentId?: string): string[] => {
    byId.set(node.id, node)
    all.push(node.id)
    if (parentId) parent.set(node.id, parentId)
    const desc: string[] = []
    ;(node.children ?? []).forEach((child) => {
      desc.push(child.id, ...walk(child, node.id))
    })
    descendants.set(node.id, desc)
    return desc
  }
  nodes.forEach((node) => walk(node))
  return { byId, parent, descendants, all }
}

/**
 * 规范化提交给后端的菜单 ID：
 * 1. 任何被选中的节点，其祖先（菜单、目录）一并带上——勾了按钮就意味着拥有它所在的菜单；
 * 2. 去掉下面一个都没选的目录（目录本身没有意义）。
 * 菜单（M）即使一个按钮都没勾也保留，表示"只读访问"。
 */
export function normalizeMenuIds(menus: MenuNode[], ids: Iterable<string>): string[] {
  const index = buildIndex(menus)
  const set = new Set<string>()
  for (const id of ids) {
    if (!index.byId.has(id)) continue
    let current: string | undefined = id
    while (current) {
      set.add(current)
      current = index.parent.get(current)
    }
  }
  index.byId.forEach((node, id) => {
    if (node.type === 'D' && set.has(id) && !(index.descendants.get(id) ?? []).some((child) => set.has(child))) {
      set.delete(id)
    }
  })
  return index.all.filter((id) => set.has(id))
}

/** 菜单卡片里展示的一个菜单：自身 + 直属按钮 + 下级菜单（拍平，下级菜单在卡片里缩进显示）。 */
interface MenuCard {
  menu: MenuNode
  buttons: MenuNode[]
  subMenus: MenuCard[]
}

function toCard(menu: MenuNode): MenuCard {
  const children = sortMenus(menu.children)
  return {
    menu,
    buttons: children.filter((child) => child.type === 'B'),
    subMenus: children.filter((child) => child.type !== 'B').map(toCard),
  }
}

/** 关键字命中：菜单名、按钮名、权限码任一包含即可；命中按钮时保留它所在的菜单卡片，只显示命中的按钮。 */
function filterCard(card: MenuCard, keyword: string): MenuCard | null {
  if (!keyword) return card
  const hit = (node: MenuNode) => node.name.toLowerCase().includes(keyword) || (node.perm ?? '').toLowerCase().includes(keyword)
  const subMenus = card.subMenus.map((sub) => filterCard(sub, keyword)).filter((sub): sub is MenuCard => !!sub)
  if (hit(card.menu)) return { ...card, subMenus: subMenus.length ? subMenus : card.subMenus }
  const buttons = card.buttons.filter(hit)
  if (!buttons.length && !subMenus.length) return null
  return { ...card, buttons, subMenus }
}

/**
 * 菜单权限：目录（工作台 / 运营控制台 / 平台）分组折叠，组内每个菜单一张卡片、按网格排列，
 * 卡片头是菜单本身，卡片里是它的按钮。
 * - 勾选菜单会勾选全部按钮，取消同理；只勾菜单不勾按钮表示"只能查看"；
 * - 勾选按钮会自动带上所在的菜单与目录；
 * - 父节点在"自己选中且子节点全选"时显示为勾，部分选中显示为横杠；
 * - 顶部搜索按名称或权限码过滤，批量操作只作用于全部节点。
 */
export function PermissionTree({
  menus,
  value,
  onChange,
  disabled,
}: {
  menus: MenuNode[]
  value: string[]
  onChange: (ids: string[]) => void
  disabled?: boolean
}) {
  const index = useMemo(() => buildIndex(menus), [menus])
  const selected = useMemo(() => new Set(value), [value])
  const [collapsed, setCollapsed] = useState<Set<string>>(new Set())
  const [keyword, setKeyword] = useState('')
  const needle = keyword.trim().toLowerCase()

  const stateOf = (id: string): { checked: boolean; mixed: boolean } => {
    const desc = index.descendants.get(id) ?? []
    const own = selected.has(id)
    if (desc.length === 0) return { checked: own, mixed: false }
    const picked = desc.filter((child) => selected.has(child)).length
    if (own && picked === desc.length) return { checked: true, mixed: false }
    if (own || picked > 0) return { checked: false, mixed: true }
    return { checked: false, mixed: false }
  }

  /** 某个节点（含自身）下已选 / 总数。 */
  const countOf = (id: string) => {
    const family = [id, ...(index.descendants.get(id) ?? [])]
    return { picked: family.filter((item) => selected.has(item)).length, total: family.length }
  }

  const toggle = (id: string) => {
    const next = new Set(selected)
    const { checked } = stateOf(id)
    const family = [id, ...(index.descendants.get(id) ?? [])]
    if (checked) {
      family.forEach((item) => next.delete(item))
    } else {
      family.forEach((item) => next.add(item))
      let parentId = index.parent.get(id)
      while (parentId) {
        next.add(parentId)
        parentId = index.parent.get(parentId)
      }
    }
    onChange(normalizeMenuIds(menus, next))
  }

  const total = index.all.length
  const count = value.filter((id) => index.byId.has(id)).length

  const renderButtons = (buttons: MenuNode[]) =>
    buttons.length > 0 && (
      <div className="perm-card__buttons">
        {buttons.map((button) => (
          <Checkbox
            key={button.id}
            className="perm-btn"
            checked={selected.has(button.id)}
            disabled={disabled}
            onChange={() => toggle(button.id)}
            label={<span title={button.perm ?? undefined}>{button.name}</span>}
          />
        ))}
      </div>
    )

  const renderCard = (card: MenuCard, nested = false) => {
    const { menu } = card
    const state = stateOf(menu.id)
    const Icon = menuIcon(menu.icon)
    const hasChildren = card.buttons.length > 0 || card.subMenus.length > 0
    const content = (
      <>
        <div className="perm-card__head">
          <Checkbox checked={state.checked} indeterminate={state.mixed} disabled={disabled} onChange={() => toggle(menu.id)} />
          <span className="perm-card__icon"><Icon /></span>
          <span className="perm-card__name">{menu.name}</span>
          {hasChildren ? (
            <span className="perm-card__count num">{countOf(menu.id).picked}/{countOf(menu.id).total}</span>
          ) : (
            <span className="perm-card__hint">仅查看</span>
          )}
        </div>
        {renderButtons(card.buttons)}
        {card.subMenus.map((sub) => (
          <div key={sub.menu.id} className="perm-card__sub">{renderCard(sub, true)}</div>
        ))}
      </>
    )
    if (nested) return content
    return (
      <motion.div
        key={menu.id}
        layout="position"
        className={clsx('perm-card', state.checked && 'is-on', state.mixed && 'is-partial')}
        initial={{ opacity: 0, y: 8 }}
        animate={{ opacity: 1, y: 0 }}
        transition={spring.soft}
      >
        {content}
      </motion.div>
    )
  }

  const groups = sortMenus(menus).map((dir) => {
    const cards = (dir.type === 'D' ? sortMenus(dir.children) : [dir])
      .filter((child) => child.type !== 'B')
      .map(toCard)
      .map((card) => filterCard(card, needle))
      .filter((card): card is MenuCard => !!card)
    return { dir, cards }
  })
  const visibleGroups = groups.filter((group) => group.cards.length > 0)

  return (
    <div className={clsx('perm-tree', disabled && 'is-disabled')}>
      <div className="perm-tree__bar">
        <div className="perm-tree__search">
          <Search />
          <input value={keyword} onChange={(event) => setKeyword(event.target.value)} placeholder="搜索菜单或按钮" aria-label="搜索菜单或按钮" />
          {keyword && (
            <button type="button" onClick={() => setKeyword('')} aria-label="清除搜索"><X /></button>
          )}
        </div>
        <span className="perm-tree__total">
          已选 <strong className="num">{count}</strong> / <span className="num">{total}</span>
        </span>
        {!disabled && (
          <span className="perm-tree__bulk">
            <button type="button" onClick={() => onChange(normalizeMenuIds(menus, index.all))}>全选</button>
            <button type="button" onClick={() => onChange([])}>清空</button>
          </span>
        )}
      </div>

      {visibleGroups.length === 0 && <p className="perm-tree__empty">没有匹配“{keyword}”的菜单或按钮</p>}

      {visibleGroups.map(({ dir, cards }) => {
        const isDir = dir.type === 'D'
        const state = stateOf(dir.id)
        // 搜索时强制展开，免得命中项藏在收起的分组里
        const open = !!needle || !collapsed.has(dir.id)
        const Icon = menuIcon(dir.icon)
        const { picked, total: dirTotal } = countOf(dir.id)
        return (
          <section key={dir.id} className={clsx('perm-group', open && 'is-open')}>
            {isDir && (
              <div
                className="perm-group__head"
                role="button"
                tabIndex={0}
                onClick={() => {
                  const next = new Set(collapsed)
                  if (open) next.add(dir.id)
                  else next.delete(dir.id)
                  setCollapsed(next)
                }}
                onKeyDown={(event) => {
                  if (event.key === 'Enter' || event.key === ' ') {
                    event.preventDefault()
                    event.currentTarget.click()
                  }
                }}
                aria-expanded={open}
              >
                <span className={clsx('tree-toggle', open && 'is-open')} aria-hidden="true"><ChevronRight /></span>
                <Checkbox checked={state.checked} indeterminate={state.mixed} disabled={disabled} onChange={() => toggle(dir.id)} />
                <span className="perm-group__icon"><Icon /></span>
                <strong>{dir.name}</strong>
                {/* 目录名与范围同名（工作台）时不重复显示 */}
                {(MENU_SCOPE_LABEL[dir.scope] ?? dir.scope) !== dir.name && (
                  <span className="badge badge--neutral">{MENU_SCOPE_LABEL[dir.scope] ?? dir.scope}</span>
                )}
                <span className="perm-group__meter" aria-label={`已选 ${picked} / ${dirTotal}`}>
                  <span className="perm-group__meter-track">
                    <motion.span
                      className="perm-group__meter-fill"
                      initial={false}
                      animate={{ width: `${dirTotal ? (picked / dirTotal) * 100 : 0}%` }}
                      transition={spring.soft}
                    />
                  </span>
                  <span className="num">{picked}/{dirTotal}</span>
                </span>
              </div>
            )}
            <AnimatePresence initial={false}>
              {open && (
                <motion.div
                  className="perm-group__body"
                  initial={{ height: 0, opacity: 0 }}
                  animate={{ height: 'auto', opacity: 1 }}
                  exit={{ height: 0, opacity: 0 }}
                  transition={spring.soft}
                >
                  <div className="perm-grid">{cards.map((card) => renderCard(card))}</div>
                </motion.div>
              )}
            </AnimatePresence>
          </section>
        )
      })}
    </div>
  )
}
