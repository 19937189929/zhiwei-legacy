import { useState } from 'react'
import { motion } from 'framer-motion'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { toast } from 'sonner'
import clsx from 'clsx'
import { Check, ChevronRight, ListTree, Pencil, X } from 'lucide-react'
import { PageHeader } from '@/components/layout/PageHeader'
import { Button } from '@/components/ui/Button'
import { Input } from '@/components/ui/Field'
import { Select } from '@/components/ui/Select'
import { Switch } from '@/components/ui/Controls'
import { Badge } from '@/components/ui/Badge'
import { EmptyState, SkeletonRows } from '@/components/ui/Feedback'
import { MENU_ICON_NAMES, MenuIcon } from '@/components/layout/menuIcons'
import { systemApi } from '@/lib/api'
import { ApiError } from '@/lib/http'
import { MENU_SCOPE_LABEL, MENU_TYPE_LABEL, sortMenus } from '@/lib/menus'
import { usePermission } from '@/store/authz'
import type { MenuNode } from '@/lib/types'

interface Row {
  node: MenuNode
  depth: number
  hasChildren: boolean
}

function flatten(nodes: MenuNode[] | undefined, depth = 0, out: Row[] = []): Row[] {
  sortMenus(nodes).forEach((node) => {
    out.push({ node, depth, hasChildren: (node.children ?? []).length > 0 })
    flatten(node.children, depth + 1, out)
  })
  return out
}

const TYPE_TONE: Record<string, 'info' | 'ready' | 'neutral'> = { D: 'info', M: 'ready', B: 'neutral' }
const SCOPE_TONE: Record<string, 'neutral' | 'info' | 'pending'> = { WORKSPACE: 'neutral', CONSOLE: 'info', PLATFORM: 'pending' }

interface Draft {
  name: string
  icon: string
  sort: number
  visible: boolean
  status: boolean
}

const NO_ICON = '__none__'

