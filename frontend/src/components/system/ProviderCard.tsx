import { useState } from 'react'
import { AnimatePresence, motion } from 'framer-motion'
import { useMutation } from '@tanstack/react-query'
import { toast } from 'sonner'
import { CheckCircle2, Cpu, Eye, EyeOff, KeyRound, MinusCircle, PlugZap, Trash2, XCircle, Zap } from 'lucide-react'
import { Button } from '@/components/ui/Button'
import { Checkbox } from '@/components/ui/Checkbox'
import { Field, Input } from '@/components/ui/Field'
import { Badge } from '@/components/ui/Badge'
import { Segmented } from '@/components/ui/Segmented'
import { adminApi } from '@/lib/api'
import { ApiError } from '@/lib/http'
import { spring } from '@/lib/motion'
import type { AgentConfig, ProviderProbe, ProviderTestResult, WireApi } from '@/lib/types'

/** 模型服务表单：页面上 model 为空表示还没有填写，提交时换成后端约定的占位值 offline-default。 */
export interface ProviderForm {
  model: string
  llmBaseUrl: string
  /** 新填写的密钥；空串表示不修改已保存的密钥 */
  apiKey: string
  clearApiKey: boolean
  llmWireApi: WireApi
  embeddingModel: string
  /** 向量是否单独接到另一个服务；false 时和对话用同一个地址、同一个密钥 */
  embeddingSeparate: boolean
  embeddingBaseUrl: string
  /** 新填写的向量密钥；空串表示不修改已保存的 */
  embeddingApiKey: string
  clearEmbeddingApiKey: boolean
}

/** 常见的 OpenAI 兼容对话服务；中转站直接在输入框里填它给的地址即可。 */
const CHAT_PRESETS = [
  { label: 'OpenAI', url: 'https://api.openai.com/v1' },
  { label: 'DeepSeek', url: 'https://api.deepseek.com/v1' },
  { label: '通义千问', url: 'https://dashscope.aliyuncs.com/compatible-mode/v1' },
  { label: '硅基流动', url: 'https://api.siliconflow.cn/v1' },
  { label: '智谱', url: 'https://open.bigmodel.cn/api/paas/v4' },
]

/** 常见的向量服务。本机 Ollama 从容器里访问宿主机要用 host.docker.internal。 */
const EMBEDDING_PRESETS = [
  { label: '阿里云百炼', url: 'https://dashscope.aliyuncs.com/compatible-mode/v1' },
  { label: '硅基流动', url: 'https://api.siliconflow.cn/v1' },
  { label: 'OpenAI', url: 'https://api.openai.com/v1' },
  { label: '本机 Ollama', url: 'http://host.docker.internal:11434/v1' },
]

const WIRE_OPTIONS: { value: WireApi; label: string }[] = [
  { value: 'chat', label: 'Chat Completions' },
  { value: 'responses', label: 'Responses' },
]

const WIRE_LABEL: Record<WireApi, string> = { chat: 'Chat Completions', responses: 'Responses' }

export const MODEL_PLACEHOLDER = 'offline-default'

/**
 * 「模型服务」：企业自己接入的大模型，分对话和向量两部分。
 * 对话：接口地址（可以是中转站）、API 密钥、对话模型、接口协议；地址、密钥、对话模型都填了才调用模型，否则是离线模式。
 * 向量：默认和对话用同一个服务；中转站不提供向量接口时可以单独接阿里云百炼、硅基流动或本机 Ollama（密钥可以不填）。
 * 向量模型留空用内置离线向量。保存后立即生效、不用重启。密钥只写不读：页面只显示掩码，输入框留空表示保留已保存的。
 */
