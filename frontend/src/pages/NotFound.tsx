import { useEffect, useState } from 'react'
import { Link, useLocation } from 'react-router-dom'
import { motion } from 'framer-motion'
import { ArrowLeft, RefreshCcw } from 'lucide-react'
import { BrandMark } from '@/components/brand/BrandMark'
import { spring } from '@/lib/motion'
import { reloadForNewVersion } from '@/lib/staleBuild'
import { useAuthzStore } from '@/store/authz'

export function NotFoundPage() {
  const location = useLocation()
  const paths = useAuthzStore((state) => state.paths)
  // 地址恰好是用户自己的某个菜单，前端路由却没有它：说明当前运行的是发布前的旧版本
  // （菜单来自后端，已经是新的）。只认精确匹配，/admin/quota/乱写 这类地址仍是普通 404。
  const clean = location.pathname.length > 1 ? location.pathname.replace(/\/+$/, '') : location.pathname
  const stale = paths.has(clean)
  const [reloading, setReloading] = useState(stale)

  useEffect(() => {
    if (stale) setReloading(reloadForNewVersion())
  }, [stale])

  if (reloading) {
    return (
      <main style={{ minHeight: '100vh', display: 'grid', placeItems: 'center', padding: 24 }}>
        <div style={{ textAlign: 'center', color: 'var(--ink-3)' }}>
          <span className="btn__spinner" style={{ color: 'var(--jade)', width: 22, height: 22 }} />
          <p style={{ marginTop: 14 }}>发现新版本，正在刷新…</p>
        </div>
      </main>
    )
  }

  return (
    <main style={{ minHeight: '100vh', display: 'grid', placeItems: 'center', padding: 24 }}>
      <motion.div
        style={{ textAlign: 'center', maxWidth: 440 }}
        initial={{ opacity: 0, y: 20 }}
        animate={{ opacity: 1, y: 0 }}
        transition={spring.soft}
      >
        <motion.div
          style={{ display: 'inline-block' }}
          animate={{ rotate: [0, -8, 8, 0] }}
          transition={{ duration: 2.4, repeat: Infinity, ease: 'easeInOut' }}
        >
          <BrandMark size={88} />
        </motion.div>
        <h1 style={{ marginTop: 18, fontSize: 'var(--t-giant)', letterSpacing: '-0.06em' }}>404</h1>
        <p style={{ marginTop: 6, color: 'var(--ink-3)' }}>
          {stale
            ? '这个页面在你的菜单里，但当前页面版本较旧，没能打开。请强制刷新（Ctrl + F5）后重试。'
            : '镜片里什么也没有。这个地址可能已经变更，或者你没有访问权限。'}
        </p>
        <div style={{ display: 'flex', gap: 10, justifyContent: 'center', marginTop: 24 }}>
          {stale && (
            <button type="button" className="btn btn--ghost pressable" onClick={() => window.location.reload()}>
              <RefreshCcw />
              刷新
            </button>
          )}
          <Link to="/" className="btn btn--primary">
            <ArrowLeft />
            回到首页
          </Link>
        </div>
      </motion.div>
    </main>
  )
}
