package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.security.Principal;
import java.util.*;

import static cn.ecom.pilot.ShopAnalytics.*;
import static cn.ecom.pilot.Store.*;

/** Latest TikTok feedback or video search configuration for an entity selected from an authorized analysis snapshot. */
@RestController
@RequestMapping("/api/w/{tenant}/shops/{shop}/tiktok/{connection}/analytics/{kind}/{item}/insights")
class ShopInsight {
    private final Store s;
    private final TikTokShop shops;
    private final ShopAnalytics analytics;
    private static final TypeReference<JsonNode> JSON=new TypeReference<>(){};
    ShopInsight(Store s,TikTokShop shops,ShopAnalytics analytics) {
        this.s=s;this.shops=shops;this.analytics=analytics;
    }

    private record Scope(String tenant,String shop,String connection,Kind kind,String item,String report,String actor,
                         ProductDiagnosis.Metric metric) {
        String series() {return kind.name()+(metric==null?"":"_"+metric.name());}
    }
    private record Start(Bound bound,int revision,OrderReturns.Source source) {}
    private Bound authorize(Scope q,boolean write) {
        if (q.metric!=null && q.kind==Kind.VIDEOS) throw bad("视频不支持商品诊断");
        if ((q.kind!=Kind.PRODUCTS && q.kind!=Kind.SCORES && q.kind!=Kind.VIDEOS) || !q.item.matches("[0-9]{1,40}"))
            throw bad("请选择报表中的平台商品或视频编号");
        if (q.kind!=Kind.VIDEOS) {
            try {
                if (Long.parseLong(q.item)<=0) throw bad("商品编号须为正整数");
            } catch (NumberFormatException e) {
                throw bad("商品编号超出平台范围");
            }
        }
        var bound=analytics.authorize(q.actor,q.shop,q.connection,q.kind,write);
        if (q.metric==ProductDiagnosis.Metric.RETURNS && !s.rbac.has(q.tenant,q.actor,"ecom:sync:returns"))
            throw s.denied(q.tenant,q.actor,q.shop,"缺少查询售后单权限");
        var additional=q.kind==Kind.VIDEOS?Kind.KEYWORDS:Kind.REVIEWS;
        if (!s.rbac.has(q.tenant,q.actor,additional.permission) || (write && !s.rbac.has(q.tenant,q.actor,"ecom:sync:run")))
            throw s.denied(q.tenant,q.actor,q.shop,"没有查看或读取该项数据的权限");
        if (q.kind==Kind.VIDEOS && !"US".equals(bound.market())) throw bad("视频看后搜关键词仅支持美国站");
        return bound;
    }
    private void checkItem(Scope q) {
        var data=s.one("""
            select payload from shop_analytics where tenant=? and connection_id=? and kind=? and id=?
            """,q.tenant,q.connection,q.kind.name(),q.report);
        for (var row:s.decode(data.get("payload"),JSON).path("rows"))
            if (q.item.equals(row.path("id").textValue())) return;
        throw bad("当前报表未包含所选编号，请重新选择");
    }

    @GetMapping
    @PreAuthorize("@ss.hasPermission('ecom:sync:query')")
    Object history(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                   @PathVariable Kind kind,@PathVariable String item,@RequestParam String report,
                   @RequestParam(required=false) Integer revision,@RequestParam(required=false) ProductDiagnosis.Metric metric,Principal actor) {
        var q=new Scope(tenant,shop,connection,kind,item,report,actor.getName(),metric);
        return s.feature(tenant,q.actor,shop,false,"diagnosis",()->{
            var bound=authorize(q,false);
            checkItem(q);
            var history=s.db.queryForList("""
                select revision,checked_at,actor from shop_insight
                where tenant=? and connection_id=? and kind=? and entity_id=? order by revision desc limit 50
                """,tenant,connection,q.series(),item);
            if (revision==null && history.isEmpty()) return Map.of("history",history,"mode",bound.mode());
            var row=s.one("""
                select revision,checked_at,actor,request_id,report_id,payload,page_requests from shop_insight
                where tenant=? and connection_id=? and kind=? and entity_id=? and revision=?
                """,tenant,connection,q.series(),item,revision==null?history.getFirst().get("revision"):revision);
            var data=s.decode(row.remove("payload"),JSON);
            if (history.stream().noneMatch(h->h.get("revision").equals(row.get("revision"))))
                history.add(Map.of("revision",row.get("revision"),"checked_at",row.get("checked_at"),"actor",row.get("actor")));
            var requests=row.remove("page_requests");
            if (requests!=null) row.put("requests",s.decode(requests,JSON));
            if (metric!=null && metric!=ProductDiagnosis.Metric.RETURNS) return Map.of("history",history,"mode",bound.mode(),"detail",row,"data",data,
                    "evidence",ProductDiagnosis.evidence(s,connection,item,data));
            return Map.of("history",history,"mode",bound.mode(),"detail",row,"data",data);
        });
    }

