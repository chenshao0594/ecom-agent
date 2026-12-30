package cn.ecom.pilot;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;

import static cn.ecom.pilot.Store.*;
import static cn.ecom.pilot.TikTokShop.digest;

/** A human-only login is a separate, non-resumable job. Never attach the research agent. */
@Component
class SellerLogin {
    private final Store s;
    private final TikTokShop api;
    private final SellerOAuth oauth;
    private final PlatformSync sync;
    private static final Map<String,String> LOGIN_FAILURES=Map.of(
            "denied","卖家取消授权或人工验证未通过，请确认后重新登录",
            "invalid","授权回调校验失败，请核对回调配置后重新登录",
            "unsupported","已阻止跳转到未授权的登录地址，请核对站点和回调配置后使用 TikTok Shop 官方登录方式",
            "configuration","平台拒绝了应用或授权范围，请核对应用配置和权限后重新登录",
            "throttled","登录请求过于频繁，请稍后再试，避免连续提交",
            "restricted","当前站点访问受限，请核对店铺所在市场和卖家访问权限",
            "unavailable","卖家授权服务暂时不可用，请检查站点和网络，稍后重新登录");
    private static final String CURRENT="""
        select l.*,sh.enabled,sh.market as current_market,sh.time_zone,m.role as owner_role from seller_login l
        join shop sh on sh.tenant=l.tenant and sh.id=l.shop_id
        left join membership m on m.tenant=l.tenant and m.login=l.actor
        where l.tenant=? and l.id=?
        """;
    SellerLogin(Store s,TikTokShop api,SellerOAuth oauth,PlatformSync sync) {
        this.s=s; this.api=api; this.oauth=oauth; this.sync=sync;
    }
    static String locale(String market) {
        return switch (market) {
            case "US","GB","IE","SG","PH" -> "en-"+market;
            case "DE","IT","ES","FR","TH","ID","NL","PL","PT" -> market.toLowerCase(Locale.ROOT)+"-"+market;
            case "AT" -> "de-AT";
            case "BE" -> "nl-BE";
            case "VN" -> "vi-VN";
            case "JP" -> "ja-JP";
            case "MY" -> "ms-MY";
            case "MX" -> "es-MX";
            case "BR" -> "pt-BR";
            default -> "en";
        };
    }
    private boolean mayLogin(String actor) {
        return s.rbac.has(s.tenant(),actor,"ecom:sync:query") && s.rbac.has(s.tenant(),actor,"ecom:sync:login")
                && s.rbac.has(s.tenant(),actor,"ecom:sync:connect");
    }
    Map<String,Object> status(String shop,String actor,String session) {
        var modes=new ArrayList<String>();
        if (api.modes(s.tenant(),shop).contains("DEMO")) modes.add("DEMO");
        List<Map<String,Object>> grants=List.of();
        String liveIssue="";
        if (oauth.configured(s.tenant(),shop)) {
            String market=(String)s.one("select market from shop where tenant=? and id=?",s.tenant(),shop).get("market");
            try {
                var live=oauth.live(s.tenant(),shop,market);
                modes.add("LIVE");
                grants=s.db.queryForList("""
                    select remote_id,expires_at from seller_grant where tenant=? and shop_id=? and encrypted_token is not null
                    and remote_id=? and config_hash=? and expires_at>?""",s.tenant(),shop,live.remote(),live.fingerprint(),after(30));
            } catch (org.springframework.web.server.ResponseStatusException invalid) {
                if (mayLogin(actor)) liveIssue="正式授权配置与当前店铺不匹配或无效，请核对站点、桌面语言、卖家账号、回调地址和密钥。";
            }
        }
        var rows=s.db.queryForList("""
            select id,actor,source_mode,market,login_zone,login_locale,remote_id,state,message,created_at,deadline,finished_at,connection_id,
            timestampdiff(second,created_at,coalesce(finished_at,current_timestamp(6))) as elapsed,
            greatest(0,timestampdiff(second,current_timestamp(6),deadline)) as remaining,
            case when session_hash=? and actor=? then 1 else 0 end as owned
            from seller_login where tenant=? and shop_id=? order by seq desc limit 5
            """,session,actor,s.tenant(),shop);
        return Map.of("modes",modes,"jobs",rows,"grants",grants,"liveIssue",liveIssue);
    }
    Map<String,String> start(String shop,String actor,String session,String mode,String key) {
        String tenant=s.tenant();
        if (!mayLogin(actor)) throw s.denied(tenant,actor,shop,"登录需要同步查询、店铺登录和连接配置权限");
        var existing=s.db.queryForList("select * from seller_login where tenant=? and shop_id=? and request_key=?",tenant,shop,key);
        if (!existing.isEmpty()) {
            var row=existing.getFirst();
            if (!session.equals(row.get("session_hash")) || !actor.equals(row.get("actor")) || !mode.equals(row.get("source_mode")))
                throw conflict("登录请求编号已使用");
            return Map.of("id",(String)row.get("id"));
        }
        var sh=s.one("select market,enabled,time_zone from shop where tenant=? and id=?",tenant,shop);
        if (!Boolean.TRUE.equals(sh.get("enabled"))) throw conflict("店铺已停用");
        if (!s.db.queryForList("select 1 from seller_login where tenant=? and shop_id=? and active",tenant,shop).isEmpty())
            throw conflict("本店已有登录任务，请先交还或停止");
        if (s.db.queryForObject("""
            select concurrency-(select coalesce(sum(reserved),0) from task where tenant=?)
                -(select count(*) from seller_login where tenant=? and active) from workspace where id=?
            """,Integer.class,tenant,tenant,tenant)<1) throw conflict("企业并发额度不足");
        var p=oauth.profile(tenant,shop,(String)sh.get("market"),mode,api);
        String id=id();
        s.db.update("""
            insert into seller_login(tenant,id,shop_id,request_key,actor,session_hash,source_mode,remote_id,market,config_hash,
                state,active,message,deadline,heartbeat,login_zone,login_locale) values(?,?,?,?,?,?,?,?,?,?,'QUEUED',true,'等待分配独立桌面',?,?,?,?)
            """,tenant,id,shop,key,actor,session,mode,p.remote(),p.market(),p.fingerprint(),after(600),after(60),sh.get("time_zone"),p.locale());
        s.record(tenant,actor,"seller-login/"+id,"申请 "+mode+" 只读登录 "+shop+" "+p.market());
        return Map.of("id",id);
    }
    private static Timestamp after(int seconds) { return Timestamp.from(Instant.now().plusSeconds(seconds)); }
    private boolean valid(Map<String,Object> job) {
        return Boolean.TRUE.equals(job.get("active")) && Boolean.TRUE.equals(job.get("enabled"))
                && job.get("owner_role")!=null && !"VIEWER".equals(job.get("owner_role"))
                && job.get("market").equals(job.get("current_market"))
                && job.get("time_zone").equals(job.get("login_zone"))
                && ((Timestamp)job.get("deadline")).after(after(0)) && ("QUEUED".equals(job.get("state")) || ((Timestamp)job.get("heartbeat")).after(after(0)))
                && s.sessionAlive(s.tenant(),(String)job.get("actor"),(String)job.get("session_hash"))
                && s.hasShop((String)job.get("actor"),(String)job.get("shop_id"))
                && mayLogin((String)job.get("actor")) && s.entitled(s.tenant(),"diagnosis") && s.entitled(s.tenant(),"browser");
    }
    private void change(Map<String,Object> job,String state,String message,boolean terminal) {
        int changed=s.db.update("""
            update seller_login set state=?,message=?,active=?,finished_at=?,heartbeat=? where tenant=? and id=? and active and state=?
            """,state,message,terminal?null:true,terminal?after(0):null,after(45),s.tenant(),job.get("id"),job.get("state"));
        if (changed!=1) throw conflict("登录状态已变更");
        s.record(s.tenant(),(String)job.get("actor"),"seller-login/"+job.get("id"),message);
    }
    Map<String,?> action(String shop,String actor,String session,String id,String command) {
        var job=s.one(CURRENT+" and l.shop_id=?",s.tenant(),id,shop);
        boolean owner=session.equals(job.get("session_hash")) && actor.equals(job.get("actor"));
        if ("stop".equals(command) && mayLogin(actor)) {
            if (Boolean.TRUE.equals(job.get("active"))) change(job,"STOPPED","管理员 "+actor+" 已终止登录",true);
            return Map.of();
        }
        if (!valid(job)) throw conflict("登录已结束、超时或授权已失效");
        String state=(String)job.get("state");
        boolean viewing=state.equals("WAITING") && command.equals("ticket");
        if (!viewing && (!owner || !mayLogin(actor))) throw s.denied(s.tenant(),actor,id,"仅发起登录的授权会话可接管");
        if (viewing || (command.equals("ticket") && state.equals("MANUAL"))) {
            String token=id(), permission=viewing?"VIEW":"CONTROL";
            if (s.db.update("""
                update seller_desktop_ticket set ticket_hash=?,permission=?,expires_at=?,consumed=false
                where tenant=? and login_id=? and session_hash=? and actor=?
                """,digest(token),permission,after(30),s.tenant(),id,session,actor)==0)
                s.db.update("""
                    insert into seller_desktop_ticket(tenant,login_id,session_hash,actor,ticket_hash,permission,expires_at,consumed)
                    values(?,?,?,?,?,?,?,false)""",s.tenant(),id,session,actor,digest(token),permission,after(30));
            s.record(s.tenant(),actor,"seller-login/"+id,viewing?"签发只读桌面票据":"签发独占桌面票据");
            return Map.of("id",id,"tenant",s.tenant(),"run",job.get("run_id"),"ticket",token,"permission",permission);
        }
        if (command.equals("takeover") && state.equals("WAITING"))
            change(job,"MANUAL","已独占接管，请在桌面内完成登录和人工验证",false);
        else if (command.equals("pause") && state.equals("MANUAL")) {
            s.db.update("update seller_desktop_ticket set ticket_hash='' where tenant=? and login_id=?",s.tenant(),id);
            change(job,"SUSPENDED","已暂停输入，保留当前登录页面，等待继续接管",false);
        } else if (command.equals("resume") && state.equals("SUSPENDED"))
            change(job,"MANUAL","已恢复接管，请继续人工验证",false);
        else if (command.equals("return") && state.equals("READY"))
            change(job,"VERIFYING","已交还，正在核验卖家、店铺和站点",false);
        else throw conflict("当前阶段无法执行此操作，请刷新");
        return Map.of();
    }
    private SellerOAuth.Profile profile(Map<String,Object> job) {
        var p=oauth.profile(s.tenant(),(String)job.get("shop_id"),(String)job.get("market"),(String)job.get("source_mode"),api);
        if (!p.fingerprint().equals(job.get("config_hash")) || !p.remote().equals(job.get("remote_id")))
            throw conflict("登录配置已变更");
        return p;
    }
    Map<String,?> claim(List<String> full,DesktopRouting.Queue queue) {
        if (full.size()>2 || full.stream().anyMatch(Objects::isNull)) throw bad("执行器容量参数异常");
        if (queue.dedicated() && queue.tenants().isEmpty()) return Map.of();
        var args=new ArrayList<String>(full);
        String filter=full.isEmpty()?"":" and tenant not in ("+String.join(",",Collections.nCopies(full.size(),"?"))+")";
        if (!queue.tenants().isEmpty()) {
            args.addAll(queue.tenants());
            filter+=" and lower(tenant) "+(queue.dedicated()?"in":"not in")
                    +" ("+String.join(",",Collections.nCopies(queue.tenants().size(),"?"))+")";
        }
        var pending=s.db.queryForList("select tenant,id from seller_login where active and state='QUEUED'"
                +filter+" order by seq limit 1",args.toArray());
        if (pending.isEmpty()) return Map.of();
        var row=pending.getFirst();
        String tenant=(String)row.get("tenant"), id=(String)row.get("id");
        return s.scoped(tenant,()->{
            s.lockWorkspace(tenant);
            var job=s.one(CURRENT,tenant,id);
            if (!"QUEUED".equals(job.get("state"))) return Map.of();
            if (!valid(job)) { change(job,"PAUSED","登录已超时或授权已失效",true); return Map.of(); }
            SellerOAuth.Profile p;
            try { p=profile(job); }
            catch (RuntimeException e) { change(job,"PAUSED","店铺配置已变更，请重新登录",true); return Map.of(); }
            String run=id(),nonce=id();
            s.db.update("update seller_login set run_id=?,nonce_hash=? where tenant=? and id=?",run,digest(nonce),tenant,id);
            change(job,"STARTING","正在创建独立桌面",false);
            return Map.of("id",id,"tenant",tenant,"run",run,"url",p.start(nonce),"callback",p.callback(),
                    "nonce",nonce,"remote",p.remote(),"market",p.market(),"demo",p.demo(),
                    "region",Map.of("locale",job.get("login_locale"),"zone",job.get("login_zone")));
        });
    }
    record Ref(String tenant,String id,String run) {}
    private Map<String,Object> current(Ref r) {
        s.lockWorkspace(r.tenant);
        var job=s.one(CURRENT+" and l.run_id=?",r.tenant,r.id,r.run);
        if (!valid(job)) throw conflict("桌面已失效");
        return job;
    }
    Map<String,String> desktop(Ref r,String event) {
        return s.scoped(r.tenant,()->{
            var job=current(r);
            String state=(String)job.get("state");
            if (event.equals("recover")) {
                // The worker has disconnected its streams. Revoke even unconsumed tickets
                // before allowing a fresh connection. Never restore control implicitly.
                s.db.update("update seller_desktop_ticket set ticket_hash='' where tenant=? and login_id=?",r.tenant,r.id);
                if (state.equals("MANUAL")) {
                    change(job,"SUSPENDED","桌面短暂失联，已暂停输入。请继续接管后核对当前页面",false);
                    return Map.of("state","SUSPENDED");
                }
            }
            if (event.equals("scope") || event.equals("recover")) {
                if (((Timestamp)job.get("heartbeat")).before(after(32)))
                    s.db.update("update seller_login set heartbeat=? where tenant=? and id=?",after(45),r.tenant,r.id);
                return Map.of("state",state);
            }
            if (event.equals("opened") && state.equals("STARTING"))
                change(job,"WAITING","独立桌面已就绪，请管理员接管",false);
            else if (event.equals("ready") && Set.of("MANUAL","SUSPENDED").contains(state))
                change(job,"READY","授权页已返回，请交还并核验",false);
            else if (LOGIN_FAILURES.containsKey(event) && Set.of("MANUAL","SUSPENDED").contains(state))
                change(job,"PAUSED",LOGIN_FAILURES.get(event),true);
            else if (event.equals("blocked"))
                change(job,"PAUSED",state.equals("STARTING")?"独立桌面启动失败，请检查桌面服务后重新登录":"桌面连接或授权流程中断，请重新登录",true);
            else throw conflict("桌面事件不匹配");
            return Map.of();
        });
    }
    Map<String,String> ticket(Ref r,String token,String session,boolean connect) {
        return s.scoped(r.tenant,()->{
            var job=current(r);
            var t=s.one("select * from seller_desktop_ticket where tenant=? and login_id=? and session_hash=? and ticket_hash=?",
                    r.tenant,r.id,session,digest(token));
            boolean view=t.get("permission").equals("VIEW");
            if (connect==Boolean.TRUE.equals(t.get("consumed")) || (connect && !((Timestamp)t.get("expires_at")).after(after(0)))
                    || !job.get("state").equals(view?"WAITING":"MANUAL")
                    || (view && (!s.sessionAlive(r.tenant,(String)t.get("actor"),session) || !s.rbac.has(r.tenant,(String)t.get("actor"),"ecom:sync:query")))
                    || !s.hasShop((String)t.get("actor"),(String)job.get("shop_id"))
                    || (!view && (!session.equals(job.get("session_hash")) || !job.get("actor").equals(t.get("actor")))))
                throw conflict("桌面票据不可用");
            if (connect) {
                s.db.update("update seller_desktop_ticket set consumed=true where tenant=? and login_id=? and session_hash=?",r.tenant,r.id,session);
                s.record(r.tenant,(String)t.get("actor"),"seller-login/"+r.id,view?"查看等待桌面":"连接独占桌面");
            }
            return Map.of("permission",(String)t.get("permission"));
        });
    }
    void complete(Ref r,String nonce,String code) {
        var p=s.scoped(r.tenant,()->{
            var job=current(r);
            if (!"VERIFYING".equals(job.get("state")) || !digest(nonce).equals(job.get("nonce_hash")))
                throw conflict("授权回调状态无效");
            change(job,"EXCHANGING","正在核对只读授权范围",false);
            return profile(job);
        });
        String issue="未取得有效的卖家授权，请核对卖家身份和授权有效期后重新登录";
        try {
            // Do not hold any workspace locks during seller network calls.
            var grant=oauth.exchange(p,code,api);
            issue="无法核实授权店铺，请核对卖家、店铺编号、站点和接口权限后重新登录";
            if (!grant.account().remoteId().equals(p.remote()) || api.authorize(grant.account(),p.market()).isBlank())
                throw conflict("授权店铺不匹配");
            issue="只读授权保存未完成，请核对店铺配置和连接状态后重新登录";
            s.scoped(r.tenant,()->{
                var job=current(r);
                if (!"EXCHANGING".equals(job.get("state")) || !profile(job).equals(p)) throw conflict("登录授权已变更");
                oauth.save(p,grant);
                String mode=(String)job.get("source_mode");
                var matches=s.db.queryForList("""
                    select id,enabled from platform_connection where tenant=? and shop_id=? and source_mode=? and remote_id=?
                    """,r.tenant,p.shop(),mode,p.remote());
                String connection;
                boolean disabled=false;
                if (matches.isEmpty()) {
                    var start=LocalDate.now(ZoneId.of((String)job.get("time_zone"))).minusDays(7);
                    connection=(String)sync.configure(p.shop(),(String)job.get("actor"),mode,start,true,false).get("id");
                } else {
                    connection=(String)matches.getFirst().get("id");
                    disabled=!Boolean.TRUE.equals(matches.getFirst().get("enabled"));
                }
                s.db.update("update seller_login set connection_id=? where tenant=? and id=?",connection,r.tenant,r.id);
                change(job,"AUTHORIZED",disabled?"核验通过，原连接仍为停用，请手动启用":"卖家、店铺和站点已核验，可执行只读同步",true);
                return null;
            });
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            // Do not store remote response text, callback parameters or the submitted code.
            String message=issue;
            s.scoped(r.tenant,()->{
                var job=current(r);
                if ("EXCHANGING".equals(job.get("state"))) change(job,"PAUSED",message,true);
                return null;
            });
        }
    }
    void revoke(String hash) {
        s.db.update("update seller_desktop_ticket set ticket_hash='' where session_hash=?",hash);
        for (var row:s.db.queryForList("select tenant,id from seller_login where active and session_hash=?",hash))
            expire((String)row.get("tenant"),(String)row.get("id"),true);
    }
    // Called under the workspace lock. A later re-enable must never revive a revoked desktop.
    void reconcile() {
        String tenant=s.tenant();
        int slots=s.db.queryForObject("""
            select concurrency-(select coalesce(sum(reserved),0) from task where tenant=?) from workspace where id=?
            """,Integer.class,tenant,tenant);
        for (String id:s.db.queryForList("select id from seller_login where tenant=? and active order by seq",String.class,tenant)) {
            var job=s.one(CURRENT,tenant,id);
            if (!valid(job) || slots--<=0) change(job,"STOPPED","授权或并发额度变更，登录已停止",true);
        }
    }
    @Scheduled(fixedDelay=60000,initialDelayString="${ecom.initial-delay-ms:60000}")
    void purgeExpired() {
        s.db.update("update seller_grant set encrypted_token=null where expires_at<=current_timestamp and encrypted_token is not null");
    }
    @Scheduled(fixedDelay=5000,initialDelayString="${ecom.initial-delay-ms:5000}")
    void reap() {
        for (var row:s.db.queryForList("select tenant,id from seller_login where active"))
            expire((String)row.get("tenant"),(String)row.get("id"),false);
    }
    private void expire(String tenant,String id,boolean logout) {
        s.scoped(tenant,()->{
            s.lockWorkspace(tenant);
            var job=s.one(CURRENT,tenant,id);
            if (!Boolean.TRUE.equals(job.get("active"))) return null;
            if (logout) change(job,"STOPPED","用户已退出，终止登录",true);
            else if (!((Timestamp)job.get("deadline")).after(after(0)))
                change(job,"STOPPED","已超过 10 分钟登录时限，请重新登录",true);
            else if (!"QUEUED".equals(job.get("state")) && !((Timestamp)job.get("heartbeat")).after(after(0)))
                change(job,"STOPPED","桌面服务失联，请等待服务恢复后重新登录",true);
            else if (!valid(job))
                change(job,"STOPPED","会话、成员权限或店铺授权已失效，请核对后重新登录",true);
            else if ("LIVE".equals(job.get("source_mode"))) {
                try { profile(job); }
                catch (RuntimeException changed) { change(job,"STOPPED","店铺登录配置已变更",true); }
            }
            return null;
        });
    }
}
