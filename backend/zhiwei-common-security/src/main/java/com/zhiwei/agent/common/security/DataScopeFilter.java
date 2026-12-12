package com.zhiwei.agent.common.security;

import java.util.List;

/**
 * 数据权限过滤条件，作为参数传进 XML mapper。
 * <p>
 * 语义：{@code all} 为 true 时不限制；否则可见 = 部门在 {@code deptIds} 内的数据 ∪ 本人创建的数据。
 * XML 写法（{@code t} 是带 dept_id / owner_id 的表别名）：
 * <pre>
 * &lt;if test="scope != null and !scope.all"&gt;
 *   AND (t.owner_id = #{scope.userId}
 *     &lt;if test="scope.deptIds.size() &gt; 0"&gt;
 *       OR t.dept_id IN &lt;foreach collection="scope.deptIds" item="d" open="(" separator="," close=")"&gt;#{d}&lt;/foreach&gt;
 *     &lt;/if&gt;)
 * &lt;/if&gt;
 * </pre>
 * 用普通类而不是 record：MyBatis 的 OGNL 通过 getter / isXxx 读取属性。
 */
public final class DataScopeFilter {

    private static final DataScopeFilter UNRESTRICTED = new DataScopeFilter(true, null, List.of());

    private final boolean all;
    private final Long userId;
    private final List<Long> deptIds;

    private DataScopeFilter(boolean all, Long userId, List<Long> deptIds) {
        this.all = all;
        this.userId = userId;
        this.deptIds = deptIds == null ? List.of() : List.copyOf(deptIds);
    }

    /** 不限制（全租户、系统上下文）。 */
    public static DataScopeFilter unrestricted() {
        return UNRESTRICTED;
    }

    /** 限定在部门集合 + 本人。 */
    public static DataScopeFilter of(Long userId, List<Long> deptIds) {
        return new DataScopeFilter(false, userId, deptIds);
    }

    public boolean isAll() {
        return all;
    }

    public Long getUserId() {
        return userId;
    }

    public List<Long> getDeptIds() {
        return deptIds;
    }

    /** 某条数据（所属部门、创建者）是否在范围内。 */
    public boolean covers(Long deptId, Long ownerId) {
        if (all) {
            return true;
        }
        if (ownerId != null && ownerId.equals(userId)) {
            return true;
        }
        return deptId != null && deptIds.contains(deptId);
    }

    /** 部门是否在范围内（不考虑本人）。 */
    public boolean coversDept(Long deptId) {
        return all || (deptId != null && deptIds.contains(deptId));
    }
}
