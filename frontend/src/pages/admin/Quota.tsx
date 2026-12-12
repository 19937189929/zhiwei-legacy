import { useMemo, useState } from 'react'
import { motion } from 'framer-motion'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { toast } from 'sonner'
import clsx from 'clsx'
import { ChevronRight, Coins, Gauge, Network, Pencil, RefreshCw } from 'lucide-react'
import { PageHeader } from '@/components/layout/PageHeader'
import { Button } from '@/components/ui/Button'
import { Modal } from '@/components/ui/Modal'
import { Field, Input } from '@/components/ui/Field'
import { Switch } from '@/components/ui/Controls'
import { Badge } from '@/components/ui/Badge'
import { EmptyState, SkeletonRows } from '@/components/ui/Feedback'
import { UsageBar } from '@/components/system/UsageBar'
import { systemApi } from '@/lib/api'
import { ApiError } from '@/lib/http'
import { formatCompact, formatNumber } from '@/lib/format'
import { useAuthzStore, useCan } from '@/store/authz'
import type { DeptQuotaNode } from '@/lib/types'

interface Row {
  node: DeptQuotaNode
  depth: number
  hasChildren: boolean
  /** 最近一个设置了额度的上级部门的额度，用于提示"受上级约束"。 */
  inherited: number | null
}

function flatten(nodes: DeptQuotaNode[], depth = 0, inherited: number | null = null, out: Row[] = []): Row[] {
  for (const node of nodes) {
    const children = node.children ?? []
    out.push({ node, depth, hasChildren: children.length > 0, inherited })
    flatten(children, depth + 1, node.limit ?? inherited, out)
  }
  return out
}

