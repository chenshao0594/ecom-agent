package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.math.*;
import java.security.Principal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.function.Function;

import static cn.ecom.pilot.AdExperiments.*;
import static cn.ecom.pilot.Store.*;

/** Check a merchant's group assignment against independent order revisions and campaign reports.
 * Only the order amounts and spend are observed. The difference in contribution is an estimate.
 */
@RestController
@RequestMapping("/api/w/{tenant}/shops/{shop}/experiments/{id}/contribution")
class AdContribution {
    private static final String READ="@ss.hasPermission('ecom:product:query') and @ss.hasPermission('ecom:diagnosis:query')"
            +" and @ss.hasPermission('ecom:sync:ads') and @ss.hasPermission('ecom:sync:query')"
            +" and @ss.hasPermission('ecom:material:download')";
    private final Store s;
    AdContribution(Store s) { this.s=s; }

    record Assignment(@NotNull @Size(max=500) List<@NotBlank @Size(max=160) String> exposed,
                      @NotNull @Size(max=500) List<@NotBlank @Size(max=160) String> holdout,boolean certified,
                      @Size(max=500000) String roster) {
        Assignment(List<String> exposed,List<String> holdout,boolean certified) {this(exposed,holdout,certified,null);}
    }
    record Order(String order,boolean exposed,LocalDate day,String material,int line,boolean refunded,
                 BigDecimal sales,BigDecimal directCosts,BigDecimal allocatedAds) {}
    record Day(LocalDate day,String id,int revision,BigDecimal spend) {}
    record Group(int audience,int orders,int refunds,BigDecimal sales,BigDecimal directCosts,
                 BigDecimal allocatedAds,BigDecimal beforeAds) {}
    record Report(String currency,String zone,boolean demo,Group exposed,Group holdout,BigDecimal scaledControl,
                  BigDecimal spend,BigDecimal spendDifference,BigDecimal estimatedContribution,
                  boolean uncertain,List<Order> orders,List<Day> daily,
                  @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                  String rosterDigest) {}
    private record Source(String shop,String id,String actor,String zone,String sku,String spec,Trial trial,JsonNode result) {}

    private <T> T visible(String tenant,String shop,String id,String actor,boolean write,Function<Source,T> body) {
        return s.feature(tenant,actor,shop,write,"diagnosis",()->{
            s.require(tenant,actor,"research");
            s.checkShop(actor,shop);
            if (write) OperatingPlans.writable(s,shop,actor);
            var row=s.one("""
                    select e.product_id,e.inputs,e.result,p.sku,p.spec,sh.time_zone
                    from ad_experiment e join product p on p.tenant=e.tenant and p.shop_id=e.shop_id and p.id=e.product_id
                    join shop sh on sh.tenant=e.tenant and sh.id=e.shop_id
                    where e.tenant=? and e.shop_id=? and e.id=? and
                    """+s.scope(actor,"experiment","e.actor"),tenant,shop,id);
            s.checkProduct(actor,(String)row.get("product_id"));
            return body.apply(new Source(shop,id,actor,(String)row.get("time_zone"),(String)row.get("sku"),
                    (String)row.get("spec"),s.decode(row.get("inputs"),new TypeReference<Trial>(){}),
                    s.decode(row.get("result"),new TypeReference<JsonNode>(){})));
        });
    }

    record Preview(Report report,int revision,String digest) {}
    record Save(@NotNull @Valid Assignment input,@NotNull @Min(0) Integer revision,
                @NotBlank @Pattern(regexp="[0-9a-f]{64}") String digest) {}
    record Archive(int revision,int latest,Instant checkedAt,String actor,Report report,boolean current) {}

    @PreAuthorize(READ)
    @PostMapping("/preview")
    Object preview(@PathVariable String tenant,@PathVariable String shop,@PathVariable String id,
                   @Valid @RequestBody Assignment input,Principal actor) {
        return visible(tenant,shop,id,actor.getName(),false,src->{
            var report=calculate(src,input);
            return new Preview(report,latest(src),TikTokShop.digest(s.encode(report)));
        });
    }

