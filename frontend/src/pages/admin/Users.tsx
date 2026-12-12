import { useEffect, useMemo, useState, type ReactNode } from 'react'
import { motion } from 'framer-motion'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { toast } from 'sonner'
import {
  Coins,
  KeyRound,
  MoreHorizontal,
  Search,
  ShieldCheck,
  UserCheck,
  UserCog,
  UserPlus,
  UserRoundX,
  Users,
} from 'lucide-react'
import { PageHeader } from '@/components/layout/PageHeader'
import { Button } from '@/components/ui/Button'
import { Modal } from '@/components/ui/Modal'
import { Field, Input } from '@/components/ui/Field'
import { Select } from '@/components/ui/Select'
import { Slider, Switch } from '@/components/ui/Controls'
import { Checkbox } from '@/components/ui/Checkbox'
import { DropdownMenu, type MenuAction } from '@/components/ui/DropdownMenu'
import { Badge } from '@/components/ui/Badge'
import { EmptyState, Pagination, SkeletonRows } from '@/components/ui/Feedback'
import { DeptSelect, DeptTreeNav, deptNameMap } from '@/components/system/DeptTree'
import { systemApi } from '@/lib/api'
import { ApiError } from '@/lib/http'
import { formatBytes, formatCompact, formatDateTime, formatNumber, formatPercent, initialOf } from '@/lib/format'
import { useDebounced } from '@/hooks/useUi'
import { useCan } from '@/store/authz'
import type { RoleBrief, SystemUser } from '@/lib/types'

type DialogType = 'create' | 'edit' | 'roles' | 'quota' | 'password'
interface DialogState {
  type: DialogType
  user?: SystemUser
}

const PAGE_SIZE = 10
const MB = 1024 * 1024

const STATUS_OPTIONS = [
  { value: '', label: '全部状态' },
  { value: '1', label: '正常' },
  { value: '0', label: '已停用' },
]

function errorText(error: unknown, fallback: string) {
  return error instanceof ApiError ? error.message : fallback
}

/** limit 为 null 表示不限：只显示已用量，不画进度。 */
function UsageCell({ used, limit, format }: { used: number; limit: number | null; format: (value: number) => string }) {
  // 不限：没有进度可画，紧凑显示"已用 / 不限"，不占进度条的宽度
  if (limit == null) {
    return (
      <span className="nowrap" style={{ fontSize: 12 }}>
        <span className="num">{format(used)}</span>
        <span className="faint"> / 不限</span>
      </span>
    )
  }
  const percent = limit === 0 ? 100 : formatPercent(used, limit)
  const color = percent >= 90 ? 'var(--rouge)' : percent >= 70 ? 'var(--amber)' : 'var(--jade)'
  return (
    <div className="usage-bar">
      <div className="usage-bar__track">
        <motion.span
          initial={{ width: 0 }}
          animate={{ width: `${Math.max(2, percent)}%` }}
          transition={{ duration: 0.9, ease: [0.16, 1, 0.3, 1] }}
          style={{ background: color }}
        />
      </div>
      <div className="usage-bar__text">
        <span className="num">{format(used)} / {limit === 0 ? '已暂停' : format(limit)}</span>
        <span className="num">{percent}%</span>
      </div>
    </div>
  )
}

/** 角色多选：内置角色带标记。 */
function RolePicker({ roles, value, onChange }: { roles: RoleBrief[]; value: string[]; onChange: (ids: string[]) => void }) {
  if (!roles.length) return <p className="muted-note">暂无可分配的角色，或你没有查看角色的权限。</p>
  return (
    <div className="role-picker">
      {roles.map((role) => {
        const checked = value.includes(role.id)
        return (
          <Checkbox
            key={role.id}
            className="role-picker__item"
            checked={checked}
            onChange={(next) => onChange(next ? [...value, role.id] : value.filter((id) => id !== role.id))}
            label={<><strong>{role.name}</strong><code>{role.code}</code></>}
          />
        )
      })}
    </div>
  )
}