export function AdminQuotaPage() {
  const queryClient = useQueryClient()
  const can = useCan()
  const canEdit = can('console:quota:edit')
  // 企业总额度只能由全企业数据范围的管理员调整（部门负责人只能往下分自己部门的额度）
  const me = useAuthzStore((state) => state.me)
  const canEditPool = canEdit && (me?.superAdmin || me?.dataScope === 'ALL')
  const [poolOpen, setPoolOpen] = useState(false)
  const [poolLimited, setPoolLimited] = useState(false)
  const [poolInput, setPoolInput] = useState('')
  const [collapsed, setCollapsed] = useState<Set<string>>(new Set())
  const [editing, setEditing] = useState<DeptQuotaNode | null>(null)
  const [limited, setLimited] = useState(true)
  const [limitInput, setLimitInput] = useState('')

  const query = useQuery({ queryKey: ['system', 'quota'], queryFn: systemApi.quotaOverview })
  const data = query.data
  const rows = useMemo(() => flatten(data?.depts ?? []), [data])

  // 被收起的部门的整棵子树都隐藏
  const hidden = useMemo(() => {
    const result = new Set<string>()
    const hide = (nodes: DeptQuotaNode[] | undefined) => nodes?.forEach((child) => { result.add(child.id); hide(child.children) })
    rows.forEach(({ node }) => { if (collapsed.has(node.id)) hide(node.children) })
    return result
  }, [rows, collapsed])

  const save = useMutation({
    mutationFn: () => systemApi.setDeptQuota(editing!.id, limited ? Math.max(0, Math.round(Number(limitInput) * 10_000)) : null),
    onSuccess: () => {
      toast.success(limited ? `已为“${editing?.name}”设置月度额度` : `已取消“${editing?.name}”的单独限制`)
      setEditing(null)
      queryClient.invalidateQueries({ queryKey: ['system', 'quota'] })
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '保存失败'),
  })

  const savePool = useMutation({
    mutationFn: () => systemApi.setTenantPool(poolLimited ? Math.max(1, Math.round(Number(poolInput) * 10_000)) : null),
    onSuccess: () => {
      toast.success(poolLimited ? '已设置企业每月总额度' : '企业总额度已改为不限')
      setPoolOpen(false)
      queryClient.invalidateQueries({ queryKey: ['system', 'quota'] })
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '保存失败'),
  })

  const openPool = () => {
    setPoolLimited(!!pool && !pool.unlimited)
    setPoolInput(pool && !pool.unlimited ? String(pool.limit / 10_000) : '')
    setPoolOpen(true)
  }

  const openEdit = (node: DeptQuotaNode) => {
    setEditing(node)
    setLimited(node.limit != null)
    setLimitInput(node.limit != null ? String(node.limit / 10_000) : '')
  }

  const pool = data?.tenant
  const limitValid = !limited || (limitInput.trim() !== '' && Number(limitInput) >= 0)
  const poolValid = !poolLimited || (poolInput.trim() !== '' && Number(poolInput) > 0)

  return (
    <>
      <PageHeader
        eyebrow="企业管理"
        icon={<Coins />}
        title="额度管理"
        actions={
          <Button icon={<RefreshCw style={query.isFetching ? { animation: 'spin 900ms linear infinite' } : undefined} />} onClick={() => query.refetch()}>
            刷新
          </Button>
        }
      />

      <div className="stat-grid stat-grid--static" style={{ gridTemplateColumns: 'repeat(3, minmax(0, 1fr))', marginBottom: 16 }}>
        <div className="card stat">
          <div className="stat__head">
            <span className="stat__icon"><Gauge /></span>
            {canEditPool && pool && <Button size="sm" variant="ghost" icon={<Pencil />} onClick={openPool}>调整</Button>}
          </div>
          <div className="stat__label">企业本月总额度 · {data?.period ?? '—'}</div>
          <div className="stat__value">{pool ? (pool.unlimited ? '不限' : formatCompact(pool.limit)) : '—'}</div>
          {pool && !pool.unlimited && <div style={{ marginTop: 10 }}><UsageBar used={pool.used} limit={pool.limit} format={formatCompact} /></div>}
        </div>
        <div className="card stat">
          <div className="stat__head"><span className="stat__icon stat__icon--amber"><Coins /></span></div>
          <div className="stat__label">本月已用</div>
          <div className="stat__value">{pool ? formatCompact(pool.used) : '—'}</div>
          <div className="stat__label" style={{ marginTop: 6 }}>{pool && !pool.unlimited ? `剩余 ${formatCompact(Math.max(0, pool.limit - pool.used))}` : '未设置企业总额度'}</div>
        </div>
        <div className="card stat">
          <div className="stat__head"><span className="stat__icon stat__icon--slate"><Network /></span></div>
          <div className="stat__label">设置了单独额度的部门</div>
          <div className="stat__value">{rows.filter((row) => row.node.limit != null).length}<small style={{ fontSize: 14, marginLeft: 6 }}>/ {rows.length}</small></div>

        </div>
      </div>

      <section className="card card--pad">
        {query.isLoading ? (
          <SkeletonRows rows={5} />
        ) : rows.length === 0 ? (
          <EmptyState title="没有可管理的部门" description="数据范围内没有部门，或尚未创建组织架构。" />
        ) : (
          <div className="table-wrap">
            <table className="table tree-table">
              <thead>
                <tr>
                  <th>部门</th>
                  <th>月度额度</th>
                  <th style={{ width: '34%' }}>本月用量（含下级）</th>
                  <th style={{ width: 90 }} />
                </tr>
              </thead>
              <motion.tbody initial="initial" animate="enter" variants={{ enter: { transition: { staggerChildren: 0.025 } } }}>
                {rows.filter(({ node }) => !hidden.has(node.id)).map(({ node, depth, hasChildren, inherited }) => {
                  const open = !collapsed.has(node.id)
                  const self = data?.selfDeptId === node.id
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
                          {self && <span className="badge badge--pending" style={{ marginLeft: 8 }}>我的部门</span>}
                        </div>
                      </td>
                      <td>
                        {node.limit != null ? (
                          <span className="num" title={`${formatNumber(node.limit)} Token`}>{formatCompact(node.limit)}</span>
                        ) : inherited != null ? (
                          <span className="faint">随上级（{formatCompact(inherited)}）</span>
                        ) : (
                          <span className="faint">不单独限制</span>
                        )}
                      </td>
                      <td><UsageBar used={node.used} limit={node.limit} format={formatCompact} /></td>
                      <td>
                        <div className="cell-actions">
                          {canEdit && !self && (
                            <Button variant="ghost" size="sm" icon={<Pencil />} onClick={() => openEdit(node)}>调整</Button>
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
        title="调整部门额度"
        description={editing ? `${editing.name} · 本月已用 ${formatCompact(editing.used)}` : ''}
        icon={<Coins />}
        footer={
          <>
            <Button variant="ghost" onClick={() => setEditing(null)}>取消</Button>
            <Button variant="primary" loading={save.isPending} disabled={!limitValid} onClick={() => save.mutate()}>保存</Button>
          </>
        }
      >
        <div className="tool-row">
          <span className="tool-row__icon"><Gauge /></span>
          <div className="tool-row__text">
            <strong>单独限制该部门</strong>
            <span>关闭后该部门只受上级部门与企业总池约束</span>
          </div>
          <Switch checked={limited} onChange={setLimited} label="单独限制该部门" />
        </div>
        {limited && (
          <Field label="月度额度（万 Token）" hint={limitInput ? `= ${formatNumber(Math.round(Number(limitInput) * 10_000))} Token` : undefined} htmlFor="q-limit">
            <Input id="q-limit" type="number" min={0} step={10} value={limitInput} autoFocus onChange={(event) => setLimitInput(event.target.value)} placeholder="例如 500" />
          </Field>
        )}
        {editing && limited && limitInput && Number(limitInput) * 10_000 < editing.used && (
          <Badge tone="pending">新额度低于本月已用量，该部门本月内的新对话会被拒绝</Badge>
        )}
      </Modal>

      <Modal
        open={poolOpen}
        onOpenChange={setPoolOpen}
        title="企业每月总额度"
        description={pool ? `本月已用 ${formatCompact(pool.used)} · 模型费用由企业和服务商直接结算，这里只是内部预算上限` : ''}
        icon={<Gauge />}
        footer={
          <>
            <Button variant="ghost" onClick={() => setPoolOpen(false)}>取消</Button>
            <Button variant="primary" loading={savePool.isPending} disabled={!poolValid} onClick={() => savePool.mutate()}>保存</Button>
          </>
        }
      >
        <div className="tool-row">
          <span className="tool-row__icon"><Gauge /></span>
          <div className="tool-row__text">
            <strong>限制企业总用量</strong>
            <span>关闭后不限总量，只受各部门、个人的单独上限约束</span>
          </div>
          <Switch checked={poolLimited} onChange={setPoolLimited} label="限制企业总用量" />
        </div>
        {poolLimited && (
          <Field label="每月总额度（万 Token）" hint={poolInput ? `= ${formatNumber(Math.round(Number(poolInput) * 10_000))} Token；不能低于已分给各部门的额度` : '不能低于已分给各部门的额度'} htmlFor="q-pool">
            <Input id="q-pool" type="number" min={1} step={100} value={poolInput} autoFocus onChange={(event) => setPoolInput(event.target.value)} placeholder="例如 2000" />
          </Field>
        )}
        {pool && poolLimited && poolInput && Number(poolInput) * 10_000 < pool.used && (
          <Badge tone="pending">新总额度低于本月已用量，本月内全企业的新对话都会被拒绝</Badge>
        )}
      </Modal>
    </>
  )
}
