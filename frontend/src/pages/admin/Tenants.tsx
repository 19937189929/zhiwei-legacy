import { useEffect, useState } from 'react'
import { motion } from 'framer-motion'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { toast } from 'sonner'
import { AlertTriangle, Building2, CalendarClock, MoreHorizontal, Pencil, Plus, Power, PowerOff, Search, UserRound } from 'lucide-react'
import { PageHeader } from '@/components/layout/PageHeader'
import { Button } from '@/components/ui/Button'
import { Modal } from '@/components/ui/Modal'
import { Field, Input } from '@/components/ui/Field'
import { Switch } from '@/components/ui/Controls'
import { Badge } from '@/components/ui/Badge'
import { DropdownMenu, type MenuAction } from '@/components/ui/DropdownMenu'
import { EmptyState, Pagination, SkeletonRows } from '@/components/ui/Feedback'
import { systemApi } from '@/lib/api'
import { ApiError } from '@/lib/http'
import { formatDate, formatDateTime, isExpired } from '@/lib/format'
import { useDebounced } from '@/hooks/useUi'
import { useCan } from '@/store/authz'
import type { Tenant } from '@/lib/types'

const PAGE_SIZE = 10
const PLATFORM_TENANT_ID = '1'

/** "2027-12-04T00:00:00" → "2027-12-04"（date 输入框的格式）。 */
function toDateInput(value?: string | null): string {
  return value ? value.slice(0, 10) : ''
}

/** 到期日取当天结束，避免"选了 12 月 4 日却在 4 日零点就到期"。 */
function fromDateInput(value: string): string | undefined {
  return value ? `${value}T23:59:59` : undefined
}

function daysLeft(value?: string | null): number | null {
  if (!value) return null
  const time = new Date(value).getTime()
  if (Number.isNaN(time)) return null
  return Math.ceil((time - Date.now()) / 86_400_000)
}

interface CreateForm {
  code: string
  name: string
  expireAt: string
  contactName: string
  contactPhone: string
  adminUsername: string
  adminPassword: string
  adminNickname: string
}

interface EditForm {
  name: string
  expireAt: string
  contactName: string
  contactPhone: string
  allowRegister: boolean
}

