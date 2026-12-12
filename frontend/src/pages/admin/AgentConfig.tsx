import { useEffect, useMemo, useState } from 'react'
import { AnimatePresence, motion } from 'framer-motion'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { toast } from 'sonner'
import { Bell, BarChart3, Bot, Check, CircleDot, FileSearch, FileWarning, Gauge, History, Library, MessagesSquare, RotateCcw, Save, ShieldCheck, SlidersHorizontal, Wrench } from 'lucide-react'
import { PageHeader } from '@/components/layout/PageHeader'
import { Button } from '@/components/ui/Button'
import { Textarea } from '@/components/ui/Field'
import { MODEL_PLACEHOLDER, ProviderCard, type ProviderForm } from '@/components/system/ProviderCard'
import { Slider, Switch } from '@/components/ui/Controls'
import { Badge } from '@/components/ui/Badge'
import { SkeletonRows } from '@/components/ui/Feedback'
import { adminApi } from '@/lib/api'
import { ApiError } from '@/lib/http'
import { formatDateTime } from '@/lib/format'
import { spring } from '@/lib/motion'
import type { AgentConfig } from '@/lib/types'
import { usePermission } from '@/store/authz'

// 与 Python 工具注册表（ai-service/app/services/tools.py）一一对应：
// knowledge_search 走本地向量检索，其余 8 个由 Agent 自主决定调用哪个 Java 内部接口获取实时数据
const TOOLS = [
  { id: 'knowledge_search', label: '知识检索', desc: '首轮检索不足时，用新关键词再次检索知识库', icon: FileSearch },
  { id: 'document_lookup', label: '文档查找', desc: '按关键词查找当前用户可见的文档', icon: Wrench },
  { id: 'workspace_usage', label: '用量查询', desc: '回答“我这周用了多少 token”', icon: BarChart3 },
  { id: 'quota_status', label: '额度查询', desc: '回答“我的额度 / 存储空间还剩多少”', icon: Gauge },
  { id: 'list_knowledge_bases', label: '知识库概况', desc: '回答“我有哪些知识库、哪个还没解析好”', icon: Library },
  { id: 'document_status', label: '文档状态', desc: '回答“哪些文档解析失败了、原因是什么”', icon: FileWarning },
  { id: 'recent_conversations', label: '最近会话', desc: '回答“我最近问过什么”', icon: MessagesSquare },
  { id: 'unread_notifications', label: '未读通知', desc: '回答“我有什么新消息”', icon: Bell },
  { id: 'login_history', label: '登录记录', desc: '回答“最近有没有异常登录”', icon: ShieldCheck },
]

type Form = Pick<AgentConfig, 'systemPrompt' | 'temperature' | 'topP' | 'maxSteps' | 'topK' | 'enabledTools'> & ProviderForm

/** 页面上对话模型留空表示还没有填写（离线模式）；后端用占位值 offline-default 表示同一件事。 */
const modelOf = (config: AgentConfig) => (config.model === MODEL_PLACEHOLDER ? '' : config.model)

