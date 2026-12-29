package cn.ecom.pilot;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import java.util.function.Supplier;

import static cn.ecom.pilot.PermissionService.*;
import static cn.ecom.pilot.Store.*;

/** Tenant boundary and serialized changes shared by IAM controllers. */
@Service
class Iam {
    final Store s;
    final PermissionService grants;
    final OAuth2TokenService tokens;
    Iam(Store s,OAuth2TokenService tokens) {
        this.s=s; this.tokens=tokens; this.grants=s.rbac;
    }
    LoginUser actor() { return (LoginUser)SecurityContextHolder.getContext().getAuthentication().getPrincipal(); }
    long tenant() { return actor().tenantId(); }
    String workspace() { return actor().workspace(); }
    Access access() { return grants.access(actor()); }
    static ResponseStatusException forbidden() { return new ResponseStatusException(HttpStatus.FORBIDDEN,"不能操作该账号或授予超出自身范围的权限"); }
    void require(String permission) {
        if (!access().has(permission)) throw forbidden();
    }
    <T> AuthResult change(String target,String action,Supplier<T> work) {
        String key=Objects.toString(workspace(),"");
        return s.scoped(key,()->{
            if (actor().platform()) s.one("select id from system_tenant where id=? for update",tenant());
            else s.lockWorkspace(key);
            try {
                var result=work.get();
                s.record(key,actor().username(),"system/"+target,action);
                return AuthResult.success(result);
            } catch (DuplicateKeyException duplicate) {
                throw conflict("名称、标识或账号已存在");
            }
        });
    }
    static void status(int value) {
        if (value!=0 && value!=1) throw bad("状态须为开启或停用");
    }
    static AuthResult page(List<?> rows,int pageNo,int pageSize) {
        if (pageNo<1 || pageSize<1 || pageSize>200) throw bad("分页参数无效");
        int start=(int)Math.min(rows.size(),(long)(pageNo-1)*pageSize);
        return AuthResult.success(Map.of("list",rows.subList(start,Math.min(rows.size(),start+pageSize)),"total",rows.size()));
    }
    void checkTarget(long user) {
        var target=s.one("select username,dept_id from system_users where tenant_id=? and id=? and not deleted",tenant(),user);
        if (actor().id()==user) throw forbidden();
        if (access().admin()) return;
        if (target.get("dept_id")!=null && !Objects.equals(target.get("dept_id"),access().identity().deptId())) throw forbidden();
        for (long role:userRoles(user)) checkAssignable(role);
        if (!actor().platform() && !s.db.queryForList("select shop_id from member_shop where tenant=? and login=? and shop_id not in ("
                +Store.VISIBLE_SHOPS+")",workspace(),target.get("username"),workspace(),actor().username()).isEmpty()) throw forbidden();
    }
    Set<Long> userRoles(long user) {
        return new LinkedHashSet<>(s.db.queryForList(
                "select role_id from system_user_role where tenant_id=? and user_id=? order by role_id",Long.class,tenant(),user));
    }
    Map<String,Object> role(long role) {
        return s.one("select * from system_role where tenant_id=? and id=?",tenant(),role);
    }
    Set<Long> roleMenus(long role) {
        var row=role(role);
        if (Set.of(SUPER_ADMIN,TENANT_ADMIN).contains(row.get("code")))
            return new LinkedHashSet<>(access().menuIds());
        return new LinkedHashSet<>(s.db.queryForList(
                "select menu_id from system_role_menu where tenant_id=? and role_id=?",Long.class,tenant(),role));
    }
    void checkAssignable(long role) {
        var row=role(role);
        if (access().admin()) return;
        if (Set.of(SUPER_ADMIN,TENANT_ADMIN).contains(row.get("code")) || !access().menuIds().containsAll(roleMenus(role)))
            throw forbidden();
        if (access().identity().dataScopeType()!=1 && !scopes(role).isEmpty()) throw forbidden();
    }
    void editable(long role) {
        if (((Number)role(role).get("type")).intValue()==1) throw bad("内置角色不可修改或删除");
        if (access().roles().stream().anyMatch(r->r.id()==role)) throw forbidden();
        checkAssignable(role);
    }
    List<DocScope> scopes(long role) {
        return s.db.query("select resource_code,data_scope from system_role_doc_permission where tenant_id=? and role_id=? order by resource_code",
                (r,i)->new DocScope(r.getString(1),r.getInt(2)),tenant(),role);
    }
    void assign(long user,Set<Long> roles) {
        checkTarget(user);
        var existing=userRoles(user);
        for (long id:roles) {
            checkAssignable(id);
            if (!existing.contains(id) && ((Number)role(id).get("status")).intValue()!=0) throw bad("角色已停用");
        }
        s.db.update("delete from system_user_role where tenant_id=? and user_id=?",tenant(),user);
        for (long id:roles)
            s.db.update("insert into system_user_role(tenant_id,user_id,role_id) values(?,?,?)",tenant(),user,id);
        project(user);
    }
    // Legacy membership is a projection for the shop ACL and business FKs. Button decisions use the menu grants.
    void project(long user) {
        if (actor().platform()) return;
        var codes=s.db.queryForList("""
            select r.code from system_role r join system_user_role u on u.tenant_id=r.tenant_id and u.role_id=r.id
            where u.tenant_id=? and u.user_id=? and r.status=0
            """,String.class,tenant(),user);
        String role=codes.contains(TENANT_ADMIN)?"ADMIN":codes.stream().anyMatch(c->!"viewer".equals(c))?"OPERATOR":"VIEWER";
        s.db.update("""
            update membership set role=? where tenant=? and login=(select username from system_users where tenant_id=? and id=?)
            """,role,workspace(),tenant(),user);
    }
    List<Long> assigned(long role) {
        return s.db.queryForList("select user_id from system_user_role where tenant_id=? and role_id=?",Long.class,tenant(),role);
    }
}
