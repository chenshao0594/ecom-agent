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
        return s.feature(tenant,user.getName(),shop,false,"diagnosis",()->{
            analytics.authorize(user.getName(),shop,connection,kind,false);
            return status(tenant,connection,kind);
        });
    }
    @PreAuthorize(READ+" and @ss.hasPermission('ecom:sync:run')")
    @PutMapping Object toggle(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                              @PathVariable Kind kind,Principal user,@RequestParam boolean enabled,
                              @RequestParam(defaultValue="") String source,@RequestParam(required=false) LocalDate from) {
        if (kind==Kind.SCORES) throw bad("商品评分为当前快照，不能配置为历史日报");
        if (from!=null && (!enabled || !(kind.imported() || kind.live())))
            throw bad("仅投递和直播任务支持指定补读起始日期");
        if (enabled && kind.live() && !source.isBlank()) throw bad("直播只支持平台只读接口");
        if (enabled && kind.imported() && !"EXPORT".equals(source))
            throw bad("评价和关键词只能开启商家导出文件读取");
        String actor=user.getName();
        return s.feature(tenant,actor,shop,true,"diagnosis",()->{
            Bound bound=analytics.authorize(actor,shop,connection,kind,enabled);
            var prior=status(tenant,connection,kind);
            String state=(String)prior.get("state");
            if (enabled) {
                if (kind.imported()) analytics.requireDelivery(tenant,actor,shop);
                if (!List.of("OFF","STOPPED","PAUSED").contains(state)) throw conflict("该维度已有定时任务");
                LocalDate day=LocalDate.now(ZoneId.of(bound.zone())).minusDays(1);
                if (from!=null) {
                    if (from.isAfter(day) || from.isBefore(day.minusDays(30)))
                        throw bad("请选择最近 31 个已结束的店铺日期，较早的报表可单独读取");
                    day=from;
                } else if ("PAUSED".equals(state)) {
                    var target=LocalDate.parse(prior.get("target_day").toString());
                    if (kind.live() && (target.isBefore(day.minusDays(179)) || target.isAfter(day)))
                        throw bad("原直播日期已超出平台范围，请指定新的补读起始日期");
                    day=target;
                }
                if ("OFF".equals(state)) s.db.update("""
                    insert into shop_analytics_schedule(tenant,connection_id,kind,actor,binding,generation,state,target_day,next_at,message)
                    values(?,?,?,?,?,?,'WAITING',?,current_timestamp(6),'等待首次读取')""",
                        tenant,connection,kind.name(),actor,s.encode(bound),id(),day);
                else s.db.update("""
                    update shop_analytics_schedule set actor=?,binding=?,generation=?,state='WAITING',
                    target_day=?,next_at=current_timestamp(6),message='等待执行'
                    where tenant=? and connection_id=? and kind=?""",actor,s.encode(bound),id(),
                        day,tenant,connection,kind.name());
            } else {
                s.db.update("""
                    update shop_analytics_schedule set state='STOPPED',generation=?,next_at=null,message='手动停止'
                    where tenant=? and connection_id=? and kind=?""",id(),tenant,connection,kind.name());
            }
            s.record(tenant,actor,connection,(enabled?"开启":"停止")+"定时经营日报 "+kind);
            return status(tenant,connection,kind);
        });
    }

    @PreAuthorize(READ+" and @ss.hasPermission('ecom:sync:run') and @ss.hasPermission('ecom:material:create')")
    @PostMapping("/retry")
    Object retry(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                 @PathVariable Kind kind,Principal user) {
        if (!kind.imported()) throw bad("仅支持重试待收投递文件");
        String actor=user.getName();
        return s.feature(tenant,actor,shop,true,"diagnosis",()->{
            var bound=analytics.authorize(actor,shop,connection,kind,true);
            int changed=s.db.update("""
                update shop_analytics_schedule set generation=?,next_at=current_timestamp(6),message='等待重试'
                where tenant=? and connection_id=? and kind=? and state='WAITING' and target_day<?
                and next_at>current_timestamp(6)""",id(),tenant,connection,kind.name(),LocalDate.now(ZoneId.of(bound.zone())));
            if (changed!=1) throw conflict("当前没有已结束且等待重试的投递日期，请刷新状态");
            s.record(tenant,actor,connection,"请求立即重试投递文件 "+kind);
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
            select a.tenant,a.connection_id,a.kind,a.actor,a.target_day,a.generation,a.binding,a.last_report,c.shop_id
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
                String shop=(String)row.get("shop_id");
                java.util.function.Consumer<Bound> guard=current->active(tenant,conn,actor,kind,token,approved,current);
                String note="";
                if (kind.imported() && row.get("last_report") instanceof String previous) {
                    // Re-read yesterday's delivery once for late revisions. Never replace a later manual correction.
                    try { analytics.delivery(tenant,shop,conn,kind,actor,day.minusDays(1),guard,previous); }
                    catch (org.springframework.web.server.ResponseStatusException e) {
                        note="，前一天的修订未读取，请核对投递文件";
                    }
                }
                var report=kind.imported()?analytics.delivery(tenant,shop,conn,kind,actor,day,guard,null)
                        :analytics.fetch(tenant,shop,conn,kind,actor,day,day,guard);
                // Explicit backfills run through yesterday, even when started before today's normal 10:00 poll.
                var nextDay=day.plusDays(1);
                var nextAt=(kind.imported() || kind.live()) && nextDay.isBefore(LocalDate.now(ZoneId.of(approved.zone())))
                        ?Timestamp.from(Instant.now()):next(day,approved.zone());
                s.db.update("""
                    update shop_analytics_schedule set state='WAITING',target_day=?,next_at=?,last_report=?,message=?
                    where tenant=? and connection_id=? and kind=? and generation=?""",
                        nextDay,nextAt,report.get("id"),"已读取 "+day+note,tenant,conn,key,token);
            } catch (ShopSignals.Missing e) {
                s.db.update("""
                    update shop_analytics_schedule set state='WAITING',next_at=timestampadd(hour,1,current_timestamp(6)),message='等待商家投递 CSV，一小时后重试'
                    where tenant=? and connection_id=? and kind=? and generation=?""",tenant,conn,key,token);
            } catch (Pending e) {
                s.db.update("""
                    update shop_analytics_schedule set state='WAITING',next_at=?,message=?
                    where tenant=? and connection_id=? and kind=? and generation=?""",
                        Timestamp.from(Instant.now().plusSeconds(e.retrySeconds)),
                        e.getReason()+"，"+(e.retrySeconds==3600?"一小时":e.retrySeconds+" 秒")+"后自动重试",tenant,conn,key,token);
            } catch (RuntimeException e) {
                String message="已暂停，请核对店铺授权、网络和报表后恢复";
                if (("REVIEWS".equals(key) || "KEYWORDS".equals(key)) && e instanceof org.springframework.web.server.ResponseStatusException failure)
                    message="已暂停，"+failure.getReason();
                s.db.update("""
                    update shop_analytics_schedule set state='PAUSED',next_at=null,message=?
                    where tenant=? and connection_id=? and kind=? and generation=?""",message,tenant,conn,key,token);
            }
        }
    }
}
