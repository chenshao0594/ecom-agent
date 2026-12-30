package cn.ecom.pilot;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Principal;
import java.util.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import static cn.ecom.pilot.Store.*;

/** One snapshot per enterprise and condition. Membership changes and overdue assignments each produce a new event. */
@RestController
@RequestMapping("/api/platform/usage/alerts")
class SystemAlerts {
    static final String READ="@ss.hasPermission('system:usage:query')";
    static final String MANAGE=READ+" and @ss.hasPermission('system:usage:configure')";
    private final Store s;
    private final OpsEndpoints ops;

    private final AlertDuty duty;
    SystemAlerts(Store s,OpsEndpoints ops,AlertDuty duty) {this.s=s;this.ops=ops;this.duty=duty;}

    // The model trial reserves funds as UNKNOWN before dispatch. Never report a call still holding a slot.
    private static final String CONDITIONS="""
        select tenant,case when source_mode='DEMO' then 'ACTION_TEST' else 'ACTION' end as category,concat('action/',id) as item_ref
            from merchant_action where state='UNCERTAIN'
        union all
        select tenant,case when engine='LIVE' then 'METER' else 'METER_TEST' end,concat('run/',task_id,'/',run_id)
            from research_run where meter_state='UNKNOWN'
        union all
        select tenant,case when engine='LIVE' then 'METER' else 'METER_TEST' end,concat('trial/',run_id)
            from model_trial t where %s
        union all
        select tenant,'QUEUE',concat(id,'/',model_wait_since) from task where status='QUEUED' and model_wait_since<=timestampadd(second,-60,current_timestamp(6))
        union all
        select tenant,'DAILY',concat(connection_id,'/',kind,'/',generation) from shop_analytics_schedule where state='PAUSED'
        union all
        select tenant,'ARCHIVE',id from material where archive_pending=true and created_at<=timestampadd(second,-60,current_timestamp(6))
        union all
        select f.tenant,case when c.source_mode='DEMO' then 'FOLLOWUP_TEST' else 'FOLLOWUP' end,
               concat('followup/',f.id,'/',f.revision)
          from issue_followup f join platform_connection c on c.tenant=f.tenant and c.id=f.connection_id
          where not f.resolved and f.due_at<=current_timestamp(6) and %s
        """.formatted(ModelCapacity.MISSING_TRIAL,IssueFollowup.LATEST);

    private record Key(String tenant,String category) {}
    private static Key key(Map<String,Object> row) {
        return new Key((String)row.get("tenant"),(String)row.get("category"));
    }
    private static long amount(Map<String,Object> row) {return ((Number)row.get("amount")).longValue();}

    private static final class Members {
        private final MessageDigest hash;
        private long count;
        Members() {
            try {hash=MessageDigest.getInstance("SHA-256");}
            catch (NoSuchAlgorithmException e) {throw new IllegalStateException(e);}
        }
        void add(String reference) {
            hash.update(reference.getBytes(StandardCharsets.UTF_8));
            hash.update((byte)0);
            count++;
        }
        String digest() {return HexFormat.of().formatHex(hash.digest());}
    }

    @Scheduled(fixedDelay=30000,initialDelayString="${ecom.initial-delay-ms:5000}")
    void tick() {scan(null);}

    @PostMapping("/scan")
    @PreAuthorize(MANAGE)
    void refresh(Principal actor) {scan(actor.getName());}

    int scan(String actor) {
        return s.scoped("",()->{
            duty.lockScan();
            Map<Key,Map<String,Object>> latest=new HashMap<>();
            Map<Key,Members> groups=new HashMap<>();
            for (var row:s.db.queryForList("""
                    select id,tenant,category,revision,amount,members_digest,assignee,assigned_by,respond_by,assignment_version,duty_revision,duty_state,
                    case when ack_at is null and respond_by<=current_timestamp(6)
                         and assignment_version>coalesce(escalated_version,0) then 1 else 0 end overdue
                    from system_alert where is_current=true""")) {
                latest.put(key(row),row);
                if (amount(row)>0) groups.put(key(row),new Members());
            }
            // Keep only a digest for each group. Provider IDs and order details stay out of the event table.
            s.db.query("select tenant,category,item_ref from ("+CONDITIONS+") c order by tenant,category,item_ref",rs->{
                var k=new Key(rs.getString(1),rs.getString(2));
                groups.computeIfAbsent(k,ignored->new Members()).add(rs.getString(3));
            });

            String identity=null,state="DISABLED";
            if (ops.enabled("webhook")) {
                try {identity=ops.destination("webhook").identity();state="PENDING";}
                catch (ResponseStatusException invalid) {state="FAILED";}
            }
            int changed=0;
            for (var entry:groups.entrySet()) {
                var key=entry.getKey();
                var before=latest.get(key);
                String digest=entry.getValue().digest();
                boolean escalate=before!=null && digest.equals(before.get("members_digest"));
                if (escalate && ((Number)before.get("overdue")).intValue()==0) continue;
                int revision=1;
                if (before!=null) {
                    revision=(int)before.get("revision")+1;
                    s.db.update("""
                        update system_alert set is_current=null,due_at=null,lease_id=null,
                        delivery=case when delivery in ('PENDING','SENDING') then 'SUPERSEDED' else delivery end
                        where id=?""",before.get("id"));
                }
                var route=duty.route(key.tenant,key.category,escalate,before,entry.getValue().count);
                boolean retain=escalate && route.assignee()==null;
                s.db.update("""
                    insert into system_alert(id,tenant,category,revision,amount,members_digest,is_current,destination,delivery,due_at,
                        assignee,assigned_by,respond_by,assignment_version,escalated_version,duty_revision,duty_state)
                    values(?,?,?,?,?,?,true,?,?,case when ?='PENDING' then current_timestamp(6) else null end,?,?,
                        case when ?>0 then timestampadd(minute,?,current_timestamp(6)) else ? end,?,?,?,?)""",
                        id(),key.tenant,key.category,revision,entry.getValue().count,digest,identity,state,state,
                        retain?before.get("assignee"):route.assignee(),retain?before.get("assigned_by"):route.assignedBy(),
                        route.minutes(),route.minutes(),escalate?before.get("respond_by"):null,
                        escalate?before.get("assignment_version"):route.assignee()==null?0:1,
                        escalate?before.get("assignment_version"):null,route.revision(),route.state());
                changed++;
            }
            s.db.update("update alert_scan set scanned_at=current_timestamp(6) where id=1");
            if (actor!=null) s.record("",actor,"system-alerts","检查平台运行告警，变化 "+changed+" 项");
            return changed;
        });
    }