    private int latest(Scope q) {
        return s.db.queryForObject("""
            select coalesce(max(revision),0) from shop_insight where tenant=? and connection_id=? and kind=? and entity_id=?
            """,Integer.class,q.tenant,q.connection,q.series(),q.item);
    }

    @PostMapping
    @PreAuthorize("@ss.hasPermission('ecom:sync:query') and @ss.hasPermission('ecom:sync:run')")
    Object read(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                @PathVariable Kind kind,@PathVariable String item,@RequestParam String report,@RequestParam(required=false) ProductDiagnosis.Metric metric,Principal actor) {
        var q=new Scope(tenant,shop,connection,kind,item,report,actor.getName(),metric);
        if (metric==ProductDiagnosis.Metric.RETURNS) throw bad("请从退货退款诊断发起售后查询");
        return pull(q,0);
    }

    @PostMapping("/returns")
    @PreAuthorize("@ss.hasPermission('ecom:sync:query') and @ss.hasPermission('ecom:sync:run') and @ss.hasPermission('ecom:sync:returns')")
    Object returns(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                   @PathVariable Kind kind,@PathVariable String item,@RequestParam String report,@RequestParam int sourceRevision,Principal actor) {
        if (sourceRevision<1) throw bad("请选择退货退款诊断版本");
        return pull(new Scope(tenant,shop,connection,kind,item,report,actor.getName(),ProductDiagnosis.Metric.RETURNS),sourceRevision);
    }
    private OrderReturns.Source source(Scope q,int revision,Bound bound) {
        return revision==0?null:OrderReturns.source(s,q.connection,q.kind.name(),q.item,revision,"DEMO".equals(bound.mode()));
    }
    private Object pull(Scope q,int sourceRevision) {
        String tenant=q.tenant,shop=q.shop,connection=q.connection,item=q.item,report=q.report;
        var kind=q.kind;
        var metric=q.metric;
        var read=new AnalyticsRead();
        var start=s.feature(tenant,q.actor,shop,false,"diagnosis",()->{
            var bound=authorize(q,true);
            checkItem(q);
            return new Start(bound,latest(q),source(q,sourceRevision,bound));
        });
        var bound=start.bound;
        var traces=new ArrayList<String>();
        String payload;
        try {
            var account=shops.account(tenant,shop,bound.market(),bound.mode());
            if (!bound.remote().equals(account.remoteId())) throw conflict("平台店铺与连接不一致");
            String cipher=shops.authorize(account,bound.market());
            Runnable guard=()->s.feature(tenant,q.actor,shop,false,"diagnosis",()->{
                if (!bound.equals(authorize(q,true))) throw conflict("店铺授权已变更，取消读取");
                return null;
            });
            String path=kind==Kind.VIDEOS?"/product/202611/search_videos/"+item+"/keywords":"/analytics/202611/product_scores/"+item;
            if (start.source!=null) {
                payload=s.encode(OrderReturns.collect(start.source,cipher,shops,account,guard,traces));
            } else if (metric==null) {
                guard.run();
                var response=shops.call(account,path,Map.of("shop_cipher",cipher),null);
                traces.add(response.request());
                payload=kind==Kind.VIDEOS?s.encode(keywords(response.data(),item)):s.encode(scores(response.data(),item));
            } else {
                int size="DEMO".equals(bound.mode())?1:50;
                payload=s.encode(ProductDiagnosis.collect(metric,item,size,token->{
                    guard.run();
                    var args=new TreeMap<>(Map.of("shop_cipher",cipher,"page_size",String.valueOf(size)));
                    if (token!=null) args.put("page_token",token);
                    var response=shops.call(account,path+"/metrics/"+metric+"/diagnosis",args,null);
                    traces.add(response.request());
                    return response.data();
                }));
            }
        } catch (TikTokShop.Failure e) {
            if (start.source!=null) throw conflict("售后查询失败，请检查退货退款授权、订单归属和平台限流");
            if (kind==Kind.VIDEOS) throw conflict("读取看后搜关键词失败，请核对美国站视频归属、最近 90 天可用范围、商品优化授权和平台限流");
            throw conflict("读取商品评分失败，请核对市场、商品归属、店铺分析授权和平台限流");
        }
        String request=traces.getFirst();
        return s.feature(tenant,q.actor,shop,true,"diagnosis",()->{
            if (!bound.equals(authorize(q,true))) throw conflict("店铺授权已变更，取消保存");
            checkItem(q);
            if (!Objects.equals(start.source,source(q,sourceRevision,bound))) throw conflict("匹配订单发生变化，请重新核对");
            var last=s.db.queryForList("""
                select revision,payload from shop_insight
                where tenant=? and connection_id=? and kind=? and entity_id=? order by revision desc limit 1
                """,tenant,connection,q.series(),item);
            int revision=last.isEmpty()?0:(int)last.getFirst().get("revision");
            boolean reused=revision>0 && payload.equals(last.getFirst().get("payload"));
            if (!reused) {
                if (revision!=start.revision) throw conflict("所选编号已有新版，请刷新后重试");
                revision++;
                s.db.update("""
                    insert into shop_insight(tenant,connection_id,kind,entity_id,revision,report_id,actor,request_id,payload,page_requests)
                    values(?,?,?,?,?,?,?,?,?,?)""",tenant,connection,q.series(),item,revision,report,q.actor,request,payload,s.encode(traces));
            }
            s.record(tenant,q.actor,report,(reused?"复用":"保存")+" "+q.series()+" "+item+" v"+revision+" 请求 "+request);
            read.save(s,q.actor,report,reused,item,revision,metric==null?null:metric.name());
            return Map.of("revision",revision,"reused",reused,"request",request,"requests",traces);
        });
    }

