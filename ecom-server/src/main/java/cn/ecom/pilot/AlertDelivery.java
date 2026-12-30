package cn.ecom.pilot;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.security.Principal;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import static cn.ecom.pilot.Store.*;

/** Transactional outbox. Receivers must deduplicate event IDs and ignore older revisions. */
@RestController
@RequestMapping("/api/platform/usage/alerts")
class AlertDelivery {
    private final Store s;
    private final OpsEndpoints ops;
    private final AtomicBoolean running=new AtomicBoolean();
    AlertDelivery(Store s,OpsEndpoints ops) {this.s=s;this.ops=ops;}

    record Event(String id,String tenant,String category,int revision,long amount,
                 @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                 Boolean escalated) {}
    record Lease(Event event,String destination,String token,int attempt) {}

    @Scheduled(fixedDelay=2000,initialDelayString="${ecom.initial-delay-ms:5000}")
    void tick() {
        if (!running.compareAndSet(false,true)) return;
        // Slow delivery must not block the task and seller-login schedulers.
        Thread.startVirtualThread(()->{
            try {
                for (int i=0;i<10;i++) {
                    var lease=claim();
                    if (lease==null) break;
                    complete(lease,post(lease.event,lease.destination));
                }
            } finally {running.set(false);}
        });
    }

    Lease claim() {
        return s.scoped("",()->{
            var rows=s.db.queryForList("""
                select id,tenant,category,revision,amount,escalated_version,destination,attempts,delivery from system_alert
                where is_current=true and due_at<=current_timestamp(6) and delivery in ('PENDING','SENDING')
                order by due_at,id limit 1 for update""");
            if (rows.isEmpty()) return null;
            var r=rows.getFirst();
            var e=new Event((String)r.get("id"),(String)r.get("tenant"),(String)r.get("category"),
                    (int)r.get("revision"),(long)r.get("amount"),r.get("escalated_version")==null?null:true);
            int attempt=(int)r.get("attempts")+1;
            if (attempt>3 && "SENDING".equals(r.get("delivery"))) {
                s.db.update("update system_alert set delivery='FAILED',lease_id=null,due_at=null where id=?",e.id);
                return null;
            }
            String lease=id();
            s.db.update("""
                update system_alert set delivery='SENDING',attempts=?,lease_id=?,status_code=null,
                due_at=timestampadd(second,30,current_timestamp(6)) where id=?""",attempt,lease,e.id);
            return new Lease(e,(String)r.get("destination"),lease,attempt);
        });
    }

    int post(Event event,String destination) {
        try {
            var target=ops.destination("webhook");
            if (!target.identity().equals(destination)) return -1;
            var req=target.request("").header("Content-Type","application/json").header("Idempotency-Key",event.id)
                    .POST(HttpRequest.BodyPublishers.ofString(s.encode(event))).build();
            var response=ops.send(req);
            try (var ignored=response.body()) {return response.statusCode();}
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        } catch (IOException e) {return 0;}
        catch (ResponseStatusException | IllegalArgumentException invalid) {return -1;}
    }

    boolean complete(Lease lease,int code) {
        boolean ok=code>=200 && code<300;
        boolean retry=lease.attempt<3 && (code==0 || code==408 || code==429 || code>=500);
        return s.db.update("""
            update system_alert set delivery=?,status_code=?,sent_at=case when ? then current_timestamp(6) else null end,
                due_at=case when ? then timestampadd(second,?,current_timestamp(6)) else null end,lease_id=null
            where is_current=true and id=? and lease_id=? and delivery='SENDING'""",
            ok?"DELIVERED":retry?"PENDING":"FAILED",code,ok,retry,lease.attempt==1?15:60,
            lease.event.id,lease.token)==1;
    }

    @PreAuthorize(SystemAlerts.MANAGE)
    @PostMapping("/{event}/retry")
    void retry(@PathVariable String event,Principal actor) {
        var target=ops.destination("webhook");
        s.scoped("",()->{
            if (s.db.update("""
                update system_alert set delivery='PENDING',destination=?,due_at=current_timestamp(6)
                where id=? and is_current=true and (delivery='FAILED' or (delivery='DISABLED' and amount>0))
                and (destination is null or destination=?)""",
                    target.identity(),event,target.identity())!=1)
                throw conflict("仅可投递当前未发送或失败的告警，请核对原接收地址并刷新");
            s.record("",actor.getName(),event,"手动投递站外告警");
            return null;
        });
    }

    // Only the private Compose receiver gets synthetic requests.
    @PreAuthorize(SystemAlerts.MANAGE)
    @PostMapping("/test")
    Object test(Principal actor) {
        if (!ops.demo()) throw conflict("仅本地演示可测试投递");
        var event=new Event(id(),"platform","TEST",1,0,null);
        int code=post(event,ops.destination("webhook").identity());
        s.audit("",actor.getName(),event.id,"演示告警投递 "+code);
        if (code<200 || code>=300) throw conflict("演示接收端暂不可用");
        return Map.of("id",event.id,"code",code);
    }
}
