package cn.ecom.pilot;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

@ActiveProfiles("test")
@SpringBootTest(properties={"ecom.initial-delay-ms=3600000","ecom.demo-password="})
class RecoveryTest {
    @Autowired Store s;
    @Autowired Tasks tasks;
    @Autowired Materials materials;

    @Test void expiredLeaseCannotOverwriteNewResultsAndActualUsageSurvivesRetries() {
        String tenant="test-"+Store.id(), user=tenant;
        s.db.update("insert into workspace(id,name,quota) values (?,?,1)",tenant,tenant);
        TestIdentity.create(s,tenant,user,"ADMIN");
        s.db.update("insert into membership(tenant,login,role) values (?,?,'ADMIN')",tenant,user);
        String task=s.scoped(tenant,()->{
            s.db.update("insert into shop(tenant,id,name,market,source_key,enabled) values (?,'us','测试','US','travel-us',true)",tenant);
            String q=importCsv(tenant,"QUOTE","sku,name,spec,market,currency,purchase_currency,moq,valid_until\na,A,M,US,USD,USD,1,2099-01-01");
            String e=importCsv(tenant,"EVIDENCE","sku,spec,market,source,collected_on,sample,demand,competitor,complaint\na,M,US,sample,2020-01-01,3,test,test,test");
            return (String)tasks.create(tenant,user,new Tasks.Request(UUID.randomUUID(),"测试","us",1,q,e,false,false)).get("id");
        });
        var old=tasks.claim(tenant);
        s.scoped(tenant,()->{
            tasks.meter(tenant,task,old.run(),"model_input",90);
            tasks.meter(tenant,task,old.run(),"model_input",90);
            return s.db.update("update task set expires_at=? where tenant=? and id=?",java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(2)),tenant,task);
        });
        var fresh=tasks.claim(tenant);
        assertThat(fresh.run()).isNotEqualTo(old.run());
        var result=new Tasks.Result("test",List.of(new Tasks.Pick(2,"来源已核对")));
        assertThatThrownBy(()->s.scoped(tenant,()->{tasks.finish(tenant,task,old.run(),result);return null;}))
                .hasMessageContaining("批次已失效");
        s.scoped(tenant,()->{
            tasks.meter(tenant,task,fresh.run(),"model_input",75);
            tasks.finish(tenant,task,fresh.run(),result);
            tasks.finish(tenant,task,fresh.run(),result);
            assertThat(s.one("select billed,reserved from task where tenant=? and id=?",tenant,task)).containsEntry("billed",1).containsEntry("reserved",0);
            assertThat(s.db.queryForObject("select sum(amount) from usage_event where tenant=?",Long.class,tenant)).isEqualTo(165);
            assertThat(s.db.queryForObject("select count(*) from product where tenant=?",Integer.class,tenant)).isEqualTo(1);
            return null;
        });
        var log=new OperationUsage(s);
        var rows=s.json.valueToTree(log.workspace(tenant,()->user,"us",UUID.fromString(task),0)).get("rows");
        assertThat(rows.size()).isEqualTo(2);
        assertThat(rows.get(0).get("elapsed_ms").isNumber()).isTrue();
        assertThat(rows.get(0).get("input_units").asInt()+rows.get(1).get("input_units").asInt()).isEqualTo(165);
        assertThat(rows.toString()).contains("DELIVERED","EXPIRED");
        assertThat(s.encode(log.platform(tenant,0))).doesNotContain("测试",user);
        assertThat(s.json.valueToTree(log.platform("another-tenant",0)).get("rows").size()).isZero();
        s.scoped("another-tenant",()->{
            assertThatThrownBy(()->tasks.snapshot(task)).hasMessageContaining("资源不存在");
            assertThatThrownBy(()->s.scoped(tenant,()->tasks.snapshot(task))).hasMessageContaining("不能跨企业");
            return null;
        });
        assertThatThrownBy(s::tenant).hasMessageContaining("缺少企业上下文");
    }
    private String importCsv(String tenant,String kind,String body) {
        var file=new MockMultipartFile("file","a.csv","text/csv",body.getBytes(StandardCharsets.UTF_8));
        return (String)materials.upload(tenant,"us",kind,file).get("id");
    }
}
