package cn.ecom.pilot;

import org.slf4j.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;

@Component
class PlatformAutoCheck {
    private static final Logger log=LoggerFactory.getLogger(PlatformAutoCheck.class);
    private final Store s;
    private final PlatformSync sync;
    private final PlatformReconciliation recon;
    PlatformAutoCheck(Store s,PlatformSync sync,PlatformReconciliation recon) { this.s=s; this.sync=sync; this.recon=recon; }

    @Scheduled(fixedDelayString="${ecom.tiktok.check-ms:3500}",initialDelayString="${ecom.initial-delay-ms:1500}")
    void tick() {
        var due=s.db.queryForList("""
            select c.tenant,c.shop_id,c.id,c.follow_report,c.checked_run,r.id as run_id from platform_connection c
            left join platform_sync previous on previous.tenant=c.tenant and previous.id=c.checked_run
            join platform_sync r on r.tenant=c.tenant and r.connection_id=c.id and r.state='SUCCEEDED'
            and r.seq=(select min(x.seq) from platform_sync x where x.tenant=c.tenant and x.connection_id=c.id
                       and x.state='SUCCEEDED' and x.seq>coalesce(previous.seq,0))
            join workspace_access w on w.id=c.tenant and w.available
            join shop sh on sh.tenant=c.tenant and sh.id=c.shop_id and sh.enabled
            join membership m on m.tenant=c.tenant and m.login=c.owner_login and m.active and m.role<>'VIEWER'
            where c.enabled and c.follow_report is not null and (c.checked_run is null or c.checked_run<>r.id)
            and locate(',diagnosis,',concat(',',w.capabilities,','))>0
            and (m.role='ADMIN' or exists(select 1 from member_shop g where g.tenant=c.tenant and g.shop_id=c.shop_id and g.login=m.login))
            order by r.seq limit 12""");
        for (var row:due) {
            String tenant=(String)row.get("tenant"),shop=(String)row.get("shop_id"),id=(String)row.get("id"),run=(String)row.get("run_id");
            try { s.scoped(tenant,()->{
                s.lockWorkspace(tenant);
                var c=sync.connection(shop,id); String actor=(String)c.get("owner_login");
                if (!Objects.equals(row.get("follow_report"),c.get("follow_report")) ||
                    !Objects.equals(row.get("checked_run"),c.get("checked_run"))) return null;
                if (!sync.allowed(c,actor) || !s.rbac.has(tenant,actor,"ecom:sync:review")) {
                    s.db.update("""
                        update platform_connection set follow_report=null,checked_run=null,check_error=?
                        where tenant=? and id=?""","负责人权限已变化，已停止自动复核，请重新选择台账",tenant,id);
                    s.record(tenant,"系统",id,"负责人权限失效，停止自动复核");
                    return null;
                }
                var source=recon.report(id,(String)c.get("follow_report"));
                String report=recon.reconcile(c,run,((java.sql.Date)source.get("business_date")).toLocalDate(),(String)source.get("order_book"),(String)source.get("stock_book"),actor);
                s.db.update("update platform_connection set checked_run=?,follow_report=?,check_error=null where tenant=? and id=?",run,report,tenant,id);
                return null;
            }); } catch (ResponseStatusException e) {
                // A later successful run or an updated reference book can be selected for another comparison.
                log.warn("店铺 {} 自动对账需复核",id);
                s.scoped(tenant,()->{
                    s.lockWorkspace(tenant);
                    var current=sync.connection(shop,id);
                    if (Objects.equals(row.get("follow_report"),current.get("follow_report")) && Objects.equals(row.get("checked_run"),current.get("checked_run")))
                        s.db.update("update platform_connection set checked_run=?,check_error=? where tenant=? and id=?",run,e.getReason(),tenant,id);
                    return null;
                });
            } catch (RuntimeException e) { log.warn("自动对账 {} 等待重试 ({})",id,e.getClass().getSimpleName()); }
        }
    }
}
