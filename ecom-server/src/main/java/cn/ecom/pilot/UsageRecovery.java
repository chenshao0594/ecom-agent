package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import jakarta.validation.constraints.*;
import org.springframework.stereotype.Component;
import java.math.BigDecimal;
import java.util.*;
import static cn.ecom.pilot.ModelBills.*;
import static cn.ecom.pilot.Store.*;

@Component
class UsageRecovery {
    record Link(@NotBlank String local,@NotBlank String provider,@NotBlank @Size(max=500) String note) {}
    private final Store s;
    private final ResearchBudget budget;
    private final Tasks tasks;
    UsageRecovery(Store s,ResearchBudget budget,Tasks tasks) { this.s=s;this.budget=budget;this.tasks=tasks; }

    void confirm(String tenant,String id,String actor,Link link) {
        s.scoped(tenant,()->{
            s.lockWorkspace(tenant);
            var bill=s.one("select result,engine,month_key from model_bill where tenant=? and id=?",tenant,id);
            String engine=(String)bill.get("engine"),month=(String)bill.get("month_key");
            var lines=s.decode(bill.get("result"),new TypeReference<List<Difference>>(){});
            String prefix="REPLAY".equals(engine)?"demo-":"local-";
            if (!link.local.startsWith(prefix) || lines.stream().noneMatch(d->d.reference().equals(link.local) &&
                    d.local()!=null && "UNKNOWN".equals(d.local().state()))) throw bad("请使用原报告中回执未知的请求");
            String run=link.local.substring(prefix.length());
            Entry proof=lines.stream().filter(d->d.reference().equals(link.provider) && d.provider()!=null &&
                    (d.local()==null || link.local.equals(d.reference()))).map(Difference::provider).findFirst()
                    .orElseThrow(()->bad("请选择同一报告中未被其他批次使用的供应商明细"));
            if ("REPLAY".equals(engine) && !link.local.equals(link.provider)) throw bad("模拟计量须按原请求号匹配");
            if (s.db.queryForObject("""
                select (select count(*) from research_run where tenant=? and engine=? and provider_ref=?)
                     + (select count(*) from model_trial where tenant=? and engine=? and provider_ref=?)""",
                    Long.class,tenant,engine,proof.reference(),tenant,engine,proof.reference())!=0) throw conflict("回执已使用");
            var rows=s.db.queryForList("""
                select task_id,cost,revision from research_run where tenant=? and month_key=? and engine=? and run_id=?
                and meter_state='UNKNOWN' and provider_ref is null for update""",tenant,month,engine,run);
            if (rows.isEmpty()) rows=s.db.queryForList("""
                select cost,revision from model_trial t where tenant=? and month_key=? and engine=? and run_id=?
                and %s and provider_ref is null
                and (engine='REPLAY' or started_at<timestampadd(minute,-5,current_timestamp(6))) for update""".formatted(ModelCapacity.MISSING_TRIAL),tenant,month,engine,run);
            if (rows.size()!=1) throw conflict("该批次已结算、仍在运行或不唯一");
            var row=rows.getFirst();
            var card=budget.cards(tenant).stream().filter(c->Objects.equals(c.revision(),row.get("revision"))).findFirst().orElseThrow();
            if (proof.input()>1000000 || proof.output()>1000000 || card.price(proof.input(),proof.output()).compareTo(proof.usd())!=0)
                throw conflict("回执用量或金额与原费率不符，保留预留");
            if (row.get("task_id") instanceof String task) {
                String type="REPLAY".equals(budget.settle(tenant,task,run,proof.input(),proof.output(),proof.reference()))?"replay_":"model_";
                tasks.meter(tenant,task,run,type+"input",proof.input());
                tasks.meter(tenant,task,run,type+"output",proof.output());
            } else if (s.db.update("""
                update model_trial set meter_state='SETTLED',provider_ref=?,input_units=?,output_units=?,cost=?
                where tenant=? and run_id=? and meter_state='UNKNOWN'""",
                proof.reference(),proof.input(),proof.output(),proof.usd(),tenant,run)!=1) throw conflict("评测已变化");
            s.db.update("""
                insert into model_usage_recovery(tenant,run_id,bill_id,engine,provider_ref,local_ref,actor,note,previous_cost,actual_cost)
                values(?,?,?,?,?,?,?,?,?,?)""",tenant,run,id,engine,proof.reference(),link.local,actor,link.note.strip(),row.get("cost"),proof.usd());
            s.record(tenant,actor,id,"按供应商回执结算原批次 "+run);
            return null;
        });
    }
}
