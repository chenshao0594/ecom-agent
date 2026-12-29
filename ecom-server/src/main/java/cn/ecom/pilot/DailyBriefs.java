package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import jakarta.validation.constraints.*;
import org.springframework.stereotype.Service;
import java.math.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

@Service
class DailyBriefs {
    record Source(String batch,int line,long rows,String label) {}
    record Action(String kind,String subject,String title,String finding,String proposal,String criteria,String owner,
                  LocalDate reviewOn,int impact,int urgency,int evidence,List<Source> sources) {}
    record Decision(@Min(0) int version,@NotBlank @Pattern(regexp="EDITED|APPROVED|DEFERRED|DONE") String status,
                    @NotBlank @Size(max=800) String proposal,@NotBlank @Size(max=64) String owner,@NotNull LocalDate reviewOn,
                    @NotBlank @Size(max=600) String criteria,@Size(max=600) String reason) {}
    private static final TypeReference<Map<String,Object>> OBJECT=new TypeReference<>(){};
    private final Store s;
    private final SalesLedger ledger;
    DailyBriefs(Store s,SalesLedger ledger) { this.s=s; this.ledger=ledger; }

    LocalDate yesterday(Map<String,Object> shop) {
        return LocalDate.now(ZoneId.of((String)shop.get("time_zone"))).minusDays(1);
    }
    void generate(String shop,LocalDate day,String owner) {
        String tenant=s.tenant();
        var latest=s.db.queryForList("""
            select id,revision,source_count,stock_revision,payload from daily_brief where tenant=? and shop_id=? and business_date=?
            order by revision desc limit 1
            """,tenant,shop,day);
        long count=s.db.queryForObject("select count(*) from material where tenant=? and shop_id=? and kind in ('OBSERVATION','SALES','PERFORMANCE')",
                Long.class,tenant,shop);
        var last=latest.isEmpty()?null:latest.getFirst();
        var now=Instant.now();
        // A batch can become stale without a new sync. Count both boundaries independently.
        var runs=s.db.queryForList("""
            select c.id,r.seq as latest,
                sum(case when w.observed_at<? then 1 else 0 end) stale,
                sum(case when w.observed_at>? then 1 else 0 end) future_rows
            from platform_connection c join platform_sync r on r.tenant=c.tenant and r.connection_id=c.id
            left join platform_stock w on w.tenant=r.tenant and w.run_id=r.id
            where c.tenant=? and c.shop_id=? and c.enabled and r.seq=(
                select max(x.seq) from platform_sync x where x.tenant=c.tenant and x.connection_id=c.id and x.state='SUCCEEDED')
            group by c.id,r.seq order by c.id""",Timestamp.from(now.minus(StockPlanning.MAX_AGE)),
                Timestamp.from(now.plus(StockPlanning.CLOCK_SKEW)),tenant,shop);
        var stockRevision=TikTokShop.digest(s.encode(runs)+s.shopToday(shop));
        if (last!=null && ((Number)last.get("source_count")).longValue()==count && stockRevision.equals(last.get("stock_revision"))) return;
        var previous=day.minusDays(1);
        var current=ledger.metrics(shop,"",now,day,day);
        var prior=ledger.metrics(shop,"",now,previous,previous);
        var actions=new ArrayList<Action>();
        var stockRefs=new TreeMap<String,String>();
        observations(shop,day,owner,actions,stockRefs,now);
        var sources=s.db.queryForList(SalesLedger.KNOWN_ORDERS+"""
            select currency,material_id,min(line) as first_line,count(*) as row_count from known
            where revision_rank=1 and business_date between ? and ? group by currency,material_id order by currency,material_id
            """,tenant,shop,Timestamp.from(now),Timestamp.from(now),previous,day);
        var refs=new TreeMap<String,List<Source>>();
        for (var r:sources) refs.computeIfAbsent((String)r.get("currency"),k->new ArrayList<>()).add(
                new Source((String)r.get("material_id"),((Number)r.get("first_line")).intValue(),
                        ((Number)r.get("row_count")).longValue(),"两日有效订单行"));
        for (var period:List.of(current,prior)) for (var row:period) {
            if (row.get("expenseSources") instanceof List<?> sourcesForDay)
                for (var source:sourcesForDay) refs.computeIfAbsent((String)row.get("currency"),k->new ArrayList<>()).add((Source)source);
        }
        conversion(shop,previous,day,now,owner,actions);
        financial(current,prior,refs,day,owner,actions);
        actions.sort(Comparator.comparingInt(Action::impact).thenComparingInt(Action::urgency)
                .thenComparingInt(Action::evidence).reversed().thenComparing(Action::kind).thenComparing(Action::subject));
        var chosen=actions.stream().limit(3).toList();
        var body=new LinkedHashMap<String,Object>(Map.of("current",current,"previous",prior,"changes",changes(current,prior),"sources",refs,"actions",chosen));
        var next=s.decode(s.encode(body),OBJECT);
        int revision=1;
        Map<String,Object> old=null;
        if (last!=null) {
            old=s.decode(last.get("payload"),OBJECT);
            // Identical refreshes keep the original evidence and decision history.
            old.remove("stockRefs");
            if (old.equals(next)) {
                s.db.update("update daily_brief set source_count=?,stock_revision=? where tenant=? and id=?",count,stockRevision,tenant,last.get("id")); return;
            }
            revision=((Number)last.get("revision")).intValue()+1;
        }
        if (!stockRefs.isEmpty()) body.put("stockRefs",stockRefs);
        String payload=s.encode(body);
        String id=Store.id();
        s.db.update("insert into daily_brief(tenant,shop_id,business_date,revision,id,source_count,stock_revision,known_at,payload) values (?,?,?,?,?,?,?,?,?)",
                tenant,shop,day,revision,id,count,stockRevision,Timestamp.from(now),payload);
        // Carry forward the decision trail only for recommendations with the same evidence and terms.
        if (old!=null) {
            var before=(List<?>)old.get("actions"); var after=(List<?>)next.get("actions");
            for (int i=0;i<after.size();i++) {
                int j=before.indexOf(after.get(i));
                if (j>=0) s.db.update("""
                    insert into daily_decision(tenant,brief_id,action_no,version,actor,decided_at,decision)
                    select tenant,?,?,version,actor,decided_at,decision from daily_decision where tenant=? and brief_id=? and action_no=?
                    """,id,i,tenant,last.get("id"),j);
            }
        }
    }

