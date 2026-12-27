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
                 @Size(max=600) String checks) {}
    record Review(@NotNull LocalDate dueOn,@NotBlank @Size(max=600) String criteria,LocalDate startOn,
                  @Positive @Digits(integer=10,fraction=6) BigDecimal adBudget,
                  @PositiveOrZero @Digits(integer=10,fraction=6) BigDecimal targetProfit) {}
    record Price(@NotBlank String sourceTask,@NotNull @DecimalMin("0.000001") @Digits(integer=10,fraction=6) BigDecimal price,
                 @NotNull @PositiveOrZero @Digits(integer=10,fraction=6) BigDecimal ad,
                 @NotNull @PositiveOrZero @Digits(integer=10,fraction=6) BigDecimal target) {}
    record Basis(Research.Candidate candidate,String reason,String quoteBatch) {}
    private static final TypeReference<Map<String,Object>> OBJECT=new TypeReference<>(){};
    private final Store s;
    Operations(Store s) { this.s=s; }

    List<Map<String,Object>> products(String actor) {
        String tenant=s.tenant();
        var products=s.db.queryForList("select id,shop_id,sku,spec,task_id,candidate,draft,pricing,(select time_zone from shop sh where sh.tenant=p.tenant and sh.id=p.shop_id) as time_zone from product p where tenant=? and shop_id in ("
                +VISIBLE_SHOPS+") order by sku,spec",tenant,tenant,actor);
        boolean diagnosis=s.entitled(tenant,"diagnosis");
        for (var p:products) {
            for (String field:List.of("candidate","draft","pricing")) if (p.get(field)!=null) p.put(field,s.decode(p.get(field),OBJECT));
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
                    else review.put("tracking",trialTracking(review,productMetrics(p,Instant.now(),from,end.isBefore(today)?end:today)));
                }
            }
            p.put("reviews",reviews);
        }
        return products;
    }
    private LocalDate day(Map<String,Object> row,String key) {
        return ((java.sql.Date)row.get(key)).toLocalDate();
    }
    private Map<String,Object> product(String actor,String id) {
        var p=s.one("select shop_id,task_id,sku,candidate,pricing from product where tenant=? and id=? for update",s.tenant(),id);
        s.checkShop(actor,(String)p.get("shop_id"));
        return p;
    }
    void draft(String actor,String id,Draft draft) {
        product(actor,id);
        s.db.update("update product set draft=? where tenant=? and id=?",s.encode(draft),s.tenant(),id);
    }
    Object price(String actor,String id,Price input,boolean save) {
        var product=product(actor,id);
        if (!input.sourceTask.equals(product.get("task_id"))) throw conflict("商品的报价基准已更新，请刷新档案后复算");
        Basis basis=s.decode(product.get("candidate"),new TypeReference<>(){});
        var quote=new LinkedHashMap<>(basis.candidate.quote());
        quote.put("price",input.price.toPlainString()); quote.put("ad",input.ad.toPlainString()); quote.put("target",input.target.toPlainString());
        var day=LocalDate.now(ZoneOffset.UTC);
        if (LocalDate.parse(quote.get("valid_until")).isBefore(day)) throw conflict("基准报价已过期，请用新报价重新评估");
        var proposal=Map.of("inputs",input,"forecast",Research.forecast(quote,day),"quoteBatch",basis.quoteBatch,"asOf",Instant.now().toString());
        if (save) s.db.update("update product set pricing=? where tenant=? and id=?",s.encode(proposal),s.tenant(),id);
        return proposal;
    }
    void review(String tenant,String id,String actor,Review review) {
        var p=product(actor,id);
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
    List<Map<String,Object>> metrics(String shop,String sku,Instant asOf,LocalDate from,LocalDate to) {
        return metrics(shop,sku,"",true,asOf,from,to);
    }
    private List<Map<String,Object>> productMetrics(Map<String,Object> p,Instant asOf,LocalDate from,LocalDate to) {
        String shop=(String)p.get("shop_id"), sku=(String)p.get("sku"), spec=(String)p.get("spec");
        boolean single=s.db.queryForObject("select count(*) from product where tenant=? and shop_id=? and sku=?",Integer.class,
                s.tenant(),shop,sku)==1;
        return metrics(shop,sku,spec,single,asOf,from,to);
    }
    private List<Map<String,Object>> metrics(String shop,String sku,String spec,boolean includeUnspecified,
                                             Instant asOf,LocalDate from,LocalDate to) {
        if (from.isAfter(to)) throw bad("开始日期不能晚于结束日期");
        var rows=s.db.queryForList("""
            with known as (
                select o.*,row_number() over(partition by tenant,shop_id,order_id,line_id order by revision_at desc) as revision_rank
                from order_revision o where tenant=? and shop_id=? and imported_at<=? and revision_at<=?
            )
            select currency,count(distinct order_id) as orders,sum(net_sales) as sales,
                case when count(quantity)=count(*) then sum(quantity) end as units,sum(ads) as ads,
                sum(net_sales-product_cost-logistics-fees-ads-after_sale) as profit from known
                where revision_rank=1 and business_date between ? and ? and (?='' or sku=?) and (?='' or spec=? or (spec='' and ?))
                group by currency order by currency
            """,s.tenant(),shop,Timestamp.from(asOf),Timestamp.from(asOf),from,to,sku,sku,spec,spec,includeUnspecified);
        for (var row:rows) {
            BigDecimal profit=(BigDecimal)row.get("profit");
            row.put("diagnosis",profit.signum()<0?"贡献利润为负，优先复核广告、履约成本和退款修订":"贡献利润为非负，仍需核对费用是否结清");
            if (row.get("units") instanceof Number units) {
                int scale=Math.max(0,Currency.getInstance(row.get("currency").toString()).getDefaultFractionDigits());
                row.put("perUnitProfit",profit.divide(BigDecimal.valueOf(units.longValue()),scale,RoundingMode.HALF_UP));
            }
        }
        return rows;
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
                if (!s.hasShop(owner,shop) || !s.db.queryForList("select 1 from daily_report where tenant=? and shop_id=? and business_date=?",
                        tenant,shop,day).isEmpty()) continue;
                Instant known=Instant.now();
                s.db.update("insert into daily_report values (?,?,?,?,?,?)",tenant,shop,day,owner,Timestamp.from(known),s.encode(metrics(shop,"",known,day,day)));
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
                if (!s.hasShop((String)r.get("owner_login"),shop)) continue;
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
                var actual=productMetrics(r,known,from,monitoring?today:end);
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
