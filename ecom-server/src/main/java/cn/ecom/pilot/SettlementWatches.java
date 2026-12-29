package cn.ecom.pilot;

import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import static cn.ecom.pilot.Store.*;

/** Each connection may follow one frozen order population and ledger per business date. */
@Service
class SettlementWatches {
    private final Store s;
    private final PlatformSync sync;
    SettlementWatches(Store s,PlatformSync sync) { this.s=s; this.sync=sync; }

    List<Map<String,Object>> active(String connection) {
        return s.db.queryForList("""
            select b.id,b.run_id,b.business_date,b.state,w.next_at,w.expires_at from settlement_watch w
            join platform_settlement b on b.tenant=w.tenant and b.id=w.last_batch
            where w.tenant=? and w.connection_id=? and w.enabled order by b.business_date desc
            """,s.tenant(),connection);
    }
    boolean permitted(Map<String,Object> connection,String actor,String book) {
        if (!sync.allowed(connection,actor) || !s.rbac.has(s.tenant(),actor,"ecom:sync:track")) return false;
        try { s.checkMaterial(actor,book); return true; }
        catch (ResponseStatusException denied) { return false; }
    }
    boolean valid(String batch,Map<String,Object> c,String actor,String book) {
        return permitted(c,actor,book) && !s.db.queryForList("""
            select 1 from settlement_watch where tenant=? and last_batch=? and enabled and expires_at>current_timestamp(6)
            """,s.tenant(),batch).isEmpty();
    }
    boolean busy(String connection) {
        return !s.db.queryForList("""
            select 1 from platform_settlement b join platform_sync r on r.tenant=b.tenant and r.id=b.run_id
            where r.tenant=? and r.connection_id=? and b.state in ('QUEUED','RUNNING')""",s.tenant(),connection).isEmpty();
    }
    String set(Map<String,Object> c,String run,String batch,String actor,boolean enable) {
        String tenant=s.tenant(),conn=(String)c.get("id");
        s.lockWorkspace(tenant);
        var base=s.one("""
            select b.business_date,b.book_id,b.state,b.total from platform_settlement b
            join platform_sync r on r.tenant=b.tenant and r.id=b.run_id
            where b.tenant=? and r.connection_id=? and r.id=? and b.id=?""",tenant,conn,run,batch);
        var day=base.get("business_date");
        if (!enable) {
            if (s.db.update("""
                update settlement_watch set enabled=false,message='已手动停止'
                where tenant=? and connection_id=? and last_batch=? and enabled""",tenant,conn,batch)!=1)
                throw conflict("跟踪批次已更新，请刷新后重试");
            s.db.update("""
                update platform_settlement set state='STOPPED',finished_at=current_timestamp(6),lease_id=null,lease_until=null,message='已手动停止跟踪'
                where tenant=? and id=? and state in ('QUEUED','RUNNING') and previous_id is not null""",tenant,batch);
            s.record(tenant,actor,batch,"停止跟踪卖家结算");
            return batch;
        }
        if (!permitted(c,actor,(String)base.get("book_id"))) throw conflict("连接、店铺、台账或跟踪授权已失效");
        if (!"SUCCEEDED".equals(base.get("state")) || ((Number)base.get("total")).intValue()==0)
            throw conflict("请选择已成功读取且有平台订单的批次");
        var prior=s.db.queryForList("""
            select w.enabled,b.previous_id,w.last_batch from settlement_watch w join platform_settlement b
            on b.tenant=w.tenant and b.id=w.last_batch where w.tenant=? and w.connection_id=? and w.business_date=?
            """,tenant,conn,day);
        if (!prior.isEmpty() && Boolean.TRUE.equals(prior.getFirst().get("enabled"))) {
            if (batch.equals(prior.getFirst().get("previous_id"))) return (String)prior.getFirst().get("last_batch");
            throw conflict("当天已有跟踪，请先停止原跟踪");
        }
        if (busy(conn)) throw conflict("本店已有结算读取任务，请在完成后重试");
        String next=copy(batch,actor);
        if (prior.isEmpty()) s.db.update("""
            insert into settlement_watch(tenant,connection_id,business_date,last_batch,enabled,expires_at,next_at)
            values(?,?,?,?,true,timestampadd(day,30,current_timestamp(6)),timestampadd(day,1,current_timestamp(6)))""",tenant,conn,day,next);
        else s.db.update("""
            update settlement_watch set last_batch=?,enabled=true,message='',expires_at=timestampadd(day,30,current_timestamp(6)),
            next_at=timestampadd(day,1,current_timestamp(6)) where tenant=? and connection_id=? and business_date=?""",next,tenant,conn,day);
        s.record(tenant,actor,next,"开启 30 天卖家结算跟踪");
        return next;
    }

