package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import java.math.*;
import java.security.Principal;
import java.time.*;
import java.util.*;
import static cn.ecom.pilot.Store.*;
import static cn.ecom.pilot.ActionGateway.field;

@RestController
@RequestMapping("/api/w/{tenant}/shops/{shop}/tiktok/{connection}/ads")
class CampaignReports {
    private final Store s;
    private final PlatformSync sync;
    private final TikTokShop shops;
    private final ActionGateway gateway;
    CampaignReports(Store s,PlatformSync sync,TikTokShop shops,ActionGateway gateway) {
        this.s=s;this.sync=sync;this.shops=shops;this.gateway=gateway;
    }
    record Account(String tenant,String shop,String connection,String market,String remote,String advertiser,boolean demo,String generation) {}
    record Metrics(BigDecimal spend,long impressions,long clicks,BigDecimal ctr,BigDecimal cpc) {}
    private Account binding(String shop,String conn,String actor) {
        var c=sync.connection(shop,conn);
        if (!sync.allowed(c,actor) || !s.rbac.has(s.tenant(),actor,"ecom:sync:ads") || !s.rbac.has(s.tenant(),actor,"ecom:sync:query"))
            throw conflict("连接或广告报告权限已撤销");
        boolean demo="DEMO".equals(c.get("source_mode"));
        String remote=(String)c.get("remote_id"),advertiser="A"+remote;
        if (!demo) {
            var cfg=shops.adsConfig(s.tenant(),shop);
            if (!remote.equals(cfg.path("shopId").asText()) || !cfg.path("advertiserId").asText().matches("[0-9]{1,40}"))
                throw conflict("请配置匹配店铺的广告日报授权");
            advertiser=field(cfg,"advertiserId");
        }
        return new Account(s.tenant(),shop,conn,(String)c.get("market"),remote,advertiser,demo,(String)c.get("ads_generation"));
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:ads') and @ss.hasPermission('ecom:sync:query')")
    @GetMapping Object history(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,Principal user,
                               @RequestParam(required=false) String id) {
        return s.feature(tenant,user.getName(),shop,false,"diagnosis",()->{
            s.checkShop(user.getName(),shop);
            var c=sync.connection(shop,connection);
            var rows=s.db.queryForList("""
                 select id,advertiser,report_day,revision,checked_at,actor from campaign_report
                 where tenant=? and connection_id=? order by checked_at desc limit 120""",tenant,connection);
            var out=new LinkedHashMap<String,Object>();
            out.put("history",rows);out.put("owner",c.get("ads_owner"));out.put("error",c.get("ads_error"));
            if (!rows.isEmpty()) {
                var record=s.one("select id,payload,requests from campaign_report where tenant=? and connection_id=? and id=?",
                        tenant,connection,id==null?rows.getFirst().get("id"):id);
                out.put("id",record.get("id"));
                for (String k:List.of("payload","requests")) out.put(k,s.decode(record.get(k),new TypeReference<JsonNode>(){}));
            }
            return out;
        });
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:ads') and @ss.hasPermission('ecom:sync:run') and @ss.hasPermission('ecom:sync:query')")
    @PostMapping Object pull(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,Principal user,
                             @RequestParam(required=false) LocalDate day) {
        return Map.of("id",fetch(tenant,shop,connection,user.getName(),day,null,null));
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:ads') and @ss.hasPermission('ecom:sync:query') and @ss.hasPermission('ecom:sync:run')")
    @PutMapping void schedule(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,Principal user,
                              @RequestParam boolean enabled) {
        String actor=user.getName();
        s.feature(tenant,actor,shop,true,"diagnosis",()->{
            s.checkShop(actor,shop);
            var c=sync.connection(shop,connection);
            if (enabled && c.get("ads_owner")!=null) throw conflict("已启用广告同步，请刷新");
            var account=enabled?binding(shop,connection,actor):null;
            s.db.update("""
                update platform_connection set ads_generation=?,ads_owner=?,ads_advertiser=?,ads_error=null,
                ads_next=case when ? then current_timestamp(6) else null end where tenant=? and id=?""",
                    enabled?id():null,enabled?actor:null,enabled?account.advertiser:null,enabled,tenant,connection);
            s.record(tenant,actor,connection,enabled?"开启广告日报同步":"停止广告日报同步");
            return null;
        });
    }
    private TikTokShop.Reply get(Account a,boolean info,Map<String,String> params) {
        return gateway.report(a.tenant,a.shop,a.market,a.demo,a.remote,a.advertiser,info,params);
    }
    static Metrics parse(JsonNode row) {
        String spend=field(row,"spend"),views=field(row,"impressions"),clicks=field(row,"clicks");
        if (!spend.matches("[0-9]{1,12}(\\.[0-9]{1,6})?") || !views.matches("[0-9]{1,15}") || !clicks.matches("[0-9]{1,15}"))
            throw conflict("广告指标缺失或格式错误");
        var money=new BigDecimal(spend).stripTrailingZeros();
        long v=Long.parseLong(views),n=Long.parseLong(clicks);
        return new Metrics(money,v,n,v==0?null:BigDecimal.valueOf(n).movePointRight(2).divide(BigDecimal.valueOf(v),2,RoundingMode.HALF_UP),
                n==0?null:money.divide(BigDecimal.valueOf(n),4,RoundingMode.HALF_UP));
    }
    private String fetch(String tenant,String shop,String conn,String actor,LocalDate date,String generation,String advertiser) {
        var a=s.feature(tenant,actor,shop,true,"diagnosis",()->binding(shop,conn,actor));
        if (generation!=null && (!generation.equals(a.generation) || !a.advertiser.equals(advertiser))) throw conflict("定时授权已变更");
        var requests=new ArrayList<String>();
        var identity=get(a,true,Map.of("advertiser_ids",s.encode(List.of(a.advertiser)),"fields","[\"advertiser_id\",\"currency\",\"timezone\"]"));
        requests.add(identity.request());
        var list=identity.data().path("list");
        if (!list.isArray() || list.size()!=1 || !a.advertiser.equals(field(list.get(0),"advertiser_id"))) throw conflict("广告主身份不匹配");
        var info=list.get(0);
        String currency=field(info,"currency"),zone=field(info,"timezone");
        LocalDate today;
        try { Currency.getInstance(currency); today=LocalDate.now(ZoneId.of(zone)); }
        catch (IllegalArgumentException | DateTimeException invalid) {throw conflict("广告主时区或币种不可用");}
        var day=date==null?today.minusDays(1):date;
        if (!day.isBefore(today)) throw bad("仅可拉取广告主时区内已结束的日期");
        var entries=new TreeMap<String,Metrics>();
        int pages=-1,count=-1;
        for (int page=1;page<=Math.max(1,pages);page++) {
            if (page>1 && !a.equals(s.scoped(tenant,()->binding(shop,conn,actor)))) throw conflict("授权已变化");
            var reply=get(a,false,Map.of("advertiser_id",a.advertiser,"report_type","BASIC","data_level","AUCTION_CAMPAIGN",
                    "dimensions","[\"campaign_id\"]","metrics","[\"spend\",\"impressions\",\"clicks\"]",
                    "start_date",day.toString(),"end_date",day.toString(),"page",String.valueOf(page),"page_size",a.demo?"1":"500"));
            requests.add(reply.request());
            var meta=reply.data().path("page_info");
            int totalPages=meta.path("total_page").asInt(-1),totalCount=meta.path("total_number").asInt(-1);
            var data=reply.data().path("list");
            if (!data.isArray() || meta.path("page").asInt()!=page || totalPages<0 || totalPages>20 || totalCount<0 || totalCount>10000
                    || (page>1 && (pages!=totalPages || count!=totalCount)) || (totalCount>0 && (data.isEmpty() || totalPages==0)))
                throw conflict("广告分页面数或总数异常，未保存半份日报");
            pages=totalPages;count=totalCount;
            for (var row:data) {
                String key=field(row.path("dimensions"),"campaign_id");
                if (!key.matches("[0-9]{1,40}") || entries.putIfAbsent(key,parse(row.path("metrics")))!=null) throw conflict("重复或无效活动编号");
            }
        }
        if (entries.size()!=count) throw conflict("广告明细条数不完整");
        String payload=s.encode(new TreeMap<>(Map.of("currency",currency,"zone",zone,"campaigns",entries)));
        return s.feature(tenant,actor,shop,true,"diagnosis",()->{
            if (!a.equals(binding(shop,conn,actor))) throw conflict("广告授权已变更，未保存");
            var prior=s.db.queryForList("""
                 select id,payload,revision from campaign_report where tenant=? and connection_id=? and advertiser=? and report_day=?
                 order by revision desc limit 1""",tenant,conn,a.advertiser,day);
            if (!prior.isEmpty() && payload.equals(prior.getFirst().get("payload"))) return (String)prior.getFirst().get("id");
            String report=id();
            s.db.update("""
                insert into campaign_report(tenant,connection_id,id,actor,advertiser,report_day,revision,payload,requests)
                values(?,?,?,?,?,?,?,?,?)""",tenant,conn,report,actor,a.advertiser,day,prior.isEmpty()?1:(int)prior.getFirst().get("revision")+1,payload,s.encode(requests));
            return report;
        });
    }
    @Scheduled(fixedDelay=60000,initialDelayString="${ecom.initial-delay-ms:1500}")
    void tick() {
        for (var row:s.db.queryForList("""
                select tenant,id,shop_id,ads_owner,ads_advertiser,ads_generation from platform_connection
                where enabled and ads_next<=current_timestamp(6) order by ads_next limit 5""")) {
            var tenant=(String)row.get("tenant");
            var conn=(String)row.get("id");
            var generation=(String)row.get("ads_generation");
            if (s.db.update("""
                update platform_connection set ads_next=timestampadd(hour,6,current_timestamp(6))
                where tenant=? and id=? and ads_generation=? and ads_next<=current_timestamp(6)""",tenant,conn,generation)!=1) continue;
            try {
                fetch(tenant,(String)row.get("shop_id"),conn,(String)row.get("ads_owner"),null,generation,(String)row.get("ads_advertiser"));
                s.db.update("update platform_connection set ads_error=null where tenant=? and id=? and ads_generation=?",tenant,conn,generation);
            } catch (RuntimeException failure) {
                s.db.update("""
                    update platform_connection set ads_error='广告日报已暂停，请检查授权、网络和报表后重新开启',ads_next=null,ads_owner=null,ads_generation=null
                    where tenant=? and id=? and ads_generation=?""",tenant,conn,generation);
            }
        }
    }
}
