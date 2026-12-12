import { useEffect, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { motion } from 'framer-motion'
import { useMutation, useQuery } from '@tanstack/react-query'
import { toast } from 'sonner'
import { AtSign, Building2, KeyRound, Mail, ShieldCheck, UserRound, UserRoundCog } from 'lucide-react'
import { PageHeader } from '@/components/layout/PageHeader'
import { ApiTokensCard } from '@/components/auth/ApiTokensCard'
import { Button } from '@/components/ui/Button'
import { Field, Input } from '@/components/ui/Field'
import { Badge } from '@/components/ui/Badge'
import { userApi } from '@/lib/api'
import { ApiError } from '@/lib/http'
import { formatCompact, formatDate, formatLimit, initialOf } from '@/lib/format'
import { dataScopeLabel } from '@/lib/menus'
import { spring } from '@/lib/motion'
import { useAuthStore } from '@/store/auth'
import { useAuthzStore } from '@/store/authz'

export function ProfilePage() {
  const navigate = useNavigate()
  const { user, setUser, logout } = useAuthStore()
  const me = useAuthzStore((state) => state.me)
  const [profile, setProfile] = useState({ nickname: '', email: '' })
  const [pwd, setPwd] = useState({ old: '', next: '', confirm: '' })
  const quotaQuery = useQuery({ queryKey: ['quota'], queryFn: userApi.quota })

  useEffect(() => {
    if (user) setProfile({ nickname: user.nickname ?? '', email: user.email ?? '' })
  }, [user])

  const saveMutation = useMutation({
    mutationFn: () => userApi.update({ nickname: profile.nickname.trim() || undefined, email: profile.email.trim() || undefined }),
    onSuccess: (next) => {
      setUser(next)
      toast.success('资料已保存')
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '保存失败'),
  })

  const pwdMutation = useMutation({
    mutationFn: () => userApi.changePassword(pwd.old, pwd.next),
    onSuccess: async () => {
      toast.success('密码已修改，请重新登录')
      await logout()
      navigate('/login', { replace: true })
    },
    onError: (error) => toast.error(error instanceof ApiError ? error.message : '修改失败'),
  })

  const submitPassword = () => {
    if (pwd.next.length < 8) return toast.error('新密码至少 8 位')
    if (pwd.next !== pwd.confirm) return toast.error('两次输入的新密码不一致')
    pwdMutation.mutate()
  }

  const name = user?.nickname || user?.username || ''

  return (
    <>
      <PageHeader eyebrow="账号" icon={<UserRoundCog />} title="账号设置" />

      <div className="profile-grid">
        <motion.section className="card profile-card" initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={spring.soft}>
          <motion.span className="avatar avatar--lg" initial={{ scale: 0.6 }} animate={{ scale: 1 }} transition={spring.bouncy}>
            {initialOf(name)}
          </motion.span>
          <h2>{name}</h2>
          <div style={{ marginTop: 6, display: 'flex', flexWrap: 'wrap', gap: 6, justifyContent: 'center' }}>
            {me?.superAdmin && <Badge tone="pending">平台超级管理员</Badge>}
            {(me?.roles ?? []).map((role) => <Badge key={role.id} tone="ready">{role.name}</Badge>)}
            {!me?.superAdmin && !me?.roles?.length && <Badge tone="neutral">未分配角色</Badge>}
          </div>
          <dl>
            <div><dt>用户名</dt><dd>@{user?.username}</dd></div>
            <div><dt>所属企业</dt><dd>{me?.tenant?.name ?? user?.tenantName ?? '—'}</dd></div>
            <div><dt>注册时间</dt><dd>{formatDate(user?.createdAt)}</dd></div>
            <div><dt>本月额度</dt><dd className="num">{quotaQuery.data ? formatLimit(quotaQuery.data.monthlyLimit, formatCompact, '已暂停') : '—'}</dd></div>
            <div><dt>账号状态</dt><dd>{user?.status === 1 ? '正常' : '已停用'}</dd></div>
          </dl>
        </motion.section>

        <div className="stack">
          <motion.section className="card card--pad" initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.03 }}>
            <div className="card__head">
              <div className="card__title"><Building2 />组织与权限</div>
              
            </div>
            <div className="org-facts">
              <div className="org-fact">
                <span>所属企业</span>
                <strong>{me?.tenant?.name ?? '—'}</strong>
                <small>{me?.tenant?.code ? `企业编码 ${me.tenant.code}` : '—'}</small>
              </div>
              <div className="org-fact">
                <span>部门</span>
                <strong className="org-fact__chain">
                  {(me?.deptChain ?? []).length
                    ? me!.deptChain.map((name, index) => (
                        <span key={`${name}-${index}`}>{index > 0 && <i>/</i>}{name}</span>
                      ))
                    : '未分配部门'}
                </strong>
              </div>
              <div className="org-fact">
                <span>数据范围</span>
                <strong>{me?.superAdmin ? '全平台' : dataScopeLabel(me?.dataScope)}</strong>
              </div>
              <div className="org-fact">
                <span>权限点</span>
                <strong className="num">{me?.superAdmin ? '全部' : (me?.permissions.length ?? 0)}</strong>
                <small>{(me?.roles ?? []).map((role) => role.name).join('、') || '—'}</small>
              </div>
            </div>
          </motion.section>

          <motion.section className="card card--pad" initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.06 }}>
            <div className="card__head"><div className="card__title"><UserRound />基本资料</div></div>
            <div className="form-grid">
              <Field label="用户名" hint="不可修改">
                <Input icon={<AtSign />} value={user?.username ?? ''} disabled />
              </Field>
              <Field label="昵称" htmlFor="p-nick">
                <Input id="p-nick" icon={<UserRound />} value={profile.nickname} maxLength={20} onChange={(event) => setProfile({ ...profile, nickname: event.target.value })} />
              </Field>
              <div className="span-2">
                <Field label="邮箱" hint="可选" htmlFor="p-email">
                  <Input id="p-email" icon={<Mail />} type="email" value={profile.email} onChange={(event) => setProfile({ ...profile, email: event.target.value })} placeholder="name@example.com" />
                </Field>
              </div>
            </div>
            <div className="form-actions">
              <Button variant="primary" loading={saveMutation.isPending} onClick={() => saveMutation.mutate()}>保存资料</Button>
            </div>
          </motion.section>

          <ApiTokensCard />

          <motion.section className="card card--pad" initial={{ opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }} transition={{ ...spring.soft, delay: 0.12 }}>
            <div className="card__head">
              <div className="card__title"><ShieldCheck />修改密码</div>

            </div>
            <div className="form-grid">
              <div className="span-2">
                <Field label="当前密码" htmlFor="p-old">
                  <Input id="p-old" icon={<KeyRound />} type="password" autoComplete="current-password" value={pwd.old} onChange={(event) => setPwd({ ...pwd, old: event.target.value })} />
                </Field>
              </div>
              <Field label="新密码" hint="至少 8 位" htmlFor="p-new">
                <Input id="p-new" icon={<KeyRound />} type="password" autoComplete="new-password" value={pwd.next} onChange={(event) => setPwd({ ...pwd, next: event.target.value })} />
              </Field>
              <Field label="确认新密码" htmlFor="p-confirm">
                <Input id="p-confirm" icon={<KeyRound />} type="password" autoComplete="new-password" value={pwd.confirm} onChange={(event) => setPwd({ ...pwd, confirm: event.target.value })} />
              </Field>
            </div>
            <div className="form-actions">
              <Button loading={pwdMutation.isPending} disabled={!pwd.old || !pwd.next} onClick={submitPassword}>修改并重新登录</Button>
            </div>
          </motion.section>
        </div>
      </div>
    </>
  )
}
