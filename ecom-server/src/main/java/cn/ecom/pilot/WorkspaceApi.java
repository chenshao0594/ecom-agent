package cn.ecom.pilot;

import org.springframework.security.access.prepost.PreAuthorize;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.*;
import java.util.*;

@RestController
@RequestMapping("/api/w/{tenant}")
class WorkspaceApi {
    private final Store s;
    private final Tasks tasks;
    private final Materials materials;
    private final MaterialArchive archive;
    private final Operations ops;
    private final Workers workers;
    private final DailyBriefs briefs;
    private final SalesLedger ledger;
    private final Tenancy tenancy;
    private final OAuth2TokenService tokens;
    private final SellerLogin sellerLogin;
    WorkspaceApi(Store s,Tasks tasks,Materials materials,Operations ops,Workers workers,Tenancy tenancy,DailyBriefs briefs,SalesLedger ledger,SellerLogin sellerLogin,OAuth2TokenService tokens,MaterialArchive archive) {
        this.archive=archive;
        this.tokens=tokens;
        this.sellerLogin=sellerLogin;
        this.briefs=briefs; this.ledger=ledger;
        this.s=s; this.tasks=tasks; this.materials=materials; this.ops=ops; this.workers=workers; this.tenancy=tenancy;
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/overview") Object overview(@PathVariable String tenant,Principal user) {
        String actor=user.getName();
        return s.member(tenant,actor,"overview",false,() -> {
            var grant=s.rbac.access(tenant,actor);
            if (grant.permissions().isEmpty()) throw s.denied(tenant,actor,"overview","当前账号未获授权");
            boolean task=grant.has("ecom:task:query"), product=grant.has("ecom:product:query");
            boolean sync=grant.has("ecom:sync:query"),actions=grant.has("ecom:action:query");
            var result=new LinkedHashMap<String,Object>(Map.of(
                "shops",s.db.queryForList("select id,name,market,source_key,enabled,time_zone,daily_owner from shop where tenant=? and id in ("
                        +Store.VISIBLE_SHOPS+") order by id",tenant,tenant,actor),
                "usage",s.one("""
                    select w.quota,w.concurrency,coalesce(sum(t.reserved),0) as reserved,coalesce(sum(t.billed),0) as billed
                    from workspace w left join task t on t.tenant=w.id where w.id=? group by w.id,w.quota,w.concurrency""",tenant),
                "resources",task?s.db.queryForList("select u.kind,sum(u.amount) as amount from usage_event u join task t on t.tenant=u.tenant "
                        +"and t.id=u.task_id where u.tenant=? and "+s.scope(actor,"task","t.owner_login")+" and t.shop_id in ("+Store.VISIBLE_SHOPS+") group by u.kind",tenant,tenant,actor):List.of(),
                "actionInbox",actions?s.db.queryForList("""
                    select id,shop_id,kind,object_id,state,reason from merchant_action where tenant=? and shop_id in (
                    """+Store.VISIBLE_SHOPS+"""
                    ) and (product_id is null or ?) and (kind<>'PURCHASE' or ?) and state in ('PENDING','APPROVED','SUBMITTED','UNCERTAIN')
                    and (kind<>'AD_BUDGET' or product_id is null or ?)
                    and (requester=? or approver=? or ?)
                    """+" and "+s.scope(actor,"action","requester")+"""

                    order by case when state='UNCERTAIN' then 0 else 1 end,seq desc limit 100
                    """,tenant,tenant,actor,s.entitled(tenant,"research"),s.entitled(tenant,"procurement"),s.entitled(tenant,"diagnosis"),actor,actor,grant.has("ecom:action:approve")):List.of(),
                "syncAlerts",Map.of(
                    "issues",sync && grant.has("ecom:sync:performance") && grant.has("ecom:sync:reviews") && s.entitled(tenant,"diagnosis")
                        ?IssueFollowup.pending(s,tenant,actor):List.of(),
                    "payouts",sync && grant.has("ecom:sync:payout") && grant.has("ecom:material:query") && s.entitled(tenant,"diagnosis")
                        ?PayoutChecks.pending(s,tenant,actor):List.of(),
                    "ads",sync && grant.has("ecom:sync:ads") && s.entitled(tenant,"diagnosis")?s.db.queryForList("""
                        select id,shop_id,source_mode,ads_error from platform_connection
                        where tenant=? and enabled and ads_error is not null and shop_id in (
                        """+Store.VISIBLE_SHOPS+")",tenant,tenant,actor):List.of()),
                "settlementChecks",sync?s.db.queryForList("""
                    with latest as (
                      select c.shop_id,c.source_mode,c.id as connection_id,b.tenant,b.run_id,b.id,b.business_date,
                             row_number() over(partition by c.id,b.business_date order by b.seq desc) as pos
                      from platform_connection c join platform_sync r on r.tenant=c.tenant and r.connection_id=c.id
                      join platform_settlement b on b.tenant=r.tenant and b.run_id=r.id
                      where c.tenant=? and c.enabled and b.state='SUCCEEDED' and b.book_id is not null and c.shop_id in (
                    """+Store.VISIBLE_SHOPS+"""
                    ))
                    select b.shop_id,b.connection_id,b.source_mode,b.run_id,b.id,b.business_date,count(*) as pending
                    from latest b join settlement_line l on l.tenant=b.tenant and l.batch_id=b.id
                    where b.pos=1 and l.result<>'MATCH' and coalesce((select v.state from settlement_review v
                    where v.tenant=l.tenant and v.batch_id=l.batch_id and v.order_id=l.order_id
                    order by v.revision desc limit 1),'OPEN')<>'REVIEWED'
                    group by b.shop_id,b.connection_id,b.source_mode,b.run_id,b.id,b.business_date order by b.business_date desc limit 100
                    """,tenant,tenant,actor):List.of(),
                "platformChecks",sync?s.db.queryForList("""
                    with reports as (
                      select c.shop_id,c.source_mode,c.id as connection_id,p.tenant,p.id,p.created_at,
                      row_number() over(partition by c.id order by r.seq desc,p.created_at desc,p.id desc) as pos
                      from platform_connection c join platform_sync r on r.tenant=c.tenant and r.connection_id=c.id
                      join platform_recon p on p.tenant=r.tenant and p.run_id=r.id where c.tenant=? and c.enabled and c.shop_id in (
                    """+Store.VISIBLE_SHOPS+"""
                    ))
                    select p.shop_id,p.connection_id,p.source_mode,p.created_at,count(*) as pending from reports p
                    join platform_difference d on d.tenant=p.tenant and d.report_id=p.id and d.result<>'MATCH'
                    where p.pos=1 and coalesce((select v.state from platform_review v where v.tenant=d.tenant and v.report_id=d.report_id
                    and v.line_no=d.line_no order by v.revision desc limit 1),'OPEN')<>'REVIEWED'
                    group by p.shop_id,p.connection_id,p.source_mode,p.created_at order by p.created_at desc
                    """,tenant,tenant,actor):List.of(),
                "trialAlerts",product && grant.has("ecom:diagnosis:query")?s.db.queryForList(
                        "select r.id,r.product_id,r.owner_login,r.checked_at,r.tracking,p.sku,p.shop_id from review r join product p "
                        +"on p.tenant=r.tenant and p.id=r.product_id where r.tenant=? and r.alerting and p.task_id in (select src.id from task src where src.tenant=p.tenant and "+s.scope(actor,"product","src.owner_login")+") and p.shop_id in ("
                        +Store.VISIBLE_SHOPS+") order by r.checked_at desc limit 50",tenant,tenant,actor).stream().map(row -> {
                            row.put("tracking",s.decode(row.get("tracking"),new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}));
                            return row;
                        }).toList():List.of(),
                "materials",grant.has("ecom:material:query")?s.db.queryForList("select id,kind,shop_id,filename,created_at,row_count as count,archive_version,verified_at,case when archive_store is null then 0 else 1 end as archived,archive_pending from material where tenant=? and "+s.scope(actor,"material","created_by")+" and shop_id in ("
                        +Store.VISIBLE_SHOPS+") and ((kind in ('SALES','OBSERVATION','ORDER_BOOK','STOCK_BOOK','SETTLEMENT_BOOK','PERFORMANCE','PAYOUT_BOOK','BANK_BOOK') and ?) or (kind not in ('SALES','OBSERVATION','ORDER_BOOK','STOCK_BOOK','SETTLEMENT_BOOK','PERFORMANCE','PAYOUT_BOOK','BANK_BOOK') and ?)) "
                        +"and (kind not in ('PAYOUT_BOOK','BANK_BOOK') or ?) order by created_at desc",
                        tenant,tenant,actor,s.entitled(tenant,"diagnosis"),s.entitled(tenant,"research"),grant.has("ecom:sync:payout")):List.of(),
                "tasks",task?s.db.queryForList("select "+Tasks.SUMMARY+" from task where tenant=? and "+s.scope(actor,"task","owner_login")+" and shop_id in ("
                        +Store.VISIBLE_SHOPS+") order by created_at desc limit 150",tenant,tenant,actor):List.of()));
            result.put("archiveEnabled",archive.enabled() && grant.has("ecom:material:download") && grant.has("ecom:material:create") && grant.has("ecom:material:query"));
            return result;
        });
    }
    private void checkTask(String tenant,String actor,String id) {
        s.checkTask(actor,id);
    }
    private void checkBookAccess(String tenant,String actor,String kind) {
        if (("BANK_BOOK".equals(kind) || "PAYOUT_BOOK".equals(kind)) && !s.rbac.has(tenant,actor,"ecom:sync:payout"))
            throw s.denied(tenant,actor,"materials","缺少打款与到账核对权限");
    }
    @PreAuthorize("@ss.hasPermission('ecom:material:create')")
    @PostMapping("/materials") Object upload(@PathVariable String tenant,Principal user,@RequestParam String kind,
                                             @RequestParam String shop,@RequestParam MultipartFile file) {
        var result=s.feature(tenant,user.getName(),"materials",true,Materials.BUSINESS.contains(kind)?"diagnosis":"research",() -> {
            s.checkShop(user.getName(),shop);
            checkBookAccess(tenant,user.getName(),kind);
            boolean large=file.getSize()>1048576;
            if (large && (!archive.enabled() || !s.rbac.has(tenant,user.getName(),"ecom:material:download")
                    || !s.rbac.has(tenant,user.getName(),"ecom:material:query"))) throw Store.bad("超过 1 MB 的资料需启用归档并拥有资料查询、下载权限");
            return materials.upload(tenant,shop,kind,file,user.getName());
        });
        if (file.getSize()<=1048576 || Boolean.TRUE.equals(result.get("duplicate"))) return result;
        var out=new LinkedHashMap<>(result);
        try {
            archive.handle(tenant,user.getName(),(String)result.get("id"),"archive",0);
            out.put("archived",true);
        } catch (org.springframework.web.server.ResponseStatusException failure) {
            // The import already committed. Keep the original and surface a manual retry instead of reporting data loss.
            out.put("archivePending",true);
        }
        return out;
    }
    @PreAuthorize("@ss.hasPermission('ecom:material:download')")
    @GetMapping("/materials/{id}/file") ResponseEntity<byte[]> download(@PathVariable String tenant,Principal user,@PathVariable String id) {
        var file=archive.handle(tenant,user.getName(),id,"download",0);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment().filename(file.name(),StandardCharsets.UTF_8).build().toString())
                .body(file.content());
    }
    @PreAuthorize("@ss.hasPermission('ecom:material:download') and @ss.hasPermission('ecom:material:query') and @ss.hasPermission('ecom:material:create')")
    @PostMapping("/materials/{id}/{action:archive|verify|restore}")
    void manageOriginal(@PathVariable String tenant,Principal user,@PathVariable String id,@PathVariable String action,
                        @RequestParam int version) {
        archive.handle(tenant,user.getName(),id,action,version);
    }
    @PreAuthorize("@ss.hasPermission('ecom:task:create')")
    @PostMapping("/tasks") Object create(@PathVariable String tenant,Principal user,@Valid @RequestBody Tasks.Request request) {
        return s.feature(tenant,user.getName(),"tasks",true,"research",() -> {
            if (request.usePage()) s.require(tenant,user.getName(),"browser");
            return tasks.create(tenant,user.getName(),request);
        });
    }
    @PreAuthorize("@ss.hasPermission('ecom:task:query')")
    @GetMapping("/tasks/{id}") Object snapshot(@PathVariable String tenant,Principal user,@PathVariable String id) {
        return s.feature(tenant,user.getName(),id,false,"research",() -> { checkTask(tenant,user.getName(),id); return tasks.snapshot(id); });
    }
    @PutMapping("/tasks/{id}/grades/{line}")
    @PreAuthorize("@ss.hasPermission('ecom:task:grade') and @ss.hasPermission('ecom:task:query')")
    void grade(@PathVariable String tenant,Principal user,@PathVariable String id,@PathVariable int line,@Valid @RequestBody Tasks.Grade grade) {
        s.feature(tenant,user.getName(),id,true,"research",()->{
            checkTask(tenant,user.getName(),id);
            tasks.grade(id,line,user.getName(),grade);
            return null;
        });
    }
    @PreAuthorize("@ss.hasPermission('ecom:task:update')")
    @PostMapping("/tasks/{id}/{action}") Object action(@PathVariable String tenant,Principal user,@PathVariable String id,
                                                       @PathVariable String action,@RequestBody(required=false) Tasks.Inputs inputs) {
        return s.feature(tenant,user.getName(),id,true,"research",() -> { checkTask(tenant,user.getName(),id); return tasks.action(tenant,id,action,user.getName(),inputs); });
    }
    @PreAuthorize("#control ? @ss.hasPermission('ecom:task:update') : @ss.hasPermission('ecom:task:query')")
    @PostMapping("/tasks/{id}/browser-ticket") Object ticket(@PathVariable String tenant,Principal user,@PathVariable String id,
                                                             @RequestParam(defaultValue="false") boolean control,@AuthenticationPrincipal LoginUser identity) {
        return s.member(tenant,user.getName(),id,control,() -> {
            s.checkTask(user.getName(),id);
            return workers.issue(tenant,id,user.getName(),control,identity.sessionHash());
        });
    }
    @PreAuthorize("@ss.hasPermission('ecom:task:query')")
    @GetMapping(value="/tasks/{id}/events",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter events(@PathVariable String tenant,Principal user,@AuthenticationPrincipal LoginUser session,@PathVariable String id,
                      @RequestHeader(value="Last-Event-ID",required=false) Long last,@RequestParam(defaultValue="0") long after) {
        String actor=user.getName();
        s.feature(tenant,actor,id,false,"research",() -> { checkTask(tenant,actor,id); return null; });
        var stream=new SseEmitter(30000L);
        Thread.startVirtualThread(() -> {
            long cursor=Math.max(after,last==null?0:last);
            try {
                for (int poll=0;poll<24;poll++) {
                    if (!s.sessionAlive(tenant,actor,session.sessionHash()) || !s.rbac.has(tenant,actor,"ecom:task:query")) break;
                    final long offset=cursor;
                    var rows=s.feature(tenant,actor,id,false,"research",() -> { checkTask(tenant,actor,id); return s.db.queryForList("""
                        select seq,code,message from task_event where tenant=? and task_id=? and seq>? order by seq limit 100
                        """,tenant,id,offset); });
                    if (rows.isEmpty() && poll%8==0) stream.send(SseEmitter.event().comment("heartbeat"));
                    for (var row:rows) {
                        cursor=((Number)row.get("seq")).longValue();
                        stream.send(SseEmitter.event().id(Long.toString(cursor)).reconnectTime(1200).data(row));
                    }
                    Thread.sleep(900);
                }
                stream.complete();
            } catch (Exception e) { stream.complete(); }
        });
        return stream;
    }
    @PreAuthorize("@ss.hasPermission('ecom:product:query')")
    @GetMapping("/products") Object products(@PathVariable String tenant,Principal user) {
        return s.feature(tenant,user.getName(),"products",false,"research",() -> ops.products(user.getName()));
    }
    @PreAuthorize("@ss.hasPermission('ecom:product:update')")
    @PutMapping("/products/{id}/draft") void draft(@PathVariable String tenant,Principal user,@PathVariable String id,@Valid @RequestBody Operations.Draft draft) {
        s.feature(tenant,user.getName(),id,true,"research",() -> { ops.draft(user.getName(),id,draft); return null; });
    }
    @PreAuthorize("#request.method == 'PUT' ? @ss.hasPermission('ecom:product:update') : @ss.hasPermission('ecom:product:query')")
    @RequestMapping(value="/products/{id}/listing",method={RequestMethod.POST,RequestMethod.PUT})
    Object listing(@PathVariable String tenant,Principal user,@PathVariable String id,@Valid @RequestBody Listing.Request input,
                   jakarta.servlet.http.HttpServletRequest request) {
        boolean save="PUT".equals(request.getMethod());
        return s.feature(tenant,user.getName(),id,save,"research",() -> ops.listing(user.getName(),id,input,save));
    }
    @PreAuthorize("#request.method == 'PUT' ? @ss.hasPermission('ecom:product:price') : @ss.hasPermission('ecom:product:query')")
    @RequestMapping(value="/products/{id}/pricing",method={RequestMethod.POST,RequestMethod.PUT})
    Object price(@PathVariable String tenant,Principal user,@PathVariable String id,@Valid @RequestBody Operations.Price input,
                 jakarta.servlet.http.HttpServletRequest request) {
        boolean save="PUT".equals(request.getMethod());
        return s.feature(tenant,user.getName(),id,save,"research",() -> ops.price(user.getName(),id,input,save));
    }
    @PreAuthorize("@ss.hasPermission('ecom:product:review')")
    @PostMapping("/products/{id}/reviews") void review(@PathVariable String tenant,Principal user,@PathVariable String id,@Valid @RequestBody Operations.Review review) {
        s.feature(tenant,user.getName(),id,true,"research",() -> {
            s.require(tenant,user.getName(),"diagnosis"); ops.review(tenant,id,user.getName(),review); return null;
        });
    }
    @PreAuthorize("@ss.hasPermission('ecom:diagnosis:query')")
    @GetMapping("/diagnosis") Object diagnosis(@PathVariable String tenant,Principal user,@RequestParam String shop,
                                              @RequestParam LocalDate from,@RequestParam LocalDate to,@RequestParam(required=false) Instant asOf) {
        return s.feature(tenant,user.getName(),"diagnosis",false,"diagnosis",() -> { s.checkShop(user.getName(),shop); return ledger.metrics(shop,"",asOf==null?Instant.now():asOf,from,to); });
    }
    record Access(boolean enabled) {}
    @PreAuthorize("@ss.hasPermission('ecom:diagnosis:query')")
    @GetMapping("/shops/{shop}/daily") Object daily(@PathVariable String tenant,Principal user,@PathVariable String shop) {
        return s.feature(tenant,user.getName(),shop,false,"diagnosis",() -> {
            s.checkShop(user.getName(),shop);
            var rows=s.db.queryForList("select business_date,known_at,metrics from daily_report where tenant=? and shop_id=? order by business_date desc limit 14",tenant,shop);
            for (var row:rows) row.put("metrics",s.decode(row.get("metrics"),new com.fasterxml.jackson.core.type.TypeReference<List<Map<String,Object>>>(){}));
            return rows;
        });
    }
    @PreAuthorize("#request.method == 'POST' ? @ss.hasPermission('ecom:diagnosis:generate') : @ss.hasPermission('ecom:diagnosis:query')")
    @RequestMapping(value="/shops/{shop}/briefs",method={RequestMethod.GET,RequestMethod.POST})
    Object briefs(@PathVariable String tenant,Principal user,@PathVariable String shop,@RequestParam(required=false) LocalDate day,
                  jakarta.servlet.http.HttpServletRequest request) {
        boolean generate="POST".equals(request.getMethod());
        return s.feature(tenant,user.getName(),shop,generate,"diagnosis",() -> {
            s.checkShop(user.getName(),shop);
            var sh=s.one("select enabled,time_zone,daily_owner from shop where tenant=? and id=?",tenant,shop);
            var yesterday=briefs.yesterday(sh);
            var date=day==null?yesterday:day;
            if (generate) {
                if (!Boolean.TRUE.equals(sh.get("enabled"))) throw Store.conflict("店铺已停用");
                if (date.isAfter(yesterday)) throw Store.bad("请选择店铺时区内已结束的经营日");
                String owner=(String)sh.get("daily_owner");
                boolean eligible=owner!=null && s.hasShop(owner,shop) && s.rbac.has(tenant,owner,"ecom:diagnosis:update");
                briefs.generate(shop,date,eligible?owner:user.getName());
            }
            return Map.of("date",date,"versions",briefs.read(shop,date));
        });
    }
    @PreAuthorize("@ss.hasPermission('ecom:diagnosis:update')")
    @PutMapping("/shops/{shop}/briefs/{brief}/actions/{index}") void decide(@PathVariable String tenant,Principal user,@PathVariable String shop,
                @PathVariable String brief,@PathVariable int index,@Valid @RequestBody DailyBriefs.Decision input) {
        s.feature(tenant,user.getName(),brief,true,"diagnosis",() -> {
            s.checkShop(user.getName(),shop);
            if (!Boolean.TRUE.equals(s.one("select enabled from shop where tenant=? and id=?",tenant,shop).get("enabled"))) throw Store.conflict("店铺已停用");
            briefs.decide(shop,brief,index,user.getName(),input); return null;
        });
    }
    @PreAuthorize("@ss.hasPermission('system:user:query')")
    @GetMapping("/members") Object members(@PathVariable String tenant,Principal user) {
        return s.member(tenant,user.getName(),"members",false,() -> s.db.queryForList(
                """
                select m.login,m.role,m.active,u.id as user_id,u.last_login_time from membership m
                join system_tenant t on t.workspace_id=m.tenant join system_users u on u.tenant_id=t.id and u.username=m.login
                where m.tenant=? and not u.deleted order by m.login""",tenant));
    }
    @PreAuthorize("#resource == 'members' ? @ss.hasPermission('system:user:update') : @ss.hasPermission('system:shop:manage')")
    @PutMapping("/access/{resource}/{id}") void access(@PathVariable String tenant,Principal user,@PathVariable String resource,
                                                       @PathVariable String id,@RequestBody Access body) {
        s.member(tenant,user.getName(),id,true,() -> {
            s.lockWorkspace(tenant);
            if (resource.equals("members")) {
                if (!s.rbac.access(tenant,user.getName()).admin())
                    throw s.denied(tenant,user.getName(),id,"只有企业管理员可变更成员授权");
            } else s.checkShop(user.getName(),id);
            int count=switch(resource) {
                case "shops" -> s.db.update("update shop set enabled=? where tenant=? and id=?",body.enabled,tenant,id);
                case "daily" -> {
                    s.require(tenant,user.getName(),"diagnosis");
                    yield s.db.update("update shop set daily_owner=? where tenant=? and id=?",body.enabled?user.getName():null,tenant,id);
                }
                case "members" -> {
                    if (user.getName().equals(id)) throw Store.bad("不能停用自己的管理员身份");
                    if (body.enabled && !Boolean.TRUE.equals(s.one("select active from membership where tenant=? and login=?",tenant,id).get("active")))
                        tenancy.checkSeat(tenant);
                    if (s.db.update("""
                        update system_users set status=? where tenant_id=(select id from system_tenant where workspace_id=?)
                        and username=? and not deleted""",body.enabled?0:1,tenant,id)!=1) throw Store.bad("成员不存在");
                    yield s.db.update("update membership set active=? where tenant=? and login=?",body.enabled,tenant,id);
                }
                default -> throw Store.bad("无效的授权资源");
            };
            if (count==0) throw Store.bad("授权资源不存在");
            if (!body.enabled && !resource.equals("daily")) {
                if (resource.equals("members")) {
                    var userRow=s.one("""
                        select u.tenant_id,u.id from system_users u join system_tenant t on t.id=u.tenant_id
                        where t.workspace_id=? and u.username=?""",tenant,id);
                    tokens.revokeUser(((Number)userRow.get("tenant_id")).longValue(),((Number)userRow.get("id")).longValue());
                }
                sellerLogin.reconcile();
            }
            s.record(tenant,user.getName(),resource+"/"+id,body.enabled?"启用授权":"停用授权");
            return null;
        });
    }
}