export function ProviderCard({
  form,
  origin,
  editable,
  onChange,
}: {
  form: ProviderForm
  origin: AgentConfig
  editable: boolean
  onChange: (patch: Partial<ProviderForm>) => void
}) {
  const [result, setResult] = useState<ProviderTestResult | null>(null)

  const test = useMutation({
    mutationFn: () =>
      adminApi.testProvider({
        llmBaseUrl: form.llmBaseUrl,
        // 勾了"清除"就按不带密钥测试，和保存后的效果一致
        apiKey: form.clearApiKey ? '' : form.apiKey,
        model: form.model,
        embeddingModel: form.embeddingModel,
        llmWireApi: form.llmWireApi,
        embeddingBaseUrl: form.embeddingSeparate ? form.embeddingBaseUrl : '',
        embeddingApiKey: form.embeddingSeparate && !form.clearEmbeddingApiKey ? form.embeddingApiKey : '',
      }),
    onSuccess: (next) => {
      setResult(next)
      if (next.offline && !next.chat.error) toast.warning('还没有接入模型服务，当前为离线模式')
      else if (next.chat.ok) toast.success(`对话接口连通，用时 ${next.chat.latencyMs} ms`)
      else toast.error('对话接口调用失败，详见下方')
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '测试失败'),
  })

  const embeddingChanged =
    (form.embeddingModel || '') !== (origin.embeddingModel || '') ||
    (form.embeddingSeparate ? form.embeddingBaseUrl : '') !== (origin.embeddingBaseUrl || '')
  const recommended = result?.recommendedWireApi
  const protocols = result?.protocols

  return (
    <section className="card card--pad provider-card">
      <div className="card__head">
        <div className="card__title"><Cpu />模型服务</div>
        <Button size="sm" icon={<PlugZap />} loading={test.isPending} disabled={!editable} onClick={() => test.mutate()}>
          测试连接
        </Button>
      </div>

      {!origin.online && (
        <p className="provider-hint">
          还没有接入大模型，当前是离线模式：回答直接摘录知识库原文。填写你们自己的接口地址、API 密钥和对话模型并保存后，
          就会用你们的模型回答，费用由你们和模型服务商直接结算。
        </p>
      )}

      <h4 className="provider-section">对话</h4>
      <Field label="接口地址" hint="OpenAI 兼容，含 /v1；可填中转站" htmlFor="provider-url">
        <Input
          id="provider-url"
          value={form.llmBaseUrl}
          disabled={!editable}
          onChange={(event) => onChange({ llmBaseUrl: event.target.value })}
          placeholder="例如 https://api.deepseek.com/v1"
          spellCheck={false}
        />
      </Field>
      {editable && <Presets presets={CHAT_PRESETS} value={form.llmBaseUrl} onPick={(url) => onChange({ llmBaseUrl: url })} />}

      <SecretField
        id="provider-key"
        label="API 密钥"
        value={form.apiKey}
        clear={form.clearApiKey}
        editable={editable}
        saved={{ set: origin.apiKeySet, readable: origin.apiKeyReadable, hint: origin.apiKeyHint }}
        clearText="保存后清除，企业回到离线模式"
        onValue={(apiKey) => onChange({ apiKey })}
        onClear={(clearApiKey) => onChange({ clearApiKey, apiKey: '' })}
      />

      <Field label="对话模型" htmlFor="provider-model">
        <Input id="provider-model" value={form.model} disabled={!editable} spellCheck={false}
          onChange={(event) => onChange({ model: event.target.value })} placeholder="例如 deepseek-chat" />
      </Field>
      <Field label="接口协议" hint="Codex 类中转站选 Responses 更快">
        <Segmented<WireApi>
          value={form.llmWireApi}
          options={WIRE_OPTIONS}
          ariaLabel="接口协议"
          onChange={(llmWireApi) => editable && onChange({ llmWireApi })}
        />
      </Field>

      <h4 className="provider-section">向量</h4>
      <Checkbox
        className="provider-same"
        checked={!form.embeddingSeparate}
        disabled={!editable}
        onChange={(same) => onChange({ embeddingSeparate: !same })}
        label="和对话使用同一个服务（用对话的接口地址和密钥调用向量接口；中转站大多不提供，需单独配置）"
      />
      <AnimatePresence initial={false}>
        {form.embeddingSeparate && (
          <motion.div className="provider-embedding" initial={{ opacity: 0, height: 0 }} animate={{ opacity: 1, height: 'auto' }}
            exit={{ opacity: 0, height: 0 }} transition={spring.soft}>
            <Field label="向量接口地址" hint="中转站不提供向量接口时单独填写" htmlFor="provider-embedding-url">
              <Input
                id="provider-embedding-url"
                value={form.embeddingBaseUrl}
                disabled={!editable}
                onChange={(event) => onChange({ embeddingBaseUrl: event.target.value })}
                placeholder="例如 https://dashscope.aliyuncs.com/compatible-mode/v1"
                spellCheck={false}
              />
            </Field>
            {editable && (
              <Presets presets={EMBEDDING_PRESETS} value={form.embeddingBaseUrl}
                onPick={(url) => onChange({ embeddingBaseUrl: url })} />
            )}
            <SecretField
              id="provider-embedding-key"
              label="向量接口密钥"
              value={form.embeddingApiKey}
              clear={form.clearEmbeddingApiKey}
              editable={editable}
              saved={{ set: origin.embeddingApiKeySet, readable: origin.embeddingApiKeyReadable, hint: origin.embeddingApiKeyHint }}
              clearText="保存后清除（不需要密钥的服务，如本机 Ollama）"
              emptyText="未设置（本机 Ollama 等不需要密钥的服务可以留空）"
              onValue={(embeddingApiKey) => onChange({ embeddingApiKey })}
              onClear={(clearEmbeddingApiKey) => onChange({ clearEmbeddingApiKey, embeddingApiKey: '' })}
            />
          </motion.div>
        )}
      </AnimatePresence>
      <Field
        label="向量模型"
        hint={isOllama(form) ? '先在本机 ollama pull 好模型，名称以 ollama list 为准' : '留空使用内置离线向量'}
        htmlFor="provider-embedding"
      >
        <Input id="provider-embedding" value={form.embeddingModel} disabled={!editable} spellCheck={false}
          onChange={(event) => onChange({ embeddingModel: event.target.value })}
          placeholder={isOllama(form) ? '例如 qwen3-embedding:0.6b、nomic-embed-text' : '例如 text-embedding-v4（阿里云百炼）、BAAI/bge-m3（硅基流动）'} />
      </Field>
      <AnimatePresence initial={false}>
        {embeddingChanged && (
          <motion.p className="provider-warn" initial={{ opacity: 0, height: 0 }} animate={{ opacity: 1, height: 'auto' }} exit={{ opacity: 0, height: 0 }}>
            更换向量服务或向量模型后，已有文档要重新切片才能用新模型做语义检索（未切片前仍可按关键词检索）。
          </motion.p>
        )}
      </AnimatePresence>

      <AnimatePresence>
        {result && (
          <motion.div
            className="provider-result"
            initial={{ opacity: 0, y: 8 }}
            animate={{ opacity: 1, y: 0 }}
            exit={{ opacity: 0 }}
            transition={spring.soft}
          >
            <div className="provider-result__target">
              {result.baseUrl || '未填写接口地址'}
              {result.offline && <span>· 离线模式</span>}
            </div>
            {result.keyError && <p className="provider-warn">{result.keyError}</p>}
            {protocols ? (
              (Object.keys(WIRE_LABEL) as WireApi[]).map((wire) => (
                <ProbeRow
                  key={wire}
                  label={`对话 · ${WIRE_LABEL[wire]}`}
                  tag={[wire === result.wireApi ? '当前' : '', wire === recommended ? '更快' : ''].filter(Boolean).join(' · ')}
                  model={result.chatModel}
                  probe={protocols[wire]}
                  detail={protocols[wire].reply ? `回复“${protocols[wire].reply}”` : undefined}
                />
              ))
            ) : (
              <ProbeRow label="对话" model={result.chatModel} probe={result.chat} />
            )}
            {editable && recommended && recommended !== form.llmWireApi && (
              <button type="button" className="provider-link provider-switch" onClick={() => onChange({ llmWireApi: recommended })}>
                <Zap />改用 {WIRE_LABEL[recommended]}（保存后生效）
              </button>
            )}
            <ProbeRow
              label="向量"
              model={result.embeddingModel}
              probe={result.embedding}
              detail={[result.embedding.dim ? `${result.embedding.dim} 维` : '',
                result.embeddingBaseUrl && result.embeddingBaseUrl !== result.baseUrl ? result.embeddingBaseUrl : ''].filter(Boolean).join(' · ') || undefined}
            />
          </motion.div>
        )}
      </AnimatePresence>
    </section>
  )
}