    // Only the immutable inputs travel to a new observation. Never inherit a previous review decision.
    private String copy(String batch,String actor) {
        String next=id();
        s.db.update("""
            insert into platform_settlement(tenant,id,run_id,request_key,actor,business_date,book_id,state,total,previous_id)
            select tenant,?,run_id,?,?,business_date,book_id,'QUEUED',total,id from platform_settlement
            where tenant=? and id=? and state='SUCCEEDED'""",next,id(),actor,s.tenant(),batch);
        s.db.update("""
            insert into settlement_line(tenant,batch_id,order_id,order_state,payment,payment_currency,book_line,book_amount,book_currency,costs,result)
            select tenant,?,order_id,order_state,payment,payment_currency,book_line,book_amount,book_currency,costs,
                case when result='BOOK_ONLY' then 'BOOK_ONLY' else 'WAITING' end
            from settlement_line where tenant=? and batch_id=?""",next,s.tenant(),batch);
        return next;
    }
    @Scheduled(fixedDelay=60000,initialDelayString="${ecom.initial-delay-ms:1500}")
    void tick() {
        for (var row:s.db.queryForList("""
            select tenant,last_batch from settlement_watch where enabled and next_at<=current_timestamp(6) order by next_at limit 20""")) {
            String tenant=(String)row.get("tenant"),batch=(String)row.get("last_batch");
            try { s.scoped(tenant,()->{ repeat(batch);return null; }); }
            catch (RuntimeException e) {
                LoggerFactory.getLogger(getClass()).warn("结算跟踪 {} 等待恢复 ({})",batch,e.getClass().getSimpleName());
            }
        }
    }
    void repeat(String batch) {
        String tenant=s.tenant();
        s.lockWorkspace(tenant);
        var rows=s.db.queryForList("""
            select b.actor,b.book_id,b.state,c.shop_id,w.connection_id,case when w.expires_at<=current_timestamp(6) then 1 else 0 end as expired
            from settlement_watch w join platform_settlement b on b.tenant=w.tenant and b.id=w.last_batch
            join platform_connection c on c.tenant=w.tenant and c.id=w.connection_id
            where w.tenant=? and w.last_batch=? and w.enabled and w.next_at<=current_timestamp(6)""",tenant,batch);
        if (rows.isEmpty()) return;
        var w=rows.getFirst();
        String conn=(String)w.get("connection_id"),actor=(String)w.get("actor");
        var c=sync.connection((String)w.get("shop_id"),conn);
        if (((Number)w.get("expired")).intValue()==1) { stop(batch,"已到 30 天期限");return; }
        if (!permitted(c,actor,(String)w.get("book_id"))) { stop(batch,"连接、店铺、台账或跟踪授权已失效");return; }
        if (busy(conn)) {
            s.db.update("update settlement_watch set next_at=timestampadd(minute,5,current_timestamp(6)) where tenant=? and last_batch=?",tenant,batch);
            return;
        }
        if (!"SUCCEEDED".equals(w.get("state"))) { stop(batch,"上次结算未成功");return; }
        String next=copy(batch,actor);
        s.db.update("""
            update settlement_watch set last_batch=?,next_at=least(expires_at,timestampadd(day,1,current_timestamp(6)))
            where tenant=? and last_batch=?""",next,tenant,batch);
    }
    void stop(String batch,String message) {
        s.db.update("update settlement_watch set enabled=false,message=? where tenant=? and last_batch=? and enabled",
                message,s.tenant(),batch);
    }
}
