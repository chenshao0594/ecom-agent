package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import java.security.Principal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import static cn.ecom.pilot.Store.*;

/** Per-order operational notes. Never approves a refund or posts to the seller account. */
@RestController
@RequestMapping("/api/w/{tenant}/shops/{shop}/tiktok/{connection}/analytics")
class IssueFollowup {
    private static final String READ="@ss.hasPermission('ecom:sync:query') and @ss.hasPermission('ecom:sync:performance') and @ss.hasPermission('ecom:sync:reviews')";
    private static final String WRITE=READ+" and @ss.hasPermission('ecom:sync:followup')";
    private final Store s;
    private final ShopAnalytics analytics;
    IssueFollowup(Store s,ShopAnalytics analytics) {this.s=s;this.analytics=analytics;}

    private static final class Timing {
        final Timestamp start=Timestamp.from(Instant.now());
        private final long tick=System.nanoTime();
        long elapsed() {return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-tick);}
    }
    record Open(String metric,int revision,int index,LocalDate due,String note) {}
    enum Action { UPDATE, RESOLVE, REOPEN }
    record Change(int revision,Action action,LocalDate due,String note) {}
    enum Filter { OPEN, OVERDUE, RESOLVED }
    private ShopAnalytics.Bound access(String shop,String connection,String actor,boolean write) {
        var bound=analytics.authorize(actor,shop,connection,ShopAnalytics.Kind.PRODUCTS,false);
        if (!s.rbac.has(s.tenant(),actor,"ecom:sync:reviews") || write && !s.rbac.has(s.tenant(),actor,"ecom:sync:followup"))
            throw s.denied(s.tenant(),actor,shop,"无商品问题复查权限");
        if (write) OperatingPlans.writable(s,shop,actor);
        return bound;
    }
    private static Timestamp validate(String zone,String note,LocalDate due,boolean resolved) {
        if (note==null || note.isBlank() || note.length()>300) throw bad("请填写 1 至 300 字的复查说明");
        if (resolved) {
            if (due!=null) throw bad("完成复查无需再设置日期");
            return null;
        }
        ZoneId tz=ZoneId.of(zone);
        var today=LocalDate.now(tz);
        if (due==null || due.isBefore(today) || due.isAfter(today.plusDays(365))) throw bad("请按店铺时间选择今天至 365 天内的复查日");
        return Timestamp.from(due.plusDays(1).atStartOfDay(tz).toInstant());
    }
    @PostMapping("/{kind}/{product}/insights/follow")
    @PreAuthorize(WRITE)
    Object open(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                @PathVariable String kind,@PathVariable String product,@RequestBody Open input,Principal user) {
        String actor=user.getName();
        var timer=new Timing();
        if (!("PRODUCTS".equals(kind)||"SCORES".equals(kind)) || !product.matches("[0-9]{1,40}")
            || !("ONRR".equals(input.metric)||"NBFR".equals(input.metric)) || input.index<0 || input.revision<1)
            throw bad("请从商品诊断选择问题");
        return s.feature(tenant,actor,shop,true,"diagnosis",()->{
            var bound=access(shop,connection,actor,true);
            Timestamp dueAt=validate(bound.zone(),input.note,input.due,false);
            String source=kind+"_"+input.metric;
            var row=s.one("""
                select report_id,payload from shop_insight where tenant=? and connection_id=? and kind=? and entity_id=? and revision=?
                """,tenant,connection,source,product,input.revision);
            JsonNode report=s.decode(row.get("payload"),new TypeReference<JsonNode>(){});
            JsonNode issue=report.path("issues").path(input.index);
            String order=issue.path("order").asText(""),sku=issue.path("sku").asText("");
            if (order.isEmpty() || sku.isEmpty()) throw bad("缺少订单号或 SKU，无法建立复查");
            String key=id();
            int saved=s.insertOnce("""
                insert into issue_followup(tenant,connection_id,id,revision,product,metric,order_id,sku,issue_value,
                    source_kind,source_revision,report_id,actor,note,resolved,due_on,due_at,action_kind,started_at,elapsed_ms)
                values(?,?,?,1,?,?,?,?,?,?,?,?,?,?,false,?,?,'OPEN',?,?)
                """,tenant,connection,key,product,input.metric,order,sku,issue.path("value").textValue(),
                    source,input.revision,row.get("report_id"),actor,input.note.strip(),input.due,dueAt,timer.start,timer.elapsed());
            if (saved==0) throw conflict("该订单商品已有复查，请在商品问题复查中跟进或重新打开");
            s.record(tenant,actor,key,"创建商品问题复查 "+input.metric);
            return Map.of("id",key,"revision",1);
        });
    }
    @PostMapping("/issues/{id}")
    @PreAuthorize(WRITE)
    Object change(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                  @PathVariable UUID id,@RequestBody Change input,Principal user) {
        String actor=user.getName();
        var timer=new Timing();
        if (input.action==null) throw bad("请选择复查操作");
        return s.feature(tenant,actor,shop,true,"diagnosis",()->{
            var bound=access(shop,connection,actor,true);
            String key=id.toString();
            var old=s.one("""
                select revision,resolved from issue_followup where tenant=? and connection_id=? and id=?
                order by revision desc limit 1""",tenant,connection,key);
            if ((int)old.get("revision")!=input.revision) throw conflict("复查已更新，请刷新后重试");
            if (Boolean.TRUE.equals(old.get("resolved"))!=(input.action==Action.REOPEN))
                throw conflict("复查状态不允许此操作");
            boolean resolved=input.action==Action.RESOLVE;
            Timestamp dueAt=validate(bound.zone(),input.note,input.due,resolved);
            s.db.update("""
                insert into issue_followup(tenant,connection_id,id,revision,product,metric,order_id,sku,issue_value,
                    source_kind,source_revision,report_id,actor,note,resolved,due_on,due_at,action_kind,started_at,elapsed_ms)
                select tenant,connection_id,id,revision+1,product,metric,order_id,sku,issue_value,
                    source_kind,source_revision,report_id,?,?,?,?,?,?,?,?
                from issue_followup where tenant=? and connection_id=? and id=? and revision=?
                """,actor,input.note.strip(),resolved,input.due,dueAt,input.action.name(),timer.start,timer.elapsed(),
                tenant,connection,key,input.revision);
            s.record(tenant,actor,key,"商品问题复查 "+input.action+" v"+(input.revision+1));
            return Map.of("id",key,"revision",input.revision+1);
        });
    }

    static final String LATEST="""
        not exists(select 1 from issue_followup n where n.tenant=f.tenant and n.id=f.id and n.revision>f.revision)
        """;
    static List<Map<String,Object>> pending(Store s,String tenant,String actor) {
        return s.db.queryForList("""
            select c.shop_id,c.source_mode,f.connection_id,count(*) as pending,min(f.due_on) as earliest,
              sum(case when f.due_at<=current_timestamp(6) then 1 else 0 end) as overdue
            from issue_followup f join platform_connection c on c.tenant=f.tenant and c.id=f.connection_id
            where f.tenant=? and not f.resolved and c.shop_id in (
            """+Store.VISIBLE_SHOPS+") and "+LATEST+"""
            group by c.shop_id,c.source_mode,f.connection_id order by earliest,f.connection_id
            """,tenant,tenant,actor);
    }

    @GetMapping("/issues")
    @PreAuthorize(READ)
    Object list(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                @RequestParam(defaultValue="OPEN") Filter filter,@RequestParam(required=false) UUID history,
                @RequestParam(required=false) Integer revision,@RequestParam(defaultValue="0") int offset,Principal user) {
        if (revision!=null && (history==null || revision<1 || offset!=0)) throw bad("请指定复查和版本");
        if (offset<0) throw bad("分页位置无效");
        return s.feature(tenant,user.getName(),shop,false,"diagnosis",()->{
            var bound=access(shop,connection,user.getName(),false);
            var params=new ArrayList<Object>(List.of(tenant,connection));
            String where;
            if (history!=null) {
                where="f.id=?"+(revision==null?"":" and f.revision=?")+" order by f.revision desc";
                params.add(history.toString());
                if (revision!=null) params.add(revision);
            } else {
                where=LATEST+" and "+switch(filter) {
                    case OPEN -> "not f.resolved order by f.due_on,f.created_at desc,f.id";
                    case OVERDUE -> "not f.resolved and f.due_at<=current_timestamp(6) order by f.due_on,f.id";
                    case RESOLVED -> "f.resolved order by f.created_at desc,f.id";
                };
            }
            params.add(offset);
            var rows=s.db.queryForList("""
                select f.id,f.revision,f.product,f.metric,f.order_id,f.sku,f.issue_value,f.source_kind,f.source_revision,
                    f.report_id,f.actor,f.note,f.resolved,f.due_on,f.created_at,f.action_kind,f.elapsed_ms,
                    case when f.due_at<=current_timestamp(6) then 1 else 0 end as overdue
                from issue_followup f where f.tenant=? and f.connection_id=? and
                """+where+" limit 21 offset ?",params.toArray());
            return Map.of("rows",rows.stream().limit(20).toList(),"more",rows.size()>20,
                "today",LocalDate.now(ZoneId.of(bound.zone())));
        });
    }
}