    @PreAuthorize(READ)
    @GetMapping
    Object history(@PathVariable String tenant,@PathVariable String shop,@PathVariable String id,
                   @RequestParam(required=false) Integer revision,Principal actor) {
        return visible(tenant,shop,id,actor.getName(),false,src->{
            int latest=latest(src);
            if (revision==null && latest==0) return new Archive(0,0,null,"",null,false);
            return archive(src,revision==null?latest:revision,latest);
        });
    }

    @PreAuthorize(READ+" and @ss.hasPermission('ecom:diagnosis:experiment')")
    @PostMapping
    Object save(@PathVariable String tenant,@PathVariable String shop,@PathVariable String id,
                @Valid @RequestBody Save request,Principal actor) {
        return visible(tenant,shop,id,actor.getName(),true,src->{
            // The workspace write lock serializes this calculation with imports, report revisions and other saves.
            int previous=latest(src);
            var report=calculate(src,request.input);
            String payload=s.encode(report);
            if (!request.digest.equals(TikTokShop.digest(payload))) throw conflict("订单、分组表或广告日报已变更，请重新复算");
            if (previous>0) {
                var current=archive(src,previous,previous);
                if (report.equals(current.report)) return current;
            }
            if (request.revision!=previous) throw conflict("其他成员已保存新版本，请查看最新记录后重新复算");
            int next=previous+1;
            s.db.update("""
                    insert into ad_contribution(tenant,shop_id,experiment_id,revision,actor,payload)
                    values(?,?,?,?,?,?)
                    """,tenant,shop,id,next,src.actor,payload);
            claims(src,next,report);
            s.record(tenant,src.actor,id,"保存广告实验台账复算 v"+next);
            return archive(src,next,next);
        });
    }

    private int latest(Source src) {
        return s.db.queryForObject("""
                select coalesce(max(revision),0) from ad_contribution
                where tenant=? and shop_id=? and experiment_id=?
                """,Integer.class,s.tenant(),src.shop,src.id);
    }

    private Archive archive(Source src,int revision,int latest) {
        var row=s.one("""
                select checked_at,actor,payload from ad_contribution
                where tenant=? and shop_id=? and experiment_id=? and revision=? and
                """+s.scope(src.actor,"experiment","actor"),s.tenant(),src.shop,src.id,revision);
        var report=s.decode(row.get("payload"),new TypeReference<Report>(){});
        // Re-evaluate current document scopes even when the amount is an older snapshot.
        var ids=report.orders.stream().map(Order::material).distinct().toList();
        var params=new ArrayList<Object>(List.of(s.tenant(),src.shop));
        params.addAll(ids);
        var count=s.db.queryForObject("""
                select count(*) from material where tenant=? and shop_id=? and kind='SALES' and id in (%s) and %s
                """.formatted(String.join(",",Collections.nCopies(ids.size(),"?")),
                        s.scope(src.actor,"material","created_by")),Integer.class,params.toArray());
        if (count!=ids.size()) throw conflict("复算依据不可见，请核对资料权限");
        return new Archive(revision,latest,((Timestamp)row.get("checked_at")).toInstant(),(String)row.get("actor"),report,
                revision==latest && current(s,src.shop,src.trial,src.zone,src.sku,src.spec,report));
    }

    private void claims(Source src,int revision,Report report) {
        // Release only this experiment's old assignment. A conflict rolls back the entire revision,
        // including the release, so a failed correction cannot free a different experiment's orders.
        s.db.update("delete from ad_contribution_claim where tenant=? and shop_id=? and experiment_id=?",
                s.tenant(),src.shop,src.id);
        var keys=new ArrayList<Object[]>();
        for (var o:report.orders) keys.add(new Object[]{s.tenant(),src.shop,"ORDER",o.order,src.id,revision});
        String campaign=Objects.toString(src.trial.advertiser(),"DEMO")+"/"+src.trial.campaign()+"/";
        for (var d:report.daily) keys.add(new Object[]{s.tenant(),src.shop,"SPEND",campaign+d.day,src.id,revision});
        try {
            s.db.batchUpdate("""
                    insert into ad_contribution_claim(tenant,shop_id,kind,ref_key,experiment_id,revision)
                    values(?,?,?,?,?,?)
                    """,keys);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw conflict("订单或同一广告主、活动的当日花费已被其他实验占用，请核对分组");
        }
    }

