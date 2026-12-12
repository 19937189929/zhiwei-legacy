import { useEffect, useState } from 'react'
import { useMutation, useQueryClient } from '@tanstack/react-query'
import { toast } from 'sonner'
import clsx from 'clsx'
import { Check, Globe, Lock, Share2, UsersRound } from 'lucide-react'
import { Button } from '@/components/ui/Button'
import { Modal } from '@/components/ui/Modal'
import { knowledgeApi } from '@/lib/api'
import { ApiError } from '@/lib/http'
import { VISIBILITY_OPTIONS, visibilityLabel } from '@/lib/menus'
import type { KbVisibility, KnowledgeBase } from '@/lib/types'

const ICONS: Record<KbVisibility, typeof Lock> = {
  PRIVATE: Lock,
  DEPT: UsersRound,
  TENANT: Globe,
}

const TONES: Record<KbVisibility, string> = {
  PRIVATE: 'neutral',
  DEPT: 'ready',
  TENANT: 'pending',
}

export function VisibilityBadge({ value }: { value?: KbVisibility }) {
  const visibility = value ?? 'PRIVATE'
  const Icon = ICONS[visibility]
  return (
    <span className={`badge badge--${TONES[visibility]}`}>
      <Icon style={{ width: 12, height: 12 }} />
      {visibilityLabel(visibility)}
    </span>
  )
}

/** 三选一的可见范围卡片。 */
export function VisibilityChoices({ value, onChange }: { value: KbVisibility; onChange: (value: KbVisibility) => void }) {
  return (
    <div className="choice-list" role="radiogroup" aria-label="可见范围">
      {VISIBILITY_OPTIONS.map((option) => {
        const Icon = ICONS[option.value]
        const active = option.value === value
        return (
          <button
            key={option.value}
            type="button"
            role="radio"
            aria-checked={active}
            className={clsx('choice', active && 'is-active')}
            onClick={() => onChange(option.value)}
          >
            <span className="choice__icon"><Icon /></span>
            <span className="choice__text">
              <strong>{option.label}</strong>
              <span>{option.hint}</span>
            </span>
            <span className="choice__check">{active && <Check />}</span>
          </button>
        )
      })}
    </div>
  )
}

/** 共享设置对话框：PUT /api/knowledge/bases/{id}/visibility。 */
export function ShareDialog({ base, onClose }: { base: KnowledgeBase | null; onClose: () => void }) {
  const queryClient = useQueryClient()
  const [value, setValue] = useState<KbVisibility>('PRIVATE')

  useEffect(() => {
    if (base) setValue(base.visibility ?? 'PRIVATE')
  }, [base])

  const save = useMutation({
    mutationFn: () => knowledgeApi.setVisibility(base!.id, value),
    onSuccess: () => {
      toast.success(`已设为“${visibilityLabel(value)}”`)
      queryClient.invalidateQueries({ queryKey: ['knowledge-bases'] })
      queryClient.invalidateQueries({ queryKey: ['knowledge-base', base?.id] })
      onClose()
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '保存失败'),
  })

  return (
    <Modal
      open={!!base}
      onOpenChange={(open) => !open && onClose()}
      title="共享设置"
      description={base ? `“${base.name}”${base.deptName ? ` · 归属 ${base.deptName}` : ''}。共享后其他人只能阅读、检索与绑定对话，不能修改。` : ''}
      icon={<Share2 />}
      footer={
        <>
          <Button variant="ghost" onClick={onClose}>取消</Button>
          <Button variant="primary" loading={save.isPending} disabled={value === (base?.visibility ?? 'PRIVATE')} onClick={() => save.mutate()}>
            保存
          </Button>
        </>
      }
    >
      <VisibilityChoices value={value} onChange={setValue} />
    </Modal>
  )
}
