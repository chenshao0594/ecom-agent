package cn.ecom.pilot;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;
import java.util.function.Supplier;

@Component
class Store {
    final JdbcTemplate db;
    final PermissionService rbac;
    final ObjectMapper json;
    private final TransactionTemplate tx;
    private final ThreadLocal<String> workspace = new ThreadLocal<>();
    static final String VISIBLE_SHOPS = """
        select sh.id from shop sh join membership m on m.tenant=sh.tenant
        where sh.tenant=? and m.login=? and m.active and (m.role='ADMIN' or exists
        (select 1 from member_shop g where g.tenant=sh.tenant and g.login=m.login and g.shop_id=sh.id))
        """;
    private final TransactionTemplate auditTx;
    Store(JdbcTemplate db, ObjectMapper json, TransactionTemplate tx, PermissionService rbac) {
        this.rbac=rbac;
        this.db = db; this.json = json; this.tx = tx;
        this.auditTx = new TransactionTemplate(tx.getTransactionManager());
        auditTx.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
    }
    <T> T scoped(String tenant, Supplier<T> body) {
        String bound=TenantContextHolder.workspace();
        if (bound!=null && !bound.equals(tenant)) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"您无权访问该租户的数据");
        String previous=workspace.get();
        if (previous!=null && !previous.equals(tenant)) throw new IllegalStateException("事务不能跨企业");
        return tx.execute(status -> {
            workspace.set(Objects.requireNonNull(tenant));
            try { return body.get(); }
            finally { if (previous==null) workspace.remove(); else workspace.set(previous); }
        });
    }
    java.time.LocalDate shopToday(String shop) {
        var zone=(String)one("select time_zone from shop where tenant=? and id=?",tenant(),shop).get("time_zone");
        return java.time.LocalDate.now(java.time.ZoneId.of(zone));
    }
    String tenant() {
        String tenant=workspace.get();
        if (tenant==null || tenant.isBlank()) throw new IllegalStateException("缺少企业上下文");
        return tenant;
    }
    // Streaming connections use a stable session proof while the access token rotates.
    boolean sessionAlive(String tenant,String actor,String session) {
        return Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from system_oauth2_session o
            join system_tenant t on t.id=o.tenant_id
            join system_users u on u.tenant_id=o.tenant_id and u.id=o.user_id
            where t.workspace_id=? and u.username=? and o.session_hash=? and o.refresh_expires_time>current_timestamp(6))
            """,Boolean.class,tenant,actor,session));
    }
    String scope(String actor,String resource,String column) {
        return rbac.scope(tenant(),actor,resource,column);
    }
    String productsFor(String actor,String taskColumn) {
        return taskColumn+" in (select src.id from task src where src.tenant=product.tenant and "+
                scope(actor,"product","src.owner_login")+")";
    }
    void checkProduct(String actor,String product) {
        one("select id from product where tenant=? and id=? and "+productsFor(actor,"task_id"),tenant(),product);
    }
    void checkMaterial(String actor,String id) {
        if (id!=null) one("select id from material where tenant=? and id=? and "+scope(actor,"material","created_by"),tenant(),id);
    }
    void checkTask(String actor,String id) {
        var t=one("select shop_id from task where tenant=? and id=? and "+scope(actor,"task","owner_login"),tenant(),id);
        checkShop(actor,(String)t.get("shop_id"));
    }
    boolean hasShop(String actor,String shop) {
        return Boolean.TRUE.equals(db.queryForObject("select exists("+VISIBLE_SHOPS+" and sh.id=?)",
                Boolean.class,tenant(),actor,shop));
    }
    void checkShop(String actor,String shop) {
        if (!hasShop(actor,shop)) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"店铺不存在或当前成员无权查看");
    }
    int insertOnce(String sql,Object... args) {
        try { return db.update(sql,args); }
        catch (org.springframework.dao.DuplicateKeyException duplicate) { return 0; }
    }
    <T> T member(String tenant, String actor, String resource, boolean write, Supplier<T> body) {
        if (TenantContextHolder.workspace()!=null && !tenant.equals(TenantContextHolder.workspace()))
            throw denied(tenant,actor,resource,"您无权访问该租户的数据");
        return scoped(tenant, () -> {
            if (write) db.queryForList("select id from workspace where id=? for update",tenant);
            var roles = db.queryForList("""
                select m.role from membership m join workspace_access w on w.id=m.tenant
                where m.tenant=? and m.login=? and m.active and w.available
                """, String.class, tenant, actor);
            if (roles.isEmpty() || (write && roles.getFirst().equals("VIEWER")))
                throw denied(tenant, actor, resource, "当前成员无此权限");
            try { return body.get(); }
            catch (ResponseStatusException e) {
                if (e.getStatusCode().value() == 404) audit(tenant, actor, resource, "资源不可见");
                throw e;
            }
        });
    }
    boolean entitled(String tenant,String capability) {
        return Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from workspace_access where id=? and available and locate(concat(',',?,','),concat(',',capabilities,','))>0)",
                Boolean.class,tenant,capability));
    }
    void require(String tenant,String actor,String capability) {
        if (!entitled(tenant,capability)) throw denied(tenant,actor,capability,"当前企业套餐未开放此能力");
    }
    <T> T feature(String tenant,String actor,String resource,boolean write,String capability,Supplier<T> body) {
        return member(tenant,actor,resource,write,() -> { require(tenant,actor,capability); return body.get(); });
    }
    void lockWorkspace(String tenant) {
        one("select id from workspace where id=? for update",tenant);
    }
    void audit(String tenant, String actor, String resource, String reason) {
        auditTx.executeWithoutResult(tx -> record(tenant,actor,resource,reason));
    }
    void record(String tenant,String actor,String resource,String reason) {
        db.update("insert into access_log(tenant,actor,resource,reason) values (?,?,?,?)",tenant,actor,resource,reason);
    }
    ResponseStatusException denied(String tenant, String actor, String resource, String reason) {
        audit(tenant, actor, resource, reason);
        return new ResponseStatusException(HttpStatus.FORBIDDEN, reason);
    }
    Map<String,Object> one(String sql, Object... args) {
        var list = db.queryForList(sql,args);
        if (list.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"资源不存在或当前企业无权查看");
        return list.getFirst();
    }
    String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
    <T> T decode(Object value, TypeReference<T> type) {
        try { return json.readValue(value.toString(), type); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
    static String id() { return UUID.randomUUID().toString(); }
    static ResponseStatusException bad(String reason) { return new ResponseStatusException(HttpStatus.BAD_REQUEST,reason); }
    static ResponseStatusException conflict(String reason) { return new ResponseStatusException(HttpStatus.CONFLICT,reason); }
}
