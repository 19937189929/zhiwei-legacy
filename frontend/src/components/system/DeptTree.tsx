import { useMemo, useState } from 'react'
import { ChevronRight, Network } from 'lucide-react'
import clsx from 'clsx'
import { Checkbox } from '@/components/ui/Checkbox'
import { Select } from '@/components/ui/Select'
import { sortMenus } from '@/lib/menus'
import type { DeptNode } from '@/lib/types'

export interface FlatDept {
  node: DeptNode
  depth: number
  hasChildren: boolean
}

/** 深度优先展开部门树，保留层级信息。 */
export function flattenDepts(nodes: DeptNode[] | undefined, depth = 0, out: FlatDept[] = []): FlatDept[] {
  sortMenus(nodes).forEach((node) => {
    const children = node.children ?? []
    out.push({ node, depth, hasChildren: children.length > 0 })
    flattenDepts(children, depth + 1, out)
  })
  return out
}

/** 某部门及其全部下级的 ID。 */
export function subtreeIds(nodes: DeptNode[] | undefined, id: string): Set<string> {
  const result = new Set<string>()
  const find = (list: DeptNode[] | undefined): DeptNode | undefined => {
    for (const node of list ?? []) {
      if (node.id === id) return node
      const hit = find(node.children)
      if (hit) return hit
    }
    return undefined
  }
  const collect = (node: DeptNode) => {
    result.add(node.id)
    ;(node.children ?? []).forEach(collect)
  }
  const root = find(nodes)
  if (root) collect(root)
  return result
}

/** 部门 ID → 名称。 */
export function deptNameMap(nodes: DeptNode[] | undefined): Map<string, string> {
  return new Map(flattenDepts(nodes).map(({ node }) => [node.id, node.name]))
}

/**
 * 部门下拉：用全角空格缩进表达层级。
 * exclude 用于"上级部门"选择时排除自己及子树（不能把部门挂到自己下面）。
 */
export function DeptSelect({
  depts,
  value,
  onChange,
  id,
  exclude,
  rootLabel,
  placeholder = '选择部门',
}: {
  depts: DeptNode[] | undefined
  value: string
  onChange: (value: string) => void
  id?: string
  exclude?: Set<string>
  /** 传入时在顶部增加一个值为 "0" 的根选项（如"顶级部门"）。 */
  rootLabel?: string
  placeholder?: string
}) {
  const options = useMemo(() => {
    const list = flattenDepts(depts)
      .filter(({ node }) => !exclude?.has(node.id))
      .map(({ node, depth }) => ({ value: node.id, label: `${'　'.repeat(depth)}${depth ? '└ ' : ''}${node.name}` }))
    return rootLabel ? [{ value: '0', label: rootLabel }, ...list] : list
  }, [depts, exclude, rootLabel])
  return <Select id={id} block value={value} onChange={onChange} options={options} placeholder={placeholder} ariaLabel="部门" />
}

/**
 * 左侧部门导航树（用户管理的筛选器）。选中某部门时按"含下级"筛选成员。
 */
export function DeptTreeNav({
  depts,
  value,
  onChange,
  allLabel = '全部成员',
}: {
  depts: DeptNode[] | undefined
  value: string
  onChange: (id: string) => void
  allLabel?: string
}) {
  const [collapsed, setCollapsed] = useState<Set<string>>(new Set())
  const rows = flattenDepts(depts)
  const hidden = new Set<string>()
  rows.forEach(({ node }) => {
    if (collapsed.has(node.id) || hidden.has(node.id)) (node.children ?? []).forEach((child) => hidden.add(child.id))
  })
  // hidden 需要传递到更深层：flatten 是先序，父节点总在子节点之前，上面一次遍历已足够

  return (
    <div className="dept-nav" role="tree">
      <button type="button" className={clsx('dept-nav__row', value === '' && 'is-active')} onClick={() => onChange('')}>
        <span className="dept-nav__toggle" />
        <Network className="dept-nav__icon" />
        <span className="dept-nav__name">{allLabel}</span>
      </button>
      {rows
        .filter(({ node }) => !hidden.has(node.id))
        .map(({ node, depth, hasChildren }) => {
          const open = !collapsed.has(node.id)
          return (
            <div
              key={node.id}
              role="treeitem"
              aria-expanded={hasChildren ? open : undefined}
              aria-selected={value === node.id}
              tabIndex={0}
              className={clsx('dept-nav__row', value === node.id && 'is-active', node.status === 0 && 'is-off')}
              style={{ paddingLeft: 8 + depth * 16 }}
              onClick={() => onChange(node.id)}
              onKeyDown={(event) => {
                if (event.key === 'Enter' || event.key === ' ') {
                  event.preventDefault()
                  onChange(node.id)
                }
              }}
            >
              {hasChildren ? (
                <span
                  role="button"
                  aria-label={open ? '收起' : '展开'}
                  className={clsx('tree-toggle', open && 'is-open')}
                  onClick={(event) => {
                    event.stopPropagation()
                    const next = new Set(collapsed)
                    if (open) next.add(node.id)
                    else next.delete(node.id)
                    setCollapsed(next)
                  }}
                >
                  <ChevronRight />
                </span>
              ) : (
                <span className="dept-nav__toggle" />
              )}
              <span className="dept-nav__name">{node.name}</span>
              <span className="dept-nav__count num">{node.memberCount ?? 0}</span>
            </div>
          )
        })}
    </div>
  )
}

/**
 * 部门多选树（角色"自定义数据范围"）。勾选父部门会连带勾选全部下级，取消同理；
 * 之后仍可单独取消某个下级。
 */
export function DeptCheckTree({
  depts,
  value,
  onChange,
  disabled,
}: {
  depts: DeptNode[] | undefined
  value: string[]
  onChange: (ids: string[]) => void
  disabled?: boolean
}) {
  const selected = new Set(value)
  const rows = flattenDepts(depts)
  const toggle = (id: string, checked: boolean) => {
    const next = new Set(selected)
    subtreeIds(depts, id).forEach((item) => (checked ? next.add(item) : next.delete(item)))
    onChange(rows.map(({ node }) => node.id).filter((item) => next.has(item)))
  }
  return (
    <div className="dept-check">
      {rows.map(({ node, depth }) => (
        <div key={node.id} className="dept-check__row" style={{ paddingLeft: 6 + depth * 20 }}>
          <Checkbox
            checked={selected.has(node.id)}
            disabled={disabled}
            onChange={(checked) => toggle(node.id, checked)}
            label={node.name}
          />
        </div>
      ))}
      {rows.length === 0 && <div className="faint" style={{ fontSize: 12.5, padding: 8 }}>暂无部门</div>}
    </div>
  )
}
