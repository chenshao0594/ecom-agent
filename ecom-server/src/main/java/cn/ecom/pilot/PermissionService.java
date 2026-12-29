package cn.ecom.pilot;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.*;
import java.util.stream.Collectors;
import static cn.ecom.pilot.DataScopeEnum.*;

/** Port of mes-ai PermissionServiceImpl, AuthConvert and the resource data permission rule.
 * A platform read or upload may span several transactions in one request.
 * Resolve grants again after each external call.
 */
@Service
class PermissionService {
    static final String SUPER_ADMIN="super_admin", TENANT_ADMIN="tenant_admin";
    record DocScope(String resourceCode,int dataScope) {}
    record DocResource(String resourceCode,String resourceName,List<DataScopeEnum> scopes) {
        DocResource(String code,String name) { this(code,name,List.of(SELF,DEPT_ONLY,DEPT_AND_CHILD,ALL)); }
    }
    static final List<DocResource> RESOURCES=List.of(
        new DocResource("task","选品任务"),new DocResource("product","商品档案（按来源任务）"),
        new DocResource("material","企业资料"),new DocResource("action","操作申请"),new DocResource("experiment","广告实验"));
    record Menu(long id,long parentId,String name,int type,int sort,String path,String component,String permission,
                String portal,String capability,int status,boolean visible,String icon,boolean keepAlive,boolean builtin) {}
    record Node(long id,long parentId,String name,String path,String component,String icon,boolean visible,
                boolean keepAlive,List<Node> children) {}
    record Identity(long id,long tenantId,String workspace,String username,String nickname,Long deptId,
                    int dataScopeType,Set<String> capabilities) {}
    record Role(long id,String code,int type) {}
    record Access(Identity identity,List<Role> roles,List<Menu> catalog,Set<Long> menuIds,Set<String> permissions,
                  Map<String,Set<DataScopeEnum>> scopes,Set<Long> descendants) {
        List<String> codes() { return roles.stream().map(Role::code).toList(); }
        boolean admin() { return roles.stream().anyMatch(r->Set.of(SUPER_ADMIN,TENANT_ADMIN).contains(r.code)); }
        boolean has(String code) { return permissions.contains(code); }
        // AuthConvert.buildMenuTree: a structural parent never grants its component, buttons never grant routes.
        List<Node> tree() {
            Map<Long,Menu> routes=new HashMap<>();
            for (var menu:catalog) if (menu.type!=3) routes.put(menu.id,menu);
            Set<Long> needed=new HashSet<>();
            for (long id:menuIds)
                for (Menu n=routes.get(id);n!=null && needed.add(n.id);n=routes.get(n.parentId)) {}
            var nodes=new LinkedHashMap<Long,Node>();
            for (var m:catalog) if (needed.contains(m.id))
                nodes.put(m.id,new Node(m.id,m.parentId,m.name,m.path,menuIds.contains(m.id)?m.component:null,
                        m.icon,m.visible,menuIds.contains(m.id)&&m.keepAlive,new ArrayList<>()));
            List<Node> roots=new ArrayList<>();
            for (var node:nodes.values()) {
                if (node.parentId==0) roots.add(node);
                else if (nodes.containsKey(node.parentId)) nodes.get(node.parentId).children.add(node);
            }
            return roots;
        }
    }
    private final JdbcTemplate db;
    PermissionService(JdbcTemplate db) { this.db=db; }

