package cn.ecom.pilot;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest
@ActiveProfiles("test")
class PlatformSyncTest {
    @Autowired Store s;
    @Autowired FinanceJobs jobs;
    @Autowired AnalyticsSchedules schedules;

    @Test void expiredReportLeaseWaitsForCompleteDataAndDiscardsResponseAfterRevocation() {
        var bound=new ShopAnalytics.Bound(demo.remoteId(),"US","UTC","DEMO",tenant);
        s.db.update("""
            insert into shop_analytics_schedule(tenant,connection_id,kind,actor,binding,generation,state,target_day,next_at,message)
            values(?,?,'PRODUCTS',?,?,'expired','RUNNING',?,current_timestamp(6),'')""",
            tenant,conn,tenant,s.encode(bound),day);
        var data=s.json.createObjectNode().put("latest_available_date",day.minusDays(1).toString()).put("total_count",0);
        data.putArray("products");
        var reply=new TikTokShop.Reply(data,"trace");
        when(client.call(eq(demo),anyString(),anyMap(),isNull())).thenReturn(reply);
        schedules.tick();
        var waiting=s.one("select * from shop_analytics_schedule where tenant=?",tenant);
        assertThat(waiting).containsEntry("state","WAITING").containsEntry("target_day",java.sql.Date.valueOf(day))
                .doesNotContainEntry("generation","expired");
        assertThat(waiting.get("message").toString()).contains("一小时");
        s.db.update("update shop_analytics_schedule set next_at=current_timestamp(6) where tenant=?",tenant);
        data.put("latest_available_date",day.toString());
        when(client.call(eq(demo),anyString(),anyMap(),isNull())).thenAnswer(invocation->{
            s.scoped(tenant,()->{sync.disable("us",conn,tenant);return null;});
            return reply;
        });
        schedules.tick();
        assertThat(s.one("select * from shop_analytics_schedule where tenant=?",tenant))
                .containsEntry("state","STOPPED").containsEntry("next_at",null);
        assertThat(s.db.queryForList("select id from shop_analytics where tenant=?",tenant)).isEmpty();
    }
    @Test void financeRecoversOnlyPendingSegmentsAndDropsRevokedResults() throws Exception {
        String id=Store.id();
        s.db.update("""
            insert into finance_job(tenant,id,connection_id,actor,shop_id,slot_key,kind,state,lease_id,next_at,begins,cursor_day,ends)
            values(?,?,?,?,'us','HISTORY','HISTORY','RUNNING','old',current_timestamp(6),?,?,?)""",
            tenant,id,conn,tenant,day.minusDays(34),day.minusDays(34),day);
        var reply=new TikTokShop.Reply(s.json.readTree("{\"statements\":[],\"payments\":[]}"),"trace");
        when(client.call(eq(demo),anyString(),anyMap(),isNull())).thenReturn(reply);
        jobs.process(tenant,id);
        assertThat(s.one("select * from finance_job where tenant=?",tenant)).containsEntry("finished",1)
                .containsEntry("cursor_day",java.sql.Date.valueOf(day.minusDays(3)));
        when(client.call(eq(demo),anyString(),anyMap(),isNull())).thenAnswer(invocation->{
            s.scoped(tenant,()->{sync.disable("us",conn,tenant);return null;});
            return reply;
        });
        jobs.process(tenant,id);
        assertThat(s.one("select * from finance_job where tenant=?",tenant)).containsEntry("state","STOPPED");
        assertThat(s.db.queryForList("select * from finance_cycle where tenant=?",tenant)).hasSize(1);
    }
    @Autowired PlatformSync sync;
    @Autowired PlatformReconciliation recon;
    @Autowired Materials materials;
    @Autowired PlatformAutoCheck automatic;
    @Autowired SellerSettlements finance;
    @Autowired SettlementWatches watches;
    @Autowired DailyBriefs briefs;
    @Autowired PeriodReviews reviews;

    @Test void monthlyStockUsesTheWholeLastInDaySnapshotOrShowsUnknown() {
        var end=LocalDate.now(ZoneOffset.UTC).withDayOfMonth(1).minusDays(1);
        var midnight=end.atStartOfDay(ZoneOffset.UTC).toInstant();
        orderPage(null,null,List.of());
        stockPage(List.of(stock("A","W1",2),stock("A","W2",3)));
        var first=enqueue("complete"); finish(first);
        var second=enqueue("split"); finish(second);
        s.db.update("update platform_sync set finished_at=? where tenant=?",java.sql.Timestamp.from(midnight.plusSeconds(120)),tenant);
        s.db.update("update platform_stock set observed_at=? where tenant=?",java.sql.Timestamp.from(midnight),tenant);
        s.db.update("update platform_stock set observed_at=? where tenant=? and run_id=? and warehouse_id='W1'",
                java.sql.Timestamp.from(midnight.minusSeconds(1)),tenant,second);
        var data=s.json.valueToTree(s.scoped(tenant,()->reviews.read("us",tenant,"MONTH",end,null,true))).at("/report/stock/batches");
        assertThat(data.size()).isOne();
        assertThat(data.get(0).get("id").asText()).isEqualTo(first);
        assertThat(data.get(0).get("balances").size()).isEqualTo(2);
        s.db.update("update platform_stock set observed_at=? where tenant=? and run_id=? and warehouse_id='W2'",
                java.sql.Timestamp.from(midnight.plusSeconds(86400)),tenant,first);
        var unknown=s.json.valueToTree(s.scoped(tenant,()->reviews.read("us",tenant,"MONTH",end,null,true))).at("/report/stock/batches");
        assertThat(unknown.isArray()).isTrue();
        assertThat(unknown.size()).isZero();
    }

