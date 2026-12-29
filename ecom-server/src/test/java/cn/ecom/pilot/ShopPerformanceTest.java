package cn.ecom.pilot;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import java.nio.charset.StandardCharsets;
import java.time.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class ShopPerformanceTest {
    @Autowired Store s;
    @Autowired Materials materials;
    @Autowired ShopPerformance performance;
    String tenant;
    final LocalDate from=LocalDate.of(2025,10,20), to=from.plusDays(1);
    final String header="market,business_date,currency,revision_at,sessions,converting_sessions,cost_of_sales,opening_inventory_cost,closing_inventory_cost\n";
    final String first="US,2025-10-20,USD,2025-10-22T08:00:00Z,100,12,100,1100,1100";
    final String second="US,2025-10-21,USD,2025-10-22T08:00:00Z,200,16,200,1100,900";

    @BeforeEach void setup() {
        tenant=Store.id();
        s.db.update("insert into workspace(id,name) values(?,?)",tenant,tenant);
        s.db.update("insert into shop(tenant,id,name,market,source_key) values(?,'us','店铺','US','')",tenant);
    }
    String upload(String rows) {
        var file=new MockMultipartFile("file","performance.csv","text/csv",(header+rows).getBytes(StandardCharsets.UTF_8));
        return (String)s.scoped(tenant,()->materials.upload(tenant,"us","PERFORMANCE",file)).get("id");
    }
    @Test void evidenceIsRequiredForMeasuredGainsAndMissingDaysAreNotExtrapolated() {
        String columns="market,business_date,currency,revision_at,manual_minutes,assisted_minutes,rework_count,"
                +"reviewed_actions,effective_actions,missed_alerts,estimated_gain,verified_gain,gain_evidence\n";
        String row1="US,2025-10-20,USD,2025-10-22T08:00:00Z,30,55,2,3,1,1,25,-3.50,台账 A";
        String row2="US,2025-10-21,USD,2025-10-22T08:00:00Z,40,30,0,1,1,0,20,,";
        java.util.function.Consumer<String> save=data->s.scoped(tenant,()->materials.upload(tenant,"us","PERFORMANCE",
                new MockMultipartFile("file","impact.csv","text/csv",(columns+data).getBytes(StandardCharsets.UTF_8))));
        assertThatThrownBy(()->save.accept(row1.replace("台账 A",""))).hasMessageContaining("填齐");
        assertThatThrownBy(()->save.accept(row1.replace(",3,1,1,",",3,4,1,"))).hasMessageContaining("有效建议");
        assertThatThrownBy(()->save.accept(row2.replace("40,30","-1,30"))).hasMessageContaining("不能为负");
        save.accept(row1+"\n"+row2);
        var impact=s.json.valueToTree(performance.calculate(tenant,"us",from,to,Instant.now())).at("/0/impact");
        assertThat(impact.path("effectiveRate").decimalValue()).isEqualByComparingTo("50");
        assertThat(impact.path("missed").asInt()).isOne();
        assertThat(impact.path("savedMinutes").asLong()).isEqualTo(-15);
        assertThat(impact.path("estimated").decimalValue()).isEqualByComparingTo("45");
        assertThat(impact.path("verified").decimalValue()).isEqualByComparingTo("-3.50");
        assertThat(impact.path("verifiedDays").asInt()).isOne();
        var secondDay=s.json.valueToTree(performance.calculate(tenant,"us",to,to,Instant.now())).at("/0/impact");
        assertThat(secondDay.path("verifiedDays").asInt()).isZero();
        assertThat(secondDay.hasNonNull("verified")).isFalse();
    }
    @Test void usesWeightedSessionsDailyInventoryAndRevisionsKnownAtQueryTime() {
        String batch=upload(first+"\n"+second);
        Instant initial=Instant.now();
        upload(first.replace("08:00","09:00").replace(",100,12,",",100,27,"));
        var reports=performance.calculate(tenant,"us",from,to,initial);
        assertThat(reports).hasSize(1);
        var original=s.json.valueToTree(reports.getFirst());
        assertThat(original.path("conversion").decimalValue()).isEqualByComparingTo("9.33");
        assertThat(original.path("turnover").decimalValue()).isEqualByComparingTo("0.2857");
        assertThat(original.path("averageInventory").decimalValue()).isEqualByComparingTo("1050");
        assertThat(original.path("turnoverDays").decimalValue()).isEqualByComparingTo("7");
        assertThat(original.at("/sources/0/material_id").asText()).isEqualTo(batch);
        assertThat(original.at("/sources/1/line").asInt()).isEqualTo(3);
        assertThat(performance.calculate(tenant,"us",from,to,Instant.now()).getFirst().get("converted")).isEqualTo(43L);
        assertThat(performance.calculate(tenant,"us",from,to,Instant.EPOCH)).isEmpty();
        assertThat(performance.calculate(Store.id(),"us",from,to,Instant.now())).isEmpty();
    }
    @Test void incompleteDaysZeroDenominatorsAndDifferentCurrenciesStayExplicit() {
        upload(first.replace(",100,12,100,1100,1100",",0,0,0,0,0")+"\n"+
                second.replace(",200,16,200,1100,900",",0,0,,,")+"\n"+first.replace("USD","CAD"));
        var reports=s.json.valueToTree(performance.calculate(tenant,"us",from,to,Instant.now()));
        assertThat(reports.size()).isEqualTo(2);
        assertThat(reports.at("/0/currency").asText()).isEqualTo("CAD");
        assertThat(reports.at("/0/gaps").toString()).contains("访问会话缺 1 天","库存成本缺 1 天");
        assertThat(reports.at("/1/gaps").toString()).contains("访问会话为零","库存成本缺 1 天");
        assertThat(reports.at("/1/conversion").isMissingNode()).isTrue();
        var single=s.json.valueToTree(performance.calculate(tenant,"us",from,from,Instant.now()));
        assertThat(single.at("/1/turnover").isMissingNode()).isTrue();
        assertThat(single.at("/1/gaps").toString()).contains("平均库存成本为零");
    }
    @Test void repeatedRevisionsAreUniqueAndInvalidBatchesRollBack() {
        assertThat(upload(first)).isEqualTo(upload(first));
        assertThatThrownBy(()->upload(second+"\n"+first.replace(",12,",",15,"))).hasMessageContaining("修订内容冲突");
        assertThatThrownBy(()->upload(second.replace(",200,16,",",12,16,"))).hasMessageContaining("下单会话");
        assertThatThrownBy(()->upload(second.replace("1100,900",",900"))).hasMessageContaining("填齐");
        assertThatThrownBy(()->performance.calculate(tenant,"us",to,from,Instant.now())).hasMessageContaining("范围");
        assertThat(s.db.queryForObject("select count(*) from material where tenant=?",Integer.class,tenant)).isOne();
        assertThat(s.db.queryForObject("select count(*) from shop_performance where tenant=?",Integer.class,tenant)).isOne();
    }
}