export function AdminUsersPage() {
  const queryClient = useQueryClient()
  const can = useCan()
  const [page, setPage] = useState(1)
  const [keyword, setKeyword] = useState('')
  const debounced = useDebounced(keyword)
  const [deptId, setDeptId] = useState('')
  const [roleId, setRoleId] = useState('')
  const [status, setStatus] = useState('')
  const [dialog, setDialog] = useState<DialogState | null>(null)

  const [createForm, setCreateForm] = useState({ username: '', nickname: '', email: '', password: '', deptId: '', roleIds: [] as string[] })
  const [editForm, setEditForm] = useState({ nickname: '', email: '', deptId: '', enabled: true })
  const [roleIds, setRoleIds] = useState<string[]>([])
  // 额度默认不限；打开"设置上限"才有具体数值（Token 上限 0 表示暂停提问）
  const [quota, setQuota] = useState({ tokensLimited: false, tokens: 200000, storageLimited: false, storageMb: 1024 })
  const [password, setPassword] = useState({ next: '', confirm: '' })

  const canCreate = can('system:user:create')
  const canEdit = can('system:user:edit')
  const canQuota = can('system:user:quota')
  const canReset = can('system:user:reset-password')
  const canAssign = can('system:user:assign-role')

  const deptsQuery = useQuery({ queryKey: ['system', 'depts'], queryFn: systemApi.depts, retry: false })
  const rolesQuery = useQuery({ queryKey: ['system', 'roles'], queryFn: systemApi.roles, retry: false })
  const usersQuery = useQuery({
    queryKey: ['system', 'users', { page, debounced, deptId, roleId, status }],
    queryFn: () => systemApi.users({
      page,
      size: PAGE_SIZE,
      keyword: debounced || undefined,
      deptId: deptId || undefined,
      roleId: roleId || undefined,
      status: status === '' ? undefined : status,
    }),
    placeholderData: (previous) => previous,
  })

  const depts = deptsQuery.data
  const deptNames = useMemo(() => deptNameMap(depts), [depts])
  const roles: RoleBrief[] = useMemo(() => {
    if (rolesQuery.data) return rolesQuery.data.filter((role) => role.status !== 0)
    // 没有角色查看权限时，退化为当前页成员身上出现过的角色
    const seen = new Map<string, RoleBrief>()
    usersQuery.data?.records.forEach((user) => user.roles.forEach((role) => seen.set(role.id, role)))
    return [...seen.values()]
  }, [rolesQuery.data, usersQuery.data])

  const records = usersQuery.data?.records ?? []

  useEffect(() => {
    if (!dialog) return
    const user = dialog.user
    if (dialog.type === 'create') {
      const defaultRole = roles.find((role) => role.code === 'MEMBER')
      setCreateForm({ username: '', nickname: '', email: '', password: '', deptId: deptId || depts?.[0]?.id || '', roleIds: defaultRole ? [defaultRole.id] : [] })
    }
    if (user && dialog.type === 'edit') setEditForm({ nickname: user.nickname ?? '', email: user.email ?? '', deptId: user.deptId ?? '', enabled: user.status === 1 })
    if (user && dialog.type === 'roles') setRoleIds(user.roles.map((role) => role.id))
    if (user && dialog.type === 'quota') setQuota({
      tokensLimited: user.monthlyTokenLimit != null,
      tokens: user.monthlyTokenLimit ?? 200000,
      storageLimited: user.storageLimitBytes != null,
      storageMb: user.storageLimitBytes != null ? Math.round(user.storageLimitBytes / MB) : 1024,
    })
    if (dialog.type === 'password') setPassword({ next: '', confirm: '' })
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [dialog])

  const invalidate = () => {
    queryClient.invalidateQueries({ queryKey: ['system', 'users'] })
    queryClient.invalidateQueries({ queryKey: ['system', 'depts'] })
    queryClient.invalidateQueries({ queryKey: ['system', 'roles'] })
  }

  const mutation = useMutation({
    mutationFn: async (action: { type: DialogType | 'status'; user?: SystemUser; status?: number }) => {
      const id = action.user?.id ?? ''
      switch (action.type) {
        case 'create':
          await systemApi.createUser({
            username: createForm.username.trim(),
            nickname: createForm.nickname.trim() || createForm.username.trim(),
            email: createForm.email.trim() || undefined,
            password: createForm.password,
            deptId: createForm.deptId,
            roleIds: createForm.roleIds,
          })
          return '成员已创建'
        case 'edit':
          await systemApi.updateUser(id, {
            nickname: editForm.nickname.trim(),
            email: editForm.email.trim(),
            deptId: editForm.deptId || undefined,
            status: editForm.enabled ? 1 : 0,
          })
          return '成员信息已更新'
        case 'roles':
          await systemApi.setUserRoles(id, roleIds)
          return '角色已更新，权限即时生效'
        case 'quota':
          await systemApi.setUserQuota(id, {
            monthlyTokenLimit: quota.tokensLimited ? quota.tokens : null,
            storageLimitBytes: quota.storageLimited ? quota.storageMb * MB : null,
          })
          return '额度已调整'
        case 'password':
          await systemApi.resetPassword(id, password.next)
          return '密码已重置，该成员需要重新登录'
        case 'status':
          await systemApi.updateUser(id, { status: action.status })
          return action.status === 1 ? '账号已恢复' : '账号已停用，已签发的令牌立即失效'
      }
    },
    onSuccess: (message) => {
      toast.success(message)
      setDialog(null)
      invalidate()
    },
    onError: (error) => toast.error(errorText(error, '操作失败')),
  })

  const actionsOf = (user: SystemUser): MenuAction[] => {
    const actions: MenuAction[] = []
    if (canEdit) actions.push({ label: '编辑资料', icon: <UserCog />, onSelect: () => setDialog({ type: 'edit', user }) })
    if (canAssign) actions.push({ label: '分配角色', icon: <ShieldCheck />, onSelect: () => setDialog({ type: 'roles', user }) })
    if (canQuota) actions.push({ label: '调整额度', icon: <Coins />, onSelect: () => setDialog({ type: 'quota', user }) })
    if (canReset) actions.push({ label: '重置密码', icon: <KeyRound />, onSelect: () => setDialog({ type: 'password', user }) })
    if (canEdit) {
      actions.push(user.status === 1
        ? { label: '停用账号', icon: <UserRoundX />, danger: true, separatorBefore: true, onSelect: () => mutation.mutate({ type: 'status', user, status: 0 }) }
        : { label: '恢复账号', icon: <UserCheck />, separatorBefore: true, onSelect: () => mutation.mutate({ type: 'status', user, status: 1 }) })
    }
    return actions
  }

  const submit = () => dialog && mutation.mutate({ type: dialog.type, user: dialog.user })
  const close = () => setDialog(null)
  const subject = dialog?.user ? `${dialog.user.nickname || dialog.user.username}（@${dialog.user.username}）` : ''

  const createValid = /^[a-zA-Z0-9_]{4,32}$/.test(createForm.username.trim()) && createForm.password.length >= 8 && !!createForm.deptId
  const passwordValid = password.next.length >= 8 && password.next === password.confirm

  const dialogMeta: Record<DialogType, { title: string; icon: ReactNode; description?: string; valid: boolean; submitLabel: string }> = {
    create: { title: '新增成员', icon: <UserPlus />, valid: createValid, submitLabel: '创建' },
    edit: { title: '编辑成员', icon: <UserCog />, description: subject, valid: !!editForm.nickname.trim(), submitLabel: '保存' },
    roles: { title: '分配角色', icon: <ShieldCheck />, description: subject, valid: true, submitLabel: '保存' },
    quota: { title: '调整额度', icon: <Coins />, description: subject, valid: quota.tokens >= 0 && quota.storageMb >= 0, submitLabel: '保存' },
    password: { title: '重置密码', icon: <KeyRound />, description: `${subject} · 重置后该成员的所有登录状态立即失效`, valid: passwordValid, submitLabel: '重置' },
  }
  const meta = dialog ? dialogMeta[dialog.type] : null

  const filtered = !!(debounced || deptId || roleId || status)

  return (
    <>
      <PageHeader
        eyebrow="用户管理"
        icon={<Users />}
        title="用户管理"
        actions={canCreate ? <Button variant="primary" icon={<UserPlus />} onClick={() => setDialog({ type: 'create' })}>新增成员</Button> : undefined}
      />

      <div className="sys-split">
        <aside className="card sys-split__aside">
          <div className="sys-split__aside-head">组织架构</div>
          {deptsQuery.isLoading ? (
            <SkeletonRows rows={4} />
          ) : deptsQuery.isError ? (
            <p className="muted-note" style={{ padding: '0 8px' }}>无法加载部门树</p>
          ) : (
            <DeptTreeNav depts={depts} value={deptId} onChange={(id) => { setDeptId(id); setPage(1) }} />
          )}
        </aside>

        <section className="card card--pad" style={{ minWidth: 0 }}>
          <div className="toolbar">
            <div className="toolbar__left">
              <div className="search-field">
                <Input icon={<Search />} value={keyword} onChange={(event) => { setKeyword(event.target.value); setPage(1) }} placeholder="用户名 / 昵称 / 邮箱" />
              </div>
              <Select
                value={roleId}
                onChange={(value) => { setRoleId(value); setPage(1) }}
                options={[{ value: '', label: '全部角色' }, ...roles.map((role) => ({ value: role.id, label: role.name }))]}
                ariaLabel="角色筛选"
              />
              <Select value={status} onChange={(value) => { setStatus(value); setPage(1) }} options={STATUS_OPTIONS} ariaLabel="状态筛选" />
            </div>
            <span className="faint" style={{ fontSize: 12.5 }}>
              {deptId ? `${deptNames.get(deptId) ?? ''}（含下级）· ` : ''}共 {usersQuery.data?.total ?? 0} 人
            </span>
          </div>

          {usersQuery.isLoading ? (
            <SkeletonRows rows={5} />
          ) : records.length === 0 ? (
            <EmptyState title={filtered ? '没有匹配的成员' : '还没有成员'} description={filtered ? '换个部门或关键词再试试。' : '新增第一位成员吧。'} />
          ) : (
            <>
              <div className="table-wrap">
                <table className="table">
                  <thead>
                    <tr>
                      <th>成员</th>
                      <th>部门</th>
                      <th>角色</th>
                      <th>状态</th>
                      <th>本月 Token</th>
                      <th>存储空间</th>
                      <th className="right">最近登录</th>
                      <th style={{ width: 56 }} />
                    </tr>
                  </thead>
                  <motion.tbody initial="initial" animate="enter" variants={{ enter: { transition: { staggerChildren: 0.035 } } }}>
                    {records.map((user) => {
                      const actions = actionsOf(user)
                      return (
                        <motion.tr key={user.id} variants={{ initial: { opacity: 0, y: 6 }, enter: { opacity: 1, y: 0 } }}>
                          <td>
                            <div className="user-cell">
                              <span className="avatar">{initialOf(user.nickname || user.username)}</span>
                              <div style={{ minWidth: 0 }}>
                                <div className="cell-title">{user.nickname || user.username}</div>
                                <div className="cell-sub">@{user.username}</div>
                                {user.email && <div className="cell-sub cell-sub--clip" title={user.email}>{user.email}</div>}
                              </div>
                            </div>
                          </td>
                          <td className="nowrap">{user.deptName || (user.deptId ? deptNames.get(user.deptId) : '') || <span className="faint">未分配</span>}</td>
                          <td>
                            <div className="badge-row">
                              {user.roles.length
                                ? user.roles.map((role) => (
                                    <Badge key={role.id} tone={role.code === 'TENANT_ADMIN' ? 'pending' : 'info'}>{role.name}</Badge>
                                  ))
                                : <span className="faint">—</span>}
                            </div>
                          </td>
                          <td>
                            <Badge tone={user.status === 1 ? 'ready' : 'failed'}>
                              <span className="badge__dot" />
                              {user.status === 1 ? '正常' : '已停用'}
                            </Badge>
                          </td>
                          <td><UsageCell used={user.usedTokens} limit={user.monthlyTokenLimit} format={formatCompact} /></td>
                          <td><UsageCell used={user.usedStorageBytes} limit={user.storageLimitBytes} format={formatBytes} /></td>
                          <td className="right faint nowrap">{formatDateTime(user.lastLoginAt)}</td>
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
              <Pagination page={page} size={PAGE_SIZE} total={usersQuery.data?.total ?? 0} onChange={setPage} />
            </>
          )}
        </section>
      </div>

      <Modal
        open={!!dialog}
        onOpenChange={(open) => !open && close()}
        variant="sheet"
        title={meta?.title ?? ''}
        description={meta?.description}
        icon={meta?.icon}
        footer={
          <>
            <Button variant="ghost" onClick={close}>取消</Button>
            <Button variant="primary" loading={mutation.isPending} disabled={!meta?.valid} onClick={submit}>{meta?.submitLabel}</Button>
          </>
        }
      >
        {dialog?.type === 'create' && (
          <>
            <Field label="用户名" hint="4-32 位字母、数字或下划线，企业内唯一" htmlFor="u-username">
              <Input id="u-username" value={createForm.username} autoFocus onChange={(event) => setCreateForm({ ...createForm, username: event.target.value })} />
            </Field>
            <Field label="昵称" htmlFor="u-nickname">
              <Input id="u-nickname" value={createForm.nickname} maxLength={20} onChange={(event) => setCreateForm({ ...createForm, nickname: event.target.value })} placeholder="默认同用户名" />
            </Field>
            <Field label="邮箱" hint="可选" htmlFor="u-email">
              <Input id="u-email" type="email" value={createForm.email} onChange={(event) => setCreateForm({ ...createForm, email: event.target.value })} />
            </Field>
            <Field label="初始密码" hint="至少 8 位" htmlFor="u-password">
              <Input id="u-password" type="password" autoComplete="new-password" value={createForm.password} onChange={(event) => setCreateForm({ ...createForm, password: event.target.value })} />
            </Field>
            <Field label="所属部门" htmlFor="u-dept">
              <DeptSelect id="u-dept" depts={depts} value={createForm.deptId} onChange={(value) => setCreateForm({ ...createForm, deptId: value })} />
            </Field>
            <Field label="角色">
              <RolePicker roles={roles} value={createForm.roleIds} onChange={(ids) => setCreateForm({ ...createForm, roleIds: ids })} />
            </Field>
          </>
        )}

        {dialog?.type === 'edit' && (
          <>
            <Field label="昵称" htmlFor="e-nickname">
              <Input id="e-nickname" value={editForm.nickname} maxLength={20} onChange={(event) => setEditForm({ ...editForm, nickname: event.target.value })} />
            </Field>
            <Field label="邮箱" hint="可选" htmlFor="e-email">
              <Input id="e-email" type="email" value={editForm.email} onChange={(event) => setEditForm({ ...editForm, email: event.target.value })} />
            </Field>
            <Field label="所属部门" hint="只能调入你的数据范围内的部门" htmlFor="e-dept">
              <DeptSelect id="e-dept" depts={depts} value={editForm.deptId} onChange={(value) => setEditForm({ ...editForm, deptId: value })} />
            </Field>
            <div className="tool-row" style={{ marginTop: 10 }}>
              <span className="tool-row__icon"><UserCheck /></span>
              <div className="tool-row__text">
                <strong>账号可用</strong>
                <span>关闭后无法登录，已签发的令牌立即失效</span>
              </div>
              <Switch checked={editForm.enabled} onChange={(enabled) => setEditForm({ ...editForm, enabled })} label="账号可用" />
            </div>
          </>
        )}

        {dialog?.type === 'roles' && (
          <>
            <RolePicker roles={roles} value={roleIds} onChange={setRoleIds} />
          </>
        )}

        {dialog?.type === 'quota' && dialog.user && (
          <>
            <div className="param-row">
              <div className="param-row__head">
                <strong>月度 Token 上限</strong>
                <span className="param-row__value">
                  {quota.tokensLimited ? (quota.tokens === 0 ? '暂停提问' : formatCompact(quota.tokens)) : '不限'}
                </span>
              </div>
              <Switch checked={quota.tokensLimited} onChange={(tokensLimited) => setQuota({ ...quota, tokensLimited })} label="为该成员设置上限" />
              {quota.tokensLimited && (
                <>
                  <Slider value={quota.tokens} min={0} max={5_000_000} step={50_000} onChange={(tokens) => setQuota({ ...quota, tokens })} label="月度 Token 上限" />
                  <div className="usage-bar__text" style={{ marginTop: 8 }}>
                    <span>本月已用 {formatNumber(dialog.user.usedTokens)} · 设为 0 即暂停提问</span>
                    <span>500 万</span>
                  </div>
                  <div style={{ marginTop: 12 }}>
                    <Input type="number" min={0} step={10000} value={quota.tokens} onChange={(event) => setQuota({ ...quota, tokens: Math.max(0, Number(event.target.value)) })} aria-label="月度 Token 上限" />
                  </div>
                </>
              )}
            </div>
            <div className="param-row">
              <div className="param-row__head">
                <strong>存储空间上限</strong>
                <span className="param-row__value">{quota.storageLimited ? formatBytes(quota.storageMb * MB) : '不限'}</span>
              </div>
              <Switch checked={quota.storageLimited} onChange={(storageLimited) => setQuota({ ...quota, storageLimited })} label="为该成员设置上限" />
              {quota.storageLimited && (
                <>
                  <Slider value={quota.storageMb} min={0} max={10240} step={50} onChange={(storageMb) => setQuota({ ...quota, storageMb })} label="存储空间上限" />
                  <div className="usage-bar__text" style={{ marginTop: 8 }}>
                    <span>已用 {formatBytes(dialog.user.usedStorageBytes)}</span>
                    <span>10 GB</span>
                  </div>
                  <div style={{ marginTop: 12 }}>
                    <Input type="number" min={0} step={50} value={quota.storageMb} onChange={(event) => setQuota({ ...quota, storageMb: Math.max(0, Number(event.target.value)) })} aria-label="存储空间上限（MB）" />
                  </div>
                </>
              )}
            </div>
          </>
        )}

        {dialog?.type === 'password' && (
          <>
            <Field label="新密码" hint="至少 8 位" htmlFor="r-password">
              <Input id="r-password" type="password" autoComplete="new-password" value={password.next} autoFocus onChange={(event) => setPassword({ ...password, next: event.target.value })} />
            </Field>
            <Field label="确认新密码" htmlFor="r-confirm" error={password.confirm && password.confirm !== password.next ? '两次输入不一致' : undefined}>
              <Input id="r-confirm" type="password" autoComplete="new-password" value={password.confirm} onChange={(event) => setPassword({ ...password, confirm: event.target.value })} />
            </Field>
          </>
        )}
      </Modal>
    </>
  )
}
