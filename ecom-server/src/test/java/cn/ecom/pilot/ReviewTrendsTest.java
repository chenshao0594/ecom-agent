package cn.ecom.pilot;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class ReviewTrendsTest {
    @Autowired Store s;
    @Autowired PeriodReviews reviews;
    final String tenant=Store.id();
    final LocalDate end=LocalDate.of(2024,2,29);
    final Instant now=Instant.parse("2024-03-05T00:00:00Z");
    final PeriodReviews.Dates dates=PeriodReviews.interval("MONTH",end,end.plusDays(1));

    @BeforeEach void setup() {
        s.db.update("insert into workspace(id,name) values(?,?)",tenant,tenant);
        for (String shop:List.of("us","other")) {
            s.db.update("insert into shop(tenant,id,name,market,source_key,time_zone) values(?,?,?,'US',?,'UTC')",
                    tenant,shop,shop,shop);
            s.db.update("""
                insert into platform_connection(tenant,id,shop_id,source_mode,remote_id,owner_login,enabled,scheduled,start_date)
                values(?,?,?,'DEMO','seller','admin',true,false,?)""",tenant,shop,shop,end);
        }
    }
    String save(String connection,LocalDate day,String zone,int version,String... lines) {
        String csv=ShopSignals.REVIEWS+"\n";
        for (String line:lines) csv+="seller,"+day+","+line+"\n";
        String id=Store.id();
        var report=ShopSignals.parse(ShopAnalytics.Kind.REVIEWS,new ShopAnalytics.Bound("seller","US",zone,"DEMO","admin"),
                day,csv,new PeriodReviews.Dictionary(1,Map.of("偏紧","旧词")));
        s.db.update("""
            insert into shop_analytics(tenant,connection_id,id,kind,begins,ends,actor,revision,payload,requests,checked_at)
            values(?,?,?,'REVIEWS',?,?,'admin',?,?,'[]',?)""",
                tenant,connection,id,day,day,version,s.encode(report),Timestamp.from(now.plusSeconds(version)));
        return id;
    }
    void generate(int delay) {
        reviews.generate("us",ZoneId.of("UTC"),"MONTH",dates,"admin",now.plusSeconds(delay));
    }
    @Test void pinDailyRevisionsDeduplicateBeforeProductFilterAndReplayManualDictionary() {
        s.scoped(tenant,()->{
            save("other",end,"UTC",1,"7001,foreign,1,包装");
            save("us",dates.priorFrom().minusDays(1),"UTC",1,"7001,expired,1,包装");
            save("us",dates.priorFrom(),"UTC",1,"7001,prior,2,偏紧","7001,moved,1,偏紧");
            save("us",dates.from(),"Asia/Shanghai",1,"7001,badZone,1,偏紧");
            var id=save("us",end,"UTC",1,"7002,moved,2,包装","7001,new,4,偏紧","7001,newLow,1,偏紧");
            save("us",end,"UTC",2,"7001,new,5,合身");
            assertThat(ReviewTrends.archives(s,"us",dates,now)).isEmpty();
            s.db.update("insert into feedback_alias(tenant,shop_id,revision,actor,terms) values(?,'us',1,'admin',?)",
                    tenant,s.encode(Map.of("偏紧","尺寸")));
            generate(1);
            generate(1);
            generate(2);
            assertThat(s.db.queryForObject("select count(*) from period_review where tenant=?",Integer.class,tenant)).isEqualTo(2);
            var view=ReviewTrends.read(s,"us",end,1,"us","7001","",1);
            assertThat(view.products()).containsExactly("7001","7002");
            assertThat(view.duplicates()).isEqualTo(1);
            assertThat(view.excludedDays()).isEqualTo(1);
            assertThat(view.previous().sample()).isEqualTo(1);
            assertThat(view.current().sample()).isEqualTo(2);
            assertThat(view.change()).isEqualByComparingTo("-50");
            assertThat(view.topics()).containsExactly(new ReviewTrends.Topic("尺寸",1,1));
            var low=ReviewTrends.read(s,"us",end,1,"us","7001","尺寸",1);
            assertThat(low.sources()).extracting(ReviewTrends.Source::id).containsExactly("newLow","prior");
            assertThat(low.sources().getFirst().snapshot()).isEqualTo(id);
            assertThat(low.sources().getFirst().line()).isEqualTo(4);
            assertThat(low.sources().getFirst().original()).isEqualTo("偏紧");
            assertThat(ReviewTrends.read(s,"us",end,1,"us","7002","",1).change()).isNull();
            var corrected=ReviewTrends.read(s,"us",end,2,"us","","",1);
            assertThat(corrected.current().low()).isZero();
            assertThat(corrected.previous().sample()).isEqualTo(2);
            assertThat(corrected.products()).containsExactly("7001");
            assertThatThrownBy(()->ReviewTrends.read(s,"us",end,1,"other","7001","",1))
                    .hasMessageContaining("资源不存在");
            return null;
        });
    }

    @Test void manualMappingsOverrideSuggestionsWithoutChangingEvidenceOrDenominators() {
        s.scoped(tenant,()->{
            save("us",dates.priorFrom(),"UTC",1,"501,a,1,肩带过短","501,d,4,肩带过长");
            save("us",end,"UTC",1,"501,b,2,肩带太短了","501,c,2,肩带偏长","502,e,1,肩带过长");
            generate(1);
            var original=ReviewTrends.read(s,"us",end,1,"us","501","肩带过短",1);
            var suggestion=original.suggestions().getFirst();
            assertThat(original.suggestions()).hasSize(1);
            assertThat(suggestion.label()).isEqualTo("肩带偏短");
            assertThat(suggestion.reasons()).containsExactlyInAnyOrder("肩带过短","肩带太短了");
            assertThat(ReviewTrends.read(s,"us",end,1,"us","502","",1).suggestions()).isEmpty();
            s.db.update("insert into feedback_alias(tenant,shop_id,revision,actor,terms) values(?,'us',1,'admin',?)",
                    tenant,s.encode(Map.of("肩带太短了","需加长","肩带过短","需加长")));
            generate(2);
            var merged=ReviewTrends.read(s,"us",end,2,"us","501","需加长",1);
            assertThat(merged.current()).isEqualTo(original.current());
            assertThat(merged.previous()).isEqualTo(original.previous());
            assertThat(merged.suggestions()).isEmpty();
            assertThat(merged.sources()).extracting(ReviewTrends.Source::original).containsExactly("肩带太短了","肩带过短");
            assertThat(ReviewTrends.read(s,"us",end,1,"us","501","肩带过短",1)).isEqualTo(original);
            return null;
        });
    }

    @Test void pagesRemainStableEvenWhenFilterChangesAndMissingCoverageIsUnknown() {
        s.scoped(tenant,()->{
            var lines=new String[21];
            for (int n=0;n<lines.length;n++) lines[n]="7001,r"+n+",1,包装";
            save("us",end,"UTC",1,lines);
            generate(1);
            var page=ReviewTrends.read(s,"us",end,1,"us","7001","包装",2);
            assertThat(page.total()).isEqualTo(21);
            assertThat(page.sources()).extracting(ReviewTrends.Source::id).containsExactly("r20");
            assertThat(page.previous().rate()).isNull();
            assertThat(page.change()).isNull();
            assertThatThrownBy(()->ReviewTrends.read(s,"us",end,1,"us","7001","偏紧",Integer.MAX_VALUE))
                    .hasMessageContaining("页码");
            return null;
        });
    }
}
