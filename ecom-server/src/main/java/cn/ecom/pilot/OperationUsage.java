package cn.ecom.pilot;

import java.security.Principal;
import java.util.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/** Read directly from the execution and billing records. Late receipts must not create extra operations. */
@RestController
class OperationUsage {
    private final Store s;
    OperationUsage(Store s) { this.s=s; }

    @PreAuthorize("@ss.hasPermission('ecom:task:query')")
    @GetMapping("/api/w/{tenant}/operations")
    Object workspace(@PathVariable String tenant,Principal user,@RequestParam String shop,
                     @RequestParam(required=false) UUID task,@RequestParam(defaultValue="0") int offset) {
        String actor=user.getName();
        return s.feature(tenant,actor,shop,false,"research",()->{
            s.checkShop(actor,shop);
            if (task!=null) s.checkTask(actor,task.toString());
            return attempts(tenant,actor,shop,task,offset);
        });
    }

    @PreAuthorize("@ss.hasPermission('ecom:sync:query')")
    @GetMapping("/api/w/{tenant}/operations/sync")
    Object sync(@PathVariable String tenant,Principal user,@RequestParam String shop,
                @RequestParam(defaultValue="0") int offset) {
        return s.feature(tenant,user.getName(),shop,false,"diagnosis",()->{
            s.checkShop(user.getName(),shop);
            return page("""
                select r.id as run_id,'SYNC' as step,r.created_at as started_at,r.state as outcome,r.actor as owner_login,
                    timestampdiff(microsecond,r.created_at,r.finished_at)/1000 as elapsed_ms,
                    concat(c.id,'~',r.id) as target,concat('#',r.seq,' · ',c.source_mode) as goal
                from platform_sync r join platform_connection c on c.tenant=r.tenant and c.id=r.connection_id
                where r.tenant=? and c.shop_id=?
                union all
                select b.id,'SETTLEMENT',b.created_at,b.state,b.actor,
                    timestampdiff(microsecond,b.created_at,b.finished_at)/1000,
                    concat(c.id,'~',r.id,'~',b.id),concat(b.business_date,' · #',r.seq)
                from platform_settlement b join platform_sync r on b.tenant=r.tenant and b.run_id=r.id
                join platform_connection c on c.tenant=r.tenant and c.id=r.connection_id
                where b.tenant=? and c.shop_id=? and r.state='SUCCEEDED'
                """,offset,new ArrayList<>(List.of(tenant,shop,tenant,shop)));
        });
    }

    @PreAuthorize("@ss.hasPermission('ecom:sync:query')")
    @GetMapping("/api/w/{tenant}/operations/logins")
    Object logins(@PathVariable String tenant,Principal user,@RequestParam String shop,
                  @RequestParam(defaultValue="0") int offset) {
        return s.feature(tenant,user.getName(),shop,false,"browser",()->{
            s.require(tenant,user.getName(),"diagnosis");
            s.checkShop(user.getName(),shop);
            return page("""
                select id as run_id,'LOGIN' as step,created_at as started_at,state as outcome,actor as owner_login,
                    timestampdiff(microsecond,created_at,finished_at)/1000 as elapsed_ms,
                    concat('login~',id) as target,concat(source_mode,' · ',market) as goal
                from seller_login where tenant=? and shop_id=?
                """,offset,new ArrayList<>(List.of(tenant,shop)));
        });
    }

