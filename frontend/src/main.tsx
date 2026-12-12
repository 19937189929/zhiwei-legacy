import React from 'react'
import ReactDOM from 'react-dom/client'
import { MotionConfig } from 'framer-motion'
import '@fontsource-variable/bricolage-grotesque'
import App from './App'
import { reloadForNewVersion } from './lib/staleBuild'
import './styles/tokens.css'
import './styles/base.css'
import './styles/components.css'
import './styles/layout.css'
import './styles/pages.css'
import './styles/system.css'
import './styles/motion.css'

// Vite 在预加载依赖失败时派发该事件（通常是发布后旧分包已被删除）：刷新一次加载新版本
window.addEventListener('vite:preloadError', (event) => {
  if (reloadForNewVersion()) event.preventDefault()
})

ReactDOM.createRoot(document.getElementById('root')!).render(
  <React.StrictMode>
    {/* reducedMotion="user"：系统开启"减少动态效果"时，Framer Motion 自动跳过位移动画 */}
    <MotionConfig reducedMotion="user">
      <App />
    </MotionConfig>
  </React.StrictMode>,
)
