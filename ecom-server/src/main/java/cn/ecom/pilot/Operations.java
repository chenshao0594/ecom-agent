package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import jakarta.validation.constraints.*;
import org.springframework.stereotype.Service;
import java.math.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import static cn.ecom.pilot.Store.*;

@Service
class Operations {
    record Draft(@NotBlank @Size(max=180) String title,@NotBlank @Size(max=3000) String description,
                 @Size(max=600) String checks,@PositiveOrZero Integer expectedVersion) {
        Draft(String title,String description,String checks) { this(title,description,checks,null); }
    }
    record Review(@NotNull LocalDate dueOn,@NotBlank @Size(max=600) String criteria,LocalDate startOn,
                  @Positive @Digits(integer=10,fraction=6) BigDecimal adBudget,
                  @PositiveOrZero @Digits(integer=10,fraction=6) BigDecimal targetProfit) {}
    record Price(@NotBlank String sourceTask,@NotNull @DecimalMin("0.000001") @Digits(integer=10,fraction=6) BigDecimal price,
                 @NotNull @PositiveOrZero @Digits(integer=10,fraction=6) BigDecimal ad,
                 @NotNull @PositiveOrZero @Digits(integer=10,fraction=6) BigDecimal target,
                 @Min(1) @Max(10_000_000) Integer quantity,@PositiveOrZero @Digits(integer=10,fraction=6) BigDecimal adReserve,
                 @PositiveOrZero @Digits(integer=10,fraction=6) BigDecimal capitalLimit) {}
    record Basis(Research.Candidate candidate,String reason,String quoteBatch) {}
    private static final TypeReference<Map<String,Object>> OBJECT=new TypeReference<>(){};
    private final Store s;
    private final DailyBriefs briefs;
    private final SalesLedger ledger;
    Operations(Store s,DailyBriefs briefs,SalesLedger ledger) { this.s=s; this.briefs=briefs; this.ledger=ledger; }

