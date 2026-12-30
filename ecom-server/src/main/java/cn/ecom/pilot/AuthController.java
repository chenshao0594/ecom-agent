package cn.ecom.pilot;

import org.springframework.security.access.prepost.PreAuthorize;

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
    private final DesktopRouting routes;
    AuthController(Store s,TenantService tenants,AdminAuthService auth,DesktopRouting routes) {
        this.routes=routes;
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
        if (result.code()==0 && tenant!=TenantService.PLATFORM && result.data() instanceof OAuth2TokenService.AuthLoginRespVO pair) {
            response.addHeader(HttpHeaders.SET_COOKIE,ResponseCookie.from("ECOM_DESKTOP","")
                    .httpOnly(true).path("/desktop").sameSite("Strict").maxAge(0).build().toString());
            var path=LoginUser.desktopPath(tenant,pair.userId(),client(request));
            if (routes.enabled()) path=routes.path(tenants.getTenant(tenant).workspace(),path);
            response.addHeader(HttpHeaders.SET_COOKIE,ResponseCookie.from("ECOM_DESKTOP",proof).httpOnly(true)
                    .secure(request.isSecure() || request.getHeader("Origin")!=null && request.getHeader("Origin").startsWith("https://"))
                    .path(path).sameSite("Strict").build().toString());
        }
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
                .httpOnly(true).path(routes.path(user.workspace(),user.desktopPath())).maxAge(0).sameSite("Strict").build().toString());
        return auth.logout(user,request.getRemoteAddr());
    }
    @PutMapping("/user/profile/update-password")
    AuthResult password(@AuthenticationPrincipal LoginUser user,@RequestBody Password body,HttpServletRequest req) {
        return auth.changePassword(user,user.id(),body.oldPassword,body.newPassword,req.getRemoteAddr());
    }
    @PreAuthorize("@ss.hasPermission('system:user:update-password')")
    @PutMapping("/user/update-password")
    AuthResult reset(@AuthenticationPrincipal LoginUser user,@RequestBody Reset body,HttpServletRequest req) {
        return auth.changePassword(user,body.id,null,body.password,req.getRemoteAddr());
    }
    @GetMapping("/auth/get-permission-info")
    AuthResult permissions(@AuthenticationPrincipal LoginUser user) {
        var grants=s.rbac.access(user);
        if (grants==null) return failure(401,"账号已停用");
        var info=new LinkedHashMap<String,Object>();
        info.put("user",grants.identity());
        info.put("roles",grants.codes());
        info.put("permissions",grants.permissions());
        info.put("menus",grants.tree());
        // Allow an existing session to refresh its open views when only data or store grants changed.
        if (!user.platform()) {
            info.put("docScopes",grants.scopes());
            info.put("shopIds",s.db.queryForList(Store.VISIBLE_SHOPS+" order by sh.id",String.class,user.workspace(),user.username()));
            info.put("workspace",s.one("""
                select w.id,w.name,w.capabilities,w.package_name,m.role from membership m
                join workspace_access w on w.id=m.tenant where m.tenant=? and m.login=? and m.active and w.available
                """,user.workspace(),user.username()));
        }
        return success(info);
    }
    @PreAuthorize("@ss.hasPermission('system:login-log:query')")
    @GetMapping("/login-log/page")
    AuthResult logs(@AuthenticationPrincipal LoginUser user,@RequestParam(defaultValue="1") int pageNo,
                    @RequestParam(defaultValue="20") int pageSize) {
        if (pageNo<1 || pageSize<1 || pageSize>100) return failure(400,"分页参数无效");
        var list=s.db.queryForList("""
            select id,username,client_type,result,login_ip,created_at from system_login_log
            where tenant_id=? order by id desc limit ? offset ?
            """,user.tenantId(),pageSize,(long)(pageNo-1)*pageSize);
        return success(Map.of("list",list,"total",s.db.queryForObject("select count(*) from system_login_log where tenant_id=?",Long.class,user.tenantId())));
    }
}
