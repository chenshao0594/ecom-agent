package cn.ecom.pilot;

import java.util.function.Supplier;

/** Scoped restore from mes-ai TenantUtils. Background workers explicitly pass their tenant. */
final class TenantUtils {
    static <V> V execute(Long tenantId, String workspace, Supplier<V> callable) {
        Long oldTenantId = TenantContextHolder.getTenantId();
        String previous = TenantContextHolder.workspace();
        if (previous != null && !previous.equals(workspace)) throw Store.conflict("事务不能跨企业");
        try {
            TenantContextHolder.setTenantId(tenantId);
            TenantContextHolder.bindWorkspace(workspace);
            return callable.get();
        } finally {
            TenantContextHolder.clear();
            if (oldTenantId != null) TenantContextHolder.setTenantId(oldTenantId);
            if (previous != null) TenantContextHolder.bindWorkspace(previous);
        }
    }
}