/** 向量单独接到本机 Ollama（默认端口 11434）。 */
function isOllama(form: ProviderForm) {
  return form.embeddingSeparate && /:11434/.test(form.embeddingBaseUrl)
}

function Presets({ presets, value, onPick }: { presets: { label: string; url: string }[]; value: string; onPick: (url: string) => void }) {
  return (
    <div className="provider-presets">
      {presets.map((preset) => (
        <button key={preset.label} type="button" className={value === preset.url ? 'is-active' : undefined} onClick={() => onPick(preset.url)}>
          {preset.label}
        </button>
      ))}
    </div>
  )
}

/** 只写不读的密钥输入：显示已保存的掩码，留空表示保留，可以清除。 */
function SecretField({
  id, label, value, clear, editable, saved, clearText, emptyText = '未设置', onValue, onClear,
}: {
  id: string
  label: string
  value: string
  clear: boolean
  editable: boolean
  saved: { set: boolean; readable: boolean; hint: string }
  clearText: string
  emptyText?: string
  onValue: (value: string) => void
  onClear: (clear: boolean) => void
}) {
  const [reveal, setReveal] = useState(false)
  const status = clear
    ? { tone: 'pending' as const, text: clearText }
    : value
      ? { tone: 'info' as const, text: '保存后替换为新密钥' }
      : saved.set
        ? saved.readable
          ? { tone: 'ready' as const, text: `已保存 ${saved.hint}` }
          : { tone: 'failed' as const, text: '已保存的密钥无法解密，请重新填写' }
        : { tone: 'neutral' as const, text: emptyText }
  return (
    <>
      <Field label={label} htmlFor={id}>
        <div className="provider-key">
          <Input
            id={id}
            type={reveal ? 'text' : 'password'}
            autoComplete="new-password"
            spellCheck={false}
            value={value}
            disabled={!editable || clear}
            onChange={(event) => onValue(event.target.value)}
            placeholder={saved.set ? '已保存，留空不修改' : 'sk-...'}
          />
          <button type="button" className="provider-key__eye" onClick={() => setReveal(!reveal)} aria-label={reveal ? '隐藏' : '显示'}>
            {reveal ? <EyeOff /> : <Eye />}
          </button>
        </div>
      </Field>
      <div className="provider-key__status">
        <Badge tone={status.tone}><KeyRound style={{ width: 11, height: 11 }} />{status.text}</Badge>
        {editable && saved.set && (
          <button type="button" className="provider-link" onClick={() => onClear(!clear)}>
            <Trash2 />{clear ? '撤销清除' : '清除密钥'}
          </button>
        )}
      </div>
    </>
  )
}

function ProbeRow({ label, tag, model, probe, detail }: { label: string; tag?: string; model: string; probe: ProviderProbe; detail?: string }) {
  return (
    <div className={`provider-probe${probe.skipped ? ' is-skip' : probe.ok ? ' is-ok' : ' is-bad'}`}>
      {probe.skipped ? <MinusCircle /> : probe.ok ? <CheckCircle2 /> : <XCircle />}
      <div>
        <strong>
          {label}
          {(probe.model || model) && <code>{probe.model || model}</code>}
          {tag && <em className="provider-probe__tag">{tag}</em>}
        </strong>
        <span>{probe.ok && !probe.skipped ? [detail, probe.latencyMs != null ? `${probe.latencyMs} ms` : ''].filter(Boolean).join(' · ') : probe.error}</span>
      </div>
    </div>
  )
}
