package cn.ecom.pilot;

import java.math.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

/** One declared warehouse or one manual available balance, never the sum of both. */
class StockPlanning {
    static final List<String> PLATFORM=List.of("stock_mode","platform_shop_id","sku_id","warehouse_id");
    static final List<String> INBOUND=List.of("inbound_units","inbound_days");
    static final List<String> RUSH=List.of("rush_units","rush_days","rush_fee","unit_contribution","rush_currency");

    static final Duration MAX_AGE=Duration.ofDays(1);
    static final Duration CLOCK_SKEW=Duration.ofMinutes(1);

    static boolean fresh(Instant observed,Instant now) {
        return !observed.isBefore(now.minus(MAX_AGE)) && !observed.isAfter(now.plus(CLOCK_SKEW));
    }
    static void resolve(Store s,String shop,String sku,LocalDate day,Map<String,String> data) {
        resolve(s,shop,sku,day,data,Instant.now());
    }
    static void resolve(Store s,String shop,String sku,LocalDate day,Map<String,String> data,Instant now) {
        // CSV columns cannot supply internal evidence or cause a fallback to a different warehouse.
        for (var key:List.of("stockRun","stockRequest","stockSeq","stockTime","stockIssue")) data.remove(key);
        if (data.getOrDefault("stock_mode","").isBlank()) return;
        data.remove("available_units");
        var rows=s.db.queryForList("""
            select r.id,r.seq,sh.time_zone,w.seller_sku,w.sku_id,w.warehouse_id,w.request_id,w.observed_at,w.available_qty
            from platform_connection c join shop sh on sh.tenant=c.tenant and sh.id=c.shop_id
            join platform_sync r on r.tenant=c.tenant and r.connection_id=c.id
            left join platform_stock w on w.tenant=r.tenant and w.run_id=r.id and w.sku_id=? and w.warehouse_id=?
            where c.tenant=? and c.shop_id=? and c.source_mode=? and c.remote_id=? and c.enabled
              and r.state='SUCCEEDED' order by r.seq desc limit 1
            """,data.get("sku_id"),data.get("warehouse_id"),s.tenant(),shop,data.get("stock_mode"),data.get("platform_shop_id"));
        if (rows.isEmpty()) { data.put("stockIssue","未找到已启用且同步完成的指定店铺"); return; }
        var row=rows.getFirst();
        data.put("stockRun",(String)row.get("id"));
        data.put("stockSeq",row.get("seq").toString());
        if (!sku.equals(row.get("seller_sku")) || !data.get("sku_id").equals(row.get("sku_id"))
                || !data.get("warehouse_id").equals(row.get("warehouse_id"))) {
            data.put("stockIssue","最新批次缺少匹配的商家 SKU、平台 SKU 或仓库");
            return;
        }
        var time=((Timestamp)row.get("observed_at")).toInstant();
        var zone=ZoneId.of((String)row.get("time_zone"));
        data.put("stockTime",time.toString());
        data.put("stockRequest",(String)row.get("request_id"));
        var observed=time.atZone(zone).toLocalDate();
        // A morning patrol uses yesterday's sales rate and today's available balance.
        if (observed.isBefore(day) || observed.isAfter(day.plusDays(1)) || observed.isBefore(now.atZone(zone).toLocalDate().minusDays(1)) || !fresh(time,now)) {
            data.put("stockIssue","库存快照与观察日不匹配或已过期，请重新同步并补充经营观察");
            return;
        }
        data.put("available_units",row.get("available_qty").toString());
    }