    @Test void autoCheckStopsFollowingAnOwnersReportWhenRoleIsRevoked() {
        orderPage(null,null,List.of()); stockPage(List.of());
        finish(enqueue("awaiting-review"));
        s.db.update("update platform_connection set follow_report=? where tenant=? and id=?",Store.id(),tenant,conn);
        s.db.update("delete from system_user_role where tenant_id=(select id from system_tenant where workspace_id=?)",tenant);
        automatic.tick();
        var after=s.one("select follow_report,checked_run,check_error from platform_connection where tenant=? and id=?",tenant,conn);
        assertThat(after).containsEntry("follow_report",null).containsEntry("checked_run",null);
        assertThat((String)after.get("check_error")).contains("权限已变化");
    }

    @Test void patrolExpiresSameBatchOnceAndDoesNotTrustFutureObservations() {
        LocalDate yesterday=LocalDate.now(ZoneOffset.UTC).minusDays(1);
        book("OBSERVATION","business_date,sku,market,stock_mode,platform_shop_id,sku_id,warehouse_id,avg_daily_units,replenishment_days\n"
                +yesterday+",S-A,US,DEMO,seller-1,A,W1,20,16");
        orderPage(null,null,List.of());
        stockPage(List.of(stock("A","W1",240)));
        finish(enqueue("fresh"));
        java.util.function.Supplier<com.fasterxml.jackson.databind.JsonNode> read=()->s.scoped(tenant,()->{
            briefs.generate("us",yesterday,tenant);
            return s.json.valueToTree(briefs.read("us",yesterday));
        });
        assertThat(read.get().at("/0/payload/actions/0/finding").asText()).contains("80 件");
        s.db.update("update platform_stock set observed_at=timestampadd(second,-86500,current_timestamp) where tenant=?",tenant);
        assertThat(read.get().at("/0/payload/actions/0/finding").asText()).contains("已过期");
        assertThat(read.get().size()).isEqualTo(2);
        s.db.update("update platform_stock set observed_at=current_timestamp where tenant=?",tenant);
        assertThat(read.get().size()).isEqualTo(3);
        s.db.update("update platform_stock set observed_at=timestampadd(second,120,current_timestamp) where tenant=?",tenant);
        assertThat(read.get().at("/0/payload/actions/0/finding").asText()).contains("已过期");
    }
    @Test void warehouseLockCanBeApprovedByADifferentAuthorizedMember() {
        String manager=Store.id(),p=Store.id(),task=Store.id();
        TestIdentity.create(s,tenant,manager,"ADMIN");
        s.db.update("insert into membership(tenant,login,role) values(?,?,'ADMIN')",tenant,manager);
        s.db.update("""
            insert into task(tenant,id,owner_login,request_id,goal,shop_id,market,wanted,use_page,manual_review,status,message,reserved)
            values(?,?,?,?,'test','us','US',1,false,false,'DELIVERED','',0)""",tenant,task,tenant,Store.id());
        s.db.update("insert into product(tenant,id,shop_id,sku,spec,task_id,candidate) values(?,?,'us','S-A','M',?,'{}')",tenant,p,task);
        orderPage(null,null,List.of());
        stockPage(List.of(stock("A","W1",240)));
        finish(enqueue("for-lock"));
        var warehouse=mock(WarehouseLocks.class);
        when(warehouse.profile(tenant,"us","DEMO")).thenReturn(new ErpOrders.Profile("warehouse","mock","token","bound"));
        when(warehouse.reconcile(any(),eq(false))).thenReturn(new WarehouseLocks.Receipt("LOCKED","trace"));
        var inventory=new ListingInventory(s,warehouse);
        inventory.save(tenant,p,()->tenant,new ListingInventory.Link(0,"GROUP",conn,"A",Map.of("W1","POOL")));
        inventory.allocate(tenant,p,()->tenant,new ListingInventory.Allocation(1,"POOL",10L));
        String id=s.json.valueToTree(inventory.requestLock(tenant,p,()->tenant,new ListingInventory.Allocation(2,"POOL",10L))).get("id").asText();
        inventory.decideLock(tenant,p,id,"approve",()->manager);
        assertThat(s.one("select * from warehouse_lock where tenant=? and id=?",tenant,id))
                .containsEntry("requester",tenant).containsEntry("approver",manager).containsEntry("state","LOCKED");
    }
    @Test void aPatrolReadsOnlyTheChosenWarehouseAndRefreshesWhenFactsChange() {
        LocalDate yesterday=LocalDate.now(ZoneOffset.UTC).minusDays(1);
        var contents="business_date,sku,market,stock_mode,platform_shop_id,sku_id,warehouse_id,avg_daily_units,replenishment_days,rush_units,rush_days,rush_fee,unit_contribution,rush_currency\n"
                +yesterday+",S-A,US,DEMO,seller-1,A,W1,20,16,80,10,180,4,USD";
        book("OBSERVATION",contents);
        java.util.function.Supplier<com.fasterxml.jackson.databind.JsonNode> read=()->s.scoped(tenant,()->{
            briefs.generate("us",yesterday,tenant);
            return s.json.valueToTree(briefs.read("us",yesterday));
        });
        assertThat(read.get().at("/0/payload/actions/0/finding").asText()).contains("未找到");
        orderPage(null,null,List.of());
        stockPage(List.of(stock("A","W1",240),stock("A","W2",600)));
        finish(enqueue("snapshot1"));
        var one=read.get();
        assertThat(one.at("/0/payload/actions/0/finding").asText()).contains("80 件","140 USD","W1");
        assertThat(one.at("/0/payload/stockRefs/S-A").asText()).contains("REQ-S");
        finish(enqueue("snapshot2"));
        assertThat(read.get().size()).isEqualTo(2);
        stockPage(List.of(stock("A","W1",400)));
        var third=enqueue("snapshot3");
        sync.advance(tenant,third);
        assertThat(read.get().size()).isEqualTo(2);
        sync.advance(tenant,third);
        var enough=read.get();
        assertThat(enough.size()).isEqualTo(3);
        assertThat(enough.at("/0/payload/actions").size()).isZero();
        assertThat(enough.at("/1/payload/actions/0/finding").asText()).contains("80 件");
        stockPage(List.of(stock("A","W2",400)));
        finish(enqueue("snapshot4"));
        assertThat(read.get().at("/0/payload/actions/0/finding").asText()).contains("缺少匹配");
        assertThatThrownBy(()->book("OBSERVATION",contents.replace("avg_daily","available_units,avg_daily").replace("W1,20","W1,60,20")))
                .hasMessageContaining("留空手工可售量");
    }

