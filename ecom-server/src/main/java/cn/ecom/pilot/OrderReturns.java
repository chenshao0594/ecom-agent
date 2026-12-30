package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

import static cn.ecom.pilot.Store.conflict;

/** TikTok Shop Search Returns. Orders are derived from NBFR and corroborated by a completed sync.
 * One return can include several SKUs. These observations never change sales or refund amounts. */
final class OrderReturns {
    static final String PATH="/return_refund/202610/returns/search";
    record Source(int revision,int issues,int unmatched,List<String> orders) {}
    record Entry(String order,String id,String type,String status,String reason,long updated) {}
    record Snapshot(Source source,List<Entry> entries) {}
    private OrderReturns() {}

    static Source source(Store s,String connection,String kind,String product,int revision,boolean demo) {
        var row=s.one("""
            select revision,payload from shop_insight where tenant=? and connection_id=? and kind=? and entity_id=?
            order by revision desc limit 1""",s.tenant(),connection,kind+"_NBFR",product);
        if (revision!=(int)row.get("revision")) throw conflict("退货退款诊断已有新版，请重新选择最新版本");
        JsonNode data=s.decode(row.get("payload"),new TypeReference<JsonNode>(){});
        var matches=ProductDiagnosis.evidence(s,connection,product,data);
        var orders=new TreeSet<String>();
        int unmatched=0;
        for (var issue:data.path("issues")) {
            String order=issue.path("order").asText(""),sku=issue.path("sku").asText("");
            if (!matches.containsKey(order+"/"+sku)) { unmatched++; continue; }
            if (!demo && !numericId(order)) throw conflict("订单编号超出平台查询范围");
            orders.add(order);
        }
        if (orders.isEmpty()) throw conflict("没有已匹配的诊断订单，请先核对订单同步范围");
        if (orders.size()>100) throw conflict("已匹配订单超过单次查询上限 100 笔，未读取售后单");
        return new Source(revision,data.path("issues").size(),unmatched,List.copyOf(orders));
    }

    private static boolean numericId(String id) {
        try { return id.matches("[1-9][0-9]{0,18}") && Long.parseLong(id)>0; }
        catch (NumberFormatException invalid) {return false;}
    }
    private static String code(JsonNode row,String key) {
        String value=row.path(key).textValue();
        if (value==null || !value.matches("[A-Z][A-Z0-9_]{0,99}")) throw conflict("售后类型或状态异常");
        return value;
    }
    private static Entry entry(JsonNode row,List<String> orders) {
        String order=row.path("order_id").textValue(),id=row.path("return_id").textValue();
        if (order==null || !orders.contains(order) || id==null || !numericId(id)) throw conflict("售后单与查询订单不一致");
        String reason=row.path("return_reason_text").textValue();
        if (reason==null || reason.isBlank()) reason=row.path("return_reason").textValue();
        if (reason!=null && (reason.length()>300 || reason.chars().anyMatch(Character::isISOControl)))
            throw conflict("售后原因字段异常");
        long updated=ShopAnalytics.count(row,"update_time");
        if (updated<=0 || updated>253402300799L) throw conflict("售后更新时间异常");
        return new Entry(order,id,code(row,"return_type"),code(row,"return_status"),reason,updated);
    }

    static Snapshot collect(Source source,String cipher,TikTokShop shops,TikTokShop.Account account,
                            Runnable guard,List<String> traces) {
        var entries=new TreeMap<String,Entry>();
        for (int i=0;i<source.orders.size();i+=10) {
            var batch=source.orders.subList(i,Math.min(i+10,source.orders.size()));
            var args=Map.of("order_ids",batch);
            var seen=new HashSet<String>();
            String token="";
            Long total=null;
            int count=0;
            do {
                if (traces.size()>=50) throw conflict("售后分页超出单次查询限制");
                var query=new TreeMap<>(Map.of("shop_cipher",cipher,"page_size","50","sort_field","create_time","sort_order","ASC"));
                if (!token.isEmpty()) query.put("page_token",token);
                guard.run();
                var reply=shops.call(account,PATH,query,args);
                traces.add(reply.request());
                var data=reply.data();
                var rows=data.path("return_orders");
                if (!rows.isArray() || rows.size()>50 || rows.size()+entries.size()>1000)
                    throw conflict("售后列表格式异常或超过 1000 条");
                if (data.hasNonNull("total_count")) {
                    long value=ShopAnalytics.count(data,"total_count");
                    if (total!=null && value!=total) throw conflict("售后总量发生变化");
                    total=value;
                }
                for (var row:rows) {
                    var item=entry(row,batch);
                    if (entries.putIfAbsent(item.id,item)!=null) throw conflict("售后单重复，未保存");
                    count++;
                }
                var next=data.path("next_page_token");
                if (data.hasNonNull("next_page_token") && !next.isTextual()) throw conflict("售后分页标记异常");
                token=next.asText("");
                if (!token.isEmpty() && (rows.isEmpty() || token.isBlank() || token.length()>4000 || !seen.add(token)))
                    throw conflict("售后分页中断或重复");
            } while (!token.isEmpty());
            if (total!=null && count!=total) throw conflict("售后明细不完整，未保存");
        }
        return new Snapshot(source,List.copyOf(entries.values()));
    }
}
