package cn.ecom.pilot;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.ResponseEntity;
import java.util.*;

@RestController
class AccessApi {
    private final LoginCaptchaService captcha;
    AccessApi(LoginCaptchaService captcha) { this.captcha=captcha; }
    @GetMapping("/api/health") Map<String,String> health() { return Map.of("status","ok"); }
    @GetMapping("/admin-api/system/tenant/entry")
    AuthResult entry(@Value("${ecom.demo-password:}") String demo) {
        return AuthResult.success(Map.of("captchaEnable",captcha.enabled(),"platformId",TenantService.PLATFORM,"demoTenant",demo.isBlank()?"":"voyage"));
    }
    @Bean ApplicationRunner seed(Store s,TenantService tenants, BCryptPasswordEncoder encoder, @Value("${ecom.demo-password}") String password,
                                  @Value("${ecom.page-key}") String source,@Value("${PLATFORM_PASSWORD:}") String platformPassword) {
        return args -> {
            if (password.isBlank()) return;
            // Demo passwords are active only while demo mode is enabled.
            String hash = encoder.encode(UUID.randomUUID().toString());
            for (String tenant : List.of("voyage","forest")) {
                s.scoped(tenant, () -> {
                    s.insertOnce("insert into workspace(id,name) values (?,?)",tenant,
                            tenant.equals("voyage") ? "远帆贸易" : "森屿家居");
                    if (s.insertOnce("insert into system_tenant(workspace_id,login_name) values(?,?)",tenant,tenant)>0)
                        s.rbac.initialize(tenants.idFor(tenant));
                    s.insertOnce("insert into shop(tenant,id,name,market,source_key,enabled) values (?,?,?,?,?,true)",
                            tenant,"us","美国站 · 商家资料","US",source);
                    for (String login : List.of(tenant,tenant+"-reader","operator","platform")) {
                        if (login.equals("platform") && !platformPassword.isBlank()) continue;
                        String role=login.equals(tenant) ? "ADMIN" : login.endsWith("-reader") ? "VIEWER" : "OPERATOR";
                        tenants.createUser(login.equals("platform")?TenantService.PLATFORM:tenants.idFor(tenant),login,hash,true,
                                login.equals("platform")?"PLATFORM":role);
                        if (!login.equals("platform") && s.insertOnce("insert into membership(tenant,login,role) values (?,?,?)",
                                tenant,login,role)>0)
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
