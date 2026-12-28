package cn.ecom.pilot;

import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

/**
 * 多租户 Context Web 过滤器
 * 将请求 Header 中的 tenant-id 解析出来，添加到 {@link TenantContextHolder} 中，这样后续的 DB 等操作，可以获得到租户编号。
 */
public class TenantContextWebFilter extends OncePerRequestFilter {

    static Long header(HttpServletRequest request, String name) {
        var values = java.util.Collections.list(request.getHeaders(name));
        if (values.isEmpty()) return null;
        if (values.size() != 1 || !values.getFirst().matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException();
        return Long.valueOf(values.getFirst());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // 设置
        Long tenantId;
        try {
            tenantId = header(request, "tenant-id");
        } catch (IllegalArgumentException invalid) {
            AuthResult.error(response, 400, "无效的租户编号");
            return;
        }
        if (tenantId != null) {
            TenantContextHolder.setTenantId(tenantId);
        }
        try {
            chain.doFilter(request, response);
        } finally {
            // 清理
            TenantContextHolder.clear();
        }
    }

}
