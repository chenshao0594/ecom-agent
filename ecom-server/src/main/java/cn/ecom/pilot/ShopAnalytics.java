package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import java.math.*;
import java.security.Principal;
import java.time.*;
import java.util.*;
import static cn.ecom.pilot.Store.*;
import static cn.ecom.pilot.ActionGateway.field;

@RestController
@RequestMapping("/api/w/{tenant}/shops/{shop}/tiktok/{connection}/analytics/{kind}")
@PreAuthorize("@ss.hasPermission('ecom:sync:query')")
class ShopAnalytics {
    private final Store s;
    private final PlatformSync sync;
    private final TikTokShop shops;
    ShopAnalytics(Store s,PlatformSync sync,TikTokShop shops) { this.s=s;this.sync=sync;this.shops=shops; }

    enum Kind {
        PRODUCTS("products","performance"), VIDEOS("videos","creators");
        final String key,permission;
        Kind(String key,String permission){this.key=key;this.permission="ecom:sync:"+permission;}
    }
    record Snapshot(String zone,LocalDate start,LocalDate end,Collection<Map<String,Object>> rows,List<Creator> creators) {}
    record Creator(String id,int videos,long views,long clicks,long orders,BigDecimal gmv,String currency) {}
    static List<Creator> creators(Collection<Map<String,Object>> rows) {
        Map<String,Creator> groups=new TreeMap<>();
        for (var r:rows) if (r.get("creator") instanceof String id) {
            groups.merge(id,new Creator(id,1,(long)r.get("views"),(long)r.get("clicks"),(long)r.get("orders"),
                    (BigDecimal)r.get("gmv"),(String)r.get("currency")),
                (a,b)->new Creator(id,a.videos+1,a.views+b.views,a.clicks+b.clicks,a.orders+b.orders,a.gmv.add(b.gmv),a.currency));
        }
        return groups.values().stream().sorted(Comparator.comparing(Creator::gmv).reversed()).toList();
    }
    record Bound(String remote,String market,String zone,String mode,String owner) {}
    private Bound authorize(String actor,String shop,String conn,Kind kind,boolean pull) {
        s.checkShop(actor,shop);
        String tenant=s.tenant();
        if (!s.rbac.has(tenant,actor,kind.permission) || !s.rbac.has(tenant,actor,"ecom:sync:query"))
            throw s.denied(tenant,actor,shop,"缺少经营数据权限");
        var c=sync.connection(shop,conn);
        if (pull && !sync.allowed(c,actor)) throw conflict("店铺或执行人未授权");
        return new Bound((String)c.get("remote_id"),(String)c.get("market"),(String)c.get("time_zone"),
                         (String)c.get("source_mode"),(String)c.get("owner_login"));
    }

    @GetMapping Object history(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                               @PathVariable Kind kind,Principal user,@RequestParam(required=false) String id) {
        return s.feature(tenant,user.getName(),shop,false,"diagnosis",()->{
            authorize(user.getName(),shop,connection,kind,false);
            var history=s.db.queryForList("""
                select id,begins,ends,actor,revision,checked_at from shop_analytics
                where tenant=? and connection_id=? and kind=? order by checked_at desc limit 100""",tenant,connection,kind.name());
            if (history.isEmpty() && id==null) return Map.of("history",history);
            var row=s.one("""
                select id,payload,requests from shop_analytics where tenant=? and connection_id=? and kind=? and id=?""",
                tenant,connection,kind.name(),id==null?history.getFirst().get("id"):id);
            return Map.of("history",history,"id",row.get("id"),"data",s.decode(row.get("payload"),new TypeReference<JsonNode>(){}),
                    "requests",s.decode(row.get("requests"),new TypeReference<List<String>>(){}));
        });
    }

