package cn.ecom.pilot;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.*;

import java.math.*;
import java.security.Principal;
import java.time.*;
import java.util.*;

import static cn.ecom.pilot.Store.*;
import static java.math.BigDecimal.ZERO;

/** One immutable card per rollout. The caller holds the workspace lock for all changes. */
@Service
class ResearchBudget {
    static final int INPUT=49152, OUTPUT=800;
    record Policy(int revision,String engine,String model,BigDecimal inputRate,BigDecimal outputRate,
                  BigDecimal monthLimit,BigDecimal callLimit,String project) {
        BigDecimal price(int input,int output) {
            return inputRate.multiply(BigDecimal.valueOf(input)).add(outputRate.multiply(BigDecimal.valueOf(output)))
                    .movePointLeft(6).setScale(8,RoundingMode.CEILING);
        }
        BigDecimal reserve() { return price(INPUT,OUTPUT); }
    }
    record Change(@Min(0) int expectedRevision,String engine,
                  @PositiveOrZero @Digits(integer=7,fraction=6) BigDecimal inputRate,
                  @PositiveOrZero @Digits(integer=7,fraction=6) BigDecimal outputRate,
                  @PositiveOrZero @Digits(integer=9,fraction=6) BigDecimal monthLimit,
                  @PositiveOrZero @Digits(integer=9,fraction=6) BigDecimal callLimit,
                  @PositiveOrZero Integer restore) {}
    record Plan(int revision,String engine,String model,int maxInput,int maxOutput,String project) {}
    private final Store s;
    private final String model;
    private final boolean demo;
    private static final Policy DEFAULT=new Policy(0,"RULES","rules-v2",ZERO,ZERO,ZERO,ZERO,null);
    private final ProjectCosts costs;
    ResearchBudget(Store s,ProjectCosts costs,@Value("${OPENAI_MODEL:}") String model,@Value("${ecom.demo-password:}") String sample) {
        this.s=s; this.costs=costs; this.model=model.trim(); this.demo=!sample.isBlank();
    }
    List<Policy> cards(String tenant) {
        var list=s.db.query("select * from research_policy where tenant=? order by revision desc",
                (r,i)->new Policy(r.getInt("revision"),r.getString("engine"),r.getString("model_name"),
                        r.getBigDecimal("input_rate"),r.getBigDecimal("output_rate"),r.getBigDecimal("month_limit"),
                        r.getBigDecimal("call_limit"),r.getString("project_id")),tenant);
        list.add(DEFAULT);
        return list;
    }
    private static String month() { return YearMonth.now(ZoneOffset.UTC).toString(); }
    BigDecimal used(String tenant,String engine,String month) {
        return s.db.queryForObject("select coalesce(sum(cost),0) from research_run where tenant=? and engine=? and month_key=?",
                BigDecimal.class,tenant,engine,month).add(s.db.queryForObject(
                   "select coalesce(sum(cost),0) from model_trial where tenant=? and engine=? and month_key=?",
                   BigDecimal.class,tenant,engine,month));
    }
    private String identifier(String engine) {
        if ("RULES".equals(engine)) return DEFAULT.model;
        if ("REPLAY".equals(engine) && demo) return "local-replay-v1";
        if ("LIVE".equals(engine) && !model.isBlank() && model.length()<=100) return model;
        throw bad("该分析方式未在此部署启用");
    }
    void verifyBinding(String tenant,Policy policy) {
        if ("LIVE".equals(policy.engine) && !costs.binding(tenant).equals(policy.project))
            throw conflict("企业推理项目已变化，请重新发布模型版本");
    }
    Policy publish(String tenant,String actor,Change req) {
        return s.scoped(tenant,()->{
            s.lockWorkspace(tenant);
            var cards=cards(tenant);
            int revision=cards.getFirst().revision;
            if (req.expectedRevision!=revision) throw conflict("版本已变化，请刷新后重试");
            Policy base;
            if (req.restore!=null) {
                if (req.restore>=revision) throw bad("只能回退至历史版本");
                base=cards.stream().filter(p->p.revision==req.restore).findFirst().orElseThrow(()->bad("历史版本不存在"));
                verifyBinding(tenant,base);
                if (!identifier(base.engine).equals(base.model)) throw bad("该模型已从部署中移除");
            } else if ("RULES".equals(req.engine)) base=DEFAULT;
            else {
                String name=identifier(req.engine);
                if (req.inputRate==null || req.outputRate==null || req.monthLimit==null || req.callLimit==null
                        || req.inputRate.signum()<=0 || req.outputRate.signum()<=0 || req.monthLimit.signum()<=0 || req.callLimit.signum()<=0)
                    throw bad("请填写输入、输出单价和费用上限");
                base=new Policy(0,req.engine,name,req.inputRate,req.outputRate,req.monthLimit,req.callLimit,
                        "LIVE".equals(req.engine)?costs.binding(tenant):null);
            }
            if ("LIVE".equals(base.engine)) costs.claim(tenant,base.project);
            int next=revision+1;
            s.db.update("""
                insert into research_policy(tenant,revision,engine,model_name,input_rate,output_rate,month_limit,call_limit,actor,restored_from,project_id)
                values(?,?,?,?,?,?,?,?,?,?,?)
                """,tenant,next,base.engine,base.model,base.inputRate,base.outputRate,base.monthLimit,base.callLimit,actor,req.restore,base.project);
            s.record(tenant,actor,"research/v"+next,(req.restore==null?"发布版本":"回退至 v"+req.restore)+" · "+base.model+
                    " · 月限额 "+base.monthLimit+" USD，单次限额 "+base.callLimit+" USD");
            return cards(tenant).getFirst();
        });
    }
    Object dashboard(String tenant) {
        s.one("select id from workspace where id=?",tenant);
        var list=cards(tenant);
        var current=list.getFirst();
        var stats=s.db.queryForList("""
            select r.revision,count(*) as runs,sum(case when r.outcome='DELIVERED' then 1 else 0 end) as delivered,
              sum(case when r.outcome='RUNNING' then 1 else 0 end) as running,
              sum(case when r.outcome='RETRY' or r.outcome='EXPIRED' then 1 else 0 end) as retries,
              sum(case when r.meter_state='UNKNOWN' then 1 else 0 end) as unknown_count,
              sum(case when r.meter_state='SETTLED' then r.cost else 0 end) as spent,
              sum(case when r.meter_state in ('RESERVED','STARTED','UNKNOWN') then r.cost else 0 end) as held,
              avg(r.elapsed_ms) as avg_ms,sum(r.picked) as picked,
              sum(case when r.outcome='DELIVERED' then t.wanted else 0 end) as wanted,
              count(distinct case when exists (select 1 from task_event e where e.tenant=r.tenant
                  and e.task_id=r.task_id and e.code='MANUAL') then r.task_id end) as manual_tasks
            from research_run r join task t on t.tenant=r.tenant and t.id=r.task_id
            where r.tenant=? group by r.revision
            """,tenant);
        var grades=s.db.queryForList("""
            select r.revision,count(*) as graded,sum(case when g.approved then 1 else 0 end) as accepted
            from research_run r join candidate_grade g on g.tenant=r.tenant and g.task_id=r.task_id
            where r.tenant=? and r.outcome='DELIVERED' and not exists (
                select 1 from candidate_grade x where x.tenant=g.tenant and x.task_id=g.task_id
                and x.quote_line=g.quote_line and x.revision>g.revision)
            group by r.revision""",tenant);
        for (var score:stats) for (var grade:grades)
            if (Objects.equals(score.get("revision"),grade.get("revision"))) score.putAll(grade);
        String month=month();
        return Map.of("cards",list,"stats",stats,"month",month,"used",used(tenant,current.engine,month),
                "reserve",current.reserve(),"demo",demo,"model",model,"maxInput",INPUT,"maxOutput",OUTPUT);
    }

