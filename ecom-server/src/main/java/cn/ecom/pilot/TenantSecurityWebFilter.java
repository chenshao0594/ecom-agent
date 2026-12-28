package cn.ecom.pilot;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.util.Objects;

/** mes-ai TenantSecurityWebFilter + TenantVisitContextInterceptor. No Ecom role grants system:tenant:visit. */
final class TenantSecurityWebFilter extends OncePerRequestFilter {
    private final TenantService tenants;
    TenantSecurityWebFilter(TenantService tenants) { this.tenants=tenants; }

    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)
            throws ServletException,IOException {
        var authentication=SecurityContextHolder.getContext().getAuthentication();
        Long tenantId=TenantContextHolder.getTenantId();
        Long visitTenantId;
        try { visitTenantId=TenantContextWebFilter.header(request,"visit-tenant-id"); }
        catch (IllegalArgumentException e) { AuthResult.error(response,400,"无效的访问租户编号"); return; }
        if (authentication!=null && authentication.getPrincipal() instanceof LoginUser user) {
            if (tenantId==null) {
                tenantId=user.tenantId();
                TenantContextHolder.setTenantId(tenantId);
            } else if (!Objects.equals(user.tenantId(),tenantId)) {
                AuthResult.error(response,403,"您无权访问该租户的数据");
                return;
            }
            if (!user.platform()) {
                var tenant=tenants.getTenant(tenantId);
                if (tenant==null || !tenant.available() || !tenant.workspace().equals(user.workspace())) {
                    AuthResult.error(response,403,"企业已停用或到期");
                    return;
                }
                TenantContextHolder.bindWorkspace(user.workspace());
            }
        }
        if (visitTenantId!=null && !visitTenantId.equals(tenantId)) {
            AuthResult.error(response,403,"您无权切换租户");
            return;
        }
        chain.doFilter(request,response);
    }
}
