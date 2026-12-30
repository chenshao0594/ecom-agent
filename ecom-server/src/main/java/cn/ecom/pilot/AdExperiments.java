package cn.ecom.pilot;

import org.springframework.security.access.prepost.PreAuthorize;

import com.fasterxml.jackson.core.type.TypeReference;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.web.bind.annotation.*;
import java.math.*;
import java.security.Principal;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import static cn.ecom.pilot.Store.*;

@RestController
@RequestMapping("/api/w/{tenant}/shops/{shop}/experiments")
class AdExperiments {
    record Control(@NotNull @Min(1) Integer audience,@NotNull @Min(0) Integer orders,
                   @NotNull @Min(1) Integer baselineAudience,@NotNull @Min(0) Integer baselineOrders,
                   @NotBlank @Size(max=500) String design,
                   @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                   Boolean randomized) {
        Control(Integer audience,Integer orders,Integer baselineAudience,Integer baselineOrders,String design) {
            this(audience,orders,baselineAudience,baselineOrders,design,null);
        }
    }
    record Funnel(@NotNull @Min(1) Integer reached,@NotNull @Min(0) Integer clicked,
                  @NotNull @Min(0) Integer added,@NotNull @Min(0) Integer purchased) {}
    record Trial(@NotNull UUID requestId,@NotBlank String productId,@NotBlank @Pattern(regexp="[0-9]{1,40}") String campaign,
                 @NotBlank @Size(max=200) String source,@NotBlank @Size(max=100) String window,
                 @NotNull LocalDate start,@NotNull LocalDate end,@NotNull @Pattern(regexp="[A-Z]{3}") String currency,
                 @NotNull @Positive @Digits(integer=12,fraction=6) BigDecimal spend,@NotNull @Min(0) Integer attributed,
                 @Valid Control control,@Valid Funnel funnel,@Pattern(regexp="[0-9]{1,40}") String advertiser) {}
    // Conservative demo advice only. This never prevents recording an experiment or requesting review.
    static final int MIN_GROUP_FOR_SCALING=30;
    private static final TypeReference<Map<String,Object>> MAP=new TypeReference<>(){};
    private final Store s;
    AdExperiments(Store s) { this.s=s; }

    @PreAuthorize("@ss.hasPermission('ecom:product:query')")
    @GetMapping
    Object history(@PathVariable String tenant,@PathVariable String shop,@RequestParam String productId,Principal user) {
        return s.feature(tenant,user.getName(),shop,false,"diagnosis",()->{
            s.require(tenant,user.getName(),"research");
            s.checkShop(user.getName(),shop);
            s.checkProduct(user.getName(),productId);
            s.one("select id from product where tenant=? and shop_id=? and id=?",tenant,shop,productId);
            var rows=s.db.queryForList("""
                select id,actor,created_at,inputs,result from ad_experiment where tenant=? and shop_id=? and product_id=?
                """+" and "+s.scope(user.getName(),"experiment","actor")+" order by seq desc limit 100",tenant,shop,productId);
            for (var r:rows) {
                r.put("inputs",s.decode(r.get("inputs"),MAP));
                r.put("result",s.decode(r.get("result"),MAP));
            }
            return rows;
        });
    }
    @PreAuthorize("@ss.hasPermission('ecom:product:query')")
    @GetMapping("/{id}")
    Object detail(@PathVariable String tenant,@PathVariable String shop,@PathVariable String id,Principal user) {
        return s.feature(tenant,user.getName(),shop,false,"diagnosis",()->{
            s.require(tenant,user.getName(),"research");
            s.checkShop(user.getName(),shop);
            var row=s.one("select product_id,inputs,result from ad_experiment where tenant=? and shop_id=? and id=? and "+s.scope(user.getName(),"experiment","actor"),tenant,shop,id);
            s.checkProduct(user.getName(),(String)row.remove("product_id"));
            row.put("inputs",s.decode(row.get("inputs"),MAP));
            row.put("result",s.decode(row.get("result"),MAP));
            return row;
        });
    }

