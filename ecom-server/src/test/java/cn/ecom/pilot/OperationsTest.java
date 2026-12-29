package cn.ecom.pilot;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

@ActiveProfiles("test")
@SpringBootTest
class OperationsTest {
    @org.junit.jupiter.api.AfterEach void clearIdentity() {
        org.springframework.security.core.context.SecurityContextHolder.clearContext();
    }
    @Autowired Store s;
    @Autowired Operations ops;
    @Autowired Materials materials;
    @Autowired Tasks tasks;
    @Autowired DailyBriefs briefs;
    @Autowired SalesLedger ledger;
    @Autowired OperatingPlans plans;
    @Autowired AdExperiments ads;

    @Autowired Research research;

    @Test void saturatedModelQueuesWithoutAnAttemptAndResumesAfterRelease() {
        String tenant=company();
        product(tenant);
        var budget=new ResearchBudget(s,new ProjectCosts(s,".","demo"),"","demo");
        var dispatcher=new Tasks(s,materials,research,budget);
        var one=BigDecimal.ONE;
        budget.publish(tenant,"operator",new ResearchBudget.Change(0,"REPLAY",one,one,one,one,null));
        String next=repeat(tenant,tenant);
        for (int i=1;i<=2;i++) {
            String slot="trial"+i;
            assertThat(s.scoped(tenant,()->ModelCapacity.acquire(s,tenant,"TRIAL",slot))).isTrue();
        }
        assertThat(dispatcher.claim(tenant)).isNull();
        var waiting=s.one("select * from task where tenant=? and id=?",tenant,next);
        assertThat(waiting).containsEntry("attempts",0).containsEntry("status","QUEUED");
        assertThat(waiting.get("model_wait_since")).isNotNull();
        assertThat(s.db.queryForList("select * from research_run where tenant=? and task_id=?",tenant,next)).isEmpty();
        var trials=new ModelTrials(s,budget,org.mockito.Mockito.mock(Dispatch.class));
        var request=new ModelTrials.Input(1,UUID.randomUUID(),"REPLAY",false,null);
        assertThatThrownBy(()->trials.run(tenant,request,()->tenant)).hasMessageContaining("并发名额");
        assertThat(s.db.queryForList("select * from model_trial where tenant=?",tenant)).isEmpty();
        ModelCapacity.release(s,tenant,"TRIAL","trial1");
        s.db.update("update task set next_at=current_timestamp(6) where tenant=? and id=?",tenant,next);
        var job=dispatcher.claim(tenant);
        assertThat(job.task()).isEqualTo(next);
        assertThat(s.one("select * from task where tenant=? and id=?",tenant,next))
                .containsEntry("attempts",1).containsEntry("model_wait_since",null);
        s.scoped(tenant,()->{
            ModelCapacity.renew(s,tenant,job.run());
            budget.authorize(tenant,next,job.run());
            return budget.settle(tenant,next,job.run(),100,40);
        });
        ModelCapacity.release(s,tenant,"TRIAL","trial2");
        assertThat(s.db.queryForList("select * from model_slot where tenant=?",tenant)).isEmpty();
    }

