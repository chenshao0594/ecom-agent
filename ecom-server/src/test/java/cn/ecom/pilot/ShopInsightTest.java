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
class ShopInsightTest {
    @Autowired Store s;
    @Autowired PlatformSync sync;
    @Autowired PeriodReviews reviews;
    final String tenant=Store.id(), conn=Store.id();
    final Kind kind=Kind.PRODUCTS;
    final LocalDate day=LocalDate.now(ZoneOffset.UTC).minusDays(2);
    final TikTokShop client=mock(TikTokShop.class);
    final TikTokShop.Account seller=new TikTokShop.Account("seller","app","secret","token",URI.create("https://example.invalid"),false);
    final String path="/analytics/202611/product_scores/7001";
    ShopAnalytics analytics;
    ShopInsight insights;

    @BeforeEach void setup() {
        analytics=new ShopAnalytics(s,sync,client,reviews,".");
        insights=new ShopInsight(s,client,analytics);
        s.db.update("insert into workspace(id,name) values(?,?)",tenant,tenant);
        TestIdentity.create(s,tenant,tenant,"ADMIN");
        s.db.update("insert into membership(tenant,login,role) values(?,?,'ADMIN')",tenant,tenant);
        s.db.update("insert into shop(tenant,id,name,market,source_key,time_zone) values(?,'us','店铺','US','','UTC')",tenant);
        s.db.update("""
             insert into platform_connection(tenant,id,shop_id,source_mode,remote_id,owner_login,enabled,scheduled,start_date)
             values(?,?,'us','LIVE','seller',?,true,false,?)""",tenant,conn,tenant,day);
        s.db.update("""
             insert into shop_analytics(tenant,connection_id,kind,id,begins,ends,actor,revision,payload,requests)
             values(?,?,'PRODUCTS','report',?,?,?,1,'{"rows":[{"id":"7001"}]}','[]')""",tenant,conn,day,day,tenant);
        when(client.account(tenant,"us","US","LIVE")).thenReturn(seller);
        when(client.authorize(seller,"US")).thenReturn("cipher");
    }

    private JsonNode issues(String order,String rating,String next,int total) {
        var result=s.json.createObjectNode().put("metric_code","ONRR").put("product_id","7001")
                .put("next_page_token",next).put("total_count",total);
        var table=result.putObject("table");
        var headers=table.putArray("headers");
        for (String key:List.of("order_id","sku_id","review_rating","other")) headers.addObject().put("header_key",key);
        var row=table.putArray("rows").addArray();
        row.addObject().put("header_key","other").put("value","buyer-hidden");
        row.addObject().put("header_key","review_rating").put("value",rating);
        row.addObject().put("header_key","sku_id").put("value","8101");
        row.addObject().put("header_key","order_id").put("value",order);
        return result;
    }
    @Test void diagnosisPagesHaveIndependentHistoryAndOnlyMatchTheSameOrderLine() {
        var metric=ProductDiagnosis.Metric.ONRR;
        String url=path+"/metrics/ONRR/diagnosis";
        when(client.call(eq(seller),eq(url),anyMap(),isNull())).thenReturn(
                new TikTokShop.Reply(issues("A","1","cursor-2",2),"first"),
                new TikTokShop.Reply(issues("B","2","",2),"last"));
        insights.read(tenant,"us",conn,kind,"7001","report",metric,()->tenant);
        verify(client).call(eq(seller),eq(url),argThat(q->"cursor-2".equals(q.get("page_token"))),isNull());
        s.db.update("""
            insert into platform_sync(tenant,id,connection_id,request_key,actor,state,phase,since_sec,until_sec,finished_at)
            values(?,'ok',?,'entry',?,'SUCCEEDED','STOCK',1,2,current_timestamp(6))""",tenant,conn,tenant);
        s.db.update("""
            insert into platform_order(tenant,run_id,order_id,updated_sec,business_date,state,items,request_id)
            values(?,'ok','A',1,?,'COMPLETED','[{"sku_id":"8101","product_id":"7001"}]','a'),
                  (?,'ok','B',1,?,'COMPLETED','[{"sku_id":"8101","product_id":"7002"},{"sku_id":"8102","product_id":"7001"}]','b')
            """,tenant,day,tenant,day);
        JsonNode data=s.json.valueToTree(insights.history(tenant,"us",conn,kind,"7001","report",1,metric,()->tenant));
        assertThat(data.at("/data/issues/0/value").asText()).isEqualTo("1");
        assertThat(data.at("/detail/requests/1").asText()).isEqualTo("last");
        assertThat(data.toString()).doesNotContain("buyer-hidden");
        assertThat(data.at("/evidence/A~18101/state").asText()).isEqualTo("COMPLETED");
        assertThat(data.get("evidence").size()).isOne();
        assertThatThrownBy(()->insights.history(tenant,"us",conn,kind,"7001","report",1,null,()->tenant))
                .hasMessageContaining("404");
        var log=s.json.valueToTree(new OperationUsage(s).analytics(tenant,()->tenant,"us",0));
        assertThat(log.at("/rows/0/target").asText()).endsWith("~7001~1~ONRR");
    }
    @Test void diagnosisRejectsRepeatsOutOfRangeAndIncompleteData() {
        var metric=ProductDiagnosis.Metric.ONRR;
        assertThatThrownBy(()->ProductDiagnosis.collect(metric,"7001",1,t->issues("A","1","next",2))).hasMessageContaining("重复");
        assertThatThrownBy(()->ProductDiagnosis.collect(metric,"7001",1,t->issues("A","6","",1))).hasMessageContaining("星级");
        assertThatThrownBy(()->ProductDiagnosis.collect(metric,"7001",1,t->issues("A","1","",2))).hasMessageContaining("不完整");
        assertThatThrownBy(()->ProductDiagnosis.collect(metric,"7002",1,t->issues("A","1","",1))).hasMessageContaining("不一致");
        assertThat(ProductDiagnosis.collect(metric,"7001",1,t->s.json.createObjectNode().put("status","NO_DATA")).noData()).isTrue();
    }

