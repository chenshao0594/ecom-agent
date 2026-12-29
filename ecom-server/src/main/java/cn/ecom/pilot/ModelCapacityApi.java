package cn.ecom.pilot;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import java.security.Principal;
import java.util.*;
import static cn.ecom.pilot.Store.*;

@RestController
@RequestMapping("/api/platform/usage/capacity")
class ModelCapacityApi {
    private final Store s;
    ModelCapacityApi(Store s) { this.s=s; }

    @GetMapping
    @PreAuthorize("@ss.hasPermission('system:usage:query')")
    Map<String,Object> read() {
        return s.scoped("",()->{
            var history=s.db.queryForList("""
                    select revision,global_limit,tenant_limit,actor,created_at,replaced_at from model_capacity
                    order by revision desc limit 20""");
            var tenants=s.db.queryForList("""
                select w.id,w.name,coalesce(a.research,0) as research,coalesce(a.trials,0) as trials,
                       coalesce(q.queued,0) as queued,coalesce(q.wait_seconds,0) as wait_seconds
                from workspace w left join (
                    select tenant,sum(case when kind='TRIAL' then 1 else 0 end) as trials,
                           sum(case when kind='RESEARCH' then 1 else 0 end) as research
                    from model_slot where expires_at>current_timestamp(6) group by tenant
                ) a on w.id=a.tenant left join (
                    select tenant,count(*) as queued,timestampdiff(second,min(model_wait_since),current_timestamp(6)) as wait_seconds
                    from task where status='QUEUED' and model_wait_since is not null group by tenant
                ) q on q.tenant=w.id
                where a.tenant is not null or q.tenant is not null order by wait_seconds desc,w.id""");
            return Map.of("history",history,"tenants",tenants);
        });
    }

    @PutMapping
    @PreAuthorize("@ss.hasPermission('system:usage:configure') and @ss.hasPermission('system:usage:query')")
    void publish(@RequestBody ModelCapacity.Limits change,Principal actor) {
        int global=change.globalLimit(),individual=change.tenantLimit();
        if (global<1 || global>64 || individual<1 || individual>global)
            throw bad("全局名额须为 1 至 64，单企业名额须为正数且不超过全局");
        s.scoped("",()->{
            var current=ModelCapacity.lock(s);
            if (current.revision()!=change.revision()) throw conflict("容量版本已变化，请刷新后再操作");
            if (current.equals(change)) return null;
            int revision=current.revision()+1;
            if (s.db.update("update model_capacity set replaced_at=current_timestamp(6) where revision=? and replaced_at is null",
                    current.revision())!=1) throw conflict("容量版本已失效，请刷新后再操作");
            s.db.update("""
                    insert into model_capacity(revision,global_limit,tenant_limit,actor) values(?,?,?,?)""",
                    revision,global,individual,actor.getName());
            s.record("",actor.getName(),"model-capacity/"+revision,"调整模型并发名额，全局 "+global+"，单企业 "+individual);
            return null;
        });
    }
}
