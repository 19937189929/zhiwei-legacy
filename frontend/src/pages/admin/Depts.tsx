import { useMemo, useState } from 'react'
import { motion } from 'framer-motion'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { toast } from 'sonner'
import clsx from 'clsx'
import { ChevronRight, Crown, MoreHorizontal, Network, Pencil, Plus, Trash2, UsersRound } from 'lucide-react'
import { PageHeader } from '@/components/layout/PageHeader'
import { Button } from '@/components/ui/Button'
import { Modal } from '@/components/ui/Modal'
import { Field, Input } from '@/components/ui/Field'
import { Select } from '@/components/ui/Select'
import { Switch } from '@/components/ui/Controls'
import { Badge } from '@/components/ui/Badge'
import { DropdownMenu, type MenuAction } from '@/components/ui/DropdownMenu'
import { EmptyState, SkeletonRows } from '@/components/ui/Feedback'
import { DeptSelect, flattenDepts, subtreeIds } from '@/components/system/DeptTree'
import { systemApi } from '@/lib/api'
import { ApiError } from '@/lib/http'
import { useCan } from '@/store/authz'
import type { DeptNode } from '@/lib/types'

interface DeptForm {
  parentId: string
  name: string
  sort: number
  leaderId: string
  status: boolean
}

type Editing = { mode: 'create'; parentId: string } | { mode: 'edit'; dept: DeptNode }

const NO_LEADER = '__none__'

/** 统计整棵子树的成员数（memberCount 是部门自身的直属成员）。 */
function totalMembers(node: DeptNode): number {
  return (node.memberCount ?? 0) + (node.children ?? []).reduce((sum, child) => sum + totalMembers(child), 0)
}

