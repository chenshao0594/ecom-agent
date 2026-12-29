package cn.ecom.pilot;

import org.slf4j.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import static cn.ecom.pilot.Store.*;

@Service
class PlatformSync {
    record Job(String tenant,String shop,String connection,String run,String lease,String actor,String remote,
               String mode,String market,String zone,String phase,String cursor,long since,long until,int failures) {}
    private static final Logger log=LoggerFactory.getLogger(PlatformSync.class);
    static final String RUN_FIELDS="id,seq,state,phase,since_sec,until_sec,pages,failures,next_at,message,created_at,finished_at,actor";
    private final Store s;
    private final TikTokShop client;
    PlatformSync(Store s,TikTokShop client) { this.s=s; this.client=client; }

    Map<String,Object> connection(String shop,String id) {
        return s.one("select c.*,sh.enabled as shop_enabled,sh.market,sh.time_zone from platform_connection c join shop sh on sh.tenant=c.tenant "
                +"and sh.id=c.shop_id where c.tenant=? and c.shop_id=? and c.id=?",s.tenant(),shop,id);
    }
    Map<String,Object> sources(String shop) {
        return Map.of("modes",client.modes(s.tenant(),shop),"connections",s.db.queryForList("""
            select id,source_mode,remote_id,owner_login,enabled,scheduled,start_date,watermark,next_at,follow_report,check_error
            from platform_connection where tenant=? and shop_id=? order by source_mode,remote_id
            """,s.tenant(),shop));
    }
    Map<String,Object> configure(String shop,String actor,String mode,LocalDate start,boolean enabled,boolean scheduled) {
        var sh=s.one("select market,time_zone,enabled from shop where tenant=? and id=?",s.tenant(),shop);
        if (!s.rbac.has(s.tenant(),actor,"ecom:sync:connect"))
            throw s.denied(s.tenant(),actor,shop,"未授权配置平台连接");
        if (enabled && !Boolean.TRUE.equals(sh.get("enabled"))) throw conflict("店铺已停用");
        if (!Set.of("DEMO","LIVE").contains(mode)) throw bad("平台来源无效");
        if (start.isAfter(LocalDate.now(ZoneId.of((String)sh.get("time_zone")))) || start.isBefore(LocalDate.of(1970,1,2))) throw bad("历史起始日期无效");
        TikTokShop.Account account;
        try { account=client.account(s.tenant(),shop,(String)sh.get("market"),mode); }
        catch (TikTokShop.Failure e) { throw bad(e.getMessage()); }
        var matches=s.db.queryForList("select id from platform_connection where tenant=? and shop_id=? and source_mode=? and remote_id=?",
                String.class,s.tenant(),shop,mode,account.remoteId());
        String id=matches.isEmpty()?id():matches.getFirst();
        if (matches.isEmpty()) {
            s.db.update("insert into platform_connection(tenant,id,shop_id,source_mode,remote_id,owner_login,enabled,scheduled,start_date) values(?,?,?,?,?,?,?,?,?)",
                    s.tenant(),id,shop,mode,account.remoteId(),actor,enabled,scheduled,start);
        } else {
            var c=connection(shop,id);
            if (!start.equals(((java.sql.Date)c.get("start_date")).toLocalDate()) &&
                    (c.get("watermark")!=null || !s.db.queryForList("select id from platform_sync where tenant=? and connection_id=? and state in ('QUEUED','RUNNING')",s.tenant(),id).isEmpty()))
                throw conflict("已有同步记录，请使用历史补拉更改读取范围");
            s.db.update("update platform_connection set owner_login=?,enabled=?,scheduled=?,start_date=? where tenant=? and id=?",
                    actor,enabled,scheduled,start,s.tenant(),id);
        }
        if (!enabled) cancel(id);
        s.record(s.tenant(),actor,"tiktok/"+id,enabled?"配置只读连接":"停用只读连接");
        return Map.of("id",id);
    }
    void disable(String shop,String id,String actor) {
        connection(shop,id);
        if (!s.rbac.has(s.tenant(),actor,"ecom:sync:connect"))
            throw s.denied(s.tenant(),actor,shop,"只有企业管理员可停用平台连接");
        s.db.update("update platform_connection set enabled=false,scheduled=false where tenant=? and id=?",s.tenant(),id);
        cancel(id); s.record(s.tenant(),actor,"tiktok/"+id,"停用只读连接");
    }
    private void cancel(String id) {
        s.db.update("""
            update shop_analytics_schedule set state='STOPPED',next_at=null,generation=?,message='连接已停用'
            where tenant=? and connection_id=? and state<>'STOPPED'""",Store.id(),s.tenant(),id);
        s.db.update("""
            update finance_job set state='STOPPED',lease_id=null,slot_key=null,next_at=null,message='连接已停用'
            where tenant=? and connection_id=? and slot_key is not null""",s.tenant(),id);
        s.db.update("update platform_connection set follow_report=null,checked_run=null,check_error=null,ads_owner=null,ads_generation=null,ads_next=null,ads_advertiser=null,ads_error=null where tenant=? and id=?",s.tenant(),id);
        var source=s.one("select shop_id,remote_id,source_mode from platform_connection where tenant=? and id=?",s.tenant(),id);
        s.db.update("""
            update seller_login set state='STOPPED',message='只读连接已停用',active=null,finished_at=current_timestamp(6)
            where tenant=? and shop_id=? and source_mode=? and remote_id=? and active
            """,s.tenant(),source.get("shop_id"),source.get("source_mode"),source.get("remote_id"));
        if ("LIVE".equals(source.get("source_mode")))
            s.db.update("update seller_grant set encrypted_token=null where tenant=? and shop_id=? and remote_id=?",
                    s.tenant(),source.get("shop_id"),source.get("remote_id"));
        s.db.update("update settlement_watch set enabled=false,message='连接已停用' where tenant=? and connection_id=? and enabled",
                s.tenant(),id);
        s.db.update("""
            update platform_settlement set state='STOPPED',finished_at=current_timestamp(6),lease_id=null,lease_until=null,message='连接已停用'
            where tenant=? and state in ('QUEUED','RUNNING') and run_id in
            (select id from platform_sync where tenant=? and connection_id=?)""",s.tenant(),s.tenant(),id);
        s.db.update("update platform_sync set state='STOPPED',finished_at=current_timestamp(6),lease_id=null,message='连接已停用' where tenant=? and connection_id=? and state in ('QUEUED','RUNNING')",s.tenant(),id);
    }
    private boolean eligible(String actor,String shop) {
        return s.rbac.has(s.tenant(),actor,"ecom:sync:run")
                && s.hasShop(actor,shop);
    }
    boolean allowed(Map<String,Object> c,String actor) {
        return Boolean.TRUE.equals(c.get("enabled")) && Boolean.TRUE.equals(c.get("shop_enabled")) && s.entitled(s.tenant(),"diagnosis")
                && eligible(actor,(String)c.get("shop_id")) && eligible((String)c.get("owner_login"),(String)c.get("shop_id"));
    }
    String enqueue(String shop,String id,String actor,String key,LocalDate from) {
        var c=connection(shop,id);
        if (!allowed(c,actor)) throw conflict("连接、负责人或店铺授权已失效");
        var existing=s.db.queryForList("select id from platform_sync where tenant=? and connection_id=? and request_key=?",String.class,s.tenant(),id,key);
        if (!existing.isEmpty()) return existing.getFirst();
        if (!s.db.queryForList("select id from platform_sync where tenant=? and connection_id=? and state in ('QUEUED','RUNNING')",s.tenant(),id).isEmpty())
            throw conflict("已有同步进行中");
        var zone=ZoneId.of((String)c.get("time_zone"));
        var start=((java.sql.Date)c.get("start_date")).toLocalDate();
        if (from!=null && (from.isAfter(LocalDate.now(zone)) || from.isBefore(LocalDate.of(1970,1,2)))) throw bad("历史补拉日期无效");
        long since=start.atStartOfDay(zone).toEpochSecond();
        if (c.get("watermark") instanceof Number mark) since=Math.max(since,mark.longValue()-300);
        if (from!=null) since=Math.min(since,from.atStartOfDay(zone).toEpochSecond());
        String run=id();
        long until=Instant.now().getEpochSecond();
        s.db.update("""
            insert into platform_sync(tenant,id,connection_id,request_key,actor,state,phase,since_sec,until_sec)
            values(?,?,?,?,?,'QUEUED','ORDERS',?,?)
            """,s.tenant(),run,id,key,actor,since,until);
        s.db.update("update platform_connection set next_at=timestampadd(minute,30,current_timestamp(6)) where tenant=? and id=?",s.tenant(),id);
        return run;
    }
    @Scheduled(fixedDelayString="${ecom.tiktok.tick-ms:1000}",initialDelayString="${ecom.initial-delay-ms:1500}")
    void tick() {
        var due=s.db.queryForList("""
            select tenant,id,shop_id,owner_login from platform_connection c where enabled and scheduled and next_at<=current_timestamp(6)
              and not exists(select 1 from platform_sync r where r.tenant=c.tenant and r.connection_id=c.id and r.state in ('QUEUED','RUNNING'))
            order by next_at limit 16""");
        for (var c:due) {
            String tenant=(String)c.get("tenant"),shop=(String)c.get("shop_id"),id=(String)c.get("id");
            s.scoped(tenant,()->{
                s.lockWorkspace(tenant);
                var current=connection(shop,id);
                if (!Boolean.TRUE.equals(current.get("scheduled")) || ((Timestamp)current.get("next_at")).toInstant().isAfter(Instant.now())) return null;
                String actor=(String)current.get("owner_login");
                if (allowed(current,actor)) enqueue(shop,id,actor,"auto-"+((Timestamp)current.get("next_at")).getTime(),null);
                else s.db.update("update platform_connection set next_at=timestampadd(minute,5,current_timestamp(6)) where tenant=? and id=?",tenant,id);
                return null;
            });
        }
        var jobs=s.db.queryForList("""
            select tenant,id from platform_sync where state in ('QUEUED','RUNNING') and next_at<=current_timestamp(6)
              and (lease_until is null or lease_until<=current_timestamp(6)) order by next_at,seq limit 12""");
        for (var r:jobs) try { advance((String)r.get("tenant"),(String)r.get("id")); }
        catch (RuntimeException e) { log.warn("只读同步批次 {} 等待恢复 ({})",r.get("id"),e.getClass().getSimpleName()); }
    }
    void advance(String tenant,String run) {
        Job job=s.scoped(tenant,()->claim(run));
        if (job==null) return;
        try {
            var a=client.account(tenant,job.shop,job.market,job.mode);
            if (!a.remoteId().equals(job.remote)) throw new TikTokShop.Failure("凭证指向的店铺已更换，请重新绑定",false,0);
            String cipher=client.authorize(a,job.market);
            var page=client.fetch(a,cipher,job.phase,job.cursor,job.since,job.until,ZoneId.of(job.zone));
            s.scoped(tenant,()->{ if (valid(job)) apply(job,page); return null; });
        } catch (RuntimeException e) {
            var problem=e instanceof TikTokShop.Failure f?f:new TikTokShop.Failure("平台数据未通过校验，当前页未提交",false,0);
            s.scoped(tenant,()->{
                if (!valid(job)) return null;
                int attempt=job.failures+1;
                if (problem.retry && attempt<=5) {
                    long wait=Math.min(86400,Math.max(problem.waitSeconds,1L<<attempt));
                    s.db.update("update platform_sync set failures=?,next_at=?,lease_id=null,lease_until=null,message=? where tenant=? and id=?",
                            attempt,Timestamp.from(Instant.now().plusSeconds(wait)),problem.getMessage(),tenant,run);
                } else end(run,"FAILED",problem.getMessage());
                return null;
            });
        }
    }
    private Job claim(String run) {
        s.lockWorkspace(s.tenant());
        var rows=s.db.queryForList("""
            select r.*,c.shop_id from platform_sync r join platform_connection c on c.tenant=r.tenant and c.id=r.connection_id
            where r.tenant=? and r.id=? and r.state in ('QUEUED','RUNNING') and r.next_at<=current_timestamp(6)
            and (r.lease_until is null or r.lease_until<=current_timestamp(6))
            """,s.tenant(),run);
        if (rows.isEmpty()) return null;
        var r=rows.getFirst(); String shop=(String)r.get("shop_id"),conn=(String)r.get("connection_id"),actor=(String)r.get("actor");
        var c=connection(shop,conn);
        if (!allowed(c,actor)) { end(run,"STOPPED","店铺、成员或套餐授权已失效"); return null; }
        // Pre-upgrade cursors did not record a total. Re-read the original window in a
        // fresh batch so staged rows are never mixed with the new counted pages.
        String token=(String)r.get("page_token");
        if (token!=null && token.startsWith("{")) {
            try {
                if (!s.json.readTree(token).has("seen")) {
                    String replacement=id();
                    end(run,"STOPPED","旧版游标无分页计数，按原时间范围重新同步 "+replacement);
                    s.db.update("""
                        insert into platform_sync(tenant,id,connection_id,request_key,actor,state,phase,since_sec,until_sec)
                        values(?,?,?,?,?,'QUEUED','ORDERS',?,?)""",s.tenant(),replacement,conn,"upgrade-"+run,actor,
                        r.get("since_sec"),r.get("until_sec"));
                    return null;
                }
            } catch (java.io.IOException e) {
                end(run,"FAILED","本地分页记录无法解析，请重新同步");
                return null;
            }
        }
        String lease=id();
        s.db.update("update platform_sync set state='RUNNING',lease_id=?,lease_until=timestampadd(second,90,current_timestamp(6)) where tenant=? and id=?",lease,s.tenant(),run);
        return new Job(s.tenant(),shop,conn,run,lease,actor,(String)c.get("remote_id"),(String)c.get("source_mode"),(String)c.get("market"),
                (String)c.get("time_zone"),(String)r.get("phase"),(String)r.get("page_token"),((Number)r.get("since_sec")).longValue(),
                ((Number)r.get("until_sec")).longValue(),((Number)r.get("failures")).intValue());
    }
    private boolean valid(Job j) {
        s.lockWorkspace(j.tenant);
        var leases=s.db.queryForList("select 1 from platform_sync where tenant=? and id=? and state='RUNNING' and lease_id=? and lease_until>current_timestamp(6)",j.tenant,j.run,j.lease);
        if (leases.isEmpty()) return false;
        if (allowed(connection(j.shop,j.connection),j.actor)) return true;
        end(j.run,"STOPPED","店铺、成员或套餐授权已失效"); return false;
    }
    private void end(String run,String state,String message) {
        s.db.update("update platform_sync set state=?,finished_at=current_timestamp(6),lease_id=null,lease_until=null,message=? where tenant=? and id=?",state,message,s.tenant(),run);
    }
    private void apply(Job j,TikTokShop.Page page) {
        String cursorHash=TikTokShop.cursorKey(s.json,j.cursor);
        s.db.update("insert into platform_page(tenant,run_id,phase,cursor_key,request_ids) values(?,?,?,?,?)",j.tenant,j.run,j.phase,cursorHash,page.requests());
        if (page.next()!=null && !s.db.queryForList("select 1 from platform_page where tenant=? and run_id=? and phase=? and cursor_key=?",
                j.tenant,j.run,j.phase,TikTokShop.cursorKey(s.json,page.next())).isEmpty()) throw new TikTokShop.Failure("平台重复返回同一分页游标",false,0);
        // A repeated product can mask an omitted one even when total_count matches.
        if (!page.productIds().isEmpty()) try {
            s.db.batchUpdate("insert into platform_sync_product(tenant,run_id,product_id) values(?,?,?)",
                    page.productIds().stream().map(id->new Object[]{j.tenant,j.run,id}).toList());
        } catch (DuplicateKeyException e) {
            throw new TikTokShop.Failure("商品编号跨页重复，请重新同步",false,0);
        }
        for (var o:page.orders()) saveOrder(j,o,page.requests(),page.windowFrom());
        for (var w:page.stocks()) {
            var old=s.db.queryForList("select product_id,seller_sku,available_qty,committed_qty from platform_stock where tenant=? and run_id=? and sku_id=? and warehouse_id=?",
                    j.tenant,j.run,w.sku(),w.warehouse());
            if (old.isEmpty()) s.db.update("""
                insert into platform_stock(tenant,run_id,sku_id,warehouse_id,product_id,seller_sku,available_qty,committed_qty,request_id)
                values(?,?,?,?,?,?,?,?,?)""",j.tenant,j.run,w.sku(),w.warehouse(),w.product(),w.sellerSku(),w.available(),w.committed(),stockRequest(page.requests()));
            else if (!old.getFirst().equals(stockFields(w))) throw new TikTokShop.Failure("同一 SKU 的分仓库存前后不一致，请重新同步",false,0);
        }
        boolean done=page.next()==null && j.phase.equals("STOCK");
        String phase=page.next()==null?"STOCK":j.phase;
        s.db.update("""
            update platform_sync set pages=pages+1,phase=?,page_token=?,lease_id=null,lease_until=null,failures=0,message='',next_at=current_timestamp(6)
            where tenant=? and id=?""",phase,page.next(),j.tenant,j.run);
        if (done) {
            end(j.run,"SUCCEEDED","订单与分仓库存均已读取");
            s.db.update("update platform_connection set watermark=?,next_at=timestampadd(minute,30,current_timestamp(6)) where tenant=? and id=?",j.until,j.tenant,j.connection);
        }
    }
    private String stockRequest(String requests) { int at=requests.lastIndexOf(" / "); return at<0?requests:requests.substring(at+3); }
    private Map<String,Object> stockFields(TikTokShop.Stock row) {
        Map<String,Object> m=new HashMap<>();
        m.put("product_id",row.product()); m.put("seller_sku",row.sellerSku()); m.put("available_qty",row.available()); m.put("committed_qty",row.committed());
        return m;
    }
    private void saveOrder(Job j,TikTokShop.Order o,String request,long windowFrom) {
        var old=s.db.queryForList("select updated_sec from platform_order where tenant=? and run_id=? and order_id=?",j.tenant,j.run,o.id());
        String items=s.encode(o.items());
        if (old.isEmpty()) s.db.update("""
            insert into platform_order(tenant,run_id,order_id,updated_sec,business_date,state,currency,total_amount,items,request_id)
            values(?,?,?,?,?,?,?,?,?,?)""",j.tenant,j.run,o.id(),o.updated(),o.day(),o.state(),o.currency(),o.amount(),items,request);
        else {
            // The same order can be revised in a later, non-overlapping time window.
            if (((Number)old.getFirst().get("updated_sec")).longValue()>=windowFrom)
                throw new TikTokShop.Failure("同一时间段订单编号跨页重复，请重新同步",false,0);
            s.db.update("update platform_order set updated_sec=?,business_date=?,state=?,currency=?,total_amount=?,items=?,request_id=? where tenant=? and run_id=? and order_id=?",
                    o.updated(),o.day(),o.state(),o.currency(),o.amount(),items,request,j.tenant,j.run,o.id());
        }
    }
}
