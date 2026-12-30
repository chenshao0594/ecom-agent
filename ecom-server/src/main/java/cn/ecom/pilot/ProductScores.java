package cn.ecom.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.util.function.IntFunction;
import static cn.ecom.pilot.Store.conflict;

/** https://partner.tiktokshop.com/docv2/page/get-product-score-list-202611 */
final class ProductScores {
    private ProductScores() {}
    static String productId(String text) {
        if (text==null || !text.matches("[1-9][0-9]{0,18}")) throw conflict("评分商品编号异常");
        try {Long.parseLong(text);}
        catch (NumberFormatException e) {throw conflict("评分商品编号超出范围");}
        return text;
    }
    private static String text(JsonNode row,String key) {
        if (!row.hasNonNull(key)) return null;
        String value=row.get(key).textValue();
        if (value==null || value.length()>600) throw conflict("商品评分文本异常");
        return value;
    }
    private static Map<String,Object> normalize(JsonNode item) {
        var info=item.path("product_info");
        var score=item.path("score");
        if (item.hasNonNull("score") && !score.isObject()) throw conflict("商品得分结构异常");
        var row=new TreeMap<String,Object>();
        row.put("id",productId(text(info,"product_id")));
        row.put("name",text(info,"product_name"));
        row.put("category",text(info,"category_name"));
        row.put("tier",text(score,"tier"));
        row.put("status",text(score,"status"));
        row.put("score",ShopInsight.decimal(score,"score_value",5));
        row.put("share",ShopInsight.decimal(item,"order_share",1));
        if (item.hasNonNull("order_count")) row.put("orders",ShopAnalytics.count(item,"order_count"));
        return row;
    }

    static List<Map<String,Object>> read(int limit,IntFunction<JsonNode> fetch) {
        var rows=new ArrayList<Map<String,Object>>();
        var ids=new HashSet<String>();
        List<Map<String,Object>> first=null;
        Long lastCount=null;
        for (int page=1;;page++) {
            var batch=page(fetch.apply(page),limit);
            if (page==1) first=batch;
            for (var row:batch) {
                if (!ids.add((String)row.get("id"))) throw conflict("商品评分分页重复，请重新读取");
                if (rows.size()>=1000) throw conflict("单次最多读取 1000 个评分商品，未保存不完整结果");
                if (row.get("orders") instanceof Long orders) {
                    if (lastCount!=null && orders>lastCount) throw conflict("评分订单排序在分页期间变化，请重新读取");
                    lastCount=orders;
                }
                rows.add(row);
            }
            if (batch.size()<limit) break;
        }
        // Page numbers are not a snapshot cursor. Recheck the leading page before publishing a multi-page read.
        if (rows.size()>limit && !first.equals(page(fetch.apply(1),limit)))
            throw conflict("评分首页在分页期间变化，请重新读取");
        return rows;
    }
    private static List<Map<String,Object>> page(JsonNode data,int limit) {
        var items=data.path("items");
        if ("NO_DATA".equals(data.path("status").asText()) && !data.hasNonNull("items")) return List.of();
        if (!items.isArray() || items.size()>limit || (!items.isEmpty() && "NO_DATA".equals(data.path("status").asText())))
            throw conflict("商品评分分页异常");
        var rows=new ArrayList<Map<String,Object>>();
        for (var item:items) rows.add(normalize(item));
        return rows;
    }
}