export function AdminDeptsPage() {
  const queryClient = useQueryClient()
  const can = useCan()
  const [collapsed, setCollapsed] = useState<Set<string>>(new Set())
  const [editing, setEditing] = useState<Editing | null>(null)
  const [removing, setRemoving] = useState<DeptNode | null>(null)
  const [form, setForm] = useState<DeptForm>({ parentId: '0', name: '', sort: 1, leaderId: '', status: true })

  const deptsQuery = useQuery({ queryKey: ['system', 'depts'], queryFn: systemApi.depts })
  // 负责人候选：本企业（数据范围内）的成员
  const usersQuery = useQuery({
    queryKey: ['system', 'users', 'leader-options'],
    queryFn: () => systemApi.users({ page: 1, size: 100 }),
    enabled: !!editing,
    staleTime: 60_000,
  })

  const depts = deptsQuery.data
  const rows = flattenDepts(depts)
  const hidden = new Set<string>()
  rows.forEach(({ node }) => {
    if (collapsed.has(node.id) || hidden.has(node.id)) (node.children ?? []).forEach((child) => hidden.add(child.id))
  })

  const canCreate = can('system:dept:create')
  const canEdit = can('system:dept:edit')
  const canDelete = can('system:dept:delete')

  const openCreate = (parentId: string) => {
    const siblings = parentId === '0' ? depts ?? [] : rows.find(({ node }) => node.id === parentId)?.node.children ?? []
    setForm({ parentId, name: '', sort: siblings.length + 1, leaderId: '', status: true })
    setEditing({ mode: 'create', parentId })
  }

  const openEdit = (dept: DeptNode) => {
    setForm({ parentId: dept.parentId || '0', name: dept.name, sort: dept.sort, leaderId: dept.leaderId ?? '', status: dept.status !== 0 })
    setEditing({ mode: 'edit', dept })
  }

  const invalidate = () => {
    queryClient.invalidateQueries({ queryKey: ['system', 'depts'] })
    // 部门树变化会影响授权快照里的部门链
    queryClient.invalidateQueries({ queryKey: ['auth', 'me'] })
  }

  const save = useMutation({
    mutationFn: () => {
      const payload = {
        parentId: form.parentId || '0',
        name: form.name.trim(),
        sort: Number(form.sort) || 0,
        leaderId: form.leaderId || null,
        status: form.status ? 1 : 0,
      }
      return editing?.mode === 'edit'
        ? systemApi.updateDept(editing.dept.id, payload)
        : systemApi.createDept(payload).then(() => undefined)
    },
    onSuccess: () => {
      toast.success(editing?.mode === 'edit' ? '部门已更新' : '部门已创建')
      setEditing(null)
      invalidate()
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '保存失败'),
  })

  const remove = useMutation({
    mutationFn: (id: string) => systemApi.removeDept(id),
    onSuccess: () => {
      toast.success('部门已删除')
      setRemoving(null)
      invalidate()
    },
    onError: (error) => {
      const conflict = error instanceof ApiError && error.status === 409
      toast.error(conflict ? '该部门下还有下级部门或成员，请先迁移后再删除' : error instanceof ApiError ? error.message : '删除失败')
    },
  })

  const excludeSelf = useMemo(
    () => (editing?.mode === 'edit' ? subtreeIds(depts, editing.dept.id) : undefined),
    [editing, depts],
  )

  const leaderOptions = [
    { value: NO_LEADER, label: '不设置' },
    ...(usersQuery.data?.records ?? []).map((user) => ({
      value: user.id,
      label: `${user.nickname || user.username}（@${user.username}${user.deptName ? ` · ${user.deptName}` : ''}）`,
    })),
  ]
  // 当前负责人可能不在前 100 人里：保证选项中存在，避免下拉显示空白
  if (editing?.mode === 'edit' && editing.dept.leaderId && !leaderOptions.some((option) => option.value === editing.dept.leaderId)) {
    leaderOptions.push({ value: editing.dept.leaderId, label: editing.dept.leaderName ?? editing.dept.leaderId })
  }

  const actionsOf = (dept: DeptNode): MenuAction[] => {
    const actions: MenuAction[] = []
    if (canCreate) actions.push({ label: '新增下级部门', icon: <Plus />, onSelect: () => openCreate(dept.id) })
    if (canEdit) actions.push({ label: '编辑', icon: <Pencil />, onSelect: () => openEdit(dept) })
    if (canDelete) actions.push({ label: '删除', icon: <Trash2 />, danger: true, separatorBefore: actions.length > 0, onSelect: () => setRemoving(dept) })
    return actions
  }

  const totalDepts = rows.length
  const rootTotal = (depts ?? []).reduce((sum, node) => sum + totalMembers(node), 0)

  return (
    <>
      <PageHeader
        eyebrow="组织架构"
        icon={<Network />}
        title="组织架构"
        actions={canCreate ? <Button variant="primary" icon={<Plus />} onClick={() => openCreate((depts ?? [])[0]?.id ?? '0')}>新增部门</Button> : undefined}
      />

      <section className="card card--pad">
        <div className="toolbar">
          <div className="toolbar__left faint" style={{ fontSize: 12.5 }}>
            共 <strong className="num" style={{ color: 'var(--ink)' }}>{totalDepts}</strong> 个部门 ·
            <strong className="num" style={{ color: 'var(--ink)' }}>{rootTotal}</strong> 名成员
          </div>
          <div className="toolbar__right">
            <Button variant="ghost" size="sm" onClick={() => setCollapsed(new Set())}>全部展开</Button>
            <Button
              variant="ghost"
              size="sm"
              onClick={() => setCollapsed(new Set(rows.filter((row) => row.hasChildren).map((row) => row.node.id)))}
            >
              全部收起
            </Button>
          </div>
        </div>

        {deptsQuery.isLoading ? (
          <SkeletonRows rows={5} />
        ) : rows.length === 0 ? (
          <EmptyState title="还没有部门" description="新增第一个部门，开始搭建组织架构。" />
        ) : (
          <div className="table-wrap">
            <table className="table tree-table">
              <thead>
                <tr>
                  <th>部门</th>
                  <th>负责人</th>
                  <th className="right">直属成员</th>
                  <th className="right">含下级</th>
                  <th className="right">排序</th>
                  <th>状态</th>
                  <th style={{ width: 56 }} />
                </tr>
              </thead>
              <motion.tbody initial="initial" animate="enter" variants={{ enter: { transition: { staggerChildren: 0.025 } } }}>
                {rows
                  .filter(({ node }) => !hidden.has(node.id))
                  .map(({ node, depth, hasChildren }) => {
                    const open = !collapsed.has(node.id)
                    const actions = actionsOf(node)
                    return (
                      <motion.tr key={node.id} variants={{ initial: { opacity: 0, y: 4 }, enter: { opacity: 1, y: 0 } }}>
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
                            <span className={clsx('tree-cell__icon', depth === 0 && 'is-root')}><Network /></span>
                            <span className="cell-title">{node.name}</span>
                          </div>
                        </td>
                        <td>
                          {node.leaderName ? (
                            <span className="leader-chip"><Crown />{node.leaderName}</span>
                          ) : (
                            <span className="faint">—</span>
                          )}
                        </td>
                        <td className="right num">{node.memberCount ?? 0}</td>
                        <td className="right num faint">
                          <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                            <UsersRound style={{ width: 13, height: 13 }} />{totalMembers(node)}
                          </span>
                        </td>
                        <td className="right num faint">{node.sort}</td>
                        <td>
                          <Badge tone={node.status === 0 ? 'failed' : 'ready'}>
                            <span className="badge__dot" />
                            {node.status === 0 ? '停用' : '正常'}
                          </Badge>
                        </td>
                        <td>
                          <div className="cell-actions">
                            {actions.length > 0 && (
                              <DropdownMenu
                                trigger={<Button variant="ghost" size="sm" iconOnly icon={<MoreHorizontal />}>操作</Button>}
                                actions={actions}
                              />
                            )}
                          </div>
                        </td>
                      </motion.tr>
                    )
                  })}
              </motion.tbody>
            </table>
          </div>
        )}
      </section>

      <Modal
        open={!!editing}
        onOpenChange={(open) => !open && setEditing(null)}
        title={editing?.mode === 'edit' ? '编辑部门' : '新增部门'}
        description={editing?.mode === 'edit' ? '修改上级部门会把整棵子树一起迁移。' : '新部门会出现在所选上级部门之下。'}
        icon={<Network />}
        footer={
          <>
            <Button variant="ghost" onClick={() => setEditing(null)}>取消</Button>
            <Button variant="primary" loading={save.isPending} disabled={!form.name.trim()} onClick={() => save.mutate()}>保存</Button>
          </>
        }
      >
        <div className="form-grid">
          <div className="span-2">
            <Field label="上级部门" htmlFor="dept-parent">
              <DeptSelect
                id="dept-parent"
                depts={depts}
                value={form.parentId}
                onChange={(parentId) => setForm({ ...form, parentId })}
                exclude={excludeSelf}
                rootLabel="（顶级部门）"
              />
            </Field>
          </div>
          <Field label="部门名称" htmlFor="dept-name">
            <Input id="dept-name" value={form.name} maxLength={50} autoFocus onChange={(event) => setForm({ ...form, name: event.target.value })} placeholder="例如：研发中心" />
          </Field>
          <Field label="排序" hint="越小越靠前" htmlFor="dept-sort">
            <Input id="dept-sort" type="number" min={0} value={form.sort} onChange={(event) => setForm({ ...form, sort: Number(event.target.value) })} />
          </Field>
          <div className="span-2">
            <Field label="负责人" hint="可选" htmlFor="dept-leader">
              <Select
                id="dept-leader"
                block
                value={form.leaderId || NO_LEADER}
                onChange={(value) => setForm({ ...form, leaderId: value === NO_LEADER ? '' : value })}
                options={leaderOptions}
              />
            </Field>
          </div>
        </div>
        <div className="tool-row" style={{ marginTop: 10 }}>
          <span className="tool-row__icon"><Network /></span>
          <div className="tool-row__text">
            <strong>部门启用</strong>
            <span>停用后不能再把成员调入该部门</span>
          </div>
          <Switch checked={form.status} onChange={(status) => setForm({ ...form, status })} label="部门启用" />
        </div>
      </Modal>

      <Modal
        open={!!removing}
        onOpenChange={(open) => !open && setRemoving(null)}
        title="删除部门"
        description={removing && ((removing.children ?? []).length > 0 || (removing.memberCount ?? 0) > 0)
          ? `“${removing.name}”下还有${(removing.children ?? []).length ? ` ${(removing.children ?? []).length} 个下级部门` : ''}${(removing.memberCount ?? 0) ? ` ${removing.memberCount} 名成员` : ''}，请先迁移后再删除。`
          : `确定删除“${removing?.name}”吗？`}
        icon={<Trash2 />}
        tone="danger"
        footer={
          <>
            <Button variant="ghost" onClick={() => setRemoving(null)}>取消</Button>
            <Button
              variant="danger"
              loading={remove.isPending}
              disabled={!!removing && ((removing.children ?? []).length > 0 || (removing.memberCount ?? 0) > 0)}
              onClick={() => removing && remove.mutate(removing.id)}
            >
              删除
            </Button>
          </>
        }
      />
    </>
  )
}
