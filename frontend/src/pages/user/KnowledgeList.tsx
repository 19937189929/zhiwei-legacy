import { useEffect, useState } from 'react'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { AnimatePresence, motion } from 'framer-motion'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { toast } from 'sonner'
import { Library, MoreHorizontal, Pencil, Plus, Search, Share2, Trash2 } from 'lucide-react'
import { PageHeader } from '@/components/layout/PageHeader'
import { Button } from '@/components/ui/Button'
import { Modal } from '@/components/ui/Modal'
import { Field, Input, Textarea } from '@/components/ui/Field'
import { EmptyState, Skeleton } from '@/components/ui/Feedback'
import { DropdownMenu, type MenuAction } from '@/components/ui/DropdownMenu'
import { Segmented } from '@/components/ui/Segmented'
import { ShareDialog, VisibilityBadge, VisibilityChoices } from '@/components/knowledge/Sharing'
import { knowledgeApi } from '@/lib/api'
import { ApiError } from '@/lib/http'
import { formatDateTime } from '@/lib/format'
import { itemVariants, listVariants } from '@/lib/motion'
import { useDebounced } from '@/hooks/useUi'
import { useCan } from '@/store/authz'
import type { KbScope, KbVisibility, KnowledgeBase } from '@/lib/types'

const SCOPE_EMPTY: Record<KbScope, { title: string; description: string }> = {
  all: { title: '还没有知识库', description: '' },
  mine: { title: '你还没有创建知识库', description: '' },
  shared: { title: '暂时没有共享给你的知识库', description: '' },
}