    @GetMapping("/{id}/spend-check")
    @PreAuthorize("@ss.hasPermission('ecom:product:query') and @ss.hasPermission('ecom:sync:query') and @ss.hasPermission('ecom:sync:ads')")
    Object check(@PathVariable String tenant,@PathVariable String shop,@PathVariable String id,Principal principal) {
        String actor=principal.getName();
        return s.feature(tenant,actor,shop,false,"diagnosis",()->{
            s.require(tenant,actor,"research");
            s.checkShop(actor,shop);
            var row=s.one("select inputs,result,product_id from ad_experiment where tenant=? and shop_id=? and id=? and "
                    +s.scope(actor,"experiment","actor"),tenant,shop,id);
            s.checkProduct(actor,(String)row.get("product_id"));
            var t=s.decode(row.get("inputs"),new TypeReference<Trial>(){});
            String zone=(String)s.one("select time_zone from shop where tenant=? and id=?",tenant,shop).get("time_zone");
            var result=s.decode(row.get("result"),new TypeReference<com.fasterxml.jackson.databind.JsonNode>(){});
            if (result.hasNonNull("timeZone") && !zone.equals(result.get("timeZone").asText()))
                throw conflict("店铺时区已变化，不能将原实验与当前日报合并");
            return spendReport(t,daily(s,shop,t,zone),result.path("forecast").path("breakEvenAd"));
        });
    }

    static SortedMap<LocalDate,Map<String,Object>> daily(Store s,String shop,Trial t,String zone) {
        String tenant=s.tenant();
        // A missing campaign in an otherwise complete daily report is not proof of zero spend.
        var data=s.db.queryForList("""
            select r.id,r.connection_id,r.report_day,r.revision,r.payload,r.advertiser,c.remote_id from campaign_report r
            join platform_connection c on r.tenant=c.tenant and r.connection_id=c.id
            where c.tenant=? and c.shop_id=? and c.enabled and c.source_mode=? and r.report_day between ? and ?
            and r.advertiser=coalesce(?,concat('A',c.remote_id))
            and not exists (select 1 from campaign_report b where b.tenant=r.tenant and b.connection_id=r.connection_id
                and b.report_day=r.report_day and b.advertiser=r.advertiser and b.revision>r.revision)
            order by r.report_day""",tenant,shop,t.advertiser==null?"DEMO":"LIVE",t.start,t.end,t.advertiser);
        var daily=new TreeMap<LocalDate,Map<String,Object>>();
        String conn=null;
        for (var r:data) {
            if (conn!=null && !conn.equals(r.get("connection_id"))) throw conflict("实验期间有多个广告连接，无法合并");
            conn=(String)r.get("connection_id");
            var value=s.decode(r.get("payload"),new TypeReference<com.fasterxml.jackson.databind.JsonNode>(){});
            if (!t.currency.equals(value.path("currency").asText())||!zone.equals(value.path("zone").asText()))
                throw conflict("广告日报与实验的时区或币种不一致");
            var metrics=value.path("campaigns").path(t.campaign);
            if (!metrics.path("spend").isNumber()) continue;
            var day=((java.sql.Date)r.get("report_day")).toLocalDate();
            if (metrics.get("spend").decimalValue().signum()<0 || daily.containsKey(day))
                throw conflict("广告日报金额异常或同日重复");
            var reference=new TreeMap<String,Object>();
            reference.put("day",day);
            reference.put("id",r.get("id"));
            reference.put("revision",r.get("revision"));
            reference.put("spend",metrics.get("spend").decimalValue());
            daily.put(day,reference);
        }
        return daily;
    }

