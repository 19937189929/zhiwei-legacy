import { useEffect, useState, type FormEvent } from 'react'
import { useNavigate } from 'react-router-dom'
import { AnimatePresence, motion } from 'framer-motion'
import { AlertCircle, ArrowRight, AtSign, Building2, KeyRound, Shield, Sparkles, UserRound } from 'lucide-react'
import { BrandWordmark } from '@/components/brand/BrandMark'
import { Button } from '@/components/ui/Button'
import { Field, Input } from '@/components/ui/Field'
import { Segmented } from '@/components/ui/Segmented'
import { authApi } from '@/lib/api'
import { ApiError, TENANT_DISABLED } from '@/lib/http'
import { readTenantCode, writeTenantCode } from '@/lib/session'
import { spring } from '@/lib/motion'
import { useAuthStore } from '@/store/auth'

type Mode = 'login' | 'register'

// 演示数据由 scripts/seed_demo.py 生成（云帆智造）；没有执行演示数据脚本时，只有平台超管可以登录
const DEMO_ACCOUNTS = [
  { tenant: 'zhiwei', username: 'admin', password: 'Admin@123456', label: '平台超管', icon: Shield },
  { tenant: 'yunfan', username: 'zhou_my', password: 'Demo@123456', label: '企业管理员', icon: Building2 },
  { tenant: 'yunfan', username: 'lin_xf', password: 'Demo@123456', label: '研发中心负责人', icon: UserRound },
  { tenant: 'yunfan', username: 'chen_j', password: 'Demo@123456', label: '知识管理员', icon: UserRound },
  { tenant: 'yunfan', username: 'li_na', password: 'Demo@123456', label: '前端工程师', icon: UserRound },
  { tenant: 'yunfan', username: 'zhu_ting', password: 'Demo@123456', label: '销售经理', icon: UserRound },
]

function describeError(err: unknown): string {
  if (!(err instanceof ApiError)) return '请求失败，请稍后再试'
  if (err.code === TENANT_DISABLED) return '所在企业已停用或服务已到期，请联系企业管理员续费或启用。'
  return err.message
}

/**
 * 登录 / 注册合并为一个页面：左侧是品牌场景，右侧表单通过分段控件切换。
 * 场景动画只在首屏播放一次——三张文档飘入，镜片落下，答案卡片浮现。
 */