    private void diagnosis(String metric,String order) {
        s.db.update("""
            insert into shop_insight(tenant,connection_id,kind,entity_id,revision,report_id,actor,request_id,payload)
            values(?,?,?,'7001',1,'report',?,'demo',?)""",tenant,conn,"PRODUCTS_"+metric,tenant,
            s.encode(Map.of("issues",List.of(Map.of("order",order,"sku","8101","value","破损")))));
    }

    @Test void followupUsesImmutableEvidenceAndRejectsStaleOrDuplicateActions() {
        diagnosis("NBFR","A");
        var board=new IssueFollowup(s,analytics);
        var date=day.plusDays(4);
        var params=new IssueFollowup.Open("NBFR",1,0,date,"核查包装");
        var key=UUID.fromString(s.json.valueToTree(board.open(tenant,"us",conn,"PRODUCTS","7001",params,()->tenant)).path("id").asText());
        assertThatThrownBy(()->board.open(tenant,"us",conn,"PRODUCTS","7001",params,()->tenant)).hasMessageContaining("已有复查");
        assertThatThrownBy(()->board.open(tenant,"us",conn,"PRODUCTS","7002",params,()->tenant)).hasMessageContaining("404");
        assertThatThrownBy(()->board.open(tenant,"us",conn,"PRODUCTS","7001",new IssueFollowup.Open("NBFR",1,1,date,"核查"),()->tenant)).hasMessageContaining("SKU");
        var close=new IssueFollowup.Change(1,IssueFollowup.Action.RESOLVE,null,"已改进包装");
        board.change(tenant,"us",conn,key,close,()->tenant);
        assertThatThrownBy(()->board.change(tenant,"us",conn,key,close,()->tenant)).hasMessageContaining("已更新");
        assertThatThrownBy(()->board.change(tenant,"us",conn,key,new IssueFollowup.Change(2,IssueFollowup.Action.UPDATE,date,"不能绕过重开"),()->tenant)).hasMessageContaining("状态");
        assertThat(board.list(tenant,"us",conn,IssueFollowup.Filter.OPEN,null,null,0,()->tenant).toString()).doesNotContain("8101");
        board.change(tenant,"us",conn,key,new IssueFollowup.Change(2,IssueFollowup.Action.REOPEN,date,"再次抽检"),()->tenant);
        JsonNode history=s.json.valueToTree(board.list(tenant,"us",conn,IssueFollowup.Filter.OPEN,key,null,0,()->tenant));
        assertThat(history.path("rows").size()).isEqualTo(3);
        JsonNode detail=s.json.valueToTree(board.list(tenant,"us",conn,IssueFollowup.Filter.OPEN,key,2,0,()->tenant));
        assertThat(detail.path("rows").size()).isOne();
        assertThat(detail.at("/rows/0/action_kind").asText()).isEqualTo("RESOLVE");
        JsonNode log=s.json.valueToTree(new OperationUsage(s).followups(tenant,()->tenant,"us",0));
        assertThat(log.path("rows").size()).isEqualTo(3);
        assertThat(log.toString()).contains(conn+"~issues~"+key+"~2","FOLLOWUP_REOPEN").doesNotContain("再次抽检");
        assertThat(log.at("/rows/0/elapsed_ms").asLong(-1)).isNotNegative();
        assertThat(history.at("/rows/0/note").asText()).isEqualTo("再次抽检");
        assertThat(history.at("/rows/2/sku").asText()).isEqualTo("8101");
        assertThatThrownBy(()->board.list(tenant,"us","different",IssueFollowup.Filter.OPEN,key,null,0,()->tenant)).isInstanceOf(RuntimeException.class);
    }