    static Map<String,Object> spendReport(Trial t,Map<LocalDate,Map<String,Object>> daily,com.fasterxml.jackson.databind.JsonNode margin) {
        var out=new LinkedHashMap<String,Object>();
        var missing=t.start.datesUntil(t.end.plusDays(1)).filter(day->!daily.containsKey(day)).toList();
        out.put("missing",missing);out.put("daily",daily.values());
        if (!missing.isEmpty()) return out;
        var total=daily.values().stream().map(r->(BigDecimal)r.get("spend")).reduce(BigDecimal.ZERO,BigDecimal::add);
        out.put("total",total);out.put("difference",total.subtract(t.spend));
        if (t.control!=null && margin.isNumber()) {
            var c=t.control;
            var base=BigDecimal.valueOf(c.baselineAudience);
            var extra=BigDecimal.valueOf(c.orders).multiply(base)
                    .subtract(BigDecimal.valueOf(c.baselineOrders).multiply(BigDecimal.valueOf(c.audience)));
            out.put("estimated",margin.decimalValue().multiply(extra).subtract(total.multiply(base))
                    .divide(base,4,RoundingMode.HALF_UP));
        }
        return out;
    }
    private record Series(String advertiser,String campaign,String currency,String window,String source,String design,
                          String task,int stage,String pricing,String zone,boolean randomized) {}
    private record Sample(String id,Trial trial) {}

    @PreAuthorize("@ss.hasPermission('ecom:product:query')")
    @GetMapping("/comparison")
    Object comparison(@PathVariable String tenant,@PathVariable String shop,@RequestParam String productId,Principal user) {
        String actor=user.getName();
        return s.feature(tenant,actor,shop,false,"diagnosis",()->{
            s.require(tenant,actor,"research");
            s.checkShop(actor,shop); s.checkProduct(actor,productId);
            s.one("select id from product where tenant=? and shop_id=? and id=?",tenant,shop,productId);
            var groups=new LinkedHashMap<Series,List<Sample>>();
            for (var row:s.db.queryForList("""
                    select id,inputs,result,stage_revision,source_task from ad_experiment where tenant=? and shop_id=? and product_id=?
                    """+" and "+s.scope(actor,"experiment","actor")+" order by seq desc",tenant,shop,productId)) {
                var t=s.decode(row.get("inputs"),new TypeReference<Trial>(){});
                var result=s.decode(row.get("result"),MAP);
                var price=Objects.toString(result.get("pricing"),"");
                String zone=Objects.toString(result.get("timeZone"),"");
                if (zone.isBlank()) continue; // Historical records without a time zone remain available individually.
                var key=new Series(t.advertiser,t.campaign,t.currency,t.window,t.source,t.control==null?"":t.control.design,
                        (String)row.get("source_task"),(int)row.get("stage_revision"),price,zone,t.control!=null && Boolean.TRUE.equals(t.control.randomized));
                groups.computeIfAbsent(key,k->new ArrayList<>()).add(new Sample((String)row.get("id"),t));
            }
            var result=new ArrayList<Map<String,Object>>();
            groups.forEach((key,samples)->{
                samples.sort(Comparator.comparing(a->a.trial.start));
                var out=new LinkedHashMap<String,Object>();
                out.put("campaign",key.campaign);out.put("advertiser",key.advertiser);out.put("currency",key.currency);
                out.put("window",key.window);out.put("source",key.source);out.put("design",key.design);
                out.put("randomized",key.randomized);out.put("zone",key.zone);
                out.put("stage",key.stage);out.put("ids",samples.stream().map(Sample::id).toList());
                out.put("from",samples.getFirst().trial.start);
                LocalDate last=null;
                boolean overlap=false;
                BigDecimal spent=BigDecimal.ZERO,lift=BigDecimal.ZERO;
                long attributed=0;
                for (var sample:samples) {
                    Trial t=sample.trial;
                    if (last!=null && !t.start.isAfter(last)) overlap=true;
                    if (last==null || last.isBefore(t.end)) last=t.end;
                    spent=spent.add(t.spend); attributed+=t.attributed;
                    if (t.control!=null) {
                        var c=t.control;
                        var baseline=BigDecimal.valueOf(c.baselineOrders).multiply(BigDecimal.valueOf(c.audience))
                                .divide(BigDecimal.valueOf(c.baselineAudience),MathContext.DECIMAL128);
                        lift=lift.add(BigDecimal.valueOf(c.orders).subtract(baseline));
                    }
                }
                out.put("to",last);out.put("overlap",overlap);
                if (!overlap) {
                    out.put("spend",spent);out.put("attributed",attributed);
                    if (!key.design.isBlank()) {
                        out.put("incremental",lift.setScale(4,RoundingMode.HALF_UP));
                        if (lift.signum()>0) out.put("incrementalCost",spent.divide(lift,4,RoundingMode.HALF_UP));
                    }
                }
                result.add(out);
            });
            return result;
        });
    }

