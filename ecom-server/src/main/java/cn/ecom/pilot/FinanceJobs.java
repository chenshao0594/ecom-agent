package cn.ecom.pilot;

import java.security.Principal;
import java.time.*;
import java.util.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import static cn.ecom.pilot.Store.*;

@RestController
@RequestMapping("/api/w/{tenant}/shops/{shop}/tiktok/{connection}/cycles/jobs")
class FinanceJobs {
    static final String READ="@ss.hasPermission('ecom:sync:query') and @ss.hasPermission('ecom:sync:payout')";
    static final String RUN=READ+" and @ss.hasPermission('ecom:sync:run')";
    private final Store s;
    private final FinanceCycles cycles;
    private final PlatformSync sync;
    FinanceJobs(Store s,FinanceCycles cycles,PlatformSync sync) { this.s=s;this.cycles=cycles;this.sync=sync; }

    @GetMapping @PreAuthorize(READ)
    Object jobs(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,Principal user) {
        return s.feature(tenant,user.getName(),shop,false,"diagnosis",()->{
            s.checkShop(user.getName(),shop);
            sync.connection(shop,connection);
            return s.db.queryForList("""
                select id,state,kind,actor,created_at,next_at,finished,last_cycle,begins,ends,cursor_day,message
                from finance_job where tenant=? and connection_id=? order by (slot_key is null),created_at desc limit 20""",tenant,connection);
        });
    }

    @PostMapping @PreAuthorize(RUN)
    Object start(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,Principal user,
                @RequestParam(required=false) LocalDate start,@RequestParam(required=false) LocalDate end) {
        String actor=user.getName();
        boolean history=start!=null || end!=null;
        if (history && (start==null || end==null || start.isBefore(LocalDate.of(1970,1,1)) ||
                end.isBefore(start) || !end.isBefore(LocalDate.now(ZoneOffset.UTC)) || end.toEpochDay()-start.toEpochDay()>=366))
            throw bad("历史补拉须选择 1 至 366 个已结束的 UTC 自然日");
        return s.feature(tenant,actor,shop,true,"diagnosis",()->{
            cycles.binding(shop,connection,actor);
            String kind=history?"HISTORY":"ROLLING";
            if (!s.db.queryForList("select id from finance_job where tenant=? and connection_id=? and slot_key=?",tenant,connection,kind).isEmpty())
                throw conflict("同类财务任务已存在，请先停止或继续原任务");
            String id=id();
            s.db.update("""
                insert into finance_job(tenant,connection_id,shop_id,id,actor,kind,slot_key,state,next_at,begins,ends,cursor_day)
                values(?,?,?,?,?,?,?,'QUEUED',current_timestamp(6),?,?,?)""",tenant,connection,shop,id,actor,kind,kind,start,end,start);
            s.record(tenant,actor,id,"开启财务任务 "+kind);
            return Map.of("id",id);
        });
    }

    @PutMapping("/{id}") @PreAuthorize(RUN)
    void control(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                 @PathVariable String id,@RequestParam boolean resume,Principal user) {
        String actor=user.getName();
        s.feature(tenant,actor,shop,true,"diagnosis",()->{
            s.checkShop(actor,shop);
            var job=s.one("select actor,state from finance_job where tenant=? and connection_id=? and shop_id=? and id=?",tenant,connection,shop,id);
            if (!actor.equals(job.get("actor")) && !s.rbac.has(tenant,actor,"ecom:sync:connect"))
                throw s.denied(tenant,actor,shop,"仅任务发起人或连接管理员可操作");
            if (resume) cycles.binding(shop,connection,actor);
            int n=resume?s.db.update("""
                update finance_job set state='QUEUED',actor=?,next_at=current_timestamp(6),message=null
                where tenant=? and id=? and state='PAUSED'""",actor,tenant,id):
                s.db.update("""
                update finance_job set state='STOPPED',lease_id=null,slot_key=null,next_at=null
                where tenant=? and id=? and slot_key is not null""",tenant,id);
            if (n!=1) throw conflict("任务状态已变化");
            s.record(tenant,actor,id,resume?"继续财务任务":"停止财务任务");
            return null;
        });
    }

    @Scheduled(fixedDelay=5000,initialDelayString="${ecom.initial-delay-ms:1500}")
    void tick() {
        for (var row:s.db.queryForList("""
                select tenant,id from finance_job where next_at<=current_timestamp(6) order by next_at limit 3"""))
            process((String)row.get("tenant"),(String)row.get("id"));
    }

    void process(String tenant,String id) {
        String lease=id();
        if (s.db.update("""
            update finance_job set state='RUNNING',lease_id=?,next_at=timestampadd(minute,3,current_timestamp(6))
            where tenant=? and id=? and next_at<=current_timestamp(6)""",lease,tenant,id)!=1) return;
        try {
            var job=s.one("select * from finance_job where tenant=? and id=? and lease_id=?",tenant,id,lease);
            Runnable active=()->{
                if (s.db.update("""
                    update finance_job set next_at=timestampadd(minute,3,current_timestamp(6))
                    where tenant=? and id=? and lease_id=? and state='RUNNING'""",tenant,id,lease)!=1)
                    throw conflict("任务已停止或由其他执行器恢复");
            };
            boolean history="HISTORY".equals(job.get("kind"));
            LocalDate last=history?((java.sql.Date)job.get("ends")).toLocalDate():LocalDate.now(ZoneOffset.UTC).minusDays(1);
            LocalDate start=history?((java.sql.Date)job.get("cursor_day")).toLocalDate():last.minusDays(6);
            LocalDate end=start.plusDays(30).isBefore(last)?start.plusDays(30):last;
            String cycle=cycles.fetch(tenant,(String)job.get("shop_id"),(String)job.get("connection_id"),
                    (String)job.get("actor"),start,end,true,active);
            if (history) {
                boolean done=end.equals(last);
                s.db.update("""
                    update finance_job set finished=finished+1,lease_id=null,last_cycle=?,state=?,cursor_day=?,
                    slot_key=case when ? then null else slot_key end,next_at=case when ? then null else current_timestamp(6) end
                    where tenant=? and id=? and lease_id=?""",cycle,done?"DONE":"QUEUED",done?null:end.plusDays(1),done,done,tenant,id,lease);
            } else s.db.update("""
                update finance_job set state='QUEUED',finished=finished+1,lease_id=null,last_cycle=?,next_at=timestampadd(hour,6,current_timestamp(6))
                where tenant=? and id=? and lease_id=?""",cycle,tenant,id,lease);
        } catch (RuntimeException e) {
            s.db.update("""
                update finance_job set state='PAUSED',next_at=null,lease_id=null,message='请核对店铺授权、平台限制或网络后继续'
                where tenant=? and id=? and lease_id=?""",tenant,id,lease);
        }
    }
}