    @Test void strategyIsFrozenBeforeClaimAndEnforcedAgainOnDelivery() {
        var t=company();
        String q=upload(t,"QUOTE","sku,name,spec,market,currency,purchase_currency,moq,valid_until,price,purchase,freight_low,freight_high,fees,after_sale,ad,target\nA,玻璃,M,US,USD,USD,1,2099-12-31,30,8,6,6,5,2,5,3");
        String e=upload(t,"EVIDENCE","sku,spec,market,source,collected_on,sample,demand,competitor,complaint\nA,M,US,样例,2026-01-01,6,分层,软包,拉链");
        var filter=new OperatingPlans.Strategy(1,"轻量","玻璃、瓷器",20,null,null,null);
        plans.strategy(t,"us",()->t,filter);
        assertThatThrownBy(()->plans.strategy(t,"us",()->t,filter)).hasMessageContaining("策略已更新");
        s.scoped(t,()->tasks.create(t,t,new Tasks.Request(UUID.randomUUID(),"选品","us",1,q,e,false,false)));
        plans.strategy(t,"us",()->t,new OperatingPlans.Strategy(2,"家居","",20,null,null,null));
        var job=tasks.claim(t);
        assertThat(job.dossier().positioning()).isEqualTo("轻量");
        assertThat(job.dossier().candidates()).isEmpty();
        assertThat(job.dossier().gaps().getFirst()).contains("排除词");
        assertThatThrownBy(()->s.scoped(t,()->{
            tasks.finish(t,job.task(),job.run(),new Tasks.Result("规则",List.of(new Tasks.Pick(2,"忽略过滤")))); return null;
        })).hasMessageContaining("所选报价行");
        s.scoped(t,()->{ tasks.finish(t,job.task(),job.run(),new Tasks.Result("规则",List.of())); return null; });
        s.scoped(t,()->tasks.create(t,t,new Tasks.Request(UUID.randomUUID(),"选品","us",1,q,e,false,false)));
        assertThat(tasks.claim(t).dossier().candidates()).hasSize(1);
    }

