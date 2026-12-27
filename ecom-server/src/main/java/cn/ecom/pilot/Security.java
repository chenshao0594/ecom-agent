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
    static final java.util.Set<String> DEMO_USERS=java.util.Set.of("voyage","forest","voyage-reader","forest-reader","operator","platform");
    @Bean UserDetailsService users(JdbcTemplate db, BCryptPasswordEncoder encoder,@Value("${ecom.demo-password}") String demo,
                                   @Value("${PLATFORM_PASSWORD:}") String platformPassword) {
        String demoHash=demo.isBlank()?null:encoder.encode(demo);
        return name -> db.query("select * from account where login=?", (rs,i) -> {
                    String login=rs.getString("login");
                    boolean useDemo=demoHash!=null && DEMO_USERS.contains(login) && (!login.equals("platform") || platformPassword.isBlank());
                    return User.withUsername(login).password(useDemo?demoHash:rs.getString("password_hash"))
                            .roles(rs.getBoolean("platform_admin") ? "PLATFORM" : "MEMBER").build();
                },name).stream().findFirst().orElseThrow(() -> new UsernameNotFoundException("账号不存在"));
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
    @Bean SecurityFilterChain publicApi(HttpSecurity http,@Value("${ecom.demo-password}") String demo) throws Exception {
        if (!demo.isBlank()) http.addFilterBefore(new OncePerRequestFilter() {
            protected boolean shouldNotFilter(HttpServletRequest r) {
                return !r.getServletPath().equals("/api/login") || !"POST".equals(r.getMethod()) || !"admin".equals(r.getParameter("username"));
            }
            protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain) throws IOException,ServletException {
                String identity="platform".equals(req.getParameter("entry"))?"platform":"voyage";
                chain.doFilter(new HttpServletRequestWrapper(req) {
                    @Override public String getParameter(String key) { return key.equals("username")?identity:super.getParameter(key); }
                },res);
            }
        },UsernamePasswordAuthenticationFilter.class);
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