    private Map<String,Map<String,BigDecimal>> changes(List<Map<String,Object>> current,List<Map<String,Object>> prior) {
        var result=new TreeMap<String,Map<String,BigDecimal>>();
        for (var today:current) for (var yesterday:prior) {
            String currency=(String)today.get("currency");
            if (!currency.equals(yesterday.get("currency"))) continue;
            var delta=new LinkedHashMap<String,BigDecimal>();
            for (String key:List.of("sales","profit","ads","refundRate","fixedExpenses","operatingProfit")) {
                if (("profit".equals(key)||"ads".equals(key)) && !comparable(today,yesterday)) continue;
                if (!(today.get(key) instanceof BigDecimal a) || !(yesterday.get(key) instanceof BigDecimal b)) continue;
                var difference=a.subtract(b);
                delta.put(key,difference);
                if (!key.equals("refundRate") && b.signum()>0)
                    delta.put(key+"Pct",difference.movePointRight(2).divide(b,2,RoundingMode.HALF_UP));
            }
            result.put(currency,delta);
        }
        return result;
    }

    private void observations(String shop,LocalDate day,String owner,List<Action> actions,Map<String,String> stockRefs,Instant now) {
        // A new row replaces that SKU's full observation for the day, including cleared groups.
        var rows=s.db.queryForList("""
            select * from (select o.*,row_number() over(partition by sku order by seq desc) as rn
                from daily_observation o where tenant=? and shop_id=? and business_date=?) obs where rn=1 order by sku
            """,s.tenant(),shop,day);
        for (var r:rows) {
            Map<String,String> data=s.decode(r.get("data"),new TypeReference<>(){});
            String sku=(String)r.get("sku");
            var source=List.of(new Source((String)r.get("material_id"),((Number)r.get("line")).intValue(),1,"经营观察"));
            StockPlanning.resolve(s,shop,sku,day,data,now);
            if (data.containsKey("stockRun")) stockRefs.put(sku,StockPlanning.reference(data));
            if (data.containsKey("stockIssue")) {
                actions.add(new Action("STOCK",sku,sku+" 需核实库存来源",data.get("stockIssue"),
                        "核实平台连接、SKU 与仓库，重新同步后生成清单。","获得与观察日匹配的可售量。",owner,day.plusDays(1),2,3,1,source));
            } else if (!data.getOrDefault("avg_daily_units","").isEmpty()) {
                var velocity=new BigDecimal(data.get("avg_daily_units"));
                var e=StockPlanning.estimate(data);
                if (e.gap().signum()>0) {
                    actions.add(new Action("STOCK",sku,sku+" 可能断货",StockPlanning.explain(data,e),
                            "核实共享库存、在途和调拨，再比较加急费用与可挽回的贡献利润。","补货到仓前可售量覆盖预测需求，或记录接受缺口的原因。",
                            owner,day.plusDays(2),e.gap().compareTo(velocity)>=0?3:2,e.cover().compareTo(BigDecimal.valueOf(3))<=0?3:2,2,source));
                }
            }
            if (!data.getOrDefault("issue_count","").isEmpty()) {
                int n=Integer.parseInt(data.get("issue_count")), sample=Integer.parseInt(data.get("feedback_sample"));
                if (n>=2) actions.add(new Action("FEEDBACK",sku,sku+" 买家反馈重复出现",
                        sample+" 条反馈中 "+n+" 条涉及「"+data.get("issue_reason")+"」。",
                        "抽查评论与退货原因，核对实物、包装及页面。展示问题更新资料，实物偏差交供应商核查。",
                        "比较修改前后下单批次在相同观察期内的同类退货率。",owner,day.plusDays(7),
                        n*2>=sample?3:2,1,Math.min(n,100),source));
            }
        }
    }
    private record Traffic(long visits,long orders,Source source) {
        String display() { return orders+"/"+visits+"（"+BigDecimal.valueOf(orders).movePointRight(2)
                .divide(BigDecimal.valueOf(visits),2,RoundingMode.HALF_UP)+"%）"; }
    }
    private void conversion(String shop,LocalDate previous,LocalDate day,Instant now,String owner,List<Action> actions) {
        var baseline=new HashMap<String,Traffic>();
        for (var r:ShopPerformance.known(s,s.tenant(),shop,previous,day,now)) {
            var data=s.decode(r.get("data"),new TypeReference<Map<String,String>>(){});
            if (data.getOrDefault("sessions","").isBlank() || "0".equals(data.get("sessions"))) continue;
            var point=new Traffic(Long.parseLong(data.get("sessions")),Long.parseLong(data.get("converting_sessions")),
                    new Source((String)r.get("material_id"),((Number)r.get("line")).intValue(),1,"下单会话 "+r.get("business_date")));
            var cur=(String)r.get("currency");
            if (previous.toString().equals(r.get("business_date").toString())) { baseline.put(cur,point); continue; }
            var before=baseline.get(cur);
            if (before==null || point.orders*before.visits>=before.orders*point.visits) continue;
            actions.add(new Action("CONVERSION",cur,cur+" 下单会话转化率下降",
                    "前日 "+before.display()+"，当日 "+point.display()+"。两日波动不能直接判定原因。",
                    "核对流量来源、优惠与缺货情况，比较同一受众的点击、加购和购买漏斗。","按相同客群和观察窗口复测下单会话转化率。",
                    owner,day.plusDays(2),1,2,(int)Math.min(100,Math.min(before.visits,point.visits)),List.of(before.source,point.source)));
        }
    }
    private boolean comparable(Map<String,Object> a,Map<String,Object> b) {
        return a.containsKey("unallocatedAds")==b.containsKey("unallocatedAds");
    }
    private void financial(List<Map<String,Object>> current,List<Map<String,Object>> prior,Map<String,List<Source>> refs,
                           LocalDate day,String owner,List<Action> actions) {
        for (var row:current) {
            String cur=(String)row.get("currency");
            var previous=prior.stream().filter(r->cur.equals(r.get("currency"))).findFirst();
            if (row.get("refundRate") instanceof BigDecimal rate && previous.isPresent()
                    && previous.get().get("refundRate") instanceof BigDecimal before && rate.compareTo(before)>0) {
                actions.add(new Action("REFUND",cur,cur+" 退款率上升",
                        "前日 "+before+"%，当日 "+rate+"%。近期订单的退款可能仍在发生。",
                        "按订单批次、SKU 与退货原因复查，排除新旧订单观察时长不同的影响。",
                        "比较相同售后观察窗口的退款率和退款损失。",owner,day.plusDays(7),
                        1,1,Math.min(100,((Number)row.get("orders")).intValue()),refs.get(cur)));
            }
            var prev=previous.filter(r->comparable(row,r));
            var profit=(BigDecimal)row.get("profit");
            boolean falling=prev.isPresent() && profit.compareTo((BigDecimal)prev.get().get("profit"))<0;
            if (!falling && profit.signum()>=0) continue;
            String detail="当日贡献利润 "+profit.stripTrailingZeros().toPlainString()+" "+cur;
            if (prev.isPresent()) detail+="，前日 "+((BigDecimal)prev.get().get("profit")).stripTrailingZeros().toPlainString()+" "+cur;
            detail+="。当日广告费 "+((BigDecimal)row.get("ads")).stripTrailingZeros().toPlainString()+" "+cur+"。";
            actions.add(new Action("PROFIT",cur,cur+(profit.signum()<0?" 贡献利润为负":" 贡献利润下降"),detail,
                    "按商品和广告组拆分广告、折扣、商品组合与退款的变化，确认原因后再调整预算。",
                    "用可追溯订单解释利润变化，并在下一次复查核对效果。",owner,day.plusDays(2),
                    profit.signum()<0?3:2,2,Math.min(100,((Number)row.get("orders")).intValue()),refs.get(cur)));
        }
    }

