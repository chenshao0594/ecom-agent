package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import java.math.*;
import java.security.Principal;
import java.nio.file.Path;
import java.util.function.Consumer;
import org.springframework.beans.factory.annotation.Value;
import java.time.*;
import java.util.*;
import static cn.ecom.pilot.Store.*;
import static cn.ecom.pilot.ActionGateway.field;

@RestController
@RequestMapping("/api/w/{tenant}/shops/{shop}/tiktok/{connection}/analytics/{kind}")
class ShopAnalytics {
    private final Store s;
    private final PlatformSync sync;
    private final TikTokShop shops;
    private final PeriodReviews reviews;
    private final Path accounts;
    ShopAnalytics(Store s,PlatformSync sync,TikTokShop shops,PeriodReviews reviews,
                  @Value("${ecom.tiktok.accounts:.local/tiktok}") String directory) {
        this.accounts=Path.of(directory);
        this.s=s;this.sync=sync;this.shops=shops;this.reviews=reviews;
    }

    enum Kind {
        PRODUCTS("products","performance"), SKUS("skus","performance"), SCORES("items","performance"), VIDEOS("videos","creators"),
        LIVES("OFFICIAL_ACCOUNTS"), LIVE_MARKETING("MARKETING_ACCOUNTS"), LIVE_AFFILIATE("AFFILIATE_ACCOUNTS"),
        REVIEWS(null,"reviews"), KEYWORDS(null,"keywords");
        final String key,permission,liveAccount;
        Kind(String account){this("live_stream_sessions","live",account);}
        Kind(String key,String permission){this(key,permission,null);}
        Kind(String key,String permission,String account){
            this.key=key;this.permission="ecom:sync:"+permission;this.liveAccount=account;
        }
        boolean imported() { return key==null; }
        boolean live() { return liveAccount!=null; }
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
    static boolean canView(Store s,String tenant,String actor,Kind kind) {
        return s.rbac.has(tenant,actor,"ecom:sync:query") && s.rbac.has(tenant,actor,kind.permission)
                && (kind!=Kind.SCORES || s.rbac.has(tenant,actor,Kind.REVIEWS.permission));
    }
    record Bound(String remote,String market,String zone,String mode,String owner) {}
    Bound authorize(String actor,String shop,String conn,Kind kind,boolean pull) {
        s.checkShop(actor,shop);
        String tenant=s.tenant();
        if (!canView(s,tenant,actor,kind))
            throw s.denied(tenant,actor,shop,"缺少经营数据权限");
        var c=sync.connection(shop,conn);
        // Use the exact stored path components even when the SQL collation ignores case or trailing spaces.
        if (kind.imported() && (!tenant.equals(c.get("tenant")) || !shop.equals(c.get("shop_id")) || !conn.equals(c.get("id"))))
            throw bad("投递店铺编号必须与连接一致");
        if (pull && !sync.allowed(c,actor)) throw conflict("店铺或执行人未授权");
        return new Bound((String)c.get("remote_id"),(String)c.get("market"),(String)c.get("time_zone"),
                         (String)c.get("source_mode"),(String)c.get("owner_login"));
    }

