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
    private final String project="proj_"+tenant;
    private static final BigDecimal ONE=BigDecimal.ONE, CAP=new BigDecimal("0.05");

    @org.junit.jupiter.api.io.TempDir java.nio.file.Path folder;
    @BeforeEach void init() throws Exception {
        java.nio.file.Files.writeString(folder.resolve("projects.json"),s.encode(Map.of("projects",Map.of(tenant,project))));
        budget=new ResearchBudget(s,new ProjectCosts(s,folder.toString(),"demo"),"fixture","demo");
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
        s.db.update("insert into attempt(tenant,task_id,run_id) values(?,?,?)",tenant,task,run);
        return budget.reserve(tenant,task,run,false);
    }
    @Test void rejectedSampleReleasesOnlyItsOwnReservationAndNeverChargesTwice() throws Exception {
        var sample=UUID.randomUUID();
        s.db.update("insert into industry_sample(tenant,id,actor,digest,source_csv,result) values(?,?,?,?,?,?)",
                tenant,sample.toString(),"operator",TikTokShop.digest("large"),"large","{}");
        var dispatcher=org.mockito.Mockito.mock(Dispatch.class);
        var trials=new ModelTrials(s,budget,dispatcher);
        var request=new ModelTrials.Input(1,UUID.randomUUID(),"LIVE",false,sample);
        org.mockito.Mockito.when(dispatcher.trial(tenant,budget.cards(tenant).getFirst(),request.requestId().toString(),"large"))
                .thenReturn(s.json.readTree("{\"rejected\":\"size\"}"));
        assertThatThrownBy(()->trials.run(tenant,request,()->"operator")).hasMessageContaining("48 KB");
        trials.run(tenant,request,()->"operator");
        org.mockito.Mockito.verify(dispatcher).trial(tenant,budget.cards(tenant).getFirst(),request.requestId().toString(),"large");
        org.mockito.Mockito.verifyNoMoreInteractions(dispatcher);
        var result=s.json.valueToTree(trials.history(tenant)).get(0);
        assertThat(result.get("meter_state").asText()).isEqualTo("RELEASED");
        assertThat(result.get("cost").decimalValue()).isEqualByComparingTo("0");
        assertThat(result.get("elapsed_ms").isNumber()).isTrue();
        assertThat(result.has("source_csv")).isFalse();
    }

    @Test void fractionalReceiptCannotBeRoundedIntoRealUsage() throws Exception {
        var dispatch=org.mockito.Mockito.mock(Dispatch.class);
        var trials=new ModelTrials(s,budget,dispatch);
        var request=new ModelTrials.Input(1,UUID.randomUUID(),"LIVE",false,null);
        org.mockito.Mockito.when(dispatch.trial(tenant,budget.cards(tenant).getFirst(),request.requestId().toString(),null))
                .thenReturn(s.json.readTree("""
                    {"input":12.8,"output":40,"reference":"test","report":{"rows":[]}}
                    """));
        assertThatThrownBy(()->trials.run(tenant,request,()->"operator")).hasMessageContaining("回执异常");
        var rows=s.json.valueToTree(new OperationUsage(s).trials(tenant,0,true)).get("rows");
        assertThat(rows.size()).isOne();
        assertThat(rows.get(0).path("meter_state").asText()).isEqualTo("UNKNOWN");
        assertThat(rows.get(0).path("input_units").isNumber()).isFalse();
        assertThat(rows.get(0).path("elapsed_ms").isNumber()).isTrue();
    }

    @Test void lastMonthReservationCannotAuthorizeANewMonthCall() {
        String run=Store.id();
        assertThat(reserve(run)).isNull();
        s.db.update("update research_run set month_key='2000-01' where tenant=? and run_id=?",tenant,run);
        assertThatThrownBy(()->budget.authorize(tenant,task,run)).hasMessageContaining("账期");
        assertThat(s.one("select meter_state from research_run where tenant=? and run_id=?",tenant,run))
                .containsEntry("meter_state","RESERVED");
        budget.end(tenant,task,"RETRY",null);
        assertThat(s.db.queryForObject("select cost from research_run where tenant=?",BigDecimal.class,tenant)).isZero();
        assertThat(reserve(Store.id())).isNull();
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
    @Test void invoiceDirectoryPollIsProjectScopedAndIdempotent() throws Exception {
        var costs=new ProjectCosts(s,folder.toString(),"");
        var bills=new ModelBills(s,costs,recovery);
        String month=java.time.YearMonth.now(java.time.ZoneOffset.UTC).toString();
        java.nio.file.Files.writeString(folder.resolve("projects.json"),s.encode(Map.of(
                "projects",Map.of(tenant,project),"autoRequests",List.of(tenant))));
        var file=java.nio.file.Files.createDirectories(folder.resolve("requests/"+project)).resolve(month+".csv");
        String source="project,month,reference,input,output,usd\n"+project+","+month+",ref,20,10,0.00003";
        java.nio.file.Files.writeString(file,source);
        bills.poll();bills.poll();
        assertThat(s.db.queryForList("select * from model_bill where tenant=?",tenant)).hasSize(1);
        for (String invalid:List.of(source.replace(project,"proj_b"),source.replace(month,"1999-12"),source.replace("20","-1")))
            assertThatThrownBy(()->ProjectCosts.parse(invalid,project,month)).hasMessageContaining("行号");
    }
    @Test void projectOwnershipSurvivesRemovingOriginalTenantFromConfig() throws Exception {
        var next=Store.id();
        s.db.update("insert into workspace(id,name) values(?,?)",next,next);
        java.nio.file.Files.writeString(folder.resolve("projects.json"),s.encode(Map.of("projects",Map.of(next,project))));
        var costs=new ProjectCosts(s,folder.toString(),"");
        assertThatThrownBy(()->budget.publish(next,"platform",new ResearchBudget.Change(0,"LIVE",ONE,ONE,CAP,CAP,null)))
                .hasMessageContaining("历史绑定");
        assertThatThrownBy(()->costs.verifyPeriod(next,project,java.time.YearMonth.now())).hasMessageContaining("历史绑定");
        assertThatThrownBy(()->costs.requests(next,"LIVE","2026-06",false)).hasMessageContaining("历史绑定");
        assertThat(budget.cards(next).getFirst().revision()).isZero();
    }
    @Test void rebindingFencesBothQueuedAndNewAttempts() throws Exception {
        String run=Store.id();
        assertThat(reserve(run)).isNull();
        assertThat(budget.cards(tenant).getFirst().project()).isEqualTo(project);
        java.nio.file.Files.writeString(folder.resolve("projects.json"),s.encode(Map.of("projects",Map.of(tenant,"proj_b"))));
        assertThatThrownBy(()->budget.authorize(tenant,task,run)).hasMessageContaining("重新发布");
        assertThat(reserve(Store.id())).contains("绑定");
        budget.publish(tenant,"platform",new ResearchBudget.Change(1,"RULES",null,null,null,null,null));
        assertThatThrownBy(()->budget.publish(tenant,"platform",new ResearchBudget.Change(2,null,null,null,null,null,1)))
                .hasMessageContaining("重新发布");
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
