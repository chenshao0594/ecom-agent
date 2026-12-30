package cn.ecom.pilot;

import java.security.Principal;
import java.time.*;
import java.util.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import static cn.ecom.pilot.Store.*;

@RestController
@RequestMapping("/api/platform/usage/{tenant}/research/trials")
@PreAuthorize("@ss.hasPermission('system:usage:configure') and @ss.hasPermission('system:usage:query')")
class ModelTrials {
    private final Store s;
    private final ResearchBudget budget;
    private final Dispatch dispatch;
    ModelTrials(Store s,ResearchBudget budget,Dispatch dispatch) {
        this.s=s;this.budget=budget;this.dispatch=dispatch;
    }
    @GetMapping Object history(@PathVariable String tenant) {
        return s.db.queryForList("""
            select t.run_id,t.revision,t.engine,t.actor,t.cost,t.meter_state,t.started_at,t.elapsed_ms,t.input_units,t.output_units,t.result,t.sample_id,i.digest
            from model_trial t left join industry_sample i on i.tenant=t.tenant and i.id=t.sample_id
            where t.tenant=? order by t.started_at desc,t.run_id desc limit 30""",tenant);
    }
    private static int units(com.fasterxml.jackson.databind.JsonNode n) {
        return n.isIntegralNumber() && n.canConvertToInt() && n.intValue()<=1_000_000 ? n.intValue() : -1;
    }
    record Input(int revision,UUID requestId,String engine,boolean simulateMissing,UUID sampleId) {}
    private record Evaluation(ResearchBudget.Policy policy,String source) {}
    @PostMapping Object run(@PathVariable String tenant,@RequestBody Input in,Principal actor) {
        if (in.requestId==null) throw bad("缺少请求编号");
        if (in.simulateMissing && !"REPLAY".equals(in.engine)) throw bad("仅模拟计量可演示回执缺失");
        String id=in.requestId.toString();
        String sample=Objects.toString(in.sampleId,null);
        var evaluation=s.scoped(tenant,()->{
            s.lockWorkspace(tenant);
            var existing=s.db.queryForList("select revision,engine,sample_id from model_trial where tenant=? and run_id=?",tenant,id);
            if (!existing.isEmpty()) {
                var prior=existing.getFirst();
                if (!Objects.equals(prior.get("sample_id"),sample) || !Objects.equals(prior.get("engine"),in.engine)
                        || !Objects.equals(prior.get("revision"),in.revision))
                    throw conflict("同一请求号不能更换评测样本或模型版本");
                return null;
            }
            String source=sample==null?null:(String)s.one("select source_csv from industry_sample where tenant=? and id=?",tenant,sample).get("source_csv");
            var policy=budget.cards(tenant).getFirst();
            if (in.revision!=policy.revision() || !policy.engine().equals(in.engine) || "RULES".equals(in.engine))
                throw conflict("请刷新并确认当前模型版本");
            String month=YearMonth.now(ZoneOffset.UTC).toString();
            budget.verifyBinding(tenant,policy);
            var amount=policy.reserve();
            if (amount.compareTo(policy.callLimit())>0 ||
                    budget.used(tenant,policy.engine(),month).add(amount).compareTo(policy.monthLimit())>0)
                throw conflict("评测预算不足，未调用模型");
            if (!ModelCapacity.acquire(s,tenant,"TRIAL",id)) throw conflict("模型并发名额已满，请稍后评测，尚未预留费用");
            // An interrupted call must still occupy its reservation.
            s.db.update("""
                insert into model_trial(tenant,run_id,revision,engine,month_key,actor,cost,meter_state,sample_id)
                values(?,?,?,?,?,?,?,'UNKNOWN',?)""",tenant,id,policy.revision(),policy.engine(),month,actor.getName(),amount,sample);
            s.record(tenant,actor.getName(),id,(sample==null?"固定标注集":"企业标注集 "+sample)+" 评测 v"+policy.revision());
            return new Evaluation(policy,source);
        });
        if (evaluation!=null) {
            var card=evaluation.policy();
            com.fasterxml.jackson.databind.JsonNode result;
            long start=System.nanoTime();
            try { result=dispatch.trial(tenant,card,id,evaluation.source()); }
            finally {
                long elapsed=(System.nanoTime()-start)/1_000_000;
                s.db.update("update model_trial set elapsed_ms=? where tenant=? and run_id=?",elapsed,tenant,id);
            }
            try {
                if (result.path("unavailable").asBoolean() || result.has("rejected")) {
                    s.db.update("update model_trial set cost=0,meter_state='RELEASED' where tenant=? and run_id=? and meter_state='UNKNOWN'",tenant,id);
                    if (result.has("rejected")) throw bad("企业样本格式异常或评测内容超过 48 KB，请拆分文件后重试，未调用模型");
                    throw conflict("部署模型不可用，未调用，预留已释放");
                }
                int input=units(result.path("input")),output=units(result.path("output"));
                String reference=result.path("reference").asText("");
                if (input<0 || output<0 || !reference.matches("[a-zA-Z0-9._:-]{1,160}") || !result.path("report").has("rows"))
                    throw conflict("评测回执异常，保留预留");
                if (in.simulateMissing) return Map.of("csv","reference,input,output,usd\ndemo-"+id+","+input+","+output+","+card.price(input,output).toPlainString());
                s.scoped(tenant,()->{
                    s.lockWorkspace(tenant);
                    return s.db.update("""
                        update model_trial set meter_state='SETTLED',provider_ref=?,cost=?,input_units=?,output_units=?,result=?
                        where tenant=? and run_id=? and meter_state='UNKNOWN'""",reference,card.price(input,output),input,output,
                        s.encode(result.get("report")),tenant,id);
                });
            } finally {
                ModelCapacity.release(s,tenant,"TRIAL",id);
            }
        }
        return history(tenant);
    }
}
