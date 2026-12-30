package cn.ecom.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.time.Instant;
import java.sql.Timestamp;
import static cn.ecom.pilot.Store.conflict;
import static cn.ecom.pilot.ActionGateway.field;

/** https://partner.tiktokshop.com/docv2/page/get-shop-sku-performance-list-202611 */
final class SkuPerformance {
    private SkuPerformance() {}
    record Balance(long available,int warehouses,Instant observed,boolean fresh) {}
    record Stock(String run,Instant finished,Map<String,Balance> bySku) {}

    // A new inventory sync must not revise an older performance snapshot.
    static Stock stock(Store s,String connection,JsonNode rows) {
        var runs=s.db.queryForList("""
            select id,finished_at from platform_sync where tenant=? and connection_id=? and state='SUCCEEDED'
            order by seq desc limit 1""",s.tenant(),connection);
        if (runs.isEmpty()) return new Stock(null,null,Map.of());
        var run=runs.getFirst();
        String id=(String)run.get("id");
        var products=new HashMap<String,String>();
        for (var row:rows) products.put(row.path("id").asText(),row.path("product").asText());
        var result=new HashMap<String,Balance>();
        var now=Instant.now();
        if (!products.isEmpty()) {
            var params=new ArrayList<String>(List.of(s.tenant(),id));
            params.addAll(products.keySet());
            String ids=String.join(",",Collections.nCopies(products.size(),"?"));
            s.db.query("""
                select sku_id,product_id,count(*) n,sum(available_qty) qty,min(observed_at) oldest,max(observed_at) newest
                from platform_stock where tenant=? and run_id=? and sku_id in (%s)
                group by sku_id,product_id""".formatted(ids),rs->{
                    String sku=rs.getString("sku_id");
                    if (rs.getString("product_id").equals(products.get(sku))) {
                        Instant oldest=rs.getTimestamp("oldest").toInstant();
                        boolean fresh=StockPlanning.fresh(oldest,now) && StockPlanning.fresh(rs.getTimestamp("newest").toInstant(),now);
                        result.put(sku,new Balance(rs.getLong("qty"),rs.getInt("n"),oldest,fresh));
                    }
                },params.toArray());
        }
        return new Stock(id,((Timestamp)run.get("finished_at")).toInstant(),result);
    }

    private static String identifier(JsonNode item,String key) {
        var value=item.path(key);
        if ((!value.isTextual() && !value.isIntegralNumber()) || !value.asText().matches("[1-9][0-9]{0,39}"))
            throw conflict("SKU 或商品编号异常");
        return value.asText();
    }
    static Map<String,Object> metric(JsonNode item) {
        var row=new TreeMap<String,Object>();
        row.put("id",identifier(item,"sku_id"));
        // The numeric ID can be rounded by the platform. Prefer its canonical string.
        row.put("product",identifier(item,item.hasNonNull("product_id_string")?"product_id_string":"product_id"));
        if (item.hasNonNull("listing_status")) row.put("listing",ShopAnalytics.key(item,"listing_status"));
        if (item.hasNonNull("sku_orders")) row.put("orders",ShopAnalytics.count(item,"sku_orders"));
        if (item.hasNonNull("units_sold")) row.put("items",ShopAnalytics.count(item,"units_sold"));
        for (String key:List.of("gmv","gross_sales")) {
            if (!key.equals("gmv") && !item.hasNonNull(key)) continue;
            var money=item.path(key);
            var amount=FinanceCycles.amount(money,"amount");
            if (amount.signum()<0) throw conflict("SKU 金额异常");
            String currency=field(money,"currency");
            try { Currency.getInstance(currency); }
            catch (IllegalArgumentException e) { throw conflict("SKU 币种异常"); }
            if (!currency.equals(row.computeIfAbsent("currency",k->currency))) throw conflict("SKU 金额币种不同");
            row.put(key,amount);
        }
        return row;
    }
}