    List<Map<String,Object>> read(String shop,LocalDate day) {
        var rows=s.db.queryForList("""
            select id,revision,business_date,known_at,payload from daily_brief where tenant=? and shop_id=? and business_date=?
            order by revision desc
            """,s.tenant(),shop,day);
        for (var r:rows) {
            r.put("payload",s.decode(r.get("payload"),OBJECT));
            var history=s.db.queryForList("""
                select action_no,version,actor,decided_at,decision from daily_decision where tenant=? and brief_id=?
                order by action_no,version desc
                """,s.tenant(),r.get("id"));
            for (var d:history) d.put("decision",s.decode(d.get("decision"),OBJECT));
            r.put("history",history);
        }
        return rows;
    }
    void decide(String shop,String brief,int index,String actor,Decision input) {
        var row=s.one("select revision,business_date,payload from daily_brief where tenant=? and shop_id=? and id=?",s.tenant(),shop,brief);
        var latest=s.one("select max(revision) as rev from daily_brief where tenant=? and shop_id=? and business_date=?",s.tenant(),shop,row.get("business_date"));
        if (!latest.get("rev").equals(row.get("revision"))) throw Store.conflict("清单已有新版本，请重新核对");
        var actions=(List<?>)s.decode(row.get("payload"),OBJECT).get("actions");
        if (index<0 || index>=actions.size()) throw Store.bad("行动不存在");
        if (input.status.equals("DEFERRED") && (input.reason==null || input.reason.isBlank())) throw Store.bad("请填写暂缓原因");
        if (input.reviewOn.isBefore(((java.sql.Date)row.get("business_date")).toLocalDate())) throw Store.bad("复查日不能早于经营日期");
        if (!s.rbac.has(s.tenant(),input.owner,"ecom:diagnosis:update") || !s.hasShop(input.owner,shop)) throw Store.bad("负责人须为有该店铺操作权限的成员");
        int version=s.db.queryForObject("select coalesce(max(version),0) from daily_decision where tenant=? and brief_id=? and action_no=?",
                Integer.class,s.tenant(),brief,index);
        if (version!=input.version) throw Store.conflict("行动已被修改，请刷新");
        s.db.update("insert into daily_decision(tenant,brief_id,action_no,version,actor,decision) values (?,?,?,?,?,?)",
                s.tenant(),brief,index,version+1,actor,s.encode(input));
    }
}
