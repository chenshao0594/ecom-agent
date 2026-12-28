package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import org.springframework.stereotype.Service;
import java.math.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import static cn.ecom.pilot.Store.bad;

/** Select the latest known revision before filtering dates, products or currencies. */
@Service
class SalesLedger {
    private final Store s;
    SalesLedger(Store s) { this.s=s; }

    static final String KNOWN_ORDERS="""
            with known as (
                select o.*,row_number() over(partition by tenant,shop_id,order_id,line_id order by revision_at desc) as revision_rank
                from order_revision o where tenant=? and shop_id=? and imported_at<=? and revision_at<=?
            )
            """;
    List<Map<String,Object>> metrics(String shop,String sku,Instant asOf,LocalDate from,LocalDate to) {
        return metrics(shop,sku,"",true,asOf,from,to);
    }
    List<Map<String,Object>> productMetrics(Map<String,Object> p,Instant asOf,LocalDate from,LocalDate to) {
        String shop=(String)p.get("shop_id"), sku=(String)p.get("sku"), spec=(String)p.get("spec");
        boolean single=s.db.queryForObject("select count(*) from product where tenant=? and shop_id=? and sku=?",Integer.class,
                s.tenant(),shop,sku)==1;
        return metrics(shop,sku,spec,single,asOf,from,to);
    }
    private List<Map<String,Object>> metrics(String shop,String sku,String spec,boolean includeUnspecified,
                                             Instant asOf,LocalDate from,LocalDate to) {
        if (from.isAfter(to)) throw bad("开始日期不能晚于结束日期");
        var rows=s.db.queryForList(KNOWN_ORDERS+"""
            select currency,count(distinct order_id) as orders,sum(net_sales) as sales,
                case when count(refunded)=count(*) then count(distinct case when refunded then order_id end) end as refunds,
                case when count(quantity)=count(*) then sum(quantity) end as units,sum(ads) as ads,
                sum(net_sales-product_cost-logistics-fees-ads-after_sale) as profit from known
                where revision_rank=1 and business_date between ? and ? and (?='' or sku=?) and (?='' or spec=? or (spec='' and ?))
                group by currency order by currency
            """,s.tenant(),shop,Timestamp.from(asOf),Timestamp.from(asOf),from,to,sku,sku,spec,spec,includeUnspecified);
        // Costs already allocated to order lines remain the sole basis of per-SKU results.
        if (sku.isEmpty() && !rows.isEmpty()) includeExpenses(shop,asOf,from,to,rows);
        for (var row:rows) {
            BigDecimal profit=(BigDecimal)row.get("profit");
            if (row.get("refunds") instanceof Number refunds)
                row.put("refundRate",BigDecimal.valueOf(refunds.longValue()).multiply(BigDecimal.valueOf(100))
                        .divide(new BigDecimal(row.get("orders").toString()),2,RoundingMode.HALF_UP));
            row.put("diagnosis",profit.signum()<0?"贡献利润为负，优先复核广告、履约成本和退款修订":"贡献利润为非负，仍需核对费用是否结清");
            if (row.get("units") instanceof Number units) {
                int scale=Math.max(0,Currency.getInstance(row.get("currency").toString()).getDefaultFractionDigits());
                row.put("perUnitProfit",profit.divide(BigDecimal.valueOf(units.longValue()),scale,RoundingMode.HALF_UP));
            }
        }
        return rows;
    }
    private void includeExpenses(String shop,Instant asOf,LocalDate from,LocalDate to,List<Map<String,Object>> rows) {
        long days=java.time.temporal.ChronoUnit.DAYS.between(from,to)+1;
        var reports=ShopPerformance.known(s,s.tenant(),shop,from,to,asOf);
        for (var row:rows) {
            var extra=BigDecimal.ZERO;
            var fixed=BigDecimal.ZERO;
            var evidence=new ArrayList<DailyBriefs.Source>();
            for (var report:reports) {
                if (!report.get("currency").equals(row.get("currency"))) continue;
                var data=s.decode(report.get("data"),new TypeReference<Map<String,String>>(){});
                if (data.getOrDefault("unallocated_ads","").isBlank()) continue;
                extra=extra.add(new BigDecimal(data.get("unallocated_ads")));
                fixed=fixed.add(new BigDecimal(data.get("fixed_expenses")));
                evidence.add(new DailyBriefs.Source((String)report.get("material_id"),((Number)report.get("line")).intValue(),1,"店铺费用"));
            }
            if (evidence.isEmpty()) continue;
            row.put("expenseSources",evidence);
            row.put("expenseMissingDays",days-evidence.size());
            // Partial periods retain the order-only figures, never extrapolate missing days.
            if (days!=evidence.size()) continue;
            row.put("unallocatedAds",extra);
            row.put("fixedExpenses",fixed);
            row.put("ads",((BigDecimal)row.get("ads")).add(extra));
            var profit=((BigDecimal)row.get("profit")).subtract(extra);
            row.put("profit",profit);
            row.put("operatingProfit",profit.subtract(fixed));
        }
    }
}