    record Estimate(BigDecimal cover,BigDecimal gap,BigDecimal recovered,BigDecimal benefit) {}
    static Estimate estimate(Map<String,String> data) {
        var velocity=new BigDecimal(data.get("avg_daily_units"));
        var lead=new BigDecimal(data.get("replenishment_days"));
        var stock=new BigDecimal(data.get("available_units"));
        var cover=velocity.signum()==0?null:stock.divide(velocity,1,RoundingMode.HALF_UP);
        var inbound=amount(data,"inbound_units");
        var arrival=amount(data,"inbound_days").min(lead);
        // Demand lost before an arrival cannot be recovered retroactively.
        var gap=velocity.multiply(lead).subtract(stock).subtract(inbound)
                .max(velocity.multiply(arrival).subtract(stock)).max(BigDecimal.ZERO);
        BigDecimal recovered=null,benefit=null;
        if (!data.getOrDefault("rush_units","").isBlank()) {
            var rushDay=amount(data,"rush_days").min(lead);
            var lostBeforeRush=velocity.multiply(rushDay).subtract(stock).subtract(inbound)
                    .max(velocity.multiply(arrival.min(rushDay)).subtract(stock)).max(BigDecimal.ZERO);
            recovered=gap.subtract(lostBeforeRush).max(BigDecimal.ZERO).min(amount(data,"rush_units")).setScale(0,RoundingMode.FLOOR);
            benefit=recovered.multiply(amount(data,"unit_contribution")).subtract(amount(data,"rush_fee"));
        }
        return new Estimate(cover,gap.setScale(0,RoundingMode.CEILING),recovered,benefit);
    }
    private static BigDecimal amount(Map<String,String> data,String key) {
        var value=data.getOrDefault(key,"");
        return value.isBlank()?BigDecimal.ZERO:new BigDecimal(value);
    }
    static String explain(Map<String,String> data,Estimate e) {
        // Existing briefs carry decisions forward by matching the exact action and evidence.
        if (!data.containsKey("stockRun") && data.getOrDefault("inbound_units","").isBlank() && e.benefit==null)
            return "可售 "+data.get("available_units")+" 件，日均 "+data.get("avg_daily_units")+" 件，可支撑约 "+e.cover
                    +" 天；补货 "+data.get("replenishment_days")+" 天后可售。需求稳定且无其他补货时，预计缺口 "+e.gap+" 件。";
        var text=new StringBuilder();
        if (data.containsKey("stockRun")) text.append("TikTok Shop ")
                .append("DEMO".equals(data.get("stock_mode"))?"合成演示":"卖家授权")
                .append(" · 仓库 ").append(data.get("warehouse_id")).append("。");
        text.append("可售 ").append(data.get("available_units")).append(" 件，日均 ").append(data.get("avg_daily_units"))
                .append(" 件，当前可支撑约 ").append(e.cover).append(" 天。常规补货 ").append(data.get("replenishment_days")).append(" 天后可售。");
        if (!data.getOrDefault("inbound_units","").isBlank()) text.append("另有在途 ").append(data.get("inbound_units"))
                .append(" 件，预计 ").append(data.get("inbound_days")).append(" 天后可售。");
        text.append("按当前需求，预计缺口 ").append(e.gap).append(" 件。");
        if (e.benefit!=null) text.append("加急最多挽回 ").append(e.recovered).append(" 件，扣除加急费后预计新增贡献 ")
                .append(e.benefit.toPlainString()).append(" ").append(data.get("rush_currency"))
                .append(e.benefit.signum()>0?"，建议核对交期后评估加急。":"，暂缓加急。");
        return text.toString();
    }
    static boolean unchanged(Store s,com.fasterxml.jackson.databind.JsonNode prior,Map<String,String> current) {
        var facts=new java.util.TreeMap<>(current);
        var snapshot=prior.deepCopy();
        if (!(snapshot instanceof com.fasterxml.jackson.databind.node.ObjectNode object)) return false;
        for (var k:List.of("stockRun","stockRequest","stockTime","stockSeq")) {
            object.remove(k);
            facts.remove(k);
        }
        return object.equals(s.json.valueToTree(facts));
    }
    static String reference(Map<String,String> data) {
        var text=new StringBuilder("库存批次 #").append(data.get("stockSeq"));
        if (data.containsKey("stockRequest")) text.append(" · ").append(data.get("stockTime")).append(" · 请求 ").append(data.get("stockRequest"));
        return text.toString();
    }
}