    // https://partner.tiktokshop.com/docv2/page/get-post-view-search-video-keywords-202611
    // Current configured set only. TikTok checks the 90-day eligibility window against its latest available date.
    static List<String> keywords(JsonNode data,String item) {
        if (!item.equals(data.path("video_id").textValue())) throw conflict("关键词视频编号不匹配");
        var words=data.path("keywords");
        if (!words.isArray() || words.size()>1000) throw conflict("平台视频关键词字段异常");
        var result=new TreeSet<String>();
        for (var word:words) {
            String v=word.textValue();
            if (v==null || v.isBlank() || v.length()>512 || v.chars().anyMatch(Character::isISOControl))
                throw conflict("平台视频关键词格式错误");
            if (!result.add(v)) throw conflict("平台视频关键词重复");
        }
        return List.copyOf(result);
    }

    // https://partner.tiktokshop.com/docv2/page/get-product-score-overview-202611
    // Rates are percentage points (1.2 means 1.2%), not fractions or a count of imported reviews.
    // Order shares and weights are fractions. Rates are already in percentage points.
    record Rate(BigDecimal value,BigDecimal target,
                @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) BigDecimal score,
                @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) BigDecimal weight,
                @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) BigDecimal top,
                @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) BigDecimal bottom) {}
    static Map<String,Rate> scores(JsonNode data,String item) {
        var product=data.path("product_info").path("product_id");
        if (data.hasNonNull("product_id") && !item.equals(data.get("product_id").textValue())
                || !product.isMissingNode() && !item.equals(product.textValue())) throw conflict("商品评分编号不匹配");
        var metrics=data.path("metrics");
        if ("NO_DATA".equals(data.path("status").asText())) {
            if (!data.hasNonNull("metrics") || metrics.isArray() && metrics.isEmpty()) return Map.of();
            throw conflict("无评分状态与指标不一致");
        }
        if (!metrics.isArray() || metrics.size()>100) throw conflict("平台商品评分字段异常");
        var result=new TreeMap<String,Rate>();
        for (var metric:metrics) {
            String code=metric.path("metric_code").textValue();
            if (code==null || code.isBlank()) throw conflict("评分指标缺失");
            if (!Set.of("ONRR","NBFR","PRR").contains(code)) continue;
            if (metric.hasNonNull("value_unit") && !"PERCENT".equals(metric.get("value_unit").textValue()))
                throw conflict("评分指标单位异常");
            var rate=new Rate(decimal(metric,"value",100),decimal(metric,"target",100),
                    code.equals("PRR")?null:decimal(metric,"score",5),code.equals("PRR")?null:decimal(metric,"weight",1),
                    decimal(metric,"top_quarter_value",100),decimal(metric,"bottom_quarter_value",100));
            if (result.put(code,rate)!=null) throw conflict("评分指标重复");
        }
        return result;
    }

    static BigDecimal decimal(JsonNode metric,String field,int max) {
        if (!metric.hasNonNull(field)) return null;
        String v=metric.get(field).textValue();
        if (v==null || v.length()>32 || !v.matches("[0-9]{1,3}(\\.[0-9]+)?")) throw conflict("评分指标格式错误");
        BigDecimal value=new BigDecimal(v);
        if (value.compareTo(BigDecimal.valueOf(max))>0) throw conflict("评分指标超出范围");
        value=value.stripTrailingZeros();
        return value.scale()<0?value.setScale(0):value;
    }
}