    static SortedMap<String,Boolean> membership(Trial trial,Assignment input) {
        var c=trial.control();
        if (c==null || !Boolean.TRUE.equals(c.randomized())) throw bad("实验须已确认同期独立随机分组");
        if (!input.certified) throw bad("请核对每人一单一件、完整分组及活动专用条件");
        if (c.orders()!=input.exposed.size() || c.baselineOrders()!=input.holdout.size())
            throw bad("两组订单数必须分别等于登记的下单人数");
        var result=new TreeMap<String,Boolean>();
        for (boolean exposed:List.of(true,false)) for (String id:exposed?input.exposed:input.holdout) {
            if (!id.equals(id.strip()) || id.chars().anyMatch(Character::isISOControl))
                throw bad("订单号不得含首尾空格、换行或控制符");
            if (result.put(id,exposed)!=null) throw bad("同一订单不能重复或同时归入两组");
        }
        if (result.isEmpty() || result.size()>500) throw bad("请提供两组合计 1 至 500 笔订单");
        return result;
    }

    // Internal validity check only. No ledger data is ever copied to a budget proposal.
    static boolean current(Store s,String shop,Trial trial,String zone,String sku,String spec,Report report) {
        if (!zone.equals(report.zone)) return false;
        var members=new TreeMap<String,Boolean>();
        for (var line:report.orders) members.put(line.order,line.exposed);
        try {
            var days=daily(s,shop,trial,zone);
            if (days.size()!=report.daily.size()) return false;
            for (var day:report.daily) {
                var row=days.get(day.day);
                if (row==null || !day.id.equals(row.get("id")) || !Objects.equals(day.revision,row.get("revision"))
                        || day.spend.compareTo((BigDecimal)row.get("spend"))!=0) return false;
            }
            // Compare immutable material/line references as well as the amounts, even for hidden corrections.
            return report.orders.equals(orders(s,shop,trial,sku,spec,members,"1=1"));
        } catch (org.springframework.web.server.ResponseStatusException changed) {
            return false;
        }
    }

    private Report calculate(Source src,Assignment input) {
        var trial=src.trial;
        if (!src.zone.equals(src.result.path("timeZone").asText()) || !src.result.hasNonNull("assessedOn")
                || !trial.end().isBefore(LocalDate.parse(src.result.get("assessedOn").asText())))
            throw conflict("实验登记时尚未结束或时区不一致，请按完整的店铺日期重新登记");
        var roster=input.roster()==null?null:AdRoster.parse(src.id,trial.control(),input);
        var members=membership(trial,roster==null?input:roster.buyers());
        String rosterDigest=roster==null?null:roster.digest();
        if (roster==null) {
            // Recalculating refunds can reuse the same assignment, but cannot silently drop its evidence.
            int last=latest(src);
            if (last>0) {
                var row=s.one("select payload from ad_contribution where tenant=? and shop_id=? and experiment_id=? and revision=?",
                        s.tenant(),src.shop,src.id,last);
                var prior=s.decode(row.get("payload"),new TypeReference<Report>(){});
                if (prior.rosterDigest()!=null) {
                    var previous=new TreeMap<String,Boolean>();
                    for (var line:prior.orders()) previous.put(line.order(),line.exposed());
                    if (!members.equals(previous)) throw conflict("该实验已使用分组表，更改名单请重新导入");
                    rosterDigest=prior.rosterDigest();
                }
            }
        }
        var spending=daily(s,src.shop,trial,src.zone);
        if (trial.start().datesUntil(trial.end().plusDays(1)).anyMatch(d->!spending.containsKey(d)))
            throw conflict("请先补齐该广告主、活动、币种与时区的整期 TikTok Shop 广告日报");
        var days=spending.entrySet().stream().map(e->{
            var data=e.getValue();
            return new Day(e.getKey(),(String)data.get("id"),(int)data.get("revision"),(BigDecimal)data.get("spend"));
        }).toList();
        return summarize(trial,src.zone,orders(s,src.shop,trial,src.sku,src.spec,members,s.scope(src.actor,"material","m.created_by")),days,rosterDigest);
    }