    @GetMapping
    @PreAuthorize(READ)
    Map<String,Object> list(@RequestParam(defaultValue="") String tenant,
                            @RequestParam(defaultValue="false") boolean history,
                            @RequestParam(defaultValue="0") int page) {
        if (page<0 || page>100000 || tenant.length()>64) throw bad("请核对企业或页码");
        return s.scoped("",()->{
            String filter=history?"":"and a.is_current=true and (a.amount>0 or a.delivery in ('FAILED','PENDING','SENDING'))";
            var rows=s.db.queryForList("""
                select a.id,a.tenant,w.name,coalesce(t.login_name,w.id) as login_name,a.category,a.revision,a.amount,a.is_current,a.created_at,
                a.duty_revision,a.duty_state,a.assignee,a.assigned_by,a.respond_by,a.assignment_version,a.escalated_version,
                a.actor,a.note,a.ack_at,a.delivery,a.attempts,a.due_at,a.status_code,a.sent_at
                from system_alert a join workspace w on a.tenant=w.id
                left join system_tenant t on w.id=t.workspace_id
                where (?='' or coalesce(t.login_name,w.id)=?) %s order by a.created_at desc,a.id desc limit 21 offset ?
                """.formatted(filter),tenant,tenant,20*page);
            var result=s.one("select scanned_at from alert_scan where id=1");
            result.put("rows",rows.stream().limit(20).toList());
            result.put("more",rows.size()>20);
            result.put("enabled",ops.enabled("webhook"));
            result.put("demo",ops.demo());
            return result;
        });
    }

    record Assignment(String assignee,int minutes,int version) {}
    @PostMapping("/{event}/assign")
    @PreAuthorize(MANAGE)
    void assign(@PathVariable String event,@RequestBody Assignment input,Principal actor) {
        if (input.minutes<1 || input.minutes>1440 || input.version<0)
            throw bad("请填写值班平台账号和 1 至 1440 分钟的响应时限");
        s.scoped("",()->{
            duty.lockScan();
            String login=duty.requireHandler(input.assignee).username();
            if (s.db.update("""
                update system_alert set assignee=?,assigned_by=?,assignment_version=assignment_version+1,
                    respond_by=timestampadd(minute,?,current_timestamp(6))
                where id=? and is_current=true and amount>0 and ack_at is null and assignment_version=?
                and (respond_by is null or respond_by>current_timestamp(6) or escalated_version=assignment_version)""",
                    login,actor.getName(),input.minutes,event,input.version)!=1) throw conflict("告警已变化或超时，请立即检查并刷新");
            s.record("",actor.getName(),event,"分派运行告警给 "+login+"，限 "+input.minutes+" 分钟响应");
            return null;
        });
    }

    record Ack(String note,int version) {
        Ack(String note) {this(note,0);}
    }
    @PostMapping("/{event}/ack")
    @PreAuthorize(MANAGE)
    void acknowledge(@PathVariable String event,@RequestBody Ack input,Principal actor) {
        if (input.note==null || input.note.isBlank() || input.note.length()>240) throw bad("请填写 1 至 240 字的跟进说明");
        s.scoped("",()->{
            duty.lockScan();
            if (s.db.update("""
                update system_alert set ack_at=current_timestamp(6),actor=?,note=?
                where id=? and is_current=true and amount>0 and ack_at is null and assignment_version=?
                and (respond_by is null or respond_by>current_timestamp(6) or escalated_version=assignment_version)""",
                    actor.getName(),input.note.strip(),event,input.version)!=1) throw conflict("告警已变化、超时或已确认，请立即检查并刷新");
            s.record("",actor.getName(),event,"确认运行告警并登记跟进");
            return null;
        });
    }
}
