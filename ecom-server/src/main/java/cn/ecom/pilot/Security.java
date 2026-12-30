package cn.ecom.pilot;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

@Configuration
@org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
class Security {
    @Bean BCryptPasswordEncoder passwords() { return new BCryptPasswordEncoder(); }
    @Bean @Order(1)
    SecurityFilterChain internal(HttpSecurity http, @Value("${ecom.agent-key}") String agent,
                                @Value("${ecom.computer-key}") String computer,
                                @Value("${SELLER_DESKTOP_KEY}") String seller,
                                @Value("${SELLER_PRIVATE_KEY:}") String dedicated,DesktopRouting desktops) throws Exception {
        if (agent.length()<24 || computer.length()<24 || seller.length()<24 || agent.equals(computer) || seller.equals(agent) || seller.equals(computer))
            throw new IllegalArgumentException("三个服务须分别配置至少 24 位的独立密钥");
        if (desktops.enabled() && (dedicated.length()<24 || List.of(agent,computer,seller).contains(dedicated)))
            throw new IllegalArgumentException("专用卖家桌面须使用独立的 24 位以上密钥");
        return http.securityMatcher("/internal/**").csrf(c -> c.disable())
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .addFilterBefore(new OncePerRequestFilter() {
                protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain next)
                        throws ServletException, IOException {
                    String auth = req.getHeader("Authorization");
                    if (auth != null) {
                        String role = same(auth,"Bearer " + agent) ? "agent" : same(auth,"Bearer " + computer) ? "computer" :
                                same(auth,"Bearer " + seller) ? DesktopRouting.SHARED :
                                desktops.enabled() && same(auth,"Bearer " + dedicated) ? DesktopRouting.PRIVATE : null;
                        if (role != null) SecurityContextHolder.getContext().setAuthentication(
                                new UsernamePasswordAuthenticationToken(role,null,List.of(new SimpleGrantedAuthority(DesktopRouting.PRIVATE.equals(role)?DesktopRouting.SHARED:role))));
                    }
                    next.doFilter(req,res);
                }
            }, UsernamePasswordAuthenticationFilter.class)
            .authorizeHttpRequests(a -> a.requestMatchers("/internal/agent/**").hasAuthority("agent")
                    .requestMatchers("/internal/computer/desktop/**").hasAuthority("seller-desktop")
                    .requestMatchers("/internal/computer/**").hasAuthority("computer").anyRequest().denyAll()).build();
    }
    private static boolean same(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8),b.getBytes(StandardCharsets.UTF_8));
    }
    @Bean SecurityFilterChain publicApi(HttpSecurity http,OAuth2TokenService tokens,TenantService tenants) throws Exception {
        return http.csrf(csrf->csrf.disable()).logout(logout->logout.disable()).formLogin(form->form.disable())
            .sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .addFilterBefore(new TenantContextWebFilter(),UsernamePasswordAuthenticationFilter.class)
            .addFilterAfter(new TokenAuthenticationFilter(tokens),TenantContextWebFilter.class)
            .addFilterAfter(new TenantSecurityWebFilter(tenants),TokenAuthenticationFilter.class)
            .authorizeHttpRequests(a->a.dispatcherTypeMatchers(jakarta.servlet.DispatcherType.ASYNC).permitAll()
                .requestMatchers("/api/health","/error","/admin-api/system/tenant/entry","/admin-api/system/tenant/get-by-website",
                        "/admin-api/system/tenant/get-simple-info","/admin-api/system/tenant/get-by-login-name",
                        "/admin-api/system/captcha/get","/admin-api/system/captcha/check",
                        "/admin-api/system/auth/login","/admin-api/system/auth/refresh-token").permitAll()
                .requestMatchers("/api/platform/**").hasRole("PLATFORM")
                .requestMatchers("/api/w/**").hasRole("MEMBER")
                .requestMatchers("/admin-api/**","/api/**").authenticated().anyRequest().denyAll())
            .exceptionHandling(e->e.authenticationEntryPoint((r,s,x)->AuthResult.error(s,401,"账号未登录或登录已过期"))
                    .accessDeniedHandler((r,s,x)->AuthResult.error(s,403,"没有该操作权限")))
            .requestCache(c->c.disable()).build();
    }
}
