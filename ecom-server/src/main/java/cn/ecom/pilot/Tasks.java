package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import jakarta.validation.constraints.*;
import org.springframework.stereotype.Service;
import java.sql.Timestamp;
import java.math.BigDecimal;
import java.time.ZoneOffset;
import java.time.Instant;
import java.util.*;
import static cn.ecom.pilot.Store.*;

@Service
class Tasks {
    record Request(@NotNull UUID requestId,@NotBlank @Size(max=1200) String goal,@NotBlank String shop,
                   @Min(1) @Max(3) int wanted,String quoteId,String evidenceId,boolean usePage,boolean manualReview,
                   @PositiveOrZero @Digits(integer=10,fraction=6) BigDecimal capitalLimit,String budgetCurrency) {
        Request(UUID requestId,String goal,String shop,int wanted,String quoteId,String evidenceId,boolean usePage,boolean manualReview) {
            this(requestId,goal,shop,wanted,quoteId,evidenceId,usePage,manualReview,null,null);
        }
    }
    record Inputs(String quoteId,String evidenceId,Boolean usePage,Boolean manualReview) {}
    record Pick(int line,@NotBlank @Size(max=600) String reason) {}
    record Result(@NotBlank @Size(max=100) String method,@NotNull @Size(max=3) List<@jakarta.validation.Valid Pick> picks) {}
    record Job(String tenant,String task,String run,String phase,String goal,int wanted,Research.Dossier dossier) {}
    static final Set<String> FINAL=Set.of("DELIVERED","CANCELLED","FAILED");
    static final Set<String> ACTIVE=Set.of("RUNNING","WAITING_REVIEW","MANUAL","VERIFYING");
    static final String SUMMARY="id,owner_login,goal,shop_id,market,wanted,status,message,reserved,billed,attempts,created_at,updated_at";
    private final Store s;
    private final Materials materials;
    private final Research research;
    private final ResearchBudget budget;
    Tasks(Store s,Materials materials,Research research,ResearchBudget budget) { this.budget=budget; this.s=s; this.materials=materials; this.research=research; }
    private Map<String,Object> locked(String id) { return s.one("select * from task where tenant=? and id=? for update",s.tenant(),id); }
    void event(String tenant,String task,String code,String message) {
        s.db.update("insert into task_event(tenant,task_id,code,message) values (?,?,?,?)",tenant,task,code,message);
    }
    Map<String,Object> create(String tenant,String actor,Request r) {
        s.lockWorkspace(tenant);
        s.checkShop(actor,r.shop);
        var existing=s.db.queryForList("select id from task where tenant=? and owner_login=? and request_id=?",String.class,tenant,actor,r.requestId.toString());
        if (!existing.isEmpty()) {
            var prior=snapshot(existing.getFirst());
            s.checkShop(actor,(String)prior.get("shop_id"));
            return prior;
        }
        var shop=s.one("select * from shop where tenant=? and id=?",tenant,r.shop);
        if (!Boolean.TRUE.equals(shop.get("enabled"))) throw conflict("店铺授权已撤销");
        s.checkMaterial(actor,r.quoteId); s.checkMaterial(actor,r.evidenceId);
        materials.rows(r.quoteId,"QUOTE",r.shop); materials.rows(r.evidenceId,"EVIDENCE",r.shop);
        if (r.usePage && Objects.toString(shop.get("source_key"),"").isBlank()) throw bad("此店铺未配置网页来源");
        if ((r.capitalLimit==null)!=(r.budgetCurrency==null)) throw bad("请同时填写首批资金上限和预算币种");
        if (r.budgetCurrency!=null) {
            try { Currency.getInstance(r.budgetCurrency); } catch (IllegalArgumentException e) { throw bad("预算币种无效"); }
        }
        String task=id();
        s.db.update("""
                insert into task(tenant,id,owner_login,request_id,goal,shop_id,market,wanted,quote_id,evidence_id,
                use_page,manual_review,capital_limit,budget_currency,strategy_snapshot,status,message,reserved) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'WAITING_INPUT','',0)
                """,tenant,task,actor,r.requestId.toString(),r.goal.strip(),r.shop,shop.get("market"),r.wanted,r.quoteId,r.evidenceId,
                r.usePage,r.usePage && r.manualReview,r.capitalLimit,r.budgetCurrency,OperatingPlans.snapshot(s,r.shop));
        enqueue(tenant,locked(task));
        return snapshot(task);
    }
    private void enqueue(String tenant,Map<String,Object> t) {
        String task=(String)t.get("id");
        String issue=permissionIssue(tenant,t);
        if (issue!=null) { hold(tenant,task,"PAUSED",issue); return; }
        if (t.get("quote_id")==null || (t.get("evidence_id")==null && !Boolean.TRUE.equals(t.get("use_page")))) {
            hold(tenant,task,"WAITING_INPUT","请补充有效的供应商报价和市场证据，市场证据也可来自授权资料页"); return;
        }
        var allowance=s.one("""
            select w.quota-coalesce(sum(t.billed+t.reserved),0) as credit,
                   w.concurrency-coalesce(sum(t.reserved),0)-(select count(*) from seller_login l where l.tenant=w.id and l.active) as slots
            from workspace w left join task t on t.tenant=w.id where w.id=? group by w.id,w.quota,w.concurrency
            """,tenant);
        if (((Number)allowance.get("credit")).longValue()<1 || ((Number)allowance.get("slots")).longValue()<1) {
            hold(tenant,task,"PAUSED","企业任务额度或并发名额不足，可在释放额度后恢复"); return;
        }
        s.db.update("""
            update task set status='QUEUED',message='任务已排队',model_wait_since=null,reserved=1,attempts=0,run_id=null,controller=null,
                next_at=current_timestamp(6),updated_at=current_timestamp(6) where tenant=? and id=?
            """,tenant,task);
        event(tenant,task,"QUEUED","已确认资料、店铺范围和企业额度");
    }
    private String permissionIssue(String tenant,Map<String,Object> t) {
        boolean ok=Boolean.TRUE.equals(s.db.queryForObject("""
            select exists(select 1 from workspace_access w join membership m on m.tenant=w.id
                join shop sh on sh.tenant=w.id where w.id=? and w.available and locate(',research,',concat(',',w.capabilities,','))>0
                and (not ? or locate(',browser,',concat(',',w.capabilities,','))>0)
                and m.login=? and m.active and m.role in ('ADMIN','OPERATOR') and sh.id=? and sh.enabled and sh.market=?)
            """,Boolean.class,tenant,t.get("use_page"),t.get("owner_login"),t.get("shop_id"),t.get("market")));
        if (!ok || !s.rbac.has(tenant,(String)t.get("owner_login"),"ecom:task:create") || !s.hasShop((String)t.get("owner_login"),(String)t.get("shop_id"))) return "发起人的成员权限、店铺授权或套餐能力已失效";
        String owner=(String)t.get("owner_login");
        int needed=(t.get("quote_id")==null?0:1)+(t.get("evidence_id")==null?0:1);
        if (needed>0 && s.db.queryForObject("""
                select count(*) from material where tenant=? and shop_id=? and id in (?,?) and
                """+s.scope(owner,"material","created_by"),Integer.class,tenant,t.get("shop_id"),
                t.get("quote_id"),t.get("evidence_id"))!=needed)
            return "发起人已无法访问原始资料，请重新选择可见的报价和市场证据";
        if (Integer.valueOf(1).equals(t.get("reserved")) && Boolean.TRUE.equals(s.db.queryForObject("""
            select coalesce(sum(t.reserved+t.billed),0)>w.quota or coalesce(sum(t.reserved),0)>w.concurrency
            from workspace w left join task t on t.tenant=w.id where w.id=? group by w.id,w.quota,w.concurrency
            """,Boolean.class,tenant))) return "企业额度已调低，需要重新分配任务名额";
        return null;
    }
    Map<String,Object> action(String tenant,String task,String action,String actor,Inputs input) {
        s.lockWorkspace(tenant);
        var t=locked(task); String status=(String)t.get("status");
        if (FINAL.contains(status)) throw conflict("任务已结束");
        switch (action) {
            case "pause","cancel" -> hold(tenant,task,action.equals("pause") ? "PAUSED":"CANCELLED",
                    action.equals("pause") ? "成员暂停了任务":"成员停止了任务");
            case "resume","inputs" -> {
                if (!Set.of("PAUSED","WAITING_INPUT").contains(status)) throw conflict("当前任务不能恢复或更换资料");
                if (input!=null) {
                    String shop=(String)t.get("shop_id");
                    s.checkMaterial(actor,input.quoteId); s.checkMaterial(actor,input.evidenceId);
                    materials.rows(input.quoteId,"QUOTE",shop); materials.rows(input.evidenceId,"EVIDENCE",shop);
                    boolean page=input.usePage==null?(boolean)t.get("use_page"):input.usePage;
                    if (page) s.require(tenant,actor,"browser");
                    boolean review=page && (input.manualReview==null?(boolean)t.get("manual_review"):input.manualReview);
                    s.db.update("""
                        update task set quote_id=?,evidence_id=?,use_page=?,manual_review=?,
                        page_evidence=case when ? then page_evidence else null end where tenant=? and id=?
                        """,input.quoteId,input.evidenceId,page,review,page,tenant,task);
                }
                enqueue(tenant,locked(task));
            }
            case "takeover","return" -> {
                grant(tenant,task,(String)t.get("run_id"),"member",Set.of(action.equals("takeover")?"WAITING_REVIEW":"MANUAL"));
                if (action.equals("return") && !actor.equals(t.get("controller")))
                    throw s.denied(tenant,actor,task,"只有当前接管人可交还");
                String next=action.equals("return")?"VERIFYING":"MANUAL";
                String msg=action.equals("return")?"已关闭人工输入，正在复核店铺、站点与页面":"自动操作已暂停，当前成员独占控制权";
                s.db.update("update task set status=?,controller=?,message=?,updated_at=current_timestamp(6) where tenant=? and id=?",
                        next,action.equals("return")?null:actor,msg,tenant,task);
                event(tenant,task,next,msg);
            }
            default -> throw bad("不支持的任务操作");
        }
        return snapshot(task);
    }
    void hold(String tenant,String task,String status,String reason) {
        budget.end(tenant,task,status,null);
        s.db.update("""
            update task set status=?,message=?,model_wait_since=null,run_id=null,expires_at=null,controller=null,reserved=0,
            updated_at=current_timestamp(6) where tenant=? and id=?
            """,status,reason,tenant,task);
        event(tenant,task,status,reason);
    }
    record Grade(@Min(0) int revision,@NotNull Boolean approved,@NotBlank @Size(max=500) String reason) {}
    void grade(String task,int line,String actor,Grade input) {
        var row=s.one("select report from task where tenant=? and id=? and status='DELIVERED'",s.tenant(),task);
        var report=s.decode(row.get("report"),new TypeReference<com.fasterxml.jackson.databind.JsonNode>(){});
        boolean listed=false;
        for (var candidate:report.path("items"))
            if (candidate.at("/candidate/line").asInt(-1)==line && line>0) listed=true;
        if (!listed) throw bad("该报价行未入选此任务");
        int current=s.db.queryForObject("select coalesce(max(revision),0) from candidate_grade where tenant=? and task_id=? and quote_line=?",
                Integer.class,s.tenant(),task,line);
        if (input.revision!=current) throw conflict("评价已更新，请刷新后重试");
        s.db.update("insert into candidate_grade(tenant,task_id,quote_line,revision,approved,reason,actor) values(?,?,?,?,?,?,?)",
                s.tenant(),task,line,current+1,input.approved,input.reason.strip(),actor);
    }
    Map<String,Object> snapshot(String task) {
        var t=s.one("select "+SUMMARY+",capital_limit,budget_currency,quote_id,evidence_id,use_page,manual_review,controller,report,strategy_snapshot from task where tenant=? and id=?",s.tenant(),task);
        if (t.get("strategy_snapshot")!=null) t.put("strategy_snapshot",s.decode(t.get("strategy_snapshot"),OperatingPlans.STRATEGY));
        if (t.get("report")!=null) {
            Map<String,Object> report=s.decode(t.get("report"),new TypeReference<>(){});
            if (report.get("items") instanceof List<?> items && report.get("generatedAt") instanceof String generated) {
                var date=Instant.parse(generated).atZone(ZoneOffset.UTC).toLocalDate();
                for (Object item:items) if (item instanceof Map<?,?> m) {
                    @SuppressWarnings("unchecked") var mutable=(Map<String,Object>)m;
                    Research.enrichLegacy(mutable,date,s);
                }
            }
            t.put("report",report);
            t.put("grades",s.db.queryForList("""
                select quote_line,revision,approved,actor,reason,created_at from candidate_grade
                where tenant=? and task_id=? order by quote_line,revision desc""",s.tenant(),task));
        }
        var plan=new ArrayList<String>();
        plan.add("核对 "+t.get("shop_id")+" 店铺、"+t.get("market")+" 站点的资料和可用额度");
        if (Boolean.TRUE.equals(t.get("use_page"))) {
            plan.add(Boolean.TRUE.equals(t.get("manual_review"))?"打开授权资料页，等待成员核对并交还":"采集授权资料页并保存样本来源");
        }
        plan.add("按 SKU、规格和站点匹配报价及市场证据");
        plan.add("复算到岸成本、贡献利润、广告费上限及首批投入，目标 "+t.get("wanted")+" 款");
        plan.add("保存报告、来源引用及候选商品，结算 1 次交付额度");
        t.put("plan",plan);
        t.put("events",s.db.queryForList("select seq,code,message,created_at from task_event where tenant=? and task_id=? order by seq",s.tenant(),task));
        return t;
    }
    Job claim(String tenant) {
        return s.scoped(tenant,() -> {
            s.lockWorkspace(tenant);
            var jobs=s.db.queryForList("""
                select * from task where tenant=? and reserved=1 order by created_at,id for update
                """,tenant);
            for (var t:jobs) {
                String task=(String)t.get("id"), status=(String)t.get("status");
                String issue=permissionIssue(tenant,t);
                if (issue!=null) { hold(tenant,task,"PAUSED",issue); continue; }
                boolean expired=t.get("expires_at") instanceof Timestamp ts && !ts.toInstant().isAfter(Instant.now());
                if (expired && Set.of("WAITING_REVIEW","MANUAL","VERIFYING").contains(status)) {
                    hold(tenant,task,"PAUSED","现场会话已到期，请恢复任务重新授权"); continue;
                }
                if (!(status.equals("RUNNING") && expired) && !(status.equals("QUEUED") &&
                        !((Timestamp)t.get("next_at")).toInstant().isAfter(Instant.now()))) continue;
                if (expired) budget.end(tenant,task,"EXPIRED",null);
                if ((int)t.get("attempts")>=3) { hold(tenant,task,"FAILED","步骤达到三次尝试上限，请核查执行记录"); continue; }
                String run=id();
                boolean browser=Boolean.TRUE.equals(t.get("use_page")) && t.get("page_evidence")==null;
                var dossier=browser?null:research.dossier(t);
                boolean metered=!browser && !dossier.candidates().isEmpty() && !"RULES".equals(budget.cards(tenant).getFirst().engine());
                if (metered && !ModelCapacity.acquire(s,tenant,"RESEARCH",run)) {
                    String reason="模型并发名额已满，正在排队，不消耗尝试次数";
                    s.db.update("""
                        update task set status='QUEUED',run_id=null,expires_at=null,message=?,
                        model_wait_since=coalesce(model_wait_since,current_timestamp(6)),
                        next_at=timestampadd(second,3,current_timestamp(6)),updated_at=current_timestamp(6)
                        where tenant=? and id=?""",reason,tenant,task);
                    if (t.get("model_wait_since")==null) event(tenant,task,"QUEUED",reason);
                    continue;
                }
                String msg=browser?"正在读取授权资料页":"正在匹配报价、评价样本和成本测算";
                s.db.update("""
                    update task set status='RUNNING',model_wait_since=null,run_id=?,attempts=attempts+1,message=?,
                    expires_at=timestampadd(second,120,current_timestamp(6)),updated_at=current_timestamp(6) where tenant=? and id=?
                    """,run,msg,tenant,task);
                s.db.update("""
                    insert into attempt(tenant,task_id,run_id,step,started_at,outcome)
                    values(?,?,?,?,current_timestamp(6),'RUNNING')""",tenant,task,run,browser?"BROWSER":"RESEARCH");
                if (!browser) {
                    var blocked=budget.reserve(tenant,task,run,dossier.candidates().isEmpty());
                    if (blocked!=null) {
                        if (metered) ModelCapacity.release(s,tenant,"RESEARCH",run);
                        hold(tenant,task,"PAUSED",blocked);
                        continue;
                    }
                }
                event(tenant,task,"RUNNING",msg);
                return new Job(tenant,task,run,browser?"collect":"analyze",(String)t.get("goal"),(int)t.get("wanted"),dossier);
            }
            return null;
        });
    }
    Map<String,Object> grant(String tenant,String task,String run,String actor,Set<String> states) {
        s.lockWorkspace(tenant);
        var t=locked(task);
        if (run==null || !run.equals(t.get("run_id")) || !states.contains(t.get("status")) ||
                !((Timestamp)t.get("expires_at")).toInstant().isAfter(Instant.now()) || permissionIssue(tenant,t)!=null)
            throw s.denied(tenant,actor,task,"批次已失效或对应操作未获授权");
        return t;
    }
    void retry(String tenant,String task,String run,String reason) {
        grant(tenant,task,run,"agent",Set.of("RUNNING"));
        budget.end(tenant,task,"RETRY",null);
        s.db.update("""
            update task set status='QUEUED',run_id=null,expires_at=null,message=?,next_at=timestampadd(second,3,current_timestamp(6)),
            updated_at=current_timestamp(6) where tenant=? and id=?""",reason,tenant,task);
        event(tenant,task,"RETRY",reason);
    }
    void finish(String tenant,String task,String run,Result result) {
        s.lockWorkspace(tenant);
        var existing=locked(task);
        if ("DELIVERED".equals(existing.get("status")) && run.equals(existing.get("run_id"))) return;
        var t=grant(tenant,task,run,"agent",Set.of("RUNNING"));
        if (Boolean.TRUE.equals(t.get("use_page")) && t.get("page_evidence")==null) throw conflict("网页证据尚未核验");
        var dossier=research.dossier(t);
        var available=new HashMap<Integer,Research.Candidate>();
        dossier.candidates().forEach(c -> available.put(c.line(),c));
        var selected=new ArrayList<Map<String,Object>>();
        int wanted=(int)t.get("wanted");
        if (result.picks.size()>wanted) throw bad("候选数超出任务范围");
        for (Pick pick:result.picks) {
            var c=available.remove(pick.line);
            if (c==null) throw bad("所选报价行重复、失效或缺少匹配证据");
            var item=new LinkedHashMap<String,Object>();
            item.put("candidate",c); item.put("reason",pick.reason); item.put("quoteBatch",dossier.quoteBatch());
            var ids=s.db.queryForList("select id from product where tenant=? and shop_id=? and sku=? and spec=?",
                    String.class,tenant,t.get("shop_id"),c.sku(),c.spec());
            String productId=ids.isEmpty()?id():ids.getFirst();
            if (ids.isEmpty()) s.db.update("insert into product(tenant,id,shop_id,sku,spec,task_id,candidate) values (?,?,?,?,?,?,?)",
                    tenant,productId,t.get("shop_id"),c.sku(),c.spec(),task,s.encode(item));
            else {
                // A matching SKU is not permission to take ownership of another team's archive.
                int changed=s.db.update("update product set task_id=?,candidate=? where tenant=? and id=? and "
                        +s.productsFor((String)t.get("owner_login"),"task_id"),task,s.encode(item),tenant,productId);
                if (changed==0) productId=null;
            }
            if (productId!=null) item.put("productId",productId);
            selected.add(item);
        }
        var gaps=new ArrayList<>(dossier.gaps());
        if (selected.size()<wanted) gaps.add("计划筛选 "+wanted+" 款，本次可交付 "+selected.size()+" 款，请补充同规格报价和市场样本再评估");
        int revision=budget.delivery(tenant,task,run,selected.size());
        var report=Map.of("analysisRevision",revision,"items",selected,"gaps",gaps,"method",result.method,"version","选品预测 v2",
                "generatedAt",Instant.now().toString());
        long archived=selected.stream().filter(i->i.containsKey("productId")).count();
        String msg="选品报告已交付，"+archived+" 款候选商品已归档"
                +(archived<selected.size()?"，其余候选仅保留在报告中":"");
        s.db.update("""
            update task set status='DELIVERED',message=?,report=?,reserved=0,billed=1,
                expires_at=null,updated_at=current_timestamp(6) where tenant=? and id=?
            """,msg,s.encode(report),tenant,task);
        event(tenant,task,"DELIVERED",msg);
    }
    void meter(String tenant,String task,String run,String kind,int amount) {
        if (amount<0 || amount>10_000_000) throw bad("用量超出范围");
        String step=kind.equals("browser_seconds")?"BROWSER":"RESEARCH";
        if (s.db.queryForList("select 1 from attempt where tenant=? and task_id=? and run_id=? and (step is null or step=?)",tenant,task,run,step).isEmpty())
            throw s.denied(tenant,"worker",task,"无效用量批次");
        s.insertOnce("insert into usage_event values (?,?,?,?,?)",tenant,task,run,kind,amount);
    }
}
