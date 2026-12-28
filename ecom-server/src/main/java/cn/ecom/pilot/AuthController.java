package cn.ecom.pilot;

import jakarta.servlet.http.*;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import java.util.*;

import static cn.ecom.pilot.AuthResult.*;

@RestController
@RequestMapping("/admin-api/system")
class AuthController {
    private final Store s;
    private final TenantService tenants;
    private final AdminAuthService auth;
    AuthController(Store s,TenantService tenants,AdminAuthService auth) {
        this.s=s; this.tenants=tenants; this.auth=auth;
    }
    record AuthLoginReqVO(String username,String password,String captchaVerification) {}
    record Password(String oldPassword,String newPassword) {}
    record Reset(long id,String password) {}

    @GetMapping("/tenant/get-by-login-name")
    AuthResult getTenantByLoginName(@RequestParam String loginName) {
        var t=tenants.getTenantByLoginName(loginName);
        if (t==null) return failure(UNKNOWN_NAME,"登录简称对应的企业不存在");
        return t.available()?success(t.info()):unavailable(t);
    }
    @GetMapping("/tenant/get-by-website")
    AuthResult getTenantByWebsite(@RequestParam String website) {
        var t=tenants.getTenantByWebsite(website);
        return t==null?success(null):t.available()?success(t.info()):unavailable(t);
    }
    @GetMapping("/tenant/get-simple-info")
    AuthResult getTenantSimpleInfo(@RequestParam long id) {
        var t=tenants.getTenant(id);
        return success(t!=null && t.available() && !t.platform()?t.info():null);
    }
    static int client(HttpServletRequest request) {
        return switch (Objects.toString(request.getHeader("client-type"),"1")) {
            case "1" -> 1;
            case "2" -> 2;
            default -> throw Store.bad("不支持的客户端类型");
        };
    }
    @PostMapping("/auth/login")
    AuthResult login(@RequestBody AuthLoginReqVO body,HttpServletRequest request,HttpServletResponse response) {
        Long tenant=TenantContextHolder.getTenantId();
        if (tenant==null) return failure(400,"请先选择登录企业");
        if (body.username==null || !body.username.matches("[a-zA-Z0-9_-]{2,64}") || body.password==null || body.password.isBlank())
            return failure(400,"请填写有效的账号和密码");
        String proof=OAuth2TokenService.generateToken();
        var result=auth.login(tenant,client(request),body.username,body.password,request.getRemoteAddr(),proof,body.captchaVerification);
        // WebSocket binding only. Never accepted as an API login credential.
        if (result.code()==0 && tenant!=TenantService.PLATFORM)
            response.addHeader(HttpHeaders.SET_COOKIE,ResponseCookie.from("ECOM_DESKTOP",proof).httpOnly(true)
                    .secure(request.isSecure() || request.getHeader("Origin")!=null && request.getHeader("Origin").startsWith("https://"))
                    .path("/desktop").sameSite("Strict").build().toString());
        return result;
    }
    @PostMapping("/auth/refresh-token")
    AuthResult refreshToken(@RequestParam String refreshToken,HttpServletRequest request) {
        Long tenant=TenantContextHolder.getTenantId();
        if (tenant==null || !refreshToken.matches("[0-9a-f]{32}")) return failure(400,"缺少企业或刷新令牌");
        return auth.refresh(tenant,client(request),refreshToken);
    }
    @PostMapping("/auth/logout")
    AuthResult logout(@AuthenticationPrincipal LoginUser user,HttpServletRequest request,HttpServletResponse response) {
        if (!user.platform()) response.addHeader(HttpHeaders.SET_COOKIE,ResponseCookie.from("ECOM_DESKTOP","")
                .httpOnly(true).path("/desktop").maxAge(0).sameSite("Strict").build().toString());
        return auth.logout(user,request.getRemoteAddr());
    }
    @PutMapping("/user/profile/update-password")
    AuthResult password(@AuthenticationPrincipal LoginUser user,@RequestBody Password body,HttpServletRequest req) {
        return auth.changePassword(user,user.id(),body.oldPassword,body.newPassword,req.getRemoteAddr());
    }
    @PutMapping("/user/update-password")
    AuthResult reset(@AuthenticationPrincipal LoginUser user,@RequestBody Reset body,HttpServletRequest req) {
        if (!user.role().equals("ADMIN")) return failure(403,"仅企业管理员可重置成员密码");
        return auth.changePassword(user,body.id,null,body.password,req.getRemoteAddr());
    }
    @GetMapping("/auth/get-permission-info")
    AuthResult permissions(@AuthenticationPrincipal LoginUser user) {
        var info=new LinkedHashMap<String,Object>();
        info.put("user",Map.of("id",user.id(),"tenantId",user.tenantId(),"username",user.username(),"nickname",user.username()));
        info.put("roles",List.of(user.role()));
        var permissions=new LinkedHashSet<String>();
        var menus=new ArrayList<Map<String,String>>();
        if (user.platform()) {
            permissions.addAll(List.of("system:tenant:manage","system:tenant-package:manage","system:login-log:query"));
            for (String page:List.of("tenants","plans","usage","audit","logins")) menus.add(Map.of("path",page));
        } else {
            var org=s.one("""
                select w.id,w.name,w.capabilities,w.package_name,m.role from membership m
                join workspace_access w on w.id=m.tenant where m.tenant=? and m.login=? and m.active and w.available
                """,user.workspace(),user.username());
            info.put("workspace",org);
            var caps=Arrays.asList(org.get("capabilities").toString().split(","));
            for (String cap:caps) {
                permissions.add("ecom:"+cap+":read");
                if (!user.role().equals("VIEWER")) permissions.add("ecom:"+cap+":write");
            }
            if (user.role().equals("ADMIN"))
                permissions.addAll(List.of("system:user:create","system:user:update-password","system:login-log:query","system:shop:manage"));
            for (String page:List.of("home","tasks","products","diagnosis","sync","actions","materials","settings")) {
                boolean visible=switch (page) {
                    case "tasks","products" -> caps.contains("research");
                    case "diagnosis","sync" -> caps.contains("diagnosis");
                    case "actions" -> caps.contains("execution");
                    default -> true;
                };
                if (visible) menus.add(Map.of("path",page));
            }
        }
        info.put("permissions",permissions);
        info.put("menus",menus);
        return success(info);
    }
    @GetMapping("/login-log/page")
    AuthResult logs(@AuthenticationPrincipal LoginUser user,@RequestParam(defaultValue="1") int pageNo,
                    @RequestParam(defaultValue="20") int pageSize) {
        if (!user.platform() && !user.role().equals("ADMIN")) return failure(403,"无权查看登录记录");
        if (pageNo<1 || pageSize<1 || pageSize>100) return failure(400,"分页参数无效");
        var list=s.db.queryForList("""
            select id,username,client_type,result,login_ip,created_at from system_login_log
            where tenant_id=? order by id desc limit ? offset ?
            """,user.tenantId(),pageSize,(long)(pageNo-1)*pageSize);
        return success(Map.of("list",list,"total",s.db.queryForObject("select count(*) from system_login_log where tenant_id=?",Long.class,user.tenantId())));
    }
}