    private TikTokShop.Reply afterSale(String id,String order,String token) {
        var data=s.json.createObjectNode().put("next_page_token",token).put("total_count",2);
        data.putArray("return_orders").addObject().put("return_id",id).put("order_id",order)
            .put("return_status","RETURN_OR_REFUND_REQUEST_SUCCESS").put("return_type","REFUND")
            .put("return_reason_text","破损").put("buyer_user_id","private-buyer")
            .put("return_tracking_number","private-logistics").put("update_time",1730223031);
        return new TikTokShop.Reply(data,id);
    }
    private void localOrder() {
        diagnosis("NBFR","101");
        s.db.update("""
            insert into platform_sync(tenant,id,connection_id,request_key,actor,state,phase,since_sec,until_sec,finished_at)
            values(?,'ok',?,'entry',?,'SUCCEEDED','STOCK',1,2,current_timestamp(6))""",tenant,conn,tenant);
        s.db.update("""
            insert into platform_order(tenant,run_id,order_id,updated_sec,business_date,state,items,request_id)
            values(?,'ok','101',1,?,'COMPLETED','[{"sku_id":"8101","product_id":"7001"}]','a')
            """,tenant,day);
    }
    private JsonNode pullReturns() {
        return s.json.valueToTree(insights.returns(tenant,"us",conn,kind,"7001","report",1,()->tenant));
    }
    @Test void returnsAreScopedToMatchedOrdersAndIndependentOfDiagnosisRevisions() {
        localOrder();
        var filter=Map.of("order_ids",List.of("101"));
        when(client.call(eq(seller),eq(OrderReturns.PATH),anyMap(),eq(filter))).thenReturn(
            afterSale("801","101","next"),afterSale("802","101",""),
            afterSale("802","101","other"),afterSale("801","101",""));
        assertThat(pullReturns().path("revision").asInt()).isOne();
        verify(client).call(eq(seller),eq(OrderReturns.PATH),argThat(q->"next".equals(q.get("page_token"))),eq(filter));
        assertThat(pullReturns().path("reused").asBoolean()).isTrue();
        var metric=ProductDiagnosis.Metric.RETURNS;
        JsonNode data=s.json.valueToTree(insights.history(tenant,"us",conn,kind,"7001","report",1,metric,()->tenant));
        assertThat(data.at("/data/entries").size()).isEqualTo(2);
        assertThat(data.at("/data/source/orders/0").asText()).isEqualTo("101");
        assertThat(data.toString()).doesNotContain("private-buyer","private-logistics");
        assertThat(new OperationUsage(s).analytics(tenant,()->tenant,"us",0).toString()).contains("~7001~1~RETURNS");
        assertThatThrownBy(()->insights.read(tenant,"us",conn,kind,"7001","report",metric,()->tenant)).hasMessageContaining("诊断");
    }
    @Test void incompleteDuplicatedAndOutOfScopeReturnsNeverProduceAnObservation() {
        localOrder();
        var page=afterSale("802","101","next");
        when(client.call(eq(seller),eq(OrderReturns.PATH),anyMap(),any())).thenReturn(
            afterSale("801","102",""),afterSale("801","101",""),page,page,page,afterSale("803","101","next"));
        assertThatThrownBy(this::pullReturns).hasMessageContaining("不一致");
        assertThatThrownBy(this::pullReturns).hasMessageContaining("不完整");
        assertThatThrownBy(this::pullReturns).hasMessageContaining("重复");
        assertThatThrownBy(this::pullReturns).hasMessageContaining("分页");
        assertThat(s.db.queryForObject("select count(*) from shop_analytics_read where tenant=?",Integer.class,tenant)).isZero();
    }
    @Test void staleOrUnmatchedDiagnosisCannotTriggerPlatformSearch() {
        diagnosis("NBFR","101");
        assertThatThrownBy(this::pullReturns).hasMessageContaining("已匹配");
        assertThatThrownBy(()->insights.returns(tenant,"us",conn,kind,"7001","report",2,()->tenant)).hasMessageContaining("新版");
        verifyNoInteractions(client);
    }
    @Test void changedOrderBeforeCommitInvalidatesReturnRead() {
        localOrder();
        when(client.call(eq(seller),eq(OrderReturns.PATH),anyMap(),any())).thenAnswer(call->{
            s.db.update("update platform_order set items='[]' where tenant=?",tenant);
            return new TikTokShop.Reply(s.json.valueToTree(Map.of("return_orders",List.of())),"empty");
        });
        assertThatThrownBy(this::pullReturns).hasMessageContaining("已匹配");
        assertThat(s.db.queryForObject("select count(*) from shop_insight where tenant=? and kind='PRODUCTS_RETURNS'",Integer.class,tenant)).isZero();
    }
    @Autowired SystemAlerts alerts;
    @Test void expiredIssuesAreCountedOnceAndOnlyCurrentRevisionsDriveRecovery() {
        diagnosis("ONRR","private-order");
        var board=new IssueFollowup(s,analytics);
        var input=new IssueFollowup.Open("ONRR",1,0,day.plusDays(3),"private-note");
        var key=UUID.fromString(s.json.valueToTree(board.open(tenant,"us",conn,"PRODUCTS","7001",input,()->tenant)).path("id").asText());
        assertThat(IssueFollowup.pending(s,tenant,tenant)).hasSize(1);
        assertThat(IssueFollowup.pending(s,tenant,"outsider")).isEmpty();
        assertThat(board.list(tenant,"us",conn,IssueFollowup.Filter.OVERDUE,null,null,0,()->tenant).toString()).doesNotContain("private-note");
        s.db.update("update issue_followup set due_at=timestampadd(minute,-2,current_timestamp(6)) where tenant=?",tenant);
        alerts.tick();
        alerts.tick();
        assertThatThrownBy(()->alerts.list(tenant,false,0)).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        var event=s.one("select * from system_alert where tenant=? and category='FOLLOWUP' and is_current",tenant);
        assertThat(event).containsEntry("revision",1).containsEntry("amount",1L);
        assertThat(event.toString()).doesNotContain("private-note","private-order");
        assertThat(board.list(tenant,"us",conn,IssueFollowup.Filter.OVERDUE,null,null,0,()->tenant).toString()).contains("private-note");
        board.change(tenant,"us",conn,key,new IssueFollowup.Change(1,IssueFollowup.Action.UPDATE,day.plusDays(7),"稍后复核"),()->tenant);
        alerts.tick();
        assertThat(s.one("select amount,revision from system_alert where tenant=? and category='FOLLOWUP' and is_current",tenant))
            .containsEntry("revision",2).containsEntry("amount",0L);
        assertThat(board.list(tenant,"us",conn,IssueFollowup.Filter.OVERDUE,null,null,0,()->tenant).toString()).doesNotContain("private-note");
    }
    private void clips() {
        s.db.update("""
             insert into shop_analytics(tenant,connection_id,kind,id,begins,ends,actor,revision,payload,requests)
             values(?,?,'VIDEOS','clips',?,?,?,1,'{"rows":[{"id":"6001"}]}','[]')""",tenant,conn,day,day,tenant);
    }
    private JsonNode readWords() {
        return s.json.valueToTree(insights.read(tenant,"us",conn,Kind.VIDEOS,"6001","clips",null,()->tenant));
    }
    private TikTokShop.Reply words(String trace,String... values) {
        var data=s.json.createObjectNode().put("video_id","6001");
        var keywords=data.putArray("keywords");
        for (String value:values) keywords.add(value);
        return new TikTokShop.Reply(data,trace);
    }
    @Test void videoKeywordsAreASetAndRemovingAllWordsCreatesARevision() {
        clips();
        String url="/product/202611/search_videos/6001/keywords";
        when(client.call(eq(seller),eq(url),anyMap(),isNull()))
                .thenReturn(words("A","收纳袋","packing cubes"),words("B","packing cubes","收纳袋"),words("C"));
        assertThat(readWords().path("revision").asInt()).isOne();
        assertThat(readWords().path("reused").asBoolean()).isTrue();
        assertThat(readWords().path("revision").asInt()).isEqualTo(2);
        verify(client,times(3)).call(seller,url,Map.of("shop_cipher","cipher"),null);
        JsonNode before=s.json.valueToTree(insights.history(tenant,"us",conn,Kind.VIDEOS,"6001","clips",1,null,()->tenant));
        assertThat(before.at("/data/0").asText()).isEqualTo("packing cubes");
        assertThat(before.at("/data/1").asText()).isEqualTo("收纳袋");
        assertThat(before.at("/detail/request_id").asText()).isEqualTo("A");
        JsonNode latest=s.json.valueToTree(insights.history(tenant,"us",conn,Kind.VIDEOS,"6001","clips",null,null,()->tenant));
        assertThat(latest.path("data").isArray()).isTrue();
        assertThat(latest.path("data").size()).isZero();
        assertThat(latest.at("/detail/request_id").asText()).isEqualTo("C");
    }
    @Test void onlyUsVideosFromTheSelectedReportAreEligible() {
        clips();
        assertThatThrownBy(()->insights.read(tenant,"us",conn,Kind.VIDEOS,"6002","clips",null,()->tenant))
                .hasMessageContaining("编号");
        s.db.update("update shop set market='GB' where tenant=? and id='us'",tenant);
        assertThatThrownBy(this::readWords).hasMessageContaining("美国站");
        verifyNoInteractions(client);
    }
    @Test void keywordAuthorizationIsRequiredEvenForVideoAnalysts() {
        clips();
        s.db.update("update system_menu set status=1 where permission='ecom:sync:keywords'");
        assertThatThrownBy(this::readWords).hasMessageContaining("权限");
        assertThatThrownBy(()->insights.history(tenant,"us",conn,Kind.VIDEOS,"6001","clips",null,null,()->tenant))
                .hasMessageContaining("权限");
        verifyNoInteractions(client);
    }
    @Test void rejectMissingOrInvalidWordsAndMismatchedVideoIds() {
        var missing=s.json.createObjectNode().put("video_id","6001");
        assertThatThrownBy(()->ShopInsight.keywords(missing,"6001")).hasMessageContaining("字段");
        missing.putArray("keywords").add(42);
        assertThatThrownBy(()->ShopInsight.keywords(missing,"6001")).hasMessageContaining("格式");
        assertThatThrownBy(()->ShopInsight.keywords(words("A","  ").data(),"6001")).hasMessageContaining("格式");
        assertThatThrownBy(()->ShopInsight.keywords(words("A","a","a").data(),"6001")).hasMessageContaining("重复");
        assertThatThrownBy(()->ShopInsight.keywords(words("A").data(),"6002")).hasMessageContaining("编号");
    }

