package cn.ecom.pilot;

import org.slf4j.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;

@Component
class Dispatch {
    private static final Logger log=LoggerFactory.getLogger(Dispatch.class);
    private final Store s;
    private final Tasks tasks;
    private final Operations operations;
    private final String url,key;
    private final HttpClient client=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2)).build();
    Dispatch(Store s,Tasks tasks,Operations operations,@Value("${ecom.agent-url}") String url,@Value("${ecom.agent-key}") String key) {
        this.s=s; this.tasks=tasks; this.operations=operations; this.url=url; this.key=key;
    }
    @Scheduled(fixedDelayString="${ecom.tick-ms:1200}",initialDelayString="${ecom.initial-delay-ms:1000}")
    void tick() {
        // Rotate admission by the oldest waiting task, so a busy tenant cannot always take the next free permit.
        for (String tenant:s.db.queryForList("""
                select w.id from workspace w left join (
                    select tenant,min(model_wait_since) as waiting from task
                    where status='QUEUED' and model_wait_since is not null and next_at<=current_timestamp(6)
                    group by tenant
                ) q on q.tenant=w.id order by case when q.waiting is null then 1 else 0 end,q.waiting,w.id""",String.class)) {
            try {
                Tasks.Job job=tasks.claim(tenant);
                if (job!=null) send(job);
                operations.due(tenant);
            } catch (RuntimeException failure) {
                log.warn("企业 {} 本轮调度未完成，等待下次检查（{}）",tenant,failure.getClass().getSimpleName());
            }
        }
    }
    private void send(Tasks.Job job) {
        try {
            var req=request("/runs").header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(s.encode(job))).build();
            int status=client.send(req,HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status/100==2) return;
            log.warn("任务 {} 分配返回 HTTP {}",job.task(),status);
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        catch (java.io.IOException e) { log.warn("任务 {} 分配未收到确认",job.task()); }
        try {
            var response=client.send(request("/runs/"+job.run()).GET().build(),HttpResponse.BodyHandlers.discarding());
            if (response.statusCode()==404) s.scoped(job.tenant(),() -> {
                tasks.retry(job.tenant(),job.task(),job.run(),"Agent 未接收该批次，已安排重试"); return null;
            });
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (java.io.IOException e) { log.warn("任务 {} 等待批次到期后恢复",job.task()); }
    }
    com.fasterxml.jackson.databind.JsonNode industry(String csv) {
        try {
            var req=request("/benchmark/industry").header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(s.encode(java.util.Map.of("csv",csv)))).build();
            var reply=client.send(req,HttpResponse.BodyHandlers.ofString());
            if (reply.statusCode()==400) throw Store.bad(s.json.readTree(reply.body()).path("detail").asText("样本文件无效"));
            if (reply.statusCode()==200) return s.json.readTree(reply.body());
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (java.io.IOException e) { log.warn("行业回归服务不可用"); }
        throw Store.conflict("行业样本回归失败，请稍后重试");
    }
    Object benchmark() {
        try {
            var reply=client.send(request("/benchmark").GET().build(),HttpResponse.BodyHandlers.ofString());
            if (reply.statusCode()==200) return s.json.readTree(reply.body());
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (java.io.IOException e) { log.warn("选品回归服务不可用"); }
        throw Store.conflict("选品回归服务不可用，请稍后重试");
    }
    com.fasterxml.jackson.databind.JsonNode trial(String tenant,ResearchBudget.Policy policy,String id,String sample) {
        try {
            var input=new java.util.HashMap<String,Object>(java.util.Map.of("engine",policy.engine(),"model",policy.model(),"run",id,
                    "tenant",tenant,"project",java.util.Objects.toString(policy.project(),"")));
            if (sample!=null) input.put("sample",sample);
            var payload=s.encode(input);
            var req=request("/benchmark").timeout(Duration.ofSeconds(48)).header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload)).build();
            var reply=client.send(req,HttpResponse.BodyHandlers.ofString());
            if (reply.statusCode()==200) return s.json.readTree(reply.body());
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (java.io.IOException e) { log.warn("模型标注集评测回执缺失"); }
        throw Store.conflict("评测回执不明，保留预算，请核对账单");
    }
    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(url+path)).timeout(Duration.ofSeconds(4)).header("Authorization","Bearer "+key);
    }
}
