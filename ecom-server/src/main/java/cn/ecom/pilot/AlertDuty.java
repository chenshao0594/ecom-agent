package cn.ecom.pilot;

import java.security.Principal;
import java.util.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import static cn.ecom.pilot.Store.*;

/** Versioned on-call policy per enterprise and incident category. Applies on the next new incident. */
@RestController
@RequestMapping("/api/platform/usage/alerts/duty")
class AlertDuty {
    enum Category {ACTION,ACTION_TEST,METER,METER_TEST,QUEUE,DAILY,ARCHIVE,FOLLOWUP,FOLLOWUP_TEST}
    record Change(String tenant,Category category,int revision,Boolean enabled,String handler,String backup,int minutes) {}
    record Routing(Integer revision,String state,String assignee,String assignedBy,int minutes) {}
    private static final Routing NONE=new Routing(null,null,null,null,0);
    private final Store s;
    private final AdminAuthService auth;

    AlertDuty(Store s,AdminAuthService auth) { this.s=s;this.auth=auth; }

    PermissionService.Identity find(String name) {
        if (name==null || name.isBlank() || name.length()>64) return null;
        String login=auth.demoAlias(null,name.strip())?"platform":name.strip();
        var target=s.rbac.access(null,login);
        if (target==null || !login.equals(target.identity().username()) ||
                !target.has("system:usage:query") || !target.has("system:usage:configure")) return null;
        return target.identity();
    }
    PermissionService.Identity requireHandler(String name) {
        var user=find(name);
        if (user==null) throw bad("请使用有运行告警处理权限的在用平台账号");
        return user;
    }

    void lockScan() {s.one("select id from alert_scan where id=1 for update");}

    @GetMapping
    @PreAuthorize(SystemAlerts.MANAGE)
    Object history(@RequestParam String login,@RequestParam Category category) {
        if (login.isBlank() || login.length()>64) throw bad("请填写一个企业简称");
        return s.scoped("",()->{
            var workspace=s.one("""
                select w.id,w.name,coalesce(t.login_name,w.id) login_name from workspace w
                left join system_tenant t on t.workspace_id=w.id where coalesce(t.login_name,w.id)=?
                """,login.strip());
            if (!login.strip().equals(workspace.get("login_name"))) throw bad("企业简称与登记不一致，请核对大小写");
            var rows=s.db.queryForList("""
                select revision,enabled,handler,backup,response_minutes,actor,created_at from alert_duty
                where tenant=? and category=? order by revision desc limit 20""",workspace.get("id"),category.name());
            return Map.of("workspace",workspace,"category",category,"rows",rows);
        });
    }

    private Map<String,Object> rule(String tenant,String category,Object revision) {
        var rows=s.db.queryForList("""
            select * from alert_duty where tenant=? and category=? and (revision=? or ? is null)
            order by revision desc limit 1""",tenant,category,revision,revision);
        return rows.isEmpty()?null:rows.getFirst();
    }

    @PostMapping
    @PreAuthorize(SystemAlerts.MANAGE)
    Object publish(@RequestBody Change input,Principal actor) {
        if (input.enabled==null || input.tenant==null || input.tenant.isBlank() || input.tenant.length()>64 || input.category==null || input.revision<0 ||
                input.enabled && (input.minutes<1 || input.minutes>1440)) throw bad("请核对企业、告警类别和响应时限");
        return s.scoped("",()->{
            lockScan();
            String category=input.category.name();
            String tenant=(String)s.one("select id from workspace where id=?",input.tenant).get("id");
            if (!input.tenant.equals(tenant)) throw bad("请重新选择企业");
            var old=rule(tenant,category,null);
            if (input.revision!=(old==null?0:(int)old.get("revision"))) throw conflict("值班规则已变更，请重新载入");
            if (!input.enabled && (old==null || !Boolean.TRUE.equals(old.get("enabled"))))
                throw conflict("当前未启用值班规则");
            var primary=input.enabled?requireHandler(input.handler):null;
            var backup=input.enabled && input.backup!=null && !input.backup.isBlank()?requireHandler(input.backup):null;
            if (backup!=null && backup.id()==primary.id()) throw bad("首接和升级账号不能是同一个人");
            int revision=input.revision+1;
            s.db.update("""
                insert into alert_duty(tenant,category,revision,enabled,handler,handler_id,backup,backup_id,response_minutes,actor)
                values(?,?,?,?,?,?,?,?,?,?)""",tenant,category,revision,input.enabled,
                    primary==null?null:primary.username(),primary==null?null:primary.id(),
                    backup==null?null:backup.username(),backup==null?null:backup.id(),input.enabled?input.minutes:0,actor.getName());
            s.record("",actor.getName(),tenant,(input.enabled?"发布":"停用")+"运行告警值班规则 "+category+" v"+revision);
            return Map.of("revision",revision);
        });
    }

    Routing route(String tenant,String category,boolean escalate,Map<String,Object> before,long count) {
        if (count==0) return NONE;
        Object revision=escalate?before.get("duty_revision"):null;
        if (escalate && (revision==null || !"AUTO".equals(before.get("duty_state"))
                || (int)before.get("assignment_version")!=1)) return NONE;
        var policy=rule(tenant,category,revision);
        if (policy==null || !Boolean.TRUE.equals(policy.get("enabled"))) return NONE;
        String field=escalate?"backup":"handler";
        int version=(int)policy.get("revision");
        String actor=(String)policy.get("actor");
        if (escalate && policy.get("backup")==null) return new Routing(version,"NOTIFIED",null,null,0);
        var handler=find((String)policy.get(field));
        if (handler==null || handler.id()!=((Number)policy.get(field+"_id")).longValue())
            return new Routing(version,escalate?"BACKUP_UNAVAILABLE":"UNAVAILABLE",null,null,0);
        return new Routing(version,escalate?"TRANSFERRED":"AUTO",handler.username(),actor,
                escalate?0:(int)policy.get("response_minutes"));
    }
}
