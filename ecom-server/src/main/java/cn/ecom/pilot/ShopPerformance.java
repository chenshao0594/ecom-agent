package cn.ecom.pilot;

import org.springframework.security.access.prepost.PreAuthorize;

import com.fasterxml.jackson.core.type.TypeReference;
import org.springframework.web.bind.annotation.*;
import java.math.*;
import java.security.Principal;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import static cn.ecom.pilot.Store.bad;

@RestController
class ShopPerformance {
    private static final List<String> TRAFFIC=List.of("sessions","converting_sessions");
    static final List<String> EXPENSES=List.of("unallocated_ads","fixed_expenses");
    private static final List<String> INVENTORY=List.of("cost_of_sales","opening_inventory_cost","closing_inventory_cost");
    private static final List<String> TIME=List.of("manual_minutes","assisted_minutes","rework_count");
    private static final List<String> QUALITY=List.of("reviewed_actions","effective_actions","missed_alerts");
    private static final List<String> VERIFIED=List.of("verified_gain","gain_evidence");
    private static final TypeReference<Map<String,String>> ROW=new TypeReference<>(){};
    private final Store s;
    ShopPerformance(Store s) { this.s=s; }

    static void validate(Map<String,String> r) {
        Currency.getInstance(r.get("currency")); LocalDate.parse(r.get("business_date"));
        Instant revision=Instant.parse(r.get("revision_at"));
        if (revision.isAfter(Instant.now())) throw bad("经营日报修订时间不能晚于当前时间");
        r.put("revision_at",revision.truncatedTo(ChronoUnit.MICROS).toString());
        boolean traffic=group(r,TRAFFIC), inventory=group(r,INVENTORY);
        boolean expenses=group(r,EXPENSES);
        boolean time=group(r,TIME),quality=group(r,QUALITY),verified=group(r,VERIFIED);
        boolean estimated=!r.getOrDefault("estimated_gain","").isBlank();
        if (!traffic && !inventory && !expenses && !time && !quality && !verified && !estimated)
            throw bad("请至少填写一组完整的经营或运营效果指标");
        if (time) for (var field:TIME) count(r,field);
        if (quality) {
            int reviewed=count(r,"reviewed_actions"),effective=count(r,"effective_actions");
            count(r,"missed_alerts");
            if (effective>reviewed) throw bad("有效建议数不能超过已复查建议数");
        }
        if (estimated) gain(r,"estimated_gain");
        if (verified) gain(r,"verified_gain");
        if (traffic) {
            int sessions=Integer.parseInt(r.get("sessions")),converted=Integer.parseInt(r.get("converting_sessions"));
            if (sessions<0 || converted<0 || converted>sessions) throw bad("下单会话数须介于零和访问会话数之间");
            r.put("sessions",Integer.toString(sessions));r.put("converting_sessions",Integer.toString(converted));
        }
        for (String key:EXPENSES) {
            if (!expenses) { r.remove(key); continue; }
            var amount=new BigDecimal(r.get(key));
            if (amount.signum()<0 || amount.scale()<0 || amount.scale()>6 || amount.precision()-amount.scale()>12)
                throw bad("店铺费用金额无效");
            r.put(key,amount.stripTrailingZeros().toPlainString());
        }
        if (inventory) for (String key:INVENTORY) {
            var d=new BigDecimal(r.get(key));
            if (d.signum()<0 || d.scale()<0 || d.scale()>6 || d.precision()-d.scale()>12) throw bad("库存及销货成本金额无效");
            r.put(key,d.stripTrailingZeros().toPlainString());
        }
    }
    private static int count(Map<String,String> row,String key) {
        int count=Integer.parseInt(row.get(key));
        if (count<0) throw bad("耗时与次数不能为负");
        row.put(key,Integer.toString(count));
        return count;
    }
    private static void gain(Map<String,String> row,String key) {
        var amount=new BigDecimal(row.get(key));
        if (amount.scale()<0 || amount.scale()>6 || amount.precision()-amount.scale()>12) throw bad("收益金额无效");
        row.put(key,amount.stripTrailingZeros().toPlainString());
    }
    private static boolean group(Map<String,String> r,List<String> keys) {
        long count=keys.stream().filter(k->!r.getOrDefault(k,"").isBlank()).count();
        if (count>0 && count!=keys.size()) throw bad("请填齐同一经营指标的分子和分母");
        return count>0;
    }
    static void save(Store s,String tenant,String shop,String batch,int line,Map<String,String> row) {
        var day=LocalDate.parse(row.get("business_date")); var at=Timestamp.from(Instant.parse(row.get("revision_at")));
        var prev=s.db.queryForList("select data from shop_performance where tenant=? and shop_id=? and business_date=? and currency=? and revision_at=?",
                String.class,tenant,shop,day,row.get("currency"),at);
        if (!prev.isEmpty()) {
            if (!row.equals(s.decode(prev.getFirst(),ROW))) throw bad("同一经营日及币种的修订内容冲突，请提供新的修订时间");
            return;
        }
        s.db.update("insert into shop_performance(tenant,shop_id,business_date,currency,revision_at,material_id,line,data) values(?,?,?,?,?,?,?,?)",
                tenant,shop,day,row.get("currency"),at,batch,line,s.encode(row));
    }
    @PreAuthorize("@ss.hasPermission('ecom:diagnosis:query')")
    @GetMapping("/api/w/{tenant}/shops/{shop}/performance")
    Object period(@PathVariable String tenant,@PathVariable String shop,Principal user,@RequestParam LocalDate from,@RequestParam LocalDate to,
                  @RequestParam(required=false) Instant asOf) {
        return s.feature(tenant,user.getName(),shop,false,"diagnosis",()->{
            s.checkShop(user.getName(),shop);
            return calculate(tenant,shop,from,to,asOf==null?Instant.now():asOf);
        });
    }
    List<Map<String,Object>> calculate(String tenant,String shop,LocalDate from,LocalDate to,Instant asOf) {
        long days=ChronoUnit.DAYS.between(from,to)+1;
        if (days<1 || days>366) throw bad("经营效率统计范围须在 1 至 366 天之间");
        var rows=known(s,tenant,shop,from,to,asOf);
        var currencies=new LinkedHashMap<String,List<Map<String,Object>>>();
        for (var row:rows) currencies.computeIfAbsent((String)row.get("currency"),k->new ArrayList<>()).add(row);
        return currencies.entrySet().stream().map(c->summarize(c.getKey(),c.getValue(),days)).toList();
    }
    static List<Map<String,Object>> known(Store s,String tenant,String shop,LocalDate from,LocalDate to,Instant asOf) {
        return s.db.queryForList("""
            with versions as (select p.*,row_number() over(partition by currency,business_date order by revision_at desc) as rank_no
            from shop_performance p where tenant=? and shop_id=? and business_date between ? and ? and revision_at<=? and imported_at<=?)
            select currency,business_date,data,material_id,line,revision_at from versions where rank_no=1 order by currency,business_date
            """,tenant,shop,from,to,Timestamp.from(asOf),Timestamp.from(asOf));
    }
    private Map<String,Object> summarize(String currency,List<Map<String,Object>> rows,long days) {
        long sessions=0,converted=0; int trafficDays=0,stockDays=0;
        BigDecimal cost=BigDecimal.ZERO,inventories=BigDecimal.ZERO;
        var impact=new Impact();
        for (var row:rows) {
            var r=s.decode(row.get("data"),ROW);row.remove("data");row.put("values",r);
            impact.add(r);
            if (!r.getOrDefault("sessions","").isBlank()) {
                trafficDays++; sessions+=Long.parseLong(r.get("sessions"));converted+=Long.parseLong(r.get("converting_sessions"));
            }
            if (!r.getOrDefault("cost_of_sales","").isBlank()) {
                stockDays++;cost=cost.add(new BigDecimal(r.get("cost_of_sales")));
                inventories=inventories.add(new BigDecimal(r.get("opening_inventory_cost")).add(new BigDecimal(r.get("closing_inventory_cost"))));
            }
        }
        var result=new LinkedHashMap<String,Object>();result.put("currency",currency);result.put("days",days);
        result.put("trafficDays",trafficDays);result.put("stockDays",stockDays);result.put("sources",rows);
        var gaps=new ArrayList<String>();
        if (trafficDays==days) {
            result.put("sessions",sessions);result.put("converted",converted);
            if (sessions>0) result.put("conversion",BigDecimal.valueOf(converted).movePointRight(2).divide(BigDecimal.valueOf(sessions),2,RoundingMode.HALF_UP));
            else gaps.add("访问会话为零，转化率待定");
        } else gaps.add("访问会话缺 "+(days-trafficDays)+" 天");
        if (stockDays==days) {
            var twiceDays=BigDecimal.valueOf(2*days);
            result.put("cost",cost);result.put("averageInventory",inventories.divide(twiceDays,6,RoundingMode.HALF_UP));
            if (inventories.signum()>0) result.put("turnover",cost.multiply(twiceDays).divide(inventories,4,RoundingMode.HALF_UP));
            else gaps.add("平均库存成本为零，周转次数待定");
            if (cost.signum()>0 && inventories.signum()>0) result.put("turnoverDays",inventories.divide(cost.multiply(BigDecimal.valueOf(2)),2,RoundingMode.HALF_UP));
            else gaps.add("缺少正的销货成本或平均库存，周转天数待定");
        } else gaps.add("库存成本缺 "+(days-stockDays)+" 天");
        if (impact.present()) result.put("impact",impact);
        result.put("gaps",gaps);return result;
    }

