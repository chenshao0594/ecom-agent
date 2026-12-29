package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import java.security.Principal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import static cn.ecom.pilot.Store.*;
import static cn.ecom.pilot.ShopAnalytics.*;

@RestController
@RequestMapping("/api/w/{tenant}/shops/{shop}/tiktok/{connection}/analytics/{kind}/schedule")
class AnalyticsSchedules {
    private static final String READ="@ss.hasPermission('ecom:sync:query') and @ss.hasPermission('ecom:sync:reports')";
    private final Store s;
    private final ShopAnalytics analytics;
    AnalyticsSchedules(Store s,ShopAnalytics analytics) { this.s=s;this.analytics=analytics; }

    private Map<String,Object> status(String tenant,String connection,Kind kind) {
        var rows=s.db.queryForList("""
            select actor,state,target_day,next_at,last_report,message from shop_analytics_schedule
            where tenant=? and connection_id=? and kind=?""",tenant,connection,kind.name());
        return rows.isEmpty()?Map.of("state","OFF"):rows.getFirst();
    }
    @PreAuthorize(READ)
    @GetMapping Object read(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                            @PathVariable Kind kind,Principal user) {
        if (kind.imported()) throw bad("商家导入维度没有定时任务");
        return s.feature(tenant,user.getName(),shop,false,"diagnosis",()->{
            analytics.authorize(user.getName(),shop,connection,kind,false);
            return status(tenant,connection,kind);
        });
    }
    @PreAuthorize(READ+" and @ss.hasPermission('ecom:sync:run')")
    @PutMapping Object toggle(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                              @PathVariable Kind kind,Principal user,@RequestParam boolean enabled) {
        if (kind.imported()) throw bad("商家导入维度没有定时任务");
        String actor=user.getName();
        return s.feature(tenant,actor,shop,true,"diagnosis",()->{
            Bound bound=analytics.authorize(actor,shop,connection,kind,enabled);
            var prior=status(tenant,connection,kind);
            String state=(String)prior.get("state");
            if (enabled) {
                if (!List.of("OFF","STOPPED","PAUSED").contains(state)) throw conflict("该维度已有定时任务");
                LocalDate day=LocalDate.now(ZoneId.of(bound.zone())).minusDays(1);
                if ("OFF".equals(state)) s.db.update("""
                    insert into shop_analytics_schedule(tenant,connection_id,kind,actor,binding,generation,state,target_day,next_at,message)
                    values(?,?,?,?,?,?,'WAITING',?,current_timestamp(6),'等待首次读取')""",
                        tenant,connection,kind.name(),actor,s.encode(bound),id(),day);
                else s.db.update("""
                    update shop_analytics_schedule set actor=?,binding=?,generation=?,state='WAITING',
                    target_day=?,next_at=current_timestamp(6),message='等待执行'
                    where tenant=? and connection_id=? and kind=?""",actor,s.encode(bound),id(),
                        "PAUSED".equals(state)?prior.get("target_day"):day,tenant,connection,kind.name());
            } else {
                s.db.update("""
                    update shop_analytics_schedule set state='STOPPED',generation=?,next_at=null,message='手动停止'
                    where tenant=? and connection_id=? and kind=?""",id(),tenant,connection,kind.name());
            }
            s.record(tenant,actor,connection,(enabled?"开启":"停止")+"定时经营日报 "+kind);
            return status(tenant,connection,kind);
        });
    }

    static Timestamp next(LocalDate finished,String zone) {
        return Timestamp.from(finished.plusDays(2).atTime(10,0).atZone(ZoneId.of(zone)).toInstant());
    }
    private void active(String tenant,String conn,String actor,Kind kind,String generation,Bound approved,Bound current) {
        if (!approved.equals(current) || !s.rbac.has(tenant,actor,"ecom:sync:reports") || s.db.queryForList("""
                select generation from shop_analytics_schedule
                where tenant=? and connection_id=? and kind=? and generation=? and state='RUNNING' for update""",
                tenant,conn,kind.name(),generation).isEmpty()) throw conflict("日报已停止或授权有变");
    }
    @Scheduled(fixedDelay=10000,initialDelayString="${ecom.initial-delay-ms:1500}")
    void tick() {
        for (var row:s.db.queryForList("""
            select a.tenant,a.connection_id,a.kind,a.actor,a.target_day,a.generation,a.binding,c.shop_id
            from shop_analytics_schedule a join platform_connection c on c.tenant=a.tenant and c.id=a.connection_id
            where a.next_at<=current_timestamp(6) order by a.next_at limit 5""")) {
            String tenant=(String)row.get("tenant"),conn=(String)row.get("connection_id"),actor=(String)row.get("actor");
            String token=id(),key=(String)row.get("kind");
            // Expired leases may be reclaimed. The previous worker cannot publish under its old token.
            if (s.db.update("""
                update shop_analytics_schedule set generation=?,state='RUNNING',message='读取中',next_at=timestampadd(minute,10,current_timestamp(6))
                where tenant=? and connection_id=? and kind=? and generation=? and next_at<=current_timestamp(6)""",
                    token,tenant,conn,key,row.get("generation"))!=1) continue;
            try {
                var day=LocalDate.parse(row.get("target_day").toString());
                Kind kind=Kind.valueOf(key);
                var approved=s.decode(row.get("binding"),new TypeReference<Bound>(){});
                var report=analytics.fetch(tenant,(String)row.get("shop_id"),conn,kind,actor,day,day,
                        current->active(tenant,conn,actor,kind,token,approved,current));
                s.db.update("""
                    update shop_analytics_schedule set state='WAITING',target_day=?,next_at=?,last_report=?,message=?
                    where tenant=? and connection_id=? and kind=? and generation=?""",
                        day.plusDays(1),next(day,approved.zone()),report.get("id"),"已读取 "+day,tenant,conn,key,token);
            } catch (Pending e) {
                s.db.update("""
                    update shop_analytics_schedule set state='WAITING',next_at=timestampadd(hour,1,current_timestamp(6)),message='平台数据未齐，一小时后重试'
                    where tenant=? and connection_id=? and kind=? and generation=?""",tenant,conn,key,token);
            } catch (RuntimeException e) {
                s.db.update("""
                    update shop_analytics_schedule set state='PAUSED',next_at=null,message='已暂停，请核对店铺授权、网络和报表后恢复'
                    where tenant=? and connection_id=? and kind=? and generation=?""",tenant,conn,key,token);
            }
        }
    }
}
