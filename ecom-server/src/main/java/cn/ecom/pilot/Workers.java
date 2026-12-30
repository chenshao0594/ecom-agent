package cn.ecom.pilot;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import static cn.ecom.pilot.Store.*;

@RestController
class Workers {
    private final Store s;
    private final Tasks tasks;
    private final ResearchBudget budget;
    Workers(Store s,Tasks tasks,ResearchBudget budget) { this.budget=budget; this.s=s; this.tasks=tasks; }
    static final String AGENT="/internal/agent/{tenant}/{task}/{run}";
    static final String COMPUTER="/internal/computer/{tenant}/{task}/{run}";
    record ModelUsage(@NotNull @Min(0) @Max(1000000) Integer input,@NotNull @Min(0) @Max(1000000) Integer output,
                      @Pattern(regexp="[A-Za-z0-9._:-]{1,160}") String reference) {}
    record BrowserUsage(@NotNull @Min(0) @Max(3600) Integer seconds) {}
    record Code(@NotBlank String code) {}
    record Page(@NotBlank String shop,@NotBlank String market,@NotBlank @Size(max=1000) String source,
                @NotNull @Size(max=30) List<Map<String,String>> rows) {}
    record Ticket(@NotBlank String ticket,boolean connect) {}

    @PostMapping(AGENT+"/check") void check(@PathVariable String tenant,@PathVariable String task,@PathVariable String run) {
        s.scoped(tenant,() -> tasks.grant(tenant,task,run,"agent",Set.of("RUNNING")));
    }
    @PostMapping(AGENT+"/authorize") Object authorize(@PathVariable String tenant,@PathVariable String task,@PathVariable String run) {
        return s.scoped(tenant,()->{
            tasks.grant(tenant,task,run,"agent",Set.of("RUNNING"));
            var plan=budget.authorize(tenant,task,run);
            if (!"RULES".equals(plan.engine())) ModelCapacity.renew(s,tenant,run);
            return plan;
        });
    }
    @PostMapping(AGENT+"/result") void result(@PathVariable String tenant,@PathVariable String task,@PathVariable String run,
                                              @Valid @RequestBody Tasks.Result body) {
        s.scoped(tenant,() -> { tasks.finish(tenant,task,run,body); return null; });
    }
    @PostMapping(AGENT+"/usage") void usage(@PathVariable String tenant,@PathVariable String task,@PathVariable String run,
                                             @Valid @RequestBody ModelUsage body) {
        s.scoped(tenant,() -> {
            String kind="REPLAY".equals(budget.settle(tenant,task,run,body.input,body.output,body.reference))?"replay_":"model_";
            tasks.meter(tenant,task,run,kind+"input",body.input);
            tasks.meter(tenant,task,run,kind+"output",body.output); return null;
        });
    }
    @PostMapping(AGENT+"/retry") void retry(@PathVariable String tenant,@PathVariable String task,@PathVariable String run) {
        s.scoped(tenant,() -> { tasks.retry(tenant,task,run,"本批次调用失败，已安排有限重试"); return null; });
    }
    private Map<String,Object> browserGrant(String tenant,String task,String run,Set<String> states) {
        var t=tasks.grant(tenant,task,run,"computer",states);
        if (!Boolean.TRUE.equals(t.get("use_page")) || t.get("page_evidence")!=null)
            throw s.denied(tenant,"computer",task,"本步骤未授权浏览器会话");
        return t;
    }
    @PostMapping(COMPUTER+"/scope") Object scope(@PathVariable String tenant,@PathVariable String task,@PathVariable String run) {
        return s.scoped(tenant,() -> {
            var t=browserGrant(tenant,task,run,Tasks.ACTIVE);
            return Map.of("shop",t.get("shop_id"),"market",t.get("market"),"status",t.get("status"),"review",t.get("manual_review"),
                    "source",s.one("select source_key from shop where tenant=? and id=?",tenant,t.get("shop_id")).get("source_key"));
        });
    }
    @PostMapping(COMPUTER+"/opened") void opened(@PathVariable String tenant,@PathVariable String task,@PathVariable String run) {
        s.scoped(tenant,() -> {
            var t=browserGrant(tenant,task,run,Set.of("RUNNING","WAITING_REVIEW"));
            if ("WAITING_REVIEW".equals(t.get("status"))) return null;
            if (Boolean.TRUE.equals(t.get("manual_review"))) {
                s.db.update("update task set status='WAITING_REVIEW',message=?,expires_at=timestampadd(minute,5,current_timestamp(6)),updated_at=current_timestamp(6) where tenant=? and id=?",
                        "资料页已打开，等待成员接管核对样本",tenant,task);
                tasks.event(tenant,task,"WAITING_REVIEW","自动操作已停止，可接管核对样本");
            }
            return null;
        });
    }
    @PostMapping(COMPUTER+"/capture") void capture(@PathVariable String tenant,@PathVariable String task,@PathVariable String run,
                                                   @Valid @RequestBody Page page) {
        s.scoped(tenant,() -> {
            var t=browserGrant(tenant,task,run,Set.of("RUNNING","VERIFYING"));
            if ("RUNNING".equals(t.get("status")) && Boolean.TRUE.equals(t.get("manual_review")))
                throw conflict("需要成员核对页面后交还");
            if (!page.shop.equals(t.get("shop_id")) || !page.market.equals(t.get("market"))) {
                tasks.hold(tenant,task,"PAUSED","页面店铺或站点不符，已停止采集"); return null;
            }
            // Research.dossier filters evidence by the shop calendar, even around UTC midnight.
            String captured=s.shopToday(page.shop).toString();
            var rows=new ArrayList<Map<String,String>>();
            for (var raw:page.rows) {
                var row=new LinkedHashMap<String,String>();
                for (String k:List.of("sku","spec","demand","competitor","complaint","sample")) {
                    String v=raw.getOrDefault(k,"").strip();
                    if (v.isBlank() || v.length()>1200) throw bad("页面证据字段缺失或过长");
                    row.put(k,v);
                }
                if (!row.get("sample").matches("[1-9][0-9]{0,6}")) throw bad("评价样本数无效");
                row.put("source",page.source); row.put("market",page.market);
                row.put("collected_on",captured); rows.add(row);
            }
            s.db.update("""
                update task set page_evidence=?,status='QUEUED',attempts=0,run_id=null,expires_at=null,
                controller=null,next_at=current_timestamp(6),message='网页采集已完成，等待分析',updated_at=current_timestamp(6) where tenant=? and id=?
                """,s.encode(rows),tenant,task);
            budget.end(tenant,task,"CAPTURED",null);
            tasks.event(tenant,task,"CAPTURED","已保存 "+rows.size()+" 条网页证据及采集日期"); return null;
        });
    }
    @PostMapping(COMPUTER+"/blocked") void blocked(@PathVariable String tenant,@PathVariable String task,@PathVariable String run,
                                                   @Valid @RequestBody Code code) {
        s.scoped(tenant,() -> {
            browserGrant(tenant,task,run,Tasks.ACTIVE);
            tasks.hold(tenant,task,"PAUSED",switch (code.code) {
                case "IDENTITY" -> "页面店铺或站点不符，已停止采集";
                case "CHANGED" -> "交还时授权资料已变化，请恢复任务重新核对最新页面";
                case "SOURCE" -> "授权来源缺少可核验的资料，需补充市场证据或更换来源";
                default -> "浏览器会话中断，请恢复任务重新采集";
            }); return null;
        });
    }
    @PostMapping(COMPUTER+"/usage") void usage(@PathVariable String tenant,@PathVariable String task,@PathVariable String run,
                                               @Valid @RequestBody BrowserUsage body) {
        s.scoped(tenant,() -> { tasks.meter(tenant,task,run,"browser_seconds",body.seconds); return null; });
    }
    Map<String,Object> issue(String tenant,String task,String actor,boolean control,String session) {
        var t=s.one("select run_id,shop_id from task where tenant=? and id=?",tenant,task);
        s.checkShop(actor,(String)t.get("shop_id"));
        String run=(String)t.get("run_id");
        var state=browserGrant(tenant,task,run,control?Set.of("MANUAL"):Set.of("WAITING_REVIEW"));
        if (control && !actor.equals(state.get("controller"))) throw s.denied(tenant,actor,task,"接管权属于其他成员");
        String token=id();
        if (control) s.db.update("update browser_ticket set expires_at=current_timestamp(6) where tenant=? and task_id=? and mode='control'",tenant,task);
        s.db.update("insert into browser_ticket(tenant,ticket,task_id,run_id,actor,mode,session_hash,expires_at) values (?,?,?,?,?,?,?,timestampadd(second,30,current_timestamp(6)))",
                tenant,token,task,run,actor,control?"control":"view",session);
        return Map.of("tenant",tenant,"task",task,"run",run,"ticket",token);
    }
    @PostMapping(COMPUTER+"/ticket") Object ticket(@PathVariable String tenant,@PathVariable String task,@PathVariable String run,
                                                   @Valid @RequestBody Ticket body) {
        return s.scoped(tenant,() -> {
            var t=browserGrant(tenant,task,run,Set.of("WAITING_REVIEW","MANUAL"));
            var ticket=s.one("""
                select * from browser_ticket where tenant=? and ticket=? and task_id=? and run_id=? and expires_at>current_timestamp(6)
                and exists (select 1 from system_oauth2_session o where o.session_hash=browser_ticket.session_hash
                    and o.refresh_expires_time>current_timestamp(6)) for update
                """,tenant,body.ticket,task,run);
            boolean control="control".equals(ticket.get("mode"));
            return s.member(tenant,(String)ticket.get("actor"),task,control,() -> {
                String actor=(String)ticket.get("actor");
                s.checkTask(actor,task);
                if (!s.rbac.has(tenant,actor,control?"ecom:task:update":"ecom:task:query"))
                    throw s.denied(tenant,actor,task,"任务授权已撤回");
                if (control && (!"MANUAL".equals(t.get("status")) || !ticket.get("actor").equals(t.get("controller"))) ||
                        !control && !"WAITING_REVIEW".equals(t.get("status")) || body.connect==(boolean)ticket.get("used"))
                    throw s.denied(tenant,"computer",task,"票据或控制权已失效");
                if (body.connect) s.db.update("update browser_ticket set used=true,expires_at=? where tenant=? and ticket=?",t.get("expires_at"),tenant,body.ticket);
                return Map.of("mode",ticket.get("mode"));
            });
        });
    }
}