    private static List<Order> orders(Store s,String shop,Trial trial,String sku,String spec,SortedMap<String,Boolean> members,String scope) {
        // Rank revisions before applying the period, SKU, currency or material scope. A hidden
        // correction must never silently bring a superseded visible amount back into a result.
        String markers=String.join(",",Collections.nCopies(members.size(),"?"));
        var cutoff=Timestamp.from(Instant.now());
        var params=new ArrayList<Object>(List.of(s.tenant(),shop,cutoff,cutoff));
        params.addAll(members.keySet());
        var rows=s.db.queryForList("""
                with versions as (
                    select o.*,row_number() over(partition by order_id,line_id order by revision_at desc) as rn
                    from order_revision o where tenant=? and shop_id=? and imported_at<=? and revision_at<=?
                    and order_id in (%s)
                ), latest_items as (
                    select v.*,count(*) over(partition by order_id) as line_count from versions v where rn=1
                )
                select a.* from latest_items a join material m on m.tenant=a.tenant and m.shop_id=a.shop_id and m.id=a.material_id
                where m.kind='SALES' and %s
                """.formatted(markers,scope),params.toArray());
        boolean single=s.db.queryForObject("select count(*) from product where tenant=? and shop_id=? and sku=?",
                Integer.class,s.tenant(),shop,sku)==1;
        var known=new TreeMap<String,Order>();
        for (var r:rows) {
            String id=(String)r.get("order_id");
            LocalDate date=LocalDate.parse(r.get("business_date").toString());
            if (!members.containsKey(id) || ((Number)r.get("line_count")).intValue()!=1
                    || !Integer.valueOf(1).equals(r.get("quantity")) || r.get("refunded")==null
                    || date.isBefore(trial.start()) || date.isAfter(trial.end())
                    || !trial.currency().equals(r.get("currency")) || !sku.equals(r.get("sku"))
                    || !(spec.equals(r.get("spec")) || single && "".equals(r.get("spec"))))
                throw conflict("核对失败，请检查订单的日期、币种、商品规格、单行单件及退款标记");
            var direct=((BigDecimal)r.get("product_cost")).add((BigDecimal)r.get("logistics"))
                    .add((BigDecimal)r.get("fees")).add((BigDecimal)r.get("after_sale"));
            known.put(id,new Order(id,members.get(id),date,(String)r.get("material_id"),(int)r.get("line"),
                    Boolean.TRUE.equals(r.get("refunded")),(BigDecimal)r.get("net_sales"),direct,(BigDecimal)r.get("ads")));
        }
        if (known.size()!=members.size()) throw conflict("订单缺失或不可见，请核对销售台账和资料权限");
        return List.copyOf(known.values());
    }

    static Report summarize(Trial trial,String zone,List<Order> orders,List<Day> daily,String rosterDigest) {
        var c=trial.control();
        var exposed=group(orders,true,c.audience());
        var holdout=group(orders,false,c.baselineAudience());
        var spend=daily.stream().map(Day::spend).reduce(BigDecimal.ZERO,BigDecimal::add);
        var denominator=BigDecimal.valueOf(c.baselineAudience());
        var control=holdout.beforeAds.multiply(BigDecimal.valueOf(c.audience()));
        // Use actual daily spend exactly once. Existing line-level ad allocation is shown for reference.
        var profit=exposed.beforeAds.subtract(spend).multiply(denominator).subtract(control);
        var uncertain=Math.min(c.audience(),c.baselineAudience())<MIN_GROUP_FOR_SCALING || AdLift.interval(c).low().signum()<=0;
        return new Report(trial.currency(),zone,trial.advertiser()==null,exposed,holdout,control.divide(denominator,6,RoundingMode.HALF_UP),
                spend,spend.subtract(trial.spend()),profit.divide(denominator,6,RoundingMode.HALF_UP),uncertain,orders,daily,rosterDigest);
    }

    private static Group group(List<Order> orders,boolean exposed,int audience) {
        int count=0,refunds=0;
        var sales=BigDecimal.ZERO;
        var costs=BigDecimal.ZERO;
        var ads=BigDecimal.ZERO;
        for (var order:orders) if (order.exposed==exposed) {
            count++;
            if (order.refunded) refunds++;
            sales=sales.add(order.sales);
            costs=costs.add(order.directCosts);
            ads=ads.add(order.allocatedAds);
        }
        return new Group(audience,count,refunds,sales,costs,ads,sales.subtract(costs));
    }
}
