package cn.ecom.pilot;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.*;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

@Configuration
class Security {
    @Bean BCryptPasswordEncoder passwords() { return new BCryptPasswordEncoder(); }
    @Bean UserDetailsService users(JdbcTemplate db) {
        return name -> db.query("select * from account where login=?", (rs,i) ->
                User.withUsername(name).password(rs.getString("password_hash"))
                        .roles(rs.getBoolean("platform_admin") ? "PLATFORM" : "MEMBER").build(),name)
                .stream().findFirst().orElseThrow(() -> new UsernameNotFoundException("账号不存在"));
    }
    @Bean @Order(1)
    SecurityFilterChain internal(HttpSecurity http, @Value("${ecom.agent-key}") String agent,
                                @Value("${ecom.computer-key}") String computer) throws Exception {
        if (agent.length()<24 || computer.length()<24 || agent.equals(computer))
            throw new IllegalArgumentException("两个服务须分别配置至少 24 位的独立密钥");
        return http.securityMatcher("/internal/**").csrf(c -> c.disable())
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .addFilterBefore(new OncePerRequestFilter() {
                protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain next)
                        throws ServletException, IOException {
                    String auth = req.getHeader("Authorization");
                    if (auth != null) {
                        String role = same(auth,"Bearer " + agent) ? "agent" : same(auth,"Bearer " + computer) ? "computer" : null;
                        if (role != null) SecurityContextHolder.getContext().setAuthentication(
                                new UsernamePasswordAuthenticationToken(role,null,List.of(new SimpleGrantedAuthority(role))));
                    }
                    next.doFilter(req,res);
                }
            }, UsernamePasswordAuthenticationFilter.class)
            .authorizeHttpRequests(a -> a.requestMatchers("/internal/agent/**").hasAuthority("agent")
                    .requestMatchers("/internal/computer/**").hasAuthority("computer").anyRequest().denyAll()).build();
    }
    private static boolean same(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8),b.getBytes(StandardCharsets.UTF_8));
    }
    @Bean SecurityFilterChain publicApi(HttpSecurity http) throws Exception {
        return http.authorizeHttpRequests(a -> a.requestMatchers("/api/session","/api/health","/error").permitAll()
                .requestMatchers("/api/platform/**").hasRole("PLATFORM").requestMatchers("/api/**").authenticated()
                .anyRequest().permitAll())
            .exceptionHandling(e -> e.authenticationEntryPoint((r,s,x) -> s.sendError(401)))
            .formLogin(f -> f.loginProcessingUrl("/api/login").successHandler((r,s,a) -> s.setStatus(204))
                    .failureHandler((r,s,e) -> s.sendError(401)).permitAll())
            .logout(l -> l.logoutUrl("/api/logout").logoutSuccessHandler((r,s,a) -> s.setStatus(204)))
            .requestCache(c -> c.disable()).build();
    }
}
