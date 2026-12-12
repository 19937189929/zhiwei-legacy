import { useState } from 'react'
import { motion } from 'framer-motion'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { toast } from 'sonner'
import { Copy, KeyRound, Plug, Plus, Trash2 } from 'lucide-react'
import { Button } from '@/components/ui/Button'
import { Field, Input } from '@/components/ui/Field'
import { Modal } from '@/components/ui/Modal'
import { EmptyState } from '@/components/ui/Feedback'
import { userApi } from '@/lib/api'
import { ApiError } from '@/lib/http'
import { formatDateTime } from '@/lib/format'
import { spring } from '@/lib/motion'

/**
 * 个人访问令牌：给 Claude Desktop、Cursor 等 MCP 客户端用，让外部 AI 助手以自己的身份和权限检索知识库。
 * 令牌原文只在创建后的弹窗里出现一次；列表只显示前缀。
 */
export function ApiTokensCard() {
  const queryClient = useQueryClient()
  const tokens = useQuery({ queryKey: ['api-tokens'], queryFn: userApi.tokens })
  const [creating, setCreating] = useState(false)
  const [form, setForm] = useState({ name: '', days: '90' })
  const [created, setCreated] = useState<string | null>(null)

  const createMutation = useMutation({
    mutationFn: () => userApi.createToken(form.name.trim(), form.days ? Number(form.days) : undefined),
    onSuccess: (result) => {
      setCreating(false)
      setForm({ name: '', days: '90' })
      setCreated(result.token)
      queryClient.invalidateQueries({ queryKey: ['api-tokens'] })
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '生成失败'),
  })

  const revokeMutation = useMutation({
    mutationFn: (id: string) => userApi.revokeToken(id),
    onSuccess: () => {
      toast.success('令牌已删除，使用它的客户端会立即失去访问权限')
      queryClient.invalidateQueries({ queryKey: ['api-tokens'] })
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '删除失败'),
  })

  const endpoint = `${window.location.origin}/mcp`
  const config = created
    ? JSON.stringify({ mcpServers: { zhiwei: { type: 'http', url: endpoint, headers: { Authorization: `Bearer ${created}` } } } }, null, 2)
    : ''

  const copy = async (text: string, label: string) => {
    try {
      await navigator.clipboard.writeText(text)
      toast.success(`${label}已复制`)
    } catch {
      toast.error('复制失败，请手动选中复制')
    }
  }

  return (
    <motion.section className="card card--pad" initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.09 }}>
      <div className="card__head">
        <div className="card__title"><Plug />访问令牌（MCP）</div>
        <Button size="sm" icon={<Plus />} onClick={() => setCreating(true)}>生成令牌</Button>
      </div>
      <p className="token-hint">
        接入地址 <code>{endpoint}</code>
      </p>

      {tokens.data && tokens.data.length === 0 && (
        <EmptyState title="还没有访问令牌" />
      )}
      {!!tokens.data?.length && (
        <ul className="token-list">
          {tokens.data.map((token) => (
            <li key={token.id}>
              <KeyRound />
              <div className="token-list__main">
                <strong>{token.name}</strong>
                <span className="mono-cell">{token.tokenPrefix}…</span>
              </div>
              <div className="token-list__meta">
                <span>{token.lastUsedAt ? `最近使用 ${formatDateTime(token.lastUsedAt)}` : '从未使用'}</span>
                <span>{token.expiresAt ? `${formatDateTime(token.expiresAt)} 过期` : '永不过期'}</span>
              </div>
              <Button variant="ghost" size="sm" iconOnly icon={<Trash2 />} aria-label="删除令牌"
                loading={revokeMutation.isPending && revokeMutation.variables === token.id}
                onClick={() => revokeMutation.mutate(token.id)} />
            </li>
          ))}
        </ul>
      )}

      <Modal open={creating} onOpenChange={setCreating} title="生成访问令牌" icon={<KeyRound />}
        footer={<>
          <Button variant="ghost" onClick={() => setCreating(false)}>取消</Button>
          <Button variant="primary" loading={createMutation.isPending} disabled={!form.name.trim()} onClick={() => createMutation.mutate()}>生成</Button>
        </>}>
        <Field label="名称" htmlFor="t-name">
          <Input id="t-name" value={form.name} maxLength={32} placeholder="例如：Cursor 笔记本" onChange={(event) => setForm({ ...form, name: event.target.value })} />
        </Field>
        <Field label="有效期（天）" hint="1~365，留空表示永不过期" htmlFor="t-days">
          <Input id="t-days" type="number" min={1} max={365} value={form.days} onChange={(event) => setForm({ ...form, days: event.target.value })} />
        </Field>
      </Modal>

      <Modal open={!!created} onOpenChange={(open) => !open && setCreated(null)} title="令牌已生成" icon={<KeyRound />} wide
        description="令牌只显示这一次，关闭后无法再查看，请立即复制保存。"
        footer={<Button variant="primary" onClick={() => setCreated(null)}>我已保存</Button>}>
        <div className="token-reveal">
          <code className="mono-input">{created}</code>
          <Button size="sm" icon={<Copy />} onClick={() => copy(created ?? '', '令牌')}>复制</Button>
        </div>
        <p className="token-hint">把下面的配置加到 MCP 客户端（如 Claude Desktop 的 <code>claude_desktop_config.json</code>、Cursor 的 <code>.cursor/mcp.json</code>）：</p>
        <pre className="token-config">{config}</pre>
        <Button size="sm" icon={<Copy />} onClick={() => copy(config, '配置')}>复制配置</Button>
      </Modal>
    </motion.section>
  )
}
