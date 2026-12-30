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

    private void clips() {
        s.db.update("""
             insert into shop_analytics(tenant,connection_id,kind,id,begins,ends,actor,revision,payload,requests)
             values(?,?,'VIDEOS','clips',?,?,?,1,'{"rows":[{"id":"6001"}]}','[]')""",tenant,conn,day,day,tenant);
    }
    private JsonNode readWords() {
        return s.json.valueToTree(insights.read(tenant,"us",conn,Kind.VIDEOS,"6001","clips",()->tenant));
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
        JsonNode before=s.json.valueToTree(insights.history(tenant,"us",conn,Kind.VIDEOS,"6001","clips",1,()->tenant));
        assertThat(before.at("/data/0").asText()).isEqualTo("packing cubes");
        assertThat(before.at("/data/1").asText()).isEqualTo("收纳袋");
        assertThat(before.at("/detail/request_id").asText()).isEqualTo("A");
        JsonNode latest=s.json.valueToTree(insights.history(tenant,"us",conn,Kind.VIDEOS,"6001","clips",null,()->tenant));
        assertThat(latest.path("data").isArray()).isTrue();
        assertThat(latest.path("data").size()).isZero();
        assertThat(latest.at("/detail/request_id").asText()).isEqualTo("C");
    }
    @Test void onlyUsVideosFromTheSelectedReportAreEligible() {
        clips();
        assertThatThrownBy(()->insights.read(tenant,"us",conn,Kind.VIDEOS,"6002","clips",()->tenant))
                .hasMessageContaining("编号");
        s.db.update("update shop set market='GB' where tenant=? and id='us'",tenant);
        assertThatThrownBy(this::readWords).hasMessageContaining("美国站");
        verifyNoInteractions(client);
    }
    @Test void keywordAuthorizationIsRequiredEvenForVideoAnalysts() {
        clips();
        s.db.update("update system_menu set status=1 where permission='ecom:sync:keywords'");
        assertThatThrownBy(this::readWords).hasMessageContaining("权限");
        assertThatThrownBy(()->insights.history(tenant,"us",conn,Kind.VIDEOS,"6001","clips",null,()->tenant))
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
        return s.json.valueToTree(insights.read(tenant,"us",conn,kind,"7001","report",()->tenant));
    }
    private JsonNode history(Integer revision) {
        return s.json.valueToTree(insights.history(tenant,"us",conn,kind,"7001","report",revision,()->tenant));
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
            assertThatThrownBy(()->insights.read(tenant,"us",conn,kind,unknown,"report",()->tenant))
                    .hasMessageContaining("编号");
        }
        assertThatThrownBy(()->insights.read(tenant,"us",conn,kind,"0","report",()->tenant))
                .hasMessageContaining("正整数");
        assertThatThrownBy(()->insights.read(tenant,"us",conn,kind,"9223372036854775808","report",()->tenant))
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
