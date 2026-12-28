package cn.ecom.pilot;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static cn.ecom.pilot.AuthResult.*;

@Service
class AdminAuthService {
    private final Store s;
    private final LoginCaptchaService captcha;
    private final TenantService tenants;
    private final OAuth2TokenService tokens;
    private final BCryptPasswordEncoder encoder;
    private final String demoHash, dummyHash;
    private final boolean demoPlatform;

    private final Iam iam;
    AdminAuthService(Iam iam,LoginCaptchaService captcha,Store s,TenantService tenants,OAuth2TokenService tokens,BCryptPasswordEncoder encoder,
                     @Value("${ecom.demo-password:}") String demo,@Value("${PLATFORM_PASSWORD:}") String platform) {
        this.iam=iam; this.captcha=captcha;
        this.s=s; this.tenants=tenants; this.tokens=tokens; this.encoder=encoder;
        this.demoHash=demo.isBlank()?null:encoder.encode(demo);
        this.demoPlatform=platform.isBlank();
        this.dummyHash=encoder.encode(Store.id());
    }
    boolean demo() { return demoHash!=null; }
    private boolean sample(String workspace,String name) {
        if (!demo()) return false;
        if (workspace==null) return demoPlatform && name.equals("platform");
        return Set.of("voyage","forest").contains(workspace)
                && Set.of(workspace,workspace+"-reader","operator").contains(name);
    }
    boolean demoAlias(String workspace,String username) {
        return "admin".equalsIgnoreCase(username) && sample(workspace,workspace==null?"platform":workspace);
    }
    private String canonical(TenantService.Tenant tenant,String username) {
        if (!demoAlias(tenant.workspace(),username)) return username;
        return tenant.platform()?"platform":tenant.workspace();
    }
    static String scope(TenantService.Tenant tenant) { return tenant.platform()?"":tenant.workspace(); }
    private void log(long tenant,Long id,String name,int client,String result,String ip) {
        s.db.update("""
            insert into system_login_log(tenant_id,user_id,username,client_type,result,login_ip) values(?,?,?,?,?,?)
            """,tenant,id,name,client,result,ip);
    }
    AuthResult login(long tenantId,int client,String username,String password,String ip,String proof,String verification) {
        var tenant=tenants.getTenant(tenantId);
        if (tenant==null) return unavailable(null);
        if (!captcha.verify(verification)) {
            log(tenantId,null,username,client,"CAPTCHA_ERROR",ip);
            return failure(1_002_000_004,"验证码不正确或已失效");
        }
        return s.scoped(scope(tenant),()->{
            if (!tenant.platform()) s.lockWorkspace(tenant.workspace());
            var current=tenants.getTenant(tenantId);
            if (!current.available()) {
                log(tenantId,null,username,client,"TENANT_DISABLED",ip);
                return unavailable(current);
            }
            var rows=s.db.queryForList("select id,username,password_hash,status from system_users where tenant_id=? and username=? and not deleted for update",
                    tenantId,canonical(tenant,username));
            var row=rows.isEmpty()?null:rows.getFirst();
            String name=row==null?username:(String)row.get("username");
            Long id=row==null?null:((Number)row.get("id")).longValue();
            String encoded=row==null?dummyHash:sample(tenant.workspace(),name)?demoHash:(String)row.get("password_hash");
            if (password.getBytes(StandardCharsets.UTF_8).length>72 || !encoder.matches(password,encoded) || row==null) {
                log(tenantId,id,username,client,"BAD_CREDENTIALS",ip);
                return failure(INVALID,"登录失败，账号密码不正确");
            }
            List<String> roles=tenant.platform()?List.of("PLATFORM"):s.db.queryForList(
                    "select role from membership where tenant=? and login=? and active",String.class,tenant.workspace(),name);
            if (roles.isEmpty() || ((Number)row.get("status")).intValue()!=0) {
                log(tenantId,id,name,client,"USER_DISABLED",ip);
                return failure(DISABLED,"登录失败，账号被禁用");
            }
            var user=new LoginUser(id,tenantId,tenant.workspace(),name,roles.getFirst(),client,OAuth2TokenService.hash(proof));
            var pair=tokens.createAccessToken(user);
            s.db.update("update system_users set last_login_time=current_timestamp(6) where tenant_id=? and id=?",tenantId,id);
            log(tenantId,id,name,client,"SUCCESS",ip);
            return success(pair);
        });
    }
    AuthResult refresh(long tenantId,int client,String token) {
        var t=tenants.getTenant(tenantId);
        if (t==null) return unavailable(null);
        return s.scoped(scope(t),()->{
            if (!t.platform()) s.lockWorkspace(t.workspace());
            var current=tenants.getTenant(tenantId);
            if (!current.available()) return unavailable(current);
            return tokens.refreshAccessToken(current,client,token);
        });
    }
    AuthResult logout(LoginUser user,String ip) {
        return s.scoped(user.platform()?"":user.workspace(),()->{
            if (!user.platform()) s.lockWorkspace(user.workspace());
            tokens.logout(user);
            log(user.tenantId(),user.id(),user.username(),user.clientType(),"LOGOUT",ip);
            return success(true);
        });
    }
    AuthResult changePassword(LoginUser actor,long target,String oldPassword,String password,String ip) {
        if (target!=actor.id() && !s.rbac.access(actor).admin() &&
                (!s.rbac.access(actor).has("system:user:update-password") || s.rbac.isProtected(actor.tenantId(),target)))
            return failure(403,"无权重置此账号");
        if (password==null || password.isBlank() || password.length()<10 || password.getBytes(StandardCharsets.UTF_8).length>72)
            return failure(400,"新密码至少 10 位，最多 72 个 UTF-8 字节");
        return s.scoped(actor.platform()?"":actor.workspace(),()->{
            if (!actor.platform()) s.lockWorkspace(actor.workspace());
            var rows=s.db.queryForList("select username,password_hash from system_users where tenant_id=? and id=? and not deleted for update",
                    actor.tenantId(),target);
            if (rows.isEmpty()) return failure(404,"用户不存在");
            if (target!=actor.id() && !s.rbac.access(actor).admin()) iam.checkTarget(target);
            String name=(String)rows.getFirst().get("username");
            if (sample(actor.workspace(),name)) return failure(400,"内置演示账号由演示配置管理");
            if (target==actor.id() && (oldPassword==null || oldPassword.getBytes(StandardCharsets.UTF_8).length>72
                    || !encoder.matches(oldPassword,(String)rows.getFirst().get("password_hash"))))
                return failure(400,"旧密码不正确");
            s.db.update("update system_users set password_hash=? where tenant_id=? and id=?",encoder.encode(password),actor.tenantId(),target);
            tokens.revokeUser(actor.tenantId(),target);
            log(actor.tenantId(),target,name,actor.clientType(),target==actor.id()?"PASSWORD_CHANGED":"PASSWORD_RESET",ip);
            s.record(actor.platform()?"":actor.workspace(),actor.username(),"system/users/"+target,"修改密码并撤销所有终端令牌");
            return success(true);
        });
    }
}
