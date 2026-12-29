package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import java.math.BigDecimal;
import java.security.Principal;
import java.util.*;
import static cn.ecom.pilot.Store.*;

@RestController
@RequestMapping("/api/platform/usage/{tenant}/research/bills")
class ModelBills {
    private static final String MANAGE="@ss.hasPermission('system:usage:configure') and @ss.hasPermission('system:usage:query')";
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(ModelBills.class);
    private final Store s;
    private final ProjectCosts costs;
    private final UsageRecovery recovery;
    ModelBills(Store s,ProjectCosts costs,UsageRecovery recovery) { this.s=s;this.costs=costs;this.recovery=recovery; }
    @PreAuthorize(MANAGE)
    @PostMapping("/{id}/recover") void confirm(@PathVariable String tenant,@PathVariable String id,
            Principal actor,@Valid @RequestBody UsageRecovery.Link link) {
        recovery.confirm(tenant,id,actor.getName(),link);
    }
    @PreAuthorize(MANAGE)
    @GetMapping("/project") Object costs(@PathVariable String tenant,@RequestParam String engine,@RequestParam String month,
                                        @RequestParam(required=false) String id) {
        var history=s.db.queryForList("""
            select id,actor,checked_at from model_project_cost where tenant=? and engine=? and month_key=? order by checked_at desc limit 50""",tenant,engine,month);
        if (history.isEmpty() && id==null) return Map.of("history",history);
        var row=s.one("select id,payload from model_project_cost where tenant=? and engine=? and month_key=? and id=?",
                tenant,engine,month,id==null?history.getFirst().get("id"):id);
        return Map.of("history",history,"id",row.get("id"),"statement",s.decode(row.get("payload"),new TypeReference<ProjectCosts.Statement>(){}));
    }
    @PreAuthorize(MANAGE)
    @PostMapping("/project") Object pull(@PathVariable String tenant,@RequestParam String engine,@RequestParam String month,Principal actor) {
        var rows=ledger(tenant,engine,month);
        var statement=costs.fetch(tenant,engine,month,rows);
        return s.scoped(tenant,()->{
            s.lockWorkspace(tenant);
            costs.recheck(tenant,engine,statement.project(),month);
            if (!rows.equals(ledger(tenant,engine,month))) throw conflict("用量已变化，请重新比较");
            var past=s.db.queryForList("""
                select id,payload from model_project_cost where tenant=? and engine=? and month_key=? order by checked_at desc limit 1""",
                tenant,engine,month);
            String encoded=s.encode(statement);
            if (!past.isEmpty() && encoded.equals(past.getFirst().get("payload"))) return Map.of("id",past.getFirst().get("id"));
            String id=id();
            s.db.update("insert into model_project_cost(tenant,id,month_key,engine,actor,payload) values(?,?,?,?,?,?)",
                    tenant,id,month,engine,actor.getName(),encoded);
            s.record(tenant,actor.getName(),id,"核对项目月费 "+month+" "+engine);
            return Map.of("id",id);
        });
    }
    record Entry(@NotBlank @Pattern(regexp="[a-zA-Z0-9._:-]{1,160}") String reference,
                 @NotNull @Min(0) Integer input,@NotNull @Min(0) Integer output,
                 @NotNull @PositiveOrZero @Digits(integer=10,fraction=8) BigDecimal usd) {}
    record Invoice(@NotNull @Size(max=5000) List<@Valid @NotNull Entry> entries) {}
    record Local(String reference,Integer input,Integer output,BigDecimal usd,String state) {}
    record Difference(String reference,Local local,Entry provider,String status) {}
    static List<Difference> compare(List<Local> runs,List<Entry> invoice) {
        Map<String,Entry> refs=new TreeMap<>();
        for (var entry:invoice) if (refs.put(entry.reference,entry)!=null) throw bad("供应商账单请求编号重复");
        var rows=new ArrayList<Difference>();
        for (var r:runs) {
            var e=refs.remove(r.reference);
            String status=!"SETTLED".equals(r.state)?"待回执":e==null?"仅系统":
                    !e.input.equals(r.input)||!e.output.equals(r.output)?"用量不符":
                    e.usd.compareTo(r.usd)!=0?"费用不符":"一致";
            rows.add(new Difference(r.reference,r,e,status));
        }
        refs.forEach((k,e)->rows.add(new Difference(k,null,e,"仅供应商")));
        return rows;
    }
    private List<Local> ledger(String tenant,String engine,String month) {
        if (!Set.of("REPLAY","LIVE").contains(engine)||!month.matches("[0-9]{4}-(0[1-9]|1[0-2])")) throw bad("期次或计量方式无效");
        s.one("select id from workspace where id=?",tenant);
        var rows=new ArrayList<Local>();
        // Existing installations can have different column collations across migration generations.
        for (String source:List.of("research_run","model_trial")) {
            rows.addAll(s.db.query("""
                select run_id,provider_ref,meter_state,input_units,output_units,cost from %s
                where tenant=? and engine=? and month_key=? and meter_state in ('SETTLED','UNKNOWN','STARTED')
                order by run_id limit 5001""".formatted(source),(r,i)->new Local(Objects.toString(r.getString("provider_ref"),
                ("REPLAY".equals(engine)?"demo-":"local-")+r.getString("run_id")),
                (Integer)r.getObject("input_units"),(Integer)r.getObject("output_units"),
                r.getBigDecimal("cost"),r.getString("meter_state")),tenant,engine,month));
        }
        var refs=new HashSet<String>();
        if (rows.stream().anyMatch(r->!refs.add(r.reference))) throw conflict("系统用量存在重复请求号，请核查账单来源");
        return rows;
    }
    @PreAuthorize(MANAGE)
    @GetMapping Object get(@PathVariable String tenant,@RequestParam String engine,@RequestParam String month,
                           @RequestParam(required=false) String id) {
        var runs=ledger(tenant,engine,month);
        var history=s.db.queryForList("""
            select id,actor,checked_at,source_digest from model_bill where tenant=? and engine=? and month_key=? order by checked_at desc limit 50""",
            tenant,engine,month);
        var out=new LinkedHashMap<String,Object>();
        out.put("history",history);out.put("ledger",runs);
        if (id!=null || !history.isEmpty()) {
            var row=s.one("select id,result from model_bill where tenant=? and engine=? and month_key=? and id=?",
                    tenant,engine,month,id==null?history.getFirst().get("id"):id);
            out.put("recoveries",s.db.queryForList("""
                select local_ref,provider_ref,actor,note,previous_cost,actual_cost,created_at
                from model_usage_recovery where tenant=? and bill_id=?""",tenant,row.get("id")));
            out.put("reviews",s.db.queryForList("""
                select ref_key,revision,actor,note,reviewed,created_at from model_bill_review
                where tenant=? and bill_id=? order by revision desc""",tenant,row.get("id")));
            out.put("id",row.get("id"));
            out.put("rows",s.decode(row.get("result"),new TypeReference<List<Difference>>(){}));
        }
        return out;
    }
    record Decision(@NotBlank String reference,@Min(0) int revision,boolean reviewed,@NotBlank @Size(max=500) String note) {}
    @PreAuthorize(MANAGE)
    @PutMapping("/{id}/review")
    void review(@PathVariable String tenant,@PathVariable String id,Principal actor,@Valid @RequestBody Decision decision) {
        s.scoped(tenant,()->{
            s.lockWorkspace(tenant);
            var bill=s.one("select result from model_bill where tenant=? and id=?",tenant,id);
            List<Difference> rows=s.decode(bill.get("result"),new TypeReference<List<Difference>>(){});
            if (rows.stream().noneMatch(r->r.reference.equals(decision.reference) && !"一致".equals(r.status)))
                throw bad("只可复查该版账单中的差异");
            var latest=s.db.queryForList("""
                select revision,reviewed from model_bill_review where tenant=? and bill_id=? and ref_key=?
                order by revision desc limit 1""",tenant,id,decision.reference);
            int version=latest.isEmpty()?0:(int)latest.getFirst().get("revision");
            boolean reviewed=!latest.isEmpty() && Boolean.TRUE.equals(latest.getFirst().get("reviewed"));
            if (version!=decision.revision || reviewed==decision.reviewed) throw conflict("处理状态变化，请刷新");
            s.db.update("""
                insert into model_bill_review(tenant,bill_id,ref_key,revision,actor,note,reviewed)
                values(?,?,?,?,?,?,?)""",tenant,id,decision.reference,version+1,actor.getName(),decision.note.strip(),decision.reviewed);
            s.record(tenant,actor.getName(),id,decision.reviewed?"复核账单差异":"重开账单差异");
            return null;
        });
    }
    @PreAuthorize(MANAGE)
    @PostMapping Object reconcile(@PathVariable String tenant,@RequestParam String engine,@RequestParam String month,
                      Principal actor,@Valid @RequestBody Invoice invoice) {
        return save(tenant,engine,month,actor.getName(),invoice.entries,null);
    }
    @PreAuthorize(MANAGE)
    @PostMapping("/requests") Object requests(@PathVariable String tenant,@RequestParam String engine,
                                                @RequestParam String month,Principal actor) {
        var feed=costs.requests(tenant,engine,month,false);
        return save(tenant,engine,month,actor.getName(),feed.entries(),feed);
    }
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=3600000,initialDelayString="${ecom.initial-delay-ms:1500}")
    void poll() {
        var current=java.time.YearMonth.now(java.time.ZoneOffset.UTC);
        for (String tenant:costs.feeds()) for (var period:List.of(current.minusMonths(1),current)) {
            try {
                var feed=costs.requests(tenant,"LIVE",period.toString(),true);
                if (feed!=null) save(tenant,"LIVE",period.toString(),"billing-import",feed.entries(),feed);
            } catch (RuntimeException problem) {
                log.warn("请求账单未导入，请核对企业 {} 的项目与 {} 明细文件",tenant,period);
            }
        }
    }
    private Object save(String tenant,String engine,String month,String actor,List<Entry> entries,ProjectCosts.Feed feed) {
        return s.scoped(tenant,()->{
            s.lockWorkspace(tenant);
            if (feed!=null) costs.recheck(tenant,engine,feed.project(),month);
            String digest=feed==null?null:feed.digest();
            var runs=ledger(tenant,engine,month);
            if (runs.size()>5000) throw bad("该月超过 5000 笔，不生成部分核对结果");
            String result=s.encode(compare(runs,entries));
            var last=s.db.queryForList("""
                    select id,result from model_bill where tenant=? and engine=? and month_key=?
                    and (source_digest is null) = ? order by checked_at desc limit 1""",
                    tenant,engine,month,digest==null);
            if (!last.isEmpty() && result.equals(last.getFirst().get("result"))) return Map.of("id",last.getFirst().get("id"));
            String id=id();
            s.db.update("insert into model_bill(tenant,id,actor,engine,month_key,result,source_digest) values(?,?,?,?,?,?,?)",tenant,id,actor,engine,month,result,digest);
            s.record(tenant,actor,id,"核对模型账单 "+engine+" "+month);
            return Map.of("id",id);
        });
    }
}