export function AuthPage({ initialMode = 'login' }: { initialMode?: Mode }) {
  const navigate = useNavigate()
  const { user, setSession } = useAuthStore()
  const [mode, setMode] = useState<Mode>(initialMode)
  const [form, setForm] = useState({ tenantCode: readTenantCode(), username: '', password: '', nickname: '', confirm: '' })
  const [error, setError] = useState('')
  const [loading, setLoading] = useState(false)

  useEffect(() => {
    // 落点由 "/" 根据菜单决定（工作台优先，其次控制台）
    if (user) navigate('/', { replace: true })
  }, [user, navigate])

  useEffect(() => {
    setError('')
    navigate(mode === 'login' ? '/login' : '/register', { replace: true })
  }, [mode, navigate])

  const update = (key: keyof typeof form, value: string) => setForm((current) => ({ ...current, [key]: value }))

  const submit = async (event: FormEvent) => {
    event.preventDefault()
    setError('')
    const username = form.username.trim()
    const tenantCode = form.tenantCode.trim().toLowerCase()
    if (!tenantCode) {
      setError('请填写企业编码')
      return
    }
    if (!username || !form.password) {
      setError('请填写用户名和密码')
      return
    }
    if (mode === 'register') {
      if (!/^[a-zA-Z0-9_]{4,32}$/.test(username)) {
        setError('用户名需为 4-32 位字母、数字或下划线')
        return
      }
      if (form.password.length < 8) {
        setError('密码至少 8 位')
        return
      }
      if (form.password !== form.confirm) {
        setError('两次输入的密码不一致')
        return
      }
    }
    setLoading(true)
    try {
      const session = mode === 'login'
        ? await authApi.login(tenantCode, username, form.password)
        : await authApi.register({ tenantCode, username, password: form.password, nickname: form.nickname.trim() || undefined })
      writeTenantCode(tenantCode)
      setSession(session)
      navigate('/', { replace: true })
    } catch (err) {
      setError(describeError(err))
    } finally {
      setLoading(false)
    }
  }

  const fillDemo = (tenantCode: string, username: string, password: string) => {
    setMode('login')
    setForm((current) => ({ ...current, tenantCode, username, password }))
  }

  return (
    <main className="auth">
      <AuthStage />

      <section className="auth-panel">
        <motion.div
          className="auth-panel__inner"
          initial={{ opacity: 0, x: 24 }}
          animate={{ opacity: 1, x: 0 }}
          transition={{ ...spring.soft, delay: 0.15 }}
        >
          <div className="auth-panel__head">
            <h2>{mode === 'login' ? '欢迎回来' : '创建你的账号'}</h2>
            <p>{mode === 'login' ? '登录后继续你的知识库与对话。' : '注册后自动登录，每月赠送 20 万 tokens 额度。'}</p>
          </div>

          <div className="auth-tabs">
            <Segmented<Mode>
              value={mode}
              onChange={setMode}
              ariaLabel="登录或注册"
              options={[
                { value: 'login', label: '登录' },
                { value: 'register', label: '注册' },
              ]}
            />
          </div>

          <form onSubmit={submit} noValidate>
            <AnimatePresence>
              {error && (
                <motion.div
                  className="auth-error"
                  role="alert"
                  initial={{ opacity: 0, height: 0, marginBottom: 0 }}
                  animate={{ opacity: 1, height: 'auto', marginBottom: 16 }}
                  exit={{ opacity: 0, height: 0, marginBottom: 0 }}
                  transition={spring.soft}
                >
                  <AlertCircle />
                  {error}
                </motion.div>
              )}
            </AnimatePresence>

            <Field label="企业编码" hint={mode === 'register' ? '仅开放注册的企业可用' : '默认 zhiwei'} htmlFor="auth-tenant">
              <Input
                id="auth-tenant"
                icon={<Building2 />}
                value={form.tenantCode}
                onChange={(event) => update('tenantCode', event.target.value)}
                autoComplete="organization"
                placeholder="例如 zhiwei、yunfan"
              />
            </Field>

            <div style={{ height: 18 }} />
            <Field label="用户名" htmlFor="auth-username">
              <Input
                id="auth-username"
                icon={<AtSign />}
                value={form.username}
                onChange={(event) => update('username', event.target.value)}
                autoComplete="username"
                placeholder={mode === 'login' ? '输入用户名' : '4-32 位字母、数字或下划线'}
              />
            </Field>

            <AnimatePresence initial={false}>
              {mode === 'register' && (
                <motion.div
                  key="nickname"
                  initial={{ opacity: 0, height: 0 }}
                  animate={{ opacity: 1, height: 'auto' }}
                  exit={{ opacity: 0, height: 0 }}
                  transition={spring.soft}
                  style={{ overflow: 'hidden' }}
                >
                  <div style={{ paddingTop: 18 }}>
                    <Field label="昵称" hint="可选" htmlFor="auth-nickname">
                      <Input
                        id="auth-nickname"
                        icon={<UserRound />}
                        value={form.nickname}
                        onChange={(event) => update('nickname', event.target.value)}
                        placeholder="显示在对话与反馈中"
                      />
                    </Field>
                  </div>
                </motion.div>
              )}
            </AnimatePresence>

            <div style={{ height: 18 }} />
            <Field label="密码" hint={mode === 'register' ? '至少 8 位' : undefined} htmlFor="auth-password">
              <Input
                id="auth-password"
                icon={<KeyRound />}
                type="password"
                value={form.password}
                onChange={(event) => update('password', event.target.value)}
                autoComplete={mode === 'login' ? 'current-password' : 'new-password'}
                placeholder="输入密码"
              />
              {mode === 'register' && <PasswordMeter value={form.password} />}
            </Field>

            <AnimatePresence initial={false}>
              {mode === 'register' && (
                <motion.div
                  key="confirm"
                  initial={{ opacity: 0, height: 0 }}
                  animate={{ opacity: 1, height: 'auto' }}
                  exit={{ opacity: 0, height: 0 }}
                  transition={spring.soft}
                  style={{ overflow: 'hidden' }}
                >
                  <div style={{ paddingTop: 18 }}>
                    <Field label="确认密码" htmlFor="auth-confirm">
                      <Input
                        id="auth-confirm"
                        icon={<KeyRound />}
                        type="password"
                        value={form.confirm}
                        onChange={(event) => update('confirm', event.target.value)}
                        autoComplete="new-password"
                        placeholder="再次输入密码"
                      />
                    </Field>
                  </div>
                </motion.div>
              )}
            </AnimatePresence>

            <div style={{ marginTop: 26 }}>
              <Button type="submit" variant="primary" block loading={loading} style={{ height: 48 }}>
                {mode === 'login' ? '登录' : '创建账号'}
                {!loading && <ArrowRight />}
              </Button>
            </div>
          </form>

          <div className="auth-divider">演示账号，点击填入</div>
          <div className="demo-accounts demo-accounts--grid">
            {DEMO_ACCOUNTS.map((account) => (
              <button
                key={`${account.tenant}/${account.username}`}
                type="button"
                className="demo-account"
                onClick={() => fillDemo(account.tenant, account.username, account.password)}
              >
                <span className="demo-account__icon"><account.icon /></span>
                <span>
                  <strong>{account.label}</strong>
                  <span>{account.tenant} / {account.username}</span>
                </span>
              </button>
            ))}
          </div>
          <p className="demo-hint">云帆智造（yunfan）员工账号的密码均为 Demo@123456</p>
        </motion.div>
      </section>
    </main>
  )
}

