package cn.ecom.pilot;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.ResponseEntity;
import java.util.*;

@RestController
class AccessApi {
    private final Store s;
    AccessApi(Store s) { this.s = s; }
    @GetMapping("/api/health") Map<String,String> health() { return Map.of("status","ok"); }
    @GetMapping("/api/session") Map<String,Object> session(Authentication auth, CsrfToken csrf) {
        var result = new LinkedHashMap<String,Object>();
        result.put("csrf",csrf.getToken());
        if (auth != null) {
            result.put("login",auth.getName());
            result.put("platform",auth.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_PLATFORM")));
            result.put("workspaces",s.db.queryForList("""
                select w.id,w.name,m.role,w.capabilities,w.package_name
                from membership m join workspace_access w on w.id=m.tenant
                where m.login=? and m.active and w.available order by w.name
                """,auth.getName()));
        }
        return result;
    }
    @Bean ApplicationRunner seed(Store s, BCryptPasswordEncoder encoder, @Value("${ecom.demo-password}") String password,
                                  @Value("${ecom.page-key}") String source,@Value("${PLATFORM_PASSWORD:}") String platformPassword) {
        return args -> {
            if (password.isBlank()) return;
            // Demo passwords are active only while demo mode is enabled.
            String hash = encoder.encode(UUID.randomUUID().toString());
            for (String tenant : List.of("voyage","forest")) {
                s.scoped(tenant, () -> {
                    s.insertOnce("insert into workspace(id,name) values (?,?)",tenant,
                            tenant.equals("voyage") ? "远帆贸易" : "森屿家居");
                    s.insertOnce("insert into shop(tenant,id,name,market,source_key,enabled) values (?,?,?,?,?,true)",
                            tenant,"us","美国站 · 商家资料","US",source);
                    for (String login : List.of(tenant,tenant+"-reader","operator","platform")) {
                        if (login.equals("platform") && !platformPassword.isBlank()) continue;
                        s.insertOnce("insert into account values (?,?,?)",login,hash,login.equals("platform"));
                        if (!login.equals("platform") && s.insertOnce("insert into membership(tenant,login,role) values (?,?,?)",
                                tenant,login,login.equals(tenant) ? "ADMIN" : login.endsWith("-reader") ? "VIEWER" : "OPERATOR")>0)
                            s.db.update("insert into member_shop values (?,?,?)",tenant,login,"us");
                    }
                    return null;
                });
            }
        };
    }
}

@RestControllerAdvice
class ApiErrors {
    @ExceptionHandler(ResponseStatusException.class) ResponseEntity<?> domain(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("message",Objects.toString(e.getReason(),"请求失败")));
    }
}