export function AdminTenantsPage() {
  const queryClient = useQueryClient()
  const can = useCan()
  const [page, setPage] = useState(1)
  const [keyword, setKeyword] = useState('')
  const debounced = useDebounced(keyword)
  const [creating, setCreating] = useState(false)
  const [editing, setEditing] = useState<Tenant | null>(null)
  const [toggling, setToggling] = useState<Tenant | null>(null)
  const [createForm, setCreateForm] = useState<CreateForm>({
    code: '', name: '', expireAt: '', contactName: '', contactPhone: '', adminUsername: 'admin', adminPassword: '', adminNickname: '',
  })
  const [editForm, setEditForm] = useState<EditForm>({ name: '', expireAt: '', contactName: '', contactPhone: '', allowRegister: false })

  const canCreate = can('platform:tenant:create')
  const canEdit = can('platform:tenant:edit')
  const canStatus = can('platform:tenant:status')

  const tenantsQuery = useQuery({
    queryKey: ['system', 'tenants', page, debounced],
    queryFn: () => systemApi.tenants(page, PAGE_SIZE, debounced || undefined),
    placeholderData: (previous) => previous,
  })

  useEffect(() => {
    if (creating) {
      const oneYear = new Date()
      oneYear.setFullYear(oneYear.getFullYear() + 1)
      setCreateForm({
        code: '', name: '',
        expireAt: oneYear.toISOString().slice(0, 10), contactName: '', contactPhone: '',
        adminUsername: 'admin', adminPassword: '', adminNickname: '',
      })
    }
  }, [creating])

  useEffect(() => {
    if (editing) {
      setEditForm({
        name: editing.name,
        expireAt: toDateInput(editing.expireAt),
        contactName: editing.contactName ?? '',
        contactPhone: editing.contactPhone ?? '',
        allowRegister: editing.allowRegister === true || editing.allowRegister === 1,
      })
    }
  }, [editing])

  const invalidate = () => queryClient.invalidateQueries({ queryKey: ['system', 'tenants'] })
  const onError = (error: unknown) => toast.error(error instanceof ApiError ? error.message : '操作失败')

  const create = useMutation({
    mutationFn: () => systemApi.createTenant({
      code: createForm.code.trim().toLowerCase(),
      name: createForm.name.trim(),
      expireAt: fromDateInput(createForm.expireAt),
      contactName: createForm.contactName.trim() || undefined,
      contactPhone: createForm.contactPhone.trim() || undefined,
      adminUsername: createForm.adminUsername.trim(),
      adminPassword: createForm.adminPassword,
      adminNickname: createForm.adminNickname.trim() || undefined,
    }),
    onSuccess: () => {
      toast.success(`企业“${createForm.name.trim()}”已开通，管理员可用企业编码 ${createForm.code.trim().toLowerCase()} 登录`)
      setCreating(false)
      invalidate()
    },
    onError,
  })

  const update = useMutation({
    mutationFn: () => systemApi.updateTenant(editing!.id, {
      name: editForm.name.trim(),
      expireAt: fromDateInput(editForm.expireAt) ?? null,
      contactName: editForm.contactName.trim(),
      contactPhone: editForm.contactPhone.trim(),
      allowRegister: editForm.allowRegister ? 1 : 0,
    }),
    onSuccess: () => {
      toast.success('企业信息已更新')
      setEditing(null)
      invalidate()
    },
    onError,
  })

  const toggle = useMutation({
    mutationFn: (tenant: Tenant) => systemApi.setTenantStatus(tenant.id, tenant.status === 1 ? 0 : 1),
    onSuccess: (_, tenant) => {
      toast.success(tenant.status === 1 ? `已停用“${tenant.name}”，该企业所有账号立即下线` : `已启用“${tenant.name}”`)
      setToggling(null)
      invalidate()
    },
    onError,
  })

  const records = tenantsQuery.data?.records ?? []

  const actionsOf = (tenant: Tenant): MenuAction[] => {
    const actions: MenuAction[] = []
    if (canEdit) actions.push({ label: '编辑', icon: <Pencil />, onSelect: () => setEditing(tenant) })
    if (canStatus && tenant.id !== PLATFORM_TENANT_ID) {
      actions.push(tenant.status === 1
        ? { label: '停用企业', icon: <PowerOff />, danger: true, separatorBefore: actions.length > 0, onSelect: () => setToggling(tenant) }
        : { label: '启用企业', icon: <Power />, separatorBefore: actions.length > 0, onSelect: () => setToggling(tenant) })
    }
    return actions
  }

  const createValid =
    /^[a-z][a-z0-9_-]{1,31}$/.test(createForm.code.trim().toLowerCase()) &&
    !!createForm.name.trim() &&
    /^[a-zA-Z0-9_]{4,32}$/.test(createForm.adminUsername.trim()) &&
    createForm.adminPassword.length >= 8

  return (
    <>
      <PageHeader
        eyebrow="平台管理"
        icon={<Building2 />}
        title="租户管理"
        actions={
          <>
            <div className="search-field">
              <Input icon={<Search />} value={keyword} onChange={(event) => { setKeyword(event.target.value); setPage(1) }} placeholder="企业名称 / 编码" />
            </div>
            {canCreate && <Button variant="primary" icon={<Plus />} onClick={() => setCreating(true)}>开通企业</Button>}
          </>
        }
      />

      <section className="card card--pad">
        {tenantsQuery.isLoading ? (
          <SkeletonRows rows={5} />
        ) : records.length === 0 ? (
          <EmptyState title={debounced ? '没有匹配的企业' : '还没有租户'} description={debounced ? '换个关键词再试试。' : '开通第一家企业吧。'} />
        ) : (
          <>
            <div className="table-wrap">
              <table className="table">
                <thead>
                  <tr>
                    <th>企业</th>
                    <th>状态</th>
                    <th>到期时间</th>
                    <th className="right">成员</th>
                    <th>联系人</th>
                    <th className="right">开通时间</th>
                    <th style={{ width: 56 }} />
                  </tr>
                </thead>
                <motion.tbody initial="initial" animate="enter" variants={{ enter: { transition: { staggerChildren: 0.04 } } }}>
                  {records.map((tenant) => {
                    const expired = isExpired(tenant.expireAt)
                    const left = daysLeft(tenant.expireAt)
                    const actions = actionsOf(tenant)
                    return (
                      <motion.tr key={tenant.id} variants={{ initial: { opacity: 0, y: 6 }, enter: { opacity: 1, y: 0 } }}>
                        <td>
                          <div className="user-cell">
                            <span className="avatar">{tenant.name.slice(0, 1)}</span>
                            <div>
                              <div className="cell-title">
                                {tenant.name}
                                {tenant.id === PLATFORM_TENANT_ID && <span className="badge badge--pending" style={{ marginLeft: 8 }}>平台</span>}
                              </div>
                              <div className="cell-sub mono-cell">{tenant.code}</div>
                            </div>
                          </div>
                        </td>
                        <td>
                          <Badge tone={tenant.status === 1 ? 'ready' : 'failed'}>
                            <span className="badge__dot" />
                            {tenant.status === 1 ? '正常' : '已停用'}
                          </Badge>
                        </td>
                        <td>
                          {!tenant.expireAt ? (
                            <span className="faint">长期有效</span>
                          ) : (
                            <div className="expire-cell">
                              <span className="num">{formatDate(tenant.expireAt)}</span>
                              {expired ? (
                                <Badge tone="failed"><AlertTriangle style={{ width: 12, height: 12 }} />已到期</Badge>
                              ) : left !== null && left <= 30 ? (
                                <Badge tone="pending"><CalendarClock style={{ width: 12, height: 12 }} />{left} 天后到期</Badge>
                              ) : null}
                            </div>
                          )}
                        </td>
                        <td className="right num">{tenant.userCount ?? 0}</td>
                        <td>
                          {tenant.contactName ? (
                            <>
                              <div>{tenant.contactName}</div>
                              {tenant.contactPhone && <div className="cell-sub">{tenant.contactPhone}</div>}
                            </>
                          ) : <span className="faint">—</span>}
                        </td>
                        <td className="right faint">{formatDateTime(tenant.createdAt)}</td>
                        <td>
                          <div className="cell-actions">
                            {actions.length > 0 && (
                              <DropdownMenu trigger={<Button variant="ghost" size="sm" iconOnly icon={<MoreHorizontal />}>操作</Button>} actions={actions} />
                            )}
                          </div>
                        </td>
                      </motion.tr>
                    )
                  })}
                </motion.tbody>
              </table>
            </div>
            <Pagination page={page} size={PAGE_SIZE} total={tenantsQuery.data?.total ?? 0} onChange={setPage} />
          </>
        )}
      </section>

      <Modal
        open={creating}
        onOpenChange={setCreating}
        variant="sheet"
        title="开通企业"
        description="企业编码用于登录，创建后不可修改。开通后企业管理员在控制台「Agent 配置」里接入自己的大模型。"
        icon={<Building2 />}
        footer={
          <>
            <Button variant="ghost" onClick={() => setCreating(false)}>取消</Button>
            <Button variant="primary" loading={create.isPending} disabled={!createValid} onClick={() => create.mutate()}>开通</Button>
          </>
        }
      >
        <Field label="企业编码" hint="小写字母开头，2-32 位" htmlFor="t-code">
          <Input id="t-code" value={createForm.code} autoFocus className="mono-input" onChange={(event) => setCreateForm({ ...createForm, code: event.target.value.toLowerCase() })} placeholder="例如 yunfan" />
        </Field>
        <Field label="企业名称" htmlFor="t-name">
          <Input id="t-name" value={createForm.name} maxLength={60} onChange={(event) => setCreateForm({ ...createForm, name: event.target.value })} placeholder="云帆智造科技有限公司" />
        </Field>
        <Field label="到期日" hint="留空表示长期有效" htmlFor="t-expire">
          <Input id="t-expire" type="date" value={createForm.expireAt} onChange={(event) => setCreateForm({ ...createForm, expireAt: event.target.value })} />
        </Field>
        <div className="form-grid" style={{ marginTop: 18 }}>
          <Field label="联系人" hint="可选" htmlFor="t-contact">
            <Input id="t-contact" value={createForm.contactName} onChange={(event) => setCreateForm({ ...createForm, contactName: event.target.value })} />
          </Field>
          <Field label="联系电话" hint="可选" htmlFor="t-phone">
            <Input id="t-phone" value={createForm.contactPhone} onChange={(event) => setCreateForm({ ...createForm, contactPhone: event.target.value })} />
          </Field>
        </div>

        <div className="sheet-section">
          <div className="sheet-section__title"><UserRound />初始管理员</div>
          <Field label="用户名" htmlFor="t-admin">
            <Input id="t-admin" value={createForm.adminUsername} onChange={(event) => setCreateForm({ ...createForm, adminUsername: event.target.value })} />
          </Field>
          <Field label="初始密码" hint="至少 8 位" htmlFor="t-admin-pwd">
            <Input id="t-admin-pwd" type="password" autoComplete="new-password" value={createForm.adminPassword} onChange={(event) => setCreateForm({ ...createForm, adminPassword: event.target.value })} />
          </Field>
          <Field label="昵称" hint="可选" htmlFor="t-admin-nick">
            <Input id="t-admin-nick" value={createForm.adminNickname} onChange={(event) => setCreateForm({ ...createForm, adminNickname: event.target.value })} placeholder="企业管理员" />
          </Field>
        </div>
      </Modal>

      <Modal
        open={!!editing}
        onOpenChange={(open) => !open && setEditing(null)}
        variant="sheet"
        title="编辑企业"
        description={editing ? `企业编码 ${editing.code}` : ''}
        icon={<Pencil />}
        footer={
          <>
            <Button variant="ghost" onClick={() => setEditing(null)}>取消</Button>
            <Button variant="primary" loading={update.isPending} disabled={!editForm.name.trim()} onClick={() => update.mutate()}>保存</Button>
          </>
        }
      >
        <Field label="企业名称" htmlFor="te-name">
          <Input id="te-name" value={editForm.name} maxLength={60} onChange={(event) => setEditForm({ ...editForm, name: event.target.value })} />
        </Field>
        <Field label="到期日" hint="留空表示长期有效" htmlFor="te-expire">
          <Input id="te-expire" type="date" value={editForm.expireAt} onChange={(event) => setEditForm({ ...editForm, expireAt: event.target.value })} />
        </Field>
        <div className="form-grid" style={{ marginTop: 18 }}>
          <Field label="联系人" htmlFor="te-contact">
            <Input id="te-contact" value={editForm.contactName} onChange={(event) => setEditForm({ ...editForm, contactName: event.target.value })} />
          </Field>
          <Field label="联系电话" htmlFor="te-phone">
            <Input id="te-phone" value={editForm.contactPhone} onChange={(event) => setEditForm({ ...editForm, contactPhone: event.target.value })} />
          </Field>
        </div>
        <div className="tool-row" style={{ marginTop: 10 }}>
          <span className="tool-row__icon"><UserRound /></span>
          <div className="tool-row__text">
            <strong>开放自助注册</strong>
            <span>开启后，知道企业编码的人可以自行注册为普通成员</span>
          </div>
          <Switch checked={editForm.allowRegister} onChange={(allowRegister) => setEditForm({ ...editForm, allowRegister })} label="开放自助注册" />
        </div>
      </Modal>

      <Modal
        open={!!toggling}
        onOpenChange={(open) => !open && setToggling(null)}
        title={toggling?.status === 1 ? '停用企业' : '启用企业'}
        description={toggling?.status === 1
          ? `停用后“${toggling?.name}”的 ${toggling?.userCount ?? 0} 名成员将立即下线且无法登录，数据会保留。`
          : `启用后“${toggling?.name}”的成员可以重新登录${isExpired(toggling?.expireAt) ? '；注意该企业已到期，请同时延长到期日' : ''}。`}
        icon={toggling?.status === 1 ? <PowerOff /> : <Power />}
        tone={toggling?.status === 1 ? 'danger' : 'default'}
        footer={
          <>
            <Button variant="ghost" onClick={() => setToggling(null)}>取消</Button>
            <Button
              variant={toggling?.status === 1 ? 'danger' : 'primary'}
              loading={toggle.isPending}
              onClick={() => toggling && toggle.mutate(toggling)}
            >
              {toggling?.status === 1 ? '确认停用' : '确认启用'}
            </Button>
          </>
        }
      />
    </>
  )
}
