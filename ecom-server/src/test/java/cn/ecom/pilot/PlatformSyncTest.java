package cn.ecom.pilot;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest
@ActiveProfiles("test")
class PlatformSyncTest {
    @Autowired Store s;
    @Autowired PlatformSync sync;
    @Autowired PlatformReconciliation recon;
    @Autowired Materials materials;
    @Autowired PlatformAutoCheck automatic;
    @MockitoBean TikTokShop client;
    String tenant,conn;
    final LocalDate day=LocalDate.now(ZoneOffset.UTC).minusDays(2);
    final TikTokShop.Account demo=new TikTokShop.Account("seller-1","app","secret","token",URI.create("https://example.invalid"),true);
    @BeforeEach void setup() {
        tenant=Store.id();
        s.db.update("insert into workspace(id,name) values(?,?)",tenant,tenant);
        s.db.update("insert into account values(?,'unusable',false)",tenant);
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
    void orderPage(String token,String next,List<TikTokShop.Order> rows) {
        when(client.fetch(eq(demo),eq("cipher"),eq("ORDERS"),eq(token),anyLong(),anyLong(),any())).thenReturn(new TikTokShop.Page(next,rows,List.of(),"REQ-O"));
    }
    void stockPage(List<TikTokShop.Stock> rows) {
        when(client.fetch(eq(demo),eq("cipher"),eq("STOCK"),isNull(),anyLong(),anyLong(),any())).thenReturn(new TikTokShop.Page(null,List.of(),rows,"REQ-P / REQ-S"));
    }
    void finish(String id) { sync.advance(tenant,id); sync.advance(tenant,id); assertThat(run(id).get("state")).isEqualTo("SUCCEEDED"); }
    String book(String kind,String contents) {
        var file=new MockMultipartFile("file","核对.csv","text/csv",contents.getBytes(StandardCharsets.UTF_8));
        return (String)s.scoped(tenant,()->materials.upload(tenant,"us",kind,file)).get("id");
    }
    @Test void partialPagesNeverPublishAndRetriesResumeWithoutDoubleCounting() {
        var r=enqueue("same"); assertThat(enqueue("same")).isEqualTo(r);
        assertThatThrownBy(()->enqueue("other")).hasMessageContaining("同步进行中");
        orderPage(null,"next",List.of(order("O",10,"20"))); orderPage("next",null,List.of(order("O",11,"23")));
        when(client.fetch(eq(demo),eq("cipher"),eq("STOCK"),isNull(),anyLong(),anyLong(),any()))
                .thenThrow(new TikTokShop.Failure("限流",true,5)).thenReturn(new TikTokShop.Page(null,List.of(),List.of(stock("S","A",3),stock("S","B",0)),"P / S"));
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
    @Test void stalePagesAndRevokedGrantsCannotCommit() {
        var r=enqueue("one"); orderPage(null,"loop",List.of()); orderPage("loop","loop",List.of());
        sync.advance(tenant,r); sync.advance(tenant,r);
        assertThat(run(r)).containsEntry("state","FAILED"); assertThat(run(r).get("message").toString()).contains("游标");
        var second=enqueue("two");
        when(client.fetch(eq(demo),eq("cipher"),eq("ORDERS"),isNull(),anyLong(),anyLong(),any())).thenAnswer(inv->{
            s.db.update("update shop set enabled=false where tenant=? and id='us'",tenant);
            return new TikTokShop.Page(null,List.of(order("O",1,"10")),List.of(),"R");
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
                    return new TikTokShop.Page(null,List.of(order("discarded",1,"1")),List.of(),"expired");
                }).thenReturn(new TikTokShop.Page(null,List.of(order("current",2,"2")),List.of(),"retried"));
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