export function AdminAgentPage() {
  const queryClient = useQueryClient()
  const configQuery = useQuery({ queryKey: ['admin', 'agent-config'], queryFn: adminApi.agentConfig })
  const historyQuery = useQuery({ queryKey: ['admin', 'agent-history'], queryFn: adminApi.agentHistory })
  const [form, setForm] = useState<Form | null>(null)
  const canPublish = usePermission('console:agent:edit')

  useEffect(() => {
    if (configQuery.data && !form) {
      const data = configQuery.data
      setForm({
        systemPrompt: data.systemPrompt,
        model: modelOf(data),
        temperature: Number(data.temperature),
        topP: Number(data.topP),
        maxSteps: data.maxSteps,
        topK: data.topK,
        enabledTools: data.enabledTools,
        llmBaseUrl: data.llmBaseUrl ?? '',
        apiKey: '',
        clearApiKey: false,
        embeddingModel: data.embeddingModel ?? '',
        llmWireApi: data.llmWireApi ?? 'chat',
        embeddingSeparate: !!data.embeddingBaseUrl,
        embeddingBaseUrl: data.embeddingBaseUrl ?? '',
        embeddingApiKey: '',
        clearEmbeddingApiKey: false,
      })
    }
  }, [configQuery.data, form])

  const dirty = useMemo(() => {
    if (!form || !configQuery.data) return false
    const origin = configQuery.data
    return (
      form.systemPrompt !== origin.systemPrompt ||
      form.model.trim() !== modelOf(origin) ||
      form.llmBaseUrl.trim() !== (origin.llmBaseUrl ?? '') ||
      form.embeddingModel.trim() !== (origin.embeddingModel ?? '') ||
      form.apiKey.trim() !== '' ||
      form.clearApiKey ||
      form.llmWireApi !== (origin.llmWireApi ?? 'chat') ||
      (form.embeddingSeparate ? form.embeddingBaseUrl.trim() : '') !== (origin.embeddingBaseUrl ?? '') ||
      form.embeddingApiKey.trim() !== '' ||
      form.clearEmbeddingApiKey ||
      form.temperature !== Number(origin.temperature) ||
      form.topP !== Number(origin.topP) ||
      form.maxSteps !== origin.maxSteps ||
      form.topK !== origin.topK ||
      [...form.enabledTools].sort().join() !== [...origin.enabledTools].sort().join()
    )
  }, [form, configQuery.data])

  const save = useMutation({
    mutationFn: () =>
      adminApi.saveAgentConfig({
        ...form!,
        model: form!.model.trim() || MODEL_PLACEHOLDER,
        llmBaseUrl: form!.llmBaseUrl.trim(),
        apiKey: form!.apiKey.trim(),
        embeddingModel: form!.embeddingModel.trim(),
        // 取消"单独的向量服务"就回到和对话共用：地址清空，单独保存的向量密钥一并清除
        embeddingBaseUrl: form!.embeddingSeparate ? form!.embeddingBaseUrl.trim() : '',
        embeddingApiKey: form!.embeddingSeparate ? form!.embeddingApiKey.trim() : '',
        clearEmbeddingApiKey: form!.embeddingSeparate ? form!.clearEmbeddingApiKey : true,
      }),
    onSuccess: (next) => {
      const mode = next.online ? '已接入模型服务' : '当前为离线模式'
      if (!next.totalInstances || next.notifiedInstances === next.totalInstances) toast.success(`已保存为版本 ${next.version}，立即生效（${mode}）`)
      else toast.warning(`已保存为版本 ${next.version}（${mode}），${next.notifiedInstances}/${next.totalInstances} 个 AI 实例已刷新，其余 30 秒内生效`)
      setForm(null)
      queryClient.invalidateQueries({ queryKey: ['admin', 'agent-config'] })
      queryClient.invalidateQueries({ queryKey: ['admin', 'agent-history'] })
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '保存失败'),
  })

  const set = <K extends keyof Form>(key: K, value: Form[K]) => setForm((current) => (current ? { ...current, [key]: value } : current))

  const config = configQuery.data

  return (
    <>
      <PageHeader
        eyebrow="Agent 配置"
        icon={<Bot />}
        title="Agent 配置"
        actions={
          <>
            {config && (
              <Badge tone={config.online ? 'ready' : 'neutral'}>
                <span className="badge__dot" />
                {config.version === 0 ? '默认配置' : `版本 ${config.version}`} · {config.online ? '已接入模型' : '离线模式'}
              </Badge>
            )}
            {canPublish ? (
              <>
                <Button
                  variant="ghost"
                  icon={<RotateCcw />}
                  disabled={!dirty}
                  onClick={() => setForm(null)}
                >
                  撤销修改
                </Button>
                <Button variant="primary" icon={<Save />} disabled={!dirty} loading={save.isPending} onClick={() => save.mutate()}>
                  保存
                </Button>
              </>
            ) : (
              <Badge tone="neutral">只读 · 无发布权限</Badge>
            )}
          </>
        }
      />

      {!form ? (
        <div className="card card--pad"><SkeletonRows rows={5} /></div>
      ) : (
        <div className="config-grid">
          <div className="stack">
            <motion.section className="card card--pad" initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={spring.soft}>
              <div className="card__head">
                <div className="card__title"><CircleDot />系统提示词</div>
                <span className="card__sub num">{form.systemPrompt.length} / 8000</span>
              </div>
              <Textarea className="prompt-editor" value={form.systemPrompt} maxLength={8000} onChange={(event) => set('systemPrompt', event.target.value)} />
            </motion.section>

            <motion.section className="card card--pad" initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.06 }}>
              <div className="card__head">
                <div className="card__title"><Wrench />工具</div>
                <span className="card__sub">已启用 {form.enabledTools.length} / {TOOLS.length}</span>
              </div>
              {TOOLS.map((tool) => {
                const on = form.enabledTools.includes(tool.id)
                return (
                  <div key={tool.id} className="tool-row">
                    <motion.span className="tool-row__icon" animate={{ scale: on ? 1 : 0.92, opacity: on ? 1 : 0.5 }} transition={spring.pop}>
                      <tool.icon />
                    </motion.span>
                    <div className="tool-row__text">
                      <strong>{tool.label} <code className="mono-cell" style={{ marginLeft: 6 }}>{tool.id}</code></strong>
                      <span>{tool.desc}</span>
                    </div>
                    <Switch
                      checked={on}
                      label={tool.label}
                      onChange={(checked) =>
                        set('enabledTools', checked ? [...form.enabledTools, tool.id] : form.enabledTools.filter((id) => id !== tool.id))
                      }
                    />
                  </div>
                )
              })}
            </motion.section>

            <motion.section className="card card--pad" initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.1 }}>
              <div className="card__head"><div className="card__title"><SlidersHorizontal />生成参数</div></div>
              {[
                { key: 'temperature' as const, label: 'Temperature', hint: '越高越发散', min: 0, max: 2, step: 0.1, fmt: (v: number) => v.toFixed(1) },
                { key: 'topP' as const, label: 'Top P', hint: '核采样范围', min: 0, max: 1, step: 0.05, fmt: (v: number) => v.toFixed(2) },
                { key: 'topK' as const, label: '检索片段数', hint: '每次召回的上下文数量', min: 1, max: 20, step: 1, fmt: (v: number) => String(v) },
                { key: 'maxSteps' as const, label: '最大工具步数', hint: '限制 Agent 循环次数', min: 1, max: 10, step: 1, fmt: (v: number) => String(v) },
              ].map((param) => (
                <div key={param.key} className="param-row">
                  <div className="param-row__head">
                    <div>
                      <strong>{param.label}</strong>
                      <div className="faint" style={{ fontSize: 12 }}>{param.hint}</div>
                    </div>
                    <AnimatePresence mode="popLayout">
                      <motion.span
                        key={form[param.key]}
                        className="param-row__value num"
                        initial={{ opacity: 0, y: -6 }}
                        animate={{ opacity: 1, y: 0 }}
                        exit={{ opacity: 0, y: 6 }}
                        transition={{ duration: 0.14 }}
                      >
                        {param.fmt(form[param.key] as number)}
                      </motion.span>
                    </AnimatePresence>
                  </div>
                  <Slider value={form[param.key] as number} min={param.min} max={param.max} step={param.step} label={param.label} onChange={(value) => set(param.key, value)} />
                </div>
              ))}
            </motion.section>
          </div>

          <div className="stack">
            {config && (
              <ProviderCard
                form={form}
                origin={config}
                editable={canPublish}
                onChange={(patch) => setForm((current) => (current ? { ...current, ...patch } : current))}
              />
            )}

            <motion.section className="card card--pad" initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.16 }}>
              <div className="card__head">
                <div className="card__title"><History />版本记录</div>
                <span className="card__sub">最近 10 次</span>
              </div>
              {historyQuery.isLoading ? <SkeletonRows rows={3} /> : (
                <div className="timeline">
                  {historyQuery.data?.map((item, index) => (
                    <motion.div
                      key={`${item.version}-${item.createdAt}`}
                      className={`timeline__item${index === 0 ? ' is-current' : ''}`}
                      initial={{ opacity: 0, x: -6 }}
                      animate={{ opacity: 1, x: 0 }}
                      transition={{ ...spring.soft, delay: index * 0.04 }}
                    >
                      <div className="timeline__head">
                        <span>版本 {item.version}</span>
                        {index === 0 && <Badge tone="ready"><Check style={{ width: 11, height: 11 }} />当前</Badge>}
                      </div>
                      <div className="timeline__meta">
                        {item.model === MODEL_PLACEHOLDER ? '未接入（离线）' : item.model}
                        {item.llmBaseUrl ? ` · ${hostOf(item.llmBaseUrl)}` : ''}
                        {item.llmWireApi === 'responses' ? ' · Responses' : ''}
                        {item.embeddingModel ? ` · 向量 ${item.embeddingModel}${item.embeddingBaseUrl ? `（${hostOf(item.embeddingBaseUrl)}）` : ''}` : ''}
                        {' '}· temp {Number(item.temperature).toFixed(1)} · topK {item.topK} · {formatDateTime(item.createdAt)}
                      </div>
                    </motion.div>
                  ))}
                </div>
              )}
            </motion.section>
          </div>
        </div>
      )}
    </>
  )
}

/** 历史版本里只显示接口地址的主机名，完整地址在当前配置里看。 */
function hostOf(url: string): string {
  try {
    return new URL(url).host
  } catch {
    return url
  }
}
