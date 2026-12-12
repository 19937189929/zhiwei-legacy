import { useEffect, useMemo, useState } from 'react'
import { AnimatePresence, motion } from 'framer-motion'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { toast } from 'sonner'
import clsx from 'clsx'
import { Database, KeyRound, Lock, Plus, Save, ShieldCheck, Trash2, UsersRound } from 'lucide-react'
import { PageHeader } from '@/components/layout/PageHeader'
import { Button } from '@/components/ui/Button'
import { Modal } from '@/components/ui/Modal'
import { Field, Input } from '@/components/ui/Field'
import { Select } from '@/components/ui/Select'
import { Switch } from '@/components/ui/Controls'
import { Badge } from '@/components/ui/Badge'
import { EmptyState, InlineLoader, SkeletonRows } from '@/components/ui/Feedback'
import { PermissionTree, normalizeMenuIds } from '@/components/system/PermissionTree'
import { DeptCheckTree } from '@/components/system/DeptTree'
import { systemApi } from '@/lib/api'
import { ApiError } from '@/lib/http'
import { DATA_SCOPE_OPTIONS, dataScopeLabel } from '@/lib/menus'
import { spring } from '@/lib/motion'
import { useAuthzStore, useCan } from '@/store/authz'
import type { DataScope, RoleDetail, RoleSummary, SecurityLevel } from '@/lib/types'

const LEVEL_OPTIONS: { value: string; label: string; hint: string }[] = [
  { value: '1', label: '公开', hint: '仅公开' },
  { value: '2', label: '内部', hint: '公开 + 内部' },
  { value: '3', label: '机密', hint: '全部密级' },
]

interface RoleForm {
  code: string
  name: string
  dataScope: DataScope
  deptIds: string[]
  maxSecurityLevel: SecurityLevel
  status: boolean
  sort: number
  remark: string
  menuIds: string[]
}

const BLANK: RoleForm = { code: '', name: '', dataScope: 'SELF', deptIds: [], maxSecurityLevel: 2, status: true, sort: 10, remark: '', menuIds: [] }

function fromDetail(detail: RoleDetail): RoleForm {
  return {
    code: detail.code,
    name: detail.name,
    dataScope: detail.dataScope,
    deptIds: detail.deptIds ?? [],
    maxSecurityLevel: detail.maxSecurityLevel ?? 2,
    status: detail.status !== 0,
    sort: detail.sort,
    remark: detail.remark ?? '',
    menuIds: detail.menuIds ?? [],
  }
}

const sameSet = (a: string[], b: string[]) => a.length === b.length && a.every((id) => b.includes(id))