    // Internal freshness check only. The approval flow does not need access to the ledger itself.
    static final String CONTRIBUTION_REVISION="contributionRevision";
    // Re-check the exact decision inputs before approval and again before submission.
    static Map<String,String> evidence(Store s,String shop,String id) {
        var r=s.one("""
            select e.*,p.task_id,p.sku,p.spec,p.pricing,sh.time_zone,
                   (select max(a.revision) from ad_contribution a where a.tenant=e.tenant and a.shop_id=e.shop_id
                    and a.experiment_id=e.id) as contribution_revision
              from ad_experiment e join product p
              on p.tenant=e.tenant and p.shop_id=e.shop_id and p.id=e.product_id
              join shop sh on sh.tenant=e.tenant and sh.id=e.shop_id
            where e.tenant=? and e.shop_id=? and e.id=?""",s.tenant(),shop,id);
        Trial t=s.decode(r.get("inputs"),new TypeReference<Trial>(){});
        var result=s.json.valueToTree(s.decode(r.get("result"),MAP));
        boolean newer=s.db.queryForList("""
            select inputs from ad_experiment where tenant=? and shop_id=? and campaign_id=? and seq>?
            """,String.class,s.tenant(),shop,t.campaign,r.get("seq")).stream()
                .anyMatch(json->Objects.equals(t.advertiser,s.decode(json,MAP).get("advertiser")));
        var today=LocalDate.now(ZoneId.of((String)r.get("time_zone")));
        if (result.hasNonNull("timeZone") && !result.path("timeZone").asText().equals(r.get("time_zone"))) return null;
        var review=result.path("stage").path("review_on");
        if (result.hasNonNull("validUntil") && LocalDate.parse(result.get("validUntil").asText()).isBefore(today)) return null;
        if (review.isTextual() && result.hasNonNull("assessedOn")) {
            var due=LocalDate.parse(review.asText());
            if (due.isAfter(LocalDate.parse(result.get("assessedOn").asText())) && !due.isAfter(today)) return null;
        }
        int revision=s.db.queryForObject("select coalesce(max(revision),0) from product_stage where tenant=? and product_id=?",
                Integer.class,s.tenant(),t.productId);
        var stock=observation(s,shop,(String)r.get("sku"),t.end);
        if (newer || !Objects.equals(r.get("task_id"),r.get("source_task"))
                || revision!=((Number)r.get("stage_revision")).intValue()
                || !result.path("pricing").asText().equals(Objects.toString(r.get("pricing"),""))
                || !StockPlanning.unchanged(s,result.path("stock"),stock)) return null;
        var facts=new TreeMap<String,String>();
        facts.put("experimentId",id);
        if (r.get("contribution_revision")!=null) {
            var saved=s.one("""
                select payload from ad_contribution where tenant=? and shop_id=? and experiment_id=? and revision=?
                """,s.tenant(),shop,id,r.get("contribution_revision"));
            var report=s.decode(saved.get("payload"),new TypeReference<AdContribution.Report>(){});
            if (!AdContribution.current(s,shop,t,(String)r.get("time_zone"),(String)r.get("sku"),(String)r.get("spec"),report))
                return null;
            facts.put(CONTRIBUTION_REVISION,r.get("contribution_revision").toString());
        }
        facts.put("sellerSku",(String)r.get("sku"));
        facts.put("sourceTask",(String)r.get("task_id"));
        facts.put("quoteBatch",result.path("quoteBatch").asText());
        facts.put("quoteLine",result.path("quoteLine").asText());
        if (result.path("forecast").hasNonNull("maxAd")) facts.put("maxAd",result.path("forecast").get("maxAd").asText());
        if (t.control!=null) {
            var interval=result.path("liftInterval");
            String basis=interval.hasNonNull("low") && interval.hasNonNull("high")
                    ?"随机分组，新增订单 95% 区间 "+interval.get("low").asText()+" 至 "+interval.get("high").asText()
                    :"未确认随机分组，仅供观察";
            facts.put("adControl",t.control.design+" · "+t.control.orders+"/"+t.control.audience
                    +" 对照 "+t.control.baselineOrders+"/"+t.control.baselineAudience+" · "+basis);
        }
        facts.put("adSource",t.source+" · "+t.start+" 至 "+t.end+" · "+t.window);
        facts.put("adSpend",t.spend+" "+t.currency);
        facts.put("attributed",t.attributed.toString());
        facts.put("advice",result.path("advice").asText());
        if (result.hasNonNull("stockBasis")) facts.put("stockBasis",result.get("stockBasis").asText());
        if (result.hasNonNull("stockRef")) facts.put("stockRef",result.get("stockRef").asText());
        var reasons=new StringJoiner("，");
        result.path("reasons").forEach(v->reasons.add(v.asText()));
        if (reasons.length()>0) facts.put("adReasons",reasons.toString());
        for (String k:List.of("incremental","incrementalCost","shortage","incrementalContribution"))
            if (result.hasNonNull(k)) facts.put(k,result.get(k).asText());
        return facts;
    }
    @PreAuthorize("@ss.hasPermission('ecom:diagnosis:experiment')")
    @PostMapping
    Object save(@PathVariable String tenant,@PathVariable String shop,@Valid @RequestBody Trial trial,Principal user) {
        String actor=user.getName();
        return s.feature(tenant,actor,shop,true,"diagnosis",()->{
            s.require(tenant,actor,"research");
            OperatingPlans.writable(s,shop,actor);
            s.checkProduct(actor,trial.productId);
            var prior=s.db.queryForList("select id,inputs from ad_experiment where tenant=? and shop_id=? and request_key=? and "+s.scope(actor,"experiment","actor"),
                    tenant,shop,trial.requestId.toString());
            if (!prior.isEmpty()) {
                var first=prior.getFirst();
                if (!s.encode(trial).equals(first.get("inputs"))) throw conflict("同一请求号已登记其他实验");
                return Map.of("id",first.get("id"));
            }
            var p=s.one("""
                select p.task_id,p.sku,p.candidate,p.pricing,sh.time_zone from product p join shop sh on sh.tenant=p.tenant and sh.id=p.shop_id
                where p.tenant=? and p.shop_id=? and p.id=?""",tenant,shop,trial.productId);
            var today=LocalDate.now(ZoneId.of((String)p.get("time_zone")));
            if (trial.end.isAfter(today) || trial.start.isAfter(trial.end) || ChronoUnit.DAYS.between(trial.start,trial.end)>=366)
                throw bad("请填写店铺今日及以前的 1 至 366 天观察期");
            var basis=s.decode(p.get("candidate"),new TypeReference<Operations.Basis>(){});
            var quote=new LinkedHashMap<>(basis.candidate().quote());
            String pricing=(String)p.get("pricing");
            if (pricing!=null) {
                var inputs=s.json.valueToTree(s.decode(pricing,MAP)).path("inputs");
                if (p.get("task_id").equals(inputs.path("sourceTask").asText())) {
                    for (String key:List.of("price","target","ad")) quote.put(key,inputs.path(key).asText());
                }
            }
            if (!trial.currency.equals(quote.get("currency"))) throw bad("实验币种须与商品测算币种相同");
            var stages=OperatingPlans.stages(s,trial.productId);
            var stage=stages.isEmpty()?Map.<String,Object>of():stages.getFirst();
            var stock=observation(s,shop,(String)p.get("sku"),trial.end);
            if (trial.advertiser!=null && "DEMO".equals(stock.get("stock_mode")))
                throw bad("正式广告实验不能使用演示库存，请更换库存观察来源");
            var result=calculate(trial,quote,stock,stage,today);
            result.put("validUntil",quote.get("valid_until"));
            result.put("assessedOn",today.toString());
            result.put("timeZone",p.get("time_zone"));
            result.put("quoteBatch",basis.quoteBatch());
            result.put("quoteLine",basis.candidate().line());
            result.put("pricing",Objects.toString(pricing,""));
            String id=id();
            s.db.update("""
                insert into ad_experiment(tenant,shop_id,id,product_id,campaign_id,request_key,source_task,stage_revision,actor,inputs,result)
                values(?,?,?,?,?,?,?,?,?,?,?)""",tenant,shop,id,trial.productId,trial.campaign,trial.requestId.toString(),
                    p.get("task_id"),stage.getOrDefault("revision",0),actor,s.encode(trial),s.encode(result));
            return Map.of("id",id);
        });
    }
    private static Map<String,String> observation(Store s,String shop,String sku,LocalDate day) {
        var rows=s.db.queryForList("""
            select o.data,o.material_id,o.line from daily_observation o where tenant=? and shop_id=? and sku=? and business_date=?
            and (select count(*) from product where tenant=o.tenant and shop_id=o.shop_id and sku=o.sku)=1
            order by seq desc limit 1""",s.tenant(),shop,sku,day);
        if (rows.isEmpty()) return Map.of();
        var r=rows.getFirst();
        var data=s.decode(r.get("data"),new TypeReference<Map<String,String>>(){});
        StockPlanning.resolve(s,shop,sku,day,data);
        data.put("batch",r.get("material_id").toString());
        data.put("line",r.get("line").toString());
        return data;
    }