export function KnowledgeListPage() {
  const navigate = useNavigate()
  const queryClient = useQueryClient()
  const can = useCan()
  const [params, setParams] = useSearchParams()
  const [scope, setScope] = useState<KbScope>('all')
  const [keyword, setKeyword] = useState('')
  const debounced = useDebounced(keyword)
  const [editing, setEditing] = useState<KnowledgeBase | 'new' | null>(null)
  const [removing, setRemoving] = useState<KnowledgeBase | null>(null)
  const [sharing, setSharing] = useState<KnowledgeBase | null>(null)
  const [form, setForm] = useState<{ name: string; description: string; visibility: KbVisibility }>({
    name: '',
    description: '',
    visibility: 'PRIVATE',
  })

  const canCreate = can('knowledge:base:create')
  const canShare = can('knowledge:base:share')

  useEffect(() => {
    if (params.get('create') === '1') {
      if (canCreate) setEditing('new')
      params.delete('create')
      setParams(params, { replace: true })
    }
  }, [params, setParams, canCreate])

  useEffect(() => {
    if (editing && editing !== 'new') setForm({ name: editing.name, description: editing.description ?? '', visibility: editing.visibility ?? 'PRIVATE' })
    if (editing === 'new') setForm({ name: '', description: '', visibility: 'PRIVATE' })
  }, [editing])

  const listQuery = useQuery({ queryKey: ['knowledge-bases', scope], queryFn: () => knowledgeApi.list(scope) })
  const bases = (listQuery.data ?? []).filter((base) =>
    !debounced.trim() || base.name.includes(debounced.trim()) || (base.description ?? '').includes(debounced.trim()),
  )

  const saveMutation = useMutation({
    mutationFn: () => {
      const payload = { name: form.name.trim(), description: form.description.trim() }
      if (editing === 'new' || !editing) {
        return knowledgeApi.create(canShare ? { ...payload, visibility: form.visibility } : payload)
      }
      return knowledgeApi.update(editing.id, payload)
    },
    onSuccess: (base) => {
      toast.success(editing === 'new' ? '知识库已创建' : '知识库已更新')
      queryClient.invalidateQueries({ queryKey: ['knowledge-bases'] })
      const created = editing === 'new'
      setEditing(null)
      if (created) navigate(`/app/knowledge/${base.id}`)
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '保存失败'),
  })

  const removeMutation = useMutation({
    mutationFn: (id: string) => knowledgeApi.remove(id),
    onSuccess: () => {
      toast.success('知识库已删除')
      setRemoving(null)
      queryClient.invalidateQueries({ queryKey: ['knowledge-bases'] })
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '删除失败'),
  })

  /** 写操作需要同时满足：拥有按钮权限码 + 后端判定对该库可写（editable）。 */
  const actionsOf = (base: KnowledgeBase): MenuAction[] => {
    const editable = base.editable !== false
    if (!editable) return []
    const actions: MenuAction[] = []
    if (can('knowledge:base:edit')) actions.push({ label: '编辑信息', icon: <Pencil />, onSelect: () => setEditing(base) })
    if (canShare) actions.push({ label: '共享设置', icon: <Share2 />, onSelect: () => setSharing(base) })
    if (can('knowledge:base:delete')) {
      actions.push({ label: '删除知识库', icon: <Trash2 />, danger: true, separatorBefore: actions.length > 0, onSelect: () => setRemoving(base) })
    }
    return actions
  }

  const empty = SCOPE_EMPTY[scope]

  return (
    <>
      <PageHeader
        eyebrow="知识库"
        icon={<Library />}
        title="知识库"
        actions={
          <>
            <div className="search-field">
              <Input icon={<Search />} value={keyword} onChange={(event) => setKeyword(event.target.value)} placeholder="搜索知识库" />
            </div>
            {canCreate && <Button variant="primary" icon={<Plus />} onClick={() => setEditing('new')}>新建知识库</Button>}
          </>
        }
      />

      <div className="kb-tabs">
        <Segmented<KbScope>
          value={scope}
          onChange={setScope}
          ariaLabel="知识库范围"
          options={[
            { value: 'all', label: '全部' },
            { value: 'mine', label: '我的' },
            { value: 'shared', label: '共享给我' },
          ]}
        />
        {!listQuery.isLoading && <span className="faint" style={{ fontSize: 12.5 }}>共 {bases.length} 个</span>}
      </div>

      {listQuery.isLoading ? (
        <div className="kb-grid">
          {[0, 1, 2].map((index) => (
            <div key={index} className="card kb-card">
              <Skeleton width={58} height={52} radius={12} />
              <div style={{ height: 18 }} />
              <Skeleton width="60%" height={16} />
              <div style={{ height: 10 }} />
              <Skeleton width="85%" height={12} />
            </div>
          ))}
        </div>
      ) : bases.length === 0 && !keyword ? (
        <div className="card">
          <EmptyState
            title={empty.title}
            description={empty.description}
            action={canCreate && scope !== 'shared'
              ? <Button variant="primary" icon={<Plus />} onClick={() => setEditing('new')}>新建知识库</Button>
              : undefined}
          />
        </div>
      ) : (
        <motion.div key={scope} className="kb-grid" variants={listVariants} initial="initial" animate="enter">
          <AnimatePresence mode="popLayout">
            {bases.map((base) => {
              const actions = actionsOf(base)
              const shared = base.mine === false
              return (
                <motion.article
                  key={base.id}
                  layout
                  variants={itemVariants}
                  exit="exit"
                  className="card card--hover kb-card"
                  whileHover={{ y: -4 }}
                  onClick={() => navigate(`/app/knowledge/${base.id}`)}
                >
                  <div className="kb-card__stack" aria-hidden="true">
                    <span className="kb-card__sheet" />
                    <span className="kb-card__sheet" />
                    <span className="kb-card__sheet" />
                  </div>
                  {actions.length > 0 && (
                    <div className="kb-card__menu" onClick={(event) => event.stopPropagation()}>
                      <DropdownMenu
                        trigger={<Button variant="ghost" size="sm" iconOnly icon={<MoreHorizontal />}>更多操作</Button>}
                        actions={actions}
                      />
                    </div>
                  )}
                  <h3>{base.name}</h3>
                  <div className="kb-card__tags">
                    <VisibilityBadge value={base.visibility} />
                    {shared && <span className="badge badge--info">共享</span>}
                    {base.editable === false && <span className="badge badge--neutral">只读</span>}
                  </div>
                  <p>{base.description || (shared ? '暂无描述。' : '还没有描述，点右上角补充用途。')}</p>
                  {shared && (base.ownerName || base.deptName) && (
                    <div className="kb-card__owner">
                      来自 {[base.ownerName, base.deptName].filter(Boolean).join(' · ')}
                    </div>
                  )}
                  <div className="kb-card__foot">
                    <span className="kb-card__count">
                      <strong>{base.documentCount}</strong> 份文档
                    </span>
                    <span>{formatDateTime(base.updatedAt)}</span>
                  </div>
                </motion.article>
              )
            })}
            {canCreate && scope !== 'shared' && (
              <motion.button
                key="new"
                layout
                variants={itemVariants}
                className="card kb-card kb-card--new"
                onClick={() => setEditing('new')}
              >
                <span className="plus"><Plus /></span>
                <strong>新建知识库</strong>
              </motion.button>
            )}
          </AnimatePresence>
        </motion.div>
      )}

      <Modal
        open={!!editing}
        onOpenChange={(open) => !open && setEditing(null)}
        title={editing === 'new' ? '新建知识库' : '编辑知识库'}
        icon={<Library />}
        footer={
          <>
            <Button variant="ghost" onClick={() => setEditing(null)}>取消</Button>
            <Button
              variant="primary"
              loading={saveMutation.isPending}
              disabled={!form.name.trim()}
              onClick={() => saveMutation.mutate()}
            >
              {editing === 'new' ? '创建并进入' : '保存'}
            </Button>
          </>
        }
      >
        <Field label="名称" htmlFor="kb-name">
          <Input
            id="kb-name"
            value={form.name}
            maxLength={60}
            autoFocus
            onChange={(event) => setForm({ ...form, name: event.target.value })}
            placeholder="例如：差旅制度、产品手册"
          />
        </Field>
        <Field label="描述" hint="可选" htmlFor="kb-desc">
          <Textarea
            id="kb-desc"
            value={form.description}
            maxLength={500}
            onChange={(event) => setForm({ ...form, description: event.target.value })}
            placeholder="这组文档解决什么问题？谁会用到？"
          />
        </Field>
        {editing === 'new' && canShare && (
          <Field label="可见范围" hint="之后也可以在“共享设置”中修改">
            <VisibilityChoices value={form.visibility} onChange={(visibility) => setForm({ ...form, visibility })} />
          </Field>
        )}
      </Modal>

      <ShareDialog base={sharing} onClose={() => setSharing(null)} />

      <Modal
        open={!!removing}
        onOpenChange={(open) => !open && setRemoving(null)}
        title="删除知识库"
        description={removing && removing.documentCount > 0
          ? `“${removing.name}”中还有 ${removing.documentCount} 份文档，请先删除文档。`
          : `确定删除“${removing?.name}”吗？此操作不可恢复。`}
        icon={<Trash2 />}
        tone="danger"
        footer={
          <>
            <Button variant="ghost" onClick={() => setRemoving(null)}>取消</Button>
            <Button
              variant="danger"
              loading={removeMutation.isPending}
              disabled={!!removing && removing.documentCount > 0}
              onClick={() => removing && removeMutation.mutate(removing.id)}
            >
              删除
            </Button>
          </>
        }
      />
    </>
  )
}
