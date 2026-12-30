package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.util.function.Function;
import static cn.ecom.pilot.Store.conflict;

/** Product-level ONRR / NBFR diagnosis. Never retain arbitrary cells or buyer text. */
final class ProductDiagnosis {
    enum Metric {
        ONRR("review_rating"), NBFR("return_refund_reason"), RETURNS(null);
        final String column;
        Metric(String column) {this.column=column;}
    }
    record Issue(String order,String sku,String value) {}
    record Result(boolean noData,List<Issue> issues) {}
    private static final TypeReference<JsonNode> JSON=new TypeReference<>(){};
    private ProductDiagnosis() {}

    static Result collect(Metric metric,String product,int size,Function<String,JsonNode> fetch) {
        if (metric.column==null) throw conflict("请选择差评或退货退款诊断");
        var issues=new LinkedHashSet<Issue>();
        var tokens=new HashSet<String>();
        String token=null;
        Set<String> columns=null;
        Long total=null;
        for (int page=1;;page++) {
            var data=fetch.apply(token);
            if (data.hasNonNull("product_id") && !product.equals(data.get("product_id").asText())
                    || data.hasNonNull("metric_code") && !metric.name().equals(data.get("metric_code").asText()))
                throw conflict("诊断结果与商品或指标不一致");
            var table=data.path("table");
            var rows=table.path("rows");
            if ("NO_DATA".equals(data.path("status").asText())) {
                if (page>1 || !rows.isEmpty() || data.path("total_count").asLong(0)>0 || !data.path("next_page_token").asText("").isEmpty())
                    throw conflict("诊断数据状态异常");
                return new Result(true,List.of());
            }
            if (!rows.isArray() || !table.path("headers").isArray() || rows.size()>size || issues.size()+rows.size()>1000)
                throw conflict("诊断表格式异常或超过 1000 条，未保存");
            if (data.hasNonNull("total_count")) {
                long count=ShopAnalytics.count(data,"total_count");
                if (count>1000 || total!=null && count!=total) throw conflict("诊断总量过大或已变化");
                total=count;
            }
            var keys=new HashSet<String>();
            for (var h:table.get("headers")) {
                String key=h.path("header_key").textValue();
                if (key==null || key.isBlank() || !keys.add(key)) throw conflict("诊断表头异常");
            }
            if (columns!=null && !columns.equals(keys) || !rows.isEmpty() && !keys.contains(metric.column))
                throw conflict("诊断列变化或缺失");
            columns=keys;
            for (var row:rows) {
                var issue=issue(metric,product,keys,row);
                if (!issues.add(issue)) throw conflict("诊断明细重复，未保存");
            }
            var next=data.path("next_page_token");
            if (!next.isMissingNode() && !next.isNull() && !next.isTextual()) throw conflict("诊断分页标记异常");
            token=next.asText("");
            if (token.isBlank()) {
                if (total!=null && issues.size()>total) throw conflict("诊断明细超过总量");
                if (total!=null && issues.size()==total || next.isTextual() || rows.size()<size) break;
                token=Integer.toString(page+1);
            }
            if (rows.isEmpty() || token.length()>4000 || !tokens.add(token) || page>=50) throw conflict("诊断分页异常");
        }
        if (total!=null && issues.size()!=total) throw conflict("诊断数据不完整，未保存");
        return new Result(false,List.copyOf(issues));
    }

    private static Issue issue(Metric metric,String product,Set<String> keys,JsonNode row) {
        if (!row.isArray()) throw conflict("诊断行格式异常");
        Map<String,String> values=new HashMap<>();
        var seen=new HashSet<String>();
        for (var cell:row) {
            String key=cell.path("header_key").textValue();
            if (key==null || !keys.contains(key) || !seen.add(key)) throw conflict("诊断单元格与表头不符");
            if (!Set.of("product_id","order_id","sku_id",metric.column).contains(key)) continue;
            var value=cell.path("value");
            if (value.isMissingNode() || value.isNull()) continue;
            if (!value.isTextual() || value.asText().length()>300 || value.asText().chars().anyMatch(Character::isISOControl))
                throw conflict("诊断单元格内容异常");
            if (!value.asText().isBlank()) values.put(key,value.asText());
        }
        if (!product.equals(values.getOrDefault("product_id",product))) throw conflict("诊断行商品不匹配");
        String order=values.get("order_id"),sku=values.get("sku_id"),value=values.get(metric.column);
        if (order!=null && !order.matches("[a-zA-Z0-9_-]{1,80}") || sku!=null && !sku.matches("[0-9]{1,40}"))
            throw conflict("诊断订单或 SKU 编号异常");
        if (metric==Metric.ONRR && value!=null && !value.matches("[1-5](\\.0+)?"))
            throw conflict("评价星级不在 1 至 5 范围");
        if (order==null && sku==null && value==null) throw conflict("未识别有效诊断字段");
        return new Issue(order,sku,value);
    }

    /** Only a complete local sync can corroborate order, product and SKU on the same line. */
    static Map<String,Object> evidence(Store s,String connection,String product,JsonNode report) {
        var ids=new TreeSet<String>();
        for (var row:report.path("issues")) if (row.hasNonNull("order")) ids.add(row.get("order").asText());
        if (ids.isEmpty()) return Map.of();
        var params=new ArrayList<>(List.of(s.tenant(),connection));
        params.addAll(ids);
        var rows=s.db.queryForList("""
            select * from (select o.order_id,o.run_id,o.state,o.business_date,o.items,
                row_number() over(partition by o.order_id order by o.updated_sec desc,r.seq desc) as rn
                from platform_order o join platform_sync r on o.tenant=r.tenant and o.run_id=r.id
                where r.tenant=? and r.connection_id=? and r.state='SUCCEEDED' and o.order_id in (%s)
            ) latest where rn=1""".formatted(String.join(",",Collections.nCopies(ids.size(),"?"))),params.toArray());
        var known=new HashMap<String,Map<String,Object>>();
        for (var row:rows) known.put((String)row.get("order_id"),row);
        var evidence=new HashMap<String,Object>();
        for (var issue:report.path("issues")) {
            String order=issue.path("order").asText(""),sku=issue.path("sku").asText("");
            var row=known.get(order);
            if (row==null || sku.isBlank()) continue;
            for (var item:s.decode(row.get("items"),JSON)) {
                if (sku.equals(item.path("sku_id").asText()) && product.equals(item.path("product_id").asText())) {
                    evidence.put(order+"/"+sku,Map.of("state",row.get("state"),"day",row.get("business_date"),"run",row.get("run_id")));
                    break;
                }
            }
        }
        return evidence;
    }
}