    @Test void arrivalsCannotOffsetEarlierLostSales() {
        var data=new HashMap<>(Map.of("avg_daily_units","10","replenishment_days","10","available_units","20",
                "inbound_units","80","inbound_days","5","rush_units","50","rush_days","4","unit_contribution","2","rush_fee","30"));
        var plan=StockPlanning.estimate(data);
        assertThat(plan.gap()).isEqualByComparingTo("30");
        assertThat(plan.recovered()).isEqualByComparingTo("10");
        assertThat(plan.benefit()).isEqualByComparingTo("-10");
        data.put("rush_days","11");
        assertThat(StockPlanning.estimate(data).recovered()).isZero();
    }

    private String startSettlement(String run,String key,String book) {
        return s.scoped(tenant,()->finance.start(sync.connection("us",conn),run,tenant,key,day,book));
    }
    private com.fasterxml.jackson.databind.JsonNode detail(String run,String batch) {
        return s.json.valueToTree(s.scoped(tenant,()->finance.detail(run,batch,0,25)));
    }
    private TikTokShop.Settlement net(String currency,String value) {
        return new TikTokShop.Settlement("R",currency,new BigDecimal("11"),BigDecimal.ONE,BigDecimal.TEN,
                value==null?null:new BigDecimal(value),List.of("s1","s2"));
    }