    @PreAuthorize("@ss.hasPermission('ecom:sync:query')")
    @GetMapping("/api/w/{tenant}/operations/analytics")
    Object analytics(@PathVariable String tenant,Principal user,@RequestParam String shop,
                     @RequestParam(defaultValue="0") int offset) {
        String actor=user.getName();
        return s.feature(tenant,actor,shop,false,"diagnosis",()->{
            s.checkShop(actor,shop);
            var allowed=Arrays.stream(ShopAnalytics.Kind.values())
                    .filter(k->!k.imported() && ShopAnalytics.canView(s,tenant,actor,k)).map(Enum::name).toList();
            if (allowed.isEmpty()) throw s.denied(tenant,actor,shop,"缺少经营数据权限");
            var params=new ArrayList<Object>(List.of(tenant,shop));
            params.addAll(allowed);
            params.add(s.rbac.has(tenant,actor,ShopAnalytics.Kind.REVIEWS.permission));
            params.add(s.rbac.has(tenant,actor,ShopAnalytics.Kind.KEYWORDS.permission));
            params.add(s.rbac.has(tenant,actor,"ecom:sync:returns"));
            return page("""
                select r.id as run_id,a.kind as step,r.started_at,r.elapsed_ms,r.actor as owner_login,
                    case when r.reused then 'REUSED' else 'SUCCEEDED' end as outcome,
                    coalesce(r.insight_revision,a.revision) as revision,r.entity_id,r.metric,
                    concat(c.id,'~',a.kind,'~',a.id,case when r.entity_id is null then ''
                           else concat('~',r.entity_id,'~',r.insight_revision,case when r.metric is null then '' else concat('~',r.metric) end) end) as target,
                    concat(c.source_mode,' · ',a.begins,case when a.begins=a.ends then '' else concat(' 至 ',a.ends) end) as goal
                from shop_analytics_read r join shop_analytics a on a.tenant=r.tenant and a.id=r.report_id
                join platform_connection c on c.tenant=a.tenant and c.id=a.connection_id
                join shop sh on sh.tenant=c.tenant and sh.id=c.shop_id
                where r.tenant=? and c.shop_id=? and a.kind in (%s)
                and (r.entity_id is null or (a.kind in ('PRODUCTS','SCORES') and ?)
                     or (a.kind='VIDEOS' and ? and sh.market='US'))
                and (r.metric is null or r.metric<>'RETURNS' or ?)
                """.formatted(String.join(",",Collections.nCopies(allowed.size(),"?"))),offset,params);
        });
    }

    @PreAuthorize("@ss.hasPermission('ecom:sync:query') and @ss.hasPermission('ecom:sync:performance') and @ss.hasPermission('ecom:sync:reviews')")
    @GetMapping("/api/w/{tenant}/operations/followups")
    Object followups(@PathVariable String tenant,Principal user,@RequestParam String shop,
                     @RequestParam(defaultValue="0") int offset) {
        return s.feature(tenant,user.getName(),shop,false,"diagnosis",()->{
            s.checkShop(user.getName(),shop);
            return page("""
                select concat(f.id,'~',f.revision) as run_id,concat('FOLLOWUP_',f.action_kind) as step,
                       f.started_at,f.elapsed_ms,f.actor as owner_login,'SUCCEEDED' as outcome,f.revision,
                       concat(f.connection_id,'~issues~',f.id,'~',f.revision) as target,
                       concat(c.source_mode,' · 商品 ',f.product,' · ',f.metric) as goal
                from issue_followup f join platform_connection c on c.tenant=f.tenant and c.id=f.connection_id
                where f.tenant=? and c.shop_id=? and f.started_at is not null
                """,offset,new ArrayList<>(List.of(tenant,shop)));
        });
    }

    @PreAuthorize("@ss.hasPermission('ecom:action:query')")
    @GetMapping("/api/w/{tenant}/operations/actions")
    Object actions(@PathVariable String tenant,Principal user,@RequestParam String shop,
                   @RequestParam(defaultValue="0") int offset) {
        String actor=user.getName();
        return s.feature(tenant,actor,shop,false,"execution",()->{
            s.checkShop(actor,shop);
            boolean research=s.entitled(tenant,"research");
            return page("""
                select id as run_id,kind as step,created_at as started_at,state as outcome,requester as owner_login,
                    case when state not in ('PENDING','APPROVED','SENDING','SUBMITTED','UNCERTAIN') then
                    timestampdiff(microsecond,created_at,changed_at)/1000 end as elapsed_ms,
                    id as target,object_id as goal from merchant_action where tenant=? and shop_id=?
                    and (kind='AD_BUDGET' or ?) and (product_id is null or ?) and (kind<>'PURCHASE' or ?)
                    and (kind<>'AD_BUDGET' or product_id is null or ?) and
                """+s.scope(actor,"action","requester"),offset,
                new ArrayList<>(List.of(tenant,shop,research,research,s.entitled(tenant,"procurement"),s.entitled(tenant,"diagnosis"))));
        });
    }