    @PreAuthorize("@ss.hasPermission('ecom:sync:query')")
    @GetMapping Object history(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                               @PathVariable Kind kind,Principal user,@RequestParam(required=false) String id) {
        return s.feature(tenant,user.getName(),shop,false,"diagnosis",()->{
            var bound=authorize(user.getName(),shop,connection,kind,false);
            // Backfilling an older export should not displace the most recent shop day on entry.
            String order=kind.imported()?"begins desc,revision desc,checked_at desc":"checked_at desc,revision desc";
            var history=new ArrayList<>(s.db.queryForList("""
                select id,begins,ends,actor,revision,checked_at from shop_analytics
                where tenant=? and connection_id=? and kind=? order by %s,id desc limit 100""".formatted(order),
                    tenant,connection,kind.name()));
            if (history.isEmpty() && id==null) return Map.of("history",history,"mode",bound.mode());
            var row=s.one("""
                select id,begins,ends,actor,revision,checked_at,payload,requests from shop_analytics
                where tenant=? and connection_id=? and kind=? and id=?""",
                tenant,connection,kind.name(),id==null?history.getFirst().get("id"):id);
            var data=s.decode(row.remove("payload"),new TypeReference<JsonNode>(){});
            var requests=s.decode(row.remove("requests"),new TypeReference<List<String>>(){});
            // A daily job may point outside the latest 100 reports. Keep its exact version selectable.
            if (history.stream().noneMatch(h->row.get("id").equals(h.get("id")))) history.add(row);
            var result=new HashMap<String,Object>(Map.of("history",history,"mode",bound.mode(),"id",row.get("id"),"data",data,"requests",requests,
                    "kind",kind.name(),"accountType",Objects.toString(kind.liveAccount,"")));
            if (kind==Kind.SKUS) result.put("stock",SkuPerformance.stock(s,connection,data.path("rows")));
            return result;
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
    private static Long trafficCount(JsonNode traffic,String key,Kind kind) {
        if (kind==Kind.LIVE_AFFILIATE && !traffic.hasNonNull(key)) return null;
        return count(traffic,key);
    }
    static Map<String,Object> metric(JsonNode item,Kind kind) {
        var row=new TreeMap<String,Object>();
        if (kind==Kind.SKUS) return SkuPerformance.metric(item);
        if (kind.live()) LiveSession.read(item,kind,row);
        else row.put("id",key(item,"id"));
        var n=kind==Kind.PRODUCTS?item.path("total_performance"):item;
        boolean live=kind.live();
        var traffic=live?n.path("traffic"):n;
        var sales=live?n.path("sales_performance"):n;
        String prefix=live?"live_attributed_":"";
        var gmv=sales.path(prefix+"gmv");
        var value=FinanceCycles.amount(gmv,"amount");
        if (value.signum()<0) throw conflict("平台交易额无效");
        row.put("gmv",value);
        try { row.put("currency",Currency.getInstance(field(gmv,"currency")).getCurrencyCode()); }
        catch (IllegalArgumentException ex) { throw conflict("交易币种不明"); }
        if (live && !traffic.isMissingNode() && !traffic.isNull() && !traffic.isObject())
            throw conflict("直播流量字段异常");
        Long impressions=trafficCount(traffic,"product_impressions",kind),clicks=trafficCount(traffic,"product_clicks",kind);
        if (impressions!=null) row.put("impressions",impressions);
        if (clicks!=null) row.put("clicks",clicks);
        row.put("orders",count(sales,prefix+"sku_orders"));row.put("items",count(sales,prefix+"items_sold"));
        if (impressions!=null && impressions>0 && clicks!=null)
            row.put("ctr",BigDecimal.valueOf(clicks).movePointRight(2).divide(BigDecimal.valueOf(impressions),2,RoundingMode.HALF_UP));
        if (kind==Kind.PRODUCTS) row.put("cart",count(n,"add_cart_count"));
        else {
            Long views=trafficCount(traffic,"views",kind);
            if (views!=null) row.put("views",views);
            String title=n.path("title").asText("");
            row.put("title",title.substring(0,Math.min(title.length(),300)));
            if (live) return row;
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
    record Upload(@jakarta.validation.constraints.NotNull LocalDate day,
                  @jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Size(max=300000) String csv) {}
    @PostMapping("/import")
    @PreAuthorize("@ss.hasPermission('ecom:sync:run') and @ss.hasPermission('ecom:material:create')")
    Object upload(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                  @PathVariable Kind kind,Principal user,@jakarta.validation.Valid @RequestBody Upload input) {
        if (!kind.imported()) throw bad("请通过平台读取该维度");
        String actor=user.getName();
        return s.feature(tenant,actor,shop,true,"diagnosis",()->{
            var bound=authorize(actor,shop,connection,kind,true);
            if (input.day.isBefore(LocalDate.of(1970,1,1)) || !input.day.isBefore(LocalDate.now(ZoneId.of(bound.zone))))
                throw bad("请使用店铺时区已结束的日期");
            var report=ShopSignals.parse(kind,bound,input.day,input.csv,kind==Kind.REVIEWS?reviews.dictionary(shop):null);
            return save(tenant,connection,actor,kind,input.day,input.day,s.encode(report),List.of(),null);
        });
    }
    @PostMapping("/delivery")
    @PreAuthorize("@ss.hasPermission('ecom:sync:run') and @ss.hasPermission('ecom:material:create')")
    Object readDelivery(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                        @PathVariable Kind kind,Principal user,@RequestParam LocalDate day) {
        return delivery(tenant,shop,connection,kind,user.getName(),day,current->{},null);
    }
    void requireDelivery(String tenant,String actor,String shop) {
        if (!s.rbac.has(tenant,actor,"ecom:material:create"))
            throw s.denied(tenant,actor,shop,"读取商家投递文件需要创建资料权限");
    }
    private Bound deliveryBound(String tenant,String shop,String connection,Kind kind,String actor,
                                LocalDate day,Consumer<Bound> guard) {
        requireDelivery(tenant,actor,shop);
        var bound=authorize(actor,shop,connection,kind,true);
        if (day.isBefore(LocalDate.of(1970,1,1)) || !day.isBefore(LocalDate.now(ZoneId.of(bound.zone))))
            throw bad("请使用店铺时区已结束的日期");
        guard.accept(bound);
        return bound;
    }
    private String latest(String tenant,String connection,Kind kind,LocalDate start,LocalDate end) {
        return s.db.queryForList("""
            select id from shop_analytics where tenant=? and connection_id=? and kind=? and begins=? and ends=?
            order by revision desc limit 1""",String.class,tenant,connection,kind.name(),start,end).stream().findFirst().orElse(null);
    }
    // Read outside the write transaction. An in-flight file cannot supersede a newer manual import.
    Map<String,Object> delivery(String tenant,String shop,String connection,Kind kind,String actor,LocalDate day,
                                Consumer<Bound> guard,String recheck) {
        if (!kind.imported()) throw bad("仅评价和关键词支持投递读取");
        record Source(Bound bound,String revision) {}
        var source=s.feature(tenant,actor,shop,false,"diagnosis",()->new Source(
                deliveryBound(tenant,shop,connection,kind,actor,day,guard),latest(tenant,connection,kind,day,day)));
        if (recheck!=null && !recheck.equals(source.revision())) return Map.of();
        var csv=ShopSignals.delivery(accounts,tenant,shop,source.bound(),kind,day);
        return s.feature(tenant,actor,shop,true,"diagnosis",()->{
            var current=deliveryBound(tenant,shop,connection,kind,actor,day,guard);
            if (!current.equals(source.bound())) throw conflict("店铺授权已变更，请重新读取");
            var report=ShopSignals.parse(kind,current,day,csv,kind==Kind.REVIEWS?reviews.dictionary(shop):null);
            var previous=latest(tenant,connection,kind,day,day);
            if (!Objects.equals(previous,source.revision())) {
                if (recheck!=null) return Map.of();
                throw conflict("所选日期已有更新，请刷新后重新读取");
            }
            var result=save(tenant,connection,actor,kind,day,day,s.encode(report),List.of(),null);
            if (!Objects.equals(previous,result.get("id")))
                s.record(tenant,actor,(String)result.get("id"),("DEMO".equals(current.mode)?"演示导出":"商家投递")+" "+kind+" "+day);
            return result;
        });
    }
    // Scores are current snapshots, never historical performance for an arbitrary requested date.
    @PreAuthorize("@ss.hasPermission('ecom:sync:query') and @ss.hasPermission('ecom:sync:run')")
    @PostMapping("/current")
    Object current(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                   @PathVariable Kind kind,Principal user) {
        if (kind!=Kind.SCORES) throw bad("仅商品评分支持当前快照");
        String actor=user.getName();
        var read=new AnalyticsRead();
        record Source(Bound bound,LocalDate day,String revision) {}
        var src=s.feature(tenant,actor,shop,false,"diagnosis",()->{
            var bound=authorize(actor,shop,connection,kind,true);
            var local=LocalDate.now(ZoneId.of(bound.zone));
            return new Source(bound,local,latest(tenant,connection,kind,local,local));
        });
        var bound=src.bound;
        int size="DEMO".equals(bound.mode)?2:50;
        var traces=new ArrayList<String>();
        List<Map<String,Object>> rows;
        try {
            rows=ProductScores.read(size,page->{
                s.feature(tenant,actor,shop,false,"diagnosis",()->{
                    if (!bound.equals(authorize(actor,shop,connection,kind,true))) throw conflict("分页期间授权已变化");
                    return null;
                });
                var account=shops.account(tenant,shop,bound.market,bound.mode);
                if (!bound.remote.equals(account.remoteId())) throw conflict("店铺授权不匹配");
                var args=Map.of("shop_cipher",shops.authorize(account,bound.market),"sort_field","order_count",
                        "page_size",String.valueOf(size),"page_token",String.valueOf(page));
                var response=shops.call(account,"/analytics/202611/product_scores",args,null);
                traces.add(response.request());
                return response.data();
            });
        } catch (TikTokShop.Failure e) {
            throw conflict("读取全店评分失败，请核对站点、店铺分析权限和限流状态");
        }
        return s.feature(tenant,actor,shop,true,"diagnosis",()->{
            if (!bound.equals(authorize(actor,shop,connection,kind,true)) ||
                    !src.day.equals(LocalDate.now(ZoneId.of(bound.zone)))) throw conflict("店铺授权或日期已变化，请重新读取");
            return read.report(s,actor,save(tenant,connection,actor,kind,src.day,src.day,
                    s.encode(new Snapshot(bound.zone,src.day,src.day,rows,List.of())),traces,src.revision));
        });
    }

    static class Pending extends org.springframework.web.server.ResponseStatusException {
        final long retrySeconds;
        Pending() { this("平台尚未提供截至所选日期的完整数据",3600); }
        Pending(String reason,long retrySeconds) {
            super(org.springframework.http.HttpStatus.CONFLICT,reason);
            this.retrySeconds=retrySeconds;
        }
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:query') and @ss.hasPermission('ecom:sync:run')")
    @PostMapping Object pull(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                    @PathVariable Kind kind,Principal user,@RequestParam LocalDate start,@RequestParam LocalDate end) {
        return fetch(tenant,shop,connection,kind,user.getName(),start,end,bound->{});
    }
    Map<String,Object> fetch(String tenant,String shop,String connection,Kind kind,String actor,
                             LocalDate start,LocalDate end,java.util.function.Consumer<Bound> guard) {
        if (kind==Kind.SCORES) throw bad("商品评分为当前快照，不支持按历史日期读取");
        if (kind.imported()) throw bad("该维度只支持导入店铺导出的文件");
        var read=new AnalyticsRead();
        record Source(Bound bound,String revision) {}
        var source=s.feature(tenant,actor,shop,false,"diagnosis",()->{
            var current=authorize(actor,shop,connection,kind,true);
            LocalDate today=LocalDate.now(ZoneId.of(current.zone));
            if (start.isBefore(LocalDate.of(1970,1,1)) || start.isAfter(end) || end.toEpochDay()-start.toEpochDay()>=31
                    || !end.isBefore(today)) throw bad("请选择店铺已结束的 1 至 31 个自然日");
            if (kind.live() && start.isBefore(today.minusDays(180))) throw bad("直播起始日只支持店铺最近 180 天");
            return new Source(current,latest(tenant,connection,kind,start,end));
        });
        var bound=source.bound();
        var args=new TreeMap<>(Map.of("start_date_ge",start.toString(),"end_date_lt",end.plusDays(1).toString(),
                "currency","LOCAL","page_size","DEMO".equals(bound.mode)?"1":"100","sort_field","gmv","sort_order","DESC"));
        if (kind==Kind.VIDEOS) args.put("account_type","ALL");
        if (kind.live()) {
            args.put("account_type",kind.liveAccount);
            args.put("sort_field","live_attributed_gmv");
        }
        String endpoint=kind.live()?"/analytics/202609/shop_lives/performance":"/analytics/202605/shop_"+kind.key+"/performance";
        if (kind==Kind.SKUS) {
            args.put("currency_mode",args.remove("currency"));
            args.put("sort_field","GMV");
            endpoint="/analytics/202611/shop_skus/performance";
        }
        var rows=new TreeMap<String,Map<String,Object>>();
        var requests=new ArrayList<String>();
        var tokens=new HashSet<String>();
        Long total=null;
        String currency=null;
        String updatedAt=null;
        try {
            while (true) {
                s.feature(tenant,actor,shop,false,"diagnosis",()->{
                    if (!bound.equals(authorize(actor,shop,connection,kind,true))) throw conflict("分页读取时店铺授权变化");
                    guard.accept(bound);
                    return null;
                });
                var account=shops.account(tenant,shop,bound.market,bound.mode);
                if (!bound.remote.equals(account.remoteId())) throw conflict("店铺授权不匹配");
                args.put("shop_cipher",shops.authorize(account,bound.market));
                var page=shops.call(account,endpoint,args,null);
                requests.add(page.request());
                var data=page.data();
                String available=field(data,"latest_available_date");
                if (LocalDate.parse(available).isBefore(end)) throw new Pending();
                if (kind==Kind.SKUS) {
                    if (updatedAt!=null && !updatedAt.equals(available)) throw conflict("SKU 数据可用日已变化，请重新读取");
                    updatedAt=available;
                }
                if (kind.live()) {
                    String stamp=data.path("updated_at").asText("");
                    if (updatedAt!=null && !updatedAt.equals(stamp)) throw conflict("直播报表在分页期间更新，请重新读取");
                    updatedAt=stamp;
                }
                if (kind!=Kind.SKUS || data.hasNonNull("total_count")) {
                    long size=count(data,"total_count");
                    if (size>1000 || total!=null && size!=total) throw conflict("报表超出 1000 行或总数变化，请缩短区间重试");
                    total=size;
                }
                var items=data.path(kind.key);
                if (!items.isArray()) throw conflict("经营数据缺少列表");
                if (items.size()>Integer.parseInt(args.get("page_size")) || rows.size()+items.size()>(total==null?1000:total))
                    throw conflict("经营报表条数超过分页限制或总量");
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
        } catch (TikTokShop.Failure e) {
            if (e.retry && e.waitSeconds<=86400)
                throw new Pending("平台暂时不可用或限流，请稍后重试",Math.max(300,e.waitSeconds));
            throw conflict("经营数据读取失败，请核对店铺分析授权和日期");
        } catch (DateTimeException e) { throw conflict("经营数据可用日期异常"); }
        if (total!=null && rows.size()!=total) throw conflict("经营数据不完整，请稍后重试");
        String payload=s.encode(new Snapshot(bound.zone,start,end,rows.values(),creators(rows.values())));
        return s.feature(tenant,actor,shop,true,"diagnosis",()->{
            if (!bound.equals(authorize(actor,shop,connection,kind,true))) throw conflict("店铺授权已变更，取消保存");
            guard.accept(bound);
            return read.report(s,actor,save(tenant,connection,actor,kind,start,end,payload,requests,source.revision()));
        });
    }
    private Map<String,Object> save(String tenant,String connection,String actor,Kind kind,LocalDate start,LocalDate end,
                                    String payload,List<String> requests,String initialRevision) {
        var past=s.db.queryForList("""
            select id,revision,payload from shop_analytics where tenant=? and connection_id=? and kind=? and begins=? and ends=?
            order by revision desc limit 1""",tenant,connection,kind.name(),start,end);
        String existing=past.isEmpty()?null:(String)past.getFirst().get("id");
        if (existing!=null && payload.equals(past.getFirst().get("payload"))) {
            if (kind.imported()) return Map.of("id",existing);
            // Keep the original immutable snapshot. The latest read has its own platform request IDs.
            s.record(tenant,actor,existing,"复用店铺经营报表 "+kind+" "+start+" 至 "+end+"，"+requests.size()
                    +" 页，首末请求 "+requests.getFirst()+" / "+requests.getLast());
            return Map.of("id",existing,"reused",true,"requests",requests);
        }
        if (!kind.imported() && !Objects.equals(existing,initialRevision))
            throw conflict("同一日期范围已有更新，请刷新后重新读取");
        String id=id();
        s.db.update("""
            insert into shop_analytics(tenant,connection_id,kind,id,begins,ends,revision,actor,payload,requests)
            values(?,?,?,?,?,?,?,?,?,?)""",tenant,connection,kind.name(),id,start,end,
            past.isEmpty()?1:(int)past.getFirst().get("revision")+1,actor,payload,s.encode(requests));
        s.record(tenant,actor,id,"保存店铺经营报表 "+kind+" "+start+" 至 "+end);
        return kind.imported()?Map.of("id",id):Map.of("id",id,"reused",false,"requests",requests);
    }
}
