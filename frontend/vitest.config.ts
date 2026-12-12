import { defineConfig, mergeConfig } from 'vitest/config'
import viteConfig from './vite.config'

// 单元测试：复用 vite 的别名配置；jsdom 提供 window / localStorage / 事件，测试 HTTP 客户端与 SSE 解析不需要浏览器
export default mergeConfig(
  viteConfig,
  defineConfig({
    test: {
      environment: 'jsdom',
      include: ['src/**/*.test.ts'],
      setupFiles: ['src/test/setup.ts'],
      restoreMocks: true,
    },
  }),
)