    @PreAuthorize("@ss.hasPermission('system:usage:query')")
    @GetMapping("/api/platform/usage/{tenant}/operations")
    Object platform(@PathVariable String tenant,@RequestParam(defaultValue="0") int offset) {
        // Enterprise goals, user names, reports and uploads remain behind enterprise permissions.
        return attempts(tenant,null,null,null,offset);
    }

    @PreAuthorize("@ss.hasPermission('system:usage:configure') and @ss.hasPermission('system:usage:query')")
    @GetMapping("/api/platform/usage/{tenant}/operations/trials")
    Object trials(@PathVariable String tenant,@RequestParam(defaultValue="0") int offset,
                  @RequestParam(defaultValue="false") boolean missing) {
        return page("""
            select t.run_id,t.engine,t.started_at,t.elapsed_ms,t.input_units,t.output_units,
                t.revision,t.meter_state,t.meter_state as outcome,t.actor as owner_login,'TRIAL' as step,
                case when t.sample_id is null then '固定标注集' else concat('企业标注集 ',substring(i.digest,1,10)) end as goal
            from model_trial t left join industry_sample i on i.tenant=t.tenant and i.id=t.sample_id
            where t.tenant=?
            """+(missing?" and "+ModelCapacity.MISSING_TRIAL:""),offset,new ArrayList<>(List.of(tenant)));
    }

    @PreAuthorize("@ss.hasPermission('system:usage:configure') and @ss.hasPermission('system:usage:query')")
    @GetMapping("/api/platform/usage/{tenant}/operations/trials/{id}")
    Object trial(@PathVariable String tenant,@PathVariable UUID id) {
        var row=s.one("select result,cost,meter_state from model_trial where tenant=? and run_id=?",tenant,id.toString());
        if (row.get("result")!=null) row.put("result",s.decode(row.get("result"),
                new com.fasterxml.jackson.core.type.TypeReference<com.fasterxml.jackson.databind.JsonNode>(){}));
        return row;
    }

    Object attempts(String tenant,String actor,String shop,UUID task,int offset) {
        var args=new ArrayList<Object>();
        args.add(tenant);
        String select=actor==null?"null as goal,null as owner_login":"t.goal,t.owner_login";
        String scope="";
        if (actor!=null) {
            scope=" and t.shop_id=? and "+s.scope(actor,"task","t.owner_login");
            args.add(shop);
            if (task!=null) { scope+=" and t.id=?"; args.add(task.toString()); }
        }
        String query="""
            select a.task_id,a.run_id,coalesce(a.step,case when r.run_id is not null or mi.amount is not null or mo.amount is not null then 'RESEARCH'
                        when u.amount is not null then 'BROWSER' else 'LEGACY' end) as step,
                coalesce(a.started_at,r.started_at) as started_at,coalesce(a.elapsed_ms,r.elapsed_ms) as elapsed_ms,
                coalesce(a.outcome,r.outcome) as outcome,r.engine,r.revision,r.meter_state,coalesce(r.input_units,mi.amount) as input_units,coalesce(r.output_units,mo.amount) as output_units,
                u.amount as browser_seconds,
            """+select+"""
             from attempt a join task t on t.tenant=a.tenant and t.id=a.task_id
             left join research_run r on r.tenant=a.tenant and r.task_id=a.task_id and r.run_id=a.run_id
             left join usage_event u on u.tenant=a.tenant and u.task_id=a.task_id and u.run_id=a.run_id and u.kind='browser_seconds'
             left join usage_event mi on mi.tenant=a.tenant and mi.task_id=a.task_id and mi.run_id=a.run_id and mi.kind='model_input'
             left join usage_event mo on mo.tenant=a.tenant and mo.task_id=a.task_id and mo.run_id=a.run_id and mo.kind='model_output'
             where a.tenant=?
            """+scope;
        return page(query,offset,args);
    }
    private Object page(String query,int offset,List<Object> args) {
        if (offset<0) throw Store.bad("分页位置无效");
        args.add(offset);
        var rows=s.db.queryForList("select * from ("+query+") operations order by started_at desc,run_id desc limit 21 offset ?",args.toArray());
        return Map.of("rows",rows.stream().limit(20).toList(),"more",rows.size()>20);
    }
}
