import { Link, useNavigate } from 'react-router-dom'
import { motion } from 'framer-motion'
import { ArrowLeft, LockKeyhole, LogOut } from 'lucide-react'
import { BrandMark } from '@/components/brand/BrandMark'
import { spring } from '@/lib/motion'
import { useAuthStore } from '@/store/auth'

/**
 * 403。与 404 同一套视觉：镜片轻轻摇头，旁边挂一把锁。
 * embedded 用在外壳内部（保留侧边栏，用户可以直接去别的页面）。
 */
export function ForbiddenPage({ embedded, home = '/' }: { embedded?: boolean; home?: string }) {
  const navigate = useNavigate()
  const user = useAuthStore((state) => state.user)
  const logout = useAuthStore((state) => state.logout)
  const canGoHome = home !== '/forbidden'
  return (
    <main style={{ minHeight: embedded ? '60vh' : '100vh', display: 'grid', placeItems: 'center', padding: 24 }}>
      <motion.div
        style={{ textAlign: 'center', maxWidth: 460 }}
        initial={{ opacity: 0, y: 20 }}
        animate={{ opacity: 1, y: 0 }}
        transition={spring.soft}
      >
        <div style={{ position: 'relative', display: 'inline-block' }}>
          <motion.div
            style={{ display: 'inline-block' }}
            animate={{ rotate: [0, -6, 6, 0] }}
            transition={{ duration: 2.4, repeat: Infinity, ease: 'easeInOut' }}
          >
            <BrandMark size={embedded ? 72 : 88} />
          </motion.div>
          <motion.span
            className="forbidden-lock"
            initial={{ scale: 0, rotate: -30 }}
            animate={{ scale: 1, rotate: 0 }}
            transition={{ ...spring.bouncy, delay: 0.25 }}
          >
            <LockKeyhole />
          </motion.span>
        </div>
        <h1 style={{ marginTop: 18, fontSize: embedded ? 'var(--t-hero)' : 'var(--t-giant)', letterSpacing: '-0.06em' }}>403</h1>
        <p style={{ marginTop: 6, color: 'var(--ink-3)' }}>
          这一页不在你的权限范围内。如果你需要访问，请联系企业管理员为你的角色分配对应菜单。
        </p>
        <div style={{ display: 'flex', gap: 10, justifyContent: 'center', marginTop: 24 }}>
          {!embedded && user && (
            <button
              type="button"
              className="btn btn--ghost pressable"
              onClick={() => void logout().then(() => navigate('/login', { replace: true }))}
            >
              <LogOut />
              切换账号
            </button>
          )}
          {canGoHome && (
            <Link to={home} className="btn btn--primary">
              <ArrowLeft />
              回到首页
            </Link>
          )}
        </div>
      </motion.div>
    </main>
  )
}