    @Test void sellerNetIsIndependentOfBuyerPaymentAndIncompleteBatchesCannotLeak() {
        var run=enqueue("today");
        orderPage(null,null,List.of(order("1",10,"32"),order("2",11,"25"),order("3",12,"0"),order("4",13,"3")));
        stockPage(List.of());
        finish(run);
        var sheet="platform_shop_id,market,business_date,order_id,currency,settlement_amount,goods_cost,external_logistics,external_ads,external_after_sale\n";
        var row="seller-1,US,"+day+",";
        var book=book("SETTLEMENT_BOOK",sheet+row+"1,USD,19,8,2,5,1\n"+row+"2,EUR,12,1,2,3,4\n"+row+"5,USD,-2,,,,");
        var key=UUID.randomUUID().toString();
        var batch=startSettlement(run,key,book);
        assertThat(startSettlement(run,key,book)).isEqualTo(batch);
        assertThatThrownBy(()->startSettlement(run,key,null)).hasMessageContaining("同一请求号");
        assertThatThrownBy(()->startSettlement(run,Store.id(),book)).hasMessageContaining("已有结算");
        when(client.settlement(demo,"cipher","1")).thenThrow(new TikTokShop.Failure("限流",true,3)).thenReturn(net("USD","22"));
        when(client.settlement(demo,"cipher","2")).thenReturn(net("USD","18"));
        when(client.settlement(demo,"cipher","3")).thenReturn(net("USD",null));
        when(client.settlement(demo,"cipher","4")).thenReturn(net("USD","-1"));
        finance.advance(tenant,batch);
        assertThat(detail(run,batch).at("/batch/failures").asInt()).isOne();
        s.db.update("update platform_settlement set next_at=current_timestamp(6) where tenant=? and id=?",tenant,batch);
        for (int i=0;i<4;i++) {
            assertThat(detail(run,batch).has("rows")).isFalse();
            finance.advance(tenant,batch);
        }
        var done=detail(run,batch);
        assertThat(done.at("/batch/state").asText()).isEqualTo("SUCCEEDED");
        assertThat(done.at("/total").asInt()).isEqualTo(5);
        assertThat(done.at("/totals/0/net").decimalValue()).isEqualByComparingTo("39");
        assertThat(done.at("/totals/0/costed").asInt()).isOne();
        assertThat(done.at("/rows/0/payment").decimalValue()).isEqualByComparingTo("32");
        assertThat(done.at("/rows/0/difference").decimalValue()).isEqualByComparingTo("3");
        assertThat(done.at("/rows/0/contribution").decimalValue()).isEqualByComparingTo("6");
        assertThat(done.at("/rows/1/result").asText()).isEqualTo("CURRENCY");
        assertThat(done.at("/rows/1/difference").isNull()).isTrue();
        assertThat(done.at("/rows/2/result").asText()).isEqualTo("UNSETTLED");
        assertThat(done.at("/rows/3/result").asText()).isEqualTo("PLATFORM_ONLY");
        assertThat(done.at("/rows/4/result").asText()).isEqualTo("BOOK_ONLY");
        Runnable note=()->s.scoped(tenant,()->{finance.review(run,batch,"1",tenant,0,"REVIEWED","核对过结算单");return null;});
        note.run();
        assertThatThrownBy(note::run).hasMessageContaining("复查意见已更新");
        assertThat(detail(run,batch).at("/rows/0/reviews/0/actor").asText()).isEqualTo(tenant);
        assertThatThrownBy(()->detail("wrong",batch)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(s.db.queryForObject("select count(*) from order_revision where tenant=?",Integer.class,tenant)).isZero();
    }

    @Test void disableDiscardsInflightFinanceAndUnpublishedOrdersStayUnavailable() {
        var run=enqueue("read");
        assertThatThrownBy(()->startSettlement(run,Store.id(),null)).hasMessageContaining("已经完成");
        orderPage(null,null,List.of(order("1",10,"32")));
        stockPage(List.of());
        finish(run);
        var batch=startSettlement(run,Store.id(),null);
        when(client.settlement(demo,"cipher","1")).thenAnswer(invocation->{
            s.scoped(tenant,()->{sync.disable("us",conn,tenant);return null;});
            return net("USD","22");
        });
        finance.advance(tenant,batch);
        var stopped=detail(run,batch);
        assertThat(stopped.at("/batch/state").asText()).isEqualTo("STOPPED");
        assertThat(stopped.at("/batch/processed").asInt()).isZero();
        assertThat(stopped.has("totals")).isFalse();
    }

    private String follow(String run,String batch,boolean enabled) {
        return s.scoped(tenant,()->watches.set(sync.connection("us",conn),run,batch,tenant,enabled));
    }
    private void due(String batch) {
        s.db.update("update settlement_watch set next_at=current_timestamp(6) where tenant=? and last_batch=?",tenant,batch);
        s.scoped(tenant,()->{ watches.repeat(batch); return null; });
    }
    @Test void watchFollowsFrozenOrdersOnlyAndGuardsAgainstStaleJobs() {
        var run=enqueue("watch");
        orderPage(null,null,List.of(order("1",10,"32"),order("2",11,"25"),order("3",12,"0"),order("4",13,"9")));
        stockPage(List.of());
        finish(run);
        var batch=startSettlement(run,Store.id(),null);
        when(client.settlement(demo,"cipher","1")).thenReturn(net("USD","22"));
        when(client.settlement(demo,"cipher","2")).thenReturn(net("USD","18"));
        when(client.settlement(demo,"cipher","3")).thenReturn(net("USD",null));
        when(client.settlement(demo,"cipher","4")).thenReturn(net("USD","9"));
        for(int i=0;i<4;i++) finance.advance(tenant,batch);
        s.scoped(tenant,()->{ finance.review(run,batch,"1",tenant,0,"REVIEWED","原始记录"); return null; });
        var next=follow(run,batch,true);
        assertThat(follow(run,batch,true)).isEqualTo(next);
        assertThatThrownBy(()->follow(run,batch,false)).hasMessageContaining("批次已更新");
        when(client.settlement(demo,"cipher","1",true)).thenReturn(net("USD","20"));
        when(client.settlement(demo,"cipher","2",true)).thenReturn(net("EUR","18"));
        when(client.settlement(demo,"cipher","3",true)).thenReturn(net("USD","-1"));
        when(client.settlement(demo,"cipher","4",true)).thenReturn(net("USD",null));
        for(int i=0;i<4;i++) finance.advance(tenant,next);
        var result=detail(run,next);
        assertThat(result.at("/batch/previous_id").asText()).isEqualTo(batch);
        assertThat(result.at("/rows/0/change_kind").asText()).isEqualTo("ADJUSTED");
        assertThat(result.at("/rows/0/adjustment").decimalValue()).isEqualByComparingTo("-2");
        assertThat(result.at("/rows/0/reviews").size()).isZero();
        assertThat(result.at("/rows/1/change_kind").asText()).isEqualTo("REVALUED");
        assertThat(result.at("/rows/1/adjustment").isNull()).isTrue();
        assertThat(result.at("/rows/2/change_kind").asText()).isEqualTo("POSTED");
        assertThat(result.at("/rows/3/change_kind").asText()).isEqualTo("MISSING");
        assertThat(detail(run,batch).at("/rows/0/reviews").size()).isOne();
        due(next);
        due(next);
        var third=(String)s.scoped(tenant,()->watches.active(conn)).getFirst().get("id");
        assertThat(detail(run,third).at("/batch/previous_id").asText()).isEqualTo(next);
        assertThat(s.scoped(tenant,()->finance.history(run))).hasSize(3);
        follow(run,third,false);
        finance.advance(tenant,third);
        assertThat(detail(run,third).at("/batch/state").asText()).isEqualTo("STOPPED");
        assertThat(s.scoped(tenant,()->watches.active(conn))).isEmpty();
        var last=follow(run,next,true);
        s.db.update("update membership set active=false where tenant=?",tenant);
        finance.advance(tenant,last);
        assertThat(detail(run,last).at("/batch/state").asText()).isEqualTo("STOPPED");
        assertThat(s.scoped(tenant,()->watches.active(conn))).isEmpty();
    }

    @Test void financeProtocolDistinguishesMissingZeroNegativeAndMalformedResponses() {
        var data=s.json.createObjectNode().put("order_id","1").put("currency","USD");
        var tx=data.putArray("sku_transactions");
        var reply=new TikTokShop.Reply(data,"ref");
        assertThat(TikTokShop.parseSettlement("1",reply).net()).isNull();
        tx.addObject().put("statement_id","s1");
        assertThatThrownBy(()->TikTokShop.parseSettlement("1",reply)).hasMessageContaining("不完整");
        data.put("settlement_amount","0.00");
        assertThat(TikTokShop.parseSettlement("1",reply).net()).isZero();
        data.put("settlement_amount","-4.25");
        assertThat(TikTokShop.parseSettlement("1",reply).net()).isEqualByComparingTo("-4.25");
        assertThatThrownBy(()->TikTokShop.parseSettlement("2",reply)).hasMessageContaining("订单不符");
        data.put("settlement_amount","1e16");
        assertThatThrownBy(()->TikTokShop.parseSettlement("1",reply)).hasMessageContaining("格式异常");
    }
    @MockitoBean TikTokShop client;
    String tenant,conn;
    final LocalDate day=LocalDate.now(ZoneOffset.UTC).minusDays(2);
    final TikTokShop.Account demo=new TikTokShop.Account("seller-1","app","secret","token",URI.create("https://example.invalid"),true);
    @BeforeEach void setup() {
        tenant=Store.id();
        s.db.update("insert into workspace(id,name) values(?,?)",tenant,tenant);
        TestIdentity.create(s,tenant,tenant,"ADMIN");
        s.db.update("insert into membership(tenant,login,role) values(?,?,'ADMIN')",tenant,tenant);
        s.db.update("insert into shop(tenant,id,name,market,source_key,time_zone) values(?,'us','店铺','US','','UTC')",tenant);
        when(client.account(tenant,"us","US","DEMO")).thenReturn(demo);
        when(client.authorize(demo,"US")).thenReturn("cipher");
        conn=(String)s.scoped(tenant,()->sync.configure("us",tenant,"DEMO",day.minusDays(1),true,false)).get("id");
    }
    String enqueue(String key) { return s.scoped(tenant,()->sync.enqueue("us",conn,tenant,key,null)); }
    Map<String,Object> run(String id) { return s.scoped(tenant,()->recon.run(conn,id)); }
    TikTokShop.Order order(String id,long revision,String amount) {
        return new TikTokShop.Order(id,revision,day,"COMPLETED","USD",amount==null?null:new BigDecimal(amount),List.of(Map.of("id","L")));
    }
    TikTokShop.Stock stock(String sku,String wh,long qty) { return new TikTokShop.Stock("p",sku,wh,"S-"+sku,qty,null); }
    void orderPage(String token,String next,List<TikTokShop.Order> rows) { orderPage(token,next,rows,0); }
    void orderPage(String token,String next,List<TikTokShop.Order> rows,long from) {
        when(client.fetch(eq(demo),eq("cipher"),eq("ORDERS"),eq(token),anyLong(),anyLong(),any())).thenReturn(new TikTokShop.Page(next,rows,List.of(),"REQ-O",from,Set.of()));
    }
    void stockPage(List<TikTokShop.Stock> rows) {
        when(client.fetch(eq(demo),eq("cipher"),eq("STOCK"),isNull(),anyLong(),anyLong(),any())).thenReturn(new TikTokShop.Page(null,List.of(),rows,"REQ-P / REQ-S",0,Set.of("p")));
    }
    void finish(String id) { sync.advance(tenant,id); sync.advance(tenant,id); assertThat(run(id).get("state")).isEqualTo("SUCCEEDED"); }
    String book(String kind,String contents) {
        var file=new MockMultipartFile("file","核对.csv","text/csv",contents.getBytes(StandardCharsets.UTF_8));
        return (String)s.scoped(tenant,()->materials.upload(tenant,"us",kind,file)).get("id");
    }
    @Test void partialPagesNeverPublishAndRetriesResumeWithoutDoubleCounting() {
        var r=enqueue("same"); assertThat(enqueue("same")).isEqualTo(r);
        assertThatThrownBy(()->enqueue("other")).hasMessageContaining("同步进行中");
        orderPage(null,"next",List.of(order("O",10,"20"))); orderPage("next",null,List.of(order("O",11,"23")),11);
        when(client.fetch(eq(demo),eq("cipher"),eq("STOCK"),isNull(),anyLong(),anyLong(),any()))
                .thenThrow(new TikTokShop.Failure("限流",true,5)).thenReturn(new TikTokShop.Page(null,List.of(),List.of(stock("S","A",3),stock("S","B",0)),"P / S",0,Set.of("p")));
        sync.advance(tenant,r);
        assertThatThrownBy(()->s.scoped(tenant,()->recon.facts(conn,r,"orders",0,20))).hasMessageContaining("已经完成");
        sync.advance(tenant,r); sync.advance(tenant,r);
        assertThat(run(r)).containsEntry("state","RUNNING").containsEntry("failures",1);
        assertThat(s.scoped(tenant,()->sync.connection("us",conn)).get("watermark")).isNull();
        s.db.update("update platform_sync set next_at=current_timestamp(6) where tenant=? and id=?",tenant,r);
        sync.advance(tenant,r);
        assertThat(run(r)).containsEntry("state","SUCCEEDED").containsEntry("pages",3);
        var orders=s.json.valueToTree(s.scoped(tenant,()->recon.facts(conn,r,"orders",0,20)));
        assertThat(orders.at("/total").asInt()).isOne(); assertThat(orders.at("/rows/0/total_amount").decimalValue()).isEqualByComparingTo("23");
        assertThat(s.json.valueToTree(s.scoped(tenant,()->recon.facts(conn,r,"stock",0,1))).at("/total").asInt()).isEqualTo(2);
        var newer=enqueue("another");
        orderPage(null,null,List.of(order("O",8,"3"))); stockPage(List.of(stock("S","A",9))); finish(newer);
        assertThat(s.json.valueToTree(s.scoped(tenant,()->recon.facts(conn,newer,"orders",0,1))).at("/rows/0/total_amount").decimalValue()).isEqualByComparingTo("23");
        assertThat(s.json.valueToTree(s.scoped(tenant,()->recon.facts(conn,newer,"stock",0,5))).at("/total").asInt()).isOne();
        assertThat(s.json.valueToTree(s.scoped(tenant,()->recon.facts(conn,r,"stock",0,5))).at("/total").asInt()).isEqualTo(2);
    }
    @Test void duplicateAcrossPagesCannotHideAMissingOrderOrAnEmptyWarehouseProduct() {
        String a=enqueue("order-repetition");
        orderPage(null,"more",List.of(order("O",10,"20")));
        orderPage("more",null,List.of(order("O",11,"23")));
        sync.advance(tenant,a); sync.advance(tenant,a);
        assertThat(run(a)).containsEntry("state","FAILED").containsEntry("pages",1);
        assertThat((String)run(a).get("message")).contains("订单");
        String b=enqueue("product-repetition");
        orderPage(null,null,List.of());
        when(client.fetch(eq(demo),eq("cipher"),eq("STOCK"),nullable(String.class),anyLong(),anyLong(),any()))
                .thenReturn(new TikTokShop.Page("more",List.of(),List.of(),"first",0,Set.of("empty")))
                .thenReturn(new TikTokShop.Page(null,List.of(),List.of(),"last",0,Set.of("empty")));
        sync.advance(tenant,b); sync.advance(tenant,b); sync.advance(tenant,b);
        assertThat(run(b)).containsEntry("state","FAILED").containsEntry("pages",2);
        assertThat((String)run(b).get("message")).contains("商品");
        assertThat(s.scoped(tenant,()->sync.connection("us",conn)).get("watermark")).isNull();
    }
    @Test void stalePagesAndRevokedGrantsCannotCommit() {
        var r=enqueue("one"); orderPage(null,"loop",List.of()); orderPage("loop","loop",List.of());
        sync.advance(tenant,r); sync.advance(tenant,r);
        assertThat(run(r)).containsEntry("state","FAILED"); assertThat(run(r).get("message").toString()).contains("游标");
        var second=enqueue("two");
        when(client.fetch(eq(demo),eq("cipher"),eq("ORDERS"),isNull(),anyLong(),anyLong(),any())).thenAnswer(inv->{
            s.db.update("update shop set enabled=false where tenant=? and id='us'",tenant);
            return new TikTokShop.Page(null,List.of(order("O",1,"10")),List.of(),"R",0,Set.of());
        });
        sync.advance(tenant,second);
        assertThat(run(second)).containsEntry("state","STOPPED");
        assertThat(s.db.queryForObject("select count(*) from platform_order where tenant=?",Integer.class,tenant)).isZero();
    }
    @Test void expiredWorkerLeaseKeepsTheCursorForAnotherWorker() {
        var runId=enqueue("crashed");
        when(client.fetch(eq(demo),eq("cipher"),eq("ORDERS"),isNull(),anyLong(),anyLong(),any()))
                .thenAnswer(call->{
                    s.db.update("update platform_sync set lease_until=timestampadd(second,-1,current_timestamp(6)) where tenant=? and id=?",tenant,runId);
                    return new TikTokShop.Page(null,List.of(order("discarded",1,"1")),List.of(),"expired",0,Set.of());
                }).thenReturn(new TikTokShop.Page(null,List.of(order("current",2,"2")),List.of(),"retried",0,Set.of()));
        stockPage(List.of());
        sync.advance(tenant,runId);
        assertThat(run(runId)).containsEntry("pages",0);
        finish(runId);
        var visible=s.json.valueToTree(s.scoped(tenant,()->recon.facts(conn,runId,"orders",0,10)));
        assertThat(visible.at("/total").asInt()).isOne();
        assertThat(visible.at("/rows/0/order_id").asText()).isEqualTo("current");
    }
    @Test void scheduledSyncHonorsItsIntervalAndRevokedOwner() {
        orderPage(null,null,List.of()); stockPage(List.of());
        s.scoped(tenant,()->sync.configure("us",tenant,"DEMO",day.minusDays(1),true,true));
        sync.tick(); sync.tick(); sync.tick();
        assertThat(s.db.queryForList("select state from platform_sync where tenant=?",String.class,tenant)).containsExactly("SUCCEEDED");
        s.db.update("update membership set active=false where tenant=? and login=?",tenant,tenant);
        s.db.update("update platform_connection set next_at=current_timestamp(6) where tenant=? and id=?",tenant,conn);
        sync.tick();
        assertThat(s.db.queryForList("select actor from platform_sync where tenant=?",String.class,tenant)).containsExactly(tenant);
    }
    @Test void reconcileNeverPublishesExtraColumnsEvenOnHistoricalRows() {
        String r=enqueue("private");
        orderPage(null,null,List.of(order("O1",1,"32")));
        stockPage(List.of());finish(r);
        String orders=book("ORDER_BOOK","platform_shop_id,market,business_date,order_id,currency,total_amount,internal_note\n"
                +"seller-1,US,"+day+",O1,USD,32,internal-only");
        s.scoped(tenant,()->{
            String report=recon.reconcile(sync.connection("us",conn),r,day,orders,null,tenant);
            var row=s.one("select detail from platform_difference where tenant=? and report_id=?",tenant,report);
            assertThat(row.get("detail").toString()).doesNotContain("internal-only");
            var detail=s.decode(row.get("detail"),new com.fasterxml.jackson.core.type.TypeReference<com.fasterxml.jackson.databind.node.ObjectNode>(){});
            ((com.fasterxml.jackson.databind.node.ObjectNode)detail.at("/book/data")).put("remark","historic-only");
            s.db.update("update platform_difference set detail=? where tenant=? and report_id=?",s.encode(detail),tenant,report);
            String visible=s.encode(recon.details(conn,report,"ALL",0,10));
            assertThat(visible).doesNotContain("historic-only").contains("total_amount");
            return null;
        });
    }

    @Test @Transactional void upgradeReplaysOldOrdersEvenBetweenPhasesWithoutACursor() {
        String old=enqueue("between-phases");
        orderPage(null,null,List.of(order("partial",1,"1")));
        stockPage(List.of());
        sync.advance(tenant,old);
        assertThat(run(old)).containsEntry("phase","STOCK").containsEntry("state","RUNNING");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V84__replay_legacy_stock_boundary.sql"))
                .execute(Objects.requireNonNull(s.db.getDataSource()));
        sync.advance(tenant,old);
        assertThat(run(old)).containsEntry("state","STOPPED");
        assertThat(s.scoped(tenant,()->sync.connection("us",conn)).get("watermark")).isNull();
        var fresh=s.db.queryForObject("select id from platform_sync where tenant=? and state='QUEUED'",String.class,tenant);
        finish(fresh);
    }

    @Test void operationHistoryLinksToOriginalBatchAndRespectsShop() {
        var run=enqueue("operations");
        orderPage(null,null,List.of()); stockPage(List.of()); finish(run);
        var log=new OperationUsage(s);
        var row=s.json.valueToTree(log.sync(tenant,()->tenant,"us",0)).at("/rows/0");
        assertThat(row.path("target").asText()).isEqualTo(conn+"~"+run);
        assertThat(row.path("elapsed_ms").isNumber()).isTrue();
        assertThatThrownBy(()->log.sync(tenant,()->tenant,"other",0)).hasMessageContaining("店铺");
        assertThatThrownBy(()->log.sync(tenant,()->tenant,"us",-1)).hasMessageContaining("分页");
    }
    @Test void oldUncountedCursorIsReplayedSeparatelyWithOriginalBounds() {
        String original=enqueue("legacy");
        String cursor="{\"from\":1,\"to\":100,\"token\":\"more\"}";
        orderPage(null,cursor,List.of(order("partial",1,"1")));
        sync.advance(tenant,original);
        sync.advance(tenant,original);
        sync.advance(tenant,original);
        assertThat(run(original)).containsEntry("state","STOPPED");
        String replacement=s.db.queryForObject("select id from platform_sync where tenant=? and state='QUEUED'",String.class,tenant);
        assertThat(run(replacement)).containsEntry("since_sec",run(original).get("since_sec")).containsEntry("until_sec",run(original).get("until_sec"));
        orderPage(null,null,List.of(order("complete",2,"3")));
        stockPage(List.of());finish(replacement);
        assertThat(s.encode(s.scoped(tenant,()->recon.facts(conn,replacement,"orders",0,5)))).contains("complete").doesNotContain("partial");
    }

    @Test void platformPagesRequireAllRowsAndInWindowTimestamps() throws Exception {
        var live=spy(new TikTokShop(s.json,null,".","","http://localhost"));
        var data=s.json.readTree("""
                {"total_count":2,"orders":[{"id":"A","status":"PAID","create_time":1,"update_time":10,"line_items":[]}]}
                """);
        doReturn(new TikTokShop.Reply(data,"trace")).when(live).call(eq(demo),anyString(),anyMap(),any());
        assertThatThrownBy(()->live.fetch(demo,"cipher","ORDERS",null,1,100,ZoneOffset.UTC)).hasMessageContaining("分页");
        ((com.fasterxml.jackson.databind.node.ObjectNode)data).put("next_page_token","more");
        String next=live.fetch(demo,"cipher","ORDERS",null,1,100,ZoneOffset.UTC).next();
        ((com.fasterxml.jackson.databind.node.ObjectNode)data).remove("next_page_token");
        ((com.fasterxml.jackson.databind.node.ObjectNode)data.at("/orders/0")).put("id","B").put("update_time",100);
        assertThatThrownBy(()->live.fetch(demo,"cipher","ORDERS",next,1,100,ZoneOffset.UTC)).hasMessageContaining("时间");
        ((com.fasterxml.jackson.databind.node.ObjectNode)data.at("/orders/0")).put("update_time",99);
        assertThat(live.fetch(demo,"cipher","ORDERS",next,1,100,ZoneOffset.UTC).next()).isNull();
        ((com.fasterxml.jackson.databind.node.ObjectNode)data).put("total_count",3);
        assertThatThrownBy(()->live.fetch(demo,"cipher","ORDERS",next,1,100,ZoneOffset.UTC)).hasMessageContaining("分页");
        ((com.fasterxml.jackson.databind.node.ObjectNode)data).putArray("products");
        assertThatThrownBy(()->live.fetch(demo,"cipher","STOCK",null,1,100,ZoneOffset.UTC)).hasMessageContaining("分页");
    }
    @Test void bankAndPayoutBooksSupportFullCycleCapacity() throws Exception {
        for (String kind:List.of("BANK_BOOK","PAYOUT_BOOK")) {
            boolean bank=kind.equals("BANK_BOOK");
            StringBuilder csv=new StringBuilder("platform_shop_id,market,cycle_start,cycle_end,posted_on,payout_id,")
                    .append(bank?"receipt_id":"statement_id,transaction_id").append(",currency,amount\n");
            for (int i=1;i<=1001;i++) {
                csv.append("seller-1,US,2026-01-01,2026-01-02,2026-01-01,p-").append(i).append(bank?",":",s,").append(i).append(",USD,1\n");
                if (i==501 || i==1000) assertThat(Materials.parse(kind,csv.toString(),"US")).hasSize(i);
            }
            assertThatThrownBy(()->Materials.parse(kind,csv.toString(),"US")).hasMessageContaining("1000");
        }
    }
    @Test void reportPreservesBothSidesUnknownCurrencyZeroAndIndependentWarehouseKeys() {
        String r=enqueue("first");
        orderPage(null,null,List.of(order("O1",1,"32"),order("O2",2,"10"),order("O3",1,null),order("O4",1,"9")));
        stockPage(List.of(stock("S","A",0),stock("S","B",4))); finish(r);
        String oh="platform_shop_id,market,business_date,order_id,currency,total_amount\n";
        String sh="platform_shop_id,market,observed_at,sku_id,warehouse_id,available_quantity\n";
        String prefix="seller-1,US,"+day+",";
        var orders=book("ORDER_BOOK",oh+prefix+"O1,USD,32.0\n"+prefix+"O2,EUR,10\n"+prefix+"O3,USD,20\n"+prefix+"O9,USD,4");
        var stock=book("STOCK_BOOK",sh+"seller-1,US,2026-01-01T10:00:00Z,S,A,0\nseller-1,US,2026-01-01T10:00:00Z,S,B,6");
        String report=s.scoped(tenant,()->recon.reconcile(sync.connection("us",conn),r,day,orders,stock,tenant));
        s.scoped(tenant,()->{
            assertThat(recon.reconcile(sync.connection("us",conn),r,day,orders,stock,tenant)).isEqualTo(report);
            var result=s.json.valueToTree(recon.details(conn,report,"ALL",0,30));
            assertThat(result.at("/report/summary/MATCH").asInt()).isEqualTo(2);
            assertThat(result.at("/report/summary/DIFFERENT").asInt()).isEqualTo(2);
            assertThat(result.at("/report/summary/INCOMPLETE").asInt()).isOne();
            assertThat(result.at("/report/summary/BOOK_ONLY").asInt()).isOne(); assertThat(result.at("/report/summary/PLATFORM_ONLY").asInt()).isOne();
            assertThat(result.at("/rows/1/detail/delta").size()).isZero();
            assertThat(result.at("/rows/6/detail/delta/可售量").asInt()).isEqualTo(-2);
            assertThat(result.at("/rows/6/detail/book/line").asInt()).isEqualTo(3);
            recon.review(conn,report,2,0,"REVIEWED","原账使用欧元，已交财务核对",tenant);
            assertThatThrownBy(()->recon.review(conn,report,2,0,"OPEN","复核",tenant)).hasMessageContaining("已被处理");
            assertThat(s.json.valueToTree(recon.details(conn,report,"OPEN",0,10)).get("total").asInt()).isEqualTo(4);
            s.db.update("update platform_connection set follow_report=?,checked_run=? where tenant=? and id=?",report,r,tenant,conn);
            return null;
        });
        var next=enqueue("new"); orderPage(null,null,List.of()); stockPage(List.of(stock("S","B",6))); finish(next);
        var last=enqueue("arrived-before-check"); finish(last);
        automatic.tick(); automatic.tick(); automatic.tick();
        assertThat(s.db.queryForList("select run_id from platform_recon where tenant=?",String.class,tenant))
                .containsExactlyInAnyOrder(r,next,last);
        assertThat(s.scoped(tenant,()->recon.history(conn,report,2))).hasSize(1);
        s.scoped(tenant,()->{sync.disable("us",conn,tenant);return null;});
        assertThat(s.one("select follow_report,checked_run from platform_connection where tenant=? and id=?",tenant,conn))
                .containsEntry("follow_report",null).containsEntry("checked_run",null);
        String wrong=book("ORDER_BOOK",oh+"other,US,"+day+",O1,USD,32");
        assertThatThrownBy(()->s.scoped(tenant,()->recon.reconcile(sync.connection("us",conn),r,day,wrong,null,tenant))).hasMessageContaining("店铺编号");
        assertThatThrownBy(()->s.scoped(tenant,()->recon.reconcile(sync.connection("us",conn),r,day.minusDays(5),orders,null,tenant))).hasMessageContaining("未覆盖");
        assertThatThrownBy(()->s.scoped("other",()->recon.run(conn,r))).hasMessageContaining("当前企业");
    }
    @Test void completeEmptyBooksCanReportOneSidedDataWithoutInventingZero() {
        var r=enqueue("empty"); orderPage(null,null,List.of()); stockPage(List.of(stock("S","A",2))); finish(r);
        var empty=book("STOCK_BOOK","platform_shop_id,market,observed_at,sku_id,warehouse_id,available_quantity\n");
        s.scoped(tenant,()->{
            var report=recon.reconcile(sync.connection("us",conn),r,null,null,empty,tenant);
            assertThat(s.json.valueToTree(recon.details(conn,report,"ALL",0,5)).at("/rows/0/result").asText()).isEqualTo("PLATFORM_ONLY");
            return null;
        });
    }
}
