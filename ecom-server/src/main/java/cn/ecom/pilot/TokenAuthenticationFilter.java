package cn.ecom.pilot;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.util.List;

final class TokenAuthenticationFilter extends OncePerRequestFilter {
    private final OAuth2TokenService tokens;
    TokenAuthenticationFilter(OAuth2TokenService tokens) { this.tokens=tokens; }

    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)
            throws ServletException,IOException {
        String value=request.getHeader("Authorization");
        if (value!=null && value.startsWith("Bearer ")) {
            var user=tokens.checkAccessToken(value.substring(7));
            if (user!=null) {
                var client=request.getHeader("client-type");
                if (client!=null && !Integer.toString(user.clientType()).equals(client)) {
                    AuthResult.error(response,403,"客户端类型不匹配");
                    return;
                }
                SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                        user,null,List.of(new SimpleGrantedAuthority(user.platform()?"ROLE_PLATFORM":"ROLE_MEMBER"))));
            }
        }
        chain.doFilter(request,response);
    }
}