function PasswordMeter({ value }: { value: string }) {
  let score = 0
  if (value.length >= 8) score += 1
  if (/[A-Z]/.test(value) && /[a-z]/.test(value)) score += 1
  if (/\d/.test(value)) score += 1
  if (/[^A-Za-z0-9]/.test(value)) score += 1
  const colors = ['#d2425a', '#f0a72c', '#4aa79c', '#1b6d65']
  return (
    <div className="password-meter" aria-hidden="true">
      {[0, 1, 2, 3].map((index) => (
        <span key={index} style={{ background: index < score ? colors[score - 1] : undefined }} />
      ))}
    </div>
  )
}

/** 左侧品牌场景 */
function AuthStage() {
  const papers = [
    { title: '差旅报销制度', x: '6%', y: '10%', r: -12, delay: 0.1, hl: 2 },
    { title: '产品使用手册', x: '58%', y: '4%', r: 9, delay: 0.22, hl: 3 },
    { title: '季度经营分析', x: '64%', y: '52%', r: -6, delay: 0.34, hl: 1 },
  ]
  return (
    <section className="auth-stage" aria-label="知微介绍">
      <div className="auth-stage__top">
        <BrandWordmark tone="dark" />
        <span className="auth-stage__tag">文档知识智能体</span>
      </div>

      <div className="auth-scene" aria-hidden="true">
        {papers.map((paper) => (
          <motion.div
            key={paper.title}
            className="paper"
            style={{ left: paper.x, top: paper.y }}
            initial={{ opacity: 0, y: 40, rotate: paper.r * 2 }}
            animate={{ opacity: 1, y: [0, -8, 0], rotate: paper.r }}
            transition={{
              opacity: { duration: 0.6, delay: paper.delay },
              rotate: { ...spring.bouncy, delay: paper.delay },
              y: { duration: 6, repeat: Infinity, ease: 'easeInOut', delay: paper.delay + 0.8 },
            }}
          >
            <div className="paper__title">{paper.title}</div>
            {[0, 1, 2, 3, 4].map((line) => (
              <div
                key={line}
                className={`paper__line${line === paper.hl ? ' paper__line--hl' : ''}`}
                style={{ width: `${92 - ((line * 13) % 34)}%` }}
              />
            ))}
          </motion.div>
        ))}

        <motion.div
          className="lens"
          initial={{ opacity: 0, scale: 0.6, y: -40 }}
          animate={{ opacity: 1, scale: 1, y: 0 }}
          transition={{ ...spring.bouncy, delay: 0.55 }}
        />

        <motion.div
          className="lens__answer"
          initial={{ opacity: 0, y: 24, x: '-50%' }}
          animate={{ opacity: 1, y: 0, x: '-50%' }}
          transition={{ ...spring.soft, delay: 1.0 }}
        >
          <Sparkles style={{ width: 14, height: 14, display: 'inline', marginRight: 6, color: '#f5b94c', verticalAlign: -2 }} />
          一线城市住宿上限 <mark>每晚 600 元</mark>，超标部分需部门负责人审批
          <span className="lens__cite">1</span>
        </motion.div>
      </div>

      <div className="auth-stage__copy">
        <motion.h1 initial={{ opacity: 0, y: 20 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.3 }}>
          见微知著，<br />
          <span>让文档自己回答。</span>
        </motion.h1>
        <motion.p initial={{ opacity: 0 }} animate={{ opacity: 1 }} transition={{ duration: 0.6, delay: 0.5 }}>
          上传制度、手册与报告，知微会检索原文、标注出处，并把答案逐字写给你。
        </motion.p>
        <motion.div className="auth-stage__stats" initial={{ opacity: 0 }} animate={{ opacity: 1 }} transition={{ duration: 0.6, delay: 0.7 }}>
          <div><strong>4 种</strong><span>文档格式</span></div>
          <div><strong>3 种</strong><span>回答模式</span></div>
          <div><strong>逐句</strong><span>引用出处</span></div>
        </motion.div>
      </div>
    </section>
  )
}
