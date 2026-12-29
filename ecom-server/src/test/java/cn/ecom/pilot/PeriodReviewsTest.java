package cn.ecom.pilot;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;

import java.time.*;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class PeriodReviewsTest {
    @Autowired PeriodReviews reviews;
    @Autowired Materials materials;
    @Autowired Store s;
    final String tenant=Store.id();
    final LocalDate end=LocalDate.parse("2024-01-14");
    final ZoneId zone=ZoneId.of("America/Los_Angeles");
    @BeforeEach void init(){
        s.db.update("insert into workspace(id,name) values(?,?)",tenant,tenant);
        s.db.update("insert into shop(tenant,id,name,market,source_key,time_zone) values(?,'us','A','US','a',?)",tenant,zone.getId());
    }
    void upload(String type,String csv) {
        materials.upload(tenant,"us",type,new MockMultipartFile("file","a.csv","text/csv",csv.getBytes(StandardCharsets.UTF_8)));
    }
    @Test void feedbackUsesOneRevisionAndWeightsSamplesAcrossNinetyDays() {
        s.scoped(tenant,()->{
            var header="business_date,sku,market,feedback_sample,issue_count,issue_reason\n";
            upload("OBSERVATION",header+end.minusDays(90)+",A,US,10,10,尺寸\n"+end.minusDays(89)+",A,US,20,4,尺寸\n"+end+",A,US,10,1,尺寸\n");
            upload("OBSERVATION",header+end+",A,US,80,6,尺寸\n");
            assertThat(reviews.feedback("us",end,Instant.EPOCH)).isEmpty();
            var items=reviews.feedback("us",end,Instant.now());
            assertThat(items).hasSize(1);
            var topic=items.getFirst();
            assertThat(topic.days()).isEqualTo(2);
            assertThat(topic.sample()).isEqualTo(100);
            assertThat(topic.rate()).isEqualByComparingTo("10");
            upload("OBSERVATION",header+end.minusDays(2)+",A,US,50,5,尺码\n");
            var merged=reviews.feedback("us",end,Instant.now(),java.util.Map.of("尺码","尺寸"));
            assertThat(merged).hasSize(1);
            assertThat(merged.getFirst().sample()).isEqualTo(150);
            assertThat(merged.getFirst().sources()).extracting(x->x.get("reason")).contains("尺码");
            org.assertj.core.api.Assertions.assertThatThrownBy(()->PeriodReviews.validated(java.util.Map.of("a","b","b","c"))).hasMessageContaining("最终");
            return null;
        });
    }
    @Test void closedPeriodsUseLocalCalendar() {
        assertThat(PeriodReviews.interval("WEEK",null,end).to()).isEqualTo(end.minusWeeks(1));
        assertThat(PeriodReviews.interval("MONTH",null,LocalDate.parse("2024-03-01")).to()).isEqualTo("2024-02-29");
        assertThatThrownBy(()->PeriodReviews.interval("WEEK",end,end)).hasMessageContaining("已结束");
        assertThatThrownBy(()->PeriodReviews.interval("MONTH",end,end.plusMonths(1))).hasMessageContaining("最后一天");
    }
    @Test void sevenDaysFromOrderInShopTimeZoneAndLateRevisionHistory() {
        s.scoped(tenant,()->{
            String header="order_id,sku,market,currency,order_date,revision_at,net_sales,product_cost,logistics,fees,ads,after_sale,returned,return_reason,refunded\n";
            upload("SALES",header+"""
                    a,A,US,USD,2024-01-08,2024-01-08T22:00:00Z,20,3,1,2,2,1,0,,1
                    a,A,US,USD,2024-01-08,2024-01-15T08:00:00Z,0,3,1,2,2,1,1,晚于窗口,1
                    b,B,US,USD,2024-01-08,2024-01-08T21:00:00Z,8,3,1,2,2,1,,,1
                    """);
            var rows=reviews.returns("us",zone,end,Instant.now());
            assertThat(rows.getFirst()).containsEntry("returned",0);
            assertThat(rows.getLast()).doesNotContainKey("rate");
            var dates=PeriodReviews.interval("WEEK",end,end.plusWeeks(3));
            for (int n=0;n<2;n++) reviews.generate("us",zone,"WEEK",dates,"admin",Instant.now());
            String original=s.db.queryForObject("select payload from period_review where tenant=?",String.class,tenant);
            upload("SALES",header+"a,A,US,USD,2024-01-08,2024-01-15T07:59:59Z,0,3,1,2,2,1,1,尺寸不符,1\n");
            reviews.generate("us",zone,"WEEK",dates,"admin",Instant.now());
            var versions=s.db.queryForList("select payload from period_review where tenant=? order by revision",String.class,tenant);
            assertThat(versions).hasSize(2);
            assertThat(versions.getFirst()).isEqualTo(original);
            assertThat(versions.getLast()).contains("尺寸不符").doesNotContain("晚于窗口");
            return null;
        });
    }
    @Test void zeroDemandDoesNotInventStockCoverOrTurnover() {
        s.scoped(tenant,()->{
            var dates=PeriodReviews.interval("MONTH",null,LocalDate.of(2024,3,2));
            upload("OBSERVATION","business_date,sku,market,available_units,avg_daily_units,replenishment_days\n2024-02-29,K,US,44,0,10");
            reviews.generate("us",zone,"MONTH",dates,"admin",Instant.now());
            assertThat(s.db.queryForObject("select payload from period_review where tenant=?",String.class,tenant))
                    .contains("\"cover\":null").doesNotContain("turnoverDays");
            return null;
        });
    }
}