    List<Map<String,Object>> products(String actor) {
        String tenant=s.tenant();
        var products=s.db.queryForList("select id,shop_id,sku,spec,task_id,candidate,draft,draft_version,pricing,(select updated_at from task t where t.tenant=p.tenant and t.id=p.task_id) as assessed_at,(select time_zone from shop sh where sh.tenant=p.tenant and sh.id=p.shop_id) as time_zone from product p where tenant=? and p.task_id in (select src.id from task src where src.tenant=p.tenant and "+s.scope(actor,"product","src.owner_login")+") and shop_id in ("
                +VISIBLE_SHOPS+") order by sku,spec",tenant,tenant,actor);
        boolean diagnosis=s.entitled(tenant,"diagnosis");
        var stages=s.db.queryForList("""
            select h.* from product_stage h join product p on h.tenant=p.tenant and h.product_id=p.id
            where p.tenant=? and p.shop_id in (
            """+VISIBLE_SHOPS+") order by h.product_id,h.revision desc",tenant,tenant,actor);
        var history=stages.stream().collect(java.util.stream.Collectors.groupingBy(row->row.get("product_id")));
        for (var p:products) {
            p.put("stages",history.getOrDefault(p.get("id"),List.of()));
            for (String field:List.of("candidate","draft","pricing")) if (p.get(field)!=null) p.put(field,s.decode(p.get(field),OBJECT));
            @SuppressWarnings("unchecked") var stored=(Map<String,Object>)p.get("candidate");
            Research.enrichLegacy(stored,((Timestamp)p.remove("assessed_at")).toInstant().atZone(ZoneOffset.UTC).toLocalDate(),s);
            var reviews=diagnosis?s.db.queryForList("""
                select id,due_on,criteria,result,completed_at,start_on,ad_budget,target_profit,currency,checked_at from review
                where tenant=? and product_id=? order by due_on desc,id
                """,tenant,p.get("id")):List.<Map<String,Object>>of();
            for (var review:reviews) {
                if (review.get("result")!=null) review.put("result",s.decode(review.get("result"),OBJECT));
                else if (review.get("start_on")!=null) {
                    var from=day(review,"start_on"); var end=day(review,"due_on");
                    var today=LocalDate.now(ZoneId.of((String)p.get("time_zone")));
                    if (from.isAfter(today)) review.put("scheduled",true);
                    else review.put("tracking",trialTracking(review,ledger.productMetrics(p,Instant.now(),from,end.isBefore(today)?end:today)));
                }
            }
            p.put("reviews",reviews);
        }
        return products;
    }
    private LocalDate day(Map<String,Object> row,String key) {
        return ((java.sql.Date)row.get(key)).toLocalDate();
    }
    private Map<String,Object> product(String actor,String id,boolean write) {
        s.checkProduct(actor,id);
        var p=s.one("select shop_id,task_id,sku,candidate,pricing,draft,draft_version from product where tenant=? and id=? for update",s.tenant(),id);
        s.checkShop(actor,(String)p.get("shop_id"));
        if (write && !Boolean.TRUE.equals(s.one("select enabled from shop where tenant=? and id=?",s.tenant(),p.get("shop_id")).get("enabled")))
            throw conflict("店铺已停用");
        return p;
    }
    void draft(String actor,String id,Draft draft) {
        var p=product(actor,id,true);
        checkVersion(p,draft.expectedVersion);
        var data=new LinkedHashMap<String,Object>();
        data.put("title",draft.title); data.put("description",draft.description); data.put("checks",draft.checks);
        saveDraft(id,p,data,true);
    }
    private void checkVersion(Map<String,Object> product,Integer expected) {
        if (expected!=null && expected.intValue()!=((Number)product.get("draft_version")).intValue())
            throw conflict("草案已被修改，请刷新并重新预览");
    }
    private void saveDraft(String id,Map<String,Object> product,Map<String,Object> fields,boolean manual) {
        var previous=product.get("draft")==null?Map.<String,Object>of():s.decode(product.get("draft"),OBJECT);
        boolean sameTask=Objects.equals(product.get("task_id"),previous.get("editTask"));
        int changes=sameTask?((Number)previous.get("manualChanges")).intValue():0;
        int first=sameTask?((Number)previous.get("trackedFrom")).intValue():((Number)product.get("draft_version")).intValue()+1;
        if (manual && !previous.isEmpty() && fields.entrySet().stream().anyMatch(e->
                !Objects.toString(e.getValue(),"").strip().equals(Objects.toString(previous.get(e.getKey()),"").strip()))) changes++;
        var data=new LinkedHashMap<String,Object>();
        if (manual) data.putAll(previous);
        data.putAll(fields);
        data.put("editTask",product.get("task_id"));
        data.put("manualChanges",changes);
        data.put("trackedFrom",first);
        s.db.update("update product set draft=?,draft_version=draft_version+1 where tenant=? and id=?",s.encode(data),s.tenant(),id);
    }
    Object listing(String actor,String id,Listing.Request input,boolean save) {
        var p=product(actor,id,save);
        if (!input.sourceTask().equals(p.get("task_id"))) throw conflict("商品依据已更新，请刷新后重新预览");
        checkVersion(p,input.expectedVersion());
        Basis basis=s.decode(p.get("candidate"),new TypeReference<>(){});
        var shop=s.one("select time_zone from shop where tenant=? and id=?",s.tenant(),p.get("shop_id"));
        var date=LocalDate.now(ZoneId.of((String)shop.get("time_zone")));
        var pricing=s.json.valueToTree(p.get("pricing")==null?Map.of():s.decode(p.get("pricing"),OBJECT));
        if (!input.sourceTask().equals(pricing.path("inputs").path("sourceTask").asText())) pricing=s.json.createObjectNode();
        var trials=s.entitled(s.tenant(),"diagnosis")?s.db.queryForList("""
            select start_on,due_on,ad_budget,target_profit,criteria from review where tenant=? and product_id=? and start_on is not null
            and due_on>=? and currency=? order by start_on limit 1
            """,s.tenant(),id,date,basis.candidate.forecast().currency()):List.<Map<String,Object>>of();
        var pack=Listing.generate(input,basis,pricing,trials.isEmpty()?Map.of():trials.getFirst(),date);
        var key=UUID.nameUUIDFromBytes(s.encode(pack).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        if (save) {
            if (!key.equals(input.previewKey())) throw conflict("生成依据已变化，请重新预览后采用");
            saveDraft(id,p,Map.of("title",pack.title(),"description",pack.description(),"checks",String.join("；",pack.checks()),
                    "pack",pack,"adoptedBy",actor,"adoptedAt",Instant.now().toString()),false);
        }
        return Map.of("pack",pack,"previewKey",key);
    }
    Object price(String actor,String id,Price input,boolean save) {
        var product=product(actor,id,save);
        if (!input.sourceTask.equals(product.get("task_id"))) throw conflict("商品的报价基准已更新，请刷新档案后复算");
        Basis basis=s.decode(product.get("candidate"),new TypeReference<>(){});
        var quote=new LinkedHashMap<>(basis.candidate.quote());
        quote.put("price",input.price.toPlainString()); quote.put("ad",input.ad.toPlainString()); quote.put("target",input.target.toPlainString());
        var day=LocalDate.now(ZoneOffset.UTC);
        if (LocalDate.parse(quote.get("valid_until")).isBefore(day)) throw conflict("基准报价已过期，请用新报价重新评估");
        var proposal=Map.of("inputs",input,"forecast",Research.forecast(quote,day),
                "investment",Research.investment(quote,day,input.quantity,input.adReserve,input.capitalLimit,quote.get("currency")),"quoteBatch",basis.quoteBatch,"asOf",Instant.now().toString());
        if (save) s.db.update("update product set pricing=? where tenant=? and id=?",s.encode(proposal),s.tenant(),id);
        return proposal;
    }
    void review(String tenant,String id,String actor,Review review) {
        var p=product(actor,id,true);
        var candidate=s.json.valueToTree(s.decode(p.get("candidate"),OBJECT));
        var forecast=candidate.path("candidate").path("forecast");
        if (p.get("pricing")!=null) {
            var pricing=s.json.valueToTree(s.decode(p.get("pricing"),OBJECT));
            if (pricing.path("inputs").path("sourceTask").asText().equals(p.get("task_id"))) {
                forecast=pricing.path("forecast");
                ((com.fasterxml.jackson.databind.node.ObjectNode)candidate.path("candidate")).set("forecast",forecast);
                ((com.fasterxml.jackson.databind.node.ObjectNode)candidate).set("pricing",pricing);
            }
        }
        boolean trial=review.startOn!=null;
        if (trial) {
            if (review.adBudget==null || review.targetProfit==null || review.startOn.isAfter(review.dueOn) ||
                    review.startOn.plusDays(365).isBefore(review.dueOn)) throw bad("试卖需填写有效观察期、广告预算及每件目标利润");
            if (!s.db.queryForList("select id from review where tenant=? and product_id=? and start_on<=? and due_on>=?",
                    tenant,id,review.dueOn,review.startOn).isEmpty()) throw conflict("该商品在所选期间已有试卖计划");
        } else if (review.adBudget!=null || review.targetProfit!=null || review.dueOn.isBefore(LocalDate.now(ZoneOffset.UTC))) {
            throw bad("请核对复查日期及试卖起始日期");
        }
        s.db.update("""
            insert into review(tenant,id,product_id,due_on,criteria,owner_login,prediction,start_on,ad_budget,target_profit,currency)
            values (?,?,?,?,?,?,?,?,?,?,?)
            """,tenant,id(),id,review.dueOn,review.criteria,actor,s.encode(candidate),review.startOn,review.adBudget,review.targetProfit,
                forecast.path("currency").asText());
    }
    private Map<String,Object> trialTracking(Map<String,Object> review,List<Map<String,Object>> actual) {
        String currency=(String)review.get("currency");
        var data=actual.stream().filter(r->currency.equals(r.get("currency"))).findFirst().orElse(Map.of());
        var budget=(BigDecimal)review.get("ad_budget");
        var target=(BigDecimal)review.get("target_profit");
        var spent=(BigDecimal)data.get("ads"); var unit=(BigDecimal)data.get("perUnitProfit");
        List<String> alerts=new ArrayList<>();
        if (spent==null) alerts.add("缺少该币种的订单实绩");
        else {
            if (spent.compareTo(budget)>=0) alerts.add("广告花费已达预算");
            else if (spent.compareTo(budget.multiply(new BigDecimal("0.9")))>=0) alerts.add("广告花费已达预算的 90%");
            if (unit==null) alerts.add("缺少销量，暂不能核对每件利润");
            else if (((BigDecimal)data.get("profit")).compareTo(target.multiply(new BigDecimal(data.get("units").toString())))<0)
                alerts.add("每件贡献利润低于目标");
        }
        if (actual.stream().anyMatch(r->!currency.equals(r.get("currency"))))
            alerts.add("其他币种未计入本次试卖");
        var tracking=new LinkedHashMap<String,Object>();
        tracking.put("currency",currency); tracking.put("budget",budget); tracking.put("targetProfit",target);
        tracking.put("spent",spent); tracking.put("remaining",spent==null?null:budget.subtract(spent));
        tracking.put("perUnitProfit",unit); tracking.put("alerts",alerts);
        return tracking;
    }
    void due(String tenant) {
        s.scoped(tenant,() -> {
            if (!s.entitled(tenant,"diagnosis")) return null;
            s.lockWorkspace(tenant);
            var shops=s.db.queryForList("""
                select sh.id,sh.daily_owner,sh.time_zone from shop sh join membership m on m.tenant=sh.tenant and m.login=sh.daily_owner
                where sh.tenant=? and sh.enabled and m.active and m.role<>'VIEWER'
                """,tenant);
            for (var sh:shops) {
                String shop=(String)sh.get("id"), owner=(String)sh.get("daily_owner");
                LocalDate day=LocalDate.now(ZoneId.of((String)sh.get("time_zone"))).minusDays(1);
                if (!s.hasShop(owner,shop) || !s.rbac.has(tenant,owner,"ecom:diagnosis:generate")) continue;
                briefs.generate(shop,day,owner);
                if (!s.db.queryForList("select 1 from daily_report where tenant=? and shop_id=? and business_date=?",
                        tenant,shop,day).isEmpty()) continue;
                Instant known=Instant.now();
                s.db.update("insert into daily_report values (?,?,?,?,?,?)",tenant,shop,day,owner,Timestamp.from(known),s.encode(ledger.metrics(shop,"",known,day,day)));
            }
            if (!s.entitled(tenant,"research")) return null;
            var pending=s.db.queryForList("""
                select r.*,p.shop_id,p.sku,p.spec,sh.time_zone from review r join product p on p.tenant=r.tenant and p.id=r.product_id
                join membership m on m.tenant=r.tenant and m.login=r.owner_login and m.active and m.role<>'VIEWER'
                join shop sh on sh.id=p.shop_id and sh.tenant=r.tenant and sh.enabled
                where r.tenant=? and r.result is null and (r.due_on<=? or r.start_on<=?) order by r.due_on,r.id
                """,tenant,LocalDate.now(ZoneOffset.UTC).plusDays(1),LocalDate.now(ZoneOffset.UTC).plusDays(1));
            for (var r:pending) {
                String shop=(String)r.get("shop_id");
                String owner=(String)r.get("owner_login");
                if (!s.hasShop(owner,shop) || !s.rbac.has(tenant,owner,"ecom:product:review")) continue;
                if (s.db.queryForList("select id from product where tenant=? and id=? and "+s.productsFor(owner,"task_id"),
                        tenant,r.get("product_id")).isEmpty()) continue;
                LocalDate end=day(r,"due_on");
                boolean trial=r.get("start_on")!=null;
                LocalDate today=LocalDate.now(ZoneId.of((String)r.get("time_zone")));
                LocalDate from=trial?day(r,"start_on"):end.minusDays(13);
                if (trial && from.isAfter(today)) continue;
                if (!trial && end.isAfter(LocalDate.now(ZoneOffset.UTC))) continue;
                boolean monitoring=trial && !end.isBefore(today);
                if (monitoring && java.sql.Date.valueOf(today).equals(r.get("checked_on")) && s.db.queryForList(
                        "select 1 from order_revision where tenant=? and shop_id=? and imported_at>? limit 1",
                        tenant,shop,r.get("checked_at")).isEmpty()) continue;
                var known=Instant.now();
                var actual=ledger.productMetrics(r,known,from,monitoring?today:end);
                if (monitoring) {
                    var tracking=trialTracking(r,actual);
                    boolean alerting=!((List<?>)tracking.get("alerts")).isEmpty();
                    s.db.update("update review set tracking=?,checked_on=?,checked_at=?,alerting=? where tenant=? and id=?",
                            s.encode(tracking),today,Timestamp.from(known),alerting,tenant,r.get("id"));
                    continue;
                }
                var result=new LinkedHashMap<String,Object>();
                result.put("from",from); result.put("to",end); result.put("knownAt",known); result.put("actual",actual);
                result.put("prediction",s.decode(r.get("prediction"),OBJECT));
                result.put("note",actual.isEmpty()?"观察期内尚无该 SKU 的订单，请补充经营报表":"已汇总观察期内的订单，按复查标准核对试卖表现");
                if (trial) result.put("tracking",trialTracking(r,actual));
                s.db.update("update review set result=?,alerting=false,completed_at=current_timestamp(6) where tenant=? and id=? and result is null",s.encode(result),tenant,r.get("id"));
            }
            return null;
        });
    }
}
