import { describe, expect, it } from 'vitest'
import { formatBytes, formatCompact, formatPercent, formatSize, isExpired, truncate } from '../format'
import { flattenMenus, menuPaths, resolveMenuPath } from '../menus'
import type { MenuNode } from '../types'

describe('resolveMenuPath', () => {
  it('带参数的地址归到所属菜单', () => {
    expect(resolveMenuPath('/app/knowledge/123')).toBe('/app/knowledge')
    expect(resolveMenuPath('/admin/users/9/edit')).toBe('/admin/users')
  })

  it('外壳根路径只做精确匹配，不能放行它下面的其他页面', () => {
    expect(resolveMenuPath('/app')).toBe('/app')
    // /app 不能当成 /app/unknown 的前缀：否则没有菜单权限的页面会被当成"首页"放行
    expect(resolveMenuPath('/app/unknown')).toBeNull()
  })

  it('末尾的斜杠不影响归属；前缀相同但不是子路径的不算', () => {
    expect(resolveMenuPath('/app/chat/')).toBe('/app/chat')
    expect(resolveMenuPath('/app/chatroom')).toBeNull()
  })

  it('取最长的匹配', () => {
    expect(resolveMenuPath('/admin/tasks/1', ['/admin/tasks/1'])).toBe('/admin/tasks/1')
  })
})

describe('菜单树', () => {
  const tree = [
    {
      id: 2, type: 'D', sort: 2, scope: 'ADMIN', name: '系统',
      children: [
        { id: 21, type: 'M', sort: 2, scope: 'ADMIN', path: '/admin/roles', name: '角色' },
        { id: 20, type: 'M', sort: 1, scope: 'ADMIN', path: '/admin/users', name: '用户',
          children: [{ id: 200, type: 'B', sort: 1, scope: 'ADMIN', name: '新增' }] },
      ],
    },
    { id: 1, type: 'M', sort: 1, scope: 'APP', path: '/app/chat', name: '对话' },
  ] as unknown as MenuNode[]

  it('深度优先展开并保持 sort 顺序', () => {
    expect(flattenMenus(tree).map((node) => node.id)).toEqual([1, 2, 20, 200, 21])
  })

  it('只收集菜单（M）的路由，目录与按钮不算', () => {
    expect([...menuPaths(tree)].sort()).toEqual(['/admin/roles', '/admin/users', '/app/chat'])
  })
})

describe('格式化', () => {
  it('容量与数字', () => {
    expect(formatSize(0)).toBe('—')
    expect(formatSize(1536)).toBe('1.5 KB')
    expect(formatBytes(0)).toBe('0 B')
    expect(formatBytes(5 * 1024 ** 3)).toBe('5 GB')
    expect(formatCompact(25_000)).toBe('2.5万')
  })

  it('百分比封顶 100，总量为 0 时为 0', () => {
    expect(formatPercent(150, 100)).toBe(100)
    expect(formatPercent(1, 0)).toBe(0)
  })

  it('过期判断与截断', () => {
    expect(isExpired('2000-01-01')).toBe(true)
    expect(isExpired(null)).toBe(false)
    expect(truncate('知微知识库', 2)).toBe('知微…')
  })
})
