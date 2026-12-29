package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.security.Principal;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static cn.ecom.pilot.AdExperiments.*;

/** Read-only comparison of two recorded experiments. Budget changes are not randomized treatment. */
@RestController
class BudgetFollowups {
    private static final TypeReference<JsonNode> TREE=new TypeReference<>(){};
    private final Store s;
    BudgetFollowups(Store s) { this.s=s; }

    private record Sample(String id,Trial trial,JsonNode report,String task,int stage) {
        boolean complete(ZoneId zone) {
            return zone.getId().equals(report.path("timeZone").asText()) && report.hasNonNull("assessedOn")
                    && trial.end().isBefore(LocalDate.parse(report.get("assessedOn").asText()));
        }
        boolean matches(Sample before,LocalDate from,LocalDate to,ZoneId zone) {
            var t=before.trial;
            return from.equals(trial.start()) && to.equals(trial.end()) && complete(zone)
                    && task.equals(before.task) && stage==before.stage
                    && report.path("pricing").equals(before.report.path("pricing"))
                    && trial.currency().equals(t.currency()) && trial.source().equals(t.source())
                    && trial.window().equals(t.window()) && Objects.equals(trial.advertiser(),t.advertiser())
                    && trial.control()!=null && Boolean.TRUE.equals(trial.control().randomized())
                    && trial.control().design().equals(t.control().design());
        }
        boolean sufficient() {
            var control=trial.control();
            return Math.min(control.audience(),control.baselineAudience())>=MIN_GROUP_FOR_SCALING
                    && report.path("liftInterval").path("low").decimalValue().signum()>0;
        }
        Map<String,Object> metrics() {
            var m=new LinkedHashMap<String,Object>();
            m.put("id",id); m.put("start",trial.start()); m.put("end",trial.end());
            m.put("spend",trial.spend()); m.put("audience",trial.control().audience());
            m.put("incremental",report.get("incremental"));
            m.put("interval",report.get("liftInterval"));
            return m;
        }
    }
    private Sample sample(Map<String,Object> r) {
        return new Sample((String)r.get("id"),s.decode(r.get("inputs"),new TypeReference<Trial>(){}),
                s.decode(r.get("result"),TREE),(String)r.get("source_task"),(int)r.get("stage_revision"));
    }

    @GetMapping("/api/w/{tenant}/shops/{shop}/experiments/{id}/budget-follow-up")
    @PreAuthorize("@ss.hasPermission('ecom:product:query') and @ss.hasPermission('ecom:action:query')")
    Object read(@PathVariable String tenant,@PathVariable String shop,@PathVariable String id,Principal principal) {
        String actor=principal.getName();
        return s.feature(tenant,actor,shop,false,"diagnosis",()->{
            s.require(tenant,actor,"execution"); s.require(tenant,actor,"research"); s.checkShop(actor,shop);
            var visible=s.scope(actor,"experiment","actor");
            var row=s.one("select * from ad_experiment where tenant=? and shop_id=? and id=? and "+visible,tenant,shop,id);
            String product=(String)row.get("product_id");
            s.checkProduct(actor,product);
            var before=sample(row);
            var t=before.trial;
            var zone=ZoneId.of((String)s.one("select time_zone from shop where tenant=? and id=?",tenant,shop).get("time_zone"));
            // Use the original confirmation event, never changed_at (which can be a later manual review).
            var actions=s.db.queryForList("""
                select a.id,a.account_id,a.source_mode,a.before_data,a.proposed,
                       (select min(e.created_at) from merchant_action_event e where e.tenant=a.tenant and e.action_id=a.id
                        and e.state='CONFIRMED') confirmed,
                       (select min(e.created_at) from merchant_action_event e where e.tenant=a.tenant and e.action_id=a.id
                        and e.state='SENDING') sent
                from merchant_action a where a.tenant=? and a.shop_id=? and a.product_id=? and a.object_id=?
                and a.kind='AD_BUDGET' and a.state in ('CONFIRMED','REVIEWED') and a.source_mode=? and
                """+s.scope(actor,"action","a.requester")+" order by a.seq desc",
                tenant,shop,product,t.campaign(),t.advertiser()==null?"DEMO":"LIVE");
            var results=new ArrayList<Map<String,Object>>();
            List<Sample> later=null;
            for (var action:actions) {
                var target=s.decode(action.get("proposed"),TREE);
                if (!id.equals(target.path("experimentId").asText()) || !t.currency().equals(target.path("currency").asText())
                        || t.advertiser()!=null && !t.advertiser().equals(action.get("account_id"))) continue;
                if (later==null) later=s.db.queryForList("""
                    select id,inputs,result,source_task,stage_revision from ad_experiment
                    where tenant=? and shop_id=? and product_id=? and campaign_id=? and seq>? and
                    """+visible,tenant,shop,product,t.campaign(),row.get("seq")).stream().map(this::sample).toList();
                var result=new LinkedHashMap<String,Object>();
                result.put("action",action.get("id"));
                result.put("oldBudget",s.decode(action.get("before_data"),TREE).path("values").path("amount").asText());
                result.put("budget",target.path("amount").asText());
                result.put("zone",zone.getId());
                result.put("message",compare(shop,zone,action,before,later,result));
                results.add(result);
            }
            return results;
        });
    }