    static long count(JsonNode n,String key) {
        var v=n.path(key);
        if (!v.isIntegralNumber() || !v.canConvertToLong() || v.longValue()<0 || v.longValue()>999999999999999L)
            throw conflict("平台计量缺失或异常 "+key);
        return v.longValue();
    }
    static String key(JsonNode n,String name) {
        String value=field(n,name);
        if (!value.matches("[a-zA-Z0-9_-]{1,128}")) throw conflict("经营报表编号无效");
        return value;
    }
    static Map<String,Object> metric(JsonNode item,Kind kind) {
        var row=new TreeMap<String,Object>();
        row.put("id",key(item,"id"));
        var n=kind==Kind.PRODUCTS?item.path("total_performance"):item;
        var gmv=n.path("gmv");
        var value=FinanceCycles.amount(gmv,"amount");
        if (value.signum()<0) throw conflict("平台交易额无效");
        row.put("gmv",value);
        try { row.put("currency",Currency.getInstance(field(gmv,"currency")).getCurrencyCode()); }
        catch (IllegalArgumentException ex) { throw conflict("交易币种不明"); }
        long views=count(n,"product_impressions"),clicks=count(n,"product_clicks");
        row.put("impressions",views);row.put("clicks",clicks);
        row.put("orders",count(n,"sku_orders"));row.put("items",count(n,"items_sold"));
        if (views>0) row.put("ctr",BigDecimal.valueOf(clicks).movePointRight(2).divide(BigDecimal.valueOf(views),2,RoundingMode.HALF_UP));
        if (kind==Kind.PRODUCTS) row.put("cart",count(n,"add_cart_count"));
        else {
            row.put("views",count(n,"views"));
            String title=n.path("title").asText("");
            row.put("title",title.substring(0,Math.min(title.length(),300)));
            var author=n.path("creator");
            if (author.hasNonNull("creator_id") && !author.path("creator_id").asText("").isBlank()) {
                row.put("creator",key(author,"creator_id"));
                row.put("authorType",author.path("author_type").asText(""));
            }
            var products=new TreeSet<String>();
            for (var p:n.path("products")) products.add(key(p,"id"));
            row.put("products",products);
        }
        return row;
    }
    @PostMapping Object pull(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                    @PathVariable Kind kind,Principal user,@RequestParam LocalDate start,@RequestParam LocalDate end) {
        String actor=user.getName();
        var bound=s.feature(tenant,actor,shop,false,"diagnosis",()->authorize(actor,shop,connection,kind,true));
        if (start.isBefore(LocalDate.of(1970,1,1)) || start.isAfter(end) || end.toEpochDay()-start.toEpochDay()>=31
                || !end.isBefore(LocalDate.now(ZoneId.of(bound.zone)))) throw bad("请选择店铺已结束的 1 至 31 个自然日");
        var args=new TreeMap<>(Map.of("start_date_ge",start.toString(),"end_date_lt",end.plusDays(1).toString(),
                "currency","LOCAL","page_size","DEMO".equals(bound.mode)?"1":"100","sort_field","gmv","sort_order","DESC"));
        if (kind==Kind.VIDEOS) args.put("account_type","ALL");
        var rows=new TreeMap<String,Map<String,Object>>();
        var requests=new ArrayList<String>();
        var tokens=new HashSet<String>();
        Long total=null;
        String currency=null;
        try {
            while (true) {
                var current=s.feature(tenant,actor,shop,false,"diagnosis",()->authorize(actor,shop,connection,kind,true));
                if (!bound.equals(current)) throw conflict("分页读取时店铺授权变化");
                var account=shops.account(tenant,shop,bound.market,bound.mode);
                if (!bound.remote.equals(account.remoteId())) throw conflict("店铺授权不匹配");
                args.put("shop_cipher",shops.authorize(account,bound.market));
                var page=shops.call(account,"/analytics/202605/shop_"+kind.key+"/performance",args,null);
                requests.add(page.request());
                var data=page.data();
                if (LocalDate.parse(field(data,"latest_available_date")).isBefore(end)) throw conflict("平台尚未提供截至所选日期的完整数据");
                long size=count(data,"total_count");
                if (size>1000 || total!=null && size!=total) throw conflict("报表超出 1000 行或总数变化，请缩短区间重试");
                total=size;
                var items=data.path(kind.key);
                if (!items.isArray()) throw conflict("经营数据缺少列表");
                for (var item:items) {
                    var row=metric(item,kind);
                    if (currency!=null && !currency.equals(row.get("currency"))) throw conflict("同一报表有多个币种");
                    currency=(String)row.get("currency");
                    if (rows.put((String)row.get("id"),row)!=null) throw conflict("平台分页数据重复");
                }
                var next=data.path("next_page_token");
                if (next.isMissingNode() || next.isNull() || next.isTextual() && next.asText().isBlank()) break;
                if (!next.isTextual() || requests.size()>=10 || next.asText().length()>4000 || items.isEmpty() || !tokens.add(next.asText()))
                    throw conflict("经营报表分页异常");
                args.put("page_token",next.asText());
            }
        } catch (TikTokShop.Failure | DateTimeException e) { throw conflict("经营数据读取失败，请核对店铺分析授权和日期"); }
        if (rows.size()!=total) throw conflict("经营数据不完整，请稍后重试");
        String payload=s.encode(new Snapshot(bound.zone,start,end,rows.values(),creators(rows.values())));
        return s.feature(tenant,actor,shop,true,"diagnosis",()->{
            if (!bound.equals(authorize(actor,shop,connection,kind,true))) throw conflict("店铺授权已变更，取消保存");
            var past=s.db.queryForList("""
                select id,revision,payload from shop_analytics where tenant=? and connection_id=? and kind=? and begins=? and ends=?
                order by revision desc limit 1""",tenant,connection,kind.name(),start,end);
            if (!past.isEmpty() && payload.equals(past.getFirst().get("payload"))) return Map.of("id",past.getFirst().get("id"));
            String id=id();
            s.db.update("""
                insert into shop_analytics(tenant,connection_id,kind,id,begins,ends,revision,actor,payload,requests)
                values(?,?,?,?,?,?,?,?,?,?)""",tenant,connection,kind.name(),id,start,end,
                past.isEmpty()?1:(int)past.getFirst().get("revision")+1,actor,payload,s.encode(requests));
            return Map.of("id",id);
        });
    }
}