    // Coverage is independent for each measure. Missing amounts stay unknown and never enter sales profit.
    static final class Impact {
        public int timeDays,qualityDays,estimatedDays,verifiedDays;
        public long manualMinutes,assistedMinutes,savedMinutes,rework,reviewed,effective,missed;
        public BigDecimal estimated,verified,effectiveRate;
        boolean present() { return timeDays+qualityDays+estimatedDays+verifiedDays>0; }
        void add(Map<String,String> r) {
            if (group(r,TIME)) {
                timeDays++;
                manualMinutes+=Long.parseLong(r.get("manual_minutes"));
                assistedMinutes+=Long.parseLong(r.get("assisted_minutes"));
                savedMinutes=manualMinutes-assistedMinutes;
                rework+=Long.parseLong(r.get("rework_count"));
            }
            if (group(r,QUALITY)) {
                qualityDays++;
                reviewed+=Long.parseLong(r.get("reviewed_actions"));
                effective+=Long.parseLong(r.get("effective_actions"));
                missed+=Long.parseLong(r.get("missed_alerts"));
                if (reviewed>0) effectiveRate=BigDecimal.valueOf(effective).movePointRight(2)
                        .divide(BigDecimal.valueOf(reviewed),2,RoundingMode.HALF_UP);
            }
            if (!r.getOrDefault("estimated_gain","").isBlank()) {
                estimatedDays++;
                estimated=Objects.requireNonNullElse(estimated,BigDecimal.ZERO).add(new BigDecimal(r.get("estimated_gain")));
            }
            if (group(r,VERIFIED)) {
                verifiedDays++;
                verified=Objects.requireNonNullElse(verified,BigDecimal.ZERO).add(new BigDecimal(r.get("verified_gain")));
            }
        }
    }
}