    void initialize(long tenant) {
        db.update("insert into system_dept(tenant_id,name,sort) values(?,'总经办',0)",tenant);
        db.update("""
            insert into system_role(tenant_id,name,code,type,sort)
            values (?,'系统管理员','tenant_admin',1,0),(?,'运营成员','operator',1,10),(?,'只读成员','viewer',1,20)
            """,tenant,tenant,tenant);
        db.update("""
            insert into system_role_menu(tenant_id,role_id,menu_id)
            select r.tenant_id,r.id,m.id from system_role r cross join system_menu m where r.tenant_id=? and m.portal<>'P' and
            ((r.code='viewer' and m.default_grant='R') or (r.code='operator' and m.default_grant in ('R','O')))
            """,tenant);
        for (var resource:RESOURCES)
            db.update("""
                insert into system_role_doc_permission(tenant_id,role_id,resource_code,data_scope)
                select tenant_id,id,?,1 from system_role where tenant_id=? and code in ('viewer','operator')
                """,resource.resourceCode,tenant);
    }
    void bindInitial(long tenant,String login,String role) {
        String code=switch (role) {
            case "PLATFORM" -> SUPER_ADMIN;
            case "ADMIN" -> TENANT_ADMIN;
            case "OPERATOR" -> "operator";
            case "VIEWER" -> "viewer";
            default -> throw Store.bad("未知初始角色");
        };
        if (db.update("""
            insert into system_user_role(tenant_id,user_id,role_id)
            select u.tenant_id,u.id,r.id from system_users u join system_role r on r.tenant_id=u.tenant_id
            where u.tenant_id=? and u.username=? and r.code=?
            """,tenant,login,code)!=1) throw Store.conflict("内置角色未初始化");
    }
    boolean isProtected(long tenant,long user) {
        return Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from system_user_role ur join system_role r on r.tenant_id=ur.tenant_id and r.id=ur.role_id
            where ur.tenant_id=? and ur.user_id=? and r.code in ('super_admin','tenant_admin'))
            """,Boolean.class,tenant,user));
    }
    List<Menu> menus() {
        return db.query("select * from system_menu order by sort,id",(r,i)->new Menu(
            r.getLong("id"),r.getLong("parent_id"),r.getString("name"),r.getInt("type"),r.getInt("sort"),
            r.getString("path"),r.getString("component"),r.getString("permission"),r.getString("portal"),
            r.getString("capability"),r.getInt("status"),r.getBoolean("visible"),r.getString("icon"),
            r.getBoolean("keep_alive"),r.getString("default_grant")!=null));
    }
    List<Menu> enabled(Identity user) {
        var index=new LinkedHashMap<Long,Menu>();
        String portal=user.workspace==null?"P":"W";
        for (Menu m:menus()) {
            if (m.status!=0 || !(m.portal.equals("A") || m.portal.equals(portal))) continue;
            if (!m.capability.isBlank() && !user.capabilities.contains(m.capability)) continue;
            index.put(m.id,m);
        }
        // An unavailable, missing or cyclic parent disables the entire branch.
        return index.values().stream().filter(menu->{
            var seen=new HashSet<Long>();
            for (Menu m=menu;m.parentId!=0;) {
                if (!seen.add(m.id)) return false;
                m=index.get(m.parentId);
                if (m==null || m.type==3) return false;
            }
            return true;
        }).toList();
    }
    private static final String SUBJECT="""
        select u.id,u.tenant_id,u.username,u.nickname,u.dept_id,t.workspace_id,w.capabilities,
               coalesce(d.data_scope_type,5) as scope_type
        from system_users u join system_tenant t on t.id=u.tenant_id
        left join system_dept d on d.tenant_id=u.tenant_id and d.id=u.dept_id and d.status=0
        left join workspace_access w on w.id=t.workspace_id
        left join membership m on m.tenant=t.workspace_id and m.login=u.username
        where u.status=0 and not u.deleted and (t.workspace_id is null or (m.active and w.available)) and
        """;
    private static final class Grants implements TransactionSynchronization {
        final Map<String,Access> values=new HashMap<>();
    }
    private static Grants grants() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return null;
        for (var entry:TransactionSynchronizationManager.getSynchronizations()) if (entry instanceof Grants cache) return cache;
        var cache=new Grants();
        TransactionSynchronizationManager.registerSynchronization(cache);
        return cache;
    }
    Access access(LoginUser user) { return access(user.workspace(),user.username()); }
    Access access(String workspace,String login) {
        var cache=grants();
        String key=(workspace==null?"":workspace)+"/"+login;
        if (cache!=null && cache.values.containsKey(key)) return cache.values.get(key);
        var rows=db.query(SUBJECT+(workspace==null?" t.workspace_id is null and t.id=?":" t.workspace_id=?")+" and u.username=?",
            (r,i)->new Identity(r.getLong("id"),r.getLong("tenant_id"),r.getString("workspace_id"),r.getString("username"),
                Objects.toString(r.getString("nickname"),login),r.getObject("dept_id",Long.class),r.getInt("scope_type"),
                new HashSet<>(Arrays.asList(Objects.toString(r.getString("capabilities"),"").split(",")))),
            workspace==null?TenantService.PLATFORM:workspace,login);
        if (rows.isEmpty()) return null;
        Access result=resolve(rows.getFirst());
        if (cache!=null) cache.values.put(key,result);
        return result;
    }
    boolean has(String workspace,String login,String permission) {
        var a=access(workspace,login);
        return a!=null && a.has(permission);
    }
    private Access resolve(Identity user) {
        var roles=db.query("""
            select r.id,r.code,r.type from system_role r join system_user_role ur on r.tenant_id=ur.tenant_id and r.id=ur.role_id
            where r.tenant_id=? and ur.user_id=? and r.status=0 order by r.sort,r.id
            """,(r,i)->new Role(r.getLong(1),r.getString(2),r.getInt(3)),user.tenantId,user.id);
        boolean admin=roles.stream().anyMatch(r->Set.of(SUPER_ADMIN,TENANT_ADMIN).contains(r.code));
        List<Menu> catalog=enabled(user);
        Set<Long> granted=admin?Set.of():new HashSet<>(db.queryForList("""
            select rm.menu_id from system_role_menu rm join system_user_role ur on ur.tenant_id=rm.tenant_id and ur.role_id=rm.role_id
            join system_role r on r.tenant_id=rm.tenant_id and r.id=rm.role_id
            where rm.tenant_id=? and ur.user_id=? and r.status=0
            """,Long.class,user.tenantId,user.id));
        var ids=new LinkedHashSet<Long>();
        var permissions=new LinkedHashSet<String>();
        for (var m:catalog) if (admin || granted.contains(m.id)) {
            ids.add(m.id);
            if (!m.permission.isBlank()) permissions.add(m.permission);
        }
        var scopes=new HashMap<String,Set<DataScopeEnum>>();
        Set<Long> children=new HashSet<>();
        if (!admin && user.dataScopeType!=ALL.scope) {
            db.query("""
                select p.resource_code,p.data_scope from system_role_doc_permission p
                join system_user_role ur on ur.tenant_id=p.tenant_id and ur.role_id=p.role_id
                join system_role r on r.tenant_id=p.tenant_id and r.id=p.role_id
                where p.tenant_id=? and ur.user_id=? and r.status=0
                """,rs->{ scopes.computeIfAbsent(rs.getString(1),k->new HashSet<>()).add(DataScopeEnum.of(rs.getInt(2))); },
                user.tenantId,user.id);
            if (user.deptId!=null && (user.dataScopeType==DEPT_AND_CHILD.scope || scopes.values().stream().anyMatch(v->v.contains(DEPT_AND_CHILD)))) {
                Map<Long,List<Long>> byParent=new HashMap<>();
                db.query("select id,parent_id from system_dept where tenant_id=? and status=0",rs->{
                    byParent.computeIfAbsent(rs.getLong(2),k->new ArrayList<>()).add(rs.getLong(1));
                },user.tenantId);
                var queue=new ArrayDeque<Long>();
                queue.add(user.deptId);
                while (!queue.isEmpty()) {
                    long id=queue.removeFirst();
                    if (children.add(id)) queue.addAll(byParent.getOrDefault(id,List.of()));
                }
            }
        }
        return new Access(user,roles,catalog,ids,permissions,scopes,children);
    }
    /** Only internal column expressions and numeric IDs from the database enter this predicate.
     * Caller also applies workspace and shop constraints, before paging or aggregating.
     */
    String scope(String workspace,String actor,String resource,String owner) {
        Access grant=access(workspace,actor);
        if (grant==null) return "1=0";
        var u=grant.identity;
        var rules=EnumSet.of(DataScopeEnum.of(u.dataScopeType));
        rules.addAll(grant.scopes.getOrDefault(resource,Set.of()));
        if (grant.admin() || rules.contains(ALL)) return "1=1";
        var matches=new ArrayList<String>();
        if (rules.contains(SELF)) matches.add("su.id="+u.id);
        if (u.deptId!=null && rules.contains(DEPT_ONLY)) matches.add("su.dept_id="+u.deptId);
        if (rules.contains(DEPT_AND_CHILD) && !grant.descendants.isEmpty())
            matches.add("su.dept_id in ("+grant.descendants.stream().map(String::valueOf).collect(Collectors.joining(","))+")");
        if (matches.isEmpty()) return "1=0";
        return owner+" in (select su.username from system_users su where su.tenant_id="+u.tenantId+
                " and ("+String.join(" or ",matches)+"))";
    }
}
