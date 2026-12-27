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
            select id,revision,source_count,payload from daily_brief where tenant=? and shop_id=? and business_date=?
            order by revision desc limit 1
            """,tenant,shop,day);
        long count=s.db.queryForObject("select count(*) from material where tenant=? and shop_id=? and kind in ('OBSERVATION','SALES')",
                Long.class,tenant,shop);
        var last=latest.isEmpty()?null:latest.getFirst();
        if (last!=null && ((Number)last.get("source_count")).longValue()==count) return;
        var now=Instant.now();
        var previous=day.minusDays(1);
        var current=ledger.metrics(shop,"",now,day,day);
        var prior=ledger.metrics(shop,"",now,previous,previous);
        var actions=new ArrayList<Action>();
        observations(shop,day,owner,actions);
        var sources=s.db.queryForList(SalesLedger.KNOWN_ORDERS+"""
            select currency,material_id,min(line) as first_line,count(*) as row_count from known
            where revision_rank=1 and business_date between ? and ? group by currency,material_id order by currency,material_id
            """,tenant,shop,Timestamp.from(now),Timestamp.from(now),previous,day);
        var refs=new TreeMap<String,List<Source>>();
        for (var r:sources) refs.computeIfAbsent((String)r.get("currency"),k->new ArrayList<>()).add(
                new Source((String)r.get("material_id"),((Number)r.get("first_line")).intValue(),
                        ((Number)r.get("row_count")).longValue(),"两日有效订单行"));
        financial(current,prior,refs,day,owner,actions);
        actions.sort(Comparator.comparingInt(Action::impact).thenComparingInt(Action::urgency)
                .thenComparingInt(Action::evidence).reversed().thenComparing(Action::kind).thenComparing(Action::subject));
        var chosen=actions.stream().limit(3).toList();
        String payload=s.encode(Map.of("current",current,"previous",prior,"changes",changes(current,prior),"sources",refs,"actions",chosen));
        var next=s.decode(payload,OBJECT);
        int revision=1;
        Map<String,Object> old=null;
        if (last!=null) {
            old=s.decode(last.get("payload"),OBJECT);
            if (old.equals(next)) {
                s.db.update("update daily_brief set source_count=? where tenant=? and id=?",count,tenant,last.get("id")); return;
            }
            revision=((Number)last.get("revision")).intValue()+1;
        }
        String id=Store.id();
        s.db.update("insert into daily_brief(tenant,shop_id,business_date,revision,id,source_count,known_at,payload) values (?,?,?,?,?,?,?,?)",
                tenant,shop,day,revision,id,count,Timestamp.from(now),payload);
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
            for (String key:List.of("sales","profit","ads","refundRate")) {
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

    private void observations(String shop,LocalDate day,String owner,List<Action> actions) {
        // A new row replaces that SKU's full observation for the day, including cleared groups.
        var rows=s.db.queryForList("""
            select * from (select o.*,row_number() over(partition by sku order by seq desc) as rn
                from daily_observation o where tenant=? and shop_id=? and business_date=?) obs where rn=1 order by sku
            """,s.tenant(),shop,day);
        for (var r:rows) {
            Map<String,String> data=s.decode(r.get("data"),new TypeReference<>(){});
            String sku=(String)r.get("sku");
            var source=List.of(new Source((String)r.get("material_id"),((Number)r.get("line")).intValue(),1,"经营观察"));
            if (!data.getOrDefault("avg_daily_units","").isEmpty()) {
                var velocity=new BigDecimal(data.get("avg_daily_units"));
                var stock=new BigDecimal(data.get("available_units"));
                var lead=new BigDecimal(data.get("replenishment_days"));
                var gap=velocity.multiply(lead).subtract(stock);
                if (gap.signum()>0) {
                    var cover=stock.divide(velocity,1,RoundingMode.HALF_UP);
                    actions.add(new Action("STOCK",sku,sku+" 可能断货",
                            "可售 "+stock+" 件，日均 "+velocity+" 件，可支撑约 "+cover+" 天；补货 "+lead+" 天后可售。需求稳定且无其他补货时，预计缺口 "+gap.setScale(0,RoundingMode.CEILING)+" 件。",
                            "核实共享库存、在途和调拨，再比较加急费用与可挽回的贡献利润。","补货到仓前可售量覆盖预测需求，或记录接受缺口的原因。",
                            owner,day.plusDays(2),gap.compareTo(velocity)>=0?3:2,cover.compareTo(BigDecimal.valueOf(3))<=0?3:2,2,source));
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
    private void financial(List<Map<String,Object>> current,List<Map<String,Object>> prior,Map<String,List<Source>> refs,
                           LocalDate day,String owner,List<Action> actions) {
        for (var row:current) {
            String cur=(String)row.get("currency");
            var prev=prior.stream().filter(r->cur.equals(r.get("currency"))).findFirst();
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
        var eligible=s.db.queryForList("select login from membership where tenant=? and login=? and active and role<>'VIEWER'",s.tenant(),input.owner);
        if (eligible.isEmpty() || !s.hasShop(input.owner,shop)) throw Store.bad("负责人须为有该店铺操作权限的成员");
        int version=s.db.queryForObject("select coalesce(max(version),0) from daily_decision where tenant=? and brief_id=? and action_no=?",
                Integer.class,s.tenant(),brief,index);
        if (version!=input.version) throw Store.conflict("行动已被修改，请刷新");
        s.db.update("insert into daily_decision(tenant,brief_id,action_no,version,actor,decision) values (?,?,?,?,?,?)",
                s.tenant(),brief,index,version+1,actor,s.encode(input));
    }
}