    @Test void experimentUsesSameDayStockAndBecomesStaleAfterCorrection() {
        var t=company(); var p=product(t);
        var day=LocalDate.now(ZoneOffset.UTC).minusDays(2);
        String inventory="business_date,sku,market,available_units,avg_daily_units,replenishment_days\n"+day+",A,US,240,20,16";
        upload(t,"OBSERVATION",inventory);
        var stage=new OperatingPlans.Stage(1,"TRIAL","提高贡献","核对库存",new BigDecimal("500"),"USD",day.plusDays(14));
        plans.stage(t,"us",p,()->t,stage);
        assertThatThrownBy(()->plans.stage(t,"us",p,()->t,stage)).hasMessageContaining("阶段已更新");
        var trial=new AdExperiments.Trial(UUID.randomUUID(),p,"9001","短视频","7 天",day,day,"USD",new BigDecimal("60"),12,
                new AdExperiments.Control(1000,12,500,2,"随机留出"),new AdExperiments.Funnel(10000,1000,100,12),null);
        var saved=ads.save(t,"us",trial,()->t);
        assertThat(ads.save(t,"us",trial,()->t)).isEqualTo(saved);
        String id=s.json.valueToTree(saved).get("id").asText();
        var r=s.json.valueToTree(ads.detail(t,"us",id,()->t)).path("result");
        assertThat(r.path("incremental").asInt()).isEqualTo(8);
        assertThat(r.path("attributedCost").decimalValue()).isEqualByComparingTo("5");
        assertThat(r.path("incrementalCost").decimalValue()).isEqualByComparingTo("7.5");
        assertThat(r.path("unitContribution").decimalValue()).isEqualByComparingTo("1.5");
        assertThat(r.path("incrementalContribution").decimalValue()).isEqualByComparingTo("12");
        assertThat(r.path("needed").asInt()).isEqualTo(10);
        assertThat(r.path("shortage").asInt()).isEqualTo(80);
        assertThat(r.path("advice").asText()).contains("暂缓");
        assertThat(s.scoped(t,()->AdExperiments.evidence(s,"us",id))).containsEntry("sellerSku","A");
        upload(t,"OBSERVATION",inventory.replace("240","440"));
        assertThat(s.scoped(t,()->AdExperiments.evidence(s,"us",id))).isNull();
        var other=company();
        assertThatThrownBy(()->ads.detail(other,"us",id,()->other)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }

    @Test void noLiftNeverInheritsAttributionAndIncompleteFunnelRatesStayUnknown() {
        var day=LocalDate.of(2026,1,1);
        var quote=Map.of("valid_until","2099-12-31","currency","USD","purchase_currency","USD");
        for (var control:Arrays.asList(null,new AdExperiments.Control(1000,4,1000,4,"同期"),new AdExperiments.Control(1000,3,1000,4,"同期"))) {
            var a=new AdExperiments.Trial(UUID.randomUUID(),"p","1","合成","7 天",day,day,"USD",BigDecimal.TEN,10,
                    control,new AdExperiments.Funnel(1000,0,0,0),null);
            var result=AdExperiments.calculate(a,quote,Map.of(),Map.of(),day);
            assertThat(result).doesNotContainKeys("incrementalCost","incrementalContribution","unitContribution");
            assertThat(result.get("rates")).isEqualTo(Arrays.asList(new BigDecimal("0.00"),null,null));
            assertThat(result.get("advice")).isEqualTo("暂缓扩大预算");
        }
    }

    @Test void conversionAndRefundActionsRequireComparableEvidenceAndKeepBothSourceLines() {
        String t=company();
        LocalDate day=LocalDate.of(2026,1,2);
        String traffic="market,business_date,currency,revision_at,sessions,converting_sessions\n";
        upload(t,"PERFORMANCE",traffic+"US,2026-01-01,USD,2026-01-03T00:00:00Z,100,12\nUS,2026-01-02,USD,2026-01-03T00:00:00Z,200,16");
        upload(t,"SALES",HEADER.strip()+",refunded\nX,A,US,USD,2026-01-01,2026-01-03T00:00:00Z,30,8,6,5,5,2,1,0\nY,A,US,USD,2026-01-02,2026-01-03T00:00:00Z,30,8,6,5,5,2,1,1");
        s.scoped(t,()->{
            briefs.generate("us",day,t);
            var r=s.json.valueToTree(briefs.read("us",day)).at("/0/payload/actions");
            assertThat(r.size()).isEqualTo(2);
            assertThat(r.at("/0/kind").asText()).isEqualTo("CONVERSION");
            assertThat(r.at("/0/sources").size()).isEqualTo(2);
            assertThat(r.at("/1/kind").asText()).isEqualTo("REFUND");
            return null;
        });
        upload(t,"PERFORMANCE",traffic+"US,2026-01-02,USD,2026-01-04T00:00:00Z,0,0");
        s.scoped(t,()->{
            briefs.generate("us",day,t);
            assertThat(s.json.valueToTree(briefs.read("us",day)).at("/0/payload/actions").size()).isOne();
            return null;
        });
    }

    @Test void onlyFullyReportedShopExpensesAffectProfitWithoutDoubleCounting() {
        String t=company();
        var day=LocalDate.of(2026,1,1);
        upload(t,"SALES",HEADER+"X,A,US,USD,2026-01-01,2026-01-02T00:00:00Z,30,8,6,5,5,2,1");
        String header="market,business_date,currency,revision_at,unallocated_ads,fixed_expenses\n";
        s.scoped(t,()->{ briefs.generate("us",day,t); return null; });
        upload(t,"PERFORMANCE",header+"US,2026-01-01,USD,2026-01-02T00:00:00Z,1,2");
        s.scoped(t,()->{
            var r=ledger.metrics("us","",Instant.now(),day,day).getFirst();
            assertThat((BigDecimal)r.get("ads")).isEqualByComparingTo("6");
            assertThat((BigDecimal)r.get("profit")).isEqualByComparingTo("3");
            assertThat((BigDecimal)r.get("operatingProfit")).isEqualByComparingTo("1");
            assertThat(ledger.metrics("us","",Instant.now(),day,day.plusDays(1)).getFirst()).doesNotContainKey("operatingProfit");
            var sku=ledger.metrics("us","A",Instant.now(),day,day).getFirst();
            assertThat((BigDecimal)sku.get("profit")).isEqualByComparingTo("4");
            briefs.generate("us",day,t);
            assertThat(briefs.read("us",day)).hasSize(2);
            return null;
        });
        assertThatThrownBy(()->upload(t,"PERFORMANCE",header+"US,2026-01-02,USD,2026-01-03T00:00:00Z,1,")).hasMessageContaining("填齐");
    }

    String company() {
        String tenant=Store.id();
        s.db.update("insert into workspace(id,name) values(?,?)",tenant,tenant);
        TestIdentity.authenticate(TestIdentity.create(s,tenant,tenant,"ADMIN"));
        s.db.update("insert into membership(tenant,login,role) values (?,?,'ADMIN')",tenant,tenant);
        s.db.update("insert into shop(tenant,id,name,market,source_key) values (?,'us','店铺','US','')",tenant);
        return tenant;
    }
    String upload(String tenant,String kind,String csv) {
        var file=new MockMultipartFile("file","sample.csv","text/csv",csv.getBytes(StandardCharsets.UTF_8));
        return (String)s.scoped(tenant,()->materials.upload(tenant,"us",kind,file)).get("id");
    }
    private String product(String tenant) {
        String q=upload(tenant,"QUOTE","sku,name,spec,market,currency,purchase_currency,moq,valid_until,price,purchase,freight_low,freight_high,fees,after_sale,ad,target\nA,袋,M,US,USD,USD,1,2099-12-31,30,8,6,6,5,2,5,3");
        String e=upload(tenant,"EVIDENCE","sku,spec,market,source,collected_on,sample,demand,competitor,complaint\nA,M,US,样例,2026-01-01,6,分层,软包,拉链");
        s.scoped(tenant,()->tasks.create(tenant,tenant,new Tasks.Request(UUID.randomUUID(),"选品","us",1,q,e,false,false)));
        var job=tasks.claim(tenant);
        s.scoped(tenant,()->{ tasks.finish(tenant,job.task(),job.run(),new Tasks.Result("规则",List.of(new Tasks.Pick(2,"确定规格")))); return null; });
        return (String)s.scoped(tenant,()->ops.products(tenant)).getFirst().get("id");
    }
    private String restrictedOperator(String tenant) {
        String name=Store.id();
        var identity=TestIdentity.create(s,tenant,name,"OPERATOR");
        TestIdentity.authenticate(identity);
        s.db.update("insert into membership(tenant,login,role) values (?,?,'OPERATOR')",tenant,name);
        s.db.update("insert into member_shop values(?,?,'us')",tenant,name);
        narrow(tenant,"product");
        return name;
    }
    private void narrow(String tenant,String resource) {
        assertThat(s.db.update("""
            update system_role_doc_permission set data_scope=5 where resource_code=? and role_id in
            (select id from system_role where tenant_id=? and code='operator')
            """,resource,new TenantService(s).idFor(tenant))).isOne();
    }
    private String repeat(String tenant,String actor) {
        var original=s.one("select quote_id,evidence_id from task where tenant=? and owner_login=?",tenant,tenant);
        var req=new Tasks.Request(UUID.randomUUID(),"复选","us",1,(String)original.get("quote_id"),
                (String)original.get("evidence_id"),false,false);
        return (String)s.scoped(tenant,()->tasks.create(tenant,actor,req)).get("id");
    }
    @Test void ownScopeCannotTakeOverExistingProductsOrReadRelatedExperiments() {
        String t=company(),p=product(t),actor=restrictedOperator(t),experiment=Store.id();
        var original=s.one("select task_id from product where tenant=? and id=?",t,p).get("task_id");
        s.db.update("""
            insert into ad_experiment (tenant,shop_id,id,product_id,campaign_id,request_key,source_task,stage_revision,actor,inputs,result)
            values (?,'us',?,?,'9001',?,?,1,?,'{}','{}')
            """,t,experiment,p,Store.id(),original,t);
        String task=repeat(t,actor);
        var job=tasks.claim(t);
        s.scoped(t,()->{
            tasks.finish(t,job.task(),job.run(),new Tasks.Result("规则",List.of(new Tasks.Pick(2,"确定规格"))));
            assertThat(ops.products(actor)).isEmpty();
            var report=s.json.valueToTree(tasks.snapshot(task)).at("/report/items/0");
            assertThat(report.at("/candidate/sku").asText()).isEqualTo("A");
            assertThat(report.has("productId")).isFalse();
            return null;
        });
        assertThat(s.one("select task_id from product where tenant=? and id=?",t,p).get("task_id")).isEqualTo(original);
        assertThatThrownBy(()->ads.detail(t,"us",experiment,()->actor))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class).hasMessageContaining("404");
    }
    @Test void narrowingMaterialScopeStopsPendingTasksUntilInputsAreVisible() {
        String t=company();
        product(t);
        String actor=restrictedOperator(t),task=repeat(t,actor);
        narrow(t,"material");
        assertThat(tasks.claim(t)).isNull();
        var held=s.scoped(t,()->tasks.action(t,task,"resume",actor,null));
        assertThat(held).containsEntry("status","PAUSED");
        assertThat(held.get("message").toString()).contains("资料");
        s.db.update("update material set created_by=? where tenant=?",actor,t);
        assertThat(s.scoped(t,()->tasks.action(t,task,"resume",actor,null))).containsEntry("status","QUEUED");
        assertThat(tasks.claim(t).task()).isEqualTo(task);
    }
    static final String HEADER="order_id,sku,market,currency,order_date,revision_at,net_sales,product_cost,logistics,fees,ads,after_sale,quantity\n";

