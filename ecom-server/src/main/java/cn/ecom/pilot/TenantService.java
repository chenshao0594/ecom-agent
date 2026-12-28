package cn.ecom.pilot;

import org.springframework.stereotype.Service;
import java.net.IDN;
import java.util.*;

import static cn.ecom.pilot.Store.*;

/** MES tenant discovery contract. A workspace key is not a credential or a tenant header. */
@Service
class TenantService {
    static final long PLATFORM=1;
    private final Store s;
    TenantService(Store s) { this.s=s; }

    record Tenant(long id,String workspace,String name,String loginName,boolean available,boolean expired) {
        boolean platform() { return workspace==null; }
        TenantLoginInfoRespVO info() { return new TenantLoginInfoRespVO(id,name,loginName); }
    }
    record TenantLoginInfoRespVO(long id,String name,String loginName) {}
    private static final String SELECT="""
        select t.id,t.workspace_id,t.login_name,w.name,w.available,w.expires_at < current_timestamp(6) as expired
        from system_tenant t left join workspace_access w on t.workspace_id=w.id where
        """;
    private Tenant find(String clause,Object value) {
        return s.db.query(SELECT+clause,(r,i)->{
            String workspace=r.getString("workspace_id");
            long id=r.getLong("id");
            return new Tenant(id,workspace,workspace==null?"平台管理":r.getString("name"),r.getString("login_name"),
                    workspace==null?id==PLATFORM:r.getBoolean("available"),r.getBoolean("expired"));
        },value).stream().findFirst().orElse(null);
    }
    Tenant getTenant(long id) { return find("t.id=?",id); }
    Tenant getTenantByLoginName(String name) { return find("t.login_name=?",normalizeLoginName(name)); }
    Tenant getTenantByWebsite(String domain) {
        String name=normalizeWebsite(domain);
        return name==null?null:find("t.website=?",name);
    }
    static String normalizeLoginName(String loginName) {
        return loginName==null?"":loginName.trim().toLowerCase(Locale.ROOT);
    }
    static String normalizeWebsite(String raw) {
        if (raw==null || raw.isBlank()) return null;
        try {
            String domain=IDN.toASCII(raw.trim(),IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
            if (domain.endsWith(".")) domain=domain.substring(0,domain.length()-1);
            if (domain.isBlank() || domain.length()>253 || domain.contains("..")) throw new IllegalArgumentException();
            return domain;
        } catch (IllegalArgumentException e) { throw bad("请输入域名，不含协议、端口及路径"); }
    }
    long idFor(String workspace) {
        return ((Number)s.one("select id from system_tenant where workspace_id=?",workspace).get("id")).longValue();
    }
    void save(String workspace,String loginName,String website,boolean create) {
        if (!create && loginName==null && website==null) return;
        String name=normalizeLoginName(loginName);
        if (create && name.isEmpty()) name=workspace;
        String domain=normalizeWebsite(website);
        if (!create) {
            var old=s.one("select login_name,website from system_tenant where workspace_id=?",workspace);
            if (loginName==null) name=(String)old.get("login_name");
            if (website==null) domain=(String)old.get("website");
        }
        if (!name.matches("^[a-z0-9][a-z0-9_-]{2,31}$") && !workspace.equals(name))
            throw bad("登录简称须为 3 至 32 个小写字母、数字、短横线或下划线，并以字母或数字开头");
        try {
            if (create) s.db.update("insert into system_tenant(workspace_id,login_name,website) values(?,?,?)",workspace,name,domain);
            else s.db.update("update system_tenant set login_name=?,website=? where workspace_id=?",name,domain,workspace);
            if (create) s.rbac.initialize(idFor(workspace));
        } catch (org.springframework.dao.DuplicateKeyException duplicate) { throw conflict("企业登录简称或域名已被占用"); }
    }
    void createUser(long tenantId,String login,String encoded,boolean ifAbsent,String role) {
        if (s.insertOnce("insert into system_users(tenant_id,username,password_hash) values(?,?,?)",tenantId,login,encoded)==0) {
            if (!ifAbsent) throw conflict("该企业已有同名账号");
        } else if (role!=null) s.rbac.bindInitial(tenantId,login,role);
    }
}