export function AdminMenusPage() {
  const queryClient = useQueryClient()
  const canEdit = usePermission('platform:menu:edit')
  const [collapsed, setCollapsed] = useState<Set<string>>(new Set())
  const [editingId, setEditingId] = useState<string | null>(null)
  const [draft, setDraft] = useState<Draft>({ name: '', icon: '', sort: 0, visible: true, status: true })

  const menusQuery = useQuery({ queryKey: ['system', 'menus'], queryFn: systemApi.menus })
  const rows = flatten(menusQuery.data)
  const hidden = new Set<string>()
  rows.forEach(({ node }) => {
    if (collapsed.has(node.id) || hidden.has(node.id)) (node.children ?? []).forEach((child) => hidden.add(child.id))
  })

  const startEdit = (node: MenuNode) => {
    setEditingId(node.id)
    setDraft({ name: node.name, icon: node.icon ?? '', sort: node.sort, visible: node.visible !== 0, status: node.status !== 0 })
  }

  const save = useMutation({
    mutationFn: () => systemApi.updateMenu(editingId!, {
      name: draft.name.trim(),
      icon: draft.icon || null,
      sort: Number(draft.sort) || 0,
      visible: draft.visible ? 1 : 0,
      status: draft.status ? 1 : 0,
    }),
    onSuccess: () => {
      toast.success('菜单已更新，所有租户的导航将同步变化')
      setEditingId(null)
      queryClient.invalidateQueries({ queryKey: ['system', 'menus'] })
      queryClient.invalidateQueries({ queryKey: ['auth', 'me'] })
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '保存失败'),
  })

  const counts = rows.reduce<Record<string, number>>((acc, { node }) => ({ ...acc, [node.type]: (acc[node.type] ?? 0) + 1 }), {})
  const iconOptions = [{ value: NO_ICON, label: '无图标' }, ...MENU_ICON_NAMES.map((name) => ({ value: name, label: name }))]

  return (
    <>
      <PageHeader
        eyebrow="菜单管理"
        icon={<ListTree />}
        title="菜单管理"
        actions={!canEdit ? <Badge tone="neutral">只读 · 编辑需要平台权限</Badge> : undefined}
      />

      <section className="card card--pad">
        <div className="toolbar">
          <div className="toolbar__left" style={{ gap: 8 }}>
            <Badge tone="info">目录 {counts.D ?? 0}</Badge>
            <Badge tone="ready">菜单 {counts.M ?? 0}</Badge>
            <Badge tone="neutral">按钮 {counts.B ?? 0}</Badge>
          </div>
          <div className="toolbar__right">
            <Button variant="ghost" size="sm" onClick={() => setCollapsed(new Set())}>全部展开</Button>
            <Button
              variant="ghost"
              size="sm"
              onClick={() => setCollapsed(new Set(rows.filter((row) => row.node.type === 'M' && row.hasChildren).map((row) => row.node.id)))}
            >
              收起按钮
            </Button>
          </div>
        </div>

        {menusQuery.isLoading ? (
          <SkeletonRows rows={6} />
        ) : rows.length === 0 ? (
          <EmptyState title="没有菜单" />
        ) : (
          <div className="table-wrap">
            <table className="table tree-table">
              <thead>
                <tr>
                  <th>名称</th>
                  <th>类型</th>
                  <th>路由</th>
                  <th>权限码</th>
                  <th>范围</th>
                  <th className="right">排序</th>
                  <th>可见</th>
                  <th>状态</th>
                  {canEdit && <th className="right" style={{ width: 96 }} />}
                </tr>
              </thead>
              <motion.tbody initial="initial" animate="enter" variants={{ enter: { transition: { staggerChildren: 0.012 } } }}>
                {rows
                  .filter(({ node }) => !hidden.has(node.id))
                  .map(({ node, depth, hasChildren }) => {
                    const open = !collapsed.has(node.id)
                    const editing = editingId === node.id
                    return (
                      <motion.tr
                        key={node.id}
                        className={clsx(editing && 'is-editing', node.type === 'B' && 'is-button-row')}
                        variants={{ initial: { opacity: 0 }, enter: { opacity: 1 } }}
                      >
                        <td>
                          <div className="tree-cell" style={{ paddingLeft: depth * 22 }}>
                            {hasChildren ? (
                              <button
                                type="button"
                                className={clsx('tree-toggle', open && 'is-open')}
                                aria-label={open ? '收起' : '展开'}
                                onClick={() => {
                                  const next = new Set(collapsed)
                                  if (open) next.add(node.id)
                                  else next.delete(node.id)
                                  setCollapsed(next)
                                }}
                              >
                                <ChevronRight />
                              </button>
                            ) : (
                              <span className="tree-toggle tree-toggle--leaf" />
                            )}
                            {node.type !== 'B' && (
                              <span className="tree-cell__icon"><MenuIcon name={editing ? draft.icon : node.icon} /></span>
                            )}
                            {editing ? (
                              <div className="inline-input" style={{ width: 160 }}>
                                <Input value={draft.name} maxLength={30} autoFocus onChange={(event) => setDraft({ ...draft, name: event.target.value })} aria-label="名称" />
                              </div>
                            ) : (
                              <span className={node.type === 'B' ? '' : 'cell-title'}>{node.name}</span>
                            )}
                          </div>
                          {editing && node.type !== 'B' && (
                            <div className="inline-input" style={{ marginTop: 8, paddingLeft: depth * 22 + 34, maxWidth: 260 }}>
                              <Select
                                value={draft.icon || NO_ICON}
                                onChange={(value) => setDraft({ ...draft, icon: value === NO_ICON ? '' : value })}
                                options={iconOptions}
                                ariaLabel="图标"
                                block
                              />
                            </div>
                          )}
                        </td>
                        <td><Badge tone={TYPE_TONE[node.type]}>{MENU_TYPE_LABEL[node.type] ?? node.type}</Badge></td>
                        <td className="mono-cell faint">{node.path || '—'}</td>
                        <td className="mono-cell">{node.perm || <span className="faint">—</span>}</td>
                        <td><Badge tone={SCOPE_TONE[node.scope]}>{MENU_SCOPE_LABEL[node.scope] ?? node.scope}</Badge></td>
                        <td className="right num">
                          {editing ? (
                            <div className="inline-input" style={{ width: 72, marginLeft: 'auto' }}>
                              <Input type="number" min={0} value={draft.sort} onChange={(event) => setDraft({ ...draft, sort: Number(event.target.value) })} aria-label="排序" />
                            </div>
                          ) : node.sort}
                        </td>
                        <td>
                          {editing ? (
                            <Switch checked={draft.visible} onChange={(visible) => setDraft({ ...draft, visible })} label="可见" />
                          ) : node.visible === 0 ? <Badge tone="neutral">隐藏</Badge> : <span className="faint">显示</span>}
                        </td>
                        <td>
                          {editing ? (
                            <Switch checked={draft.status} onChange={(status) => setDraft({ ...draft, status })} label="启用" />
                          ) : (
                            <Badge tone={node.status === 0 ? 'failed' : 'ready'}>
                              <span className="badge__dot" />
                              {node.status === 0 ? '停用' : '正常'}
                            </Badge>
                          )}
                        </td>
                        {canEdit && (
                          <td>
                            <div className="cell-actions">
                              {editing ? (
                                <>
                                  <Button variant="ghost" size="sm" iconOnly icon={<X />} onClick={() => setEditingId(null)}>取消</Button>
                                  <Button variant="primary" size="sm" iconOnly icon={<Check />} loading={save.isPending} disabled={!draft.name.trim()} onClick={() => save.mutate()}>保存</Button>
                                </>
                              ) : (
                                <Button variant="ghost" size="sm" iconOnly icon={<Pencil />} disabled={!!editingId} onClick={() => startEdit(node)}>编辑</Button>
                              )}
                            </div>
                          </td>
                        )}
                      </motion.tr>
                    )
                  })}
              </motion.tbody>
            </table>
          </div>
        )}
      </section>
    </>
  )
}
