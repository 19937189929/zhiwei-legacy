/**
 * 前端发布后，已经打开的旧页面仍在运行旧的 JS：
 * - 旧路由表里没有新增的页面，侧栏（由后端菜单生成）却已经出现了新菜单，点进去落到 404；
 * - 旧的分包文件在重新构建时被删除，懒加载页面时请求 404。
 * 遇到这两种情况刷新一次即可拿到新版本。用 sessionStorage 记录上次刷新时间，
 * 短时间内不重复刷新，避免新版本本身就有问题时陷入刷新循环。
 */
const RELOAD_KEY = 'zhiwei.staleReloadAt'
const RELOAD_COOLDOWN_MS = 15_000

/** 刷新页面以加载最新版本；冷却期内已经刷新过则返回 false，由调用方降级展示。 */
export function reloadForNewVersion(): boolean {
  try {
    const last = Number(sessionStorage.getItem(RELOAD_KEY) || 0)
    if (Date.now() - last < RELOAD_COOLDOWN_MS) return false
    sessionStorage.setItem(RELOAD_KEY, String(Date.now()))
  } catch {
    // sessionStorage 不可用时也允许刷新一次（无法防循环，但比卡在错误页好）
  }
  window.location.reload()
  return true
}

/** 动态 import 失败时（旧分包已被删除）刷新到新版本；冷却期内仍失败则把错误抛给上层。 */
export function importWithReload<T>(load: () => Promise<T>): () => Promise<T> {
  return () =>
    load().catch((error: unknown) => {
      if (reloadForNewVersion()) {
        // 页面即将刷新：返回一个不会结束的 Promise，避免先闪一下错误界面
        return new Promise<T>(() => {})
      }
      throw error
    })
}
