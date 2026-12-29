package cn.ecom.pilot;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class ResearchBudgetTest {
    @Autowired Store s;
    private ResearchBudget budget;
    private final String tenant=Store.id();
    private final String task=Store.id();
    private static final BigDecimal ONE=BigDecimal.ONE, CAP=new BigDecimal("0.05");

    @BeforeEach void init() {
        budget=new ResearchBudget(s,"fixture","demo");
        s.db.update("insert into workspace(id,name) values(?,?)",tenant,tenant);
        s.db.update("insert into membership(tenant,login,role) values(?,'owner','ADMIN')",tenant);
        s.db.update("insert into shop(tenant,id,name,market,source_key) values(?,'us','A','US','a')",tenant);
        s.db.update("""
            insert into task(tenant,id,owner_login,request_id,goal,shop_id,market,wanted,use_page,manual_review,status,message,reserved)
            values(?,?,'owner',?,'test','us','US',1,false,false,'RUNNING','',1)
            """,tenant,task,Store.id());
        budget.publish(tenant,"platform",new ResearchBudget.Change(0,"LIVE",ONE,ONE,CAP,CAP,null));
    }
    private String reserve(String run) {
        s.db.update("insert into attempt values(?,?,?)",tenant,task,run);
        return budget.reserve(tenant,task,run,false);
    }
    @Test void unknownKeepsReserveAndLateUsageChargesOriginalPriceOnlyOnce() {
        String run=Store.id();
        assertThat(reserve(run)).isNull();
        assertThat(budget.authorize(tenant,task,run).model()).isEqualTo("fixture");
        assertThatThrownBy(()->budget.authorize(tenant,task,run)).hasMessageContaining("已签发");
        budget.end(tenant,task,"EXPIRED",null);
        assertThat(reserve(Store.id())).contains("本月模型预算不足");
        budget.publish(tenant,"platform",new ResearchBudget.Change(1,"LIVE",BigDecimal.TEN,ONE,CAP,CAP,null));
        budget.settle(tenant,task,run,100,11);
        budget.settle(tenant,task,run,100,11);
        assertThatThrownBy(()->budget.settle(tenant,task,run,1,1)).hasMessageContaining("重复");
        assertThat(s.db.queryForObject("select cost from research_run where tenant=?",BigDecimal.class,tenant))
                .isEqualByComparingTo("0.000111");
        assertThat(reserve(Store.id())).contains("单次模型费用上限");
        assertThat(s.encode(budget.dashboard(tenant))).contains("avg_ms","0.000111");
    }
    @Autowired UsageRecovery recovery;
    @Test void evidenceSettlesAnExpiredTaskAtItsOwnRateOnlyOnce() {
        String run=Store.id(),id=Store.id(),ref="local-"+run;
        assertThat(reserve(run)).isNull();
        budget.authorize(tenant,task,run);
        budget.end(tenant,task,"EXPIRED",null);
        budget.publish(tenant,"platform",new ResearchBudget.Change(1,"LIVE",BigDecimal.TEN,ONE,CAP,CAP,null));
        var lines=ModelBills.compare(List.of(new ModelBills.Local(ref,null,null,CAP,"UNKNOWN")),
                List.of(new ModelBills.Entry("receipt-1",100,11,new BigDecimal("0.000111"))));
        s.db.update("""
                insert into model_bill(tenant,id,actor,engine,month_key,result)
                select tenant,?,'platform',engine,month_key,? from research_run where tenant=? and run_id=?
                """,id,s.encode(lines),tenant,run);
        var link=new UsageRecovery.Link(ref,"receipt-1","reviewed");
        recovery.confirm(tenant,id,"platform",link);
        assertThatThrownBy(()->recovery.confirm(tenant,id,"platform",link)).hasMessageContaining("已使用");
        assertThat(s.db.queryForObject("select cost from research_run where tenant=?",BigDecimal.class,tenant))
                .isEqualByComparingTo("0.000111");
    }
    @Test void rollbackDoesNotRewriteHistoryAndDeclinesStaleDispatch() {
        String run=Store.id();
        assertThat(reserve(run)).isNull();
        var rollback=new ResearchBudget.Change(1,null,null,null,null,null,0);
        assertThat(budget.publish(tenant,"platform",rollback).engine()).isEqualTo("RULES");
        assertThatThrownBy(()->budget.authorize(tenant,task,run)).hasMessageContaining("版本已切换");
        assertThatThrownBy(()->budget.publish(tenant,"platform",rollback)).hasMessageContaining("版本已变化");
        budget.end(tenant,task,"RETRY",null);
        assertThat(s.db.queryForObject("select cost from research_run where tenant=?",BigDecimal.class,tenant)).isZero();
        String retry=Store.id();
        assertThat(reserve(retry)).isNull();
        assertThat(budget.authorize(tenant,task,retry).engine()).isEqualTo("RULES");
        assertThat(budget.delivery(tenant,task,retry,1)).isEqualTo(2);
    }
}