    private JsonNode read() {
        return s.json.valueToTree(insights.read(tenant,"us",conn,kind,"7001","report",null,()->tenant));
    }
    private JsonNode history(Integer revision) {
        return s.json.valueToTree(insights.history(tenant,"us",conn,kind,"7001","report",revision,null,()->tenant));
    }

    private TikTokShop.Reply score(String value,String trace) {
        var data=s.json.createObjectNode().put("product_id","7001");
        data.putArray("metrics").addObject().put("metric_code","ONRR").put("value",value).put("value_unit","PERCENT");
        return new TikTokShop.Reply(data,trace);
    }
    @Test void sameRatesDoNotCreateNewSnapshotsAndOlderVersionsRetainRequestIds() {
        when(client.call(eq(seller),eq(path),anyMap(),isNull()))
                .thenReturn(score("1.20","A"),score("1.2","B"),score("0","C"));
        assertThat(read().path("revision").asInt()).isOne();
        assertThat(read().path("reused").asBoolean()).isTrue();
        assertThat(read().path("revision").asInt()).isEqualTo(2);
        verify(client,times(3)).call(seller,path,Map.of("shop_cipher","cipher"),null);
        assertThat(history(1).at("/data/ONRR/value").asDouble()).isEqualTo(1.2);
        assertThat(history(1).at("/detail/request_id").asText()).isEqualTo("A");
        assertThat(history(null).at("/data/ONRR/value").asInt(-1)).isZero();
        assertThat(history(null).at("/detail/request_id").asText()).isEqualTo("C");
    }
    @Test void rejectInventedEntitiesAndIllFormedResponses() {
        for (String unknown:List.of("7002","../7001","7001?x")) {
            assertThatThrownBy(()->insights.read(tenant,"us",conn,kind,unknown,"report",null,()->tenant))
                    .hasMessageContaining("编号");
        }
        assertThatThrownBy(()->insights.read(tenant,"us",conn,kind,"0","report",null,()->tenant))
                .hasMessageContaining("正整数");
        assertThatThrownBy(()->insights.read(tenant,"us",conn,kind,"9223372036854775808","report",null,()->tenant))
                .hasMessageContaining("超出平台范围");
        verifyNoInteractions(client);
        for (String invalid:List.of("", "1e5", "NaN", "100.01", "-5", "1.2%")) {
            assertThatThrownBy(()->ShopInsight.scores(score(invalid,"A").data(),"7001")).hasMessageContaining("评分");
        }
        assertThatThrownBy(()->ShopInsight.scores(score("1","B").data(),"7002")).hasMessageContaining("编号");
        var data=s.json.createObjectNode();
        var list=data.putArray("metrics");
        list.addObject().put("metric_code","PRR").put("target","95");
        var rates=ShopInsight.scores(data,"7001");
        assertThat(rates.get("PRR").value()).isNull();
        assertThat(rates.get("PRR").target()).isEqualByComparingTo("95");
        list.addObject().put("metric_code","PRR");
        assertThatThrownBy(()->ShopInsight.scores(data,"7001")).hasMessageContaining("重复");
        assertThat(ShopInsight.scores(s.json.createObjectNode().put("status","NO_DATA"),"7001")).isEmpty();
        data.put("status","NO_DATA");
        assertThatThrownBy(()->ShopInsight.scores(data,"7001")).hasMessageContaining("状态");
    }
    @Test void revocationDuringRequestDiscardsResult() {
        when(client.call(eq(seller),eq(path),anyMap(),isNull())).thenAnswer(invocation->{
            s.db.update("update platform_connection set enabled=false where tenant=? and id=?",tenant,conn);
            return score("1","A");
        });
        assertThatThrownBy(this::read).hasMessageContaining("授权");
        assertThat(history(null).path("history").size()).isZero();
    }
    @Test void concurrentNewerScoreWins() {
        when(client.call(eq(seller),eq(path),anyMap(),isNull())).thenAnswer(invocation->{
            s.db.update("""
                insert into shop_insight(tenant,connection_id,kind,entity_id,revision,report_id,actor,request_id,payload)
                values(?,?,'PRODUCTS','7001',1,'report',?,'fresh','{}')""",tenant,conn,tenant);
            return score("1","late");
        });
        assertThatThrownBy(this::read).hasMessageContaining("新版");
        assertThat(history(null).at("/detail/request_id").asText()).isEqualTo("fresh");
    }

    @Test void separatesPercentagesFromWeightsAndScores() {
        var data=s.json.createObjectNode();
        var row=data.putArray("metrics").addObject().put("metric_code","ONRR").put("value","1.20")
                .put("score","4.1").put("weight","0.35").put("top_quarter_value","0");
        var rate=ShopInsight.scores(data,"7001").get("ONRR");
        assertThat(rate.score()).isEqualByComparingTo("4.1");
        assertThat(rate.weight()).isEqualByComparingTo("0.35");
        assertThat(rate.top()).isEqualByComparingTo("0");
        assertThat(rate.bottom()).isNull();
        row.put("weight","35");
        assertThatThrownBy(()->ShopInsight.scores(data,"7001")).hasMessageContaining("评分");
        row.put("weight","1").put("score","5.1");
        assertThatThrownBy(()->ShopInsight.scores(data,"7001")).hasMessageContaining("评分");
    }
}
