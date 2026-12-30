package cn.ecom.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import static cn.ecom.pilot.ShopAnalytics.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class LiveAnalyticsTest {
    @Autowired Store s;
    @Autowired PlatformSync sync;
    @Autowired PeriodReviews reviews;
    final String tenant=Store.id(), conn=Store.id();
    final Kind kind=Kind.LIVE_AFFILIATE;
    final LocalDate day=LocalDate.now(ZoneOffset.UTC).minusDays(2);
    final TikTokShop client=mock(TikTokShop.class);
    final TikTokShop.Account seller=new TikTokShop.Account("seller","app","secret","token",URI.create("https://example.invalid"),false);
    final String path="/analytics/202609/shop_lives/performance";
    ShopAnalytics analytics;
    AnalyticsSchedules jobs;

    @BeforeEach void setup() {
        analytics=new ShopAnalytics(s,sync,client,reviews,".");
        jobs=new AnalyticsSchedules(s,analytics);
        s.db.update("insert into workspace(id,name) values(?,?)",tenant,tenant);
        TestIdentity.create(s,tenant,tenant,"ADMIN");
        s.db.update("insert into membership(tenant,login,role) values(?,?,'ADMIN')",tenant,tenant);
        s.db.update("insert into shop(tenant,id,name,market,source_key,time_zone) values(?,'us','店铺','US','','UTC')",tenant);
        s.db.update("""
             insert into platform_connection(tenant,id,shop_id,source_mode,remote_id,owner_login,enabled,scheduled,start_date)
             values(?,?,'us','LIVE','seller',?,true,false,?)""",tenant,conn,tenant,day);
        when(client.account(tenant,"us","US","LIVE")).thenReturn(seller);
        when(client.authorize(seller,"US")).thenReturn("cipher");
    }

    private TikTokShop.Reply page(String request,String updated,String next,int total) {
        var data=s.json.createObjectNode().put("latest_available_date",day.toString()).put("total_count",total)
                .put("updated_at",updated).put("next_page_token",next);
        var live=data.putArray("live_stream_sessions").addObject().put("start_time","101").put("end_time","109");
        live.putObject("sales_performance").put("live_attributed_sku_orders",1).put("live_attributed_items_sold",1)
            .putObject("live_attributed_gmv").put("currency","USD").put("amount","8.60");
        return new TikTokShop.Reply(data,request);
    }

    private Map<String,Object> read() {
        return analytics.fetch(tenant,"us",conn,kind,tenant,day,day,bound->{});
    }
    private JsonNode history(String id) {
        return s.json.valueToTree(analytics.history(tenant,"us",conn,kind,()->tenant,id));
    }

    @Test void unchangedDataKeepsFirstTraceAndReturnsFreshRequestReceipt() {
        when(client.call(eq(seller),eq(path),anyMap(),isNull()))
                .thenReturn(page("first","a","",1),page("again","b","",1));
        var initial=read();
        String id=(String)initial.get("id");
        assertThat(initial).containsEntry("reused",false);
        assertThat(read()).containsEntry("reused",true).containsEntry("id",id).containsEntry("requests",List.of("again"));
        var result=history(id);
        assertThat(result.at("/requests/0").asText()).isEqualTo("first");
        assertThat(result.path("history").size()).isOne();
        assertThat(result.path("accountType").asText()).isEqualTo("AFFILIATE_ACCOUNTS");
        verify(client,times(2)).call(eq(seller),eq(path),argThat(q->"AFFILIATE_ACCOUNTS".equals(q.get("account_type"))
                && "100".equals(q.get("page_size")) && "cipher".equals(q.get("shop_cipher"))
                && day.plusDays(1).toString().equals(q.get("end_date_lt"))),isNull());
    }

    @Test void twoSuccessfulReadsLinkToOneSnapshotWhileFailedReadsHaveNoResultLink() {
        when(client.call(eq(seller),eq(path),anyMap(),isNull())).thenReturn(
                page("a","a","",1),page("b","b","",1),page("c","b","",2));
        String id=(String)read().get("id");
        assertThat(read().get("id")).isEqualTo(id);
        assertThatThrownBy(this::read).hasMessageContaining("不完整");
        JsonNode log=s.json.valueToTree(new OperationUsage(s).analytics(tenant,()->tenant,"us",0));
        assertThat(log.path("rows").size()).isEqualTo(2);
        var outcomes=new HashSet<String>();
        for (var row:log.path("rows")) {
            assertThat(row.path("target").asText()).isEqualTo(conn+"~LIVE_AFFILIATE~"+id);
            assertThat(row.path("elapsed_ms").asLong(-1)).isNotNegative();
            outcomes.add(row.path("outcome").asText());
        }
        assertThat(outcomes).containsExactlyInAnyOrder("SUCCEEDED","REUSED");
    }

    @Test void skuBalancesSkipPartialRunsAndMismatchedProductsAndFlagOldWarehouses() {
        var data=s.json.createObjectNode().put("latest_available_date",day.toString());
        data.putArray("skus").addObject().put("sku_id","8101").put("product_id_string","7001")
                .putObject("gmv").put("amount","10").put("currency","USD");
        when(client.call(eq(seller),eq("/analytics/202611/shop_skus/performance"),anyMap(),isNull()))
                .thenReturn(new TikTokShop.Reply(data,"sku"));
        analytics.fetch(tenant,"us",conn,Kind.SKUS,tenant,day,day,b->{});
        for (String state:List.of("SUCCEEDED","RUNNING"))
            s.db.update("""
                insert into platform_sync(tenant,id,connection_id,request_key,actor,state,phase,since_sec,until_sec,finished_at)
                values(?,?,?,?,?,?,'STOCK',1,2,current_timestamp(6))""",tenant,state,conn,state,tenant,state);
        s.db.update("""
            insert into platform_stock(tenant,run_id,sku_id,product_id,seller_sku,warehouse_id,available_qty,request_id,observed_at)
            values(?,'SUCCEEDED','8101','7001','A','W1',5,'1',current_timestamp(6)),
                  (?,'SUCCEEDED','8101','7001','A','W2',3,'2',timestampadd(hour,-25,current_timestamp(6))),
                  (?,'SUCCEEDED','8101','7002','B','W3',7,'3',current_timestamp(6)),
                  (?,'RUNNING','8101','7001','A','W1',40,'4',current_timestamp(6))""",tenant,tenant,tenant,tenant);
        JsonNode report=s.json.valueToTree(analytics.history(tenant,"us",conn,Kind.SKUS,()->tenant,null));
        assertThat(report.at("/stock/run").asText()).isEqualTo("SUCCEEDED");
        assertThat(report.at("/stock/bySku/8101/available").asInt()).isEqualTo(8);
        assertThat(report.at("/stock/bySku/8101/warehouses").asInt()).isEqualTo(2);
        assertThat(report.at("/stock/bySku/8101/fresh").asBoolean(true)).isFalse();
    }

    @Test void changingDataOrAmbiguousSessionsAcrossPagesAreNeverSaved() {
        when(client.call(eq(seller),eq(path),anyMap(),isNull())).thenReturn(
                page("one","a","token",2),page("two","b","",2),
                page("one","a","token",2),page("two","a","",2));
        assertThatThrownBy(this::read).hasMessageContaining("分页期间");
        assertThatThrownBy(this::read).hasMessageContaining("重复");
        assertThat(history(null).path("history").size()).isZero();
    }

    private void seed(int revision) {
        s.db.update("""
            insert into shop_analytics(tenant,connection_id,kind,id,begins,ends,revision,actor,payload,requests)
            values(?,?,?,?,?,?,?,?,'{}','[]')""",tenant,conn,kind.name(),"report-"+revision,day,day,revision,tenant);
    }

    @Test void readingAnArchivedReportKeepsTheChosenVersionInHistory() {
        for (int i=1;i<=101;i++) seed(i);
        assertThat(history(null).path("history").size()).isEqualTo(100);
        var old=history("report-1");
        assertThat(old.path("id").asText()).isEqualTo("report-1");
        assertThat(old.at("/history/100/id").asText()).isEqualTo("report-1");
        assertThat(old.at("/history/100/payload").isMissingNode()).isTrue();
    }

    @Test void aSlowPlatformReadCannotReplaceANewerRevision() {
        when(client.call(eq(seller),eq(path),anyMap(),isNull())).thenAnswer(invocation->{
            seed(1);
            return page("slow","a","",1);
        });
        assertThatThrownBy(this::read).hasMessageContaining("已有更新");
        assertThat(history(null).path("id").asText()).isEqualTo("report-1");
    }

    @Test void throttlingKeepsTheTargetDayAndDoesNotPublishAPartialReport() {
        jobs.toggle(tenant,"us",conn,kind,()->tenant,true,"",day);
        when(client.call(eq(seller),eq(path),anyMap(),isNull())).thenThrow(new TikTokShop.Failure("HTTP 429",true,1200));
        jobs.tick();
        var job=s.one("select * from shop_analytics_schedule where tenant=?",tenant);
        assertThat(job).containsEntry("state","WAITING").containsEntry("target_day",java.sql.Date.valueOf(day))
                .containsEntry("last_report",null);
        assertThat(job.get("message").toString()).contains("1200");
        assertThat(history(null).path("history").size()).isZero();
    }
}
