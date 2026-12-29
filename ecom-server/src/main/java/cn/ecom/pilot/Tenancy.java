package cn.ecom.pilot;

import org.springframework.security.access.prepost.PreAuthorize;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.*;
import java.security.Principal;
import java.time.Instant;
import java.util.*;
import static cn.ecom.pilot.Store.*;

@RestController
class Tenancy {
    record Plan(@NotBlank @Size(max=60) String name,boolean active,@NotNull Set<String> capabilities) {}
    record Subscription(@NotBlank @Size(max=80) String name,@NotBlank String packageId,boolean active,Instant expiresAt,
                        @Min(1) @Max(10000) int memberLimit,@Min(0) @Max(1000000) int quota,@Min(1) @Max(100) int concurrency,
                        @Size(max=64) String loginName,@Size(max=253) String website) {}
    record Member(@Pattern(regexp="[a-zA-Z0-9_-]{2,40}") @NotNull String login,@Size(max=70) String password,
                  @Pattern(regexp="ADMIN|OPERATOR|VIEWER") @NotNull String role,@Size(max=1000) Set<@NotBlank String> shopIds) {}
    record Provision(@Pattern(regexp="[a-z0-9_-]{2,40}") @NotNull String id,@Valid @NotNull Subscription subscription,
                     @Valid @NotNull Member admin) {}
    private final Store s;
    private final BCryptPasswordEncoder encoder;
    private final String source;
    private final TenantService tenants;
    private final OAuth2TokenService tokens;
    private final SellerLogin sellerLogin;
    private final Iam iam;
    Tenancy(Iam iam,Store s,BCryptPasswordEncoder encoder,@Value("${ecom.page-key}") String source,SellerLogin sellerLogin,TenantService tenants,OAuth2TokenService tokens) {
        this.iam=iam; this.tenants=tenants; this.tokens=tokens;
        this.sellerLogin=sellerLogin;
        this.s=s; this.encoder=encoder; this.source=source;
    }
    @Bean ApplicationRunner bootstrap(@Value("${PLATFORM_PASSWORD:}") String password) {
        return args -> {
            if (!password.isBlank()) {
                if (password.length()<12 || password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>72)
                    throw new IllegalArgumentException("平台初始密码至少 12 位，最多 72 个 UTF-8 字节");
                tenants.createUser(TenantService.PLATFORM,"platform",encoder.encode(password),true,"PLATFORM");
            }
        };
    }
    @PreAuthorize("@ss.hasPermission('system:tenant:query')")
    @GetMapping("/api/platform/workspaces") Object workspaces() {
        return s.db.queryForList("""
            select w.id,w.name,w.active,w.available,w.package_id,w.package_name,w.expires_at,w.member_limit,w.quota,w.concurrency,
                   t.id as tenant_id,t.login_name,t.website from workspace_access w join system_tenant t on t.workspace_id=w.id order by w.name
            """);
    }
    @PreAuthorize("@ss.hasPermission('system:usage:query')")
    @GetMapping("/api/platform/usage") Object usage(@RequestParam(defaultValue="false") boolean includeOperations) {
        var rows=s.db.queryForList("""
            select w.id,w.name,w.quota,(select id from system_tenant where workspace_id=w.id) as tenant_id,coalesce(t.delivered,0) as delivered,coalesce(t.reserved,0) as reserved,
                   coalesce(t.failed,0) as failed,coalesce(t.manual_tasks,0) as manual_tasks,
                   coalesce(u.browser_seconds,0) as browser_seconds,coalesce(u.model_input,0) as model_input,
                   coalesce(u.model_output,0) as model_output,coalesce(m.trial_input,0) as trial_input,coalesce(m.trial_output,0) as trial_output,
                   coalesce(m.missing,0)+coalesce(r.missing,0) as missing_receipts
            from workspace w left join (
                select t.tenant,sum(t.billed) as delivered,sum(t.reserved) as reserved,
                       sum(case when t.status='FAILED' then 1 else 0 end) as failed,
                       sum(case when exists(select 1 from task_event e where e.tenant=t.tenant and e.task_id=t.id and e.code='MANUAL')
                           then 1 else 0 end) as manual_tasks
                from task t group by t.tenant
            ) t on t.tenant=w.id left join (
                select tenant,sum(case when kind='browser_seconds' then amount else 0 end) as browser_seconds,
                       sum(case when kind='model_input' then amount else 0 end) as model_input,
                       sum(case when kind='model_output' then amount else 0 end) as model_output
                from usage_event group by tenant
            ) u on u.tenant=w.id left join (
                select tenant,sum(input_units) as trial_input,sum(output_units) as trial_output,
                    sum(case when meter_state='UNKNOWN' and started_at<timestampadd(minute,-1,current_timestamp(6)) then 1 else 0 end) as missing
                from model_trial where engine='LIVE' group by tenant
            ) m on m.tenant=w.id left join (
                select tenant,count(*) as missing from research_run where engine='LIVE' and meter_state='UNKNOWN' group by tenant
            ) r on r.tenant=w.id order by w.name
            """);
        if (!includeOperations) rows.forEach(row->row.keySet().removeAll(Set.of("tenant_id","trial_input","trial_output","missing_receipts")));
        return rows;
    }
    @PreAuthorize("@ss.hasPermission('system:tenant-package:query')")
    @GetMapping("/api/platform/packages") Object packages() {
        return s.db.queryForList("select id,name,active,capabilities from tenant_package order by id");
    }
    @PreAuthorize("@ss.hasPermission('system:audit:query')")
    @GetMapping("/api/platform/audit") Object audit() {
        return s.db.queryForList("select * from platform_audit order by id desc limit 100");
    }
    @PreAuthorize("@ss.hasPermission('system:tenant-package:manage')")
    @PutMapping("/api/platform/packages/{id}") void plan(@PathVariable String id,@Valid @RequestBody Plan plan,Principal user) {
        if (!id.matches("[a-z0-9_-]{2,40}") || !Set.of("research","browser","diagnosis","execution","procurement").containsAll(plan.capabilities)
            || (plan.capabilities.contains("browser") && !plan.capabilities.contains("research"))) throw bad("套餐能力组合无效");
        if (plan.capabilities.contains("procurement") && !plan.capabilities.containsAll(Set.of("research","execution")))
            throw bad("采购使用商品档案和逐次审批，请同时开通选品与执行");
        s.scoped("",() -> {
            String capabilities=String.join(",",new TreeSet<>(plan.capabilities));
            var exists=s.db.queryForList("select id from tenant_package where id=? for update",id);
            try {
                if (exists.isEmpty()) s.db.update("insert into tenant_package values (?,?,?,?)",id,plan.name,plan.active,capabilities);
                else s.db.update("update tenant_package set name=?,active=?,capabilities=? where id=?",plan.name,plan.active,capabilities,id);
            } catch (org.springframework.dao.DuplicateKeyException duplicate) { throw conflict("套餐编号或名称已存在"); }
            if (!plan.active || !plan.capabilities.containsAll(Set.of("browser","diagnosis")))
                s.db.update("""
                    update seller_login set state='STOPPED',active=null,finished_at=current_timestamp(6),message='套餐权限已撤回'
                    where active and tenant in (select id from workspace where package_id=?)""",id);
            if (!plan.active)
                s.db.queryForList("""
                    select t.id from system_tenant t join workspace w on t.workspace_id=w.id where w.package_id=?
                    """,Long.class,id).forEach(tokens::revokeTenant);
            s.record("",user.getName(),"packages/"+id,"更新套餐与能力范围"); return null;
        });
    }
    @PreAuthorize("@ss.hasPermission('system:tenant:create')")
    @PostMapping("/api/platform/workspaces") void provision(@Valid @RequestBody Provision form,Principal user) {
        s.scoped(form.id,() -> {
            if (!"ADMIN".equals(form.admin.role)) throw bad("首个成员须为企业管理员");
            if (s.insertOnce("insert into workspace(id,name) values (?,?)",form.id,form.subscription.name)==0)
                throw conflict("企业编号或名称已存在");
            subscribe(form.id,form.subscription);
            tenants.save(form.id,form.subscription.loginName,form.subscription.website,true);
            s.db.update("insert into shop(tenant,id,name,market,source_key,enabled) values (?,?,?,?,?,true)",
                    form.id,"us","美国站 · 商家资料","US",source);
            TenantUtils.execute(tenants.idFor(form.id),form.id,()->{ addMember(form.id,form.admin); return null; });
            s.record(form.id,user.getName(),form.id,"开通企业并创建管理员成员关系");
            return null;
        });
    }
    @PreAuthorize("@ss.hasPermission('system:tenant:update')")
    @PutMapping("/api/platform/workspaces/{id}") void update(@PathVariable String id,@Valid @RequestBody Subscription data,Principal user) {
        s.scoped(id,() -> {
            s.lockWorkspace(id);
            subscribe(id,data);
            tenants.save(id,data.loginName,data.website,false);
            sellerLogin.reconcile();
            if (!Boolean.TRUE.equals(s.db.queryForObject("select available from workspace_access where id=?",Boolean.class,id)))
                tokens.revokeTenant(tenants.idFor(id));
            s.record(id,user.getName(),id,"更新企业订阅与额度");
            return null;
        });
    }
    private void subscribe(String id,Subscription d) {
        if (!Boolean.TRUE.equals(s.one("select active from tenant_package where id=?",d.packageId).get("active")))
            throw bad("所选套餐已停用");
        if (activeMembers(id)>d.memberLimit) throw conflict("当前启用成员数超过拟设置的账号额度");
        s.db.update("""
            update workspace set name=?,package_id=?,active=?,expires_at=?,member_limit=?,quota=?,concurrency=? where id=?
            """,d.name,d.packageId,d.active,d.expiresAt==null?null:java.sql.Timestamp.from(d.expiresAt),d.memberLimit,d.quota,d.concurrency,id);
    }
    private int activeMembers(String id) {
        return s.db.queryForObject("select count(*) from membership where tenant=? and active",Integer.class,id);
    }
    void checkSeat(String id) {
        if (activeMembers(id)>=(int)s.one("select member_limit from workspace where id=?",id).get("member_limit"))
            throw conflict("企业启用账号数已达上限");
    }
    @PreAuthorize("@ss.hasPermission('system:user:create')")
    @PostMapping("/api/w/{tenant}/members") void invite(@PathVariable String tenant,Principal user,@Valid @RequestBody Member member) {
        s.member(tenant,user.getName(),"members",true,() -> {
            s.lockWorkspace(tenant);
            if (!"ADMIN".equals(s.one("select role from membership where tenant=? and login=?",tenant,user.getName()).get("role")))
                throw s.denied(tenant,user.getName(),"members","只有企业管理员可添加成员");
            addMember(tenant,member);
            s.record(tenant,user.getName(),member.login,"添加企业成员 "+member.role); return null;
        });
    }
    record Shop(@NotNull @Pattern(regexp="[a-z0-9_-]{2,40}") String id,@NotBlank @Size(max=80) String name,
                @NotNull @Pattern(regexp="[A-Z]{2}") String market,@NotBlank String timeZone) {}
    record Shops(@NotNull @Size(max=1000) Set<@NotBlank String> shops) {}
    private void admin(String tenant,String actor) {
        s.lockWorkspace(tenant);
        if (!s.rbac.has(tenant,actor,"system:shop:assign") && !s.rbac.has(tenant,actor,"system:shop:manage"))
            throw s.denied(tenant,actor,"shops","没有管理店铺的权限");
    }
    @PreAuthorize("@ss.hasPermission('system:shop:manage')")
    @PostMapping("/api/w/{tenant}/shops") void addShop(@PathVariable String tenant,Principal user,@Valid @RequestBody Shop shop) {
        s.member(tenant,user.getName(),"shops",true,() -> {
            admin(tenant,user.getName());
            try { java.time.ZoneId.of(shop.timeZone); }
            catch (java.time.DateTimeException e) { throw bad("无效的站点时区"); }
            // Uploaded materials work in every shop. A browser source needs an explicit shop mapping.
            if (s.insertOnce("insert into shop(tenant,id,name,market,time_zone,source_key) values (?,?,?,?,?,'')",
                    tenant,shop.id,shop.name,shop.market,shop.timeZone)==0) throw conflict("店铺编号已存在");
            if (!iam.access().admin()) s.db.update("insert into member_shop(tenant,login,shop_id) values(?,?,?)",tenant,user.getName(),shop.id);
            s.record(tenant,user.getName(),shop.id,"添加店铺 "+shop.market); return null;
        });
    }
    private void checkMember(String login) {
        if (!iam.access().admin()) iam.checkTarget(((Number)s.one(
                "select id from system_users where tenant_id=? and username=?",iam.tenant(),login).get("id")).longValue());
    }
    @PreAuthorize("@ss.hasPermission('system:shop:assign')")
    @GetMapping("/api/w/{tenant}/members/{login}/shops") Object shops(@PathVariable String tenant,@PathVariable String login,Principal user) {
        return s.member(tenant,user.getName(),"shops",false,() -> {
            admin(tenant,user.getName());
            checkMember(login);
            return s.db.queryForList("select shop_id from member_shop where tenant=? and login=? order by shop_id",String.class,tenant,login);
        });
    }
    @PreAuthorize("@ss.hasPermission('system:shop:assign')")
    @PutMapping("/api/w/{tenant}/members/{login}/shops") void grants(@PathVariable String tenant,@PathVariable String login,Principal user,@Valid @RequestBody Shops grants) {
        s.member(tenant,user.getName(),"shops",true,() -> {
            admin(tenant,user.getName());
            checkMember(login);
            var member=s.one("select role from membership where tenant=? and login=?",tenant,login);
            if ("ADMIN".equals(member.get("role"))) throw bad("企业管理员负责企业全部店铺");
            for (String shop:grants.shops) s.checkShop(user.getName(),shop);
            s.db.update("update seller_desktop_ticket set ticket_hash='' where tenant=? and actor=?",tenant,login);
            s.db.update("delete from member_shop where tenant=? and login=?",tenant,login);
            for (String shop:grants.shops) s.db.update("insert into member_shop values (?,?,?)",tenant,login,shop);
            s.record(tenant,user.getName(),login,"更新可访问店铺 "+String.join(",",new TreeSet<>(grants.shops))); return null;
        });
    }
    private void addMember(String tenant,Member member) {
        checkSeat(tenant);
        if (member.password==null || member.password.isBlank() || member.password.length()<10 || member.password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>72)
            throw bad("新账号需要至少 10 位初始密码，最多 72 个 UTF-8 字节");
        tenants.createUser(tenants.idFor(tenant),member.login,encoder.encode(member.password),false,member.role);
        if (s.insertOnce("insert into membership(tenant,login,role) values (?,?,?)",tenant,member.login,member.role)==0)
            throw conflict("账号已是该企业成员");
        for (String shop:member.shopIds==null?Set.of("us"):member.shopIds) {
            s.one("select id from shop where tenant=? and id=?",tenant,shop);
            s.db.update("insert into member_shop values (?,?,?)",tenant,member.login,shop);
        }
    }
}
