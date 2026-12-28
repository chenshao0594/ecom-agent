package cn.ecom.pilot;

/** Adapted from mes-ai framework/tenant/core/context. Async jobs carry an explicit workspace. */
public class TenantContextHolder {

    /**
     * 当前租户编号
     */
    private static final ThreadLocal<Long> TENANT_ID = new ThreadLocal<>();

    private static final ThreadLocal<String> WORKSPACE = new ThreadLocal<>();

    /**
     * 获得租户编号
     *
     * @return 租户编号
     */
    public static Long getTenantId() {
        return TENANT_ID.get();
    }

    /**
     * 获得租户编号。如果不存在，则抛出 IllegalStateException 异常
     *
     * @return 租户编号
     */
    public static Long getRequiredTenantId() {
        Long tenantId = getTenantId();
        if (tenantId == null) {
            throw new IllegalStateException("缺少租户编号");
        }
        return tenantId;
    }

    public static void setTenantId(Long tenantId) {
        TENANT_ID.set(tenantId);
    }

    static void bindWorkspace(String workspace) {
        WORKSPACE.set(workspace);
    }

    static String workspace() {
        return WORKSPACE.get();
    }

    public static void clear() {
        TENANT_ID.remove();
        WORKSPACE.remove();
    }

}
