package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import java.security.Principal;
import java.time.*;
import java.util.*;
import static cn.ecom.pilot.Store.*;

/** Daily totals are evidence only. A bucket is never a receipt for an individual run. */
@RestController
@RequestMapping("/api/platform/usage/{tenant}/research/bills/tokens")
@PreAuthorize("@ss.hasPermission('system:usage:configure') and @ss.hasPermission('system:usage:query')")
class ProjectUsage {
    private final Store s;
    private final ProjectCosts costs;
    ProjectUsage(Store s,ProjectCosts costs) { this.s=s;this.costs=costs; }

    record Run(String task,String run,String state,Integer input,Integer output,Long elapsed) {}
    record Day(LocalDate date,ProjectCosts.Tokens provider,long requests,long input,long output,int pending,List<Run> runs) {}
    record Report(String project,List<Day> days) {}
    private YearMonth period(String tenant,String engine,String month) {
        if (!Set.of("REPLAY","LIVE").contains(engine) || !month.matches("[12][0-9]{3}-(0[1-9]|1[0-2])"))
            throw bad("月份或计量方式无效");
        s.one("select id from workspace where id=?",tenant);
        return YearMonth.parse(month);
    }
    Report compare(String tenant,String engine,YearMonth month,ProjectCosts.Usage usage) {
        var groups=new TreeMap<LocalDate,List<Run>>();
        int total=0;
        for (String table:List.of("research_run","model_trial")) {
            boolean trial=table.equals("model_trial");
            var rows=s.db.queryForList("""
                    select %s as target,run_id,meter_state,input_units,output_units,elapsed_ms,started_at
                    from %s where tenant=? and engine=? and month_key=? and meter_state in ('SETTLED','UNKNOWN','STARTED')
                    order by started_at,run_id limit 5001""".formatted(trial?"null":"task_id",table),tenant,engine,month.toString());
            total+=rows.size();
            if (total>5000) throw bad("当月超过 5000 笔，不生成部分核对结果");
            for (var r:rows) {
                var date=((java.sql.Timestamp)r.get("started_at")).toInstant().atZone(ZoneOffset.UTC).toLocalDate();
                if (!usage.days().containsKey(date)) throw conflict("操作日期与 UTC 账期不符，请按请求核对");
                var run=new Run((String)r.get("target"),(String)r.get("run_id"),(String)r.get("meter_state"),
                        (Integer)r.get("input_units"),(Integer)r.get("output_units"),(Long)r.get("elapsed_ms"));
                groups.computeIfAbsent(date,k->new ArrayList<>()).add(run);
            }
        }
        var days=new ArrayList<Day>();
        usage.days().forEach((date,provider)->{
            var runs=groups.getOrDefault(date,List.of());
            long input=0,output=0,requests=0;
            for (var r:runs) {
                if (!"SETTLED".equals(r.state) || r.input==null || r.output==null) continue;
                input+=r.input;
                output+=r.output;
                requests++;
            }
            days.add(new Day(date,provider,requests,input,output,runs.size()-(int)requests,runs));
        });
        return new Report(usage.project(),days);
    }
    private List<Map<String,Object>> history(String tenant,String engine,String month) {
        return s.db.queryForList("""
            select id,actor,checked_at from model_project_usage where tenant=? and engine=? and month_key=?
            order by checked_at desc,id desc limit 50""",tenant,engine,month);
    }
    @GetMapping Object read(@PathVariable String tenant,@RequestParam String engine,@RequestParam String month,
                            @RequestParam(required=false) String id) {
        period(tenant,engine,month);
        var history=history(tenant,engine,month);
        if (id==null && history.isEmpty()) return Map.of("history",history);
        var selected=id==null?history.getFirst().get("id"):id;
        var row=s.one("select payload from model_project_usage where tenant=? and engine=? and month_key=? and id=?",
                tenant,engine,month,selected);
        return Map.of("history",history,"id",selected,"report",s.decode(row.get("payload"),new TypeReference<Report>(){}));
    }
    @PostMapping Object reconcile(@PathVariable String tenant,@RequestParam String engine,@RequestParam String month,
                                  Principal actor) {
        var period=period(tenant,engine,month);
        var usage=costs.usage(tenant,engine,period);
        return s.scoped(tenant,()->{
            s.lockWorkspace(tenant);
            costs.recheck(tenant,engine,usage.project(),month);
            var payload=s.encode(compare(tenant,engine,period,usage));
            var last=history(tenant,engine,month);
            if (!last.isEmpty()) {
                var id=last.getFirst().get("id");
                if (payload.equals(s.one("select payload from model_project_usage where tenant=? and id=?",tenant,id).get("payload")))
                    return Map.of("id",id);
            }
            String id=id();
            s.db.update("insert into model_project_usage(tenant,id,month_key,engine,actor,payload) values(?,?,?,?,?,?)",
                    tenant,id,month,engine,actor.getName(),payload);
            s.record(tenant,actor.getName(),id,"核对项目每日 Token 用量 "+month+" "+engine);
            return Map.of("id",id);
        });
    }
}