export function AdminRolesPage() {
  const queryClient = useQueryClient()
  const can = useCan()
  const [selected, setSelected] = useState<string | 'new' | null>(null)
  const [form, setForm] = useState<RoleForm>(BLANK)
  const [removing, setRemoving] = useState<RoleSummary | null>(null)

  const canCreate = can('system:role:create')
  const canEdit = can('system:role:edit')
  const canDelete = can('system:role:delete')
  const canAssign = can('system:role:assign-menu')

  const rolesQuery = useQuery({ queryKey: ['system', 'roles'], queryFn: systemApi.roles })
  const menusQuery = useQuery({ queryKey: ['system', 'menus'], queryFn: systemApi.menus, staleTime: 60_000 })
  const deptsQuery = useQuery({ queryKey: ['system', 'depts'], queryFn: systemApi.depts, retry: false })
  const detailQuery = useQuery({
    queryKey: ['system', 'role', selected],
    queryFn: () => systemApi.role(selected as string),
    enabled: !!selected && selected !== 'new',
  })

  const roles = useMemo(() => [...(rolesQuery.data ?? [])].sort((a, b) => a.sort - b.sort), [rolesQuery.data])
  const menus = menusQuery.data ?? []

  // 默认选中第一个角色
  useEffect(() => {
    if (!selected && roles.length) setSelected(roles[0].id)
  }, [roles, selected])

  useEffect(() => {
    if (selected === 'new') setForm(BLANK)
    else if (detailQuery.data && detailQuery.data.id === selected) setForm(fromDetail(detailQuery.data))
  }, [selected, detailQuery.data])

  const isNew = selected === 'new'
  const detail = isNew ? null : detailQuery.data
  const builtIn = !!detail?.builtIn
  const fieldsEditable = isNew ? canCreate : canEdit
  const menusEditable = isNew ? canCreate && canAssign : canAssign
  const originalMenus = useMemo(
    () => (detail ? normalizeMenuIds(menus, detail.menuIds ?? []) : []),
    [detail, menus],
  )
  const normalizedMenus = useMemo(() => normalizeMenuIds(menus, form.menuIds), [menus, form.menuIds])
  const original = detail ? fromDetail(detail) : BLANK
  const fieldsDirty = isNew || (detail != null && (
    form.code !== original.code || form.name !== original.name || form.dataScope !== original.dataScope ||
    form.maxSecurityLevel !== original.maxSecurityLevel ||
    form.status !== original.status || form.sort !== original.sort || form.remark !== original.remark ||
    (form.dataScope === 'CUSTOM' && !sameSet(form.deptIds, original.deptIds))
  ))
  const menusDirty = isNew ? normalizedMenus.length > 0 : !sameSet(normalizedMenus, originalMenus)
  const dirty = (fieldsEditable && fieldsDirty) || (menusEditable && menusDirty)
  const valid = !!form.name.trim() && (builtIn || /^[A-Za-z][A-Za-z0-9_]{1,31}$/.test(form.code.trim()))

  const invalidate = (id?: string) => {
    queryClient.invalidateQueries({ queryKey: ['system', 'roles'] })
    if (id) queryClient.invalidateQueries({ queryKey: ['system', 'role', id] })
    // 如果改的是自己拥有的角色，导航与按钮也要跟着变
    queryClient.invalidateQueries({ queryKey: ['auth', 'me'] })
  }

  const save = useMutation({
    mutationFn: async () => {
      const payload = {
        code: form.code.trim(),
        name: form.name.trim(),
        dataScope: form.dataScope,
        deptIds: form.dataScope === 'CUSTOM' ? form.deptIds : [],
        maxSecurityLevel: form.maxSecurityLevel,
        status: form.status ? 1 : 0,
        sort: Number(form.sort) || 0,
        remark: form.remark.trim(),
      }
      if (isNew) {
        const { id } = await systemApi.createRole(payload)
        if (canAssign && normalizedMenus.length) await systemApi.setRoleMenus(id, normalizedMenus)
        return id
      }
      const id = selected as string
      if (canEdit && fieldsDirty) await systemApi.updateRole(id, payload)
      if (canAssign && menusDirty) await systemApi.setRoleMenus(id, normalizedMenus)
      return id
    },
    onSuccess: (id) => {
      toast.success(isNew ? '角色已创建' : '角色已保存，拥有该角色的成员权限即时生效')
      invalidate(id)
      setSelected(id)
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '保存失败'),
  })

  const remove = useMutation({
    mutationFn: (id: string) => systemApi.removeRole(id),
    onSuccess: () => {
      toast.success('角色已删除')
      setRemoving(null)
      setSelected(null)
      invalidate()
    },
    onError: (error) => {
      const conflict = error instanceof ApiError && error.status === 409
      toast.error(conflict ? '内置角色不能删除；仍有成员使用的角色需先移除成员' : error instanceof ApiError ? error.message : '删除失败')
    },
  })

  const scopeHint = DATA_SCOPE_OPTIONS.find((item) => item.value === form.dataScope)?.hint
  const me = useAuthzStore((state) => state.me)
  const levelCap = me?.superAdmin ? 3 : (me?.maxSecurityLevel ?? 2)

  return (
    <>
      <PageHeader
        eyebrow="角色管理"
        icon={<ShieldCheck />}
        title="角色管理"
        actions={canCreate ? <Button variant="primary" icon={<Plus />} onClick={() => setSelected('new')}>新建角色</Button> : undefined}
      />

      <div className="role-layout">
        <aside className="card role-list">
          {rolesQuery.isLoading ? (
            <div style={{ padding: 12 }}><SkeletonRows rows={4} /></div>
          ) : (
            <>
              {isNew && (
                <div className="role-item is-active">
                  <span className="role-item__icon"><Plus /></span>
                  <div className="role-item__body">
                    <strong>新角色</strong>
                  </div>
                </div>
              )}
              {roles.map((role) => (
                <button
                  key={role.id}
                  type="button"
                  className={clsx('role-item', selected === role.id && 'is-active', role.status === 0 && 'is-off')}
                  onClick={() => setSelected(role.id)}
                >
                  {selected === role.id && <motion.span layoutId="role-pill" className="role-item__pill" transition={spring.pop} />}
                  <span className="role-item__icon">{role.builtIn ? <Lock /> : <KeyRound />}</span>
                  <div className="role-item__body">
                    <strong>
                      {role.name}
                      {role.builtIn && <span className="badge badge--info">内置</span>}
                      {role.status === 0 && <span className="badge badge--failed">停用</span>}
                    </strong>
                    <span className="mono-cell">{role.code}</span>
                    <span className="role-item__meta">
                      <UsersRound />{role.userCount ?? 0} 人 · {dataScopeLabel(role.dataScope)}{role.maxSecurityLevel === 3 ? ' · 可见机密' : ''}
                    </span>
                  </div>
                </button>
              ))}
              {!roles.length && !isNew && <EmptyState title="还没有角色" />}
            </>
          )}
        </aside>

        <section className="card card--pad role-editor">
          {!selected ? (
            <EmptyState title="选择一个角色" />
          ) : !isNew && detailQuery.isLoading ? (
            <InlineLoader text="加载角色详情" />
          ) : (
            <AnimatePresence mode="wait">
              <motion.div key={String(selected)} initial={{ opacity: 0, y: 8 }} animate={{ opacity: 1, y: 0 }} exit={{ opacity: 0 }} transition={spring.soft}>
                <div className="role-editor__head role-editor__head--sticky">
                  <div>
                    <h2>
                      {isNew ? '新建角色' : detail?.name}
                      {builtIn && <Badge tone="info"><Lock style={{ width: 12, height: 12 }} />内置角色</Badge>}
                    </h2>
                    {!isNew && <p><UsersRound />{detail?.userCount ?? 0} 名成员</p>}
                  </div>
                  <div className="role-editor__actions">
                    {!isNew && !builtIn && canDelete && detail && (
                      <Button variant="ghost" icon={<Trash2 />} onClick={() => setRemoving(detail)}>删除</Button>
                    )}
                    {(fieldsEditable || menusEditable) && (
                      <Button variant="primary" icon={<Save />} loading={save.isPending} disabled={!dirty || !valid} onClick={() => save.mutate()}>
                        {isNew ? '创建角色' : '保存'}
                      </Button>
                    )}
                  </div>
                </div>

                <div className="role-section">
                  <div className="role-section__title"><KeyRound />基本信息</div>
                  <div className="form-grid form-grid--4">
                    <Field label="角色名称" htmlFor="role-name">
                      <Input id="role-name" value={form.name} maxLength={30} disabled={!fieldsEditable} onChange={(event) => setForm({ ...form, name: event.target.value })} placeholder="例如：财务专员" />
                    </Field>
                    <Field label="角色编码" hint={builtIn ? '不可修改' : undefined} htmlFor="role-code">
                      <Input
                        id="role-code"
                        value={form.code}
                        maxLength={32}
                        disabled={!fieldsEditable || builtIn}
                        onChange={(event) => setForm({ ...form, code: event.target.value.toUpperCase() })}
                        placeholder="FINANCE"
                        className="mono-input"
                      />
                    </Field>
                    <Field label="排序" htmlFor="role-sort">
                      <Input id="role-sort" type="number" min={0} value={form.sort} disabled={!fieldsEditable} onChange={(event) => setForm({ ...form, sort: Number(event.target.value) })} />
                    </Field>
                    <div className="field">
                      <div className="field__label"><label>状态</label></div>
                      <div className="switch-line">
                        <Switch checked={form.status} onChange={(status) => fieldsEditable && setForm({ ...form, status })} label="角色启用" />
                        <span>{form.status ? '启用' : '停用'}</span>
                      </div>
                    </div>
                    <div className="span-all">
                      <Field label="备注" hint="可选" htmlFor="role-remark">
                        <Input id="role-remark" value={form.remark} maxLength={255} disabled={!fieldsEditable} onChange={(event) => setForm({ ...form, remark: event.target.value })} />
                      </Field>
                    </div>
                  </div>
                </div>

                <div className="role-section">
                  <div className="role-section__title"><Database />数据范围</div>
                  <div className="form-grid">
                    <Field label="可管理的数据" hint={scopeHint} htmlFor="role-scope">
                      <Select
                        id="role-scope"
                        block
                        value={form.dataScope}
                        onChange={(value) => fieldsEditable && setForm({ ...form, dataScope: value as DataScope })}
                        options={DATA_SCOPE_OPTIONS.map((option) => ({ value: option.value, label: option.label }))}
                      />
                    </Field>
                    <Field label="可见文档密级" hint={LEVEL_OPTIONS.find((item) => Number(item.value) === form.maxSecurityLevel)?.hint} htmlFor="role-level">
                      <Select
                        id="role-level"
                        block
                        value={String(form.maxSecurityLevel)}
                        onChange={(value) => fieldsEditable && setForm({ ...form, maxSecurityLevel: Number(value) as SecurityLevel })}
                        // 不能把角色的密级设得比自己高（后端同样校验，防止越权提升）
                        options={LEVEL_OPTIONS.filter((item) => Number(item.value) <= levelCap).map(({ value, label }) => ({ value, label }))}
                      />
                    </Field>
                  </div>
                  <AnimatePresence initial={false}>
                    {form.dataScope === 'CUSTOM' && (
                      <motion.div initial={{ opacity: 0, height: 0 }} animate={{ opacity: 1, height: 'auto' }} exit={{ opacity: 0, height: 0 }} transition={spring.soft} style={{ overflow: 'hidden' }}>
                        <div className="field" style={{ marginTop: 16 }}>
                          <div className="field__label">
                            <label>自定义部门</label>
                            <span className="field__hint">已选 {form.deptIds.length} 个</span>
                          </div>
                          {deptsQuery.isLoading ? <InlineLoader /> : (
                            <DeptCheckTree depts={deptsQuery.data} value={form.deptIds} disabled={!fieldsEditable} onChange={(deptIds) => setForm({ ...form, deptIds })} />
                          )}
                        </div>
                      </motion.div>
                    )}
                  </AnimatePresence>
                </div>

                <div className="role-section">
                  <div className="role-section__title">
                    <ShieldCheck />菜单与按钮权限
                    {!menusEditable && <span className="badge badge--neutral" style={{ marginLeft: 8 }}>只读</span>}
                  </div>
                  {menusQuery.isLoading ? <InlineLoader text="加载菜单" /> : menusQuery.isError ? (
                    <p className="muted-note">无法加载菜单树：{menusQuery.error instanceof ApiError ? menusQuery.error.message : '请稍后重试'}</p>
                  ) : (
                    <PermissionTree menus={menus} value={normalizedMenus} disabled={!menusEditable} onChange={(menuIds) => setForm({ ...form, menuIds })} />
                  )}
                </div>
              </motion.div>
            </AnimatePresence>
          )}
        </section>
      </div>

      <Modal
        open={!!removing}
        onOpenChange={(open) => !open && setRemoving(null)}
        title="删除角色"
        description={removing && removing.userCount > 0
          ? `仍有 ${removing.userCount} 名成员拥有“${removing.name}”，请先为他们调整角色。`
          : `确定删除“${removing?.name}”吗？`}
        icon={<Trash2 />}
        tone="danger"
        footer={
          <>
            <Button variant="ghost" onClick={() => setRemoving(null)}>取消</Button>
            <Button variant="danger" loading={remove.isPending} disabled={!!removing && removing.userCount > 0} onClick={() => removing && remove.mutate(removing.id)}>删除</Button>
          </>
        }
      />
    </>
  )
}