    @Test void snapshotsKeepOriginalPredictionAndKnownOrdersAcrossLateRefundsAndTenants() {
        String tenant=company(), other=company();
        String product=product(tenant);
        var end=LocalDate.now(ZoneId.of("America/Los_Angeles")).minusDays(1);
        String first="O1,A,US,USD,"+end+","+end+"T08:00:00Z,60,16,12,10,10,4,2";
        upload(tenant,"SALES",HEADER+first);
        Instant before=Instant.now();
        s.scoped(tenant,()->{
            ops.review(tenant,product,tenant,new Operations.Review(end,"核对样例",end.minusDays(13),new BigDecimal("10"),new BigDecimal("3")));
            return null;
        });
        ops.due(tenant);
        var saved=s.scoped(tenant,()->s.one("select result from review where tenant=? and product_id=?",tenant,product).get("result").toString());
        var snapshot=s.json.valueToTree(s.decode(saved,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}));
        assertThat(snapshot.at("/actual/0/perUnitProfit").decimalValue()).isEqualByComparingTo("4");
        assertThat(snapshot.at("/tracking/remaining").decimalValue()).isEqualByComparingTo("0");
        assertThat(snapshot.at("/prediction/candidate/forecast/profitLow").decimalValue()).isEqualByComparingTo("4");
        assertThat(snapshot.at("/tracking/alerts/0").asText()).contains("已达预算");
        String refund=first.replace("08:00","09:00").replace(",60,16",",52,16");
        upload(tenant,"SALES",HEADER+refund);
        ops.due(tenant);
        s.scoped(tenant,()->{
            assertThat(s.one("select result from review where tenant=? and product_id=?",tenant,product).get("result")).isEqualTo(saved);
            assertThat((BigDecimal)ledger.metrics("us","A",before,end,end).getFirst().get("profit")).isEqualByComparingTo("8");
            assertThat((BigDecimal)ledger.metrics("us","A",Instant.now(),end,end).getFirst().get("profit")).isEqualByComparingTo("0");
            return null;
        });
        s.scoped(other,()->{
            assertThat(ops.products(other)).isEmpty();
            assertThat(ledger.metrics("us","A",Instant.now(),end,end)).isEmpty();
            assertThatThrownBy(()->ops.draft(other,product,new Operations.Draft("x","y",""))).hasMessageContaining("资源不存在");
            return null;
        });
    }
    @Test void listingPreviewUsesTheSelectedQuoteAndSavedPlanAndProtectsManualChanges() {
        String tenant=company(), id=product(tenant);
        s.scoped(tenant,()->{
            String task=(String)ops.products(tenant).getFirst().get("task_id");
            var request=new Listing.Request(task,"en","Camera Strap","Medium",0,null);
            var initial=s.json.valueToTree(ops.listing(tenant,id,request,false));
            assertThat(initial.at("/pack/title").asText()).isEqualTo("Camera Strap – Medium");
            assertThat(initial.at("/pack/description").asText()).doesNotContain("竞品","拉链");
            assertThat(initial.at("/pack/checks").toString()).contains("材质","实测尺寸");
            assertThat(initial.at("/pack/line").asInt()).isEqualTo(2);
            assertThat(ops.products(tenant).getFirst().get("draft")).isNull();
            var date=LocalDate.now().plusDays(1);
            ops.price(tenant,id,new Operations.Price(task,new BigDecimal("34"),BigDecimal.ONE,BigDecimal.TEN,16,new BigDecimal("77"),null),true);
            ops.review(tenant,id,tenant,new Operations.Review(date.plusDays(6),"核对日销量",date,new BigDecimal("100"),new BigDecimal("2.5")));
            var stale=new Listing.Request(task,"en","Camera Strap","Medium",0,initial.path("previewKey").asText());
            assertThatThrownBy(()->ops.listing(tenant,id,stale,true)).hasMessageContaining("依据已变化");
            var fresh=s.json.valueToTree(ops.listing(tenant,id,request,false));
            assertThat(fresh.at("/pack/launch/stock").asInt()).isEqualTo(16);
            assertThat(fresh.at("/pack/launch/price").decimalValue()).isEqualByComparingTo("34");
            assertThat(fresh.at("/pack/launch/adBudget").decimalValue()).isEqualByComparingTo("100");
            assertThat(fresh.at("/pack/launch/period").asText()).contains(date.toString());
            var adopt=new Listing.Request(task,"en","Camera Strap","Medium",0,fresh.path("previewKey").asText());
            ops.listing(tenant,id,adopt,true);
            ops.draft(tenant,id,new Operations.Draft("Final title","Final description","已复核",1));
            assertThatThrownBy(()->ops.listing(tenant,id,adopt,true)).hasMessageContaining("草案已被修改");
            var saved=s.json.valueToTree(ops.products(tenant).getFirst());
            assertThat(saved.at("/draft/adoptedBy").asText()).isEqualTo(tenant);
            assertThat(saved.at("/draft/pack/confirmedFields").toString()).contains("本地品名","本地规格");
            assertThat(saved.at("/draft/title").asText()).isEqualTo("Final title");
            assertThat(saved.at("/draft/pack/title").asText()).isEqualTo("Camera Strap – Medium");
            var noTranslation=s.json.valueToTree(ops.listing(tenant,id,new Listing.Request(task,"en",null,null,2,null),false));
            assertThat(noTranslation.at("/pack/title").asText()).isEqualTo("A – M");
            assertThat(noTranslation.at("/pack/checks").toString()).contains("目标语言品名");
            assertThat(saved.at("/draft/manualChanges").asInt(-1)).isOne();
            ops.draft(tenant,id,new Operations.Draft("Final title","Final description","已复核",2));
            assertThat(s.json.valueToTree(ops.products(tenant).getFirst()).at("/draft/manualChanges").asInt(-1)).isOne();
            ops.draft(tenant,id,new Operations.Draft("Final title","改写描述","已复核",3));
            var revised=s.json.valueToTree(ops.products(tenant).getFirst());
            assertThat(revised.at("/draft/manualChanges").asInt(-1)).isEqualTo(2);
            assertThat(revised.at("/draft/trackedFrom").asInt(-1)).isOne();
            return null;
        });
    }
    @Test void legacyCandidateCanBeReadAndRepricedFromTheImmutableQuote() {
        String tenant=company(), id=product(tenant);
        s.scoped(tenant,()->{
            var p=ops.products(tenant).getFirst();
            var basis=(com.fasterxml.jackson.databind.node.ObjectNode)s.json.valueToTree(p.get("candidate"));
            ((com.fasterxml.jackson.databind.node.ObjectNode)basis.path("candidate")).remove("investment");
            s.db.update("update product set candidate=? where tenant=? and id=?",basis.toString(),tenant,id);
            var report=(com.fasterxml.jackson.databind.node.ObjectNode)s.json.valueToTree(tasks.snapshot((String)p.get("task_id")).get("report"));
            ((com.fasterxml.jackson.databind.node.ObjectNode)report.at("/items/0/candidate")).remove("investment");
            s.db.update("update task set report=? where tenant=? and id=?",report.toString(),tenant,p.get("task_id"));
            var old=s.json.valueToTree(tasks.snapshot((String)p.get("task_id")));
            assertThat(old.at("/report/items/0/candidate/investment/totalLow").decimalValue()).isEqualByComparingTo("19");
            assertThat(s.json.valueToTree(ops.products(tenant).getFirst()).at("/candidate/candidate/investment/totalLow").decimalValue()).isEqualByComparingTo("19");
            var repriced=s.json.valueToTree(ops.price(tenant,id,new Operations.Price((String)p.get("task_id"),new BigDecimal("30"),BigDecimal.ZERO,
                    new BigDecimal("3"),10,new BigDecimal("0"),new BigDecimal("150")),false));
            assertThat(repriced.at("/investment/totalHigh").decimalValue()).isEqualByComparingTo("140");
            assertThat(repriced.at("/investment/status").asText()).isEqualTo("预算内");
            assertThat(s.one("select report from task where tenant=? and id=?",tenant,p.get("task_id")).get("report").toString()).doesNotContain("investment");
            return null;
        });
    }

    @Test void dailyBriefRanksOnlySupportedActionsAndVersionsLateInputsAndDecisions() {
        String tenant=company(), other=company();
        var day=LocalDate.of(2025,8,11); var prev=day.minusDays(1);
        String obs="business_date,sku,market,available_units,avg_daily_units,replenishment_days,feedback_sample,issue_count,issue_reason\n";
        upload(tenant,"OBSERVATION",obs+day+",A,US,240,20,16,25,4,尺寸不符\n"+day+",B,US,90,4,8,40,2,包装");
        String csv=HEADER.strip()+",line_id,refunded\n";
        String current="Y,A,US,USD,"+day+","+day+"T10:00:00Z,70,20,10,5,20,0,1,L1,0";
        upload(tenant,"SALES",csv+"P,A,US,USD,"+prev+","+prev+"T10:00:00Z,80,20,10,5,0,0,1,L1,0\n"+current);
        s.scoped(tenant,()->{
            briefs.generate("us",day,tenant); briefs.generate("us",day,tenant);
            var versions=briefs.read("us",day); assertThat(versions).hasSize(1);
            String brief=(String)versions.getFirst().get("id");
            var facts=s.json.valueToTree(versions.getFirst().get("payload"));
            assertThat(facts.path("actions").size()).isEqualTo(3);
            assertThat(facts.at("/actions/0/finding").asText()).contains("12.0 天","80 件");
            assertThat(facts.at("/actions/1/kind").asText()).isEqualTo("PROFIT");
            assertThat(facts.at("/actions/2/kind").asText()).isEqualTo("FEEDBACK");
            assertThat(facts.at("/actions/0/sources/0/line").asInt()).isEqualTo(2);
            assertThat(facts.at("/changes/USD/profit").decimalValue()).isEqualByComparingTo("-30");
            var invalid=new DailyBriefs.Decision(0,"DEFERRED","核对在途",tenant,day.plusDays(2),"库存覆盖"," ");
            assertThatThrownBy(()->briefs.decide("us",brief,0,tenant,invalid)).hasMessageContaining("暂缓原因");
            var decision=new DailyBriefs.Decision(0,"DEFERRED","核对在途",tenant,day.plusDays(2),"库存覆盖","等待供应商交期");
            briefs.decide("us",brief,0,tenant,decision);
            assertThatThrownBy(()->briefs.decide("us",brief,0,tenant,decision)).hasMessageContaining("行动已被修改");
            return null;
        });
        // Same order has two lines, only one refunded. Count the order once.
        upload(tenant,"SALES",csv+current.replace("10:00:00","11:00:00").replace("1,L1,0","1,L1,1")+"\n"+
                current.replace("70,20,10,5,20,0","0,0,0,0,0,0").replace("L1,0","L2,0"));
        s.scoped(tenant,()->{
            briefs.generate("us",day,tenant);
            var all=briefs.read("us",day); assertThat(all).hasSize(2);
            var now=s.json.valueToTree(all.getFirst()); var before=s.json.valueToTree(all.getLast());
            assertThat(now.at("/payload/current/0/orders").asInt()).isOne();
            assertThat(now.at("/payload/current/0/refundRate").decimalValue()).isEqualByComparingTo("100");
            assertThat(before.at("/payload/current/0/refundRate").decimalValue()).isEqualByComparingTo("0");
            assertThat(now.at("/history/0/decision/reason").asText()).isEqualTo("等待供应商交期");
            assertThatThrownBy(()->briefs.decide("us",before.path("id").asText(),0,tenant,null)).hasMessageContaining("新版本");
            return null;
        });
        s.scoped(other,()->{
            assertThat(briefs.read("us",day)).isEmpty(); briefs.generate("us",day,other);
            assertThat(s.json.valueToTree(briefs.read("us",day)).at("/0/payload/actions").size()).isZero();
            return null;
        });
        upload(tenant,"SALES",HEADER+"OLD,A,US,USD,"+day+","+day+"T12:00:00Z,0,0,0,0,0,0,1");
        s.scoped(tenant,()->{
            briefs.generate("us",day,tenant);
            assertThat(s.json.valueToTree(briefs.read("us",day)).at("/0/payload/current/0/refundRate").isMissingNode()).isTrue();
            return null;
        });
    }
    @Test void differentSpecsOfOneSkuDoNotReuseUnassignedOrderLines() {
        String tenant=company(), product=product(tenant);
        var end=LocalDate.now(ZoneId.of("America/Los_Angeles")).minusDays(1);
        s.scoped(tenant,()->{
            s.db.update("""
                insert into product(tenant,id,shop_id,sku,spec,task_id,candidate)
                select tenant,?,shop_id,sku,'L',task_id,candidate from product where tenant=? and id=?
                """,Store.id(),tenant,product);
            ops.review(tenant,product,tenant,new Operations.Review(end,"只归属于 M 规格",end.minusDays(13),new BigDecimal("100"),new BigDecimal("3")));
            return null;
        });
        String row=",A,US,USD,"+end+","+end+"T08:00:00Z,30,8,6,5,5,2,1";
        upload(tenant,"SALES",HEADER.strip()+",spec\nO1"+row+",M\nO2"+row+",L\nO3"+row+",");
        ops.due(tenant);
        s.scoped(tenant,()->{
            var result=s.json.valueToTree(s.decode(s.one("select result from review where tenant=? and product_id=?",tenant,product).get("result"),
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}));
            assertThat(result.at("/actual/0/orders").asInt()).isEqualTo(1);
            assertThat(ledger.metrics("us","",Instant.now(),end,end).getFirst().get("orders")).isEqualTo(3L);
            return null;
        });
    }
    @Test void conflictingOrderRevisionRollsBackItsEntireBatch() {
        String tenant=company();
        String line="O1,A,US,USD,2025-01-01,2025-01-05T00:00:00Z,30,8,6,5,5,2,1";
        var first=upload(tenant,"SALES",HEADER+line);
        assertThat(upload(tenant,"SALES",HEADER+line)).isEqualTo(first);
        assertThatThrownBy(()->upload(tenant,"SALES",HEADER+line.replace("O1","O2")+"\n"+line.replace(",30,8",",12,8")))
                .hasMessageContaining("同一修订时间");
        assertThat(s.db.queryForObject("select count(*) from material where tenant=?",Integer.class,tenant)).isEqualTo(1);
        assertThat(s.db.queryForObject("select count(*) from order_revision where tenant=?",Integer.class,tenant)).isEqualTo(1);
    }
}