    // MySQL can expose MIN(timestamp) as a session-local DATETIME. JDBC sessions run in UTC.
    private static Instant instant(Object raw) {
        if (raw instanceof Timestamp t) return t.toInstant();
        return raw instanceof LocalDateTime t?t.toInstant(ZoneOffset.UTC):null;
    }

    private String compare(String shop,ZoneId zone,Map<String,Object> action,Sample before,List<Sample> later,
                           Map<String,Object> out) {
        var t=before.trial;
        Instant confirmed=instant(action.get("confirmed")),sent=instant(action.get("sent"));
        if (confirmed==null || sent==null || confirmed.isBefore(sent)) return "提交或确认时间异常，无法确定观察期";
        var day=confirmed.atZone(zone).toLocalDate();
        var from=day.plusDays(1);
        var to=from.plusDays(ChronoUnit.DAYS.between(t.start(),t.end()));
        out.put("confirmed",day); out.put("from",from); out.put("to",to);
        if (!before.complete(zone) || !t.end().isBefore(sent.atZone(zone).toLocalDate()))
            return "原实验未记录相同时区、登记时尚未结束或覆盖了预算提交日";
        if (t.control()==null || !Boolean.TRUE.equals(t.control().randomized()))
            return "原实验未确认独立随机分组，无法比较投放增量";
        out.put("before",before.metrics());
        // A second submission can change the budget even if the operator cannot see its details.
        if (Boolean.TRUE.equals(s.db.queryForObject("""
                select exists(select 1 from merchant_action a join merchant_action_event e
                  on e.tenant=a.tenant and e.action_id=a.id
                where a.tenant=? and a.shop_id=? and a.source_mode=? and a.account_id=? and a.object_id=?
                  and a.kind='AD_BUDGET' and a.id<>? and a.state<>'NO_EFFECT' and e.state in ('SENDING','CONFIRMED')
                  and e.created_at>=? and e.created_at<?)
                """,Boolean.class,s.tenant(),shop,action.get("source_mode"),action.get("account_id"),t.campaign(),
                action.get("id"),Timestamp.from(t.start().atStartOfDay(zone).toInstant()),
                Timestamp.from(to.plusDays(1).atStartOfDay(zone).toInstant()))))
            return "观察期间无法确认预算仅调整一次，暂不比较";
        if (!to.isBefore(LocalDate.now(zone))) return "请等观察期结束后再核对";
        var matches=later.stream().filter(after->after.matches(before,from,to,zone)).toList();
        if (matches.isEmpty()) return "请在本商品登记指定日期的同口径对照实验，并核对数据权限";
        if (matches.size()!=1) return "同一观察期有多份匹配的实验，无法确定复盘依据";
        var after=matches.getFirst();
        out.put("after",after.metrics());
        out.put("spendChange",after.trial.spend().subtract(t.spend()));
        if (!before.sufficient() || !after.sufficient()) return "样本偏少或增量区间未显示稳定正值，暂不计算贡献变化";
        for (var sample:List.of(before,after)) {
            if (!sample.report.path("incrementalContribution").isNumber() || !sample.report.hasNonNull("validUntil")
                    || LocalDate.parse(sample.report.path("validUntil").asText()).isBefore(sample.trial.end()))
                return "贡献成本或有效报价待补，暂不计算贡献变化";
        }
        BigDecimal old=before.report.get("incrementalContribution").decimalValue();
        BigDecimal current=after.report.get("incrementalContribution").decimalValue();
        out.put("beforeContribution",old);
        out.put("afterContribution",current);
        out.put("contributionChange",current.subtract(old));
        return "已按两期独立对照实验核算。流量、季节和受众变化均可能影响差额";
    }
}
