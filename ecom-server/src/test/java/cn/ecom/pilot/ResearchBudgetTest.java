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
    @Test void browserEvidenceUsesTheShopCalendarOnBothSidesOfTheDateLine() throws Exception {
        var tasks=org.mockito.Mockito.mock(Tasks.class);
        var workers=new Workers(s,tasks,org.mockito.Mockito.mock(ResearchBudget.class));
        var row=Map.of("sku","bag","spec","M","demand","test","competitor","test","complaint","test","sample","1");
        var page=new Workers.Page("us","US","fixture",List.of(row));
        var run=Store.id();
        org.mockito.Mockito.when(tasks.grant(tenant,task,run,"computer",Set.of("RUNNING","VERIFYING")))
                .thenReturn(Map.of("use_page",true,"shop_id","us","market","US","status","RUNNING"));
        for (String zone:List.of("Etc/GMT+12","Pacific/Kiritimati")) {
            s.db.update("update shop set time_zone=? where tenant=?",zone,tenant);
            var first=s.scoped(tenant,()->s.shopToday("us"));
            workers.capture(tenant,task,run,page);
            var saved=s.db.queryForObject("select page_evidence from task where tenant=?",String.class,tenant);
            var last=s.scoped(tenant,()->s.shopToday("us"));
            assertThat(s.json.readTree(saved).get(0).path("collected_on").asText()).isIn(first.toString(),last.toString());
        }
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
    @Test void onlyPublishedAndStillBoundProjectsCanReadProviderData() throws Exception {
        var costs=new ProjectCosts(s,folder.toString(),"");
        java.nio.file.Files.writeString(folder.resolve("projects.json"),s.encode(Map.of("projects",Map.of(tenant,"proj_unpublished"))));
        assertThatThrownBy(()->costs.verifyPeriod(tenant,"proj_unpublished",java.time.YearMonth.now())).hasMessageContaining("先发布");
        assertThatThrownBy(()->costs.recheck(tenant,"LIVE",project,"2026-01")).hasMessageContaining("变更");
    }
    @Test void dailyUsageIsGroupedByOneProjectAndOneUtcDay() throws Exception {
        var days=new TreeMap<java.time.LocalDate,ProjectCosts.Tokens>();
        var month=java.time.YearMonth.of(2024,11);
        String json="""
                {"has_more":false,"data":[{"start_time":1730419200,"end_time":1730505600,"results":[
                {"object":"organization.usage.completions.result","project_id":"proj_a","input_tokens":100,
                "output_tokens":30,"input_cached_tokens":40,"num_model_requests":1}]}]}""";
        ProjectCosts.appendUsage(s.json.readTree(json),"proj_a",month,days);
        assertThat(days.get(month.atDay(1))).isEqualTo(new ProjectCosts.Tokens(1,100,30,40));
        assertThatThrownBy(()->ProjectCosts.appendUsage(s.json.readTree(json),"proj_a",month,days)).hasMessageContaining("账期");
        for (String invalid:List.of(json.replace("proj_a","proj_b"),json.replace(":40",":101"),json.replace(":30",":3.5"),
                json.replace(":30",":-3"),json.replace("1730505600","1730505601"),json.replace("input_tokens","unknown")))
            assertThatThrownBy(()->ProjectCosts.appendUsage(s.json.readTree(invalid),"proj_a",month,new TreeMap<>())).isInstanceOf(RuntimeException.class);
    }
    @Test void nativeUsagePagesRequireCompleteMonthAndStableProjectBeforeSaving() throws Exception {
        var period=java.time.YearMonth.of(2024,2);
        var file=folder.resolve("projects.json");
        java.nio.file.Files.writeString(file,s.encode(Map.of("projects",Map.of(tenant,project),"adminKey","fixture")));
        var pages=new ArrayDeque<com.fasterxml.jackson.databind.JsonNode>();
        var uris=new ArrayList<String>();
        var costs=new ProjectCosts(s,folder.toString(),"") {
            @Override com.fasterxml.jackson.databind.JsonNode readPage(java.net.http.HttpRequest req) {
                assertThat(req.method()).isEqualTo("GET");
                assertThat(req.headers().firstValue("Authorization")).contains("Bearer fixture");
                uris.add(req.uri().toString());
                return pages.remove();
            }
        };
        var buckets=new ArrayList<Object>();
        for (int day=1;day<=29;day++) {
            long from=period.atDay(day).toEpochDay()*86400;
            buckets.add(Map.of("start_time",from,"end_time",from+86400,"results",List.of()));
        }
        var api=new ProjectUsage(s,costs);
        pages.add(s.json.valueToTree(Map.of("data",buckets.subList(0,28),"has_more",false)));
        assertThatThrownBy(()->api.reconcile(tenant,"LIVE","2024-02",()->"operator")).hasMessageContaining("整月");
        assertThat(s.db.queryForList("select * from model_project_usage where tenant=?",tenant)).isEmpty();
        var first=s.json.createObjectNode().put("has_more",true).put("next_page","next+/=");
        first.set("data",s.json.valueToTree(buckets.subList(0,28)));
        pages.add(first);
        pages.add(s.json.valueToTree(Map.of("data",buckets.subList(28,29),"has_more",false)));
        api.reconcile(tenant,"LIVE","2024-02",()->"operator");
        assertThat(uris.getLast()).startsWith("https://api.openai.com/v1/organization/usage/completions?")
                .contains("group_by=project_id&project_ids="+project+"&start_time=1706745600&end_time=1709251200")
                .endsWith("&page=next%2B%2F%3D").doesNotContain("fixture");
        var repeated=s.json.createObjectNode().put("has_more",true).put("next_page","loop");
        repeated.putArray("data");
        pages.add(repeated);
        pages.add(repeated);
        assertThatThrownBy(()->api.reconcile(tenant,"LIVE","2024-02",()->"operator")).hasMessageContaining("分页异常");
        assertThat(s.db.queryForList("select * from model_project_usage where tenant=?",tenant)).hasSize(1);
    }

    @Test void dailySnapshotIncludesTrialsButDoesNotSpendPendingReservations() {
        var costs=new ProjectCosts(s,folder.toString(),"demo");
        var api=new ProjectUsage(s,costs);
        var month=java.time.YearMonth.now(java.time.ZoneOffset.UTC);
        String run=Store.id();
        assertThat(reserve(run)).isNull();
        budget.authorize(tenant,task,run);
        s.db.update("""
                insert into model_trial(tenant,run_id,revision,engine,month_key,actor,cost,meter_state,input_units,output_units,elapsed_ms)
                values(?,?,1,'LIVE',?,'operator',0.01,'SETTLED',30,20,16)""",tenant,Store.id(),month.toString());
        var days=costs.usage(tenant,"REPLAY",month).days();
        var report=api.compare(tenant,"LIVE",month,new ProjectCosts.Usage(project,days));
        assertThat(report.days()).hasSize(month.lengthOfMonth());
        assertThat(report.days().stream().mapToInt(ProjectUsage.Day::pending).sum()).isEqualTo(1);
        assertThat(report.days().stream().mapToLong(ProjectUsage.Day::input).sum()).isEqualTo(30);
        assertThat(report.days().stream().flatMap(d->d.runs().stream()).map(ProjectUsage.Run::task)).containsExactlyInAnyOrder(task,null);
        var saved=api.reconcile(tenant,"REPLAY",month.toString(),()->"actor");
        assertThat(api.reconcile(tenant,"REPLAY",month.toString(),()->"actor")).isEqualTo(saved);
        assertThat(s.json.valueToTree(api.read(tenant,"REPLAY",month.toString(),null)).at("/report/days/0/provider/cached").asInt()).isEqualTo(40);
        assertThat(s.db.queryForObject("select meter_state from research_run where tenant=?",String.class,tenant)).isEqualTo("STARTED");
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
