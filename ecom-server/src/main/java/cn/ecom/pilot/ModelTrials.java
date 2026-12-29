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
            select run_id,revision,engine,actor,cost,meter_state,started_at,result from model_trial
            where tenant=? order by started_at desc limit 30""",tenant);
    }
    record Input(int revision,UUID requestId,String engine,boolean simulateMissing) {}
    @PostMapping Object run(@PathVariable String tenant,@RequestBody Input in,Principal actor) {
        if (in.requestId==null) throw bad("缺少请求编号");
        if (in.simulateMissing && !"REPLAY".equals(in.engine)) throw bad("仅模拟计量可演示回执缺失");
        String id=in.requestId.toString();
        var card=s.scoped(tenant,()->{
            s.lockWorkspace(tenant);
            if (!s.db.queryForList("select 1 from model_trial where tenant=? and run_id=?",tenant,id).isEmpty()) return null;
            var policy=budget.cards(tenant).getFirst();
            if (in.revision!=policy.revision() || !policy.engine().equals(in.engine) || "RULES".equals(in.engine))
                throw conflict("请刷新并确认当前模型版本");
            String month=YearMonth.now(ZoneOffset.UTC).toString();
            budget.verifyBinding(tenant,policy);
            var amount=policy.reserve();
            if (amount.compareTo(policy.callLimit())>0 ||
                    budget.used(tenant,policy.engine(),month).add(amount).compareTo(policy.monthLimit())>0)
                throw conflict("评测预算不足，未调用模型");
            // An interrupted call must still occupy its reservation.
            s.db.update("""
                insert into model_trial(tenant,run_id,revision,engine,month_key,actor,cost,meter_state)
                values(?,?,?,?,?,?,?,'UNKNOWN')""",tenant,id,policy.revision(),policy.engine(),month,actor.getName(),amount);
            s.record(tenant,actor.getName(),id,"固定标注集评测 v"+policy.revision());
            return policy;
        });
        if (card!=null) {
            var result=dispatch.trial(tenant,card,id);
            if (result.path("unavailable").asBoolean()) {
                s.db.update("update model_trial set cost=0,meter_state='RELEASED' where tenant=? and run_id=?",tenant,id);
                throw conflict("部署模型不可用，未调用，预留已释放");
            }
            int input=result.path("input").asInt(-1),output=result.path("output").asInt(-1);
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
        }
        return history(tenant);
    }
}