    // Attempt is already persisted in this transaction. An empty dossier never invokes the model.
    String reserve(String tenant,String task,String run,boolean empty) {
        var card=cards(tenant).getFirst();
        boolean free=empty || "RULES".equals(card.engine);
        String month=month();
        BigDecimal ceiling=free?ZERO:card.reserve();
        if (!free) {
            if ("LIVE".equals(card.engine) && !card.model.equals(model) || "REPLAY".equals(card.engine) && !demo)
                return "模型版本不可用，请联系平台管理员回退或重新发布";
            try { verifyBinding(tenant,card); }
            catch (org.springframework.web.server.ResponseStatusException e) { return "企业模型项目未绑定或已变化，请确认配置并重新发布"; }
            if (ceiling.compareTo(card.callLimit)>0) return "单次模型费用上限不足，尚未调用模型，请调整预算后恢复";
            if (used(tenant,card.engine,month).add(ceiling).compareTo(card.monthLimit)>0)
                return "本月模型预算不足，尚未调用模型，可在调整预算后恢复";
        }
        s.db.update("""
            insert into research_run(tenant,task_id,run_id,revision,engine,month_key,cost,meter_state,outcome)
            values(?,?,?,?,?,?,?,?,'RUNNING')
            """,tenant,task,run,card.revision,card.engine,month,ceiling,free?"FREE":"RESERVED");
        return null;
    }
    Plan authorize(String tenant,String task,String run) {
        var state=s.one("select revision,meter_state,month_key from research_run where tenant=? and task_id=? and run_id=? for update",tenant,task,run);
        var card=cards(tenant).getFirst();
        if (card.revision!=((Number)state.get("revision")).intValue()) throw conflict("版本已切换，重新分配批次");
        if ("FREE".equals(state.get("meter_state"))) return new Plan(card.revision,"RULES",DEFAULT.model,INPUT,OUTPUT,null);
        if (!month().equals(state.get("month_key"))) throw conflict("模型预算已跨 UTC 账期，请重新预留");
        verifyBinding(tenant,card);
        if (s.db.update("""
            update research_run set meter_state='STARTED' where tenant=? and task_id=? and run_id=? and meter_state='RESERVED'
            """,tenant,task,run)!=1) throw conflict("模型请求已签发");
        return new Plan(card.revision,card.engine,card.model,INPUT,OUTPUT,card.project);
    }
    String settle(String tenant,String task,String run,int input,int output) {
        return settle(tenant,task,run,input,output,null);
    }
    String settle(String tenant,String task,String run,int input,int output,String reference) {
        s.lockWorkspace(tenant);
        var row=s.one("select * from research_run where tenant=? and task_id=? and run_id=? for update",tenant,task,run);
        if ("REPLAY".equals(row.get("engine"))) reference="demo-"+run;
        if ("SETTLED".equals(row.get("meter_state")) && Objects.equals(reference,row.get("provider_ref")) && Objects.equals(row.get("input_units"),input)
                && Objects.equals(row.get("output_units"),output)) return (String)row.get("engine");
        if (!Set.of("STARTED","UNKNOWN").contains(row.get("meter_state"))) throw conflict("该批次无法重复或越权结算");
        var policy=cards(tenant).stream().filter(p->p.revision==(int)row.get("revision")).findFirst().orElseThrow();
        BigDecimal amount=policy.price(input,output);
        s.db.update("""
            update research_run set meter_state='SETTLED',input_units=?,output_units=?,cost=?,provider_ref=? where tenant=? and task_id=? and run_id=?
            """,input,output,amount,reference,tenant,task,run);
        ModelCapacity.release(s,tenant,"RESEARCH",run);
        if (amount.compareTo((BigDecimal)row.get("cost"))>0)
            s.record(tenant,"agent",task,"实际用量超出模型费用预留，请核对服务商账单");
        return (String)row.get("engine");
    }
    void end(String tenant,String task,String outcome,Integer picked) {
        // A request already handed to the provider keeps its slot until receipt or expiry.
        for (var run:s.db.queryForList("""
                select run_id from research_run where tenant=? and task_id=? and meter_state='RESERVED'
                and outcome='RUNNING'""",String.class,tenant,task))
            ModelCapacity.release(s,tenant,"RESEARCH",run);
        s.db.update("""
            update attempt set outcome=?,elapsed_ms=timestampdiff(microsecond,started_at,current_timestamp(6)) / 1000
            where tenant=? and task_id=? and outcome='RUNNING'
            """,outcome,tenant,task);
        s.db.update("""
            update research_run set outcome=?,picked=?,elapsed_ms=timestampdiff(microsecond,started_at,current_timestamp(6)) / 1000,
              cost=case when meter_state='RESERVED' then 0 else cost end,
              meter_state=case when meter_state='RESERVED' then 'RELEASED' when meter_state='STARTED' then 'UNKNOWN' else meter_state end
            where tenant=? and task_id=? and outcome='RUNNING'
            """,outcome,picked,tenant,task);
    }
    int delivery(String tenant,String task,String run,int size) {
        var row=s.one("select revision,meter_state from research_run where tenant=? and task_id=? and run_id=?",tenant,task,run);
        if (!Set.of("FREE","SETTLED").contains(row.get("meter_state"))) throw conflict("缺少模型用量回执");
        end(tenant,task,"DELIVERED",size);
        return (int)row.get("revision");
    }
}

@RestController
@RequestMapping("/api/platform/usage/{tenant}/research")
class ResearchBudgetApi {
    private final ResearchBudget budget;
    private final Dispatch dispatch;
    ResearchBudgetApi(ResearchBudget budget,Dispatch dispatch) { this.budget=budget;this.dispatch=dispatch; }
    @GetMapping("/benchmark")
    @PreAuthorize("@ss.hasPermission('system:usage:query')")
    Object benchmark() { return dispatch.benchmark(); }
    @GetMapping
    @PreAuthorize("@ss.hasPermission('system:usage:query')")
    Object history(@PathVariable String tenant) { return budget.dashboard(tenant); }
    @PostMapping
    @PreAuthorize("@ss.hasPermission('system:usage:configure')")
    Object publish(@PathVariable String tenant,Principal actor,@Valid @RequestBody ResearchBudget.Change change) {
        return budget.publish(tenant,actor.getName(),change);
    }
}
