package cn.ecom.pilot;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class ModelCapacityTest {
    @Autowired Store s;
    private String workspace() {
        String id=Store.id();
        s.db.update("insert into workspace(id,name) values(?,?)",id,id);
        return id;
    }
    private boolean claim(String tenant,String run) {
        return s.scoped(tenant,()->ModelCapacity.acquire(s,tenant,"RESEARCH",run));
    }
    private ModelCapacity.Limits limits() {
        return s.scoped("",()->ModelCapacity.lock(s));
    }

    @Test void simultaneousAdmissionsCannotBothTakeLastPermitAndExpiredRunsCannotRenew() throws Exception {
        var api=new ModelCapacityApi(s);
        var before=limits();
        String a=workspace(),b=workspace();
        var one=new ModelCapacity.Limits(before.revision(),1,1);
        try (var pool=Executors.newFixedThreadPool(2)) {
            api.publish(one,()->"tester");
            assertThatThrownBy(()->api.publish(one,()->"old")).hasMessageContaining("版本");
            var barrier=new CyclicBarrier(2);
            var first=pool.submit(()->{barrier.await(3,TimeUnit.SECONDS);return claim(a,"shared");});
            var second=pool.submit(()->{barrier.await(3,TimeUnit.SECONDS);return claim(b,"shared");});
            boolean won=first.get(6,TimeUnit.SECONDS);
            assertThat(second.get(6,TimeUnit.SECONDS)).isNotEqualTo(won);
            var owner=won?a:b;
            var other=won?b:a;
            ModelCapacity.release(s,other,"RESEARCH","shared");
            assertThat(claim(other,"other")).isFalse();
            assertThat(s.json.valueToTree(api.read()).at("/tenants/0/id").asText()).isEqualTo(owner);
            s.db.update("update model_slot set expires_at=timestampadd(second,-1,current_timestamp(6)) where tenant=?",owner);
            assertThatThrownBy(()->ModelCapacity.renew(s,owner,"shared")).hasMessageContaining("到期");
            assertThat(claim(other,"other")).isTrue();
            assertThat(s.json.valueToTree(api.read()).at("/tenants/0/id").asText()).isEqualTo(other);
        } finally {
            s.db.update("delete from model_slot where tenant in (?,?)",a,b);
            api.publish(new ModelCapacity.Limits(limits().revision(),before.globalLimit(),before.tenantLimit()),()->"tester");
        }
    }

    @Test void loweringCeilingDoesNotCancelInFlightWork() {
        var api=new ModelCapacityApi(s);
        var before=limits();
        String a=workspace(),b=workspace();
        try {
            assertThat(claim(a,"1")).isTrue();
            assertThat(claim(b,"2")).isTrue();
            api.publish(new ModelCapacity.Limits(before.revision(),1,1),()->"tester");
            assertThat(s.json.valueToTree(api.read()).path("tenants").size()).isEqualTo(2);
            ModelCapacity.release(s,b,"RESEARCH","2");
            assertThat(claim(b,"3")).isFalse();
            ModelCapacity.release(s,a,"RESEARCH","1");
            assertThat(claim(b,"3")).isTrue();
        } finally {
            s.db.update("delete from model_slot where tenant in (?,?)",a,b);
            api.publish(new ModelCapacity.Limits(limits().revision(),before.globalLimit(),before.tenantLimit()),()->"tester");
        }
    }
}