    // Compare unrounded amounts before formatting monetary and conversion metrics.
    static Map<String,Object> calculate(Trial t,Map<String,String> quote,Map<String,String> stock,Map<String,Object> stage,LocalDate asOf) {
        var result=new LinkedHashMap<String,Object>();
        var reasons=new ArrayList<String>();
        var f=Research.forecast(quote,asOf);
        result.put("forecast",f);
        result.put("stock",stock);
        if (stock.containsKey("stockRun")) result.put("stockRef",StockPlanning.reference(stock));
        result.put("stage",stage);
        if (t.attributed>0) result.put("attributedCost",t.spend.divide(BigDecimal.valueOf(t.attributed),4,RoundingMode.HALF_UP));
        if (f.maxAd()==null || f.maxAd().signum()<=0) reasons.add("可承受广告费待核实或没有正的投放空间");
        else result.put("needed",t.spend.divide(f.maxAd(),0,RoundingMode.CEILING));
        if (LocalDate.parse(quote.get("valid_until")).isBefore(asOf)) reasons.add("供应商报价已过期，请更新成本");
        if (!t.end.isBefore(asOf)) reasons.add("观察期尚未结束，请在店铺次日复核");
        if (t.control==null) reasons.add("缺少同口径对照，增量收益未知");
        else {
            var c=t.control;
            if (c.orders>c.audience || c.baselineOrders>c.baselineAudience) throw bad("下单人数超过该组样本人数");
            // Scale the holdout to the exposed audience. Never substitute platform attribution for lift.
            var people=BigDecimal.valueOf(c.baselineAudience);
            var numerator=BigDecimal.valueOf(c.orders).multiply(people)
                    .subtract(BigDecimal.valueOf(c.baselineOrders).multiply(BigDecimal.valueOf(c.audience)));
            result.put("incremental",numerator.divide(people,4,RoundingMode.HALF_UP));
            var interval=AdLift.interval(c);
            if (interval==null) reasons.add("未确认同期独立随机分组，组间差异仅供观察");
            else {
                result.put("liftInterval",interval);
                if (Math.min(c.audience,c.baselineAudience)<MIN_GROUP_FOR_SCALING)
                    reasons.add("任一组少于 "+MIN_GROUP_FOR_SCALING+" 人，样本较少，建议继续观察");
                if (interval.low().signum()<=0) reasons.add("区间下限未显示正增量，请核查样本量和分组");
                else if (f.maxAd()!=null && f.maxAd().signum()>0 && interval.low().multiply(f.maxAd()).compareTo(t.spend)<0)
                    reasons.add("按区间下限估算尚不能覆盖目标成本");
            }
            var spendScaled=t.spend.multiply(people);
            if (f.breakEvenAd()!=null) {
                var profit=f.breakEvenAd().multiply(numerator).subtract(spendScaled);
                result.put("incrementalContribution",profit.divide(people,4,RoundingMode.HALF_UP));
                if (numerator.signum()>0) result.put("unitContribution",profit.divide(numerator,4,RoundingMode.HALF_UP));
            }
            if (numerator.signum()<=0) reasons.add("对照估计未观察到正增量");
            else {
                result.put("incrementalCost",spendScaled.divide(numerator,4,RoundingMode.HALF_UP));
                if (f.maxAd()!=null && spendScaled.compareTo(f.maxAd().multiply(numerator))>0)
                    reasons.add("每笔新增订单成本超过目标上限，先复核流量和转化");
            }
        }
        if (t.funnel!=null) funnel(t.funnel,result);
        if (stock.containsKey("stockIssue")) reasons.add(stock.get("stockIssue"));
        else if (stock.getOrDefault("avg_daily_units","").isBlank()) reasons.add("观察期末缺少本规格的库存与补货资料");
        else {
            var estimate=StockPlanning.estimate(stock);
            if (estimate.cover()==null) reasons.add("当前日均销量为零，库存覆盖天数待定");
            else {
                result.put("cover",estimate.cover());
                result.put("shortage",estimate.gap());
                result.put("stockBasis",StockPlanning.explain(stock,estimate));
                if (estimate.gap().signum()>0) reasons.add("到货前库存覆盖不足，先核实在途和调拨");
            }
        }
        if (stage.isEmpty()) reasons.add("尚未设置商品阶段和预算");
        else {
            if (!t.currency.equals(stage.get("currency"))) reasons.add("阶段预算币种不符");
            else if (t.spend.compareTo((BigDecimal)stage.get("budget"))>=0) reasons.add("本次花费已达到阶段预算");
            String phase=(String)stage.get("stage");
            if (!Set.of("TRIAL","GROWTH","MATURE").contains(phase)) reasons.add("当前阶段优先核对投放目标");
            if (!LocalDate.parse(stage.get("review_on").toString()).isAfter(asOf)) reasons.add("商品已到复查日");
        }
        result.put("reasons",reasons);
        result.put("advice",reasons.isEmpty()?"可申请小步放量，复查增量与库存":"暂缓扩大预算");
        return result;
    }
    private static void funnel(Funnel f,Map<String,Object> result) {
        if (f.clicked>f.reached || f.added>f.clicked || f.purchased>f.added)
            throw bad("同一批用户的触达、点击、加购、购买人数须依次递减或持平");
        int[] counts={f.reached,f.clicked,f.added,f.purchased};
        var rates=new ArrayList<BigDecimal>();
        for(int i=1;i<counts.length;i++) rates.add(counts[i-1]==0?null:BigDecimal.valueOf(counts[i]).movePointRight(2)
                .divide(BigDecimal.valueOf(counts[i-1]),2,RoundingMode.HALF_UP));
        result.put("rates",rates);
        var suggestions=List.of("对比相同受众下的素材首屏和点击率","对比相同流量下的卖点、尺寸说明和加购率","对比相同商品的运费展示和结账完成率");
        var lowest=rates.stream().filter(Objects::nonNull).min(BigDecimal::compareTo).orElseThrow();
        result.put("experiment",suggestions.get(rates.indexOf(lowest)));
    }
}
